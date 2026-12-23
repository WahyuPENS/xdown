package com.xdown.app

import android.net.Uri
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.ByteBuffer
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class LocalHlsSession(
    val playlistUrl: String,
    private val server: LocalHlsFileServer
) : Closeable {
    override fun close() {
        server.close()
    }
}

class LocalHlsFileServer(private val rootDir: File) : Closeable {

    private val srv = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = true

    val port: Int = srv.localPort

    init {
        pool.execute {
            while (running && !srv.isClosed) {
                try {
                    val sock = srv.accept()
                    pool.execute { handle(sock) }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }
    }

    private fun handle(sock: Socket) {
        try {
            sock.soTimeout = 15000
            val input = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()

            val reqLines = readHeaders(input)
            val firstLine = reqLines.firstOrNull() ?: return
            val parts = firstLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val name = parts[1].substringBefore('?').trimStart('/')

            if (name.contains("..") || name.contains('/')) {
                out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }

            val target = File(rootDir, name)
            if (!target.exists() || !target.isFile) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }

            val totalLen = target.length()
            val contentType = when {
                name.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
                name.endsWith(".mp4") || name.endsWith(".m4s") -> "video/mp4"
                else -> "video/mp2t"
            }

            val rangeHdr = reqLines.firstOrNull { it.lowercase().startsWith("range:") }
                ?.substringAfter(':')
                ?.trim()
                .orEmpty()

            var start = 0L
            var end = (totalLen - 1).coerceAtLeast(0L)
            var partial = false

            if (rangeHdr.startsWith("bytes=") && totalLen > 0) {
                val spec = rangeHdr.removePrefix("bytes=").substringBefore(',')
                val dash = spec.indexOf('-')
                if (dash >= 0) {
                    val sStr = spec.substring(0, dash).trim()
                    val eStr = spec.substring(dash + 1).trim()
                    if (sStr.isNotEmpty()) {
                        start = sStr.toLongOrNull()?.coerceIn(0L, totalLen - 1) ?: 0L
                        end = eStr.toLongOrNull()?.coerceIn(start, totalLen - 1) ?: (totalLen - 1)
                        partial = true
                    }
                }
            }

            val sendLen = if (totalLen == 0L) 0L else (end - start + 1)
            val hdr = StringBuilder()
            if (partial) {
                hdr.append("HTTP/1.1 206 Partial Content\r\n")
                hdr.append("Content-Range: bytes $start-$end/$totalLen\r\n")
            } else {
                hdr.append("HTTP/1.1 200 OK\r\n")
            }
            hdr.append("Content-Type: $contentType\r\n")
            hdr.append("Accept-Ranges: bytes\r\n")
            hdr.append("Content-Length: $sendLen\r\n")
            hdr.append("Connection: close\r\n\r\n")
            out.write(hdr.toString().toByteArray(Charsets.ISO_8859_1))

            if (method != "HEAD" && sendLen > 0) {
                RandomAccessFile(target, "r").use { raf ->
                    raf.seek(start)
                    val buf = ByteArray(32768)
                    var rem = sendLen
                    while (rem > 0) {
                        val toRead = minOf(buf.size.toLong(), rem).toInt()
                        val n = raf.read(buf, 0, toRead)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        rem -= n
                    }
                }
            }
            out.flush()
        } catch (_: Exception) {
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun readHeaders(input: BufferedInputStream): List<String> {
        val out = ByteArrayOutputStream()
        var state = 0
        while (out.size() < 16384) {
            val b = input.read()
            if (b == -1) break
            out.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> break
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return String(out.toByteArray(), Charsets.ISO_8859_1).split("\r\n")
    }

    override fun close() {
        running = false
        try { srv.close() } catch (_: Exception) {}
        pool.shutdownNow()
    }
}

object NativeHlsDownloader {

    private data class HlsVariant(val url: String, val height: Int, val bandwidth: Long)
    private data class HlsKey(val method: String, val uri: String, val ivHex: String)
    private data class HlsSegment(
        val index: Int,
        val mediaSeq: Long,
        val url: String,
        val duration: Double,
        val key: HlsKey?,
        val fileName: String
    )

    private val resRegex = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)
    private val bwRegex = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
    private val methodRegex = Regex("""METHOD=([^,\s]+)""", RegexOption.IGNORE_CASE)
    private val uriRegex = Regex("URI=\"([^\"]+)\"", RegexOption.IGNORE_CASE)
    private val ivRegex = Regex("""IV=0x([0-9a-fA-F]+)""", RegexOption.IGNORE_CASE)

    private val activeConnections = Collections.newSetFromMap(ConcurrentHashMap<HttpURLConnection, Boolean>())

    fun cancelActive() {
        val snapshot = activeConnections.toList()
        activeConnections.clear()
        snapshot.forEach { conn ->
            try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    fun prepareLocalHls(
        m3u8Url: String,
        workDir: File,
        quality: QualityMode,
        proxyPort: Int,
        useTurbo: Boolean,
        referer: String,
        origin: String,
        userAgent: String,
        cookiesNetscape: String,
        isCancelled: () -> Boolean,
        onProgress: (pct: Int, status: String) -> Unit,
        onSpeedKbps: (kbps: Float) -> Unit,
        onLog: (msg: String) -> Unit
    ): LocalHlsSession {
        workDir.mkdirs()

        onLog("Memuat daftar aliran lewat jalur browser native...")
        val (firstFinalUrl, firstBytes) = fetchWithRetry(
            urlStr = m3u8Url,
            proxyPort = proxyPort,
            referer = referer,
            origin = origin,
            userAgent = userAgent,
            cookiesNetscape = cookiesNetscape,
            isCancelled = isCancelled,
            maxAttempts = 3
        )
        var playlistUrl = firstFinalUrl
        var playlistText = String(firstBytes, Charsets.UTF_8)

        if (!playlistText.contains("#EXTM3U")) {
            throw Exception("Respons bukan daftar putar media yang valid.")
        }

        if (playlistText.contains("#EXT-X-STREAM-INF")) {
            val variants = parseMasterVariants(playlistText, playlistUrl)
            if (variants.isNotEmpty()) {
                val chosen = pickVariant(variants, quality)
                val label = if (chosen.height > 0) "${chosen.height}p" else "terbaik"
                onLog("Memilih kualitas $label...")
                val (varFinalUrl, varBytes) = fetchWithRetry(
                    urlStr = chosen.url,
                    proxyPort = proxyPort,
                    referer = referer,
                    origin = origin,
                    userAgent = userAgent,
                    cookiesNetscape = cookiesNetscape,
                    isCancelled = isCancelled,
                    maxAttempts = 3
                )
                playlistUrl = varFinalUrl
                playlistText = String(varBytes, Charsets.UTF_8)
            }
        }

        val lines = playlistText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        var mediaSeq = 0L
        var targetDuration = 10
        var initMapUrl = ""
        var currentKey: HlsKey? = null
        var pendingDuration = 6.0

        val segments = ArrayList<HlsSegment>()
        for (line in lines) {
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSeq = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-TARGETDURATION:") -> {
                    targetDuration = line.substringAfter(':').trim().toIntOrNull() ?: 10
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val u = uriRegex.find(line)?.groupValues?.getOrNull(1).orEmpty()
                    if (u.isNotBlank()) initMapUrl = resolveUrl(playlistUrl, u)
                }
                line.startsWith("#EXT-X-KEY:") -> {
                    val method = methodRegex.find(line)?.groupValues?.getOrNull(1)?.uppercase().orEmpty()
                    if (method == "NONE" || method.isBlank()) {
                        currentKey = null
                    } else if (method == "AES-128") {
                        val u = uriRegex.find(line)?.groupValues?.getOrNull(1).orEmpty()
                        val iv = ivRegex.find(line)?.groupValues?.getOrNull(1).orEmpty()
                        if (u.isNotBlank()) {
                            currentKey = HlsKey("AES-128", resolveUrl(playlistUrl, u), iv)
                        }
                    }
                }
                line.startsWith("#EXTINF:") -> {
                    pendingDuration = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 6.0
                }
                !line.startsWith("#") -> {
                    val idx = segments.size
                    val ext = if (initMapUrl.isNotBlank()) "m4s" else "ts"
                    segments.add(
                        HlsSegment(
                            index = idx,
                            mediaSeq = mediaSeq + idx,
                            url = resolveUrl(playlistUrl, line),
                            duration = pendingDuration,
                            key = currentKey,
                            fileName = String.format(Locale.US, "seg_%06d.%s", idx, ext)
                        )
                    )
                    pendingDuration = 6.0
                }
            }
        }

        if (segments.isEmpty()) {
            throw Exception("Daftar segmen video kosong.")
        }

        var hasInitMap = false
        if (initMapUrl.isNotBlank()) {
            val (_, initBytes) = fetchWithRetry(
                urlStr = initMapUrl,
                proxyPort = proxyPort,
                referer = referer,
                origin = origin,
                userAgent = userAgent,
                cookiesNetscape = cookiesNetscape,
                isCancelled = isCancelled,
                maxAttempts = 3
            )
            if (isCancelled()) throw InterruptedException("Dibatalkan")
            File(workDir, "init.mp4").writeBytes(initBytes)
            hasInitMap = true
        }

        val keyCache = HashMap<String, ByteArray>()
        segments.mapNotNull { it.key?.uri }.distinct().forEach { keyUri ->
            val (_, kBytes) = fetchWithRetry(
                urlStr = keyUri,
                proxyPort = proxyPort,
                referer = referer,
                origin = origin,
                userAgent = userAgent,
                cookiesNetscape = cookiesNetscape,
                isCancelled = isCancelled,
                maxAttempts = 3
            )
            if (kBytes.size == 16) keyCache[keyUri] = kBytes
        }

        val total = segments.size
        val workerCount = if (useTurbo) 8 else 3
        val pool = Executors.newFixedThreadPool(workerCount)
        val doneCount = AtomicInteger(0)
        val totalBytes = AtomicLong(0L)
        val windowBytes = AtomicLong(0L)
        val lastTickMs = AtomicLong(System.currentTimeMillis())

        onLog("Mengunduh $total segmen ($workerCount jalur paralel)...")
        onProgress(1, "Mengunduh segmen 0/$total")

        try {
            val tasks = segments.map { seg ->
                Callable<Unit> {
                    if (isCancelled()) throw InterruptedException("Dibatalkan")
                    val outFile = File(workDir, seg.fileName)
                    if (!outFile.exists() || outFile.length() == 0L) {
                        val (_, rawBytes) = fetchWithRetry(
                            urlStr = seg.url,
                            proxyPort = proxyPort,
                            referer = referer,
                            origin = origin,
                            userAgent = userAgent,
                            cookiesNetscape = cookiesNetscape,
                            isCancelled = isCancelled,
                            maxAttempts = 4
                        )
                        if (isCancelled()) throw InterruptedException("Dibatalkan")
                        val finalBytes = if (seg.key != null && seg.key.method == "AES-128") {
                            val keyBytes = keyCache[seg.key.uri]
                            if (keyBytes != null) decryptAes128(rawBytes, keyBytes, seg.key.ivHex, seg.mediaSeq) else rawBytes
                        } else {
                            rawBytes
                        }
                        if (isCancelled()) throw InterruptedException("Dibatalkan")
                        val tmp = File(workDir, "${seg.fileName}.tmp")
                        tmp.writeBytes(finalBytes)
                        if (isCancelled()) {
                            tmp.delete()
                            throw InterruptedException("Dibatalkan")
                        }
                        if (!tmp.renameTo(outFile)) {
                            tmp.copyTo(outFile, overwrite = true)
                            tmp.delete()
                        }
                        totalBytes.addAndGet(finalBytes.size.toLong())
                        windowBytes.addAndGet(finalBytes.size.toLong())
                    }

                    if (isCancelled()) throw InterruptedException("Dibatalkan")
                    val done = doneCount.incrementAndGet()
                    val now = System.currentTimeMillis()
                    val prev = lastTickMs.get()
                    if ((now - prev >= 450L && lastTickMs.compareAndSet(prev, now)) || done == total) {
                        val dtSec = (now - prev).coerceAtLeast(150L) / 1000f
                        val wBytes = windowBytes.getAndSet(0L)
                        if (wBytes > 0L) {
                            onSpeedKbps((wBytes / 1024f) / dtSec)
                        }
                        val pct = ((done * 94) / total).coerceIn(1, 94)
                        onProgress(pct, "Mengunduh segmen $done/$total")
                    }
                }
            }

            val futures = tasks.map { pool.submit(it) }
            for (f in futures) {
                if (isCancelled()) {
                    futures.forEach { it.cancel(true) }
                    cancelActive()
                    throw Exception("Dibatalkan")
                }
                f.get()
            }
        } catch (e: Exception) {
            cancelActive()
            throw e.cause as? Exception ?: e
        } finally {
            cancelActive()
            pool.shutdownNow()
            try { pool.awaitTermination(600L, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
        }

        if (isCancelled()) throw Exception("Dibatalkan")

        val server = LocalHlsFileServer(workDir)
        val localPort = server.port
        val sb = StringBuilder()
        sb.append("#EXTM3U\n")
        sb.append("#EXT-X-VERSION:3\n")
        sb.append("#EXT-X-TARGETDURATION:$targetDuration\n")
        sb.append("#EXT-X-MEDIA-SEQUENCE:0\n")
        if (hasInitMap) {
            sb.append("#EXT-X-MAP:URI=\"http://127.0.0.1:$localPort/init.mp4\"\n")
        }
        segments.forEach { seg ->
            sb.append(String.format(Locale.US, "#EXTINF:%.3f,\n", seg.duration))
            sb.append("http://127.0.0.1:$localPort/${seg.fileName}\n")
        }
        sb.append("#EXT-X-ENDLIST\n")
        File(workDir, "local.m3u8").writeText(sb.toString())

        onProgress(95, "Menggabungkan berkas media...")
        onLog("Semua segmen selesai, menyusun berkas akhir...")
        return LocalHlsSession("http://127.0.0.1:$localPort/local.m3u8", server)
    }

    private fun parseMasterVariants(text: String, baseUrl: String): List<HlsVariant> {
        val result = ArrayList<HlsVariant>()
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val height = resRegex.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                val bw = bwRegex.find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                var j = i + 1
                while (j < lines.size && lines[j].startsWith("#")) j++
                if (j < lines.size) {
                    result.add(HlsVariant(resolveUrl(baseUrl, lines[j]), height, bw))
                }
                i = j
            }
            i++
        }
        return result
    }

    private fun pickVariant(variants: List<HlsVariant>, quality: QualityMode): HlsVariant {
        val sortedAsc = variants.sortedWith(compareBy<HlsVariant> { it.height }.thenBy { it.bandwidth })
        return when (quality) {
            QualityMode.MP3 -> sortedAsc.first()
            QualityMode.P480 -> sortedAsc.lastOrNull { it.height in 1..480 } ?: sortedAsc.first()
            QualityMode.P720 -> sortedAsc.lastOrNull { it.height in 1..720 } ?: sortedAsc.first()
            QualityMode.MAX -> sortedAsc.last()
        }
    }

    private fun fetchWithRetry(
        urlStr: String,
        proxyPort: Int,
        referer: String,
        origin: String,
        userAgent: String,
        cookiesNetscape: String,
        isCancelled: () -> Boolean,
        maxAttempts: Int
    ): Pair<String, ByteArray> {
        var lastError: Exception? = null
        for (attempt in 1..maxAttempts) {
            if (isCancelled()) throw InterruptedException("Dibatalkan")
            try {
                return fetchOnce(urlStr, proxyPort, referer, origin, userAgent, cookiesNetscape, isCancelled)
            } catch (e: Exception) {
                if (isCancelled()) throw InterruptedException("Dibatalkan")
                lastError = e
                if (attempt < maxAttempts) {
                    try { Thread.sleep(350L * attempt) } catch (_: InterruptedException) { throw e }
                }
            }
        }
        throw lastError ?: Exception("Gagal mengunduh segmen.")
    }

    private fun fetchOnce(
        startUrl: String,
        proxyPort: Int,
        referer: String,
        origin: String,
        userAgent: String,
        cookiesNetscape: String,
        isCancelled: () -> Boolean
    ): Pair<String, ByteArray> {
        var current = startUrl
        for (hop in 0 until 5) {
            if (isCancelled()) throw InterruptedException("Dibatalkan")
            val u = URL(current)
            val conn = if (proxyPort > 0) {
                val p = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort))
                u.openConnection(p) as HttpURLConnection
            } else {
                u.openConnection() as HttpURLConnection
            }
            activeConnections.add(conn)
            try {
                if (isCancelled()) throw InterruptedException("Dibatalkan")
                conn.connectTimeout = 15000
                conn.readTimeout = 25000
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", userAgent.ifBlank {
                    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
                })
                conn.setRequestProperty("Accept", "*/*")
                conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9,id;q=0.8")
                conn.setRequestProperty("Sec-Fetch-Mode", "cors")
                conn.setRequestProperty("Sec-Fetch-Dest", "empty")
                conn.setRequestProperty("Sec-Fetch-Site", computeSecFetchSite(current, origin))
                if (referer.startsWith("http")) conn.setRequestProperty("Referer", referer)
                if (origin.startsWith("http")) conn.setRequestProperty("Origin", origin)

                val cookieHdr = extractCookieHeader(cookiesNetscape, current)
                if (cookieHdr.isNotBlank()) conn.setRequestProperty("Cookie", cookieHdr)

                val code = conn.responseCode
                if (isCancelled()) throw InterruptedException("Dibatalkan")
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val loc = conn.getHeaderField("Location")
                    if (loc.isNullOrBlank()) throw Exception("Pengalihan kosong ($code)")
                    current = resolveUrl(current, loc.trim())
                    continue
                }
                if (code !in 200..299) {
                    throw Exception("Server menolak akses ($code)")
                }
                val bytes = conn.inputStream.use { it.readBytes() }
                if (isCancelled()) throw InterruptedException("Dibatalkan")
                return current to bytes
            } finally {
                activeConnections.remove(conn)
                try { conn.disconnect() } catch (_: Exception) {}
            }
        }
        throw Exception("Terlalu banyak pengalihan URL")
    }

    private fun computeSecFetchSite(targetUrl: String, origin: String): String {
        val targetHost = Uri.parse(targetUrl).host?.lowercase().orEmpty()
        val originHost = Uri.parse(origin).host?.lowercase().orEmpty()
        if (targetHost.isBlank() || originHost.isBlank()) return "cross-site"
        if (targetHost == originHost) return "same-origin"
        return if (extractRoot(targetHost) == extractRoot(originHost)) "same-site" else "cross-site"
    }

    private fun extractRoot(host: String): String {
        val parts = host.removePrefix("www.").split('.')
        return if (parts.size >= 2) "${parts[parts.size - 2]}.${parts[parts.size - 1]}" else host
    }

    private fun extractCookieHeader(netscape: String, targetUrl: String): String {
        if (netscape.isBlank()) return ""
        val host = Uri.parse(targetUrl).host?.lowercase().orEmpty()
        if (host.isBlank()) return ""
        val pairs = ArrayList<String>()
        netscape.lines().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            val cols = line.split('\t')
            if (cols.size >= 7) {
                val domain = cols[0].lowercase().trimStart('.')
                if (host == domain || host.endsWith(".$domain")) {
                    pairs.add("${cols[5]}=${cols[6]}")
                }
            }
        }
        return pairs.joinToString("; ")
    }

    private fun decryptAes128(data: ByteArray, key: ByteArray, ivHex: String, mediaSeq: Long): ByteArray {
        val iv = if (ivHex.isNotBlank()) {
            val padded = ivHex.padStart(32, '0').takeLast(32)
            ByteArray(16) { i -> padded.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } else {
            ByteBuffer.allocate(16).putLong(0L).putLong(mediaSeq).array()
        }
        val keySpec = SecretKeySpec(key, "AES")
        val ivSpec = IvParameterSpec(iv)
        return try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec)
            cipher.doFinal(data)
        } catch (_: Exception) {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec)
            cipher.doFinal(data)
        }
    }

    private fun resolveUrl(baseUrl: String, relative: String): String {
        if (relative.startsWith("http://") || relative.startsWith("https://")) return relative
        if (relative.startsWith("//")) return "https:$relative"
        return URL(URL(baseUrl), relative).toString()
    }
}
