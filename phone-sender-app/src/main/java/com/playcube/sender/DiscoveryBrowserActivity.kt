package com.playcube.sender

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Message
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import android.widget.*
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Browses the real source page and captures outgoing HTTP(S) media requests.
 * Cannot reliably inspect blob:/MSE/DRM media; never disables SSL validation.
 */
class DiscoveryBrowserActivity : Activity() {
    private lateinit var browser: WebView
    private lateinit var status: TextView
    private lateinit var urlField: EditText
    private lateinit var list: LinearLayout
    private lateinit var adSwitch: CheckBox
    private val found = linkedMapOf<String, String>()
    @Volatile private var pageUrl: String = ""
    private var updatingAdblockToggle = false
    private val worker = Executors.newSingleThreadExecutor()

    private fun dp(n: Int) = (n * resources.displayMetrics.density + .5f).toInt()
    private fun label(value: String, size: Float = 14f) = TextView(this).apply {
        text = value; textSize = size; setTextColor(Color.WHITE)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(7,18,32))
        }
        val toolbar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(8),dp(8),dp(8),dp(8)) }
        urlField = EditText(this).apply {
            hint = "https://video-site.example/page"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            setText(intent.getStringExtra("page_url").orEmpty())
        }
        toolbar.addView(urlField, LinearLayout.LayoutParams(0,dp(52),1f))
        toolbar.addView(Button(this).apply {
            text = "Go"
            setOnClickListener {
                val input = urlField.text.toString().trim()
                if (input.startsWith("http://") || input.startsWith("https://")) browser.loadUrl(input)
            }
        })
        layout.addView(toolbar)
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), 0)
        }
        adSwitch = CheckBox(this).apply {
            text = "AdBlock"
            setTextColor(Color.WHITE)
            isChecked = RefererManager.adblockFor(this@DiscoveryBrowserActivity, intent.getStringExtra("page_url").orEmpty())
            setOnCheckedChangeListener { _, checked ->
                if (!updatingAdblockToggle) {
                    RefererManager.setAdblockFor(this@DiscoveryBrowserActivity, pageUrl, checked)
                    status.text = if (checked) "AdBlock on for this site. Reload if needed." else "Ads allowed on this site. Reload if needed."
                }
            }
        }
        controls.addView(adSwitch)
        controls.addView(Button(this).apply {
            text = "Videos"
            setOnClickListener { showCandidates() }
        })
        layout.addView(controls)
        status = label("Open a page and press Play once to discover video streams.", 12f).apply {
            setPadding(dp(12),dp(4),dp(12),dp(8))
            setTextColor(Color.rgb(148,190,233))
        }
        layout.addView(status)
        browser = WebView(this)
        browser.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = true
            loadWithOverviewMode = true
            useWideViewPort = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
        }
        CookieManager.getInstance().setAcceptCookie(true)
        browser.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean = false
        }
        browser.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                if (!url.isNullOrBlank()) {
                    pageUrl = url
                    urlField.setText(url)
                    updatingAdblockToggle = true
                    adSwitch.isChecked = RefererManager.adblockFor(this@DiscoveryBrowserActivity, url)
                    updatingAdblockToggle = false
                }
            }
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val scheme = request?.url?.scheme ?: return true
                return scheme != "https" && scheme != "http"
            }
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val target = request?.url?.toString() ?: return null
                val headers = request.requestHeaders
                val explicit = headers.entries.firstOrNull { it.key.equals("referer", true) }?.value
                val referer = explicit ?: pageUrl
                if (isMediaCandidate(target)) {
                    runOnUiThread { rememberCandidate(target, referer) }
                    return null // Let WebView make its original media request.
                }
                if (RefererManager.adblockFor(this@DiscoveryBrowserActivity, pageUrl) && AdDomains.blocked(this@DiscoveryBrowserActivity, target)) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                return null
            }
        }
        layout.addView(browser, LinearLayout.LayoutParams(-1,0,1f))
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12),dp(4),dp(12),dp(4))
        }
        layout.addView(list)
        setContentView(layout)
        worker.execute { AdDomains.refreshIfNeeded(this) }
        val initial = intent.getStringExtra("page_url")
        if (initial?.startsWith("http") == true) browser.loadUrl(initial)
    }

    private fun isMediaCandidate(url: String): Boolean {
        val u = url.substringBefore('?').lowercase()
        return u.endsWith(".m3u8") || u.endsWith("master.txt") ||
            u.endsWith(".mp4") || u.endsWith(".mkv") || u.contains("/playlist.m3u8")
    }

    private fun rememberCandidate(url: String, referer: String) {
        if (found.containsKey(url)) return
        if (found.size >= 25) found.remove(found.keys.first())
        found[url] = referer
        status.text = "Found " + found.size + " video URL(s). Tap one to send."
        showRecentCandidate()
    }

    private fun showRecentCandidate() {
        list.removeAllViews()
        val latest = found.entries.lastOrNull() ?: return
        val abbreviated = latest.key.substringBefore('?').takeLast(72)
        list.addView(Button(this).apply {
            text = "Send detected: " + abbreviated
            isAllCaps = false
            setOnClickListener { sendCandidate(latest.key, latest.value) }
        }, LinearLayout.LayoutParams(-1,dp(58)))
    }

    private fun showCandidates() {
        if (found.isEmpty()) {
            AlertDialog.Builder(this).setMessage("No media requests captured yet. Press Play inside the web player.").setPositiveButton("OK",null).show()
            return
        }
        val options = found.keys.toList()
        AlertDialog.Builder(this).setTitle("Detected video URLs")
            .setItems(options.map { it.substringBefore('?').takeLast(100) }.toTypedArray()) { _, i ->
                sendCandidate(options[i], found[options[i]].orEmpty())
            }.setNegativeButton("Cancel",null).show()
    }

    private fun sendCandidate(url: String, captured: String) {
        val next = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("link_url", url)
            putExtra("link_referer", captured)
        }
        startActivity(next)
        finish()
    }

    override fun onBackPressed() {
        if (browser.canGoBack()) browser.goBack() else super.onBackPressed()
    }
    override fun onDestroy() {
        browser.destroy()
        worker.shutdownNow()
        super.onDestroy()
    }
}

