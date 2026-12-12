package com.example.filemanagementapp.preview

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.VideoView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.ui.PlayerView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import coil.load
import com.example.filemanagementapp.R
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.example.filemanagementapp.data.explorer.network.ExplorerNetworkModule
import com.example.filemanagementapp.data.explorer.repository.ExplorerRepository
import com.example.filemanagementapp.download.ExplorerDownloadService
import com.example.filemanagementapp.explorer.ExplorerItem
import com.example.filemanagementapp.explorer.FolderPickerAdapter
import com.example.filemanagementapp.explorer.FolderPickerEntry
import com.example.filemanagementapp.security.E2eeCryptoManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class FilePreviewActivity : AppCompatActivity() {
    private lateinit var scrimView: View
    private lateinit var bottomSheet: View
    private lateinit var fileInfoContent: View
    private lateinit var aiAnalysisContent: View
    private lateinit var sheetHeaderIcon: ImageView
    private lateinit var sheetTitleText: TextView
    private lateinit var fileInfoTab: LinearLayout
    private lateinit var aiAnalysisTab: LinearLayout
    private lateinit var aiAnalysisIconBg: View
    private lateinit var aiAnalysisIcon: ImageView
    private lateinit var aiAnalysisLabel: TextView
    private lateinit var objectTagsTitle: TextView
    private lateinit var titleText: TextView
    private lateinit var previewImage: ImageView
    private lateinit var previewVideo: PlayerView
    private lateinit var previewPdfRecycler: androidx.recyclerview.widget.RecyclerView
    private lateinit var previewDocxWebView: android.webkit.WebView
    private lateinit var previewUnsupported: View
    private lateinit var previewLoadingIndicator: ProgressBar
    private lateinit var openExternallyButton: com.google.android.material.button.MaterialButton
    private lateinit var previewInfoNameValue: TextView
    private lateinit var previewInfoTypeValue: TextView
    private lateinit var previewInfoSizeValue: TextView
    private lateinit var previewInfoUploadedValue: TextView
    private lateinit var previewInfoModifiedValue: TextView
    private lateinit var showProcessedImageSwitch: androidx.appcompat.widget.SwitchCompat
    
    private lateinit var previewActionHandler: PreviewActionHandler
    private lateinit var previewRenderHelper: PreviewRenderHelper

    private lateinit var explorerRepository: ExplorerRepository
    private var explorerItem: ExplorerItem? = null
    private var isModified = false
    private var username: String = ""
    private var decryptedPreviewFile: File? = null

    private val ucropLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val resultUri = com.yalantis.ucrop.UCrop.getOutput(result.data!!)
            if (resultUri != null) {
                showSaveImageOptionsDialog(resultUri)
            }
        } else if (result.resultCode == com.yalantis.ucrop.UCrop.RESULT_ERROR && result.data != null) {
            val cropError = com.yalantis.ucrop.UCrop.getError(result.data!!)
            android.widget.Toast.makeText(this, getString(R.string.preview_toast_crop_error, cropError?.message.orEmpty()), android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private var annotatingPdfPageIndex: Int? = null

    private val photoEditorLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val resultUri = result.data?.getParcelableExtra<Uri>(PhotoEditorActivity.EXTRA_OUTPUT_URI)
            if (resultUri != null) {
                val pageIdx = annotatingPdfPageIndex
                if (pageIdx != null) {
                    annotatingPdfPageIndex = null
                    handleAnnotatedPdfPage(pageIdx, resultUri)
                } else {
                    showSaveImageOptionsDialog(resultUri)
                }
            }
        } else {
            annotatingPdfPageIndex = null
        }
    }

    private val mergePdfPickerLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            handleMergeWithExternalPdf(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        explorerItem = intent.getSerializableExtra(EXTRA_EXPLORER_ITEM) as? ExplorerItem
        username = intent.getStringExtra(EXTRA_USERNAME).orEmpty()
        android.util.Log.d("SHARE_DEBUG", "[FilePreviewActivity] name=${explorerItem?.name}, path=${explorerItem?.path}, owner=${explorerItem?.ownerUsername}, isShared=${explorerItem?.isSharedItem}, perm=${explorerItem?.permission}")
        
        explorerRepository = ExplorerRepository(
            appContext = applicationContext,
            explorerApiService = ExplorerNetworkModule.explorerApiService,
            gson = ExplorerNetworkModule.gson
        )
        enableEdgeToEdge()
        setContentView(R.layout.activity_file_preview)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        bindViews()
        
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(closePipReceiver, android.content.IntentFilter("com.example.filemanagementapp.CLOSE_PIP"), Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(closePipReceiver, android.content.IntentFilter("com.example.filemanagementapp.CLOSE_PIP"))
        }
        
        previewActionHandler = PreviewActionHandler(
            activity = this,
            username = username,
            explorerRepository = explorerRepository,
            cacheDir = cacheDir,
            onActionComplete = { resultCode, data ->
                if (data != null) {
                    setResult(resultCode, data)
                } else {
                    setResult(resultCode)
                }
                if (resultCode == RESULT_OK || resultCode == RESULT_ACTION_FAVORITE || resultCode == RESULT_ACTION_AI) {
                    finish()
                }
            }
        )

        val previewUrl = intent.getStringExtra(EXTRA_PREVIEW_URL)
            ?.takeIf { it.isNotBlank() }
            ?: explorerItem?.previewUrl
        val analyzedImagePath = intent.getStringExtra(EXTRA_ANALYZED_IMAGE_PATH)
        val rawFileName = intent.getStringExtra(EXTRA_FILE_NAME)
            ?.takeIf { it.isNotBlank() }
            ?: explorerItem?.name.orEmpty()
        val logicalFileName = explorerItem?.displayName
            ?: ExplorerItem.stripEncSuffix(rawFileName)
        val ocrText = intent.getStringExtra(EXTRA_OCR_TEXT).orEmpty()
        val aiTags = intent.getStringArrayListExtra(EXTRA_AI_TAGS).orEmpty()

        val isEncryptedRemoteFile = explorerItem?.isEncryptedFile == true &&
            !previewUrl.isNullOrBlank() &&
            !previewUrl.startsWith("content://") &&
            !previewUrl.startsWith("file://")

        if (isEncryptedRemoteFile && previewUrl != null) {
            previewLoadingIndicator.visibility = View.VISIBLE
            lifecycleScope.launch(Dispatchers.IO) {
                val resolvedUriResult = runCatching {
                    val request = okhttp3.Request.Builder().url(previewUrl).get().build()
                    val tempEncFile = File.createTempFile("preview-enc-", ".enc", cacheDir)
                    try {
                        ExplorerNetworkModule.okHttpClient.newCall(request).execute().use { resp ->
                            if (!resp.isSuccessful) error("HTTP ${resp.code}")
                            val body = resp.body ?: error("Empty response body")
                            tempEncFile.outputStream().use { out ->
                                body.byteStream().use { input ->
                                    input.copyTo(out, bufferSize = 64 * 1024)
                                }
                            }
                        }
                        val safeName = logicalFileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                        val outFile = File(cacheDir, "preview_dec_${System.currentTimeMillis()}_$safeName")
                        outFile.outputStream().use { out ->
                            if (E2eeCryptoManager.isE2eeFile(tempEncFile)) {
                                val resolvedAccountId = explorerItem?.ownerUsername?.takeIf { it.isNotBlank() } ?: username
                                val parsedUri = Uri.parse(previewUrl)
                                val keyParam = parsedUri.getQueryParameter("k")
                                    ?: parsedUri.fragment?.substringAfter("k=", "")?.substringBefore('&')
                                val overrideKey = keyParam?.takeIf { it.isNotBlank() }?.let {
                                    E2eeCryptoManager.decodeKeyFromUrlParam(it)
                                }
                                E2eeCryptoManager.decryptFileToStream(
                                    encFile = tempEncFile,
                                    output = out,
                                    accountId = resolvedAccountId,
                                    overrideKey = overrideKey
                                )
                            } else {
                                tempEncFile.inputStream().use { input ->
                                    input.copyTo(out, bufferSize = 64 * 1024)
                                }
                            }
                        }
                        decryptedPreviewFile = outFile
                        androidx.core.content.FileProvider.getUriForFile(
                            this@FilePreviewActivity,
                            "${packageName}.fileprovider",
                            outFile
                        ).toString()
                    } finally {
                        tempEncFile.delete()
                    }
                }
                withContext(Dispatchers.Main) {
                    previewLoadingIndicator.visibility = View.GONE
                    val finalUrl = resolvedUriResult.getOrNull() ?: previewUrl
                    resolvedUriResult.exceptionOrNull()?.let { err ->
                        val friendlyMsg = if (err is javax.crypto.AEADBadTagException || err.cause is javax.crypto.AEADBadTagException) {
                            "Không thể mở tệp được bảo vệ này trên thiết bị hiện tại"
                        } else {
                            err.message ?: "Không thể giải mã tệp xem trước"
                        }
                        android.widget.Toast.makeText(
                            this@FilePreviewActivity,
                            friendlyMsg,
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                    setupPreview(
                        resolvedPreviewUrl = finalUrl,
                        logicalFileName = logicalFileName,
                        analyzedImagePath = analyzedImagePath,
                        ocrText = ocrText,
                        aiTags = aiTags
                    )
                }
            }
        } else {
            setupPreview(
                resolvedPreviewUrl = previewUrl,
                logicalFileName = logicalFileName,
                analyzedImagePath = analyzedImagePath,
                ocrText = ocrText,
                aiTags = aiTags
            )
        }
    }

    private fun setupPreview(
        resolvedPreviewUrl: String?,
        logicalFileName: String,
        analyzedImagePath: String?,
        ocrText: String,
        aiTags: List<String>
    ) {
        previewRenderHelper = PreviewRenderHelper(
            activity = this,
            item = explorerItem,
            previewUrl = resolvedPreviewUrl,
            analyzedImagePath = analyzedImagePath,
            fileName = logicalFileName,
            ocrText = ocrText,
            aiTags = aiTags
        )

        val appDatabase = com.example.filemanagementapp.data.local.AppDatabase.getInstance(applicationContext)
        val aiAnalysisLocalRepository = com.example.filemanagementapp.data.local.ai.AiAnalysisLocalRepository(
            appDatabase.aiAnalysisCacheDao(),
            ExplorerNetworkModule.gson
        )

        previewRenderHelper.setup(
            onOpenExternally = { view ->
                explorerItem?.let { previewActionHandler.openExternally(it, previewRenderHelper.previewLoadingIndicator) }
            },
            onExtract = {
                explorerItem?.let {
                    setResult(RESULT_ACTION_EXTRACT, Intent().putExtra(EXTRA_EXPLORER_ITEM, it))
                    finish()
                }
            },
            onAiDataChanged = { newOcrText, newTags ->
                explorerItem?.let { item ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        val path = item.path
                        val existing = aiAnalysisLocalRepository.getAnalysisByPaths(username, listOf(path))[path]
                        if (existing != null) {
                            val updated = existing.copy(
                                ocrText = newOcrText,
                                tags = newTags
                            )
                            aiAnalysisLocalRepository.upsertAnalysis(updated)
                        } else {
                            val newRecord = com.example.filemanagementapp.data.local.ai.AiAnalysisCache(
                                username = username,
                                filePath = path,
                                status = com.example.filemanagementapp.data.local.ai.AiAnalysisStatus.COMPLETED,
                                tags = newTags,
                                ocrText = newOcrText,
                                previewImagePath = analyzedImagePath
                            )
                            aiAnalysisLocalRepository.upsertAnalysis(newRecord)
                        }
                    }
                }
            },
            onEditImage = { action ->
                if (resolvedPreviewUrl != null) {
                    downloadAndEditImage(resolvedPreviewUrl, action)
                }
            },
            onSaveTextContent = { content ->
                updateFileContent(content)
            },
            onConvertPdfRequested = {
                convertFileToPdf()
            },
            onRestoreOriginal = {
                restoreOriginalPhoto()
            },
            onEditPdf = {
                showPdfToolsBottomSheet()
            }
        )

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                navigateUpOrFinish()
            }
        })

        setupActions()
        if (intent.getBooleanExtra(EXTRA_SHOW_AI_PANEL, false)) {
            showPanel(Panel.AI_ANALYSIS)
        } else {
            hidePanel()
        }
        checkForOriginalBackup()
    }

    private fun convertFileToPdf() {
        val item = explorerItem ?: return
        previewRenderHelper.previewLoadingIndicator.visibility = View.VISIBLE
        lifecycleScope.launch {
            explorerRepository.convertFile(
                username = username,
                filePath = item.path,
                targetFormat = "pdf"
            ).onSuccess { response ->
                previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                android.widget.Toast.makeText(this@FilePreviewActivity, getString(R.string.preview_toast_pdf_convert_success), android.widget.Toast.LENGTH_SHORT).show()
                finish()
            }.onFailure {
                previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                android.widget.Toast.makeText(this@FilePreviewActivity, getString(R.string.preview_toast_pdf_convert_error, it.message.orEmpty()), android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun bindViews() {
        scrimView = findViewById(R.id.scrimView)
        bottomSheet = findViewById(R.id.bottomSheet)
        fileInfoContent = findViewById(R.id.fileInfoContent)
        aiAnalysisContent = findViewById(R.id.aiAnalysisContent)
        sheetHeaderIcon = findViewById(R.id.sheetHeaderIcon)
        sheetTitleText = findViewById(R.id.sheetTitleText)
        fileInfoTab = findViewById(R.id.fileInfoTab)
        aiAnalysisTab = findViewById(R.id.aiAnalysisTab)
        aiAnalysisIconBg = findViewById(R.id.aiAnalysisIconBg)
        aiAnalysisIcon = findViewById(R.id.aiAnalysisIcon)
        aiAnalysisLabel = findViewById(R.id.aiAnalysisLabel)
        objectTagsTitle = findViewById(R.id.objectTagsTitle)
        titleText = findViewById(R.id.titleText)
        previewImage = findViewById(R.id.previewImage)
        previewVideo = findViewById(R.id.previewVideo)
        previewPdfRecycler = findViewById(R.id.previewPdfRecycler)
        previewDocxWebView = findViewById(R.id.previewDocxWebView)
        previewUnsupported = findViewById(R.id.previewUnsupported)
        previewLoadingIndicator = findViewById(R.id.previewLoadingIndicator)
        openExternallyButton = findViewById(R.id.openExternallyButton)
        previewInfoNameValue = findViewById(R.id.previewInfoNameValue)
        previewInfoTypeValue = findViewById(R.id.previewInfoTypeValue)
        previewInfoSizeValue = findViewById(R.id.previewInfoSizeValue)
        previewInfoUploadedValue = findViewById(R.id.previewInfoUploadedValue)
        previewInfoModifiedValue = findViewById(R.id.previewInfoModifiedValue)
        showProcessedImageSwitch = findViewById(R.id.showProcessedImageSwitch)
    }

    // Rendering logic moved to PreviewRenderHelper

    private fun navigateUpOrFinish() {
        if (isModified) {
            setResult(RESULT_OK)
        }
        if (isTaskRoot) {
            val intent = Intent(this, com.example.filemanagementapp.main.MainActivity::class.java)
            intent.putExtra(com.example.filemanagementapp.login.LoginActivity.EXTRA_USERNAME, username)
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            startActivity(intent)
        }
        finish()
    }

    private fun setupActions() {
        findViewById<android.widget.ImageButton>(R.id.backButton).setOnClickListener { navigateUpOrFinish() }
        findViewById<ImageButton>(R.id.closeSheetButton).setOnClickListener { hidePanel() }
        scrimView.setOnClickListener { hidePanel() }
        fileInfoTab.setOnClickListener { togglePanel(Panel.FILE_INFO) }
        aiAnalysisTab.setOnClickListener { togglePanel(Panel.AI_ANALYSIS) }
        findViewById<ImageButton>(R.id.moreButton).setOnClickListener { anchor ->
            showOverflowMenu(anchor)
        }
        
        val isShared = explorerItem?.isSharedItem == true || !explorerItem?.ownerUsername.isNullOrEmpty()
        val isReadOnly = explorerItem?.permission == "PUBLIC_READ" || 
                         explorerItem?.permission == "READ" || 
                         (isShared && explorerItem?.permission != "WRITE")
        if (isReadOnly) {
            findViewById<View>(R.id.editFab)?.visibility = View.GONE
        }
        val isPublicRead = explorerItem?.permission == "PUBLIC_READ"
        if (isPublicRead) {
            aiAnalysisTab.visibility = View.GONE
        }
        
        findViewById<View>(R.id.copyButton).setOnClickListener {
            val ocrText = intent.getStringExtra(EXTRA_OCR_TEXT).orEmpty()
            if (ocrText.isNotBlank()) {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val clip = android.content.ClipData.newPlainText("Extracted Text", ocrText)
                clipboard.setPrimaryClip(clip)
                android.widget.Toast.makeText(this, R.string.preview_copy_success, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun togglePanel(panel: Panel) {
        if (bottomSheet.visibility == View.VISIBLE && currentPanel == panel) {
            hidePanel()
        } else {
            showPanel(panel)
        }
    }

    private var currentPanel: Panel? = null
    
    private val pipReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null || intent.action != ACTION_MEDIA_CONTROL) return
            val controlType = intent.getIntExtra(EXTRA_CONTROL_TYPE, 0)
            when (controlType) {
                CONTROL_TYPE_PLAY -> {
                    if (::previewRenderHelper.isInitialized) {
                        previewRenderHelper.exoPlayer?.play()
                    }
                }
                CONTROL_TYPE_PAUSE -> {
                    if (::previewRenderHelper.isInitialized) {
                        previewRenderHelper.exoPlayer?.pause()
                    }
                }
                CONTROL_TYPE_REPLAY_10 -> {
                    if (::previewRenderHelper.isInitialized) {
                        previewRenderHelper.exoPlayer?.let { player ->
                            val currentPos = player.currentPosition
                            player.seekTo(maxOf(0, currentPos - 10000))
                        }
                    }
                }
                CONTROL_TYPE_FORWARD_10 -> {
                    if (::previewRenderHelper.isInitialized) {
                        previewRenderHelper.exoPlayer?.let { player ->
                            val currentPos = player.currentPosition
                            val duration = player.duration
                            if (duration > 0) {
                                player.seekTo(minOf(duration, currentPos + 10000))
                            } else {
                                player.seekTo(currentPos + 10000)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = android.content.IntentFilter(ACTION_MEDIA_CONTROL)
        androidx.core.content.ContextCompat.registerReceiver(this, pipReceiver, filter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(pipReceiver)
    }

    private fun showPanel(panel: Panel) {
        currentPanel = panel
        scrimView.visibility = View.VISIBLE
        scrimView.alpha = 1f
        bottomSheet.visibility = View.VISIBLE
        if (panel == Panel.FILE_INFO) {
            fileInfoContent.visibility = View.VISIBLE
            aiAnalysisContent.visibility = View.GONE
            sheetHeaderIcon.setImageResource(R.drawable.info)
            sheetHeaderIcon.imageTintList = getColorStateList(R.color.preview_primary)
            sheetTitleText.setText(R.string.preview_sheet_file_info)
        } else {
            fileInfoContent.visibility = View.GONE
            aiAnalysisContent.visibility = View.VISIBLE
            sheetHeaderIcon.setImageResource(R.drawable.sparkles)
            sheetHeaderIcon.imageTintList = getColorStateList(R.color.preview_primary)
            sheetTitleText.setText(R.string.preview_sheet_ai)
        }
        updateFooterState(panel)
    }

    private val closePipReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.example.filemanagementapp.CLOSE_PIP") {
                finish()
            }
        }
    }

    private fun hidePanel() {
        currentPanel = null
        scrimView.visibility = View.GONE
        bottomSheet.visibility = View.GONE
        updateFooterState(null)
    }

    private fun updateFooterState(panel: Panel?) {
        val selectedBg = getDrawable(R.drawable.explorer_tag_background)
        fileInfoTab.getChildAt(0).background = if (panel == Panel.FILE_INFO) selectedBg else null
        aiAnalysisIconBg.background = if (panel == Panel.AI_ANALYSIS) selectedBg else null
        aiAnalysisIcon.imageTintList = getColorStateList(
            if (panel == Panel.AI_ANALYSIS) R.color.preview_primary else R.color.preview_text_secondary
        )
        aiAnalysisLabel.setTextColor(
            getColor(if (panel == Panel.AI_ANALYSIS) R.color.preview_primary else R.color.preview_text_secondary)
        )
    }

    private fun showOverflowMenu(anchor: View) {
        val popupView = layoutInflater.inflate(R.layout.popup_preview_actions, null)
        val popupWindow = android.widget.PopupWindow(
            popupView,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            elevation = 12f
        }

        val item = explorerItem
        if (item != null) {
            val menuFavoriteLabel = popupView.findViewById<android.widget.TextView>(R.id.menuFavoriteLabel)
            menuFavoriteLabel.setText(if (item.isFavorite) R.string.preview_action_unfavorite else R.string.preview_action_favorite)
            
            val menuAiLabel = popupView.findViewById<android.widget.TextView>(R.id.menuAiLabel)
            menuAiLabel.setText(if (item.aiAnalyzed) R.string.preview_action_reanalyze_ai else R.string.preview_action_ai)
            
            val extension = item.displayName.substringAfterLast('.', "").lowercase()
            val isImage = extension in listOf("jpg", "jpeg", "png", "gif", "webp", "bmp")
            val visibility = if (isImage) View.VISIBLE else View.GONE
            popupView.findViewById<View>(R.id.menuAi).visibility = visibility
            popupView.findViewById<View>(R.id.menuAiDivider)?.visibility = visibility
            
            val isConvertible = !item.isEncryptedFile && extension in listOf("xlsx", "xls", "pptx", "ppt", "doc", "docx")
            popupView.findViewById<View>(R.id.menuConvert)?.visibility = if (isConvertible) View.VISIBLE else View.GONE
            
            
            val isShared = item.isSharedItem || !item.ownerUsername.isNullOrEmpty()
            val isReadOnly = item.permission == "PUBLIC_READ" || 
                             item.permission == "READ" || 
                             (isShared && item.permission != "WRITE")

            if (isReadOnly) {
                popupView.findViewById<View>(R.id.menuRename)?.visibility = View.GONE
                popupView.findViewById<View>(R.id.menuMove)?.visibility = View.GONE
                popupView.findViewById<View>(R.id.menuDelete)?.visibility = View.GONE
            }

            if (isShared) {
                popupView.findViewById<View>(R.id.menuShare)?.visibility = View.GONE
                popupView.findViewById<View>(R.id.menuMove)?.visibility = View.GONE
                popupView.findViewById<View>(R.id.menuFavorite)?.visibility = View.GONE
            }

            if (item.permission == "PUBLIC_READ") {
                popupView.findViewById<View>(R.id.menuShare)?.visibility = View.GONE
                popupView.findViewById<View>(R.id.menuFavorite)?.visibility = View.GONE
                popupView.findViewById<View>(R.id.menuMove)?.visibility = View.GONE
                popupView.findViewById<View>(R.id.menuAi)?.visibility = View.GONE
                popupView.findViewById<View>(R.id.menuAiDivider)?.visibility = View.GONE
            }
        }

        popupView.findViewById<View>(R.id.menuDownload).setOnClickListener {
            popupWindow.dismiss()
            handleActionClick("download")
        }
        popupView.findViewById<View>(R.id.menuConvert)?.setOnClickListener {
            popupWindow.dismiss()
            convertFileToPdf()
        }
        popupView.findViewById<View>(R.id.menuShare).setOnClickListener {
            popupWindow.dismiss()
            handleActionClick("share")
        }
        popupView.findViewById<View>(R.id.menuOpenExternally)?.setOnClickListener {
            popupWindow.dismiss()
            handleActionClick("open_externally")
        }
        popupView.findViewById<View>(R.id.menuRename).setOnClickListener {
            popupWindow.dismiss()
            handleActionClick("rename")
        }
        popupView.findViewById<View>(R.id.menuMove).setOnClickListener {
            popupWindow.dismiss()
            handleActionClick("move")
        }
        popupView.findViewById<View>(R.id.menuFavorite).setOnClickListener {
            popupWindow.dismiss()
            handleActionClick("favorite")
        }
        popupView.findViewById<View>(R.id.menuAi).setOnClickListener {
            popupWindow.dismiss()
            handleActionClick("ai")
        }
        popupView.findViewById<View>(R.id.menuDelete).setOnClickListener {
            popupWindow.dismiss()
            handleActionClick("delete")
        }

        popupWindow.showAsDropDown(anchor, -24, 8, android.view.Gravity.END)
    }

    private fun handleActionClick(action: String) {
        val item = explorerItem ?: return
        when (action) {
            "download" -> previewActionHandler.download(item)
            "share" -> previewActionHandler.share(item)
            "open_externally" -> previewActionHandler.openExternally(item, previewRenderHelper.previewLoadingIndicator)
            "rename" -> previewActionHandler.rename(item)
            "move" -> previewActionHandler.move(item)
            "favorite" -> {
                setResult(RESULT_ACTION_FAVORITE, Intent().putExtra(EXTRA_EXPLORER_ITEM, item))
                finish()
            }
            "delete" -> previewActionHandler.delete(item)
            "ai" -> {
                setResult(RESULT_ACTION_AI, Intent().putExtra(EXTRA_EXPLORER_ITEM, item))
                finish()
            }
        }
    }

    private enum class Panel {
        FILE_INFO,
        AI_ANALYSIS
    }


    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        
        if (isInPictureInPictureMode) return
        
        val linearLayout = findViewById<View>(R.id.previewImage)?.parent?.parent?.parent as? LinearLayout // the one with paddingBottom
        val cardView = findViewById<View>(R.id.previewImage)?.parent?.parent as? com.google.android.material.card.MaterialCardView

        if (newConfig.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
            findViewById<View>(R.id.topAppBar).visibility = View.GONE
            findViewById<View>(R.id.footerBar).visibility = View.GONE
            
            // Adjust layout for fullscreen
            linearLayout?.setPadding(0, 0, 0, 0)
            cardView?.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1.0f
            )
            cardView?.strokeWidth = 0

            // Fullscreen mode
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                window.insetsController?.hide(android.view.WindowInsets.Type.systemBars())
                window.insetsController?.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
            }
        } else {
            findViewById<View>(R.id.topAppBar).visibility = View.VISIBLE
            findViewById<View>(R.id.footerBar).visibility = View.VISIBLE
            
            // Restore layout
            val dp120 = (120 * resources.displayMetrics.density).toInt()
            linearLayout?.setPadding(0, 0, 0, dp120)
            cardView?.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
            val dp1 = (1 * resources.displayMetrics.density).toInt()
            cardView?.strokeWidth = dp1

            // Exit fullscreen
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                window.insetsController?.show(android.view.WindowInsets.Type.systemBars())
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            }
        }
    }

    override fun onPause() {
        super.onPause()
        if (::previewRenderHelper.isInitialized) {
            previewRenderHelper.exoPlayer?.pause()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(closePipReceiver)
        decryptedPreviewFile?.delete()
        decryptedPreviewFile = null
        if (::previewRenderHelper.isInitialized) {
            previewRenderHelper.cleanUp()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val extension = explorerItem?.displayName?.substringAfterLast('.', "")?.lowercase()
        val isVideo = extension in listOf("mp4", "mkv", "webm", "avi")
        val isAudio = extension in listOf("mp3", "wav", "ogg", "m4a")
        
        // If it's a video, enter PiP automatically when user goes to home
        if (isVideo) {
            val params = android.app.PictureInPictureParams.Builder().build()
            enterPictureInPictureMode(params)
        }
    }

    private var originalCardRadius: Float = -1f
    
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        
        val visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        
        findViewById<View>(R.id.topAppBar)?.visibility = visibility
        findViewById<View>(R.id.footerBar)?.visibility = visibility
        
        val extension = explorerItem?.name?.substringAfterLast('.', "")?.lowercase()
        val isImage = extension in listOf("jpg", "jpeg", "png", "gif", "webp", "bmp")
        val isText = extension in listOf("txt", "json", "xml", "md", "csv", "kt", "java", "py", "html", "css", "js", "sh")
        
        val isShared = explorerItem?.isSharedItem == true || !explorerItem?.ownerUsername.isNullOrEmpty()
        val isReadOnly = explorerItem?.permission == "PUBLIC_READ" || 
                         explorerItem?.permission == "READ" || 
                         (isShared && explorerItem?.permission != "WRITE")

        findViewById<View>(R.id.editFab)?.visibility = if (isInPictureInPictureMode || isReadOnly) {
            View.GONE
        } else {
            if (isImage || isText) View.VISIBLE else View.GONE
        }
        
        val scrollContent = findViewById<android.widget.LinearLayout>(R.id.previewScrollContent)
        val cardView = findViewById<com.google.android.material.card.MaterialCardView>(R.id.previewCardView)
        
        if (originalCardRadius < 0f && cardView != null) {
            originalCardRadius = cardView.radius
        }

        if (isInPictureInPictureMode) {
            hidePanel()
            if (::previewRenderHelper.isInitialized) {
                previewRenderHelper.previewVideo.useController = false
            }
            
            // Remove padding, margins, and styling to make video fill screen
            scrollContent?.setPadding(0, 0, 0, 0)
            cardView?.strokeWidth = 0
            cardView?.radius = 0f
            cardView?.useCompatPadding = false
            cardView?.setCardBackgroundColor(android.graphics.Color.TRANSPARENT)
            
            cardView?.layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1.0f
            )
            
            // Let's just set the root background to black and remove its padding
            val mainView = findViewById<View>(R.id.main)
            mainView?.setBackgroundColor(android.graphics.Color.BLACK)
            mainView?.setPadding(0, 0, 0, 0)
            
        } else {
            if (::previewRenderHelper.isInitialized) {
                previewRenderHelper.previewVideo.useController = true
            }
            
            // Restore UI
            val dp120 = (120 * resources.displayMetrics.density).toInt()
            val dp1 = (1 * resources.displayMetrics.density).toInt()
            scrollContent?.setPadding(0, 0, 0, dp120)
            
            cardView?.layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT
            )
            
            cardView?.strokeWidth = dp1
            if (originalCardRadius >= 0f) cardView?.radius = originalCardRadius
            cardView?.setCardBackgroundColor(androidx.core.content.ContextCompat.getColor(this, R.color.preview_surface))
            
            val mainView = findViewById<View>(R.id.main)
            mainView?.setBackgroundResource(R.color.preview_bg)
            mainView?.let { androidx.core.view.ViewCompat.requestApplyInsets(it) }
        }
    }

    fun updatePictureInPictureActions(isPlaying: Boolean) {
        val replayIntent = Intent(ACTION_MEDIA_CONTROL).putExtra(EXTRA_CONTROL_TYPE, CONTROL_TYPE_REPLAY_10)
        val replayPendingIntent = android.app.PendingIntent.getBroadcast(
            this, CONTROL_TYPE_REPLAY_10, replayIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val replayIcon = android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_replay_10)
        val replayAction = android.app.RemoteAction(replayIcon, "Replay 10s", "Replay 10s", replayPendingIntent)
        
        val playPauseIconId = if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        val playPauseTitle = if (isPlaying) "Pause" else "Play"
        val playPauseControlType = if (isPlaying) CONTROL_TYPE_PAUSE else CONTROL_TYPE_PLAY
        
        val playPauseIntent = Intent(ACTION_MEDIA_CONTROL).putExtra(EXTRA_CONTROL_TYPE, playPauseControlType)
        val playPausePendingIntent = android.app.PendingIntent.getBroadcast(
            this, playPauseControlType, playPauseIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val playPauseIcon = android.graphics.drawable.Icon.createWithResource(this, playPauseIconId)
        val playPauseAction = android.app.RemoteAction(playPauseIcon, playPauseTitle, playPauseTitle, playPausePendingIntent)
        
        val forwardIntent = Intent(ACTION_MEDIA_CONTROL).putExtra(EXTRA_CONTROL_TYPE, CONTROL_TYPE_FORWARD_10)
        val forwardPendingIntent = android.app.PendingIntent.getBroadcast(
            this, CONTROL_TYPE_FORWARD_10, forwardIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val forwardIcon = android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_forward_10)
        val forwardAction = android.app.RemoteAction(forwardIcon, "Forward 10s", "Forward 10s", forwardPendingIntent)
        
        try {
            val params = android.app.PictureInPictureParams.Builder()
                .setActions(listOf(replayAction, playPauseAction, forwardAction))
                .build()
            setPictureInPictureParams(params)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun updateFileContent(content: String) {
        val item = explorerItem ?: return
        val currentUsername = intent.getStringExtra("extra_username") ?: return
        val targetOwner = if (item.isSharedItem && !item.ownerUsername.isNullOrBlank()) {
            item.ownerUsername
        } else {
            currentUsername
        }
        
        previewRenderHelper.previewLoadingIndicator.visibility = View.VISIBLE
        lifecycleScope.launch {
            val result = if (item.isEncryptedFile) {
                withContext(Dispatchers.IO) {
                    val rawTemp = File.createTempFile("txt-edit-raw-", ".tmp", cacheDir)
                    val encTemp = File.createTempFile("txt-edit-enc-", ".enc", cacheDir)
                    try {
                        rawTemp.writeText(content, Charsets.UTF_8)
                        E2eeCryptoManager.encryptFile(rawTemp, encTemp, accountId = targetOwner)
                        val targetPath = item.path.substringBeforeLast('/', "")
                        explorerRepository.uploadFile(
                            username = targetOwner,
                            targetPath = targetPath,
                            fileUri = Uri.fromFile(encTemp),
                            overrideFileName = item.name
                        ).map { "Saved" }
                    } finally {
                        rawTemp.delete()
                        encTemp.delete()
                    }
                }
            } else {
                explorerRepository.updateFileContent(targetOwner, item.path, content)
            }
            previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
            if (result.isSuccess) {
                isModified = true
                setResult(RESULT_OK)
                android.widget.Toast.makeText(this@FilePreviewActivity, getString(R.string.preview_toast_save_success), android.widget.Toast.LENGTH_SHORT).show()
            } else {
                android.widget.Toast.makeText(this@FilePreviewActivity, getString(R.string.preview_toast_save_failed, result.exceptionOrNull()?.message ?: ""), android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    companion object {
        const val ACTION_MEDIA_CONTROL = "media_control"
        const val EXTRA_CONTROL_TYPE = "control_type"
        const val CONTROL_TYPE_PLAY = 1
        const val CONTROL_TYPE_PAUSE = 2
        const val CONTROL_TYPE_REPLAY_10 = 3
        const val CONTROL_TYPE_FORWARD_10 = 4
        
        const val RESULT_ACTION_FAVORITE = 101
        const val RESULT_ACTION_AI = 102
        const val RESULT_ACTION_EXTRACT = 103
        const val EXTRA_EXPLORER_ITEM = "extra_explorer_item"
        private const val EXTRA_USERNAME = "extra_username"
        private const val EXTRA_FILE_NAME = "extra_file_name"
        private const val EXTRA_PREVIEW_URL = "extra_preview_url"
        private const val EXTRA_ANALYZED_IMAGE_PATH = "extra_analyzed_image_path"
        private const val EXTRA_OCR_TEXT = "extra_ocr_text"
        private const val EXTRA_AI_TAGS = "extra_ai_tags"
        private const val EXTRA_SHOW_AI_PANEL = "extra_show_ai_panel"
        const val EXTRA_IS_VAULT_PREVIEW = "extra_is_vault_preview"

        fun newIntent(
            context: Context,
            item: ExplorerItem,
            username: String,
            analyzedImagePath: String?,
            ocrText: String?,
            aiTags: List<String>,
            showAiPanel: Boolean = false,
            isVaultPreview: Boolean = false
        ): Intent {
            val extension = item.name.substringAfterLast('.', "").trim().uppercase()
            val filteredAiTags = aiTags.filter { 
                it.isNotBlank() && 
                !it.equals(extension, ignoreCase = true) &&
                !it.equals("AI analyzed", ignoreCase = true) &&
                !it.equals("Đã phân tích bởi AI", ignoreCase = true)
            }
            return Intent(context, FilePreviewActivity::class.java).apply {
                putExtra(EXTRA_EXPLORER_ITEM, item)
                putExtra(EXTRA_USERNAME, username)
                putExtra(EXTRA_FILE_NAME, item.name)
                putExtra(EXTRA_PREVIEW_URL, item.previewUrl)
                putExtra(EXTRA_ANALYZED_IMAGE_PATH, analyzedImagePath)
                putExtra(EXTRA_OCR_TEXT, ocrText)
                putStringArrayListExtra(EXTRA_AI_TAGS, ArrayList(filteredAiTags))
                putExtra(EXTRA_SHOW_AI_PANEL, showAiPanel)
                putExtra(EXTRA_IS_VAULT_PREVIEW, isVaultPreview)
            }
        }
    }

    private fun downloadAndEditImage(url: String, action: String) {
        previewRenderHelper.previewLoadingIndicator.visibility = View.VISIBLE
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val request = okhttp3.Request.Builder()
                    .url(url)
                    .addHeader("ngrok-skip-browser-warning", "69420")
                    .build()
                val response = ExplorerNetworkModule.okHttpClient.newCall(request).execute()
                if (!response.isSuccessful) throw Exception("HTTP ${response.code}")
                
                val ext = explorerItem?.name?.substringAfterLast('.', "jpg")?.ifBlank { "jpg" } ?: "jpg"
                val sourceFile = File(cacheDir, "temp_edit_original.$ext")
                val destFile = File(cacheDir, "temp_edit_result.$ext")
                
                val bytes = response.body?.bytes() ?: throw Exception("Empty body")
                sourceFile.writeBytes(bytes)
                
                withContext(Dispatchers.Main) {
                    previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                    
                    if (action == "crop") {
                        val options = com.yalantis.ucrop.UCrop.Options()
                        options.setCompressionQuality(90)
                        options.setHideBottomControls(false)
                        options.setFreeStyleCropEnabled(true)
                        
                        val ucropIntent = com.yalantis.ucrop.UCrop.of(Uri.fromFile(sourceFile), Uri.fromFile(destFile))
                            .withOptions(options)
                            .getIntent(this@FilePreviewActivity)
                            
                        ucropLauncher.launch(ucropIntent)
                    } else if (action == "draw") {
                        val editorIntent = Intent(this@FilePreviewActivity, PhotoEditorActivity::class.java).apply {
                            putExtra(PhotoEditorActivity.EXTRA_SOURCE_URI, Uri.fromFile(sourceFile))
                            putExtra(PhotoEditorActivity.EXTRA_DEST_URI, Uri.fromFile(destFile))
                        }
                        photoEditorLauncher.launch(editorIntent)
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                    android.widget.Toast.makeText(this@FilePreviewActivity, getString(R.string.preview_toast_cannot_load_image, e.message ?: ""), android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showSaveImageOptionsDialog(uri: Uri) {
        val item = explorerItem ?: return
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.bottom_sheet_save_image_options, null)
        dialog.setContentView(view)

        val ext = item.name.substringAfterLast('.', "")
        val baseName = item.name.substringBeforeLast('.', "")
        val sampleNewName = if (ext.isNotEmpty()) "${baseName}_edited.$ext" else "${baseName}_edited"
        view.findViewById<TextView>(R.id.tvSaveAsCopyDesc)?.text =
            getString(R.string.save_image_as_copy_format, sampleNewName)

        view.findViewById<View>(R.id.actionSaveAsCopy)?.setOnClickListener {
            dialog.dismiss()
            saveImageAsCopy(uri)
        }

        view.findViewById<View>(R.id.actionOverwrite)?.setOnClickListener {
            dialog.dismiss()
            overwriteOriginalImage(uri)
        }

        view.findViewById<View>(R.id.actionCancel)?.setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun saveImageAsCopy(uri: Uri) {
        val item = explorerItem ?: return
        previewRenderHelper.previewLoadingIndicator.visibility = View.VISIBLE
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val originalName = item.name
                val ext = originalName.substringAfterLast('.', "")
                val baseName = originalName.substringBeforeLast('.', "")
                val newFileName = if (ext.isNotEmpty()) "${baseName}_edited.$ext" else "${baseName}_edited"
                val targetPath = item.path.substringBeforeLast('/', "")

                val result = explorerRepository.uploadFile(
                    username = username,
                    targetPath = targetPath,
                    fileUri = uri,
                    overrideFileName = newFileName
                )

                withContext(Dispatchers.Main) {
                    previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                    if (result.isSuccess) {
                        isModified = true
                        setResult(RESULT_OK)
                        android.widget.Toast.makeText(
                            this@FilePreviewActivity,
                            getString(R.string.preview_toast_saved_copy, newFileName),
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    } else {
                        android.widget.Toast.makeText(
                            this@FilePreviewActivity,
                            getString(R.string.preview_error_save_copy, result.exceptionOrNull()?.message ?: ""),
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                    android.widget.Toast.makeText(
                        this@FilePreviewActivity,
                        getString(R.string.preview_toast_save_failed, e.message ?: ""),
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun getEffectiveOwner(): String {
        val item = explorerItem
        return if (item != null && item.isSharedItem && !item.ownerUsername.isNullOrBlank()) {
            item.ownerUsername
        } else {
            username
        }
    }

    private fun overwriteOriginalImage(uri: Uri) {
        val item = explorerItem ?: return
        val targetOwner = getEffectiveOwner()
        previewRenderHelper.previewLoadingIndicator.visibility = View.VISIBLE
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val targetPath = item.path.substringBeforeLast('/', "")

                // 1. Đảm bảo thư mục trash tồn tại trên server của chủ sở hữu
                explorerRepository.createFolder(username = targetOwner, targetPath = "", folderName = "trash")

                // 2. Chuyển ảnh gốc hiện tại vào Thùng rác để sao lưu (Backend sẽ đặt tên {Date.now()}_{fileName} và tạo .meta.json)
                val moveResult = explorerRepository.moveItem(
                    username = targetOwner,
                    item = item,
                    targetFolderPath = "trash"
                )

                var usedTempBak = false
                val tempBakName = item.name + ".bak"
                val tempBakPath = if (targetPath.isEmpty()) tempBakName else "$targetPath/$tempBakName"
                if (moveResult.isFailure) {
                    // Fallback đổi tên tạm nếu không di chuyển được vào trash
                    explorerRepository.renameItem(targetOwner, item, tempBakName)
                    usedTempBak = true
                }

                // 3. Upload ảnh mới với đúng tên gốc
                val uploadResult = explorerRepository.uploadFile(
                    username = targetOwner,
                    targetPath = targetPath,
                    fileUri = uri,
                    overrideFileName = item.name
                )

                if (uploadResult.isSuccess) {
                    if (usedTempBak) {
                        // Di chuyển file .bak vào trash để giữ bản sao lưu
                        val bakItem = item.copy(name = tempBakName, path = tempBakPath)
                        explorerRepository.moveItem(targetOwner, bakItem, "trash")
                    }
                } else {
                    // Nếu upload thất bại, hoàn tác lại ảnh gốc
                    if (usedTempBak) {
                        val bakItem = item.copy(name = tempBakName, path = tempBakPath)
                        explorerRepository.renameItem(targetOwner, bakItem, item.name)
                    } else {
                        restoreOriginalFromTrashInternal(item)
                    }
                }

                withContext(Dispatchers.Main) {
                    previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                    if (uploadResult.isSuccess) {
                        isModified = true
                        setResult(RESULT_OK)
                        previewRenderHelper.hasOriginalBackup = true
                        android.widget.Toast.makeText(
                            this@FilePreviewActivity,
                            getString(R.string.preview_toast_overwrite_success),
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                        previewRenderHelper.reloadImage()
                    } else {
                        android.widget.Toast.makeText(
                            this@FilePreviewActivity,
                            getString(R.string.preview_toast_upload_failed, uploadResult.exceptionOrNull()?.message ?: ""),
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                    android.widget.Toast.makeText(
                        this@FilePreviewActivity,
                        getString(R.string.preview_toast_overwrite_failed, e.message ?: ""),
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private suspend fun restoreOriginalFromTrashInternal(item: ExplorerItem) {
        try {
            val targetOwner = getEffectiveOwner()
            val trashDirectory = explorerRepository.listDirectory(targetOwner, "trash").getOrNull() ?: return
            val candidate = trashDirectory.items.filter { trashItem ->
                val cleanName = if (trashItem.name.matches(Regex("^\\d{13}_.*"))) {
                    trashItem.name.substringAfter('_')
                } else {
                    trashItem.name
                }
                cleanName == item.name
            }.maxByOrNull { trashItem ->
                trashItem.name.substringBefore('_').toLongOrNull() ?: 0L
            } ?: return
            explorerRepository.moveItem(targetOwner, candidate, "RESTORE")
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun restoreOriginalPhoto() {
        val item = explorerItem ?: return
        val targetOwner = getEffectiveOwner()
        previewRenderHelper.previewLoadingIndicator.visibility = View.VISIBLE
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val trashResult = explorerRepository.listDirectory(targetOwner, "trash")
                val trashDirectory = trashResult.getOrNull()
                if (trashDirectory == null) {
                    withContext(Dispatchers.Main) {
                        previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                        android.widget.Toast.makeText(
                            this@FilePreviewActivity,
                            getString(R.string.preview_error_cannot_load_trash),
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                    return@launch
                }

                val candidates = trashDirectory.items.filter { trashItem ->
                    val cleanName = if (trashItem.name.matches(Regex("^\\d{13}_.*"))) {
                        trashItem.name.substringAfter('_')
                    } else {
                        trashItem.name
                    }
                    cleanName == item.name
                }

                withContext(Dispatchers.Main) {
                    previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                    if (candidates.isEmpty()) {
                        MaterialAlertDialogBuilder(this@FilePreviewActivity)
                            .setTitle(R.string.preview_edit_restore_original)
                            .setMessage(getString(R.string.preview_restore_not_found_message, item.name))
                            .setPositiveButton(R.string.preview_restore_got_it, null)
                            .show()
                        return@withContext
                    }

                    val bestCandidate = candidates.maxByOrNull { trashItem ->
                        trashItem.name.substringBefore('_').toLongOrNull() ?: 0L
                    } ?: candidates.first()

                    MaterialAlertDialogBuilder(this@FilePreviewActivity)
                        .setTitle(R.string.preview_edit_restore_original)
                        .setMessage(getString(R.string.preview_restore_confirm_message, item.name))
                        .setPositiveButton(R.string.preview_restore_action) { _, _ ->
                            executeRestore(bestCandidate)
                        }
                        .setNegativeButton(R.string.action_cancel, null)
                        .show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                    android.widget.Toast.makeText(
                        this@FilePreviewActivity,
                        getString(R.string.preview_toast_restore_find_failed, e.message ?: ""),
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun executeRestore(trashedItem: ExplorerItem) {
        val item = explorerItem ?: return
        val targetOwner = getEffectiveOwner()
        previewRenderHelper.previewLoadingIndicator.visibility = View.VISIBLE
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // 1. Xóa file đã chỉnh sửa hiện tại để nhường chỗ cho ảnh gốc khôi phục về đúng tên và đường dẫn
                explorerRepository.deleteItem(targetOwner, item)

                // 2. Khôi phục ảnh gốc từ thùng rác
                val restoreResult = explorerRepository.moveItem(
                    username = targetOwner,
                    item = trashedItem,
                    targetFolderPath = "RESTORE"
                )

                withContext(Dispatchers.Main) {
                    previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                    if (restoreResult.isSuccess) {
                        isModified = true
                        setResult(RESULT_OK)
                        previewRenderHelper.hasOriginalBackup = false
                        checkForOriginalBackup()
                        android.widget.Toast.makeText(
                            this@FilePreviewActivity,
                            getString(R.string.preview_toast_restore_success),
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                        previewRenderHelper.reloadImage()
                    } else {
                        android.widget.Toast.makeText(
                            this@FilePreviewActivity,
                            getString(R.string.preview_toast_restore_failed, restoreResult.exceptionOrNull()?.message ?: ""),
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                    android.widget.Toast.makeText(
                        this@FilePreviewActivity,
                        getString(R.string.preview_toast_restore_error, e.message ?: ""),
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun checkForOriginalBackup() {
        val item = explorerItem ?: return
        if (item.isGoogleDriveItem) {
            previewRenderHelper.hasOriginalBackup = false
            return
        }
        val targetOwner = getEffectiveOwner()
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val trashDirectory = explorerRepository.listDirectory(targetOwner, "trash").getOrNull()
                val hasBackup = trashDirectory?.items?.any { trashItem ->
                    val cleanName = if (trashItem.name.matches(Regex("^\\d{13}_.*"))) {
                        trashItem.name.substringAfter('_')
                    } else {
                        trashItem.name
                    }
                    cleanName == item.name
                } == true
                withContext(Dispatchers.Main) {
                    previewRenderHelper.hasOriginalBackup = hasBackup
                }
            } catch (e: Exception) {
                // Ignore
            }
        }
    }

    private fun showPdfToolsBottomSheet() {
        val pdfFile = previewRenderHelper.getLocalPdfFile()
        if (!pdfFile.exists()) {
            android.widget.Toast.makeText(this, "PDF file is not ready", android.widget.Toast.LENGTH_SHORT).show()
            return
        }

        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.bottom_sheet_pdf_tools, null)
        dialog.setContentView(view)

        // 1. Page Organizer
        view.findViewById<View>(R.id.actionPageOrganizer)?.setOnClickListener {
            dialog.dismiss()
            val inputCopy = File(cacheDir, "temp_organizer_input.pdf")
            try {
                pdfFile.copyTo(inputCopy, overwrite = true)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            val organizerDialog = PdfPageOrganizerDialog.newInstance(
                pdfFile = inputCopy,
                onApplyChanges = { modifiedFile ->
                    showSavePdfOptionsDialog(Uri.fromFile(modifiedFile))
                },
                onExtractPages = { extractedFile, _ ->
                    savePdfAsCopy(Uri.fromFile(extractedFile), overrideNameSuffix = "_extracted")
                }
            )
            organizerDialog.show(supportFragmentManager, "PdfPageOrganizerDialog")
        }

        // 2. Sign & Annotate
        view.findViewById<View>(R.id.actionAnnotate)?.setOnClickListener {
            dialog.dismiss()
            val inputCopy = File(cacheDir, "temp_annotate_src.pdf")
            try {
                pdfFile.copyTo(inputCopy, overwrite = true)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            val pageCount = PdfEditHelper.getPageCount(inputCopy)
            if (pageCount <= 1) {
                startPdfAnnotation(0)
            } else {
                val pageOptions = (0 until pageCount).map { idx ->
                    getString(R.string.pdf_annotate_page_item, idx + 1, pageCount)
                }.toTypedArray()

                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.pdf_annotate_select_page_title)
                    .setItems(pageOptions) { _, which ->
                        startPdfAnnotation(which)
                    }
                    .setNegativeButton(R.string.action_cancel, null)
                    .show()
            }
        }

        // 3. Merge with PDF
        view.findViewById<View>(R.id.actionMerge)?.setOnClickListener {
            dialog.dismiss()
            mergePdfPickerLauncher.launch(arrayOf("application/pdf"))
        }

        view.findViewById<View>(R.id.actionCancel)?.setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun startPdfAnnotation(pageIndex: Int) {
        val pdfFile = previewRenderHelper.getLocalPdfFile()
        if (!pdfFile.exists()) return

        annotatingPdfPageIndex = pageIndex
        previewRenderHelper.previewLoadingIndicator.visibility = View.VISIBLE

        lifecycleScope.launch(Dispatchers.IO) {
            val inputCopy = File(cacheDir, "temp_annotate_src.pdf")
            try {
                pdfFile.copyTo(inputCopy, overwrite = true)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            val pageImageFile = File(cacheDir, "temp_pdf_page_to_annotate.png")
            val destImageFile = File(cacheDir, "temp_pdf_annotated_page.png")
            val result = PdfEditHelper.renderPageToFile(inputCopy, pageIndex, pageImageFile, renderScale = 2.0f)

            withContext(Dispatchers.Main) {
                previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                if (result.isSuccess) {
                    val intent = Intent(this@FilePreviewActivity, PhotoEditorActivity::class.java).apply {
                        putExtra(PhotoEditorActivity.EXTRA_SOURCE_URI, Uri.fromFile(pageImageFile))
                        putExtra(PhotoEditorActivity.EXTRA_DEST_URI, Uri.fromFile(destImageFile))
                    }
                    photoEditorLauncher.launch(intent)
                } else {
                    android.widget.Toast.makeText(
                        this@FilePreviewActivity,
                        "Error rendering PDF page: ${result.exceptionOrNull()?.message}",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun handleAnnotatedPdfPage(pageIndex: Int, annotatedImageUri: Uri) {
        val pdfFile = previewRenderHelper.getLocalPdfFile()
        val annotatedFile = File(annotatedImageUri.path ?: annotatedImageUri.encodedPath ?: "")
        previewRenderHelper.previewLoadingIndicator.visibility = View.VISIBLE

        lifecycleScope.launch(Dispatchers.IO) {
            val inputCopy = File(cacheDir, "temp_annotate_src.pdf")
            try {
                pdfFile.copyTo(inputCopy, overwrite = true)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            val resultPdf = File(cacheDir, "annotated_pdf_${System.currentTimeMillis()}.pdf")
            val pageCount = PdfEditHelper.getPageCount(inputCopy)
            val mods = (0 until pageCount).map { idx ->
                PdfEditHelper.PageModification(
                    originalIndex = idx,
                    rotation = 0,
                    isDeleted = false,
                    replacementImageFile = if (idx == pageIndex) annotatedFile else null
                )
            }
            val result = PdfEditHelper.applyPageModifications(inputCopy, resultPdf, mods)

            withContext(Dispatchers.Main) {
                previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                if (result.isSuccess) {
                    showSavePdfOptionsDialog(Uri.fromFile(resultPdf))
                } else {
                    android.widget.Toast.makeText(
                        this@FilePreviewActivity,
                        "Error saving annotation to PDF: ${result.exceptionOrNull()?.message}",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun handleMergeWithExternalPdf(selectedUri: Uri) {
        val currentPdf = previewRenderHelper.getLocalPdfFile()
        previewRenderHelper.previewLoadingIndicator.visibility = View.VISIBLE

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val inputCopy = File(cacheDir, "temp_merge_base.pdf")
                try {
                    currentPdf.copyTo(inputCopy, overwrite = true)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                val externalPdf = File(cacheDir, "temp_external_merge_${System.currentTimeMillis()}.pdf")
                contentResolver.openInputStream(selectedUri)?.use { input ->
                    FileOutputStream(externalPdf).use { output ->
                        input.copyTo(output)
                    }
                }
                val mergedPdf = File(cacheDir, "merged_pdf_${System.currentTimeMillis()}.pdf")
                val result = PdfEditHelper.mergePdfs(listOf(inputCopy, externalPdf), mergedPdf)

                withContext(Dispatchers.Main) {
                    previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                    if (result.isSuccess) {
                        showSavePdfOptionsDialog(Uri.fromFile(mergedPdf), isMerge = true)
                    } else {
                        android.widget.Toast.makeText(
                            this@FilePreviewActivity,
                            getString(R.string.pdf_merge_error, result.exceptionOrNull()?.message ?: ""),
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                    android.widget.Toast.makeText(
                        this@FilePreviewActivity,
                        getString(R.string.pdf_merge_error, e.message ?: ""),
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun showSavePdfOptionsDialog(uri: Uri, isMerge: Boolean = false) {
        val item = explorerItem ?: return
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.bottom_sheet_save_pdf_options, null)
        dialog.setContentView(view)

        val ext = item.name.substringAfterLast('.', "pdf")
        val baseName = item.name.substringBeforeLast('.', "")
        val suffix = if (isMerge) "_merged" else "_edited"
        val sampleNewName = "${baseName}${suffix}.$ext"

        view.findViewById<TextView>(R.id.tvSaveAsCopyDesc)?.text =
            getString(R.string.save_pdf_as_copy_format, sampleNewName)

        view.findViewById<View>(R.id.actionSaveAsCopy)?.setOnClickListener {
            dialog.dismiss()
            savePdfAsCopy(uri, suffix)
        }

        view.findViewById<View>(R.id.actionOverwrite)?.setOnClickListener {
            dialog.dismiss()
            overwriteOriginalPdf(uri)
        }

        view.findViewById<View>(R.id.actionCancel)?.setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun savePdfAsCopy(uri: Uri, overrideNameSuffix: String = "_edited") {
        val item = explorerItem ?: return
        previewRenderHelper.previewLoadingIndicator.visibility = View.VISIBLE

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val originalName = item.name
                val ext = originalName.substringAfterLast('.', "pdf")
                val baseName = originalName.substringBeforeLast('.', "")
                val newFileName = "${baseName}${overrideNameSuffix}.$ext"
                val targetPath = item.path.substringBeforeLast('/', "")

                val result = explorerRepository.uploadFile(
                    username = username,
                    targetPath = targetPath,
                    fileUri = uri,
                    overrideFileName = newFileName
                )

                withContext(Dispatchers.Main) {
                    previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                    if (result.isSuccess) {
                        isModified = true
                        setResult(RESULT_OK)
                        android.widget.Toast.makeText(
                            this@FilePreviewActivity,
                            getString(R.string.pdf_toast_saved_copy, newFileName),
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    } else {
                        android.widget.Toast.makeText(
                            this@FilePreviewActivity,
                            getString(R.string.preview_error_save_copy, result.exceptionOrNull()?.message ?: ""),
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                    android.widget.Toast.makeText(
                        this@FilePreviewActivity,
                        getString(R.string.pdf_toast_save_failed, e.message ?: ""),
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun overwriteOriginalPdf(uri: Uri) {
        val item = explorerItem ?: return
        val targetOwner = getEffectiveOwner()
        previewRenderHelper.previewLoadingIndicator.visibility = View.VISIBLE

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val targetPath = item.path.substringBeforeLast('/', "")

                // 1. Ensure trash folder exists
                explorerRepository.createFolder(username = targetOwner, targetPath = "", folderName = "trash")

                // 2. Move original PDF to Trash
                val moveResult = explorerRepository.moveItem(
                    username = targetOwner,
                    item = item,
                    targetFolderPath = "trash"
                )

                var usedTempBak = false
                val tempBakName = item.name + ".bak"
                val tempBakPath = if (targetPath.isEmpty()) tempBakName else "$targetPath/$tempBakName"
                if (moveResult.isFailure) {
                    explorerRepository.renameItem(targetOwner, item, tempBakName)
                    usedTempBak = true
                }

                // 3. Upload new PDF with exact original name
                val uploadResult = explorerRepository.uploadFile(
                    username = targetOwner,
                    targetPath = targetPath,
                    fileUri = uri,
                    overrideFileName = item.name
                )

                if (uploadResult.isSuccess) {
                    if (usedTempBak) {
                        val bakItem = item.copy(name = tempBakName, path = tempBakPath)
                        explorerRepository.moveItem(targetOwner, bakItem, "trash")
                    }
                } else {
                    if (usedTempBak) {
                        val bakItem = item.copy(name = tempBakName, path = tempBakPath)
                        explorerRepository.renameItem(targetOwner, bakItem, item.name)
                    } else {
                        restoreOriginalFromTrashInternal(item)
                    }
                }

                withContext(Dispatchers.Main) {
                    previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                    if (uploadResult.isSuccess) {
                        isModified = true
                        setResult(RESULT_OK)
                        previewRenderHelper.hasOriginalBackup = true
                        android.widget.Toast.makeText(
                            this@FilePreviewActivity,
                            getString(R.string.pdf_toast_overwrite_success),
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                        previewRenderHelper.reloadPdf()
                    } else {
                        android.widget.Toast.makeText(
                            this@FilePreviewActivity,
                            getString(R.string.preview_toast_upload_failed, uploadResult.exceptionOrNull()?.message ?: ""),
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    previewRenderHelper.previewLoadingIndicator.visibility = View.GONE
                    android.widget.Toast.makeText(
                        this@FilePreviewActivity,
                        getString(R.string.pdf_toast_save_failed, e.message ?: ""),
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }
}
