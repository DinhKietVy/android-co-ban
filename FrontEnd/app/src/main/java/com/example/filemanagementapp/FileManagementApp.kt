package com.example.filemanagementapp

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.example.filemanagementapp.data.explorer.network.ExplorerNetworkModule
import com.example.filemanagementapp.data.auth.local.DeviceFingerprintProvider
import com.example.filemanagementapp.data.auth.network.SessionCookieJar
import com.example.filemanagementapp.data.local.profile.SettingsPreferencesRepository
import com.example.filemanagementapp.security.AppSecurityManager
import com.example.filemanagementapp.security.E2eeCryptoManager
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.ResponseBody
import okio.BufferedSource
import okio.buffer
import okio.source
import java.io.File

class FileManagementApp : Application(), ImageLoaderFactory {
    private val applicationScope = MainScope()

    override fun onCreate() {
        super.onCreate()
        SessionCookieJar.initialize(this)
        DeviceFingerprintProvider.initialize(this)

        val settingsRepository = SettingsPreferencesRepository(this)
        AppSecurityManager.initialize(this, settingsRepository)
        applicationScope.launch {
            settingsRepository.themeModeFlow.collect { mode ->
                AppCompatDelegate.setDefaultNightMode(mode)
            }
        }
    }

    override fun newImageLoader(): ImageLoader {
        val imageClient = ExplorerNetworkModule.okHttpClient.newBuilder()
            .addInterceptor { chain ->
                val request = chain.request()
                val response = chain.proceed(request)
                val isEncUrl = request.url.queryParameter("filePath")
                    ?.endsWith(".enc", ignoreCase = true) == true
                if (response.isSuccessful && isEncUrl) {
                    val body = response.body
                    if (body != null) {
                        val tempEncFile = File.createTempFile("coil-enc-", ".enc", cacheDir)
                        var tempDecFile: File? = null
                        try {
                            tempEncFile.outputStream().use { out ->
                                body.byteStream().use { input ->
                                    input.copyTo(out, bufferSize = 64 * 1024)
                                }
                            }
                            body.close()

                            if (E2eeCryptoManager.isE2eeFile(tempEncFile)) {
                                val decFile = File.createTempFile("coil-dec-", ".tmp", cacheDir)
                                tempDecFile = decFile
                                val accountId = request.url.queryParameter("username")
                                val decryptedOk = runCatching {
                                    decFile.outputStream().use { out ->
                                        E2eeCryptoManager.decryptFileToStream(
                                            encFile = tempEncFile,
                                            output = out,
                                            accountId = accountId
                                        )
                                    }
                                }.isSuccess
                                if (decryptedOk) {
                                    tempEncFile.delete()
                                    return@addInterceptor response.newBuilder()
                                        .body(fileBackedResponseBody(decFile, "image/*".toMediaTypeOrNull()))
                                        .build()
                                }
                                decFile.delete()
                                tempDecFile = null
                            }

                            return@addInterceptor response.newBuilder()
                                .body(fileBackedResponseBody(tempEncFile, body.contentType()))
                                .build()
                        } catch (t: Throwable) {
                            tempEncFile.delete()
                            tempDecFile?.delete()
                            throw t
                        }
                    }
                }
                response
            }
            .build()

        return ImageLoader.Builder(this)
            .okHttpClient { imageClient }
            .crossfade(true)
            .build()
    }

    private fun fileBackedResponseBody(file: File, contentType: MediaType?): ResponseBody {
        val source = file.source().buffer()
        return object : ResponseBody() {
            override fun contentType(): MediaType? = contentType
            override fun contentLength(): Long = file.length()
            override fun source(): BufferedSource = source
            override fun close() {
                runCatching { source.close() }
                file.delete()
            }
        }
    }
}
