package com.xdown.app

import android.Manifest
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PROCESS_ID = "xdown_active_dl"
        private const val PREFS_NAME = "xdown_prefs"
        private const val KEY_AUTO_SHARE = "auto_share"
        private const val KEY_TURBO = "turbo_mode"
    }

    private lateinit var tvEngineVersion: TextView
    private lateinit var etUrl: TextInputEditText
    private lateinit var btnPaste: MaterialButton
    private lateinit var btnDownload: MaterialButton
    private lateinit var btnCancel: MaterialButton
    private lateinit var chipGroupQuality: ChipGroup
    private lateinit var switchAutoShare: MaterialSwitch
    private lateinit var switchTurbo: MaterialSwitch
    private lateinit var tvCookieStatus: TextView
    private lateinit var btnLoginX: MaterialButton
    private lateinit var btnImportCookie: MaterialButton
    private lateinit var btnClearCookie: MaterialButton
    private lateinit var btnUpdateEngine: MaterialButton
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView

    private lateinit var cookieFile: File
    private var isEngineReady = false
    private var isDownloading = false
    private var pendingAutoDownload = false

    private val pickCookieLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let { importCookieFile(it) }
    }

    private val loginLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            refreshCookieUI()
            appendLog("[INFO] Cookies dari Login X berhasil disimpan.")
        }
    }

    private val legacyStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startDownload()
        } else {
            Toast.makeText(this, "Izin penyimpanan dibutuhkan di Android 9 ke bawah", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val rootContainer = findViewById<LinearLayout>(R.id.rootContainer)
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val pad = (20 * resources.displayMetrics.density).toInt()
            v.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom)
            insets
        }

        cookieFile = File(filesDir, "cookies.txt")
        bindViews()
        loadPreferences()
        refreshCookieUI()
        initEngine()
        handleShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun bindViews() {
        tvEngineVersion = findViewById(R.id.tvEngineVersion)
        etUrl = findViewById(R.id.etUrl)
        btnPaste = findViewById(R.id.btnPaste)
        btnDownload = findViewById(R.id.btnDownload)
        btnCancel = findViewById(R.id.btnCancel)
        chipGroupQuality = findViewById(R.id.chipGroupQuality)
        switchAutoShare = findViewById(R.id.switchAutoShare)
        switchTurbo = findViewById(R.id.switchTurbo)
        tvCookieStatus = findViewById(R.id.tvCookieStatus)
        btnLoginX = findViewById(R.id.btnLoginX)
        btnImportCookie = findViewById(R.id.btnImportCookie)
        btnClearCookie = findViewById(R.id.btnClearCookie)
        btnUpdateEngine = findViewById(R.id.btnUpdateEngine)
        progressBar = findViewById(R.id.progressBar)
        tvStatus = findViewById(R.id.tvStatus)
        tvLog = findViewById(R.id.tvLog)

        btnPaste.setOnClickListener { pasteFromClipboard() }
        btnDownload.setOnClickListener { checkPermissionAndDownload() }
        btnCancel.setOnClickListener { cancelDownload() }

        btnLoginX.setOnClickListener {
            loginLauncher.launch(Intent(this, LoginActivity::class.java))
        }

        btnImportCookie.setOnClickListener {
            pickCookieLauncher.launch(arrayOf("text/plain", "*/*"))
        }

        btnClearCookie.setOnClickListener {
            if (cookieFile.exists()) cookieFile.delete()
            refreshCookieUI()
            Toast.makeText(this, "Cookies dihapus", Toast.LENGTH_SHORT).show()
        }

        btnUpdateEngine.setOnClickListener { updateEngine() }

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        switchAutoShare.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean(KEY_AUTO_SHARE, isChecked).apply()
        }
        switchTurbo.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean(KEY_TURBO, isChecked).apply()
        }
    }

    private fun loadPreferences() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        switchAutoShare.isChecked = prefs.getBoolean(KEY_AUTO_SHARE, false)
        switchTurbo.isChecked = prefs.getBoolean(KEY_TURBO, true)
    }

    private fun refreshCookieUI() {
        if (cookieFile.exists() && cookieFile.length() > 20) {
            tvCookieStatus.text = "Cookies: AKTIF (NSFW, Age-Restricted & Private terbuka)"
            btnClearCookie.visibility = View.VISIBLE
        } else {
            tvCookieStatus.text = "Cookies: Belum aktif (Publik only — login untuk NSFW/Private)"
            btnClearCookie.visibility = View.GONE
        }
    }

    private fun initEngine() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                val version = YoutubeDL.getInstance().version(applicationContext) ?: "ready"
                isEngineReady = true
                withContext(Dispatchers.Main) {
                    tvEngineVersion.text = "Engine yt-dlp: $version + FFmpeg siap"
                    btnDownload.isEnabled = true
                    btnUpdateEngine.isEnabled = true
                    tvStatus.text = "Status: Siap dipakai."
                    if (pendingAutoDownload) {
                        pendingAutoDownload = false
                        checkPermissionAndDownload()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    tvEngineVersion.text = "Gagal inisialisasi engine"
                    tvStatus.text = "Error init: ${e.message}"
                    appendLog("[ERROR] ${e.message}")
                }
            }
        }
    }

    private fun updateEngine() {
        if (isDownloading) return
        btnUpdateEngine.isEnabled = false
        tvStatus.text = "Status: Mengupdate engine yt-dlp..."
        appendLog("[INFO] Mengecek update yt-dlp terbaru...")

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val status = YoutubeDL.getInstance().updateYoutubeDL(applicationContext)
                val version = YoutubeDL.getInstance().version(applicationContext) ?: "updated"
                withContext(Dispatchers.Main) {
                    tvEngineVersion.text = "Engine yt-dlp: $version + FFmpeg siap"
                    tvStatus.text = "Status: Update selesai ($status)"
                    appendLog("[INFO] Update result: $status (v$version)")
                    btnUpdateEngine.isEnabled = true
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Status: Gagal update"
                    appendLog("[ERROR] Update gagal: ${e.message}")
                    btnUpdateEngine.isEnabled = true
                }
            }
        }
    }

    private fun importCookieFile(uri: Uri) {
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                cookieFile.outputStream().use { output -> input.copyTo(output) }
            }
            refreshCookieUI()
            Toast.makeText(this, "cookies.txt berhasil di-import!", Toast.LENGTH_SHORT).show()
            appendLog("[INFO] File cookies.txt berhasil di-import.")
        } catch (e: Exception) {
            Toast.makeText(this, "Gagal import: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun pasteFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (clip.isBlank()) {
            Toast.makeText(this, "Clipboard kosong", Toast.LENGTH_SHORT).show()
            return
        }
        etUrl.setText(normalizeXUrl(clip))
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            val cleaned = normalizeXUrl(sharedText)
            etUrl.setText(cleaned)
            if (switchAutoShare.isChecked && cleaned.startsWith("http")) {
                if (isEngineReady && !isDownloading) {
                    checkPermissionAndDownload()
                } else {
                    pendingAutoDownload = true
                }
            }
        }
    }

    private fun normalizeXUrl(raw: String): String {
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

    private fun checkPermissionAndDownload() {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                return
            }
        }
        startDownload()
    }

    private fun cancelDownload() {
        YoutubeDL.getInstance().destroyProcessById(PROCESS_ID)
        appendLog("[WARN] Membatalkan proses download...")
    }

    private fun setProgressIndeterminateSafe(indeterminate: Boolean) {
        if (progressBar.isIndeterminate == indeterminate) return
        progressBar.visibility = View.INVISIBLE
        progressBar.isIndeterminate = indeterminate
        progressBar.visibility = View.VISIBLE
    }

    private fun startDownload() {
        val rawUrl = etUrl.text?.toString()?.trim().orEmpty()
        if (rawUrl.isEmpty()) {
            Toast.makeText(this, "Masukkan link X dulu", Toast.LENGTH_SHORT).show()
            return
        }
        if (!isEngineReady || isDownloading) return

        val url = normalizeXUrl(rawUrl)
        etUrl.setText(url)

        val selectedChip = chipGroupQuality.checkedChipId
        val isAudioOnly = selectedChip == R.id.chipMp3
        val useTurbo = switchTurbo.isChecked

        isDownloading = true
        btnDownload.isEnabled = false
        btnUpdateEngine.isEnabled = false
        btnCancel.visibility = View.VISIBLE
        setProgressIndeterminateSafe(true)
        tvStatus.text = "Status: Menganalisis link..."
        tvLog.text = "> yt-dlp $url\n"

        lifecycleScope.launch(Dispatchers.IO) {
            val tempDir = File(cacheDir, "dl_temp").apply {
                deleteRecursively()
                mkdirs()
            }

            try {
                val request = YoutubeDLRequest(url).apply {
                    addOption("-o", "${tempDir.absolutePath}/X_%(uploader_id)s_%(id)s_%(autonumber)s.%(ext)s")
                    addOption("--no-part")
                    addOption("--retries", "5")
                    addOption("--fragment-retries", "5")

                    if (useTurbo) {
                        addOption("--concurrent-fragments", "8")
                    }

                    if (isAudioOnly) {
                        addOption("-x")
                        addOption("--audio-format", "mp3")
                        addOption("--audio-quality", "0")
                    } else {
                        val formatStr = when (selectedChip) {
                            R.id.chip720 -> "bestvideo[height<=720][ext=mp4]+bestaudio[ext=m4a]/best[height<=720][ext=mp4]/best[height<=720]/best"
                            R.id.chip480 -> "bestvideo[height<=480][ext=mp4]+bestaudio[ext=m4a]/best[height<=480][ext=mp4]/best[height<=480]/best"
                            else -> "bestvideo[ext=mp4]+bestaudio[ext=m4a]/best[ext=mp4]/best"
                        }
                        addOption("-f", formatStr)
                        addOption("--merge-output-format", "mp4")
                    }

                    if (cookieFile.exists() && cookieFile.length() > 20) {
                        addOption("--cookies", cookieFile.absolutePath)
                    }
                }

                YoutubeDL.getInstance().execute(request, PROCESS_ID) { progress, etaInSeconds, line ->
                    runOnUiThread {
                        if (progress >= 0f) {
                            setProgressIndeterminateSafe(false)
                            progressBar.progress = progress.toInt().coerceIn(0, 100)
                            val etaText = if (etaInSeconds > 0L) " | ETA ${etaInSeconds}s" else ""
                            tvStatus.text = "Downloading: ${progress.toInt()}%$etaText"
                        }
                        if (!line.isNullOrBlank()) {
                            appendLog(line)
                        }
                    }
                }

                val downloadedFiles = tempDir.listFiles()
                    ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
                    ?: emptyList()

                if (downloadedFiles.isEmpty()) {
                    throw Exception("Tidak ada media yang berhasil didownload. Coba login X / update yt-dlp.")
                }

                downloadedFiles.forEach { file ->
                    saveMediaToDevice(file, isAudioOnly)
                }
                tempDir.deleteRecursively()

                val folderLabel = if (isAudioOnly) "Music/XDownloader" else "Movies/XDownloader"
                withContext(Dispatchers.Main) {
                    setProgressIndeterminateSafe(false)
                    progressBar.progress = 100
                    tvStatus.text = "Selesai! ${downloadedFiles.size} file masuk ke $folderLabel"
                    appendLog("[DONE] Tersimpan di $folderLabel")
                    Toast.makeText(this@MainActivity, "Berhasil didownload!", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                tempDir.deleteRecursively()
                withContext(Dispatchers.Main) {
                    setProgressIndeterminateSafe(false)
                    progressBar.progress = 0
                    val msg = e.message ?: "Terjadi kesalahan"
                    tvStatus.text = "Gagal / Dibatalkan"
                    appendLog("[ERROR] $msg")
                }
            } finally {
                withContext(Dispatchers.Main) {
                    isDownloading = false
                    btnDownload.isEnabled = true
                    btnUpdateEngine.isEnabled = true
                    btnCancel.visibility = View.GONE
                }
            }
        }
    }

    private fun saveMediaToDevice(sourceFile: File, isAudio: Boolean) {
        val mimeType = when (sourceFile.extension.lowercase()) {
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            else -> if (isAudio) "audio/mpeg" else "video/mp4"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = if (isAudio) {
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }
            val relDir = if (isAudio) {
                "${Environment.DIRECTORY_MUSIC}/XDownloader"
            } else {
                "${Environment.DIRECTORY_MOVIES}/XDownloader"
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, sourceFile.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            val uri = contentResolver.insert(collection, values)
                ?: throw Exception("Gagal menyimpan file ke MediaStore")

            contentResolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { it.copyTo(out) }
            }

            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
        } else {
            @Suppress("DEPRECATION")
            val baseDir = Environment.getExternalStoragePublicDirectory(
                if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
            )
            val destDir = File(baseDir, "XDownloader").apply { mkdirs() }
            val destFile = File(destDir, sourceFile.name)
            sourceFile.copyTo(destFile, overwrite = true)
            MediaScannerConnection.scanFile(this, arrayOf(destFile.absolutePath), arrayOf(mimeType), null)
        }
    }

    private fun appendLog(line: String) {
        val current = tvLog.text.toString()
        val lines = (current + "\n" + line).lines().takeLast(25)
        tvLog.text = lines.joinToString("\n")
    }
}
