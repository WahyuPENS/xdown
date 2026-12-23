package com.xdown.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var btnSettings: ImageButton

    private lateinit var tabHome: ScrollView
    private lateinit var tabVault: LinearLayout
    private var activeTab = 0

    private lateinit var iconHome: ImageView
    private lateinit var iconVault: ImageView
    private lateinit var lblHome: TextView
    private lateinit var lblVault: TextView

    private lateinit var etUrl: EditText
    private lateinit var btnClearUrl: ImageButton
    private lateinit var btnPaste: ImageButton
    private lateinit var layoutPreviewLoading: LinearLayout
    private lateinit var cardPreview: LinearLayout
    private lateinit var ivPreviewThumb: ImageView
    private lateinit var tvPreviewTitle: TextView
    private lateinit var tvPreviewMeta: TextView
    private lateinit var btnDismissPreview: ImageButton
    private lateinit var rgQuality: RadioGroup
    private lateinit var btnDownload: MaterialButton
    private lateinit var btnCancel: MaterialButton
    private lateinit var cardProgress: LinearLayout
    private lateinit var tvStatus: TextView
    private lateinit var tvQueueBadge: TextView
    private lateinit var tvProgressPct: TextView
    private lateinit var btnDismissProgress: ImageButton
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var speedGraph: SpeedGraphView
    private lateinit var btnToggleLog: LinearLayout
    private lateinit var ivLogChevron: ImageView
    private lateinit var tvLog: TextView
    private lateinit var layoutRecentSection: LinearLayout
    private lateinit var recentContainer: LinearLayout
    private lateinit var tvEmptyHomeHint: TextView

    private lateinit var tvVaultTitle: TextView
    private lateinit var chipFilterAll: TextView
    private lateinit var chipFilterPrivate: TextView
    private lateinit var layoutVaultEmpty: LinearLayout
    private lateinit var vaultListContainer: LinearLayout
    private lateinit var vaultManager: VaultManager
    private var vaultFilterPrivateOnly = false

    private var pendingJobAfterPerm: DownloadJob? = null
    private var pendingAutoShareUrl: String? = null
    private var previewJob: Job? = null
    private var lastPreviewUrl: String = ""
    private var suppressUrlWatcher = false
    private var lastVaultRevision = -1
    private var lastAutoExpandedLog = false
    private var isResumedState = false
    private var askedNotifPerm = false
    private var activeResolverDialog: StreamResolverDialog? = null
    private var activeResolverUrlShown: String? = null

    private val pickCookieLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let { importCookieFile(it) }
    }

    private val loginLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            DownloadEngine.notifyAuthUpdated()
        }
    }

    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    private val legacyStoragePermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val job = pendingJobAfterPerm
        pendingJobAfterPerm = null
        if (granted && job != null) enqueueJob(job)
        else Toast.makeText(this, "Izin penyimpanan diperlukan", Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val root = findViewById<LinearLayout>(R.id.rootContainer)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        DownloadEngine.ensureInitialized(applicationContext)
        vaultManager = VaultManager(this)

        bindViews()
        refreshVaultUI()
        observeEngine()
        handleShareIntent(intent)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (activeTab != 0) {
                    switchTab(0)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        isResumedState = true
        maybeShowResolverDialog(DownloadEngine.state.value.pendingResolverUrl)
    }

    override fun onPause() {
        isResumedState = false
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    override fun onDestroy() {
        activeResolverDialog?.detachWithoutResult()
        activeResolverDialog = null
        activeResolverUrlShown = null
        previewJob?.cancel()
        MediaPreviewFetcher.cancelProbe()
        super.onDestroy()
    }

    private fun observeEngine() {
        lifecycleScope.launch {
            DownloadEngine.state.collect { st ->
                renderEngineState(st)
            }
        }
    }

    private fun renderEngineState(st: DownloadUiState) {
        btnDownload.isEnabled = st.isEngineReady && !st.isUpdatingEngine
        btnDownload.text = when {
            st.engineInitFailed -> "Gagal menyiapkan"
            !st.isEngineReady -> "Menyiapkan..."
            st.isDownloading -> "Tambah ke antrean"
            else -> "Unduh"
        }
        btnCancel.visibility = if (st.isDownloading) View.VISIBLE else View.GONE

        cardProgress.visibility = if (st.showProgressCard) View.VISIBLE else View.GONE
        btnDismissProgress.visibility = if (!st.isDownloading && !st.isUpdatingEngine && st.showProgressCard) {
            View.VISIBLE
        } else {
            View.GONE
        }
        tvStatus.text = st.statusText

        if (st.queueCount > 0) {
            tvQueueBadge.visibility = View.VISIBLE
            tvQueueBadge.text = "+${st.queueCount} antrean"
        } else {
            tvQueueBadge.visibility = View.GONE
        }

        if (st.progressPct < 0) {
            setProgressIndeterminateSafe(true)
            tvProgressPct.text = ""
        } else {
            setProgressIndeterminateSafe(false)
            progressBar.progress = st.progressPct
            tvProgressPct.text = if (st.progressPct > 0) "${st.progressPct}%" else ""
        }

        speedGraph.visibility = if (st.showSpeedGraph) View.VISIBLE else View.GONE
        if (st.showSpeedGraph) {
            speedGraph.setData(st.speedSamples, st.currentSpeedKbps, st.peakSpeedKbps)
        }

        tvLog.text = st.logs.joinToString("\n")
        if (st.autoExpandLog && !lastAutoExpandedLog) {
            tvLog.visibility = View.VISIBLE
            ivLogChevron.rotation = 180f
        }
        lastAutoExpandedLog = st.autoExpandLog

        if (st.vaultRevision != lastVaultRevision) {
            lastVaultRevision = st.vaultRevision
            refreshVaultUI()
        }

        if (st.isEngineReady && pendingAutoShareUrl != null) {
            val queued = pendingAutoShareUrl!!
            pendingAutoShareUrl = null
            checkPermAndEnqueue(DownloadJob(queued, selectedQuality()))
        }

        st.resolverPreview?.let { info ->
            DownloadEngine.clearResolverPreview()
            if (cardPreview.visibility != View.VISIBLE) {
                lifecycleScope.launch {
                    val bmp = withContext(Dispatchers.IO) {
                        MediaPreviewFetcher.downloadThumbnail(info.thumbnailUrl, DownloadEngine.isBypassEnabled(), info.referer)
                    }
                    showPreviewCard(LinkPreviewData(info.title, info.host, bmp, info.thumbnailUrl))
                }
            }
        }

        if (st.pendingResolverUrl == null && activeResolverDialog != null) {
            activeResolverDialog?.detachWithoutResult()
            activeResolverDialog = null
            activeResolverUrlShown = null
        } else {
            maybeShowResolverDialog(st.pendingResolverUrl)
        }
    }

    private fun maybeShowResolverDialog(url: String?) {
        if (url.isNullOrBlank() || !isResumedState || isFinishing || isDestroyed) return
        if (activeResolverDialog != null && activeResolverUrlShown == url) return

        activeResolverUrlShown = url
        val dlg = StreamResolverDialog(this, url, DownloadEngine.isBypassEnabled()) { result ->
            activeResolverDialog = null
            activeResolverUrlShown = null
            DownloadEngine.submitResolverResult(result)
        }
        activeResolverDialog = dlg
        dlg.show()
    }

    private fun bindViews() {
        btnSettings = findViewById(R.id.btnSettings)

        tabHome = findViewById(R.id.tabHome)
        tabVault = findViewById(R.id.tabVault)

        iconHome = findViewById(R.id.iconHome)
        iconVault = findViewById(R.id.iconVault)
        lblHome = findViewById(R.id.lblHome)
        lblVault = findViewById(R.id.lblVault)

        findViewById<LinearLayout>(R.id.navHome).setOnClickListener { switchTab(0) }
        findViewById<LinearLayout>(R.id.navVault).setOnClickListener { switchTab(1) }

        etUrl = findViewById(R.id.etUrl)
        btnClearUrl = findViewById(R.id.btnClearUrl)
        btnPaste = findViewById(R.id.btnPaste)
        layoutPreviewLoading = findViewById(R.id.layoutPreviewLoading)
        cardPreview = findViewById(R.id.cardPreview)
        ivPreviewThumb = findViewById(R.id.ivPreviewThumb)
        tvPreviewTitle = findViewById(R.id.tvPreviewTitle)
        tvPreviewMeta = findViewById(R.id.tvPreviewMeta)
        btnDismissPreview = findViewById(R.id.btnDismissPreview)
        rgQuality = findViewById(R.id.rgQuality)
        btnDownload = findViewById(R.id.btnDownload)
        btnCancel = findViewById(R.id.btnCancel)
        cardProgress = findViewById(R.id.cardProgress)
        tvStatus = findViewById(R.id.tvStatus)
        tvQueueBadge = findViewById(R.id.tvQueueBadge)
        tvProgressPct = findViewById(R.id.tvProgressPct)
        btnDismissProgress = findViewById(R.id.btnDismissProgress)
        progressBar = findViewById(R.id.progressBar)
        speedGraph = findViewById(R.id.speedGraph)
        btnToggleLog = findViewById(R.id.btnToggleLog)
        ivLogChevron = findViewById(R.id.ivLogChevron)
        tvLog = findViewById(R.id.tvLog)
        layoutRecentSection = findViewById(R.id.layoutRecentSection)
        recentContainer = findViewById(R.id.recentContainer)
        tvEmptyHomeHint = findViewById(R.id.tvEmptyHomeHint)

        tvVaultTitle = findViewById(R.id.tvVaultTitle)
        chipFilterAll = findViewById(R.id.chipFilterAll)
        chipFilterPrivate = findViewById(R.id.chipFilterPrivate)
        layoutVaultEmpty = findViewById(R.id.layoutVaultEmpty)
        vaultListContainer = findViewById(R.id.vaultListContainer)

        btnSettings.setOnClickListener { openSettingsSheet() }

        etUrl.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val text = s?.toString()?.trim().orEmpty()
                btnClearUrl.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
                if (suppressUrlWatcher) return
                if (text.isEmpty()) {
                    clearPreview()
                } else if (text.startsWith("http://") || text.startsWith("https://")) {
                    scheduleLinkPreview(DownloadEngine.normalizeUrl(text), immediate = false)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnClearUrl.setOnClickListener {
            setUrlTextSilently("")
            clearPreview()
        }
        btnDismissPreview.setOnClickListener { clearPreview() }
        btnDismissProgress.setOnClickListener { DownloadEngine.dismissProgressCard() }
        btnPaste.setOnClickListener { pasteFromClipboard() }
        btnDownload.setOnClickListener { submitUrlFromHome() }
        btnCancel.setOnClickListener { DownloadEngine.cancelAll() }

        etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                hideKeyboard(etUrl)
                submitUrlFromHome()
                true
            } else false
        }

        btnToggleLog.setOnClickListener {
            val showing = tvLog.visibility == View.VISIBLE
            tvLog.visibility = if (showing) View.GONE else View.VISIBLE
            ivLogChevron.rotation = if (showing) 0f else 180f
        }

        findViewById<TextView>(R.id.btnSeeAllVault).setOnClickListener { switchTab(1) }

        chipFilterAll.setOnClickListener {
            vaultFilterPrivateOnly = false
            updateVaultFilterStyle()
            refreshVaultUI()
        }
        chipFilterPrivate.setOnClickListener {
            vaultFilterPrivateOnly = true
            updateVaultFilterStyle()
            refreshVaultUI()
        }
    }

    private fun setUrlTextSilently(text: String) {
        suppressUrlWatcher = true
        etUrl.setText(text)
        etUrl.setSelection(text.length)
        btnClearUrl.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        suppressUrlWatcher = false
    }

    private fun selectedQuality(): QualityMode = when (rgQuality.checkedRadioButtonId) {
        R.id.rb720 -> QualityMode.P720
        R.id.rb480 -> QualityMode.P480
        R.id.rbMp3 -> QualityMode.MP3
        else -> QualityMode.MAX
    }

    private fun clearPreview() {
        previewJob?.cancel()
        MediaPreviewFetcher.cancelProbe()
        lastPreviewUrl = ""
        layoutPreviewLoading.visibility = View.GONE
        cardPreview.visibility = View.GONE
        ivPreviewThumb.setImageDrawable(null)
    }

    private fun scheduleLinkPreview(cleanUrl: String, immediate: Boolean) {
        if (cleanUrl == lastPreviewUrl && !immediate) return
        previewJob?.cancel()
        MediaPreviewFetcher.cancelProbe()
        lastPreviewUrl = cleanUrl

        previewJob = lifecycleScope.launch {
            if (!immediate) delay(550L)
            if (cleanUrl != lastPreviewUrl) return@launch

            layoutPreviewLoading.visibility = View.VISIBLE
            cardPreview.visibility = View.GONE

            val st = DownloadEngine.state.value
            val data = withContext(Dispatchers.IO) {
                MediaPreviewFetcher.fetchPreview(
                    url = cleanUrl,
                    useBypass = DownloadEngine.isBypassEnabled(),
                    cookieFile = DownloadEngine.getCookieFile(),
                    allowHeavyProbe = st.isEngineReady && !st.isDownloading
                )
            }

            if (cleanUrl != lastPreviewUrl) return@launch
            layoutPreviewLoading.visibility = View.GONE

            if (data != null && (data.bitmap != null || data.title.isNotBlank())) {
                showPreviewCard(data)
            } else {
                cardPreview.visibility = View.GONE
            }
        }
    }

    private fun showPreviewCard(data: LinkPreviewData) {
        tvPreviewTitle.text = data.title.ifBlank { "Tautan siap diunduh" }
        tvPreviewMeta.text = data.meta
        if (data.bitmap != null) {
            ivPreviewThumb.setImageBitmap(data.bitmap)
        } else {
            ivPreviewThumb.setImageResource(R.drawable.ic_app_icon)
        }
        cardPreview.visibility = View.VISIBLE
    }

    private fun openSettingsSheet() {
        val dialog = BottomSheetDialog(this)
        val view = LayoutInflater.from(this).inflate(R.layout.sheet_settings, null)
        dialog.setContentView(view)
        dialog.window?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?.setBackgroundColor(Color.TRANSPARENT)

        val swBypass = view.findViewById<MaterialSwitch>(R.id.switchBypass)
        val swPrivate = view.findViewById<MaterialSwitch>(R.id.switchPrivateMode)
        val tvAuthStatus = view.findViewById<TextView>(R.id.tvSettingAuthStatus)
        val btnClearCookie = view.findViewById<ImageButton>(R.id.btnSettingClearCookie)
        val swTurbo = view.findViewById<MaterialSwitch>(R.id.switchTurbo)
        val swAutoShare = view.findViewById<MaterialSwitch>(R.id.switchAutoShare)
        val btnUpdate = view.findViewById<MaterialButton>(R.id.btnSettingUpdateEngine)
        val tvVer = view.findViewById<TextView>(R.id.tvSettingEngineVer)

        swBypass.isChecked = DownloadEngine.isBypassEnabled()
        swPrivate.isChecked = DownloadEngine.isPrivateMode()
        swTurbo.isChecked = DownloadEngine.isTurboMode()
        swAutoShare.isChecked = DownloadEngine.isAutoShare()
        tvVer.text = "xdown v2.0 · by : wahyu wardana"

        val cookieFile = DownloadEngine.getCookieFile()
        val hasCookie = cookieFile.exists() && cookieFile.length() > 20
        tvAuthStatus.text = if (hasCookie) "Aktif" else "Belum masuk"
        tvAuthStatus.setTextColor(ContextCompat.getColor(this, if (hasCookie) R.color.status_green else R.color.text_muted))
        btnClearCookie.visibility = if (hasCookie) View.VISIBLE else View.GONE

        swBypass.setOnCheckedChangeListener { _, checked ->
            DownloadEngine.setBypassEnabled(checked)
            Toast.makeText(
                this,
                if (checked) "Jalur anti-blokir diaktifkan" else "Jalur anti-blokir dimatikan",
                Toast.LENGTH_SHORT
            ).show()
        }

        swPrivate.setOnCheckedChangeListener { _, checked ->
            DownloadEngine.setPrivateMode(checked)
            Toast.makeText(
                this,
                if (checked) "Mode Privat aktif" else "Mode Privat nonaktif",
                Toast.LENGTH_SHORT
            ).show()
        }

        swTurbo.setOnCheckedChangeListener { _, checked -> DownloadEngine.setTurboMode(checked) }
        swAutoShare.setOnCheckedChangeListener { _, checked -> DownloadEngine.setAutoShare(checked) }

        view.findViewById<MaterialButton>(R.id.btnSettingLoginX).setOnClickListener {
            dialog.dismiss()
            loginLauncher.launch(Intent(this, LoginActivity::class.java))
        }
        view.findViewById<MaterialButton>(R.id.btnSettingImportCookie).setOnClickListener {
            dialog.dismiss()
            pickCookieLauncher.launch(arrayOf("text/plain", "*/*"))
        }
        btnClearCookie.setOnClickListener {
            if (cookieFile.exists()) cookieFile.delete()
            dialog.dismiss()
            Toast.makeText(this, "Sesi dihapus", Toast.LENGTH_SHORT).show()
        }

        val st = DownloadEngine.state.value
        btnUpdate.isEnabled = st.isEngineReady && !st.isDownloading && !st.isUpdatingEngine
        btnUpdate.setOnClickListener {
            dialog.dismiss()
            DownloadEngine.updateEngine { ok ->
                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity,
                        if (ok) "Mesin unduhan diperbarui" else "Gagal memperbarui mesin unduhan",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        dialog.show()
    }

    private fun switchTab(index: Int) {
        activeTab = index
        tabHome.visibility = if (index == 0) View.VISIBLE else View.GONE
        tabVault.visibility = if (index == 1) View.VISIBLE else View.GONE

        val activeColor = ContextCompat.getColor(this, R.color.text_primary)
        val mutedColor = ContextCompat.getColor(this, R.color.text_muted)

        iconHome.setColorFilter(if (index == 0) activeColor else mutedColor)
        iconVault.setColorFilter(if (index == 1) activeColor else mutedColor)
        lblHome.setTextColor(if (index == 0) activeColor else mutedColor)
        lblVault.setTextColor(if (index == 1) activeColor else mutedColor)

        if (index == 1) refreshVaultUI()
    }

    private fun updateVaultFilterStyle() {
        val activeText = ContextCompat.getColor(this, R.color.primary_btn_text)
        val mutedText = ContextCompat.getColor(this, R.color.text_secondary)
        if (vaultFilterPrivateOnly) {
            chipFilterAll.setBackgroundResource(R.drawable.bg_pill_muted)
            chipFilterAll.setTextColor(mutedText)
            chipFilterPrivate.setBackgroundResource(R.drawable.bg_pill_blue)
            chipFilterPrivate.setTextColor(activeText)
        } else {
            chipFilterAll.setBackgroundResource(R.drawable.bg_pill_blue)
            chipFilterAll.setTextColor(activeText)
            chipFilterPrivate.setBackgroundResource(R.drawable.bg_pill_muted)
            chipFilterPrivate.setTextColor(mutedText)
        }
    }

    private fun refreshVaultUI() {
        val allItems = vaultManager.getItems()
        val filtered = if (vaultFilterPrivateOnly) allItems.filter { it.isPrivate } else allItems

        tvVaultTitle.text = if (vaultFilterPrivateOnly) "Privat (${filtered.size})" else "Semua unduhan (${filtered.size})"
        layoutVaultEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        vaultListContainer.removeAllViews()
        filtered.forEach { item ->
            vaultListContainer.addView(createVaultRow(item, vaultListContainer))
        }

        val recent = allItems.take(4)
        layoutRecentSection.visibility = if (recent.isEmpty()) View.GONE else View.VISIBLE
        tvEmptyHomeHint.visibility = if (recent.isEmpty()) View.VISIBLE else View.GONE
        recentContainer.removeAllViews()
        recent.forEach { item ->
            recentContainer.addView(createVaultRow(item, recentContainer))
        }
    }

    private fun createVaultRow(item: VaultItem, parent: LinearLayout): View {
        val row = LayoutInflater.from(this).inflate(R.layout.item_vault, parent, false)
        val ivThumb = row.findViewById<ImageView>(R.id.ivVaultThumb)
        val tvBadge = row.findViewById<TextView>(R.id.tvVaultBadge)

        tvBadge.text = if (item.isAudio) "MP3" else "MP4"
        ivThumb.tag = item.id

        if (!item.isAudio) {
            val cached = VaultThumbnailLoader.getCached(item.id)
            if (cached != null) {
                ivThumb.setImageBitmap(cached)
                ivThumb.visibility = View.VISIBLE
                tvBadge.visibility = View.GONE
            } else {
                lifecycleScope.launch {
                    val bmp = withContext(Dispatchers.IO) { VaultThumbnailLoader.load(applicationContext, item) }
                    if (bmp != null && ivThumb.tag == item.id) {
                        ivThumb.setImageBitmap(bmp)
                        ivThumb.visibility = View.VISIBLE
                        tvBadge.visibility = View.GONE
                    }
                }
            }
        }

        row.findViewById<TextView>(R.id.tvVaultName).text = item.name
        row.findViewById<TextView>(R.id.tvVaultPrivateTag).visibility = if (item.isPrivate) View.VISIBLE else View.GONE
        row.findViewById<TextView>(R.id.tvVaultMeta).text = vaultManager.formatMeta(item)

        row.findViewById<ImageButton>(R.id.btnVaultPlay).setOnClickListener { openVaultItem(item, share = false) }
        row.findViewById<ImageButton>(R.id.btnVaultShare).setOnClickListener { openVaultItem(item, share = true) }
        row.findViewById<ImageButton>(R.id.btnVaultDelete).setOnClickListener { confirmDeleteVaultItem(item) }
        return row
    }

    private fun confirmDeleteVaultItem(item: VaultItem) {
        AlertDialog.Builder(this)
            .setTitle("Hapus item")
            .setMessage(item.name)
            .setPositiveButton("Hapus permanen") { _, _ ->
                try {
                    if (item.filePath.isNotBlank()) {
                        File(item.filePath).delete()
                    } else if (item.uriString.isNotBlank()) {
                        contentResolver.delete(Uri.parse(item.uriString), null, null)
                    }
                } catch (_: Exception) {}
                vaultManager.removeItem(item.id)
                refreshVaultUI()
            }
            .setNeutralButton("Hapus dari daftar") { _, _ ->
                vaultManager.removeItem(item.id)
                refreshVaultUI()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun openVaultItem(item: VaultItem, share: Boolean) {
        val uri: Uri? = when {
            item.filePath.isNotBlank() -> {
                val f = File(item.filePath)
                if (f.exists()) FileProvider.getUriForFile(this, "${packageName}.fileprovider", f) else null
            }
            item.uriString.isNotBlank() -> Uri.parse(item.uriString)
            else -> null
        }

        if (uri == null) {
            Toast.makeText(this, "File tidak ditemukan atau sudah dipindah", Toast.LENGTH_SHORT).show()
            return
        }

        try {
            val intent = if (share) {
                Intent(Intent.ACTION_SEND).apply {
                    type = item.mimeType
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } else {
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, item.mimeType)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            startActivity(Intent.createChooser(intent, if (share) "Bagikan media" else "Putar dengan"))
        } catch (_: Exception) {
            Toast.makeText(this, "Tidak ada aplikasi pemutar yang cocok", Toast.LENGTH_SHORT).show()
        }
    }

    private fun importCookieFile(uri: Uri) {
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                DownloadEngine.getCookieFile().outputStream().use { output -> input.copyTo(output) }
            }
            Toast.makeText(this, "Sesi berhasil diimpor", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(this, "Gagal mengimpor sesi", Toast.LENGTH_LONG).show()
        }
    }

    private fun pasteFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (clip.isBlank()) {
            Toast.makeText(this, "Clipboard kosong", Toast.LENGTH_SHORT).show()
            return
        }
        val clean = DownloadEngine.normalizeUrl(clip)
        setUrlTextSilently(clean)
        if (clean.startsWith("http")) {
            scheduleLinkPreview(clean, immediate = true)
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            val cleaned = DownloadEngine.normalizeUrl(sharedText)
            switchTab(0)
            setUrlTextSilently(cleaned)
            if (cleaned.startsWith("http")) {
                scheduleLinkPreview(cleaned, immediate = true)
            }
            if (DownloadEngine.isAutoShare() && cleaned.startsWith("http")) {
                if (DownloadEngine.state.value.isEngineReady) {
                    checkPermAndEnqueue(DownloadJob(cleaned, selectedQuality()))
                } else {
                    pendingAutoShareUrl = cleaned
                }
            }
        }
    }

    private fun submitUrlFromHome() {
        val rawUrl = etUrl.text?.toString()?.trim().orEmpty()
        if (rawUrl.isEmpty()) {
            Toast.makeText(this, "Tempel tautan media terlebih dahulu", Toast.LENGTH_SHORT).show()
            return
        }
        val clean = DownloadEngine.normalizeUrl(rawUrl)
        setUrlTextSilently(clean)
        checkPermAndEnqueue(DownloadJob(clean, selectedQuality()))
    }

    private fun checkPermAndEnqueue(job: DownloadJob) {
        if (!DownloadEngine.state.value.isEngineReady) {
            Toast.makeText(this, "Mesin masih disiapkan...", Toast.LENGTH_SHORT).show()
            return
        }

        if (Build.VERSION.SDK_INT >= 33 && !askedNotifPerm) {
            val perm = "android.permission.POST_NOTIFICATIONS"
            if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
                askedNotifPerm = true
                notifPermLauncher.launch(perm)
            }
        }

        if (!DownloadEngine.isPrivateMode() && Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingJobAfterPerm = job
                legacyStoragePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                return
            }
        }
        enqueueJob(job)
    }

    private fun enqueueJob(job: DownloadJob) {
        val msg = DownloadEngine.enqueue(job)
        if (msg.isNotBlank()) {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun setProgressIndeterminateSafe(indeterminate: Boolean) {
        if (progressBar.isIndeterminate == indeterminate) return
        progressBar.visibility = View.INVISIBLE
        progressBar.isIndeterminate = indeterminate
        progressBar.visibility = View.VISIBLE
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(view.windowToken, 0)
    }
}
