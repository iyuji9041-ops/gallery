package com.photo.gallery.security

import android.graphics.Bitmap
import android.net.Uri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil3.ImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.Options
import coil3.request.SuccessResult
import com.photo.gallery.data.local.AppDatabase
import com.photo.gallery.data.local.model.HiddenMediaEntity
import com.photo.gallery.data.vault.VaultManager
import com.photo.gallery.security.crypto.EncryptedVaultFetcher
import com.photo.gallery.security.crypto.EncryptedVaultKeyer
import com.photo.gallery.security.crypto.VaultCryptoManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class VaultInstrumentedTest {

    @Test
    fun testCoilBuiltInMappersHandleFileAndAndroidUriForEncryptedVault() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val crypto = VaultCryptoManager(context)
        assertTrue("Keystore unlock must succeed on device", crypto.unlockWithKeystore())

        val vaultDir = File(context.filesDir, "vault").apply { mkdirs() }
        val vaultFile = File(vaultDir, "vault_inst_${UUID.randomUUID()}_png.enc")

        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val pngBytes = ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
        bmp.recycle()

        try {
            FileOutputStream(vaultFile).use { rawOut ->
                crypto.newEncryptingStream(rawOut).use { encOut ->
                    encOut.write(pngBytes)
                }
            }

            val imageLoader = ImageLoader.Builder(context)
                .components {
                    add(EncryptedVaultFetcher.Factory(crypto))
                    add(EncryptedVaultKeyer(crypto))
                }
                .build()

            // Verify both java.io.File and android.net.Uri resolve through Coil's built-in mappers
            // into EncryptedVaultFetcher.Factory and decode cleanly.
            val fileRequest = ImageRequest.Builder(context)
                .data(vaultFile)
                .memoryCachePolicy(CachePolicy.DISABLED)
                .diskCachePolicy(CachePolicy.DISABLED)
                .build()
            val fileResult = imageLoader.execute(fileRequest)
            assertTrue("Expected SuccessResult for File, got $fileResult", fileResult is SuccessResult)

            val uriRequest = ImageRequest.Builder(context)
                .data(Uri.fromFile(vaultFile))
                .memoryCachePolicy(CachePolicy.DISABLED)
                .diskCachePolicy(CachePolicy.DISABLED)
                .build()
            val uriResult = imageLoader.execute(uriRequest)
            assertTrue("Expected SuccessResult for android.net.Uri, got $uriResult", uriResult is SuccessResult)

            // Explicitly verify EncryptedVaultFetcher.Factory matches the mapped coil3.Uri
            val mappedFromFile = imageLoader.components.map(vaultFile, Options(context))
            assertTrue(mappedFromFile is coil3.Uri)
            val factory = EncryptedVaultFetcher.Factory(crypto)
            assertTrue(
                "Factory must accept File after Coil mapping",
                factory.create(mappedFromFile as coil3.Uri, Options(context), imageLoader) != null
            )

            val mappedFromUri = imageLoader.components.map(Uri.fromFile(vaultFile), Options(context))
            assertTrue(mappedFromUri is coil3.Uri)
            assertTrue(
                "Factory must accept android.net.Uri after Coil mapping",
                factory.create(mappedFromUri as coil3.Uri, Options(context), imageLoader) != null
            )
        } finally {
            vaultFile.delete()
        }
    }

    @Test
    fun testRestoreDownloadAndWhatsAppFoldersSucceedsWithIdenticalBytes() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dao = db.securityDao()
        val crypto = VaultCryptoManager(context)
        assertTrue(crypto.unlockWithKeystore())
        val vaultManager = VaultManager(context, dao, crypto)

        val bmp = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        val originalBytes = ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
            out.toByteArray()
        }
        bmp.recycle()

        val restoredUris = mutableListOf<Uri>()
        try {
            for (folder in listOf("Download/", "WhatsApp/Media/")) {
                val vaultFile = File(vaultManager.vaultDirectory, "vault_restore_${UUID.randomUUID()}_jpg.enc")
                FileOutputStream(vaultFile).use { rawOut ->
                    crypto.newEncryptingStream(rawOut).use { encOut ->
                        encOut.write(originalBytes)
                    }
                }
                val entity = HiddenMediaEntity(
                    originalPath = "/sdcard/${folder}sample.jpg",
                    vaultPath = vaultFile.absolutePath,
                    displayName = "restore_test_${UUID.randomUUID()}.jpg",
                    mimeType = "image/jpeg",
                    size = originalBytes.size.toLong(),
                    dateAdded = System.currentTimeMillis() / 1000L,
                    isEncrypted = true,
                    relativeFolder = folder
                )
                val insertedId = dao.insertHiddenMedia(entity)
                val result = vaultManager.restoreFromVault(entity.copy(id = insertedId))
                assertTrue("Restore for $folder must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val restoredUri = result.getOrThrow()
                restoredUris.add(restoredUri)

                val restoredBytes = context.contentResolver.openInputStream(restoredUri)?.use { it.readBytes() }
                assertArrayEquals("Restored bytes for $folder must match original", originalBytes, restoredBytes)
            }
        } finally {
            restoredUris.forEach { uri ->
                try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            }
            db.close()
        }
    }
}
