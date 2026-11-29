package com.playcube.sender

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Per-CDN Referer learning. Only playlist responses beginning #EXTM3U
 * count as verified. All lookups run off the Android main thread.
 */
object RefererManager {
    private const val PREFERENCES = "media_discovery"
    private const val DEFAULT_REF = "https://hdfilmcehennemi.mobi/"
    fun settings(context: Context) = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    fun auto(context: Context) = settings(context).getBoolean("auto", true)
    fun remember(context: Context) = settings(context).getBoolean("remember", true)
    fun adblock(context: Context) = settings(context).getBoolean("adblock", true)

    fun adblockFor(context: Context, page: String): Boolean {
        if (!adblock(context)) return false
        val host = try { Uri.parse(page).host?.lowercase() } catch (_: Exception) { null }
        return host == null || !(settings(context).getStringSet("allow_ads", emptySet()) ?: emptySet()).contains(host)
    }
    fun setAdblockFor(context: Context, page: String, block: Boolean) {
        val host = try { Uri.parse(page).host?.lowercase() } catch (_: Exception) { null } ?: return
        val set = (settings(context).getStringSet("allow_ads", emptySet()) ?: emptySet()).toMutableSet()
        if (block) set.remove(host) else set.add(host)
        settings(context).edit().putStringSet("allow_ads",set).apply()
    }

    fun saved(context: Context): List<String> {
        val raw = settings(context).getString("referers", null)
        if (raw == null) return listOf(DEFAULT_REF)
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.startsWith("https://") || it.startsWith("http://") } }.distinct()
        } catch (_: Exception) { listOf(DEFAULT_REF) }
    }

    fun saveList(context: Context, refs: List<String>) {
        val arr = JSONArray()
        refs.map { it.trim() }.filter { candidate ->
            val uri = Uri.parse(candidate)
            (uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrBlank()
        }.distinct().take(50).forEach { arr.put(it) }
        settings(context).edit().putString("referers", arr.toString()).apply()
    }

    fun learned(context: Context): JSONObject = try {
        JSONObject(settings(context).getString("pairs", "{}") ?: "{}")
    } catch (_: Exception) { JSONObject() }

    fun rememberPair(context: Context, streamUrl: String, referer: String) {
        if (!remember(context) || referer.isBlank()) return
        val host = Uri.parse(streamUrl).host?.lowercase() ?: return
        synchronized(this) {
            val pairs = learned(context)
            pairs.put(host, referer)
            settings(context).edit().putString("pairs", pairs.toString()).apply()
        }
    }
    fun forgetPairs(context: Context) {
        settings(context).edit().remove("pairs").apply()
    }

    fun looksLikePlaylist(url: String): Boolean {
        val path = try { Uri.parse(url).path.orEmpty().lowercase() } catch (_: Exception) { "" }
        return path.endsWith(".m3u8") || path.endsWith("master.txt") || path.contains("/hls/")
    }

    fun candidates(context: Context, streamUrl: String, captured: String? = null): List<String> {
        val host = Uri.parse(streamUrl).host?.lowercase().orEmpty()
        val pairs = learned(context)
        val matched = pairs.optString(host).takeIf { it.isNotBlank() }
        // Similar rotating CDN names are candidates only, never assumed valid.
        val related = if (host.contains("cdnimages")) {
            pairs.keys().asSequence().filter { it.contains("cdnimages") }.mapNotNull {
                pairs.optString(it).takeIf(String::isNotBlank)
            }.toList()
        } else emptyList()
        return (listOfNotNull(captured?.takeIf { it.isNotBlank() }, matched) + related + saved(context)).distinct().take(50)
    }

    fun resolve(context: Context, url: String, captured: String? = null): String? {
        if (!looksLikePlaylist(url)) return captured
        if (!auto(context)) return captured
        val refs = (listOf("") + candidates(context, url, captured)).distinct()
        for (ref in refs) {
            if (probePlaylist(url, ref)) {
                if (ref.isNotBlank()) rememberPair(context, url, ref)
                return ref.ifBlank { null }
            }
        }
        return captured
    }

    fun probePlaylist(url: String, referer: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val parsed = URL(url)
            if (parsed.protocol !in listOf("https", "http")) return false
            conn = (parsed.openConnection() as HttpURLConnection).apply {
                connectTimeout = 3500; readTimeout = 3500
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.apple.mpegurl, */*")
                if (referer.isNotEmpty()) setRequestProperty("Referer", referer)
            }
            if (conn.responseCode !in 200..299) return false
            conn.inputStream.use { input ->
                val marker = ByteArray(7)
                var offset = 0
                while (offset < marker.size) {
                    val n = input.read(marker, offset, marker.size - offset)
                    if (n < 0) break
                    offset += n
                }
                offset == marker.size && String(marker, Charsets.UTF_8) == "#EXTM3U"
            }
        } catch (_: Exception) { false }
        finally { conn?.disconnect() }
    }
}
