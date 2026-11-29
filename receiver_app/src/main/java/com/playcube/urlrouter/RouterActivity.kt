package com.playcube.urlrouter

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.view.View
import android.view.ViewGroup

class RouterActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("router_settings", MODE_PRIVATE) }
    private var playbackUri: Uri? = null

    private data class Player(val id: String, val label: String, val packageName: String)
    private data class AppChoice(val target: String, val label: String, val packageName: String)

    private val knownPlayers = listOf(
        Player("vlc", "VLC", "org.videolan.vlc"),
        Player("mpv", "mpv-android", "is.xyz.mpv"),
        Player("just", "Just+ Player", "pl.waskysoft.player")
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LinkReceiverService.ensureVlcDefault(this)
        val uri = intent?.data ?: run { finish(); return }
        // Clear a pending link when the matching URL actually reaches RouterActivity.
        // This avoids replaying links that launched successfully in the background.
        val savedUrl = prefs.getString("pending_received_url", null)
        val referer = intent.getStringExtra("link_referer") ?: if (savedUrl == uri.toString()) prefs.getString("pending_received_referer", null) else null
        if (savedUrl == uri.toString()) {
            prefs.edit().remove("pending_received_url").remove("pending_received_referer").commit()
        }
        if (TorrentBridge.isTorrentLink(uri.toString())) { prepareTorrent(uri.toString()); return }
        if (uri.scheme?.lowercase() !in listOf("http", "https")) { finish(); return }
        if (!referer.isNullOrBlank()) playbackUri = HlsProxyServer.playback(uri.toString(),referer)
        when (prefs.getString("open_mode", "vlc")) {
            "ask" -> showAppDialog(uri)
            "preferred" -> {
                val preferred = prefs.getString("preferred_app", null)
                if (preferred == null || !openAppChoice(preferred, uri)) showAppDialog(uri)
            }
            "vlc" -> {
                if (launchPlayer("vlc", uri)) finish() else showAppDialog(uri)
            }
            "browser" -> launchBrowser(uri)
            else -> openAutomatically(uri)
        }
    }

    private fun prepareTorrent(link: String) {
        val spinner = android.widget.ProgressBar(this).apply { isIndeterminate = true }
        val loading = AlertDialog.Builder(this).setTitle("Preparing torrent on tvBOX")
            .setMessage("Getting torrent metadata and video files…")
            .setView(spinner)
            .setNegativeButton("Cancel") { _, _ -> finish() }.create()
        loading.show()
        Thread {
            try {
                val prepared = TorrentBridge.prepare(this, link)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    loading.dismiss()
                    val items = prepared.videos
                    if (items.size == 1) playTorrentVideo(prepared, items.first())
                    else AlertDialog.Builder(this).setTitle("Choose torrent video")
                        .setItems(items.map { it.path.substringAfterLast('/') }.toTypedArray()) { _, i ->
                            playTorrentVideo(prepared,items[i])
                        }.setNegativeButton("Cancel") { _,_ -> finish() }
                        .setOnCancelListener { finish() }.show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    loading.dismiss()
                    AlertDialog.Builder(this).setTitle("Torrent unavailable")
                        .setMessage(e.message ?: "TorrentServer unavailable.")
                        .setPositiveButton("OK") { _,_ -> finish() }.show()
                }
            }
        }.start()
    }

    private fun playTorrentVideo(prepared: TorrentBridge.Prepared, file: TorrentBridge.Video) {
        playbackUri = null
        val stream = TorrentBridge.playUrl(prepared,file)
        when (prefs.getString("open_mode","vlc")) {
            "vlc" -> if (launchPlayer("vlc", stream)) finish() else showAppDialog(stream)
            "preferred" -> {
                val p = prefs.getString("preferred_app",null)
                if (p == null || !openAppChoice(p,stream)) showAppDialog(stream) else finish()
            }
            else -> showAppDialog(stream)
        }
    }

    private fun openAutomatically(uri: Uri) {
        val path = uri.path?.lowercase().orEmpty()
        if (!(path.endsWith(".m3u8") || path.endsWith("master.txt"))) {
            launchBrowser(uri)
            return
        }
        val players = availablePlayers(uri)
        val saved = prefs.getString("default_player", null)
        if (saved != null && players.any { it.id == saved } && launchPlayer(saved, uri)) {
            finish()
        } else {
            showPlayerDialog(uri, players)
        }
    }

    private fun availablePlayers(uri: Uri): List<Player> {
        val pm = packageManager
        val found = linkedMapOf<String, Player>()
        // Preserve the known, tested launch paths even when a player does not
        // advertise HLS intent filters.
        for (p in knownPlayers) {
            try {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(p.packageName, 0)
                found[p.id] = p
            } catch (_: android.content.pm.PackageManager.NameNotFoundException) { }
        }
        // Discover other installed applications that advertise HLS/video support.
        val probes = listOf("application/vnd.apple.mpegurl", "video/*")
        for (mime in probes) {
            val probe = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            @Suppress("DEPRECATION")
            val matches = pm.queryIntentActivities(probe, 0)
            for (match in matches) {
                val pkg = match.activityInfo?.packageName ?: continue
                if (pkg == packageName || pkg in BrowserApps.installed(this).map { it.packageName } || found.values.any { it.packageName == pkg }) continue
                found[pkg] = Player(pkg, match.loadLabel(pm).toString(), pkg)
            }
        }
        return found.values.toList()
    }


    // A unified chooser for *all* received HTTP(S) links, including extensionless streams.
    // Keeping browsers and media players together avoids guessing the URL's content type.
    private fun showAppDialog(uri: Uri) {
        val browsers = BrowserApps.installed(this)
        val browserPackages = browsers.map { it.packageName }.toSet()
        val options = availablePlayers(uri)
            .filterNot { it.packageName in browserPackages }
            .map { AppChoice("player:${it.id}", "${it.label} (media player)", it.packageName) } +
            browsers.map { AppChoice("browser:${it.packageName}", "${it.label} (browser)", it.packageName) }

        if (options.isEmpty()) {
            AlertDialog.Builder(this)
                .setMessage("No compatible browser or media player found.")
                .setPositiveButton("OK") { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .show()
            return
        }

        val remember = CheckBox(this).apply {
            text = "Always use selected app"
            setPadding(24, 12, 24, 12)
            isFocusable = true
        }

        val adapter = object : ArrayAdapter<AppChoice>(this, android.R.layout.simple_list_item_1, options) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val option = options[position]
                val row = LinearLayout(this@RouterActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(24, 12, 24, 12)
                    minimumHeight = 72
                }
                row.addView(ImageView(this@RouterActivity).apply {
                    try { setImageDrawable(packageManager.getApplicationIcon(option.packageName)) }
                    catch (_: Exception) { setImageResource(android.R.drawable.ic_media_play) }
                    layoutParams = LinearLayout.LayoutParams(48, 48).apply { rightMargin = 20 }
                })
                row.addView(TextView(this@RouterActivity).apply {
                    text = option.label
                    textSize = 18f
                })
                return row
            }
        }

        AlertDialog.Builder(this)
            .setTitle("Open link with")
            .setAdapter(adapter) { _, which ->
                val option = options[which]
                if (openAppChoice(option.target, uri)) {
                    if (remember.isChecked) {
                        prefs.edit()
                            .putString("open_mode", "preferred")
                            .putString("preferred_app", option.target)
                            .apply()
                    }
                    finish()
                } else {
                    showAppDialog(uri)
                }
            }
            .setView(remember)
            .setNegativeButton("Cancel") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun openAppChoice(target: String, uri: Uri): Boolean {
        return when {
            target.startsWith("browser:") -> {
                val pkg = target.removePrefix("browser:")
                if (BrowserApps.installed(this).none { it.packageName == pkg }) false
                else openBrowser(uri, pkg)
            }
            target.startsWith("player:") -> {
                val id = target.removePrefix("player:")
                if (availablePlayers(uri).none { it.id == id }) false
                else launchPlayer(id, uri)
            }
            else -> false
        }
    }

    private fun showPlayerDialog(uri: Uri, players: List<Player>) {
        if (players.isEmpty()) {
            AlertDialog.Builder(this)
                .setMessage("No compatible video player found.")
                .setPositiveButton("OK") { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .show()
            return
        }
        val remember = CheckBox(this).apply {
            text = "Always use selected player"
            setPadding(24, 12, 24, 12)
            isFocusable = true
        }
        val adapter = object : ArrayAdapter<Player>(this, android.R.layout.simple_list_item_1, players) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = LinearLayout(this@RouterActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(24, 12, 24, 12)
                    minimumHeight = 72
                }
                val player = players[position]
                val icon = ImageView(this@RouterActivity).apply {
                    try { setImageDrawable(packageManager.getApplicationIcon(player.packageName)) }
                    catch (_: Exception) { setImageResource(android.R.drawable.ic_media_play) }
                    layoutParams = LinearLayout.LayoutParams(48, 48).apply { rightMargin = 20 }
                }
                row.addView(icon)
                row.addView(TextView(this@RouterActivity).apply {
                    text = player.label + if (player.id == "just" && uri.path?.endsWith("master.txt") == true) " (master.txt may fail)" else ""
                    textSize = 18f
                })
                return row
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Open video with")
            .setAdapter(adapter) { dialog, which ->
                val p = players[which]
                if (launchPlayer(p.id, uri)) {
                    if (remember.isChecked) prefs.edit().putString("default_player", p.id).apply()
                    dialog.dismiss()
                    finish()
                }
            }
            .setView(remember)
            .setNegativeButton("Cancel") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun launchPlayer(id: String, uri: Uri): Boolean {
        val actual = playbackUri ?: uri
        val path = uri.path?.lowercase().orEmpty()
        val mime = if (path.endsWith(".m3u8") || path.endsWith("master.txt")) {
            "application/vnd.apple.mpegurl"
        } else {
            "video/*"
        }
        val playerIntent = Intent(Intent.ACTION_VIEW).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            when (id) {
                "vlc" -> setClassName("org.videolan.vlc", "org.videolan.vlc.StartActivity")
                "mpv" -> setPackage("is.xyz.mpv")
                "just" -> setClassName("pl.waskysoft.player", "com.brouken.player.PlayerActivity")
                else -> setPackage(id)
            }
            setDataAndType(actual, mime)
        }
        return try {
            startActivity(playerIntent)
            true
        } catch (e: Exception) {
            android.widget.Toast.makeText(this, "Cannot open player: ${e.javaClass.simpleName}", android.widget.Toast.LENGTH_LONG).show()
            false
        }
    }

    private fun launchBrowser(uri: Uri) {
        val browsers = BrowserApps.installed(this)
        val choice = prefs.getString("browser_choice", "default") ?: "default"
        if (choice == "ask") {
            showBrowserDialog(uri, browsers)
            return
        }
        val selected = if (choice == "default") {
            BrowserApps.systemDefault(this, browsers)
        } else {
            browsers.firstOrNull { it.packageName == choice }
        }
        if (selected != null && openBrowser(uri, selected.packageName)) return
        // No default browser, or saved browser was uninstalled: ask rather than
        // allowing Android to route the link back into this activity.
        showBrowserDialog(uri, browsers)
    }

    private fun openBrowser(uri: Uri, browserPackage: String): Boolean {
        if (browserPackage == packageName) return false
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                setPackage(browserPackage)
            })
            finish()
            true
        } catch (_: Exception) {
            Toast.makeText(this, "Cannot open browser", Toast.LENGTH_LONG).show()
            false
        }
    }

    private fun showBrowserDialog(uri: Uri, browsers: List<BrowserApps.Browser>) {
        if (browsers.isEmpty()) {
            AlertDialog.Builder(this).setMessage("No compatible browser found.")
                .setPositiveButton("OK") { _, _ -> finish() }
                .setOnCancelListener { finish() }.show()
            return
        }
        val remember = CheckBox(this).apply {
            text = "Always use selected browser"
            setPadding(24, 12, 24, 12)
            isFocusable = true
        }
        val adapter = object : ArrayAdapter<BrowserApps.Browser>(this, android.R.layout.simple_list_item_1, browsers) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = LinearLayout(this@RouterActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(24, 12, 24, 12)
                    minimumHeight = 72
                }
                val browser = browsers[position]
                row.addView(ImageView(this@RouterActivity).apply {
                    try { setImageDrawable(packageManager.getApplicationIcon(browser.packageName)) }
                    catch (_: Exception) { setImageResource(android.R.drawable.ic_menu_view) }
                    layoutParams = LinearLayout.LayoutParams(48, 48).apply { rightMargin = 20 }
                })
                row.addView(TextView(this@RouterActivity).apply {
                    text = browser.label
                    textSize = 18f
                })
                return row
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Open website with")
            .setAdapter(adapter) { _, which ->
                val browser = browsers[which]
                if (openBrowser(uri, browser.packageName) && remember.isChecked) {
                    prefs.edit().putString("browser_choice", browser.packageName).apply()
                }
            }
            .setView(remember)
            .setNegativeButton("Cancel") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }
}
