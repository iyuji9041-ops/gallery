package com.photo.gallery.data.local

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Arrays
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "gallery_security_prefs")

enum class AutoLockDelay(val seconds: Int, val displayName: String) {
    IMMEDIATELY(0, "Immediately"),
    SECONDS_30(30, "30 Seconds"),
    MINUTES_1(60, "1 Minute");

    companion object {
        fun fromSeconds(seconds: Int): AutoLockDelay =
            values().find { it.seconds == seconds } ?: IMMEDIATELY
    }
}

sealed class PinVerifyResult {
    object Success : PinVerifyResult()
    data class LockedOut(val secondsRemaining: Int) : PinVerifyResult()
    data class Incorrect(val attemptsRemainingBeforeLockout: Int, val lockoutDurationSeconds: Int = 0) : PinVerifyResult()
}

data class SecuritySettings(
    val hasPinSet: Boolean = false,
    val pinLength: Int = 4,
    val isPinUpgradeAvailable: Boolean = false,
    val biometricsEnabled: Boolean = true,
    val deletionLockEnabled: Boolean = true,
    val hasSecretCodeSet: Boolean = false,
    val hasSeenVaultTutorial: Boolean = false,
    val hasSeenExperimentalNotice: Boolean = false,
    val autoLockDelay: AutoLockDelay = AutoLockDelay.IMMEDIATELY,
    val secureModeAppWide: Boolean = false,
    val isLockedOut: Boolean = false,
    val lockoutSecondsRemaining: Int = 0
)

/**
 * Injectable clock and boot counter so PIN lockout logic is deterministic and unit-testable
 * across reboots and wall-clock manipulation.
 */
interface LockoutClock {
    fun elapsedRealtimeMs(): Long
    fun wallClockMs(): Long
    fun bootCount(): Int
}

class AndroidLockoutClock(private val context: Context) : LockoutClock {
    override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
    override fun wallClockMs(): Long = System.currentTimeMillis()
    override fun bootCount(): Int {
        return try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (_: Throwable) {
            -1
        }
    }
}

data class LockoutSnapshot(
    val untilElapsedMs: Long,
    val untilWallMs: Long,
    val storedBootCount: Int,
    val durationSec: Int
)

object PinLockoutPolicy {
    const val MAX_LOCKOUT_SECONDS = 1800 // 30 minutes

    fun lockoutDurationForFailures(failures: Int): Int {
        return when {
            failures >= 8 -> MAX_LOCKOUT_SECONDS
            failures == 7 -> 300
            failures == 6 -> 60
            failures == 5 -> 30
            else -> 0
        }
    }

    fun createLockout(durationSec: Int, clock: LockoutClock): LockoutSnapshot {
        val clampedDurationSec = durationSec.coerceIn(0, MAX_LOCKOUT_SECONDS)
        val durationMs = clampedDurationSec * 1000L
        return LockoutSnapshot(
            untilElapsedMs = clock.elapsedRealtimeMs() + durationMs,
            untilWallMs = clock.wallClockMs() + durationMs,
            storedBootCount = clock.bootCount(),
            durationSec = clampedDurationSec
        )
    }

    /**
     * Evaluates remaining lockout seconds:
     * - Same boot session (boot count unchanged): uses monotonic elapsedRealtime, so wall-clock
     *   changes cannot shorten or bypass the lockout.
     * - After a reboot (boot count changed): uses wall clock and clamps between 0 and the stored
     *   lockout duration (never more than 30 minutes).
     */
    fun computeRemainingSeconds(snapshot: LockoutSnapshot, clock: LockoutClock): Int {
        if (snapshot.durationSec <= 0) return 0
        val maxDurationMs = snapshot.durationSec.coerceIn(0, MAX_LOCKOUT_SECONDS) * 1000L
        val currentBootCount = clock.bootCount()
        val sameBoot = snapshot.storedBootCount >= 0 &&
            currentBootCount >= 0 &&
            snapshot.storedBootCount == currentBootCount

        val remainingMs = if (sameBoot) {
            (snapshot.untilElapsedMs - clock.elapsedRealtimeMs()).coerceIn(0L, maxDurationMs)
        } else {
            (snapshot.untilWallMs - clock.wallClockMs()).coerceIn(0L, maxDurationMs)
        }
        return if (remainingMs > 0L) ((remainingMs + 999L) / 1000L).toInt() else 0
    }
}

