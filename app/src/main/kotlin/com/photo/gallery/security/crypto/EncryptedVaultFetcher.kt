package com.photo.gallery.security.crypto

import coil3.ImageLoader
import coil3.Uri
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.request.Options
import okio.buffer
import okio.source
import java.io.File
import java.io.FileInputStream

/**
 * Coil 3 Fetcher for Encrypted Vault Files:
 * Decrypts files on the fly directly into an in-memory streaming ImageSource.
 * Prevents writing decrypted plaintext files to disk or cache (Problem 1).
 */
class EncryptedVaultFetcher(
    private val file: File,
    private val options: Options,
    private val cryptoManager: VaultCryptoManager
) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        if (!cryptoManager.isUnlocked) {
            // Vault is locked; refuse to decrypt
            return null
        }

        val rawInput = FileInputStream(file)
        val decryptedStream = if (cryptoManager.isEncryptedFile(file)) {
            cryptoManager.newDecryptingStream(rawInput)
        } else {
            rawInput
        }

        val mimeType = mimeFromVaultName(file.name)

        return SourceFetchResult(
            source = ImageSource(
                source = decryptedStream.source().buffer(),
                fileSystem = options.fileSystem
            ),
            mimeType = mimeType,
            dataSource = DataSource.MEMORY
        )
    }

    /**
     * IMPORTANT (Coil 3): a java.io.File or android.net.Uri model is converted to a coil3.Uri
     * (scheme "file") by Coil's built-in mappers BEFORE fetchers are chosen. A Fetcher.Factory<File>
     * is therefore never called and Coil reads the raw ciphertext -> black image.
     * So this factory must match coil3.Uri with the file scheme and a path inside /vault/.
     */
    class Factory(
        private val cryptoManager: VaultCryptoManager,
        private val vaultDir: File? = null
    ) : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
            val file = vaultFileOrNull(data, vaultDir) ?: return null
            if (cryptoManager.isEncryptedFile(file) || file.name.endsWith(".enc")) {
                return EncryptedVaultFetcher(file, options, cryptoManager)
            }
            return null
        }
    }

    companion object {
        /** Returns the vault File for a coil3.Uri, or null if the Uri is not strictly inside the vault directory. */
        internal fun vaultFileOrNull(data: Uri, vaultDir: File? = null): File? {
            if (data.scheme != "file") return null
            val path = data.path ?: return null
            val candidate = File(path)
            return try {
                val canonical = candidate.canonicalPath
                if (vaultDir != null) {
                    val basePrefix = vaultDir.canonicalPath.trimEnd(File.separatorChar) + File.separator
                    if (!canonical.startsWith(basePrefix)) return null
                } else {
                    if (!canonical.contains("${File.separator}vault${File.separator}")) return null
                }
                candidate
            } catch (_: Exception) {
                null
            }
        }

        /** Vault files are named vault_<uuid>_<ext>.enc, so the real type comes from <ext>. */
        internal fun mimeFromVaultName(name: String): String {
            val ext = name.removeSuffix(".enc").substringAfterLast('_').lowercase()
            return when (ext) {
                "png" -> "image/png"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                "heic", "heif" -> "image/heic"
                "mp4", "m4v" -> "video/mp4"
                "mkv" -> "video/x-matroska"
                "webm" -> "video/webm"
                "3gp" -> "video/3gpp"
                "mov" -> "video/quicktime"
                else -> "image/jpeg"
            }
        }
    }
}

/**
 * Custom Keyer for encrypted vault files:
 * Ensures memory cache keys invalidate when the vault locks or file changes.
 */
class EncryptedVaultKeyer(
    private val cryptoManager: VaultCryptoManager,
    private val vaultDir: File? = null
) : Keyer<Uri> {
    override fun key(data: Uri, options: Options): String? {
        val file = EncryptedVaultFetcher.vaultFileOrNull(data, vaultDir) ?: return null
        return if (cryptoManager.isUnlocked) {
            "vault_enc_${file.name}_${file.lastModified()}"
        } else {
            null
        }
    }
}
