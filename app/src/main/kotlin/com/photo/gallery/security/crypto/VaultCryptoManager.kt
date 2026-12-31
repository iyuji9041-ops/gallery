package com.photo.gallery.security.crypto

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricPrompt
import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import com.photo.gallery.data.local.dao.SecurityDao
import com.photo.gallery.util.GalleryLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Arrays
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class VaultKeystoreUnavailableException(
    message: String,
    cause: Throwable? = null
) : SecurityException(message, cause)

/**
 * Abstraction over KEK provisioning so the app strictly uses Android Keystore
 * while JVM unit tests can inject an in-memory provider without disk key files.
 */
interface VaultKeyProvider {
    fun getOrCreateKek(): SecretKey
    fun getOrCreateBiometricKek(): SecretKey?
}

class AndroidKeystoreVaultKeyProvider(private val context: Context) : VaultKeyProvider {
    override fun getOrCreateKek(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!keyStore.containsAlias(KEK_ALIAS)) {
            val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val builder = KeyGenParameterSpec.Builder(
                KEK_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)

            val hasStrongBox = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
            } else {
                false
            }

            if (hasStrongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    builder.setIsStrongBoxBacked(true)
                    keyGenerator.init(builder.build())
                    keyGenerator.generateKey()
                } catch (_: Exception) {
                    builder.setIsStrongBoxBacked(false)
                    keyGenerator.init(builder.build())
                    keyGenerator.generateKey()
                }
            } else {
                keyGenerator.init(builder.build())
                keyGenerator.generateKey()
            }
        }
        return (keyStore.getEntry(KEK_ALIAS, null) as KeyStore.SecretKeyEntry).secretKey
    }

    override fun getOrCreateBiometricKek(): SecretKey? {
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (!keyStore.containsAlias(BIO_KEK_ALIAS)) {
                val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                val builder = KeyGenParameterSpec.Builder(
                    BIO_KEK_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setUserAuthenticationRequired(true)
                    .apply {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                        } else {
                            @Suppress("DEPRECATION")
                            setUserAuthenticationValidityDurationSeconds(-1)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                            setInvalidatedByBiometricEnrollment(true)
                        }
                    }

                keyGenerator.init(builder.build())
                keyGenerator.generateKey()
            }
            (keyStore.getEntry(BIO_KEK_ALIAS, null) as KeyStore.SecretKeyEntry).secretKey
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEK_ALIAS = "gallery_vault_kek"
        private const val BIO_KEK_ALIAS = "gallery_vault_biometric_kek"
    }
}

/**
 * In-memory AES-256 key provider strictly for JVM unit tests.
 * Never writes key bytes to disk.
 */
class InMemoryTestVaultKeyProvider(
    initialKek: SecretKey? = null
) : VaultKeyProvider {
    private val kek: SecretKey = initialKek ?: KeyGenerator.getInstance("AES").apply {
        init(256)
    }.generateKey()

    override fun getOrCreateKek(): SecretKey = kek
    override fun getOrCreateBiometricKek(): SecretKey? = null
}

/**
 * Vault Cryptographic Manager:
 * 1. Tink Streaming AEAD (AesGcmHkdfStreaming) with AES-256-GCM and HKDF-SHA256.
 * 2. Hardware-backed Android Keystore key wrapping (with StrongBox when available).
 *    Never writes raw key material to disk or silently downgrades to plaintext key files.
 * 3. Migrates any legacy '.sw' wrapped master key into Android Keystore and securely deletes '.sw'.
 * 4. In-memory master key zeroed out on lock.
 * 5. Streaming encryption/decryption with random-access seek support for Media3/Coil.
 */
