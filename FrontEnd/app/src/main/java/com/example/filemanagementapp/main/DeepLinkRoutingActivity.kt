package com.example.filemanagementapp.main

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ProgressBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.filemanagementapp.BuildConfig
import com.example.filemanagementapp.R
import com.example.filemanagementapp.data.explorer.repository.ExplorerRepository
import com.example.filemanagementapp.explorer.ExplorerItem
import com.example.filemanagementapp.login.LoginActivity
import com.example.filemanagementapp.preview.FilePreviewActivity
import kotlinx.coroutines.launch

class DeepLinkRoutingActivity : AppCompatActivity() {

    private lateinit var progressBar: ProgressBar
    private lateinit var explorerRepository: ExplorerRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Reusing the layout for a simple spinner
        setContentView(R.layout.activity_deeplink_loading)

        progressBar = findViewById(R.id.loadingSpinner)

        val apiService = com.example.filemanagementapp.data.explorer.network.ExplorerNetworkModule.explorerApiService
        val gson = com.example.filemanagementapp.data.explorer.network.ExplorerNetworkModule.gson
        explorerRepository = ExplorerRepository(this.applicationContext, apiService, gson)

        val action = intent.action
        val data = intent.data

        if (Intent.ACTION_VIEW == action && data != null) {
            val pathSegments = data.pathSegments.orEmpty()
            val token = data.getQueryParameter("token")
                ?: if (pathSegments.size >= 2 && pathSegments[0] == "share") pathSegments[1] else null
            val owner = data.getQueryParameter("owner")
            val path = data.getQueryParameter("path")
            val linkKey = data.getQueryParameter("k")
                ?: data.fragment?.substringAfter("k=", "")?.substringBefore('&')?.takeIf { it.isNotBlank() }

            if (!token.isNullOrEmpty()) {
                handlePublicLink(token, linkKey)
            } else if (!owner.isNullOrEmpty() && !path.isNullOrEmpty()) {
                handleInternalLink(owner, path)
            } else {
                showErrorAndFinish("Link không hợp lệ")
            }
        } else {
            finish()
        }
    }

    private fun handlePublicLink(token: String, linkKey: String? = null) {
        lifecycleScope.launch {
            val result = explorerRepository.getPublicLinkInfo(token)
            if (result.isSuccess) {
                val info = result.getOrNull()
                if (info != null) {
                    if (info.hasPassword) {
                        promptLinkPasswordAndOpen(token, info, linkKey)
                    } else {
                        openPublicLinkPreview(token, info, password = null, linkKey = linkKey)
                    }
                }
            } else {
                showErrorAndFinish("Link không tồn tại, đã hết hạn hoặc đã đạt giới hạn 1 lần tải")
            }
        }
    }

    private fun promptLinkPasswordAndOpen(
        token: String,
        info: com.example.filemanagementapp.data.explorer.model.PublicLinkInfoResponse,
        linkKey: String? = null
    ) {
        progressBar.visibility = View.GONE
        val dialogView = layoutInflater.inflate(R.layout.dialog_input, null)
        val inputLayout = dialogView.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.dialogInputLayout)
        val input = dialogView.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.dialogInputEditText)
        inputLayout.hint = getString(R.string.share_link_enter_password_hint)
        input.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD

        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.share_link_password_required_title)
            .setView(dialogView)
            .setCancelable(false)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val pwd = input.text?.toString().orEmpty()
                if (pwd.isBlank()) {
                    Toast.makeText(this, R.string.share_link_password_empty, Toast.LENGTH_SHORT).show()
                    promptLinkPasswordAndOpen(token, info, linkKey)
                } else {
                    openPublicLinkPreview(token, info, password = pwd, linkKey = linkKey)
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .show()
    }

    private fun openPublicLinkPreview(
        token: String,
        info: com.example.filemanagementapp.data.explorer.model.PublicLinkInfoResponse,
        password: String?,
        linkKey: String? = null
    ) {
        val baseUrl = "${BuildConfig.API_BASE_URL.trimEnd('/')}/api/public-link/$token/download"
        val urlWithPwd = if (!password.isNullOrBlank()) {
            "$baseUrl?password=${Uri.encode(password)}"
        } else {
            baseUrl
        }
        val previewUrl = if (!linkKey.isNullOrBlank()) {
            "$urlWithPwd#k=${Uri.encode(linkKey)}"
        } else {
            urlWithPwd
        }
        val ext = info.fileName.substringAfterLast('.', "").lowercase()
        val type = if (ext.isNotEmpty()) ExplorerItem.Type.FILE else ExplorerItem.Type.FOLDER

        val item = ExplorerItem(
            id = token,
            name = info.fileName,
            path = info.filePath,
            type = type,
            modified = "",
            permission = "PUBLIC_READ",
            previewUrl = previewUrl,
            sizeBytes = info.size,
            ownerUsername = info.ownerUsername
        )

        launchPreviewActivity(item)
    }

    private fun handleInternalLink(owner: String, path: String) {
        lifecycleScope.launch {
            val result = explorerRepository.getFileInfo(owner, path)
            if (result.isSuccess) {
                val info = result.getOrNull()
                if (info != null) {
                    val ext = info.fileName.substringAfterLast('.', "").lowercase()
                    val type = if (ext.isNotEmpty()) ExplorerItem.Type.FILE else ExplorerItem.Type.FOLDER
                    
                    val internalPreviewUrl = "${BuildConfig.API_BASE_URL.trimEnd('/')}/api/data/download?username=${Uri.encode(owner)}&filePath=${Uri.encode(info.filePath)}"
                    val item = ExplorerItem(
                        id = "$owner:$path",
                        name = info.fileName,
                        path = info.filePath,
                        type = type,
                        modified = "",
                        permission = info.permission ?: "READ",
                        previewUrl = internalPreviewUrl,
                        sizeBytes = info.size,
                        ownerUsername = owner
                    )
                    
                    launchPreviewActivity(item)
                }
            } else {
                val errorMsg = result.exceptionOrNull()?.message ?: "Bạn không có quyền truy cập file này hoặc file không tồn tại"
                if (errorMsg.contains("401") || errorMsg.contains("403") || errorMsg.contains("cập")) {
                    Toast.makeText(this@DeepLinkRoutingActivity, "Vui lòng đăng nhập để xem file này", Toast.LENGTH_LONG).show()
                    val loginIntent = Intent(this@DeepLinkRoutingActivity, LoginActivity::class.java)
                    startActivity(loginIntent)
                    finish()
                } else {
                    showErrorAndFinish(errorMsg)
                }
            }
        }
    }

    private fun launchPreviewActivity(item: ExplorerItem) {
        val intent = FilePreviewActivity.newIntent(
            context = this,
            item = item,
            username = item.ownerUsername.orEmpty(),
            analyzedImagePath = null,
            ocrText = null,
            aiTags = emptyList()
        )
        startActivity(intent)
        finish()
    }

    private fun showErrorAndFinish(msg: String) {
        progressBar.visibility = View.GONE
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        finish()
    }
}