object AdDomains {
    private val defaults = setOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "adnxs.com", "popads.net", "popcash.net", "propellerads.com",
        "exoclick.com", "trafficjunky.net", "taboola.com", "outbrain.com",
        "adsterra.com", "onclickads.net", "startappservice.com"
    )
    @Volatile private var domains: Set<String> = defaults
    private const val HOSTS_URL = "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts"

    fun blocked(context: android.content.Context, url: String): Boolean {
        val u = try { android.net.Uri.parse(url) } catch (_: Exception) { return false }
        val host = u.host?.lowercase() ?: return false
        if (RefererManager.looksLikePlaylist(url)) return false
        val active = domains
        var check = host
        while (true) {
            if (active.contains(check)) return true
            val dot = check.indexOf('.')
            if (dot < 0) return false
            check = check.substring(dot + 1)
        }
    }

    fun refreshIfNeeded(context: android.content.Context) {
        val file = java.io.File(context.filesDir, "adhosts.txt")
        if (file.exists()) readFile(file)
        val prefs = RefererManager.settings(context)
        if (System.currentTimeMillis() - prefs.getLong("adhosts_updated", 0L) < 7L*24*60*60*1000) return
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(HOSTS_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout=6000; readTimeout=6000
            }
            if (connection.responseCode != 200) return
            val parsed = HashSet(defaults)
            connection.inputStream.bufferedReader().useLines { lines ->
                lines.take(150000).forEach { line ->
                    val tokens = line.trim().split(Regex("\\s+"))
                    if (tokens.size >= 2 && (tokens[0]=="0.0.0.0" || tokens[0]=="127.0.0.1")) {
                        val host=tokens[1].lowercase()
                        if (host.contains('.') && host.length < 130 && host != "localhost" && !host.contains('/')) parsed.add(host)
                    }
                }
            }
            if (parsed.size > 100) {
                file.writeText(parsed.joinToString("\n"))
                domains = parsed
                prefs.edit().putLong("adhosts_updated", System.currentTimeMillis()).apply()
            }
        } catch (_: Exception) { }
        finally { connection?.disconnect() }
    }

    private fun readFile(file: java.io.File) {
        try { domains = defaults + file.readLines().filter { it.length in 3..130 }.toSet() }
        catch (_: Exception) { }
    }
}
