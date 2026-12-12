package com.example.filemanagementapp.data.ai.repository

import com.example.filemanagementapp.security.E2eeCryptoManager
import java.io.Closeable
import java.io.File
import javax.crypto.SecretKey

/** Owns the temporary plaintext upload until the HTTP request completes. */
internal class PreparedAiImage private constructor(
    val file: File,
    val fileName: String
) : Closeable {
    override fun close() {
        file.delete()
    }

    companion object {
        fun create(
            cacheDir: File,
            fileName: String,
            contents: ByteArray,
            accountId: String,
            overrideKey: SecretKey? = null
        ): PreparedAiImage {
            val downloaded = File.createTempFile("ai-download-", ".tmp", cacheDir)
            var decrypted: File? = null
            try {
                downloaded.writeBytes(contents)
                val safeName = fileName.replace('\\', '/').substringAfterLast('/').ifBlank { "image.jpg" }
                val logicalName = if (safeName.endsWith(".enc", ignoreCase = true)) {
                    safeName.dropLast(4).ifBlank { "image.jpg" }
                } else {
                    safeName
                }
                if (!E2eeCryptoManager.isE2eeFile(downloaded)) {
                    return PreparedAiImage(downloaded, logicalName)
                }

                val plaintext = File.createTempFile("ai-upload-", ".tmp", cacheDir)
                decrypted = plaintext
                try {
                    plaintext.outputStream().use { output ->
                        E2eeCryptoManager.decryptFileToStream(downloaded, output, accountId, overrideKey)
                    }
                } catch (exception: Exception) {
                    throw SecurityException("Không thể giải mã ảnh để phân tích AI trên thiết bị này", exception)
                }
                downloaded.delete()
                return PreparedAiImage(plaintext, logicalName)
            } catch (exception: Throwable) {
                downloaded.delete()
                decrypted?.delete()
                throw exception
            }
        }
    }
}