interface PinMacKeyProvider {
    fun getOrCreatePinHmacKey(): SecretKey
}

class AndroidKeystorePinMacKeyProvider : PinMacKeyProvider {
    override fun getOrCreatePinHmacKey(): SecretKey {
        var lastError: Exception? = null
        repeat(2) {
            try {
                val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                if (!keyStore.containsAlias(PIN_HMAC_KEY_ALIAS)) {
                    val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, ANDROID_KEYSTORE)
                    val builder = KeyGenParameterSpec.Builder(
                        PIN_HMAC_KEY_ALIAS,
                        KeyProperties.PURPOSE_SIGN
                    )
                    keyGen.init(builder.build())
                    keyGen.generateKey()
                }
                return (keyStore.getEntry(PIN_HMAC_KEY_ALIAS, null) as KeyStore.SecretKeyEntry).secretKey
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw SecurityException("Android KeyStore PIN HMAC key unavailable", lastError)
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val PIN_HMAC_KEY_ALIAS = "gallery_pin_mac_key"
    }
}

/** In-memory software HMAC key provider strictly for JVM unit tests. Never writes to disk. */
class InMemoryTestPinMacKeyProvider(
    keyBytes: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
) : PinMacKeyProvider {
    private val key: SecretKey = SecretKeySpec(keyBytes.copyOf(), "HmacSHA256")
    override fun getOrCreatePinHmacKey(): SecretKey = key
}

class SecurityPreferences(
    private val context: Context,
    private val clock: LockoutClock = AndroidLockoutClock(context),
    private val pinKeyProvider: PinMacKeyProvider = AndroidKeystorePinMacKeyProvider()
) {

    companion object {
        private const val PBKDF2_ITERATIONS = 100_000
        private const val PBKDF2_KEY_LENGTH = 256
        private const val LOCKOUT_THRESHOLD_1 = 5

        private val KEY_PIN_HASH = stringPreferencesKey("pin_hash")
        private val KEY_PIN_SALT = stringPreferencesKey("pin_salt")
        private val KEY_PIN_KDF_VERSION = intPreferencesKey("pin_kdf_version")
        private val KEY_PIN_LENGTH = intPreferencesKey("pin_length")
        private val KEY_FAILED_PIN_ATTEMPTS = intPreferencesKey("failed_pin_attempts")
        private val KEY_LOCKOUT_UNTIL_ELAPSED_MS = longPreferencesKey("lockout_until_elapsed_ms")
        private val KEY_LOCKOUT_UNTIL_WALL_MS = longPreferencesKey("lockout_until_wall_ms")
        private val KEY_LOCKOUT_BOOT_COUNT = intPreferencesKey("lockout_boot_count")
        private val KEY_LOCKOUT_DURATION_SEC = intPreferencesKey("lockout_duration_sec")

        private val KEY_BIOMETRICS_ENABLED = booleanPreferencesKey("biometrics_enabled")
        private val KEY_DELETION_LOCK_ENABLED = booleanPreferencesKey("deletion_lock_enabled")
        private val KEY_SECURE_MODE_APP_WIDE = booleanPreferencesKey("secure_mode_app_wide")
        private val KEY_AUTO_LOCK_DELAY_SECONDS = intPreferencesKey("auto_lock_delay_seconds")

        private val KEY_VAULT_CODE_HASH = stringPreferencesKey("vault_code_hash")
        private val KEY_VAULT_CODE_SALT = stringPreferencesKey("vault_code_salt")
        private val KEY_VAULT_CODE_VERSION = intPreferencesKey("vault_code_version")
        private val KEY_HAS_SEEN_VAULT_TUTORIAL = booleanPreferencesKey("has_seen_vault_tutorial")
        private val KEY_HAS_SEEN_EXPERIMENTAL_NOTICE = booleanPreferencesKey("has_seen_experimental_notice")
    }

    private val secureRandom = SecureRandom()
    private val verifyPinMutex = Mutex()

    private fun readLockoutSnapshot(prefs: Preferences): LockoutSnapshot {
        return LockoutSnapshot(
            untilElapsedMs = prefs[KEY_LOCKOUT_UNTIL_ELAPSED_MS] ?: 0L,
            untilWallMs = prefs[KEY_LOCKOUT_UNTIL_WALL_MS] ?: 0L,
            storedBootCount = prefs[KEY_LOCKOUT_BOOT_COUNT] ?: -1,
            durationSec = prefs[KEY_LOCKOUT_DURATION_SEC] ?: 0
        )
    }

    val securitySettings: Flow<SecuritySettings> = context.dataStore.data.map { prefs ->
        val hash = prefs[KEY_PIN_HASH]
        val pinLen = prefs[KEY_PIN_LENGTH] ?: 4
        val codeHash = prefs[KEY_VAULT_CODE_HASH]
        val secondsRemaining = PinLockoutPolicy.computeRemainingSeconds(readLockoutSnapshot(prefs), clock)
        val isLockedOut = secondsRemaining > 0
        val delaySec = prefs[KEY_AUTO_LOCK_DELAY_SECONDS] ?: AutoLockDelay.IMMEDIATELY.seconds

        SecuritySettings(
            hasPinSet = !hash.isNullOrEmpty(),
            pinLength = pinLen,
            isPinUpgradeAvailable = !hash.isNullOrEmpty() && pinLen < 6,
            biometricsEnabled = prefs[KEY_BIOMETRICS_ENABLED] ?: true,
            deletionLockEnabled = prefs[KEY_DELETION_LOCK_ENABLED] ?: true,
            hasSecretCodeSet = !codeHash.isNullOrEmpty(),
            hasSeenVaultTutorial = prefs[KEY_HAS_SEEN_VAULT_TUTORIAL] ?: false,
            hasSeenExperimentalNotice = prefs[KEY_HAS_SEEN_EXPERIMENTAL_NOTICE] ?: false,
            autoLockDelay = AutoLockDelay.fromSeconds(delaySec),
            secureModeAppWide = prefs[KEY_SECURE_MODE_APP_WIDE] ?: false,
            isLockedOut = isLockedOut,
            lockoutSecondsRemaining = secondsRemaining
        )
    }

    // --- Hardware Keystore Binding for PIN & Secret Code ---

    private fun deriveKeystoreBoundToken(secret: String, salt: ByteArray, iterations: Int = PBKDF2_ITERATIONS): ByteArray {
        val chars = secret.toCharArray()
        val spec = PBEKeySpec(chars, salt, iterations, PBKDF2_KEY_LENGTH)
        var pbkdf2Derived: ByteArray? = null
        return try {
            val skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            pbkdf2Derived = skf.generateSecret(spec).encoded

            val hmacKey = pinKeyProvider.getOrCreatePinHmacKey()
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(hmacKey)
            mac.doFinal(pbkdf2Derived)
        } finally {
            spec.clearPassword()
            Arrays.fill(chars, '\u0000')
            pbkdf2Derived?.let { Arrays.fill(it, 0.toByte()) }
        }
    }

    private fun derivePinToken(pin: String, salt: ByteArray): ByteArray =
        deriveKeystoreBoundToken(pin, salt, PBKDF2_ITERATIONS)

    // --- PIN Management ---

    suspend fun setPin(newPin: String) {
        val salt = ByteArray(16).also { secureRandom.nextBytes(it) }
        val derived = derivePinToken(newPin, salt)
        val saltHex = salt.joinToString("") { "%02x".format(it) }
        val tokenHex = derived.joinToString("") { "%02x".format(it) }
        Arrays.fill(derived, 0.toByte())

        context.dataStore.edit { prefs ->
            prefs[KEY_PIN_HASH] = tokenHex
            prefs[KEY_PIN_SALT] = saltHex
            prefs[KEY_PIN_KDF_VERSION] = 2 // version 2: PBKDF2 100k + Keystore HMAC
            prefs[KEY_PIN_LENGTH] = newPin.length
            prefs[KEY_FAILED_PIN_ATTEMPTS] = 0
            prefs[KEY_LOCKOUT_UNTIL_ELAPSED_MS] = 0L
            prefs[KEY_LOCKOUT_UNTIL_WALL_MS] = 0L
            prefs[KEY_LOCKOUT_BOOT_COUNT] = -1
            prefs[KEY_LOCKOUT_DURATION_SEC] = 0
        }
    }

    /**
     * Verifies PIN with constant-time comparison, slow KDF, Keystore binding,
     * mutex serialization (prevents concurrent lockout race), and reboot-resilient lockout.
     */
    suspend fun verifyPin(pin: String): PinVerifyResult = verifyPinMutex.withLock {
        val prefs = context.dataStore.data.first()
        val storedHash = prefs[KEY_PIN_HASH]
        val storedSaltHex = prefs[KEY_PIN_SALT]
        if (storedHash.isNullOrEmpty() || storedSaltHex.isNullOrEmpty()) {
            return@withLock PinVerifyResult.Incorrect(0)
        }

        val remainingSec = PinLockoutPolicy.computeRemainingSeconds(readLockoutSnapshot(prefs), clock)
        if (remainingSec > 0) {
            return@withLock PinVerifyResult.LockedOut(remainingSec)
        }

        val version = prefs[KEY_PIN_KDF_VERSION] ?: 1
        val isValid: Boolean

        if (version == 1) {
            val legacyHash = hashLegacySha256(pin, storedSaltHex)
            isValid = MessageDigest.isEqual(legacyHash.toByteArray(), storedHash.toByteArray())
            if (isValid) {
                setPin(pin)
                return@withLock PinVerifyResult.Success
            }
        } else {
            val saltBytes = hexToBytes(storedSaltHex)
            val computedToken = derivePinToken(pin, saltBytes)
            val storedTokenBytes = hexToBytes(storedHash)
            isValid = try {
                MessageDigest.isEqual(computedToken, storedTokenBytes)
            } finally {
                Arrays.fill(computedToken, 0.toByte())
            }
        }

        if (isValid) {
            context.dataStore.edit { editPrefs ->
                editPrefs[KEY_FAILED_PIN_ATTEMPTS] = 0
                editPrefs[KEY_LOCKOUT_UNTIL_ELAPSED_MS] = 0L
                editPrefs[KEY_LOCKOUT_UNTIL_WALL_MS] = 0L
                editPrefs[KEY_LOCKOUT_BOOT_COUNT] = -1
                editPrefs[KEY_LOCKOUT_DURATION_SEC] = 0
            }
            return@withLock PinVerifyResult.Success
        } else {
            val currentFailures = (prefs[KEY_FAILED_PIN_ATTEMPTS] ?: 0) + 1
            val lockoutSec = PinLockoutPolicy.lockoutDurationForFailures(currentFailures)
            val snapshot = if (lockoutSec > 0) PinLockoutPolicy.createLockout(lockoutSec, clock) else null

            context.dataStore.edit { editPrefs ->
                editPrefs[KEY_FAILED_PIN_ATTEMPTS] = currentFailures
                if (snapshot != null) {
                    editPrefs[KEY_LOCKOUT_UNTIL_ELAPSED_MS] = snapshot.untilElapsedMs
                    editPrefs[KEY_LOCKOUT_UNTIL_WALL_MS] = snapshot.untilWallMs
                    editPrefs[KEY_LOCKOUT_BOOT_COUNT] = snapshot.storedBootCount
                    editPrefs[KEY_LOCKOUT_DURATION_SEC] = snapshot.durationSec
                } else {
                    editPrefs[KEY_LOCKOUT_UNTIL_ELAPSED_MS] = 0L
                    editPrefs[KEY_LOCKOUT_UNTIL_WALL_MS] = 0L
                    editPrefs[KEY_LOCKOUT_BOOT_COUNT] = -1
                    editPrefs[KEY_LOCKOUT_DURATION_SEC] = 0
                }
            }

            val attemptsLeft = maxOf(0, LOCKOUT_THRESHOLD_1 - currentFailures)
            return@withLock if (lockoutSec > 0) {
                PinVerifyResult.LockedOut(lockoutSec)
            } else {
                PinVerifyResult.Incorrect(attemptsLeft)
            }
        }
    }

    // --- Secret Code Management (Problem 9) ---

    suspend fun setVaultSecretCode(code: String) {
        val trimmed = code.trim()
        val salt = ByteArray(16).also { secureRandom.nextBytes(it) }
        val derived = deriveKeystoreBoundToken(trimmed, salt, PBKDF2_ITERATIONS)
        val saltHex = salt.joinToString("") { "%02x".format(it) }
        val tokenHex = derived.joinToString("") { "%02x".format(it) }
        Arrays.fill(derived, 0.toByte())

        context.dataStore.edit { prefs ->
            prefs[KEY_VAULT_CODE_HASH] = tokenHex
            prefs[KEY_VAULT_CODE_SALT] = saltHex
            prefs[KEY_VAULT_CODE_VERSION] = 2 // PBKDF2 100k + Keystore HMAC
            prefs[KEY_HAS_SEEN_VAULT_TUTORIAL] = true
        }
    }

    suspend fun verifyVaultSecretCode(input: String): Boolean {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return false
        val prefs = context.dataStore.data.first()
        val storedHash = prefs[KEY_VAULT_CODE_HASH] ?: return false
        val storedSaltHex = prefs[KEY_VAULT_CODE_SALT] ?: return false
        val version = prefs[KEY_VAULT_CODE_VERSION] ?: 1
        val salt = hexToBytes(storedSaltHex)

        return if (version == 1) {
            val computedLegacy = hashLegacySecretCode(trimmed, salt)
            val matches = MessageDigest.isEqual(computedLegacy.toByteArray(), storedHash.toByteArray())
            if (matches) {
                setVaultSecretCode(trimmed)
            }
            matches
        } else {
            val computedToken = deriveKeystoreBoundToken(trimmed, salt, PBKDF2_ITERATIONS)
            val storedToken = hexToBytes(storedHash)
            try {
                MessageDigest.isEqual(computedToken, storedToken)
            } finally {
                Arrays.fill(computedToken, 0.toByte())
            }
        }
    }

    private fun hashLegacySecretCode(code: String, salt: ByteArray): String {
        val chars = code.toCharArray()
        val spec = PBEKeySpec(chars, salt, 10_000, 256)
        var derived: ByteArray? = null
        return try {
            val skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            derived = skf.generateSecret(spec).encoded
            derived.joinToString("") { "%02x".format(it) }
        } finally {
            spec.clearPassword()
            Arrays.fill(chars, '\u0000')
            derived?.let { Arrays.fill(it, 0.toByte()) }
        }
    }

    suspend fun markVaultTutorialSeen() {
        context.dataStore.edit { prefs ->
            prefs[KEY_HAS_SEEN_VAULT_TUTORIAL] = true
        }
    }

    suspend fun markExperimentalNoticeSeen() {
        context.dataStore.edit { prefs ->
            prefs[KEY_HAS_SEEN_EXPERIMENTAL_NOTICE] = true
        }
    }

    // --- Additional Security Settings ---

    suspend fun setBiometricsEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[KEY_BIOMETRICS_ENABLED] = enabled
        }
    }

    suspend fun setDeletionLockEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[KEY_DELETION_LOCK_ENABLED] = enabled
        }
    }

    suspend fun setSecureModeAppWide(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[KEY_SECURE_MODE_APP_WIDE] = enabled
        }
    }

    suspend fun setAutoLockDelay(delay: AutoLockDelay) {
        context.dataStore.edit { prefs ->
            prefs[KEY_AUTO_LOCK_DELAY_SECONDS] = delay.seconds
        }
    }

    // --- Helpers ---

    private fun hashLegacySha256(pin: String, salt: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val input = "$salt:$pin"
        val digest = md.digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val result = ByteArray(hex.length / 2)
        for (i in result.indices) {
            val index = i * 2
            result[i] = hex.substring(index, index + 2).toInt(16).toByte()
        }
        return result
    }
}
