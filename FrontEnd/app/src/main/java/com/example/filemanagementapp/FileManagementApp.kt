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
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.ResponseBody.Companion.toResponseBody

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
                    val encBytes = response.body?.bytes()
                    if (encBytes != null && E2eeCryptoManager.isE2eePayload(encBytes)) {
                        val decrypted = runCatching { E2eeCryptoManager.decryptBytes(encBytes) }.getOrNull()
                        if (decrypted != null) {
                            return@addInterceptor response.newBuilder()
                                .body(decrypted.toResponseBody("image/*".toMediaTypeOrNull()))
                                .build()
                        }
                    } else if (encBytes != null) {
                        return@addInterceptor response.newBuilder()
                            .body(encBytes.toResponseBody(response.body?.contentType()))
                            .build()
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
}
