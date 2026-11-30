package com.photo.gallery.security

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import coil3.toUri
import com.photo.gallery.data.vault.VaultManager
import com.photo.gallery.security.crypto.EncryptedVaultFetcher
import com.photo.gallery.security.crypto.InMemoryTestVaultKeyProvider
import com.photo.gallery.security.crypto.VaultCryptoManager
import com.photo.gallery.ui.screens.computePillBottomPadding
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.SecureRandom

class VaultRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun testPillBottomPaddingAdaptsToGestureNavThreeButtonNavAndFontScale13() {
        val densityScale3 = Density(density = 3f, fontScale = 1.0f)
        val densityFont13 = Density(density = 3f, fontScale = 1.3f)

        // Gesture navigation: ~24dp nav inset, 64dp measured pill surface
        val gesturePadding = computePillBottomPadding(
            measuredPillHeightPx = (64 * 3),
            navBarBottomPx = (24 * 3),
            density = densityScale3
        )
        assertEquals(128.dp, gesturePadding) // 64 + 24 + 28 outer + 12 gap

        // 3-button navigation: ~48dp nav inset, 64dp measured pill surface
        val threeButtonPadding = computePillBottomPadding(
            measuredPillHeightPx = (64 * 3),
            navBarBottomPx = (48 * 3),
            density = densityScale3
        )
        assertEquals(152.dp, threeButtonPadding) // 64 + 48 + 28 outer + 12 gap
        assertTrue(threeButtonPadding > gesturePadding)

        // Font scale 1.3 makes the measured pill taller (e.g. 76dp instead of 64dp)
        val largeFontPadding = computePillBottomPadding(
            measuredPillHeightPx = (76 * 3),
            navBarBottomPx = (48 * 3),
            density = densityFont13
        )
        assertEquals(164.dp, largeFontPadding) // 76 + 48 + 28 outer + 12 gap
        assertTrue(largeFontPadding > threeButtonPadding)
    }

    @Test
    fun testRestoreSafeRelativePathMapsDownloadAndWhatsAppToDefaultRestoredFolder() {
        // Photos in Download/ or WhatsApp/Media/ must map to Pictures/Restored/
        assertEquals("Pictures/Restored/", VaultManager.safeRelativePath("Download/", isVideo = false))
        assertEquals("Pictures/Restored/", VaultManager.safeRelativePath("WhatsApp/Media/", isVideo = false))
        assertEquals("Pictures/Restored/", VaultManager.safeRelativePath("/WhatsApp/Media/WhatsApp Images", isVideo = false))

        // Videos in Download/ or WhatsApp/Media/ must map to Movies/Restored/
        assertEquals("Movies/Restored/", VaultManager.safeRelativePath("Download/", isVideo = true))
        assertEquals("Movies/Restored/", VaultManager.safeRelativePath("WhatsApp/Media/", isVideo = true))

        // Valid MediaStore folders are preserved with trailing slash
        assertEquals("DCIM/Camera/", VaultManager.safeRelativePath("DCIM/Camera", isVideo = false))
        assertEquals("Pictures/Trips/", VaultManager.safeRelativePath("Pictures/Trips/", isVideo = false))
        assertEquals("Movies/Clips/", VaultManager.safeRelativePath("Movies/Clips", isVideo = true))
    }

    @Test
    fun testEncryptedVaultFetcherMatchesFileUriAndMimeType() {
        val rootDir = tempFolder.newFolder("app_files")
        val keyDir = File(rootDir, "vault_keys")
        val vaultDir = File(rootDir, "vault").apply { mkdirs() }
        val vaultPhoto = File(vaultDir, "vault_1234_png.enc").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val nonVaultPhoto = File(rootDir, "public/photo.jpg").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(4, 5, 6))
        }

        val vaultUri = "file://${vaultPhoto.absolutePath}".toUri()
        val nonVaultUri = "file://${nonVaultPhoto.absolutePath}".toUri()
        val contentUri = "content://media/external/images/media/1".toUri()

        assertEquals(vaultPhoto.absolutePath, EncryptedVaultFetcher.vaultFileOrNull(vaultUri)?.absolutePath)
        assertNull(EncryptedVaultFetcher.vaultFileOrNull(nonVaultUri))
        assertNull(EncryptedVaultFetcher.vaultFileOrNull(contentUri))

        assertEquals("image/png", EncryptedVaultFetcher.mimeFromVaultName("vault_abc_png.enc"))
        assertEquals("image/jpeg", EncryptedVaultFetcher.mimeFromVaultName("thumb_abc_jpg.enc"))
        assertEquals("video/mp4", EncryptedVaultFetcher.mimeFromVaultName("vault_abc_mp4.enc"))
    }

    @Test
    fun testHideDisplayAndRestorePhotoProducesIdenticalBytes() {
        val rootDir = tempFolder.newFolder("vault_roundtrip")
        val keyDir = File(rootDir, "vault_keys")
        val vaultDir = File(rootDir, "vault").apply { mkdirs() }
        val crypto = VaultCryptoManager(keyDir, InMemoryTestVaultKeyProvider())
        assertTrue(crypto.unlockWithKeystore())

        val originalPhotoBytes = ByteArray(128 * 1024 + 37).also { SecureRandom().nextBytes(it) }
        val encryptedVaultFile = File(vaultDir, "vault_test_jpg.enc")

        // 1. Hide (encrypt into vault)
        FileOutputStream(encryptedVaultFile).use { rawOut ->
            crypto.newEncryptingStream(rawOut).use { encOut ->
                encOut.write(originalPhotoBytes)
            }
        }
        assertTrue(crypto.isEncryptedFile(encryptedVaultFile))

        // 2. Display (decrypt via streaming path used by EncryptedVaultFetcher)
        val displayedBytes = FileInputStream(encryptedVaultFile).use { rawIn ->
            crypto.newDecryptingStream(rawIn).use { decIn ->
                decIn.readBytes()
            }
        }
        assertArrayEquals("Displayed bytes must match original photo", originalPhotoBytes, displayedBytes)

        // 3. Restore (decrypt to output stream)
        val restoredFile = File(rootDir, "restored.jpg")
        FileInputStream(encryptedVaultFile).use { rawIn ->
            crypto.newDecryptingStream(rawIn).use { decIn ->
                FileOutputStream(restoredFile).use { out ->
                    decIn.copyTo(out)
                }
            }
        }
        assertArrayEquals("Restored photo bytes must be identical to original", originalPhotoBytes, restoredFile.readBytes())
    }
}