class VaultCryptoManager internal constructor(
    private val keyDir: File,
    private val keyProvider: VaultKeyProvider
) {

    constructor(
        context: Context,
        keyProvider: VaultKeyProvider = AndroidKeystoreVaultKeyProvider(context)
    ) : this(File(context.filesDir, "vault_keys"), keyProvider)

    companion object {
        private const val KEK_ALIAS = "gallery_vault_kek"
        private const val MASTER_KEY_SIZE = 32 // 256 bits
        private const val GCM_IV_LENGTH = 12
        private const val GCM_TAG_LENGTH = 128
        private const val SEGMENT_SIZE = 64 * 1024 // 64 KB segment size for streaming media
        val MAGIC_HEADER = byteArrayOf(0x56, 0x4C, 0x54, 0x31) // "VLT1"
        private val ASSOCIATED_DATA = "GalleryVaultAEAD_v1".toByteArray(Charsets.UTF_8)
    }

    private val secureRandom = SecureRandom()
    init {
        if (!keyDir.exists()) keyDir.mkdirs()
    }
    private val masterKeyEncFile = File(keyDir, "master.key.enc")
    private val biometricMasterKeyEncFile = File(keyDir, "master.bio.enc")
    private val legacySwKeyFile = File(keyDir, "$KEK_ALIAS.sw")

    @Volatile
    private var activeMasterKey: ByteArray? = null

    @Volatile
    var lastCryptoError: String? = null
        private set

    val isUnlocked: Boolean
        get() = activeMasterKey != null

    init {
        try {
            migrateLegacySwFileIfNeeded()
            ensureMasterKeyInitialized()
        } catch (e: Exception) {
            lastCryptoError = e.message ?: "Hardware Keystore unavailable. Cannot initialize vault."
            GalleryLog.e("VaultCryptoManager", e) { "Vault initialization failed without software fallback" }
        }
    }

    // --- Keystore Management (Retry Once, Never Write Key Bytes to Disk) ---

    private fun acquireKekWithRetry(): SecretKey {
        var lastError: Exception? = null
        repeat(2) { attempt ->
            try {
                return keyProvider.getOrCreateKek()
            } catch (e: Exception) {
                lastError = e
                GalleryLog.w("VaultCryptoManager") { "Keystore KEK attempt ${attempt + 1} failed: ${e.message}" }
            }
        }
        throw VaultKeystoreUnavailableException(
            "Android Keystore failed; refusing to enable or open vault without hardware protection.",
            lastError
        )
    }

    /**
     * Migrates any legacy installation that had a plaintext '.sw' key wrapping master.key.enc:
     * 1. Unwraps master.key.enc with the legacy '.sw' key.
     * 2. Re-wraps master key with the Keystore KEK (or recovers if already re-wrapped).
     * 3. Verifies the re-wrapped master.key.enc decrypts cleanly with the Keystore KEK.
     * 4. Securely wipes and deletes the '.sw' file.
     */
    @Synchronized
    private fun migrateLegacySwFileIfNeeded() {
        if (!legacySwKeyFile.exists()) return

        if (!masterKeyEncFile.exists() || masterKeyEncFile.length() < GCM_IV_LENGTH + 16) {
            secureWipeAndDelete(legacySwKeyFile)
            return
        }

        val fileBytes = masterKeyEncFile.readBytes()
        if (fileBytes.size < GCM_IV_LENGTH + 16) return

        val iv = fileBytes.copyOfRange(0, GCM_IV_LENGTH)
        val cipherText = fileBytes.copyOfRange(GCM_IV_LENGTH, fileBytes.size)
        val swBytes = legacySwKeyFile.readBytes()

        var unwrappedMaster: ByteArray? = null
        try {
            if (swBytes.size == MASTER_KEY_SIZE) {
                val swKey = SecretKeySpec(swBytes, "AES")
                try {
                    val decCipher = Cipher.getInstance("AES/GCM/NoPadding")
                    decCipher.init(Cipher.DECRYPT_MODE, swKey, GCMParameterSpec(GCM_TAG_LENGTH, iv))
                    unwrappedMaster = decCipher.doFinal(cipherText)
                } catch (swDecErr: Exception) {
                    // Check if master.key.enc was already migrated to Keystore (e.g. crash before .sw wipe)
                    val ksKek = acquireKekWithRetry()
                    val ksCipher = Cipher.getInstance("AES/GCM/NoPadding")
                    ksCipher.init(Cipher.DECRYPT_MODE, ksKek, GCMParameterSpec(GCM_TAG_LENGTH, iv))
                    val verified = ksCipher.doFinal(cipherText)
                    Arrays.fill(verified, 0.toByte())
                    secureWipeAndDelete(legacySwKeyFile)
                    return
                }
            } else {
                // Corrupt .sw file; verify Keystore can unlock before removing
                val ksKek = acquireKekWithRetry()
                val ksCipher = Cipher.getInstance("AES/GCM/NoPadding")
                ksCipher.init(Cipher.DECRYPT_MODE, ksKek, GCMParameterSpec(GCM_TAG_LENGTH, iv))
                val verified = ksCipher.doFinal(cipherText)
                Arrays.fill(verified, 0.toByte())
                secureWipeAndDelete(legacySwKeyFile)
                return
            }

            val masterBytes = unwrappedMaster ?: return
            val ksKek = acquireKekWithRetry()
            wrapAndVerifyMasterKey(masterBytes, ksKek)
            secureWipeAndDelete(legacySwKeyFile)
        } finally {
            Arrays.fill(swBytes, 0.toByte())
            unwrappedMaster?.let { Arrays.fill(it, 0.toByte()) }
        }
    }

    private fun wrapAndVerifyMasterKey(rawMaster: ByteArray, kek: SecretKey) {
        val encCipher = Cipher.getInstance("AES/GCM/NoPadding")
        // Android KeyStore enforces randomized encryption; caller-provided IVs are rejected.
        encCipher.init(Cipher.ENCRYPT_MODE, kek)
        val iv = encCipher.iv ?: error("Cipher IV cannot be null")
        val encryptedKey = encCipher.doFinal(rawMaster)

        val tempFile = File(keyDir, "master.key.enc.tmp")
        FileOutputStream(tempFile).use { out ->
            out.write(iv)
            out.write(encryptedKey)
        }

        // Verify the newly wrapped file decrypts back to the exact master key before replacing
        val verifyBytes = tempFile.readBytes()
        val verifyIv = verifyBytes.copyOfRange(0, GCM_IV_LENGTH)
        val verifyCipherText = verifyBytes.copyOfRange(GCM_IV_LENGTH, verifyBytes.size)
        val decCipher = Cipher.getInstance("AES/GCM/NoPadding")
        decCipher.init(Cipher.DECRYPT_MODE, kek, GCMParameterSpec(GCM_TAG_LENGTH, verifyIv))
        val roundTrip = decCipher.doFinal(verifyCipherText)
        try {
            if (!MessageDigest.isEqual(rawMaster, roundTrip)) {
                tempFile.delete()
                throw VaultKeystoreUnavailableException("Re-wrapped master key verification failed")
            }
        } finally {
            Arrays.fill(roundTrip, 0.toByte())
        }

        if (!tempFile.renameTo(masterKeyEncFile)) {
            tempFile.copyTo(masterKeyEncFile, overwrite = true)
            tempFile.delete()
        }
    }

    private fun ensureMasterKeyInitialized() {
        if (!masterKeyEncFile.exists() || masterKeyEncFile.length() < GCM_IV_LENGTH + 16) {
            val rawMaster = ByteArray(MASTER_KEY_SIZE)
            secureRandom.nextBytes(rawMaster)
            try {
                val kek = acquireKekWithRetry()
                wrapAndVerifyMasterKey(rawMaster, kek)
                lastCryptoError = null
            } finally {
                Arrays.fill(rawMaster, 0.toByte())
            }
        }
    }

    // --- Master Key Unlock & Lock ---

    @Synchronized
    fun unlockWithKeystore(): Boolean {
        if (isUnlocked) return true
        lastCryptoError = null

        return try {
            migrateLegacySwFileIfNeeded()
            ensureMasterKeyInitialized()

            if (!masterKeyEncFile.exists() || masterKeyEncFile.length() < GCM_IV_LENGTH + 16) {
                lastCryptoError = "Vault master key unavailable."
                return false
            }

            val fileBytes = masterKeyEncFile.readBytes()
            if (fileBytes.size < GCM_IV_LENGTH + 16) {
                lastCryptoError = "Vault master key file is corrupted."
                return false
            }
            val iv = fileBytes.copyOfRange(0, GCM_IV_LENGTH)
            val cipherText = fileBytes.copyOfRange(GCM_IV_LENGTH, fileBytes.size)

            val kek = acquireKekWithRetry()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, kek, GCMParameterSpec(GCM_TAG_LENGTH, iv))
            val decryptedMaster = cipher.doFinal(cipherText)
            activeMasterKey = decryptedMaster
            lastCryptoError = null
            true
        } catch (e: Exception) {
            lastCryptoError = e.message ?: "Hardware Keystore failed. Cannot unlock vault."
            GalleryLog.e("VaultCryptoManager", e) { "Keystore unlock failed; refusing software key fallback" }
            false
        }
    }

    @Synchronized
    fun setupBiometricKey(): Boolean {
        val master = activeMasterKey ?: return false
        val bioKek = keyProvider.getOrCreateBiometricKek() ?: return false
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, bioKek)
            val iv = cipher.iv ?: error("Biometric cipher IV cannot be null")
            val encrypted = cipher.doFinal(master)
            val tempFile = File(keyDir, "master.bio.enc.tmp")
            FileOutputStream(tempFile).use { out ->
                out.write(iv)
                out.write(encrypted)
            }
            if (!tempFile.renameTo(biometricMasterKeyEncFile)) {
                tempFile.copyTo(biometricMasterKeyEncFile, overwrite = true)
                tempFile.delete()
            }
            true
        } catch (e: Exception) {
            GalleryLog.e("VaultCryptoManager", e) { "Failed to setup biometric key" }
            false
        }
    }

    fun getBiometricCryptoObject(): BiometricPrompt.CryptoObject? {
        if (!biometricMasterKeyEncFile.exists()) return null
        val bioKek = keyProvider.getOrCreateBiometricKek() ?: return null
        return try {
            val fileBytes = biometricMasterKeyEncFile.readBytes()
            if (fileBytes.size < GCM_IV_LENGTH + 16) return null
            val iv = fileBytes.copyOfRange(0, GCM_IV_LENGTH)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, bioKek, GCMParameterSpec(GCM_TAG_LENGTH, iv))
            BiometricPrompt.CryptoObject(cipher)
        } catch (_: Exception) {
            null
        }
    }

    fun hasBiometricKeyFile(): Boolean =
        biometricMasterKeyEncFile.exists() && biometricMasterKeyEncFile.length() >= GCM_IV_LENGTH + 16

    @Synchronized
    fun unlockWithBiometricCipher(cipher: Cipher): Boolean {
        if (isUnlocked) return true
        if (!hasBiometricKeyFile()) return false
        return try {
            migrateLegacySwFileIfNeeded()
            val fileBytes = biometricMasterKeyEncFile.readBytes()
            if (fileBytes.size < GCM_IV_LENGTH + 16) return false
            val cipherText = fileBytes.copyOfRange(GCM_IV_LENGTH, fileBytes.size)
            val decryptedMaster = cipher.doFinal(cipherText)
            activeMasterKey = decryptedMaster
            lastCryptoError = null
            true
        } catch (e: Exception) {
            lastCryptoError = e.message ?: "Biometric decryption failed."
            false
        }
    }

    @Synchronized
    fun lock() {
        activeMasterKey?.let { Arrays.fill(it, 0.toByte()) }
        activeMasterKey = null
    }

    // --- Streaming Cryptography (Tink AesGcmHkdfStreaming) ---

    private fun getStreamingAead(): AesGcmHkdfStreaming {
        val key = activeMasterKey ?: throw SecurityException("Vault is locked! Authenticate first.")
        return AesGcmHkdfStreaming(
            key,
            "HmacSha256",
            MASTER_KEY_SIZE,
            SEGMENT_SIZE,
            0
        )
    }

    /**
     * Checks if a file contains the VLT1 magic header.
     */
    fun isEncryptedFile(file: File): Boolean {
        if (!file.exists() || file.length() < MAGIC_HEADER.size) return false
        return try {
            FileInputStream(file).use { input ->
                val header = ByteArray(MAGIC_HEADER.size)
                val read = input.read(header)
                read == MAGIC_HEADER.size && Arrays.equals(header, MAGIC_HEADER)
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Creates an encrypting output stream that writes MAGIC_HEADER followed by
     * Tink Streaming AEAD ciphertext.
     */
    fun newEncryptingStream(outputStream: OutputStream): OutputStream {
        outputStream.write(MAGIC_HEADER)
        return getStreamingAead().newEncryptingStream(outputStream, ASSOCIATED_DATA)
    }

    /**
     * Creates a decrypting input stream that consumes and validates MAGIC_HEADER,
     * then streams decrypted plaintext from the Tink ciphertext.
     */
    fun newDecryptingStream(inputStream: InputStream): InputStream {
        val header = ByteArray(MAGIC_HEADER.size)
        var totalRead = 0
        while (totalRead < MAGIC_HEADER.size) {
            val read = inputStream.read(header, totalRead, MAGIC_HEADER.size - totalRead)
            if (read == -1) throw SecurityException("Invalid vault file: unexpected EOF reading header")
            totalRead += read
        }
        if (!Arrays.equals(header, MAGIC_HEADER)) {
            throw SecurityException("Invalid vault file: magic header mismatch")
        }
        return getStreamingAead().newDecryptingStream(inputStream, ASSOCIATED_DATA)
    }

    /**
     * Creates a SeekableByteChannel that decrypts ciphertext on the fly with arbitrary seeking.
     * Crucial for ExoPlayer/Media3 and MediaDataSource without disk buffering.
     */
    fun newSeekableDecryptingChannel(rawChannel: SeekableByteChannel): SeekableByteChannel {
        val headerBuf = ByteBuffer.allocate(MAGIC_HEADER.size)
        rawChannel.position(0)
        while (headerBuf.hasRemaining()) {
            if (rawChannel.read(headerBuf) == -1) {
                throw SecurityException("Invalid vault file: premature EOF in header")
            }
        }
        headerBuf.flip()
        val header = ByteArray(MAGIC_HEADER.size)
        headerBuf.get(header)
        if (!Arrays.equals(header, MAGIC_HEADER)) {
            throw SecurityException("Invalid vault file: magic header mismatch")
        }

        val offsetChannel = object : SeekableByteChannel {
            override fun isOpen(): Boolean = rawChannel.isOpen
            override fun close() = rawChannel.close()

            override fun read(dst: ByteBuffer): Int = rawChannel.read(dst)
            override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException("Read-only")

            override fun position(): Long = rawChannel.position() - MAGIC_HEADER.size
            override fun position(newPosition: Long): SeekableByteChannel {
                rawChannel.position(newPosition + MAGIC_HEADER.size)
                return this
            }

            override fun size(): Long = rawChannel.size() - MAGIC_HEADER.size
            override fun truncate(size: Long): SeekableByteChannel = throw UnsupportedOperationException("Read-only")
        }

        return getStreamingAead().newSeekableDecryptingChannel(offsetChannel, ASSOCIATED_DATA)
    }

    // --- Idempotent Migration of Legacy Plaintext Files ---

    suspend fun migrateLegacyVaultFiles(
        vaultDir: File,
        securityDao: SecurityDao,
        onProgress: ((migrated: Int, total: Int) -> Unit)? = null
    ) = withContext(Dispatchers.IO) {
        if (!isUnlocked) return@withContext
        val files = vaultDir.listFiles { _, name -> name != ".nomedia" && !name.endsWith(".tmp_enc") }
            ?: return@withContext

        val plaintextFiles = files.filter { !isEncryptedFile(it) }
        val total = plaintextFiles.size
        var migrated = 0

        for (plainFile in plaintextFiles) {
            val tmpEncFile = File(vaultDir, "${plainFile.name}.tmp_enc")
            try {
                FileInputStream(plainFile).use { input ->
                    FileOutputStream(tmpEncFile).use { rawOut ->
                        newEncryptingStream(rawOut).use { encOut ->
                            input.copyTo(encOut)
                        }
                    }
                }

                FileInputStream(tmpEncFile).use { rawIn ->
                    newDecryptingStream(rawIn).use { decIn ->
                        val checkBuf = ByteArray(1024)
                        decIn.read(checkBuf)
                    }
                }

                val ext = plainFile.extension
                val base = plainFile.nameWithoutExtension
                val finalEncFile = File(vaultDir, "${base}_enc.$ext")
                if (tmpEncFile.renameTo(finalEncFile)) {
                    val existing = securityDao.getHiddenByVaultPath(plainFile.absolutePath)
                    if (existing != null) {
                        securityDao.deleteHiddenByVaultPath(plainFile.absolutePath)
                        securityDao.insertHiddenMedia(
                            existing.copy(
                                vaultPath = finalEncFile.absolutePath,
                                size = finalEncFile.length()
                            )
                        )
                    }

                    secureWipeAndDelete(plainFile)
                    migrated++
                    onProgress?.invoke(migrated, total)
                } else {
                    tmpEncFile.delete()
                }
            } catch (_: Exception) {
                tmpEncFile.delete()
            }
        }
    }

    private fun secureWipeAndDelete(file: File) {
        try {
            if (file.exists() && file.isFile) {
                val length = file.length()
                if (length > 0) {
                    RandomAccessFile(file, "rws").use { raf ->
                        val zeroBuffer = ByteArray(64 * 1024)
                        var written = 0L
                        while (written < length) {
                            val toWrite = minOf(zeroBuffer.size.toLong(), length - written).toInt()
                            raf.write(zeroBuffer, 0, toWrite)
                            written += toWrite
                        }
                    }
                }
                file.delete()
            }
        } catch (_: Exception) {
            file.delete()
        }
    }
}
