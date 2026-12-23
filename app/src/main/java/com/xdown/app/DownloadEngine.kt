package com.xdown.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

enum class QualityMode { MAX, P720, P480, MP3 }

data class DownloadJob(
    val url: String,
    val quality: QualityMode
)

data class ResolverPreviewInfo(
    val title: String,
    val host: String,
    val thumbnailUrl: String,
    val referer: String
)

data class DownloadUiState(
    val isEngineReady: Boolean = false,
    val engineInitFailed: Boolean = false,
    val isDownloading: Boolean = false,
    val isUpdatingEngine: Boolean = false,
    val showProgressCard: Boolean = false,
    val showSpeedGraph: Boolean = true,
    val statusText: String = "Siap mengunduh",
    val progressPct: Int = -1,
    val queueCount: Int = 0,
    val logs: List<String> = emptyList(),
    val autoExpandLog: Boolean = false,
    val speedSamples: List<Float> = emptyList(),
    val currentSpeedKbps: Float = 0f,
    val peakSpeedKbps: Float = 0f,
    val pendingResolverUrl: String? = null,
    val resolverPreview: ResolverPreviewInfo? = null,
    val vaultRevision: Int = 0
)

object DownloadEngine {

    private const val PROCESS_ID = "xdown_active_dl"
    private const val PREFS_NAME = "xdown_prefs_v2"
    private const val KEY_AUTO_SHARE = "auto_share"
    private const val KEY_TURBO = "turbo_mode"
    private const val KEY_PRIVATE_MODE = "private_mode"
    private const val KEY_BYPASS_ISP = "bypass_isp"

    private val SPEED_REGEX = Regex("""at\s+([0-9]+(?:\.[0-9]+)?)\s*(Ki?B|Mi?B|Gi?B|B)/s""", RegexOption.IGNORE_CASE)
    private val FFMPEG_BITRATE_REGEX = Regex("""bitrate=\s*([0-9]+(?:\.[0-9]+)?)\s*(kbits|Mbits|bits)/s""", RegexOption.IGNORE_CASE)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(DownloadUiState())
    val state: StateFlow<DownloadUiState> = _state.asStateFlow()

    private lateinit var appContext: Context
    private lateinit var cookieFile: File
    private lateinit var privateVaultDir: File
    private lateinit var vaultManager: VaultManager

    private val queueLock = Any()
    private val downloadQueue = ArrayDeque<DownloadJob>()
    @Volatile private var activeJob: DownloadJob? = null
    @Volatile private var cancelAllRequested = false
    @Volatile private var initialized = false
    @Volatile private var lastSpeedReportMs = 0L
    @Volatile private var lastNotifUpdateMs = 0L
    @Volatile private var resolverDeferred: CompletableDeferred<ResolvedMediaResult?>? = null

    fun ensureInitialized(context: Context) {
        if (!::appContext.isInitialized) {
            appContext = context.applicationContext
            cookieFile = File(appContext.filesDir, "cookies.txt")
            privateVaultDir = File(appContext.filesDir, "private_vault").apply {
                mkdirs()
                val nomedia = File(this, ".nomedia")
                if (!nomedia.exists()) nomedia.createNewFile()
            }
            vaultManager = VaultManager(appContext)
        }
        if (initialized) return
        initialized = true

        scope.launch {
            cleanupTempCache()
            try {
                if (isBypassEnabled()) {
                    LocalBypassProxy.ensureStarted()
                }
                YoutubeDL.getInstance().init(appContext)
                FFmpeg.getInstance().init(appContext)
                _state.update { it.copy(isEngineReady = true, engineInitFailed = false) }
            } catch (e: Exception) {
                initialized = false
                _state.update {
                    it.copy(
                        isEngineReady = false,
                        engineInitFailed = true,
                        showProgressCard = true,
                        showSpeedGraph = false,
                        statusText = "Gagal memuat mesin unduhan",
                        logs = listOf("Gagal menyiapkan: ${e.message}")
                    )
                }
            }
        }
    }

