package com.photo.gallery.data.vault

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.result.IntentSenderRequest
import com.photo.gallery.data.local.dao.SecurityDao
import com.photo.gallery.data.local.model.HiddenMediaEntity
import com.photo.gallery.security.crypto.VaultCryptoManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest
import java.util.UUID

sealed class VaultMoveResult {
    data class Success(val entity: HiddenMediaEntity) : VaultMoveResult()
    data class RequiresDeleteConsent(
        val entity: HiddenMediaEntity,
        val intentSenderRequest: IntentSenderRequest
    ) : VaultMoveResult()
    data class CopiedOriginalVisible(
        val entity: HiddenMediaEntity,
        val message: String
    ) : VaultMoveResult()
    data class Error(val message: String) : VaultMoveResult()
}

/**
 * In-memory seekable MediaDataSource backed by Tink Streaming AEAD SeekableByteChannel.
 * Enables MediaMetadataRetriever to extract a video frame directly from an encrypted
 * vault file without ever writing decrypted video or thumbnail bytes to disk.
 */
private class SeekableVaultMediaDataSource(
    vaultFile: File,
    cryptoManager: VaultCryptoManager
) : MediaDataSource() {

    private val rawChannel: FileChannel = FileInputStream(vaultFile).channel
    private val decryptChannel: SeekableByteChannel = if (cryptoManager.isEncryptedFile(vaultFile)) {
        cryptoManager.newSeekableDecryptingChannel(rawChannel)
    } else {
        rawChannel
    }
    private val lock = Any()

    override fun getSize(): Long = synchronized(lock) { decryptChannel.size() }

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size <= 0) return 0
        synchronized(lock) {
            val totalSize = decryptChannel.size()
            if (position >= totalSize) return -1
            decryptChannel.position(position)
            val toRead = minOf(size.toLong(), totalSize - position).toInt()
            val bb = ByteBuffer.wrap(buffer, offset, toRead)
            val read = decryptChannel.read(bb)
            return if (read < 0) -1 else read
        }
    }

    override fun close() {
        synchronized(lock) {
            try {
                decryptChannel.close()
            } catch (_: Exception) {}
            try {
                rawChannel.close()
            } catch (_: Exception) {}
        }
    }
}

/**
 * Manages the Encrypted Hidden Vault storage.
 * - Files (and video thumbnails) are encrypted at rest with Tink Streaming AEAD (AesGcmHkdfStreaming).
 * - Isolated strictly in context.filesDir ("vault") with a .nomedia marker.
 * - Decryption occurs strictly in streams/memory; no plaintext files on disk.
 * - Verifies checksums and handles Scoped Storage deletion consent properly.
 */
