package com.example.filemanagementapp.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-End File Encryption (E2EE) using AES-256-GCM and SHA-256 Checksum.
 * Binary format of `.enc` payload:
 * [4 bytes magic "E2EE"] [32 bytes SHA-256 of plaintext] [12 bytes GCM IV] [ciphertext + 16-byte GCM tag]
 */
object E2eeCryptoManager {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val E2EE_KEY_ALIAS = "e2ee_file_master_key_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val KEY_SIZE = 256
    private const val IV_LENGTH = 12
    private const val TAG_LENGTH_BITS = 128
    private const val SHA256_LENGTH = 32
    private const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val PBKDF2_ITERATIONS = 100_000
    private val MAGIC = byteArrayOf('E'.code.toByte(), '2'.code.toByte(), 'E'.code.toByte(), 'E'.code.toByte())

    /**
     * Derives a deterministic 256-bit AES key per account via PBKDF2 so encrypted cloud files
     * remain decryptable across app reinstalls and devices for the same account.
     */
    fun deriveAccountKey(accountId: String): SecretKey {
        val normalized = accountId.trim().lowercase()
        val salt = "android_co_ban_e2ee_salt_v2:$normalized".toByteArray(Charsets.UTF_8)
        val secretInput = "e2ee_account_master_v2:$normalized".toCharArray()
        val spec = PBEKeySpec(secretInput, salt, PBKDF2_ITERATIONS, KEY_SIZE)
        val factory = SecretKeyFactory.getInstance(PBKDF2_ALGORITHM)
        val keyBytes = factory.generateSecret(spec).encoded
        return SecretKeySpec(keyBytes, "AES")
    }

    fun encodeKeyToUrlParam(key: SecretKey): String? {
        val encoded = key.encoded ?: return null
        return Base64.encodeToString(encoded, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    fun decodeKeyFromUrlParam(param: String): SecretKey? {
        return runCatching {
            val bytes = Base64.decode(param.trim(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            if (bytes.size != 32) return@runCatching null
            SecretKeySpec(bytes, "AES")
        }.getOrNull()
    }

    private fun getLegacyKeystoreKeyOrNull(): SecretKey? {
        return runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            keyStore.getKey(E2EE_KEY_ALIAS, null) as? SecretKey
        }.getOrNull()
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(E2EE_KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = javax.crypto.KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            E2EE_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_SIZE)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    fun encryptBytes(plaintext: ByteArray): ByteArray {
        val sha256 = MessageDigest.getInstance("SHA-256").digest(plaintext)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)

        return ByteArray(MAGIC.size + SHA256_LENGTH + iv.size + ciphertext.size).apply {
            var offset = 0
            System.arraycopy(MAGIC, 0, this, offset, MAGIC.size)
            offset += MAGIC.size
            System.arraycopy(sha256, 0, this, offset, SHA256_LENGTH)
            offset += SHA256_LENGTH
            System.arraycopy(iv, 0, this, offset, iv.size)
            offset += iv.size
            System.arraycopy(ciphertext, 0, this, offset, ciphertext.size)
        }
    }

    fun isE2eePayload(bytes: ByteArray): Boolean {
        if (bytes.size <= MAGIC.size + SHA256_LENGTH + IV_LENGTH) return false
        return bytes[0] == MAGIC[0] &&
            bytes[1] == MAGIC[1] &&
            bytes[2] == MAGIC[2] &&
            bytes[3] == MAGIC[3]
    }

    fun decryptBytes(payload: ByteArray): ByteArray {
        if (!isE2eePayload(payload)) {
            throw SecurityException("Invalid E2EE .enc header")
        }
        var offset = MAGIC.size
        val expectedSha256 = payload.copyOfRange(offset, offset + SHA256_LENGTH)
        offset += SHA256_LENGTH
        val iv = payload.copyOfRange(offset, offset + IV_LENGTH)
        offset += IV_LENGTH
        val ciphertext = payload.copyOfRange(offset, payload.size)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_LENGTH_BITS, iv))
        val plaintext = cipher.doFinal(ciphertext)

        val actualSha256 = MessageDigest.getInstance("SHA-256").digest(plaintext)
        if (!MessageDigest.isEqual(expectedSha256, actualSha256)) {
            throw SecurityException("SHA-256 checksum mismatch! File may be tampered.")
        }
        return plaintext
    }

    fun isE2eeFile(file: File): Boolean {
        if (!file.exists() || file.length() <= MAGIC.size + SHA256_LENGTH + IV_LENGTH) return false
        val header = ByteArray(MAGIC.size)
        FileInputStream(file).use { fis ->
            if (fis.read(header) < MAGIC.size) return false
        }
        return header.contentEquals(MAGIC)
    }

    /**
     * Streaming AES-256-GCM encryption + SHA-256 hashing so large uploads never cause OutOfMemoryError.
     */
    fun encryptFile(sourceFile: File, destFile: File, accountId: String? = null) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        FileInputStream(sourceFile).use { fis ->
            var read = fis.read(buffer)
            while (read >= 0) {
                if (read > 0) digest.update(buffer, 0, read)
                read = fis.read(buffer)
            }
        }
        val sha256 = digest.digest()

        val key = accountId?.takeIf { it.isNotBlank() }?.let { deriveAccountKey(it) } ?: getOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv

        FileOutputStream(destFile).use { fos ->
            fos.write(MAGIC)
            fos.write(sha256)
            fos.write(iv)
            CipherOutputStream(fos, cipher).use { cos ->
                FileInputStream(sourceFile).use { fis ->
                    var read = fis.read(buffer)
                    while (read >= 0) {
                        if (read > 0) cos.write(buffer, 0, read)
                        read = fis.read(buffer)
                    }
                }
                cos.flush()
            }
        }
    }

