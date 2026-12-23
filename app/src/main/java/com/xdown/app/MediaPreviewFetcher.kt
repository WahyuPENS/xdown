package com.xdown.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.text.Html
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

data class LinkPreviewData(
    val title: String,
    val meta: String,
    val bitmap: Bitmap?,
    val thumbnailUrl: String
)

object MediaPreviewFetcher {

    const val PROBE_PROCESS_ID = "xdown_preview_probe"
    private const val CHROME_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val ogTitleRegex = Regex(
        """<meta[^>]+(?:property|name)=["'](?:og:title|twitter:title)["'][^>]+content=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val ogTitleRevRegex = Regex(
        """<meta[^>]+content=["']([^"']+)["'][^>]+(?:property|name)=["'](?:og:title|twitter:title)["']""",
        RegexOption.IGNORE_CASE
    )
    private val htmlTitleRegex = Regex("""<title[^>]*>([^<]+)</title>""", RegexOption.IGNORE_CASE)
    private val ogImageRegex = Regex(
        """<meta[^>]+(?:property|name)=["'](?:og:image|twitter:image(?::src)?)["'][^>]+content=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val ogImageRevRegex = Regex(
        """<meta[^>]+content=["']([^"']+)["'][^>]+(?:property|name)=["'](?:og:image|twitter:image(?::src)?)["']""",
        RegexOption.IGNORE_CASE
    )

    fun cancelProbe() {
        try {
            YoutubeDL.getInstance().destroyProcessById(PROBE_PROCESS_ID)
        } catch (_: Exception) {}
    }

    fun fetchPreview(
        url: String,
        useBypass: Boolean,
        cookieFile: File,
        allowHeavyProbe: Boolean
    ): LinkPreviewData? {
        val proxyPort = if (useBypass) LocalBypassProxy.ensureStarted() else -1
        val host = Uri.parse(url).host?.removePrefix("www.").orEmpty()

        val fast = fetchOpenGraph(url, host, proxyPort)
        if (fast != null && fast.bitmap != null) {
            return fast
        }

        if (allowHeavyProbe) {
            val deep = fetchViaEngine(url, host, proxyPort, cookieFile)
            if (deep != null) return deep
        }

        return fast
    }

    fun downloadThumbnail(thumbUrl: String, useBypass: Boolean, referer: String = ""): Bitmap? {
        if (!thumbUrl.startsWith("http")) return null
        val proxyPort = if (useBypass) LocalBypassProxy.ensureStarted() else -1
        return loadBitmap(thumbUrl, proxyPort, referer)
    }

    private fun fetchOpenGraph(urlStr: String, host: String, proxyPort: Int): LinkPreviewData? {
        var conn: HttpURLConnection? = null
        return try {
            conn = openWithRedirects(urlStr, proxyPort, urlStr, 5000) ?: return null
            if (conn.responseCode !in 200..299) return null

            val buf = ByteArray(65536)
            val stream = conn.inputStream
            var total = 0
            while (total < buf.size) {
                val n = stream.read(buf, total, buf.size - total)
                if (n <= 0) break
                total += n
            }
            val html = String(buf, 0, total, Charsets.UTF_8)

            val rawTitle = ogTitleRegex.find(html)?.groupValues?.getOrNull(1)
                ?: ogTitleRevRegex.find(html)?.groupValues?.getOrNull(1)
                ?: htmlTitleRegex.find(html)?.groupValues?.getOrNull(1)
                ?: ""
            val title = decodeHtml(rawTitle).trim()
            if (title.isBlank() ||
                title.equals("Just a moment...", true) ||
                title.contains("Attention Required", true) ||
                title.equals("X", true) ||
                title.contains("JavaScript is not available", true)
            ) {
                return null
            }

            val rawImg = ogImageRegex.find(html)?.groupValues?.getOrNull(1)
                ?: ogImageRevRegex.find(html)?.groupValues?.getOrNull(1)
                ?: ""
            val baseFinalUrl = conn.url?.toString() ?: urlStr
            val imgUrl = resolveRelativeUrl(baseFinalUrl, decodeHtml(rawImg).trim())
            val bmp = if (imgUrl.startsWith("http")) loadBitmap(imgUrl, proxyPort, baseFinalUrl) else null

            LinkPreviewData(
                title = title,
                meta = host.ifBlank { "Pratinjau tautan" },
                bitmap = bmp,
                thumbnailUrl = imgUrl
            )
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun fetchViaEngine(
        urlStr: String,
        host: String,
        proxyPort: Int,
        cookieFile: File
    ): LinkPreviewData? {
        return try {
            val req = YoutubeDLRequest(urlStr).apply {
                addOption("--dump-single-json")
                addOption("--no-playlist")
                addOption("--skip-download")
                addOption("--no-warnings")
                addOption("--no-check-certificates")
                addOption("--socket-timeout", "10")
                if (proxyPort > 0) addOption("--proxy", "http://127.0.0.1:$proxyPort")
                if (cookieFile.exists() && cookieFile.length() > 20) {
                    addOption("--cookies", cookieFile.absolutePath)
                }
            }
            val resp = YoutubeDL.getInstance().execute(req, PROBE_PROCESS_ID) { _, _, _ -> }
            val out = resp.out.trim()
            val jsonStart = out.indexOf('{')
            if (jsonStart < 0) return null
            val obj = JSONObject(out.substring(jsonStart))

            val title = obj.optString("title").ifBlank { obj.optString("fulltitle") }.trim()
            val thumb = obj.optString("thumbnail").trim()
            val durationSec = obj.optInt("duration", -1)
            val durStr = formatDuration(durationSec)
            val meta = listOfNotNull(
                durStr.ifBlank { null },
                host.ifBlank { null }
            ).joinToString(" · ")

            if (title.isBlank() && thumb.isBlank()) return null
            val bmp = if (thumb.startsWith("http")) loadBitmap(thumb, proxyPort, urlStr) else null

            LinkPreviewData(
                title = title.ifBlank { host },
                meta = meta.ifBlank { "Siap diunduh" },
                bitmap = bmp,
                thumbnailUrl = thumb
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun loadBitmap(imgUrl: String, proxyPort: Int, referer: String): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = openWithRedirects(imgUrl, proxyPort, referer, 6000) ?: return null
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { it.readBytes() }
            if (bytes.isEmpty()) return null

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while (bounds.outWidth / sample > 480) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun openWithRedirects(
        startUrl: String,
        proxyPort: Int,
        referer: String,
        timeoutMs: Int
    ): HttpURLConnection? {
        var current = startUrl
        for (hop in 0 until 5) {
            val u = URL(current)
            val conn = if (proxyPort > 0) {
                val p = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort))
                u.openConnection(p) as HttpURLConnection
            } else {
                u.openConnection() as HttpURLConnection
            }
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", CHROME_UA)
            if (referer.startsWith("http")) conn.setRequestProperty("Referer", referer)

            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) return null
                current = resolveRelativeUrl(current, loc.trim())
                if (!current.startsWith("http")) return null
                continue
            }
            return conn
        }
        return null
    }

    private fun resolveRelativeUrl(baseUrl: String, candidate: String): String {
        if (candidate.isBlank()) return ""
        if (candidate.startsWith("http://") || candidate.startsWith("https://")) return candidate
        if (candidate.startsWith("//")) return "https:$candidate"
        return try {
            URL(URL(baseUrl), candidate).toString()
        } catch (_: Exception) {
            candidate
        }
    }

    private fun decodeHtml(raw: String): String {
        if (raw.isBlank()) return ""
        return Html.fromHtml(raw, Html.FROM_HTML_MODE_LEGACY).toString()
    }

    private fun formatDuration(seconds: Int): String {
        if (seconds <= 0) return ""
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }
}