    private fun cleanupTempCache() {
        try { File(appContext.cacheDir, "dl_temp").deleteRecursively() } catch (_: Exception) {}
        try { File(appContext.cacheDir, "hls_work").deleteRecursively() } catch (_: Exception) {}
        try { File(appContext.cacheDir, "temp_session_cookies.txt").delete() } catch (_: Exception) {}
    }

    private fun prefs() = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    fun isBypassEnabled(): Boolean = prefs().getBoolean(KEY_BYPASS_ISP, true)
    fun isPrivateMode(): Boolean = prefs().getBoolean(KEY_PRIVATE_MODE, false)
    fun isTurboMode(): Boolean = prefs().getBoolean(KEY_TURBO, true)
    fun isAutoShare(): Boolean = prefs().getBoolean(KEY_AUTO_SHARE, false)

    fun setBypassEnabled(enabled: Boolean) {
        prefs().edit().putBoolean(KEY_BYPASS_ISP, enabled).apply()
        if (enabled) scope.launch { LocalBypassProxy.ensureStarted() }
    }

    fun setPrivateMode(enabled: Boolean) {
        prefs().edit().putBoolean(KEY_PRIVATE_MODE, enabled).apply()
    }

    fun setTurboMode(enabled: Boolean) {
        prefs().edit().putBoolean(KEY_TURBO, enabled).apply()
    }

    fun setAutoShare(enabled: Boolean) {
        prefs().edit().putBoolean(KEY_AUTO_SHARE, enabled).apply()
    }

    fun getCookieFile(): File = cookieFile

    fun dismissProgressCard() {
        if (_state.value.isDownloading || _state.value.isUpdatingEngine) return
        _state.update {
            it.copy(
                showProgressCard = false,
                logs = emptyList(),
                speedSamples = emptyList(),
                currentSpeedKbps = 0f,
                peakSpeedKbps = 0f,
                progressPct = -1,
                autoExpandLog = false
            )
        }
    }

    fun enqueue(job: DownloadJob): String {
        val clean = job.copy(url = normalizeUrl(job.url))
        var startNow: DownloadJob? = null
        synchronized(queueLock) {
            val active = activeJob
            val isDuplicate = (active != null && active.url == clean.url && active.quality == clean.quality) ||
                downloadQueue.any { it.url == clean.url && it.quality == clean.quality }
            if (isDuplicate) {
                return "Tautan ini sudah ada di antrean"
            }

            if (active == null && !_state.value.isDownloading) {
                activeJob = clean
                startNow = clean
            } else {
                downloadQueue.addLast(clean)
                _state.update { it.copy(queueCount = downloadQueue.size) }
                return "Ditambahkan ke antrean (${downloadQueue.size})"
            }
        }
        startNow?.let { launchJob(it) }
        return ""
    }

    fun cancelAll() {
        cancelAllRequested = true
        synchronized(queueLock) {
            downloadQueue.clear()
        }
        resolverDeferred?.complete(null)
        resolverDeferred = null
        _state.update {
            it.copy(
                queueCount = 0,
                pendingResolverUrl = null,
                statusText = "Membatalkan...",
                currentSpeedKbps = 0f
            )
        }
        appendLog("Membatalkan unduhan...")
        scope.launch {
            try { NativeHlsDownloader.cancelActive() } catch (_: Exception) {}
            try { YoutubeDL.getInstance().destroyProcessById(PROCESS_ID) } catch (_: Exception) {}
        }
        DownloadForegroundService.stop(appContext)
    }

    fun submitResolverResult(result: ResolvedMediaResult?) {
        _state.update { it.copy(pendingResolverUrl = null) }
        resolverDeferred?.complete(result)
        resolverDeferred = null
    }

    fun clearResolverPreview() {
        _state.update { it.copy(resolverPreview = null) }
    }