class VaultManager(
    private val context: Context,
    private val securityDao: SecurityDao,
    val cryptoManager: VaultCryptoManager
) {
    private val thumbnailMutex = Mutex()

    val vaultDirectory: File
        get() {
            val dir = File(context.filesDir, "vault")
            ensureNoMedia(dir)
            return dir
        }

    companion object {
        private const val THUMB_PREFIX = "thumb_"
        private const val THUMB_MAX_DIM = 512
        private const val THUMB_JPEG_QUALITY = 82

        fun ensureNoMedia(dir: File): Boolean {
            if (!dir.exists()) {
                dir.mkdirs()
            }
            val noMedia = File(dir, ".nomedia")
            if (!noMedia.exists()) {
                try {
                    return noMedia.createNewFile()
                } catch (_: Exception) {
                    return false
                }
            }
            return true
        }

        /**
         * MediaStore only accepts certain top-level folders per collection
         * (Images: DCIM, Pictures. Video: DCIM, Movies). Any other folder (Download,
         * WhatsApp, etc.) throws IllegalArgumentException and made restore fail.
         */
        internal fun safeRelativePath(original: String?, isVideo: Boolean): String {
            val fallback = if (isVideo) "Movies/Restored/" else "Pictures/Restored/"
            val clean = original?.trim()?.trimStart('/')?.takeIf { it.isNotBlank() } ?: return fallback
            val root = clean.substringBefore('/')
            val allowed = if (isVideo) setOf("DCIM", "Movies") else setOf("DCIM", "Pictures")
            if (root !in allowed) return fallback
            return if (clean.endsWith("/")) clean else "$clean/"
        }
    }

    /**
     * Move media to the vault:
     * 1. Ensure Keystore unlock succeeds (refuse if hardware Keystore unavailable).
     * 2. For videos, extract & encrypt a thumbnail frame from the original before deletion.
     * 3. Encrypt plaintext into Tink AEAD stream in private vault dir & verify SHA-256 checksum.
     * 4. Insert row into database, failing on duplicate conflict (-1L).
     * 5. Request deletion of original via MediaStore.createDeleteRequest if needed.
     */
    suspend fun moveToVault(
        sourceUri: Uri,
        originalPath: String,
        displayName: String,
        mimeType: String,
        size: Long,
        dateAdded: Long,
        dateTaken: Long = 0L,
        relativeFolder: String? = null,
        requestDeleteConsent: Boolean = true
    ): VaultMoveResult = withContext(Dispatchers.IO) {
        var targetFile: File? = null
        var thumbFile: File? = null
        try {
            if (!cryptoManager.isUnlocked && !cryptoManager.unlockWithKeystore()) {
                return@withContext VaultMoveResult.Error(
                    cryptoManager.lastCryptoError ?: "Hardware Keystore unavailable. Cannot encrypt vault files."
                )
            }

            val isVideo = mimeType.startsWith("video", ignoreCase = true)
            val fallbackExt = if (isVideo) "mp4" else "jpg"
            val rawExt = displayName.substringAfterLast(".", fallbackExt)
            val extension = rawExt.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }.take(8).ifEmpty { fallbackExt }
            val secureFileName = "vault_${UUID.randomUUID()}_$extension.enc"
            val file = File(vaultDirectory, secureFileName)
            targetFile = file

            // Extract and encrypt video thumbnail from original before it is deleted
            if (isVideo) {
                thumbFile = extractAndEncryptVideoThumbnailFromUri(sourceUri)
            }

            // Step 1: Stream and calculate source checksum simultaneously
            val sourceDigest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(8192)

            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(file).use { rawOutput ->
                    cryptoManager.newEncryptingStream(rawOutput).use { encOutput ->
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            sourceDigest.update(buffer, 0, read)
                            encOutput.write(buffer, 0, read)
                        }
                    }
                }
            } ?: run {
                thumbFile?.let { secureDeleteFile(it) }
                return@withContext VaultMoveResult.Error("Cannot open source file: $sourceUri")
            }

            val sourceChecksum = sourceDigest.digest()

            // Step 2: Verify encrypted copy (file size + AEAD decryption checksum)
            if (!file.exists() || file.length() == 0L) {
                secureDeleteFile(file)
                thumbFile?.let { secureDeleteFile(it) }
                return@withContext VaultMoveResult.Error("Encrypted vault file was not created properly")
            }

            val verifyDigest = MessageDigest.getInstance("SHA-256")
            try {
                FileInputStream(file).use { rawInput ->
                    cryptoManager.newDecryptingStream(rawInput).use { decInput ->
                        var read: Int
                        while (decInput.read(buffer).also { read = it } != -1) {
                            verifyDigest.update(buffer, 0, read)
                        }
                    }
                }
            } catch (e: Exception) {
                secureDeleteFile(file)
                thumbFile?.let { secureDeleteFile(it) }
                return@withContext VaultMoveResult.Error("Verification failed: corrupted encrypted copy (${e.message})")
            }

            if (!MessageDigest.isEqual(sourceChecksum, verifyDigest.digest())) {
                secureDeleteFile(file)
                thumbFile?.let { secureDeleteFile(it) }
                return@withContext VaultMoveResult.Error("Verification failed: checksum mismatch between source and vault copy")
            }

            // Step 3: Insert single row into database
            val effectiveDateTaken = if (dateTaken > 0) dateTaken else dateAdded * 1000L
            val entity = HiddenMediaEntity(
                originalPath = originalPath,
                vaultPath = file.absolutePath,
                displayName = displayName,
                mimeType = mimeType,
                size = if (size > 0) size else file.length(),
                dateAdded = dateAdded,
                dateHidden = System.currentTimeMillis(),
                isEncrypted = true,
                relativeFolder = relativeFolder,
                dateTaken = effectiveDateTaken,
                thumbnailVaultPath = thumbFile?.absolutePath
            )

            val insertedId = securityDao.insertHiddenMedia(entity)
            if (insertedId == -1L) {
                secureDeleteFile(file)
                thumbFile?.let { secureDeleteFile(it) }
                return@withContext VaultMoveResult.Error("Duplicate row error: item already exists in vault")
            }

            val finalEntity = entity.copy(id = insertedId)

            // Step 4: Delete original safely
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val rows = context.contentResolver.delete(sourceUri, null, null)
                    if (rows > 0) {
                        return@withContext VaultMoveResult.Success(finalEntity)
                    }
                } catch (_: SecurityException) {
                    // Fall through to request consent
                } catch (e: Exception) {
                    return@withContext VaultMoveResult.CopiedOriginalVisible(
                        finalEntity,
                        "Copied to vault, but original deletion failed: ${e.localizedMessage}"
                    )
                }

                if (!requestDeleteConsent) {
                    return@withContext VaultMoveResult.CopiedOriginalVisible(
                        finalEntity,
                        "Encrypted in vault; awaiting bulk delete confirmation."
                    )
                }

                try {
                    val pendingIntent = MediaStore.createDeleteRequest(
                        context.contentResolver,
                        listOf(sourceUri)
                    )
                    val request = IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                    return@withContext VaultMoveResult.RequiresDeleteConsent(finalEntity, request)
                } catch (e: Exception) {
                    return@withContext VaultMoveResult.CopiedOriginalVisible(
                        finalEntity,
                        "Copied to vault, original still visible: ${e.localizedMessage}"
                    )
                }
            } else {
                try {
                    val rows = context.contentResolver.delete(sourceUri, null, null)
                    if (rows > 0) {
                        return@withContext VaultMoveResult.Success(finalEntity)
                    }
                } catch (_: SecurityException) {}

                if (originalPath.isNotEmpty()) {
                    val origFile = File(originalPath)
                    if (origFile.exists() && origFile.delete()) {
                        return@withContext VaultMoveResult.Success(finalEntity)
                    }
                }

                return@withContext VaultMoveResult.CopiedOriginalVisible(
                    finalEntity,
                    "Copied to vault, but original file is still visible in gallery"
                )
            }
        } catch (e: Exception) {
            targetFile?.let { secureDeleteFile(it) }
            thumbFile?.let { secureDeleteFile(it) }
            VaultMoveResult.Error(e.localizedMessage ?: "Failed to move file to vault")
        }
    }

    /**
     * Lazily generates and caches an encrypted thumbnail for an existing vault video
     * using an in-memory seekable MediaDataSource (never writes plaintext video or thumbnail to disk).
     */
    suspend fun ensureVideoThumbnail(hiddenItem: HiddenMediaEntity): String? = withContext(Dispatchers.IO) {
        if (!hiddenItem.mimeType.startsWith("video", ignoreCase = true)) return@withContext null
        if (!cryptoManager.isUnlocked) return@withContext null

        val existingPath = hiddenItem.thumbnailVaultPath
        if (!existingPath.isNullOrBlank() && File(existingPath).exists()) {
            return@withContext existingPath
        }

        thumbnailMutex.withLock {
            val latest = securityDao.getHiddenById(hiddenItem.id) ?: hiddenItem
            val currentPath = latest.thumbnailVaultPath
            if (!currentPath.isNullOrBlank() && File(currentPath).exists()) {
                return@withLock currentPath
            }

            val vaultFile = File(latest.vaultPath)
            if (!vaultFile.exists()) return@withLock null

            val thumbFile = extractAndEncryptVideoThumbnailFromVaultFile(vaultFile) ?: return@withLock null
            securityDao.updateThumbnailPath(latest.id, thumbFile.absolutePath)
            thumbFile.absolutePath
        }
    }

    private fun extractAndEncryptVideoThumbnailFromUri(sourceUri: Uri): File? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, sourceUri)
            extractFrameAndEncrypt(retriever)
        } catch (_: Exception) {
            null
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    private fun extractAndEncryptVideoThumbnailFromVaultFile(vaultFile: File): File? {
        val retriever = MediaMetadataRetriever()
        val dataSource = SeekableVaultMediaDataSource(vaultFile, cryptoManager)
        return try {
            retriever.setDataSource(dataSource)
            extractFrameAndEncrypt(retriever)
        } catch (_: Exception) {
            null
        } finally {
            try { retriever.release() } catch (_: Exception) {}
            try { dataSource.close() } catch (_: Exception) {}
        }
    }

    private fun extractFrameAndEncrypt(retriever: MediaMetadataRetriever): File? {
        val bitmap: Bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(
                -1L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                THUMB_MAX_DIM,
                THUMB_MAX_DIM
            )
        } else {
            retriever.getFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { raw ->
                scaleBitmapDown(raw, THUMB_MAX_DIM)
            }
        } ?: return null

        val jpegBytes = try {
            ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, THUMB_JPEG_QUALITY, out)
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }

        if (jpegBytes.isEmpty()) return null

        val thumbFile = File(vaultDirectory, "${THUMB_PREFIX}${UUID.randomUUID()}_jpg.enc")
        return try {
            FileOutputStream(thumbFile).use { rawOut ->
                cryptoManager.newEncryptingStream(rawOut).use { encOut ->
                    encOut.write(jpegBytes)
                }
            }
            thumbFile
        } catch (_: Exception) {
            secureDeleteFile(thumbFile)
            null
        }
    }

    private fun scaleBitmapDown(source: Bitmap, maxDim: Int): Bitmap {
        val w = source.width
        val h = source.height
        if (w <= maxDim && h <= maxDim) return source
        val ratio = minOf(maxDim.toFloat() / w.toFloat(), maxDim.toFloat() / h.toFloat())
        val targetW = maxOf(1, (w * ratio).toInt())
        val targetH = maxOf(1, (h * ratio).toInt())
        val scaled = Bitmap.createScaledBitmap(source, targetW, targetH, true)
        if (scaled !== source) source.recycle()
        return scaled
    }

    /**
     * Restore media from Hidden Vault:
     * - Selects collection from MIME type (Images or Video).
     * - Restores to original relative path or safe fallback.
     * - Deletes vault copy AND encrypted thumbnail only after restored file is verified.
     */
    suspend fun restoreFromVault(hiddenItem: HiddenMediaEntity): Result<Uri> = withContext(Dispatchers.IO) {
        var createdUri: Uri? = null
        try {
            val vaultFile = File(hiddenItem.vaultPath)
            if (!vaultFile.exists()) {
                return@withContext Result.failure(IOException("Vault file does not exist: ${hiddenItem.vaultPath}"))
            }

            if (!cryptoManager.isUnlocked && !cryptoManager.unlockWithKeystore()) {
                return@withContext Result.failure(
                    SecurityException(cryptoManager.lastCryptoError ?: "Hardware Keystore unavailable. Cannot decrypt vault file.")
                )
            }

            val isVideo = hiddenItem.mimeType.startsWith("video", ignoreCase = true)
            val collectionUri = if (isVideo) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                }
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                }
            }

            val dateAddedSec = if (hiddenItem.dateAdded > 10_000_000_000L) hiddenItem.dateAdded / 1000 else hiddenItem.dateAdded
            val dateTakenMs = if (hiddenItem.dateTaken > 0) hiddenItem.dateTaken else dateAddedSec * 1000L

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, hiddenItem.displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, hiddenItem.mimeType)
                put(MediaStore.MediaColumns.DATE_ADDED, dateAddedSec)
                put(MediaStore.MediaColumns.DATE_MODIFIED, dateAddedSec)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.MediaColumns.DATE_TAKEN, dateTakenMs)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, safeRelativePath(hiddenItem.relativeFolder, isVideo))
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            }

            val targetUri = try {
                context.contentResolver.insert(collectionUri, values)
            } catch (_: IllegalArgumentException) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.put(MediaStore.MediaColumns.RELATIVE_PATH, safeRelativePath(null, isVideo))
                }
                context.contentResolver.insert(collectionUri, values)
            } ?: return@withContext Result.failure(IOException("Failed to create MediaStore entry"))
            createdUri = targetUri

            try {
                context.contentResolver.openOutputStream(targetUri)?.use { rawOutput ->
                    if (cryptoManager.isEncryptedFile(vaultFile)) {
                        FileInputStream(vaultFile).use { rawInput ->
                            cryptoManager.newDecryptingStream(rawInput).use { decInput ->
                                decInput.copyTo(rawOutput)
                            }
                        }
                    } else {
                        FileInputStream(vaultFile).use { rawInput ->
                            rawInput.copyTo(rawOutput)
                        }
                    }
                    rawOutput.flush()
                } ?: throw IOException("Cannot open MediaStore output stream")
            } catch (writeErr: Exception) {
                try {
                    context.contentResolver.delete(targetUri, null, null)
                } catch (_: Exception) {}
                createdUri = null
                return@withContext Result.failure(writeErr)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                context.contentResolver.update(targetUri, values, null, null)
            }

            val verifyLength = try {
                context.contentResolver.openFileDescriptor(targetUri, "r")?.use { it.statSize } ?: -1L
            } catch (_: Exception) {
                -1L
            }

            if (verifyLength == 0L && hiddenItem.size > 0) {
                try {
                    context.contentResolver.delete(targetUri, null, null)
                } catch (_: Exception) {}
                return@withContext Result.failure(IOException("Verification failed: restored file appears empty"))
            }

            // Delete vault copy and companion thumbnail ONLY after verified
            secureDeleteFile(vaultFile)
            hiddenItem.thumbnailVaultPath?.let { secureDeleteFile(File(it)) }
            securityDao.deleteHiddenMediaById(hiddenItem.id)

            Result.success(targetUri)
        } catch (e: Exception) {
            createdUri?.let { uri ->
                try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            }
            Result.failure(e)
        }
    }

    suspend fun deletePermanentlyFromVault(hiddenItem: HiddenMediaEntity): Boolean = withContext(Dispatchers.IO) {
        try {
            val vaultFile = File(hiddenItem.vaultPath)
            if (vaultFile.exists()) {
                secureDeleteFile(vaultFile)
            }
            hiddenItem.thumbnailVaultPath?.let { thumbPath ->
                val thumbFile = File(thumbPath)
                if (thumbFile.exists()) {
                    secureDeleteFile(thumbFile)
                }
            }
            securityDao.deleteHiddenMediaById(hiddenItem.id)
            true
        } catch (_: Exception) {
            false
        }
    }

    suspend fun reconcileVault(): Unit = withContext(Dispatchers.IO) {
        try {
            val dir = vaultDirectory
            val filesOnDisk = dir.listFiles { _, name -> name != ".nomedia" && !name.endsWith(".tmp_enc") }
                ?: emptyArray()
            val filesOnDiskMap = filesOnDisk.associateBy { it.absolutePath }

            val dbItems = securityDao.getAllHiddenList()
            val dbItemsMap = dbItems.associateBy { it.vaultPath }
            val knownThumbPaths = mutableSetOf<String>()

            // 1. Remove DB rows whose physical file no longer exists, and clean up orphaned thumbnails
            for (item in dbItems) {
                if (!filesOnDiskMap.containsKey(item.vaultPath)) {
                    item.thumbnailVaultPath?.let { thumbPath ->
                        secureDeleteFile(File(thumbPath))
                    }
                    securityDao.deleteHiddenMediaById(item.id)
                } else {
                    val thumbPath = item.thumbnailVaultPath
                    if (!thumbPath.isNullOrBlank()) {
                        if (filesOnDiskMap.containsKey(thumbPath)) {
                            knownThumbPaths.add(thumbPath)
                        } else {
                            securityDao.updateThumbnailPath(item.id, null)
                        }
                    }
                }
            }

            // 2. Add DB rows for unindexed media files on disk, skipping companion thumbnail files
            for (file in filesOnDisk) {
                val path = file.absolutePath
                val name = file.name
                if (name.startsWith(THUMB_PREFIX)) {
                    if (path !in knownThumbPaths) {
                        secureDeleteFile(file)
                    }
                    continue
                }
                if (!dbItemsMap.containsKey(path)) {
                    val lowerName = name.lowercase()
                    val isVideo = listOf("video", "_mp4.", "_m4v.", "_mkv.", "_webm.", "_3gp.", "_mov.", "_avi.", ".mp4", ".m4v", ".mkv", ".webm", ".3gp", ".mov", ".avi")
                        .any { lowerName.contains(it) }
                    val mime = when {
                        lowerName.contains("_webm.") || lowerName.endsWith(".webm") -> "video/webm"
                        lowerName.contains("_mkv.") || lowerName.endsWith(".mkv") -> "video/x-matroska"
                        lowerName.contains("_mov.") || lowerName.endsWith(".mov") -> "video/quicktime"
                        lowerName.contains("_3gp.") || lowerName.endsWith(".3gp") -> "video/3gpp"
                        isVideo -> "video/mp4"
                        lowerName.contains("_png.") || lowerName.endsWith(".png") -> "image/png"
                        lowerName.contains("_webp.") || lowerName.endsWith(".webp") -> "image/webp"
                        lowerName.contains("_gif.") || lowerName.endsWith(".gif") -> "image/gif"
                        lowerName.contains("_heic.") || lowerName.contains("_heif.") -> "image/heic"
                        else -> "image/jpeg"
                    }
                    val isEnc = cryptoManager.isEncryptedFile(file)
                    val entity = HiddenMediaEntity(
                        originalPath = "",
                        vaultPath = path,
                        displayName = name,
                        mimeType = mime,
                        size = file.length(),
                        dateAdded = file.lastModified() / 1000L,
                        dateHidden = file.lastModified(),
                        isEncrypted = isEnc,
                        relativeFolder = null,
                        dateTaken = file.lastModified()
                    )
                    securityDao.insertHiddenMedia(entity)
                }
            }
        } catch (_: Exception) {
            // Ignore background reconciliation errors
        }
    }

    /**
     * Securely overwrite file data before unlinking to prevent flash memory forensic recovery.
     */
    fun secureDeleteFile(file: File): Boolean {
        if (!file.exists()) return true
        return try {
            val length = file.length()
            if (length > 0) {
                RandomAccessFile(file, "rws").use { raf ->
                    val zeroBuf = ByteArray(4096)
                    var written = 0L
                    while (written < length) {
                        val toWrite = minOf(zeroBuf.size.toLong(), length - written).toInt()
                        raf.write(zeroBuf, 0, toWrite)
                        written += toWrite
                    }
                }
            }
            file.delete()
        } catch (_: Exception) {
            file.delete()
        }
    }
}
