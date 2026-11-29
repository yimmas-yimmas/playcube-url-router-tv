package com.playcube.urlrouter

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * TorrServe/TorrServer is a separate Android app/binary and must be installed.
 * Uses its documented local /echo and /torrents REST APIs. The phone is not
 * involved in P2P traffic; VLC reads the resulting localhost /stream URL.
 */
object TorrentBridge {
    private const val BASE = "http://127.0.0.1:8090"
    data class Video(val index: Int, val path: String, val size: Long)
    data class Prepared(val hash: String, val videos: List<Video>)
    fun isTorrentLink(url: String) =
        url.startsWith("magnet:?xt=urn:btih:",true) ||
        (Uri.parse(url).path?.lowercase()?.endsWith(".torrent") == true)

    fun ping(): Boolean = try {
        val conn = (URL(BASE + "/echo").openConnection() as HttpURLConnection)
        conn.connectTimeout = 1200
        conn.readTimeout = 1200
        val ok = conn.responseCode == 200
        conn.disconnect()
        ok
    } catch (_: Exception) { false }

    fun prepare(context: Context, link: String): Prepared {
        if (!ping()) {
            // Launch installed TorrServe client/server once if it is dormant.
            val launch = context.packageManager.getLaunchIntentForPackage("ru.yourok.torrserve")
            if (launch != null) {
                launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
                Thread.sleep(2000)
            }
            if (!ping()) throw IllegalStateException("TorrServe/TorrServer not running on TV (127.0.0.1:8090). Install and start it first.")
        }
        val added = post("/torrents", JSONObject().put("action","add")
            .put("link",link).put("save_to_db",true))
        var result = JSONObject(added)
        val hash = result.optString("hash")
        if (hash.isBlank()) throw IllegalStateException("TorrentServer did not return a torrent hash.")
        for (attempt in 0..12) {
            val files = result.optJSONArray("file_stats")
            if (files != null && files.length() > 0) {
                val videos = (0 until files.length()).map { idx ->
                    val f = files.getJSONObject(idx)
                    Video(f.optInt("id",idx),f.optString("path"),f.optLong("length"))
                }.filter {
                    val extension = it.path.substringAfterLast('.',"").lowercase()
                    extension in setOf("mkv","mp4","avi","mov","webm","m4v","ts","mpg")
                }
                if (videos.isNotEmpty()) return Prepared(hash, videos)
                throw IllegalStateException("Torrent contains no supported video file.")
            }
            Thread.sleep(1000)
            result = JSONObject(post("/torrents", JSONObject().put("action","get").put("hash",hash)))
        }
        throw IllegalStateException("Torrent metadata not ready. Check peers/trackers and retry.")
    }

    fun playUrl(prepared: Prepared, file: Video): Uri {
        val filename = file.path.substringAfterLast('/').ifBlank { "video.mkv" }
        val address = BASE + "/stream/" + URLEncoder.encode(filename, "UTF-8").replace("+","%20") +
            "?link=" + URLEncoder.encode(prepared.hash,"UTF-8") +
            "&index=" + file.index + "&play"
        return Uri.parse(address)
    }

    private fun post(path: String, body: JSONObject): String {
        val conn = (URL(BASE + path).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 4000
            readTimeout = 9000
            setRequestProperty("Content-Type","application/json")
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) throw IllegalStateException("TorrentServer API HTTP " + conn.responseCode)
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally { conn.disconnect() }
    }
}