    fun notifyAuthUpdated() {
        appendLog("Sesi X aktif.")
    }

    fun updateEngine(onDone: (Boolean) -> Unit) {
        if (_state.value.isDownloading || _state.value.isUpdatingEngine) return
        _state.update {
            it.copy(
                isUpdatingEngine = true,
                showProgressCard = true,
                showSpeedGraph = false,
                progressPct = -1,
                statusText = "Memperbarui mesin unduhan...",
                logs = listOf("Memeriksa pembaruan terbaru..."),
                autoExpandLog = false
            )
        }
        scope.launch {
            try {
                YoutubeDL.getInstance().updateYoutubeDL(appContext)
                _state.update {
                    it.copy(
                        isUpdatingEngine = false,
                        progressPct = 100,
                        statusText = "Mesin unduhan sudah terbaru",
                        logs = it.logs + "Pembaruan selesai."
                    )
                }
                onDone(true)
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        isUpdatingEngine = false,
                        progressPct = 0,
                        statusText = "Gagal memperbarui mesin unduhan",
                        logs = it.logs + "Gagal: ${cleanErrorMessage(e.message)}"
                    )
                }
                onDone(false)
            }
        }
    }

    fun normalizeUrl(raw: String): String {
        val urlRegex = Regex("https?://\\S+")
        var url = urlRegex.find(raw)?.value ?: raw.trim()
        url = url
            .replace("://vxtwitter.com", "://x.com", ignoreCase = true)
            .replace("://fxtwitter.com", "://x.com", ignoreCase = true)
            .replace("://fixupx.com", "://x.com", ignoreCase = true)
            .replace("://fixvx.com", "://x.com", ignoreCase = true)
            .replace("://mobile.twitter.com", "://x.com", ignoreCase = true)
            .replace("://mobile.x.com", "://x.com", ignoreCase = true)
        return url
    }

    private fun launchJob(job: DownloadJob) {
        val url = job.url
        val isAudioOnly = job.quality == QualityMode.MP3
        val useTurbo = isTurboMode()
        val savePrivate = isPrivateMode()
        val useBypass = isBypassEnabled()

        cancelAllRequested = false
        lastSpeedReportMs = 0L
        lastNotifUpdateMs = 0L

        MediaPreviewFetcher.cancelProbe()

        _state.update {
            it.copy(
                isDownloading = true,
                showProgressCard = true,
                showSpeedGraph = true,
                progressPct = -1,
                statusText = "Menghubungkan...",
                logs = listOf("Memproses tautan..."),
                autoExpandLog = false,
                speedSamples = emptyList(),
                currentSpeedKbps = 0f,
                peakSpeedKbps = 0f,
                pendingResolverUrl = null,
                resolverPreview = null,
                queueCount = synchronized(queueLock) { downloadQueue.size }
            )
        }

        DownloadForegroundService.startOrUpdate(appContext, "xdown", "Menghubungkan...", -1)

        scope.launch {
            val tempDir = File(appContext.cacheDir, "dl_temp").apply {
                deleteRecursively()
                mkdirs()
            }
            val hlsWorkDir = File(appContext.cacheDir, "hls_work").apply {
                deleteRecursively()
                mkdirs()
            }
            val tempSessionCookie = File(appContext.cacheDir, "temp_session_cookies.txt")
            if (tempSessionCookie.exists()) tempSessionCookie.delete()

            try {
                val proxyPort = if (useBypass) LocalBypassProxy.ensureStarted() else -1
                if (proxyPort > 0) appendLog("Jalur anti-blokir aktif.")

                val attemptOutput = StringBuilder()

                val runExecute: (YoutubeDLRequest, Boolean) -> Unit = { req, trackDiskSpeed ->
                    val speedMonitor = if (trackDiskSpeed) {
                        launch {
                            var prevBytes = dirSizeBytes(tempDir)
                            var prevTime = System.currentTimeMillis()
                            while (isActive) {
                                delay(850L)
                                val now = System.currentTimeMillis()
                                val curBytes = dirSizeBytes(tempDir)
                                val deltaBytes = (curBytes - prevBytes).coerceAtLeast(0L)
                                val dtSec = (now - prevTime).coerceAtLeast(100L) / 1000f
                                prevBytes = curBytes
                                prevTime = now
                                if (now - lastSpeedReportMs >= 1000L && deltaBytes > 0L) {
                                    pushSpeedSample((deltaBytes / 1024f) / dtSec)
                                }
                            }
                        }
                    } else null

                    try {
                        YoutubeDL.getInstance().execute(req, PROCESS_ID) { progress, etaInSeconds, line ->
                            if (!line.isNullOrBlank()) {
                                attemptOutput.append(line).append('\n')
                                if (trackDiskSpeed) {
                                    val parsedKbps = parseSpeedKbps(line)
                                    if (parsedKbps != null) {
                                        val now = System.currentTimeMillis()
                                        if (now - lastSpeedReportMs >= 250L) {
                                            lastSpeedReportMs = now
                                            pushSpeedSample(parsedKbps)
                                        }
                                    }
                                }
                                formatReadableLog(line)?.let { appendLog(it) }
                            }
                            if (progress >= 0f && trackDiskSpeed && !cancelAllRequested) {
                                val pct = progress.toInt().coerceIn(0, 100)
                                val etaText = if (etaInSeconds > 0L) " · sisa ${etaInSeconds} dtk" else ""
                                val status = "Mengunduh$etaText"
                                _state.update { it.copy(progressPct = pct, statusText = status) }
                                updateNotificationThrottled("Mengunduh ($pct%)", status, pct)
                            }
                        }
                    } finally {
                        speedMonitor?.cancel()
                    }
                }

                val primaryReq = buildRequest(
                    targetUrl = url,
                    tempDir = tempDir,
                    job = job,
                    proxyPort = proxyPort,
                    useTurbo = useTurbo
                )

                var primaryError: Exception? = null
                try {
                    runExecute(primaryReq, true)
                } catch (e: Exception) {
                    primaryError = e
                }

                if (primaryError != null) {
                    val combinedErr = (primaryError.message.orEmpty() + "\n" + attemptOutput.toString())
                    if (!cancelAllRequested && shouldUseFallbackResolver(combinedErr)) {
                        _state.update {
                            it.copy(
                                progressPct = -1,
                                statusText = "Memerlukan verifikasi halaman...",
                                pendingResolverUrl = url
                            )
                        }
                        appendLog("Situs dilindungi, membuka verifikasi otomatis...")
                        DownloadForegroundService.startOrUpdate(
                            appContext,
                            "Perlu verifikasi halaman",
                            "Ketuk untuk menyelesaikan verifikasi di xdown",
                            -1
                        )

                        val deferred = CompletableDeferred<ResolvedMediaResult?>()
                        resolverDeferred = deferred
                        val resolved = deferred.await()

                        if (resolved == null || cancelAllRequested) {
                            throw Exception(if (cancelAllRequested) "Dibatalkan" else "Verifikasi dibatalkan.")
                        }

                        if (resolved.thumbnailUrl.isNotBlank()) {
                            _state.update {
                                it.copy(
                                    resolverPreview = ResolverPreviewInfo(
                                        title = resolved.pageTitle.ifBlank { Uri.parse(url).host.orEmpty() },
                                        host = Uri.parse(url).host?.removePrefix("www.").orEmpty(),
                                        thumbnailUrl = resolved.thumbnailUrl,
                                        referer = resolved.referer
                                    )
                                )
                            }
                        }

                        if (resolved.cookiesNetscape.isNotBlank()) {
                            tempSessionCookie.writeText(resolved.cookiesNetscape)
                        }

                        tempDir.deleteRecursively()
                        tempDir.mkdirs()

                        val isHlsStream = resolved.isDirectStream &&
                            resolved.targetUrl.lowercase().contains(".m3u8")

                        var nativeHlsSucceeded = false
                        if (isHlsStream) {
                            try {
                                _state.update { it.copy(progressPct = 1, statusText = "Mengunduh aliran media...") }
                                val session = NativeHlsDownloader.prepareLocalHls(
                                    m3u8Url = resolved.targetUrl,
                                    workDir = hlsWorkDir,
                                    quality = job.quality,
                                    proxyPort = proxyPort,
                                    useTurbo = useTurbo,
                                    referer = resolved.referer,
                                    origin = resolved.origin,
                                    userAgent = resolved.userAgent,
                                    cookiesNetscape = resolved.cookiesNetscape,
                                    isCancelled = { cancelAllRequested },
                                    onProgress = { pct, status ->
                                        if (!cancelAllRequested) {
                                            _state.update { it.copy(progressPct = pct, statusText = status) }
                                            updateNotificationThrottled("Mengunduh ($pct%)", status, pct)
                                        }
                                    },
                                    onSpeedKbps = { kbps ->
                                        if (!cancelAllRequested) {
                                            lastSpeedReportMs = System.currentTimeMillis()
                                            pushSpeedSample(kbps)
                                        }
                                    },
                                    onLog = { msg -> appendLog(msg) }
                                )

                                session.use { local ->
                                    val remuxReq = buildRequest(
                                        targetUrl = local.playlistUrl,
                                        tempDir = tempDir,
                                        job = job,
                                        proxyPort = -1,
                                        useTurbo = false,
                                        useCookies = false,
                                        customTitle = resolved.pageTitle,
                                        forceBestSingle = true
                                    )
                                    runExecute(remuxReq, false)
                                }
                                nativeHlsSucceeded = true
                            } catch (hlsErr: Exception) {
                                if (cancelAllRequested) throw hlsErr
                                appendLog("Jalur native gagal (${cleanErrorMessage(hlsErr.message)}), mencoba jalur cadangan...")
                            }
                        }

                        if (!nativeHlsSucceeded) {
                            val nextStatus = if (resolved.isDirectStream) "Aliran media ditemukan..." else "Mencoba ulang unduhan..."
                            _state.update { it.copy(progressPct = -1, statusText = nextStatus) }
                            appendLog(if (resolved.isDirectStream) "Menerapkan header browser ke mesin unduhan." else "Sesi verifikasi diterapkan.")
                            DownloadForegroundService.startOrUpdate(appContext, "xdown", nextStatus, -1)

                            tempDir.deleteRecursively()
                            tempDir.mkdirs()

                            val fallbackReq = buildRequest(
                                targetUrl = resolved.targetUrl,
                                tempDir = tempDir,
                                job = job,
                                proxyPort = proxyPort,
                                useTurbo = useTurbo,
                                overrideCookies = tempSessionCookie,
                                referer = resolved.referer,
                                origin = resolved.origin,
                                userAgent = resolved.userAgent,
                                customTitle = if (resolved.isDirectStream) resolved.pageTitle else "",
                                addBrowserCorsHeaders = true
                            )
                            runExecute(fallbackReq, true)
                        }
                    } else {
                        throw primaryError
                    }
                }

                val downloadedFiles = tempDir.listFiles()
                    ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
                    ?.sortedBy { it.name }
                    ?: emptyList()

                if (downloadedFiles.isEmpty()) {
                    throw Exception("Media tidak ditemukan pada tautan tersebut.")
                }

                val totalFiles = downloadedFiles.size
                downloadedFiles.forEachIndexed { idx, file ->
                    val displayName = formatOutputFileName(file.name, totalFiles, idx + 1)
                    val mime = guessMime(file, isAudioOnly)
                    if (savePrivate) {
                        val uniqueDiskName = "${System.currentTimeMillis()}_${idx}_$displayName"
                        val dest = File(privateVaultDir, uniqueDiskName)
                        file.copyTo(dest, overwrite = true)
                        vaultManager.addItem(
                            VaultItem(
                                id = UUID.randomUUID().toString(),
                                name = displayName,
                                uriString = "",
                                filePath = dest.absolutePath,
                                mimeType = mime,
                                sizeBytes = dest.length(),
                                timestamp = System.currentTimeMillis(),
                                isAudio = isAudioOnly,
                                isPrivate = true
                            )
                        )
                    } else {
                        val savedUri = saveMediaToPublic(file, displayName, isAudioOnly)
                        vaultManager.addItem(
                            VaultItem(
                                id = UUID.randomUUID().toString(),
                                name = displayName,
                                uriString = savedUri?.toString().orEmpty(),
                                filePath = "",
                                mimeType = mime,
                                sizeBytes = file.length(),
                                timestamp = System.currentTimeMillis(),
                                isAudio = isAudioOnly,
                                isPrivate = false
                            )
                        )
                    }
                }
                cleanupTempCache()

                _state.update {
                    it.copy(
                        progressPct = 100,
                        currentSpeedKbps = 0f,
                        statusText = if (savePrivate) "Selesai · Tersimpan di Privat" else "Selesai · $totalFiles file tersimpan",
                        vaultRevision = it.vaultRevision + 1
                    )
                }
                appendLog("Unduhan selesai ($totalFiles file). Berkas sementara dibersihkan.")
            } catch (e: Exception) {
                cleanupTempCache()
                val cancelled = cancelAllRequested
                if (cancelled) {
                    _state.update {
                        it.copy(
                            progressPct = 0,
                            currentSpeedKbps = 0f,
                            statusText = "Unduhan dibatalkan",
                            autoExpandLog = false,
                            pendingResolverUrl = null
                        )
                    }
                    appendLog("Dibatalkan. Berkas sementara dibersihkan.")
                } else {
                    val cleanMsg = cleanErrorMessage(e.message)
                    _state.update {
                        it.copy(
                            progressPct = 0,
                            currentSpeedKbps = 0f,
                            statusText = "Gagal mengunduh",
                            autoExpandLog = true,
                            pendingResolverUrl = null
                        )
                    }
                    appendLog("Gagal: $cleanMsg")
                }
            } finally {
                var nextJob: DownloadJob? = null
                synchronized(queueLock) {
                    if (!cancelAllRequested && downloadQueue.isNotEmpty()) {
                        nextJob = downloadQueue.removeFirst()
                        activeJob = nextJob
                    } else {
                        activeJob = null
                    }
                }
                if (nextJob != null) {
                    launchJob(nextJob!!)
                } else {
                    _state.update { it.copy(isDownloading = false, queueCount = 0) }
                    DownloadForegroundService.stop(appContext)
                }
            }
        }
    }

    private fun updateNotificationThrottled(title: String, status: String, pct: Int) {
        val now = System.currentTimeMillis()
        if (now - lastNotifUpdateMs >= 700L || pct == 100 || pct == 95) {
            lastNotifUpdateMs = now
            val spd = _state.value.currentSpeedKbps
            val spdTxt = if (spd > 0f) " · ${SpeedGraphView.formatSpeed(spd)}" else ""
            DownloadForegroundService.startOrUpdate(appContext, title, "$status$spdTxt", pct)
        }
    }

    private fun pushSpeedSample(kbps: Float) {
        if (cancelAllRequested) return
        val safe = kbps.coerceAtLeast(0f)
        _state.update { cur ->
            val updated = (cur.speedSamples + safe).takeLast(48)
            val newPeak = if (safe > cur.peakSpeedKbps) safe else cur.peakSpeedKbps
            cur.copy(
                speedSamples = updated,
                currentSpeedKbps = safe,
                peakSpeedKbps = newPeak
            )
        }
    }

    private fun dirSizeBytes(dir: File): Long {
        var total = 0L
        dir.listFiles()?.forEach { f ->
            if (f.isFile) total += f.length()
        }
        return total
    }

    private fun parseSpeedKbps(line: String): Float? {
        SPEED_REGEX.find(line)?.let { m ->
            val value = m.groupValues[1].toFloatOrNull() ?: return null
            val unit = m.groupValues[2].uppercase()
            return when {
                unit.startsWith("G") -> value * 1024f * 1024f
                unit.startsWith("M") -> value * 1024f
                unit.startsWith("K") -> value
                else -> value / 1024f
            }
        }
        FFMPEG_BITRATE_REGEX.find(line)?.let { m ->
            val value = m.groupValues[1].toFloatOrNull() ?: return null
            val unit = m.groupValues[2].lowercase()
            return when {
                unit.startsWith("m") -> value * 128f
                unit.startsWith("k") -> value / 8f
                else -> value / 8192f
            }
        }
        return null
    }

    private fun shouldUseFallbackResolver(errorText: String): Boolean {
        val lower = errorText.lowercase()
        val triggers = listOf(
            "403", "cloudflare", "impersonat", "forbidden", "challenge",
            "unsupported url", "unable to download webpage", "no video formats",
            "503", "access denied", "blocked"
        )
        return triggers.any { lower.contains(it) }
    }

    private fun buildRequest(
        targetUrl: String,
        tempDir: File,
        job: DownloadJob,
        proxyPort: Int,
        useTurbo: Boolean,
        useCookies: Boolean = true,
        overrideCookies: File? = null,
        referer: String = "",
        origin: String = "",
        userAgent: String = "",
        customTitle: String = "",
        addBrowserCorsHeaders: Boolean = false,
        forceBestSingle: Boolean = false
    ): YoutubeDLRequest {
        val isAudioOnly = job.quality == QualityMode.MP3
        val safeTitle = customTitle.replace("%", "").trim()
        val outTemplate = if (safeTitle.isNotBlank()) {
            "${tempDir.absolutePath}/${safeTitle}__%(autonumber)s.%(ext)s"
        } else {
            "${tempDir.absolutePath}/%(title).55s__%(autonumber)s.%(ext)s"
        }

        return YoutubeDLRequest(targetUrl).apply {
            addOption("-o", outTemplate)
            addOption("--restrict-filenames")
            addOption("--no-part")
            addOption("--no-check-certificates")
            addOption("--socket-timeout", "25")
            addOption("--retries", "5")
            addOption("--fragment-retries", "5")

            if (proxyPort > 0) addOption("--proxy", "http://127.0.0.1:$proxyPort")
            if (useTurbo) addOption("--concurrent-fragments", "8")

            if (useCookies) {
                val activeCookies = when {
                    overrideCookies != null && overrideCookies.exists() && overrideCookies.length() > 20 -> overrideCookies
                    cookieFile.exists() && cookieFile.length() > 20 -> cookieFile
                    else -> null
                }
                if (activeCookies != null) {
                    addOption("--cookies", activeCookies.absolutePath)
                }
            }

            if (userAgent.isNotBlank()) addOption("--user-agent", userAgent)
            if (referer.isNotBlank()) addOption("--referer", referer)
            if (origin.isNotBlank()) addOption("--add-header", "Origin:$origin")
            if (addBrowserCorsHeaders) {
                addOption("--add-header", "Sec-Fetch-Mode:cors")
                addOption("--add-header", "Sec-Fetch-Dest:empty")
                addOption("--add-header", "Sec-Fetch-Site:cross-site")
                addOption("--add-header", "Accept:*/*")
            }

            if (isAudioOnly) {
                addOption("-x")
                addOption("--audio-format", "mp3")
                addOption("--audio-quality", "0")
            } else {
                val formatStr = if (forceBestSingle) {
                    "best"
                } else {
                    when (job.quality) {
                        QualityMode.P720 -> "bestvideo[height<=720]+bestaudio/best[height<=720]/best"
                        QualityMode.P480 -> "bestvideo[height<=480]+bestaudio/best[height<=480]/best"
                        else -> "bestvideo+bestaudio/best"
                    }
                }
                addOption("-f", formatStr)
                addOption("--merge-output-format", "mp4")
            }
        }
    }

    private fun formatOutputFileName(rawName: String, totalFiles: Int, index: Int): String {
        val dotIdx = rawName.lastIndexOf('.')
        val base = if (dotIdx > 0) rawName.substring(0, dotIdx) else rawName
        val ext = if (dotIdx > 0) rawName.substring(dotIdx) else ""
        val cleanBase = base.replace(Regex("__\\d+$"), "").trim('_', ' ').ifBlank { "media" }
        return if (totalFiles <= 1) "$cleanBase$ext" else "${cleanBase}_$index$ext"
    }

    private fun formatReadableLog(raw: String): String? {
        val line = raw.trim()
        if (line.isBlank()) return null
        return when {
            line.startsWith("[download] Destination:") -> "Menyiapkan berkas media..."
            line.startsWith("[Merger]") -> "Menggabungkan video dan audio..."
            line.startsWith("[ExtractAudio]") -> "Mengonversi ke audio MP3..."
            line.contains("Downloading m3u8") -> "Memuat daftar segmen video..."
            line.startsWith("[download]") && line.contains("%") -> line.removePrefix("[download]").trim()
            line.startsWith("ERROR:") -> cleanErrorMessage(line)
            else -> null
        }
    }

    private fun cleanErrorMessage(raw: String?): String {
        val msg = raw?.trim().orEmpty()
        if (msg.isBlank()) return "Terjadi kesalahan saat mengunduh."
        val lower = msg.lowercase()
        return when {
            lower.contains("verifikasi dibatalkan") -> "Verifikasi halaman dibatalkan."
            lower.contains("dibatalkan") -> "Unduhan dibatalkan."
            lower.contains("timed out") -> "Koneksi habis waktu, coba ulangi."
            lower.contains("unable to resolve") || lower.contains("failed to resolve") -> "Alamat situs tidak terjangkau."
            lower.contains("login") || lower.contains("nsfw") || lower.contains("adult") -> "Konten ini butuh sesi akun aktif di Pengaturan."
            else -> msg.replace(Regex("ERROR:\\s*(\\[[^\\]]+\\]\\s*)?"), "").take(160)
        }
    }

    private fun guessMime(file: File, isAudio: Boolean): String = when (file.extension.lowercase()) {
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        else -> if (isAudio) "audio/mpeg" else "video/mp4"
    }

    private fun saveMediaToPublic(sourceFile: File, displayName: String, isAudio: Boolean): Uri? {
        val mimeType = guessMime(sourceFile, isAudio)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = if (isAudio) MediaStore.Audio.Media.EXTERNAL_CONTENT_URI else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val relDir = if (isAudio) "${Environment.DIRECTORY_MUSIC}/XDownloader" else "${Environment.DIRECTORY_MOVIES}/XDownloader"

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = appContext.contentResolver.insert(collection, values) ?: return null
            appContext.contentResolver.openOutputStream(uri)?.use { out -> sourceFile.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            appContext.contentResolver.update(uri, values, null, null)
            return uri
        } else {
            @Suppress("DEPRECATION")
            val baseDir = Environment.getExternalStoragePublicDirectory(
                if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
            )
            val destDir = File(baseDir, "XDownloader").apply { mkdirs() }
            val destFile = File(destDir, displayName)
            sourceFile.copyTo(destFile, overwrite = true)
            MediaScannerConnection.scanFile(appContext, arrayOf(destFile.absolutePath), arrayOf(mimeType), null)
            return null
        }
    }

    private fun appendLog(line: String) {
        _state.update { cur ->
            if (cur.logs.lastOrNull() == line) cur
            else cur.copy(logs = (cur.logs + line).takeLast(20))
        }
    }
}
