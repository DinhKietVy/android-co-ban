package com.example.filemanagementapp.explorer

import java.io.Serializable
import androidx.annotation.DrawableRes


data class ExplorerItem(
    val id: String,
    val name: String,
    val path: String,
    val type: Type,
    val modified: String,
    val modifiedEpochMillis: Long? = null,
    val itemCount: Int? = null,
    val size: String? = null,
    val sizeBytes: Long? = null,
    val previewUrl: String? = null,
    val isImagePreviewable: Boolean = false,
    @param:DrawableRes val fallbackIconRes: Int? = null,
    val tags: List<String> = emptyList(),
    val aiAnalyzed: Boolean = false,
    val ocrSnippet: String? = null,
    val analyzedImagePath: String? = null,
    val isFavorite: Boolean = false,
    val ownerUsername: String? = null,
    val permission: String? = null,
    val isGoogleDriveItem: Boolean = false,
    val isSharedItem: Boolean = false,
    val driveFileId: String? = null,
    val driveShortcutId: String? = null,
    val driveMimeType: String? = null,
    val driveWebViewLink: String? = null
) : Serializable {
    val isEncryptedFile: Boolean
        get() = type == Type.FILE && name.endsWith(".enc", ignoreCase = true)

    val displayName: String
        get() = if (isEncryptedFile) stripEncSuffix(name) else name

    companion object {
        private val DUP_AFTER_EXT_REGEX = Regex("""^(.+)\.([A-Za-z0-9]{1,10})\s(\(\d+\))$""")

        fun stripEncSuffix(rawName: String): String {
            if (!rawName.endsWith(".enc", ignoreCase = true)) return rawName
            val withoutEnc = rawName.removeSuffix(".enc").ifBlank { rawName }
            val match = DUP_AFTER_EXT_REGEX.matchEntire(withoutEnc)
            return if (match != null) {
                "${match.groupValues[1]} ${match.groupValues[3]}.${match.groupValues[2]}"
            } else {
                withoutEnc
            }
        }
    }

    enum class Type {
        FOLDER,
        FILE
    }
}