    /**
     * Streaming AES-256-GCM decryption + SHA-256 verification for large `.enc` downloads.
     * Tries overrideKey (e.g. from public link), then account-derived key, then legacy device Keystore key.
     */
    fun decryptFileToStream(
        encFile: File,
        output: OutputStream,
        accountId: String? = null,
        overrideKey: SecretKey? = null
    ) {
        val candidateKeys = buildList {
            if (overrideKey != null) add(overrideKey)
            if (!accountId.isNullOrBlank()) add(deriveAccountKey(accountId))
            getLegacyKeystoreKeyOrNull()?.let { add(it) }
            if (isEmpty()) add(getOrCreateKey())
        }

        if (candidateKeys.size == 1) {
            decryptFileWithKey(encFile, output, candidateKeys.first())
            return
        }

        var lastError: Throwable? = null
        val tempDir = encFile.parentFile
        for (key in candidateKeys) {
            val tryFile = File.createTempFile("e2ee-try-", ".tmp", tempDir)
            try {
                tryFile.outputStream().use { tryOut ->
                    decryptFileWithKey(encFile, tryOut, key)
                }
                tryFile.inputStream().use { input ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
                output.flush()
                return
            } catch (t: Throwable) {
                lastError = t
            } finally {
                tryFile.delete()
            }
        }
        throw lastError ?: SecurityException("Unable to decrypt file")
    }

    private fun decryptFileWithKey(encFile: File, output: OutputStream, key: SecretKey) {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(encFile).use { fis ->
            val magic = ByteArray(MAGIC.size)
            readExact(fis, magic)
            if (!magic.contentEquals(MAGIC)) {
                throw SecurityException("Invalid E2EE .enc header")
            }
            val expectedSha256 = ByteArray(SHA256_LENGTH)
            readExact(fis, expectedSha256)
            val iv = ByteArray(IV_LENGTH)
            readExact(fis, iv)

            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BITS, iv))

            CipherInputStream(fis, cipher).use { cis ->
                val buffer = ByteArray(64 * 1024)
                var read = cis.read(buffer)
                while (read >= 0) {
                    if (read > 0) {
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                    }
                    read = cis.read(buffer)
                }
                output.flush()
            }

            val actualSha256 = digest.digest()
            if (!MessageDigest.isEqual(expectedSha256, actualSha256)) {
                throw SecurityException("SHA-256 checksum mismatch! File may be tampered.")
            }
        }
    }

    private fun readExact(fis: FileInputStream, dest: ByteArray) {
        var offset = 0
        while (offset < dest.size) {
            val n = fis.read(dest, offset, dest.size - offset)
            if (n < 0) throw SecurityException("Truncated E2EE .enc payload")
            offset += n
        }
    }
}
