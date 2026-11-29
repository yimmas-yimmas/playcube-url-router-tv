package com.playcube.urlrouter

import android.net.Uri
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Loopback-only streaming proxy; VLC connects to the proxy, which forwards the
 * per-video Referer for master playlists, variant playlists, subtitle/audio
 * playlists, encryption keys and segments. No external network listener.
 */
object HlsProxyServer {
    private data class Session(val referer: String, val created: Long)
    private val sessions = ConcurrentHashMap<String, Session>()
    @Volatile private var running = false
    @Volatile private var server: ServerSocket? = null
    private const val PORT = 8766

    @Synchronized fun start() {
        if (running) return
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT))
        } catch (e: Exception) {
            Log.w("tvBOXProxy", "Unable to bind loopback proxy", e)
            try { socket.close() } catch (_: Exception) { }
            return
        }
        server = socket
        running = true
        Thread {
            while (running) {
                try {
                    val peer = socket.accept()
                    Thread { serve(peer) }.apply { isDaemon = true; start() }
                } catch (_: Exception) { break }
            }
        }.apply { isDaemon = true; name = "tvbox-hls-proxy"; start() }
    }

    fun playback(original: String, referer: String): Uri? {
        start()
        if (!running || referer.isBlank()) return null
        val id = UUID.randomUUID().toString()
        val cutoff = System.currentTimeMillis() - 6L * 3600 * 1000
        sessions.entries.removeAll { it.value.created < cutoff }
        sessions[id] = Session(referer, System.currentTimeMillis())
        return Uri.parse(localUrl(id, original))
    }

    private fun localUrl(id: String, upstream: String): String {
        return "http://127.0.0.1:" + PORT + "/media?s=" + id +
            "&u=" + URLEncoder.encode(upstream, "UTF-8")
    }

    private fun serve(client: Socket) {
        client.use {
            try {
                client.soTimeout = 12000
                val reader = client.getInputStream().bufferedReader()
                val first = reader.readLine() ?: return
                val method = first.substringBefore(' ')
                if (method != "GET" && method != "HEAD") { error(client, 405, "Method Not Allowed"); return }
                val target = first.substringAfter(' ').substringBefore(' ')
                if (!target.startsWith("/media?")) { error(client, 404, "Not Found"); return }
                val incoming = mutableMapOf<String,String>()
                while (true) {
                    val line = reader.readLine() ?: return
                    if (line.isBlank()) break
                    if (incoming.size > 40) return
                    val pos = line.indexOf(':')
                    if (pos > 0) incoming[line.substring(0,pos).lowercase()] = line.substring(pos+1).trim()
                }
                val args = target.substringAfter('?').split('&').mapNotNull {
                    val pos = it.indexOf('=')
                    if (pos <= 0) null
                    else it.substring(0,pos) to URLDecoder.decode(it.substring(pos+1), "UTF-8")
                }.toMap()
                val session = sessions[args["s"]]
                if (session == null) { error(client,403,"Session expired"); return }
                var upstream = args["u"].orEmpty()
                if (!isPublicUrl(upstream)) { error(client,400,"Unsupported upstream"); return }
                var conn: HttpURLConnection? = null
                try {
                    // Explicit redirects; each new URL is validated before connecting.
                    for (redirect in 0..5) {
                        if (!isPublicUrl(upstream)) { error(client,403,"Unsafe redirect"); return }
                        val candidate = (URL(upstream).openConnection() as HttpURLConnection).apply {
                            connectTimeout = 7000
                            readTimeout = 30000
                            instanceFollowRedirects = false
                            requestMethod = method
                            setRequestProperty("Referer", session.referer)
                            setRequestProperty("User-Agent", "Mozilla/5.0 (Android; tvBOX) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
                            incoming["range"]?.let { setRequestProperty("Range",it) }
                            setRequestProperty("Accept-Encoding", "identity")
                        }
                        val code = candidate.responseCode
                        if (code in listOf(301,302,303,307,308) && redirect < 5) {
                            val to = candidate.getHeaderField("Location")
                            candidate.disconnect()
                            if (to.isNullOrBlank()) { error(client,502,"Redirect without Location"); return }
                            upstream = URL(URL(upstream), to).toExternalForm()
                            continue
                        }
                        conn = candidate
                        break
                    }
                    val source = conn ?: run { error(client,502,"Too many redirects"); return }
                    val code = source.responseCode
                    if (code !in 200..299) { error(client,code,"Upstream HTTP " + code); return }
                    val type = source.contentType.orEmpty()
                    val path = URL(upstream).path.lowercase()
                    val playlist = path.endsWith(".m3u8") || path.endsWith("master.txt") ||
                        (path.contains("/hls/") && path.endsWith(".txt")) ||
                        type.contains("mpegurl",true) || type.contains("vnd.apple.mpegurl",true)
                    if (playlist && code == 200 && method == "GET") {
                        val content = source.inputStream.use { readLimited(it, 3_000_000) }
                        val raw = String(content, Charsets.UTF_8).removePrefix("\uFEFF")
                        if (!raw.startsWith("#EXTM3U")) { error(client,502,"Invalid HLS playlist"); return }
                        val rewritten = rewrite(raw, upstream, args["s"].orEmpty()).toByteArray(Charsets.UTF_8)
                        val out = client.getOutputStream()
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\n" +
                            "Content-Length: " + rewritten.size + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
                        out.write(rewritten)
                        out.flush()
                    } else {
                        val out = client.getOutputStream()
                        val statusText = if (code == 206) "Partial Content" else "OK"
                        val response = StringBuilder("HTTP/1.1 " + code + " " + statusText + "\r\n")
                        response.append("Content-Type: ").append(if (type.isBlank()) "application/octet-stream" else type).append("\r\n")
                        listOf("Content-Length", "Content-Range", "Accept-Ranges", "ETag", "Last-Modified").forEach { key ->
                            source.getHeaderField(key)?.let { value ->
                                if (!value.contains('\r') && !value.contains('\n')) response.append(key).append(": ").append(value).append("\r\n")
                            }
                        }
                        response.append("Connection: close\r\nCache-Control: no-store\r\n\r\n")
                        out.write(response.toString().toByteArray())
                        if (method == "GET") source.inputStream.use { it.copyTo(out, 64 * 1024) }
                        out.flush()
                    }
                } finally { conn?.disconnect() }
            } catch (e: Exception) {
                Log.w("tvBOXProxy", "Proxy request failed: " + e.javaClass.simpleName)
            }
        }
    }

    private fun readLimited(input: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (out.size() + count > max) throw IllegalArgumentException("Playlist too large")
            out.write(buffer,0,count)
        }
        return out.toByteArray()
    }

    private fun rewrite(text: String, base: String, id: String): String {
        val attr = Regex("URI=\"([^\"]+)\"")
        return text.lineSequence().map { line ->
            if (line.startsWith("#")) {
                attr.replace(line) { match ->
                    val source = URL(URL(base), match.groupValues[1]).toExternalForm()
                    "URI=\"" + localUrl(id, source) + "\""
                }
            } else if (line.isNotBlank()) {
                localUrl(id, URL(URL(base), line.trim()).toExternalForm())
            } else line
        }.joinToString("\n")
    }

    private fun error(client: Socket, code: Int, reason: String) {
        val body = reason.toByteArray()
        client.getOutputStream().apply {
            write(("HTTP/1.1 " + code + " " + reason + "\r\nContent-Length: " +
                body.size + "\r\nConnection: close\r\n\r\n").toByteArray())
            write(body); flush()
        }
    }

    private fun isPublicUrl(raw: String): Boolean {
        return try {
            val url = URL(raw)
            if (url.protocol !in listOf("http","https") || url.host.isBlank()) return false
            if (url.userInfo != null) return false
            if (url.port != -1 && url.port !in listOf(80,443,8080,8443)) return false
            InetAddress.getAllByName(url.host).all { address ->
                !address.isAnyLocalAddress && !address.isLoopbackAddress &&
                    !address.isLinkLocalAddress && !address.isSiteLocalAddress &&
                    !address.isMulticastAddress
            }
        } catch (_: Exception) { false }
    }
}
