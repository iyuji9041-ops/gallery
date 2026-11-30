package com.photo.gallery.security

import com.photo.gallery.data.local.LockoutClock
import com.photo.gallery.data.local.PinLockoutPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class PinLockoutTest {

    private val random = SecureRandom()

    private class FakeLockoutClock(
        var elapsedMs: Long,
        var wallMs: Long,
        var boot: Int
    ) : LockoutClock {
        override fun elapsedRealtimeMs(): Long = elapsedMs
        override fun wallClockMs(): Long = wallMs
        override fun bootCount(): Int = boot
    }

    private fun derivePinToken(pin: String, salt: ByteArray, hmacKey: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 100_000, 256)
        val skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val pbkdf2Derived = skf.generateSecret(spec).encoded

        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hmacKey, "HmacSHA256"))
        return mac.doFinal(pbkdf2Derived)
    }

    @Test
    fun testPbkdf2TokenDeterminismAndConstantTimeCompare() {
        val pin = "123456"
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val hmacKey = ByteArray(32).also { random.nextBytes(it) }

        val token1 = derivePinToken(pin, salt, hmacKey)
        val token2 = derivePinToken(pin, salt, hmacKey)

        assertTrue("Tokens for identical pin, salt, and key must match", MessageDigest.isEqual(token1, token2))

        val wrongToken = derivePinToken("654321", salt, hmacKey)
        assertFalse("Tokens for different pin must not match", MessageDigest.isEqual(token1, wrongToken))
    }

    @Test
    fun testExponentialBackoffLockoutThresholds() {
        assertEquals(0, PinLockoutPolicy.lockoutDurationForFailures(1))
        assertEquals(0, PinLockoutPolicy.lockoutDurationForFailures(2))
        assertEquals(0, PinLockoutPolicy.lockoutDurationForFailures(3))
        assertEquals(0, PinLockoutPolicy.lockoutDurationForFailures(4))
        assertEquals(30, PinLockoutPolicy.lockoutDurationForFailures(5))
        assertEquals(60, PinLockoutPolicy.lockoutDurationForFailures(6))
        assertEquals(300, PinLockoutPolicy.lockoutDurationForFailures(7))
        assertEquals(1800, PinLockoutPolicy.lockoutDurationForFailures(8))
        assertEquals(1800, PinLockoutPolicy.lockoutDurationForFailures(9))
        assertEquals(1800, PinLockoutPolicy.lockoutDurationForFailures(20))
    }

    @Test
    fun testNormalLockoutSameBoot() {
        val clock = FakeLockoutClock(
            elapsedMs = 100_000L,
            wallMs = 1_700_000_000_000L,
            boot = 10
        )

        val snapshot = PinLockoutPolicy.createLockout(durationSec = 30, clock = clock)
        assertEquals(30, PinLockoutPolicy.computeRemainingSeconds(snapshot, clock))

        clock.elapsedMs += 10_000L
        clock.wallMs += 10_000L
        assertEquals(20, PinLockoutPolicy.computeRemainingSeconds(snapshot, clock))

        clock.elapsedMs += 21_000L
        clock.wallMs += 21_000L
        assertEquals(0, PinLockoutPolicy.computeRemainingSeconds(snapshot, clock))
    }

    @Test
    fun testRebootWithHugeOldUptimeDoesNotProduceMultiDayLockout() {
        val fiveDaysMs = 5L * 24L * 60L * 60L * 1000L
        val clock = FakeLockoutClock(
            elapsedMs = fiveDaysMs,
            wallMs = 1_700_000_000_000L,
            boot = 42
        )

        // 6th failed attempt -> 60s lockout while uptime is 5 days
        val snapshot = PinLockoutPolicy.createLockout(durationSec = 60, clock = clock)

        // Device reboots: elapsedRealtime resets to 3s, boot count increments to 43, 15s wall time elapsed
        clock.boot = 43
        clock.elapsedMs = 3_000L
        clock.wallMs += 15_000L

        val remaining = PinLockoutPolicy.computeRemainingSeconds(snapshot, clock)
        assertEquals(45, remaining)

        // Wait past the remaining 45s
        clock.wallMs += 46_000L
        assertEquals(0, PinLockoutPolicy.computeRemainingSeconds(snapshot, clock))
    }

    @Test
    fun testWallClockMovedBack() {
        val clock = FakeLockoutClock(
            elapsedMs = 500_000L,
            wallMs = 1_700_000_000_000L,
            boot = 7
        )
        val snapshot = PinLockoutPolicy.createLockout(durationSec = 60, clock = clock)

        // Same boot: user sets wall clock back by 2 hours; elapsedRealtime still governs (60s)
        clock.wallMs -= 2L * 60L * 60L * 1000L
        assertEquals(60, PinLockoutPolicy.computeRemainingSeconds(snapshot, clock))

        // After reboot with wall clock moved back: remaining time MUST clamp to stored duration (60s, never > 30m)
        clock.boot = 8
        clock.elapsedMs = 1_000L
        assertEquals(60, PinLockoutPolicy.computeRemainingSeconds(snapshot, clock))
    }

    @Test
    fun testWallClockMovedForwardCannotShortenLockoutInSameBoot() {
        val clock = FakeLockoutClock(
            elapsedMs = 200_000L,
            wallMs = 1_700_000_000_000L,
            boot = 15
        )
        val snapshot = PinLockoutPolicy.createLockout(durationSec = 300, clock = clock)

        // User moves wall clock forward by 1 day without rebooting -> lockout must NOT shorten
        clock.wallMs += 24L * 60L * 60L * 1000L
        clock.elapsedMs += 5_000L
        assertEquals(295, PinLockoutPolicy.computeRemainingSeconds(snapshot, clock))

        // After a real reboot once wall clock is past expiry -> lockout expires cleanly
        clock.boot = 16
        clock.elapsedMs = 2_000L
        assertEquals(0, PinLockoutPolicy.computeRemainingSeconds(snapshot, clock))
    }
}
