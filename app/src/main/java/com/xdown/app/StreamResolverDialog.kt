package com.xdown.app

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageButton
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean

data class ResolvedMediaResult(
    val targetUrl: String,
    val isDirectStream: Boolean,
    val referer: String,
    val origin: String,
    val userAgent: String,
    val cookiesNetscape: String,
    val pageTitle: String,
    val thumbnailUrl: String
)

class StreamResolverDialog(
    private val context: Context,
    private val pageUrl: String,
    private val useBypass: Boolean,
    private val onResult: (ResolvedMediaResult?) -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val finished = AtomicBoolean(false)
    private var dialog: Dialog? = null
    private var webView: WebView? = null
    private var btnContinueRef: MaterialButton? = null

    @Volatile private var bestStreamUrl: String = ""
    @Volatile private var bestStreamPriority: Int = 0
    @Volatile private var bestReferer: String = pageUrl
    @Volatile private var bestOrigin: String = ""
    @Volatile private var capturedTitle: String = ""
    @Volatile private var capturedThumb: String = ""
    @Volatile private var userAgent: String = ""
    @Volatile private var currentUrl: String = pageUrl
    @Volatile private var targetRootDomain: String = extractRootDomain(Uri.parse(pageUrl).host.orEmpty())

    private var autoFinishRunnable: Runnable? = null
    private var domPollRunnable: Runnable? = null
    private var enableContinueRunnable: Runnable? = null
    private var domPollCount = 0

    private val adBlockedTokens = listOf(
        "doubleclick", "googlesyndication", "googletagmanager", "google-analytics",
        "exoclick", "exosrv", "trafficjunky", "juicyads", "popads", "popcash",
        "propellerads", "adsterra", "hilltopads", "clickadu", "tsyndicate",
        "magsrv", "realsrv", "chaturbate", "stripchat", "bongacams", "livejasmin",
        "bet365", "1xbet", "histats", "mc.yandex", "adsystem", "adserver",
        "adnxs", "outbrain", "taboola", "criteo", "pubmatic", "rubiconproject",
        "stripcdn", "bngpt", "adnium", "ero-advertising", "plugrush"
    )

    private val skipMediaTokens = listOf(
        "preview", "thumb", "trailer", "banner", "teaser", "sprite",
        "vast", "vpaid", "/ad/", "/ads/", "advert", "preroll", "logo", "intro"
    )

    @SuppressLint("SetJavaScriptEnabled")
    fun show() {
        val dlg = Dialog(context)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_resolver, null)
        dlg.setContentView(view)
        dlg.setCancelable(true)
        dlg.setCanceledOnTouchOutside(false)

        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val dm = context.resources.displayMetrics
            setLayout((dm.widthPixels * 0.94f).toInt(), (dm.heightPixels * 0.78f).toInt())
        }

        val tvSub = view.findViewById<TextView>(R.id.tvResolverSub)
        val btnContinue = view.findViewById<MaterialButton>(R.id.btnResolverContinue)
        val btnClose = view.findViewById<ImageButton>(R.id.btnResolverClose)
        val progress = view.findViewById<LinearProgressIndicator>(R.id.resolverProgress)
        val wv = view.findViewById<WebView>(R.id.resolverWebView)
        webView = wv
        dialog = dlg
        btnContinueRef = btnContinue

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(wv, true)

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            userAgentString = userAgentString.replace("; wv", "")
            userAgent = userAgentString
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress >= 100) View.INVISIBLE else View.VISIBLE
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val req = request ?: return false
                val scheme = req.url?.scheme?.lowercase().orEmpty()
                if (scheme != "http" && scheme != "https") return true

                val reqHost = req.url.host?.lowercase().orEmpty()
                if (reqHost.isBlank() || isAdHost(reqHost)) return true

                val reqRoot = extractRootDomain(reqHost)
                val isChallenge = reqHost.contains("cloudflare") ||
                    reqHost.contains("turnstile") ||
                    reqHost.contains("hcaptcha") ||
                    reqHost.contains("recaptcha") ||
                    reqHost.contains("challenges.")

                val isServerRedirect = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && req.isRedirect
                if (req.isForMainFrame) {
                    if (isServerRedirect && !isAdHost(reqHost)) {
                        targetRootDomain = reqRoot
                        return false
                    }
                    if (reqRoot == targetRootDomain || isChallenge) return false
                    return true
                }
                return false
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val req = request ?: return null
                val urlStr = req.url.toString()
                val host = req.url.host?.lowercase().orEmpty()

                if (isAdHost(host)) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }

                val priority = scoreMediaUrl(urlStr)
                if (priority > 0) {
                    val hdrs = req.requestHeaders ?: emptyMap()
                    val ref = hdrs["Referer"] ?: hdrs["referer"] ?: currentUrl
                    val org = hdrs["Origin"] ?: hdrs["origin"] ?: buildOrigin(ref)
                    mainHandler.post {
                        onStreamCandidate(urlStr, priority, ref, org, tvSub)
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (!url.isNullOrBlank()) {
                    currentUrl = url
                    val h = Uri.parse(url).host.orEmpty()
                    if (h.isNotBlank() && !isAdHost(h) && !h.contains("cloudflare")) {
                        targetRootDomain = extractRootDomain(h)
                    }
                }
                btnContinue.isEnabled = true
                inspectDomForMedia(wv, tvSub)
                scheduleDomPolling(wv, tvSub)
            }
        }

        val enableRun = Runnable { if (!finished.get()) btnContinue.isEnabled = true }
        enableContinueRunnable = enableRun
        mainHandler.postDelayed(enableRun, 2500L)

        btnContinue.setOnClickListener {
            val useUrl = if (bestStreamUrl.isNotBlank()) bestStreamUrl else currentUrl
            completeWith(
                ResolvedMediaResult(
                    targetUrl = useUrl,
                    isDirectStream = bestStreamUrl.isNotBlank(),
                    referer = bestReferer.ifBlank { currentUrl },
                    origin = bestOrigin.ifBlank { buildOrigin(currentUrl) },
                    userAgent = userAgent,
                    cookiesNetscape = exportNetscapeCookies(listOf(pageUrl, currentUrl, useUrl)),
                    pageTitle = sanitizeTitle(capturedTitle),
                    thumbnailUrl = capturedThumb
                )
            )
        }

        btnClose.setOnClickListener { completeWith(null) }
        dlg.setOnCancelListener { completeWith(null) }

        dlg.show()
        loadWithOptionalProxy(wv)
    }

    fun dismissIfShowing() {
        completeWith(null)
    }

    fun detachWithoutResult() {
        if (!finished.compareAndSet(false, true)) return
        cleanupViewsOnly()
    }

    private fun loadWithOptionalProxy(wv: WebView) {
        val proxyPort = if (useBypass) LocalBypassProxy.port else -1
        if (useBypass && proxyPort > 0 && WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            try {
                val cfg = ProxyConfig.Builder()
                    .addProxyRule("127.0.0.1:$proxyPort")
                    .addDirect()
                    .build()
                ProxyController.getInstance().setProxyOverride(cfg, ContextCompat.getMainExecutor(context)) {
                    if (!finished.get()) wv.loadUrl(pageUrl)
                }
                return
            } catch (_: Exception) {}
        }
        wv.loadUrl(pageUrl)
    }

    private fun scoreMediaUrl(rawUrl: String): Int {
        val lower = rawUrl.lowercase()
        val cleanPath = lower.substringBefore('?').substringBefore('#')
        if (skipMediaTokens.any { lower.contains(it) }) return 0

        if (cleanPath.endsWith(".m3u8") || lower.contains(".m3u8?")) {
            return when {
                cleanPath.endsWith("playlist.m3u8") || cleanPath.endsWith("master.m3u8") -> 100
                cleanPath.endsWith("index.m3u8") -> 90
                else -> 80
            }
        }
        if (cleanPath.endsWith(".mpd") || lower.contains(".mpd?")) {
            return 75
        }
        if (cleanPath.endsWith(".mp4") || cleanPath.endsWith(".webm")) {
            return 55
        }
        return 0
    }

    private fun onStreamCandidate(
        urlStr: String,
        priority: Int,
        referer: String,
        origin: String,
        tvSub: TextView
    ) {
        if (finished.get()) return
        if (priority >= bestStreamPriority) {
            bestStreamUrl = urlStr
            bestStreamPriority = priority
            bestReferer = referer
            bestOrigin = origin

            val isPlaylist = priority >= 75
            btnContinueRef?.isEnabled = true
            btnContinueRef?.text = "Unduh media"
            tvSub.text = if (isPlaylist) {
                "Aliran media terdeteksi, menyiapkan unduhan..."
            } else {
                "Media terdeteksi, menunggu aliran utama..."
            }

            val delayMs = if (isPlaylist) 1100L else 4000L
            autoFinishRunnable?.let { mainHandler.removeCallbacks(it) }
            val runnable = Runnable {
                if (finished.get()) return@Runnable
                completeWith(
                    ResolvedMediaResult(
                        targetUrl = bestStreamUrl,
                        isDirectStream = true,
                        referer = bestReferer.ifBlank { currentUrl },
                        origin = bestOrigin.ifBlank { buildOrigin(currentUrl) },
                        userAgent = userAgent,
                        cookiesNetscape = exportNetscapeCookies(listOf(pageUrl, currentUrl, bestStreamUrl)),
                        pageTitle = sanitizeTitle(capturedTitle),
                        thumbnailUrl = capturedThumb
                    )
                )
            }
            autoFinishRunnable = runnable
            mainHandler.postDelayed(runnable, delayMs)
        }
    }

    private fun scheduleDomPolling(wv: WebView, tvSub: TextView) {
        domPollRunnable?.let { mainHandler.removeCallbacks(it) }
        val poll = object : Runnable {
            override fun run() {
                if (finished.get() || bestStreamPriority >= 75 || domPollCount >= 22) return
                inspectDomForMedia(wv, tvSub)
                mainHandler.postDelayed(this, 1400L)
            }
        }
        domPollRunnable = poll
        mainHandler.postDelayed(poll, 1000L)
    }

    private fun isChallengeTitle(title: String): Boolean {
        val lower = title.lowercase()
        return lower.isBlank() ||
            lower.contains("just a moment") ||
            lower.contains("attention required") ||
            lower.contains("checking your browser") ||
            lower.contains("cloudflare")
    }

    private fun inspectDomForMedia(wv: WebView, tvSub: TextView) {
        val js = """
            (function(){
                var out = {title: document.title || '', thumb: '', urls: []};
                var og = document.querySelector('meta[property="og:image"], meta[name="twitter:image"]');
                if (og && og.content) out.thumb = og.content;

                try {
                    if (typeof source === 'string' && source.indexOf('http') === 0) out.urls.push(source);
                    if (typeof hlsUrl === 'string' && hlsUrl.indexOf('http') === 0) out.urls.push(hlsUrl);
                    if (typeof videoUrl === 'string' && videoUrl.indexOf('http') === 0) out.urls.push(videoUrl);
                    if (window.hls && window.hls.url && window.hls.url.indexOf('http') === 0) out.urls.push(window.hls.url);
                } catch(e){}

                var videos = document.querySelectorAll('video');
                for (var i = 0; i < videos.length; i++) {
                    try { videos[i].muted = true; } catch(e){}
                    if (videos[i].currentSrc && videos[i].currentSrc.indexOf('http') === 0) out.urls.push(videos[i].currentSrc);
                    if (videos[i].src && videos[i].src.indexOf('http') === 0) out.urls.push(videos[i].src);
                    if (videos[i].poster && !out.thumb) out.thumb = videos[i].poster;
                    var srcs = videos[i].querySelectorAll('source');
                    for (var j = 0; j < srcs.length; j++) {
                        if (srcs[j].src && srcs[j].src.indexOf('http') === 0) out.urls.push(srcs[j].src);
                    }
                    try { if (videos[i].paused) { var p = videos[i].play(); if (p && p.catch) p.catch(function(){}); } } catch(e){}
                }

                if (window.performance && performance.getEntriesByType) {
                    var res = performance.getEntriesByType('resource');
                    for (var k = 0; k < res.length; k++) {
                        var n = res[k].name || '';
                        if (n.indexOf('.m3u8') !== -1 || n.indexOf('.mpd') !== -1) out.urls.push(n);
                    }
                }

                if (out.urls.length === 0 && document.documentElement) {
                    try {
                        var html = document.documentElement.innerHTML.replace(/\\\//g, '/');
                        var matches = html.match(/https?:\/\/[^"'\s<>\\]+\.m3u8(?:\?[^"'\s<>\\]*)?/gi);
                        if (matches) {
                            for (var m = 0; m < matches.length && m < 5; m++) out.urls.push(matches[m]);
                        }
                    } catch(e){}
                }

                return JSON.stringify(out);
            })();
        """.trimIndent()

        try {
            wv.evaluateJavascript(js) { raw ->
                if (finished.get() || raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
                try {
                    val unquoted = JSONObject("{\"v\":$raw}").optString("v")
                    val obj = JSONObject(unquoted)
                    val title = obj.optString("title").trim()
                    if (isChallengeTitle(title)) {
                        if (bestStreamPriority == 0) {
                            tvSub.text = "Selesaikan verifikasi di bawah bila diminta"
                        }
                    } else {
                        capturedTitle = title
                        domPollCount++
                        if (bestStreamPriority == 0) {
                            tvSub.text = "Mencari aliran media..."
                        }
                    }

                    val thumb = obj.optString("thumb").trim()
                    if (thumb.startsWith("http") && capturedThumb.isBlank()) {
                        capturedThumb = thumb
                    }
                    val urls = obj.optJSONArray("urls")
                    if (urls != null) {
                        for (i in 0 until urls.length()) {
                            val u = urls.optString(i)
                            val score = scoreMediaUrl(u)
                            if (score > 0) {
                                onStreamCandidate(u, score, currentUrl, buildOrigin(currentUrl), tvSub)
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    private fun cleanupViewsOnly() {
        mainHandler.post {
            autoFinishRunnable?.let { mainHandler.removeCallbacks(it) }
            domPollRunnable?.let { mainHandler.removeCallbacks(it) }
            enableContinueRunnable?.let { mainHandler.removeCallbacks(it) }

            try {
                webView?.apply {
                    stopLoading()
                    loadUrl("about:blank")
                    (parent as? ViewGroup)?.removeView(this)
                    destroy()
                }
            } catch (_: Exception) {}
            webView = null
            btnContinueRef = null

            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                    ProxyController.getInstance().clearProxyOverride(ContextCompat.getMainExecutor(context)) {}
                }
            } catch (_: Exception) {}

            try { dialog?.dismiss() } catch (_: Exception) {}
            dialog = null
        }
    }

    private fun completeWith(result: ResolvedMediaResult?) {
        if (!finished.compareAndSet(false, true)) return
        cleanupViewsOnly()
        mainHandler.post { onResult(result) }
    }

    private fun exportNetscapeCookies(urls: List<String>): String {
        val cm = CookieManager.getInstance()
        cm.flush()
        val sb = StringBuilder()
        sb.append("# Netscape HTTP Cookie File\n\n")
        val written = HashSet<String>()

        for (u in urls.distinct()) {
            if (!u.startsWith("http")) continue
            val host = Uri.parse(u).host?.lowercase().orEmpty()
            if (host.isBlank()) continue
            val root = extractRootDomain(host)
            val domainField = ".$root"
            val rawCookie = cm.getCookie(u) ?: continue
            rawCookie.split(";").forEach { pair ->
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    val key = pair.substring(0, idx).trim()
                    val value = pair.substring(idx + 1).trim()
                    val dedup = "$domainField|$key"
                    if (key.isNotEmpty() && value.isNotEmpty() && written.add(dedup)) {
                        sb.append("$domainField\tTRUE\t/\tTRUE\t2147483647\t$key\t$value\n")
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun isAdHost(host: String): Boolean {
        if (host.isBlank()) return false
        return adBlockedTokens.any { host.contains(it) }
    }

    private fun extractRootDomain(host: String): String {
        val clean = host.lowercase().removePrefix("www.")
        val parts = clean.split('.')
        return if (parts.size >= 2) "${parts[parts.size - 2]}.${parts[parts.size - 1]}" else clean
    }

    private fun buildOrigin(urlStr: String): String {
        return try {
            val u = Uri.parse(urlStr)
            if (!u.scheme.isNullOrBlank() && !u.host.isNullOrBlank()) "${u.scheme}://${u.host}" else ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun sanitizeTitle(raw: String): String {
        return raw
            .replace("%", "")
            .replace(Regex("[\\\\/:*?\"<>|]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim(' ', '.', '_')
            .take(55)
    }
}
