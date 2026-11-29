package com.playcube.urlrouter

import android.app.*
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.os.Build
import android.provider.Settings
import android.util.Log
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

class LinkReceiverService : Service() {
    companion object {
        const val PORT = 8765
        const val CHANNEL = "router_receiver"
        const val PREF_ENABLED = "receiver_enabled"

        fun ensureVlcDefault(context: android.content.Context) {
            val prefs = context.getSharedPreferences("router_settings", MODE_PRIVATE)
            if (!prefs.getBoolean("v2_vlc_default_done", false)) {
                val old = prefs.getString("open_mode", null)
                val update = prefs.edit().putBoolean("v2_vlc_default_done", true)
                if (old == null || old == "ask") update.putString("open_mode", "vlc")
                update.apply()
            }
        }

        fun isEnabled(context: android.content.Context): Boolean =
            context.getSharedPreferences("router_settings", MODE_PRIVATE)
                .getBoolean(PREF_ENABLED, true) // Default ON, including upgrades

        fun startIfEnabled(context: android.content.Context) {
            if (!isEnabled(context)) return
            // Service can be started from the app, after boot, and after updates.
            // Android may restrict boot-time starts on some firmware; an app launch
            // attempts again without altering the saved preference.
            try {
                context.startForegroundService(Intent(context, LinkReceiverService::class.java))
            } catch (e: RuntimeException) {
                android.util.Log.w("tvBOXReceiver", "Foreground receiver start blocked", e)
            }
        }
        fun token(context: android.content.Context): String {
            val prefs = context.getSharedPreferences("router_settings", MODE_PRIVATE)
            val existing = prefs.getString("receiver_token", null)
            if (existing != null) return existing
            val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val created = bytes.joinToString("") { "%02x".format(it) }
            prefs.edit().putString("receiver_token", created).apply()
            return created
        }
    }
    private val running = AtomicBoolean(false)
    private var server: ServerSocket? = null
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "tvBOX Receiver", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(this, 0, Intent(this, InfoActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("tvBOX Receiver")
            .setContentText("Ready for links on local Wi-Fi")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(open).setOngoing(true).build()
        startForeground(1001, notification)
        HlsProxyServer.start()
        running.set(true)
        worker = Thread { serve() }.also { it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isEnabled(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun serve() {
        try {
            ServerSocket(PORT).use { socket ->
                server = socket
                while (running.get()) {
                    val client = try { socket.accept() } catch (_: Exception) { break }
                    Thread { handle(client) }.start()
                }
            }
        } catch (_: Exception) { }
    }

    private fun handle(socket: Socket) {
        socket.use { client ->
            try {
                client.soTimeout = 4000
                val input = client.getInputStream().bufferedReader()
                val request = input.readLine() ?: return
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = input.readLine() ?: return
                    if (line.isEmpty()) break
                    val pos = line.indexOf(':')
                    if (pos > 0) headers[line.substring(0, pos).lowercase()] = line.substring(pos + 1).trim()
                    if (headers.size > 40) return
                }
                val method = request.substringBefore(' ')
                val path = request.substringAfter(' ').substringBefore(' ')
                val expected = token(this)
                val supplied = headers["x-playcube-token"]
                val body: String
                val status: String
                if (method == "GET" && (path == "/" || path.startsWith("/?"))) {
                    val queryToken = try {
                        path.substringAfter('?', "").split('&').mapNotNull {
                            val parts = it.split('=', limit = 2)
                            if (parts.size == 2 && parts[0] == "token") java.net.URLDecoder.decode(parts[1], "UTF-8") else null
                        }.firstOrNull()
                    } catch (_: Exception) { null }
                    val prefill = if (queryToken == expected) expected else ""
                    status = "200 OK"
                    body = """<!doctype html><html><meta name="viewport" content="width=device-width, initial-scale=1"><title>tvBOX Receiver</title><body style="font:18px sans-serif;max-width:560px;margin:40px auto;padding:15px"><h2>Send link to tvBOX</h2><form method="POST" action="/send"><input name="token" value="$prefill" placeholder="TV access token" style="width:100%;padding:12px"><p><input name="url" type="url" placeholder="https://..." required style="width:100%;padding:12px"></p><button style="padding:12px">Send to tvBOX</button></form></body></html>"""
                } else if (method == "POST" && path == "/send") {
                    val length = headers["content-length"]?.toIntOrNull() ?: 0
                    if (length !in 1..8192) { respond(client, "413 Payload Too Large", "Invalid request"); return }
                    val chars = CharArray(length)
                    var n = 0
                    while (n < length) {
                        val read = input.read(chars, n, length - n)
                        if (read < 0) return
                        n += read
                    }
                    val fields = String(chars).split('&').mapNotNull {
                        val parts = it.split('=', limit = 2)
                        if (parts.size != 2) null else java.net.URLDecoder.decode(parts[0], "UTF-8") to java.net.URLDecoder.decode(parts[1], "UTF-8")
                    }.toMap()
                    val url = fields["url"] ?: ""
                    val referer = fields["referer"].orEmpty().take(512)
                    val auth = fields["token"] ?: supplied
                    val uri = Uri.parse(url)
                    if (auth != expected) { respond(client, "403 Forbidden", "Incorrect access token"); return }
                    val isMagnet = url.startsWith("magnet:?xt=urn:btih:", ignoreCase = true)
                    if (url.length > 4096 || (!isMagnet && (uri.scheme?.lowercase() !in listOf("http", "https") || uri.host.isNullOrBlank()))) {
                        respond(client, "400 Bad Request", "Enter a valid HTTP(S) or magnet URL"); return
                    }
                    if (referer.isNotBlank()) {
                        val refUri = Uri.parse(referer)
                        if (refUri.scheme !in listOf("http","https") || refUri.host.isNullOrBlank() || referer.contains("\r") || referer.contains("\n")) {
                            respond(client,"400 Bad Request","Invalid Referer"); return
                        }
                    }
                    val launch = Intent(this, RouterActivity::class.java).apply {
                        action = Intent.ACTION_VIEW
                        data = uri
                        putExtra("link_referer",referer)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    // Persist before attempting background launch. If Google TV blocks
                    // it, launching InfoActivity from the home screen consumes this URL.
                    getSharedPreferences("router_settings", MODE_PRIVATE).edit()
                        .putString("pending_received_url", url).putString("last_received_url", url)
                        .putString("pending_received_referer", referer)
                        .putString("last_received_referer",referer).commit()
                    val overlayAllowed = Settings.canDrawOverlays(this)
                    Log.i("tvBOXReceiver", "Received URL; overlayAllowed=$overlayAllowed; requesting RouterActivity launch")
                    try {
                        startActivity(launch)
                        // No exception does not mean ActivityTaskManager allowed the launch.
                        Log.i("tvBOXReceiver", "startActivity called; check ActivityTaskManager for BAL_BLOCK")
                    } catch (e: Exception) {
                        Log.w("tvBOXReceiver", "Background activity start failed", e)
                    }
                    // Android TV may prohibit background activity starts. A notification
                    // provides a reliable, user-initiated way to open the URL.
                    val pending = PendingIntent.getActivity(this, 1, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                    val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(1002, Notification.Builder(this, CHANNEL)
                        .setContentTitle("Link received — open on tvBOX")
                        .setContentText(uri.host)
                        .setSmallIcon(android.R.drawable.ic_media_play)
                        .setContentIntent(pending).setAutoCancel(true).build())
                    status = "200 OK"
                    body = "Link received. Attempted to open it on tvBOX. If nothing appears, open tvBOX Receiver from the TV home screen."
                } else {
                    status = "404 Not Found"
                    body = "Not found"
                }
                respond(client, status, body, method == "GET" && (path == "/" || path.startsWith("/?")))
            } catch (_: Exception) { }
        }
    }

    private fun respond(client: Socket, status: String, body: String, html: Boolean = false) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        client.getOutputStream().write(("HTTP/1.1 $status\r\nContent-Type: ${if (html) "text/html" else "text/plain"}; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n").toByteArray(Charsets.UTF_8))
        client.getOutputStream().write(bytes)
        client.getOutputStream().flush()
    }

    override fun onDestroy() {
        running.set(false)
        try { server?.close() } catch (_: Exception) { }
        super.onDestroy()
    }
}
