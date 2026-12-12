package com.example.filemanagementapp.data.local.profile

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private const val SETTINGS_PREFERENCES_NAME = "settings_preferences"

private val Context.settingsDataStore by preferencesDataStore(
    name = SETTINGS_PREFERENCES_NAME
)

data class AiFeaturesSettings(
    val autoOcrEnabled: Boolean = false,
    val autoObjectEnabled: Boolean = false,
    val aiMetadataEnabled: Boolean = false,
    val aiTargetExtensions: String = "jpg, jpeg, png, webp"
)

data class AppSecuritySettings(
    val biometricLockEnabled: Boolean = false,
    val screenSecurityEnabled: Boolean = true,
    val e2eeUploadEnabled: Boolean = false
)

class SettingsPreferencesRepository(private val context: Context) {

    private object Keys {
        val autoOcrEnabled = booleanPreferencesKey("auto_ocr_enabled")
        val autoObjectEnabled = booleanPreferencesKey("auto_object_enabled")
        val aiMetadataEnabled = booleanPreferencesKey("ai_metadata_enabled")
        val aiTargetExtensions = stringPreferencesKey("ai_target_extensions")
        val themeMode = intPreferencesKey("theme_mode")
        val biometricLockEnabled = booleanPreferencesKey("biometric_lock_enabled")
        val screenSecurityEnabled = booleanPreferencesKey("screen_security_enabled")
        val e2eeUploadEnabled = booleanPreferencesKey("e2ee_upload_enabled")
    }

    val aiSettingsFlow: Flow<AiFeaturesSettings> = context.settingsDataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { preferences ->
            AiFeaturesSettings(
                autoOcrEnabled = preferences[Keys.autoOcrEnabled] ?: false,
                autoObjectEnabled = preferences[Keys.autoObjectEnabled] ?: false,
                aiMetadataEnabled = preferences[Keys.aiMetadataEnabled] ?: false,
                aiTargetExtensions = preferences[Keys.aiTargetExtensions] ?: "jpg, jpeg, png, webp"
            )
        }

    val themeModeFlow: Flow<Int> = context.settingsDataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { preferences ->
            preferences[Keys.themeMode] ?: androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }

    val securitySettingsFlow: Flow<AppSecuritySettings> = context.settingsDataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { preferences ->
            AppSecuritySettings(
                biometricLockEnabled = preferences[Keys.biometricLockEnabled] ?: false,
                screenSecurityEnabled = preferences[Keys.screenSecurityEnabled] ?: true,
                e2eeUploadEnabled = preferences[Keys.e2eeUploadEnabled] ?: false
            )
        }

    suspend fun updateAutoOcr(enabled: Boolean) {
        context.settingsDataStore.edit { preferences ->
            preferences[Keys.autoOcrEnabled] = enabled
        }
    }

    suspend fun updateAutoObject(enabled: Boolean) {
        context.settingsDataStore.edit { preferences ->
            preferences[Keys.autoObjectEnabled] = enabled
        }
    }

    suspend fun updateAiMetadata(enabled: Boolean) {
        context.settingsDataStore.edit { preferences ->
            preferences[Keys.aiMetadataEnabled] = enabled
        }
    }

    suspend fun updateAiTargetExtensions(extensions: String) {
        context.settingsDataStore.edit { preferences ->
            preferences[Keys.aiTargetExtensions] = extensions
        }
    }

    suspend fun updateThemeMode(mode: Int) {
        context.settingsDataStore.edit { preferences ->
            preferences[Keys.themeMode] = mode
        }
    }

    suspend fun updateBiometricLock(enabled: Boolean) {
        context.settingsDataStore.edit { preferences ->
            preferences[Keys.biometricLockEnabled] = enabled
        }
    }

    suspend fun updateScreenSecurity(enabled: Boolean) {
        context.settingsDataStore.edit { preferences ->
            preferences[Keys.screenSecurityEnabled] = enabled
        }
    }

    suspend fun updateE2eeUpload(enabled: Boolean) {
        context.settingsDataStore.edit { preferences ->
            preferences[Keys.e2eeUploadEnabled] = enabled
        }
    }
}
