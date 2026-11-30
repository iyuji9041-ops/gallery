package com.photo.gallery.security

import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import com.photo.gallery.security.crypto.InMemoryTestVaultKeyProvider
import com.photo.gallery.security.crypto.VaultCryptoManager
import com.photo.gallery.security.crypto.VaultKeyProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

class VaultCryptoTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val masterKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val associatedData = "TestAssociatedData".toByteArray(Charsets.UTF_8)
    private val magicHeader = byteArrayOf(0x56, 0x4C, 0x54, 0x31)

    private fun createStreamingAead(): AesGcmHkdfStreaming {
        return AesGcmHkdfStreaming(
            masterKey,
            "HmacSha256",
            32,
            4096, // 4KB segment size for test
            0
        )
    }

    @Test
    fun testEncryptDecryptRoundTrip() {
        val streaming = createStreamingAead()
        val originalData = ByteArray(50 * 1024) { (it % 256).toByte() }

        // Encrypt
        val cipherOut = ByteArrayOutputStream()
        cipherOut.write(magicHeader)
        val encStream = streaming.newEncryptingStream(cipherOut, associatedData)
        encStream.write(originalData)
        encStream.close()

        val ciphertext = cipherOut.toByteArray()
        assertTrue("Ciphertext must be larger than plaintext due to AEAD segments and headers", ciphertext.size > originalData.size)

        // Decrypt
        val cipherIn = ByteArrayInputStream(ciphertext)
        val header = ByteArray(magicHeader.size)
        cipherIn.read(header)
        assertArrayEquals("Magic header must match", magicHeader, header)

        val decStream = streaming.newDecryptingStream(cipherIn, associatedData)
        val decryptedData = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        var read: Int
        while (decStream.read(buf).also { read = it } != -1) {
            decryptedData.write(buf, 0, read)
        }
        decStream.close()

        assertArrayEquals("Decrypted data must match original plaintext exactly", originalData, decryptedData.toByteArray())
    }

    @Test
    fun testTamperDetection() {
        val streaming = createStreamingAead()
        val originalData = "Super secret vault content that must not be altered".toByteArray()

        val cipherOut = ByteArrayOutputStream()
        cipherOut.write(magicHeader)
        val encStream = streaming.newEncryptingStream(cipherOut, associatedData)
        encStream.write(originalData)
        encStream.close()

        val ciphertext = cipherOut.toByteArray()

        // Tamper with one byte in the ciphertext body
        ciphertext[ciphertext.size - 5] = (ciphertext[ciphertext.size - 5] + 1).toByte()

        val cipherIn = ByteArrayInputStream(ciphertext)
        val header = ByteArray(magicHeader.size)
        cipherIn.read(header)

        try {
            val decStream = streaming.newDecryptingStream(cipherIn, associatedData)
            val buf = ByteArray(1024)
            while (decStream.read(buf) != -1) {}
            fail("Decryption must throw an exception when ciphertext is tampered with")
        } catch (e: Exception) {
            // Expected AEAD authentication failure
            assertTrue(e.message != null || e.cause != null)
        }
    }

    @Test
    fun testRandomAccessSeeking() {
        val streaming = createStreamingAead()
        // Create 64 KB of patterned data
        val originalData = ByteArray(64 * 1024) { (it % 251).toByte() }

        val tempFile = File.createTempFile("vault_seek_test", ".enc")
        tempFile.deleteOnExit()

        val fileOut = tempFile.outputStream()
        fileOut.write(magicHeader)
        val encStream = streaming.newEncryptingStream(fileOut, associatedData)
        encStream.write(originalData)
        encStream.close()

        val rawChannel = java.io.FileInputStream(tempFile).channel

        // Consume header
        val headerBuf = ByteBuffer.allocate(magicHeader.size)
        rawChannel.read(headerBuf)
        headerBuf.flip()

        val subChannel = object : SeekableByteChannel {
            override fun isOpen(): Boolean = rawChannel.isOpen
            override fun close() = rawChannel.close()
            override fun read(dst: ByteBuffer): Int = rawChannel.read(dst)
            override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException()
            override fun position(): Long = rawChannel.position() - magicHeader.size
            override fun position(newPosition: Long): SeekableByteChannel {
                rawChannel.position(newPosition + magicHeader.size)
                return this
            }
            override fun size(): Long = rawChannel.size() - magicHeader.size
            override fun truncate(size: Long): SeekableByteChannel = throw UnsupportedOperationException()
        }

        val seekChannel = streaming.newSeekableDecryptingChannel(subChannel, associatedData)

        // Seek to arbitrary offsets and verify
        val seekOffsets = listOf(0L, 512L, 4096L, 10240L, 32768L, 60000L)
        for (offset in seekOffsets) {
            seekChannel.position(offset)
            assertEquals("Channel position must match requested seek position", offset, seekChannel.position())

            val readBuf = ByteBuffer.allocate(256)
            val bytesRead = seekChannel.read(readBuf)
            assertEquals("Must read 256 bytes", 256, bytesRead)
            readBuf.flip()

            val actualSlice = ByteArray(bytesRead)
            readBuf.get(actualSlice)

            val expectedSlice = originalData.copyOfRange(offset.toInt(), (offset + bytesRead).toInt())
            assertArrayEquals("Read bytes at offset $offset must match original plaintext slice", expectedSlice, actualSlice)
        }

        seekChannel.close()
        tempFile.delete()
    }

    @Test
    fun testKeystoreAesGcmRandomizedIvEncryptionRoundTrip() {
        // Simulates Android KeyStore randomized encryption where caller-provided IVs are rejected
        val keyGen = javax.crypto.KeyGenerator.getInstance("AES")
        keyGen.init(256)
        val kek = keyGen.generateKey()

        val rawMasterKey = ByteArray(32).also { SecureRandom().nextBytes(it) }

        // Must init WITHOUT caller-provided IV
        val encCipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        encCipher.init(javax.crypto.Cipher.ENCRYPT_MODE, kek)
        val generatedIv = encCipher.iv
        org.junit.Assert.assertNotNull("System-generated IV must not be null", generatedIv)
        assertEquals("Standard GCM IV must be 12 bytes", 12, generatedIv.size)

        val encryptedKey = encCipher.doFinal(rawMasterKey)

        // Decryption must succeed with the generated IV
        val decCipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        decCipher.init(
            javax.crypto.Cipher.DECRYPT_MODE,
            kek,
            javax.crypto.spec.GCMParameterSpec(128, generatedIv)
        )
        val decryptedKey = decCipher.doFinal(encryptedKey)

        assertArrayEquals("Decrypted master key must match original exactly", rawMasterKey, decryptedKey)
    }

    @Test
    fun testKeystoreFailureRetriesOnceThenRefusesWithoutWritingSwFile() {
        val keyDir = tempFolder.newFolder("keys_fail")
        var attempts = 0
        val failingProvider = object : VaultKeyProvider {
            override fun getOrCreateKek(): SecretKey {
                attempts++
                throw IllegalStateException("Simulated hardware keystore outage #$attempts")
            }

            override fun getOrCreateBiometricKek(): SecretKey? = null
        }

        val crypto = VaultCryptoManager(keyDir, failingProvider)
        // init calls ensureMasterKeyInitialized -> 2 attempts (initial + 1 retry)
        assertEquals(2, attempts)
        assertFalse("Vault must stay locked when keystore fails", crypto.isUnlocked)
        assertNotNull("Clear crypto error must be recorded", crypto.lastCryptoError)

        // Unlock attempt also retries once and refuses
        assertFalse(crypto.unlockWithKeystore())
        assertEquals(4, attempts)
        assertFalse(crypto.isUnlocked)

        // Never write a .sw plaintext key file to disk
        val swFiles = keyDir.listFiles { _, name -> name.endsWith(".sw") } ?: emptyArray()
        assertEquals("No .sw key file may ever be written", 0, swFiles.size)
        assertFalse(File(keyDir, "master.key.enc").exists())
    }

    @Test
    fun testKeystoreTransientFailureRecoversOnSingleRetry() {
        val keyDir = tempFolder.newFolder("keys_transient")
        val realKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var attempts = 0
        val flakyProvider = object : VaultKeyProvider {
            override fun getOrCreateKek(): SecretKey {
                attempts++
                if (attempts == 1) {
                    throw IllegalStateException("Transient keystore glitch")
                }
                return realKey
            }

            override fun getOrCreateBiometricKek(): SecretKey? = null
        }

        val crypto = VaultCryptoManager(keyDir, flakyProvider)
        assertEquals("Should succeed on retry (2 attempts)", 2, attempts)
        assertTrue("Vault should unlock cleanly after transient recovery", crypto.unlockWithKeystore())
        assertTrue(crypto.isUnlocked)
        assertFalse(File(keyDir, "gallery_vault_kek.sw").exists())
    }

    @Test
    fun testLegacySwKeyMigratesToKeystoreAndSecurelyDeletesSwFile() {
        val keyDir = tempFolder.newFolder("keys_migrate")
        val swBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val legacySwFile = File(keyDir, "gallery_vault_kek.sw")
        legacySwFile.writeBytes(swBytes)

        // Wrap a known master key using the legacy .sw key
        val originalMaster = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val swKek = SecretKeySpec(swBytes, "AES")
        val wrapCipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, swKek)
        }
        val iv = wrapCipher.iv
        val wrapped = wrapCipher.doFinal(originalMaster)
        val masterEncFile = File(keyDir, "master.key.enc")
        FileOutputStream(masterEncFile).use { out ->
            out.write(iv)
            out.write(wrapped)
        }

        // Encrypt a vault payload under originalMaster before migration
        val payload = "Private photo bytes preserved across .sw migration".toByteArray()
        val vaultFile = tempFolder.newFile("vault_legacy.enc")
        val preMigrationAead = AesGcmHkdfStreaming(originalMaster, "HmacSha256", 32, 64 * 1024, 0)
        FileOutputStream(vaultFile).use { rawOut ->
            rawOut.write(VaultCryptoManager.MAGIC_HEADER)
            preMigrationAead.newEncryptingStream(rawOut, "GalleryVaultAEAD_v1".toByteArray()).use { enc ->
                enc.write(payload)
            }
        }

        // Initialize VaultCryptoManager with a fresh Keystore-simulating provider
        val keystoreProvider = InMemoryTestVaultKeyProvider()
        val crypto = VaultCryptoManager(keyDir, keystoreProvider)

        assertFalse("Legacy .sw key file must be securely deleted after migration", legacySwFile.exists())
        assertTrue("Migrated vault must unlock with Keystore provider", crypto.unlockWithKeystore())

        val decrypted = FileInputStream(vaultFile).use { rawIn ->
            crypto.newDecryptingStream(rawIn).use { dec -> dec.readBytes() }
        }
        assertArrayEquals("Existing vault files must still decrypt identically", payload, decrypted)
    }
}
