package com.example.filemanagementapp.data.ai.repository

import com.example.filemanagementapp.security.E2eeCryptoManager
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PreparedAiImageTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val plaintext = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 1, 2, 3, 4)
    private val owner = "ai-upload-test@example.invalid"

    private fun encryptedPayload(): ByteArray {
        val source = temporary.newFile()
        source.writeBytes(plaintext)
        val encrypted = temporary.newFile()
        E2eeCryptoManager.encryptFile(source, encrypted, accountId = owner)
        return encrypted.readBytes()
    }

    @Test
    fun plaintextUploadKeepsBytesAndIsDeletedAfterUse() {
        val cache = temporary.newFolder()
        val image = PreparedAiImage.create(cache, "photo.jpg", plaintext, owner)
        image.use {
            assertArrayEquals(plaintext, it.file.readBytes())
            assertEquals("photo.jpg", it.fileName)
        }
        assertFalse(image.file.exists())
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test
    fun encryptedUploadUsesAuthenticatedPlaintextAndRemovesEncSuffix() {
        val cache = temporary.newFolder()
        val encrypted = encryptedPayload()
        assertTrue(E2eeCryptoManager.isE2eePayload(encrypted))
        PreparedAiImage.create(cache, "ảnh.jpg.ENC", encrypted, owner).use {
            assertArrayEquals(plaintext, it.file.readBytes())
            assertFalse(E2eeCryptoManager.isE2eeFile(it.file))
            assertEquals("ảnh.jpg", it.fileName)
            assertEquals(1, cache.listFiles()!!.size)
        }
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test
    fun ciphertextIsDetectedEvenIfFilenameHasNoEncSuffix() {
        val cache = temporary.newFolder()
        PreparedAiImage.create(cache, "photo.jpg", encryptedPayload(), owner).use {
            assertArrayEquals(plaintext, it.file.readBytes())
        }
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test
    fun wrongAccountFailsWithoutLeavingAnUpload() {
        val cache = temporary.newFolder()
        assertThrows(SecurityException::class.java) {
            PreparedAiImage.create(cache, "photo.jpg.enc", encryptedPayload(), "different-account")
        }
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test
    fun tamperedCiphertextFailsWithoutLeavingPlaintext() {
        val cache = temporary.newFolder()
        val encrypted = encryptedPayload()
        encrypted[encrypted.lastIndex] = (encrypted.last().toInt() xor 1).toByte()
        assertThrows(SecurityException::class.java) {
            PreparedAiImage.create(cache, "photo.jpg.enc", encrypted, owner)
        }
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test
    fun failedUploadStillRemovesDecryptedTemporaryFile() {
        val cache = temporary.newFolder()
        assertThrows(IOException::class.java) {
            PreparedAiImage.create(cache, "photo.jpg.enc", encryptedPayload(), owner).use {
                throw IOException("Simulated upload failure")
            }
        }
        assertTrue(cache.listFiles()!!.isEmpty())
    }
}
