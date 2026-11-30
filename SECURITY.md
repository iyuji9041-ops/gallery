# VaultCore Security Model & Architecture

## 1. Overview
The Gallery application implements **VaultCore**, a local privacy and encryption architecture designed to safeguard hidden media, prevent accidental or unauthorized deletions inside the app, and encrypt vault files at rest using authenticated streaming cryptography.

---

## 2. Cryptographic Architecture

### 2.1 Encryption at Rest (Tink Streaming AEAD)
- **Algorithm**: `AesGcmHkdfStreaming` (Tink Subtle streaming AEAD).
- **Cipher Suite**: AES-256 in Galois/Counter Mode (GCM) with HMAC-SHA256 Key Derivation Function (HKDF).
- **Segment Size**: 64 KB (65,536 bytes) chunks. Each segment is individually authenticated with a 128-bit authentication tag and counter-based nonce, protecting against block-reordering and chunk-swapping attacks.
- **Header**: Each vault file begins with the 4-byte magic identifier `VLT1` followed by the Tink streaming AEAD header (salt, segment metadata).
- **Random Access & Seeking**: Supported via `SeekableByteChannel` decrypters (`EncryptedMedia3DataSource` for ExoPlayer playback and `SeekableVaultMediaDataSource` for lazy video thumbnail extraction) without writing decrypted files to disk.
- **Video Thumbnails**: Video thumbnails are extracted in memory, JPEG-compressed, and stored encrypted as companion `.enc` files (`thumbnailVaultPath`) inside the vault.

### 2.2 Key Hierarchy & Keystore Binding
```
                    +------------------------------------+
                    | Android Keystore (StrongBox / TEE) |
                    +------------------------------------+
                                      |
                       +--------------+--------------+
                       |                             |
                       v                             v
           [gallery_vault_kek]            [gallery_vault_biometric_kek]
        (Hardware AES-256-GCM, no PIN)    (Auth-per-use, StrongBox/TEE)
                       |                             |
                       +--------------+--------------+
                                      |
                                      v
                         [256-bit Vault Master Key]
                             (Random per install)
                                      |
                                      v
                         [AesGcmHkdfStreaming AEAD]
                                      |
                                      v
                    [Encrypted Vault Media & Thumbnails]
```
- **Master Key**: A random 256-bit key generated per installation using `SecureRandom`. It is never hardcoded.
- **No Disk Key Storage**: **No raw key material is ever written to disk.** Software key providers exist strictly in memory for JVM unit tests (`VaultKeyProvider` / `PinMacKeyProvider` abstractions). On devices, Android Keystore is mandatory: if Keystore fails, the app retries once and then surfaces an error while refusing to enable or open the vault. Legacy `.sw` software-key files from older versions are unwrapped, re-wrapped under the Keystore key, verified, and securely wiped from disk.
- **Honest Keystore vs. PIN Relationship**:
  - The vault master key is wrapped by an Android Keystore key (`gallery_vault_kek`) that **does not itself require the PIN** (`setUserAuthenticationRequired` is not bound to the app PIN).
  - When Biometrics are enabled, an additional biometric-wrapped copy (`master.bio.enc`) uses `gallery_vault_biometric_kek` (`setUserAuthenticationRequired(true)`, `AUTH_BIOMETRIC_STRONG`, `setInvalidatedByBiometricEnrollment(true)`).
  - Consequently, the **PIN and biometrics act as an access gate enforced inside the application**. Encryption at rest protects against copying vault files off storage, cloud/local backups, or other non-root apps reading files—**not** against a rooted attacker or memory/Keystore instrumentation while the app runs on a compromised device.
- **Volatile In-Memory Lifecycle**:
  - Decrypted master key bytes live only in memory while the vault is unlocked and are zeroed (`Arrays.fill(bytes, 0)`) on vault lock, background timeout, or tab exit.

### 2.3 Master PIN Protection & Reboot-Resilient Lockout
- **KDF**: `PBKDF2WithHmacSHA256` with **100,000 iterations** and a random 16-byte salt.
- **Hardware Keystore Binding**: The PBKDF2 output is signed with an Android Keystore HMAC-SHA256 key (`gallery_pin_mac_key`). No key bytes are written to disk.
- **Constant-Time Comparison**: Evaluated using `MessageDigest.isEqual`.
- **Exponential Backoff Lockout & Reboot Rules**:
  - Attempts 1–4: Standard retry prompt.
  - Attempt 5: 30-second lockout.
  - Attempt 6: 1-minute lockout.
  - Attempt 7: 5-minute lockout.
  - Attempts 8+: 30-minute (1,800-second) maximum lockout.
  - Lockout state stores `(elapsedRealtime expiry, wall-clock expiry, Settings.Global.BOOT_COUNT, lockout duration in seconds)`.
  - **Same boot session** (`BOOT_COUNT` unchanged): Remaining time is computed from monotonic `SystemClock.elapsedRealtime()`, so changing the device wall clock forward or backward cannot shorten or bypass an active lockout.
  - **After a reboot** (`BOOT_COUNT` changed): Because `elapsedRealtime()` resets to zero on reboot, remaining time is computed from the wall clock and **clamped between 0 and the stored lockout duration (never more than 30 minutes)**.

### 2.4 Vault Secret Search-Bar Code
- Stored exclusively as a salted PBKDF2 cryptographic hash (10,000 iterations) in DataStore.
- Never displayed or retrievable in plaintext.

---

## 3. Data Protection & Leak Prevention

| Threat Vector | Mitigation |
|---|---|
| **Cloud / Local Backups** | `allowBackup="false"`, with explicit `backup_rules.xml` and `data_extraction_rules.xml` excluding all domains (`root`, `file`, `database`, `sharedpref`, `external`). |
| **External File Managers / USB** | Vault files and encrypted thumbnails reside exclusively in internal `context.filesDir/vault` with a `.nomedia` marker. |
| **Plaintext Disk / Cache Leaks** | Images and video thumbnails decode directly in memory via Coil's `EncryptedVaultFetcher`; videos stream via Media3 `EncryptedMedia3DataSource` and extract thumbnails via `MediaDataSource` (`SeekableByteChannel`). No decrypted media or thumbnail is written to disk. |
| **Memory Persistence** | Coil memory cache is cleared and master key bytes are zeroed immediately upon locking. |
| **Screenshots & Recents Previews** | `WindowManager.LayoutParams.FLAG_SECURE` is dynamically applied whenever the vault or a locked item is on-screen, with an optional app-wide toggle. |
| **Background Exposure** | `ProcessLifecycleOwner` observer automatically locks the vault immediately or after configurable timeouts (30s / 1 min) and is cleanly removed in `ViewModel.onCleared()`. |

---

## 4. Threat Model & Boundaries

### 4.1 What IS Protected
1. **Copying Files / Offline File Theft**: Encrypted vault media and encrypted thumbnails cannot be decoded without the device's Android Keystore.
2. **Cloud & Local Backups**: Excluded via manifest and backup/extraction rules.
3. **Other Unprivileged Apps**: Isolated inside app-private internal storage (`context.filesDir/vault`).
4. **Casual Screen Snooping & Recents**: Blocked via `FLAG_SECURE`.
5. **Unauthorized Actions Inside the App**: PIN + biometric access gate and Deletion Lock protect vault access, album/item unlocking, and in-app deletion.

### 4.2 What IS NOT Protected (Out of Scope)
1. **Rooted Device / Runtime Memory & Keystore Instrumentation**: Because `gallery_vault_kek` does not require the PIN at the hardware Keystore level, a `root` attacker or debugger running while the app is executing (or able to invoke the app's Keystore alias on a compromised device) can bypass the in-app PIN/biometric gate or read decrypted memory.
2. **External File Deletion Outside the App**: Deletion Lock only gates deletions initiated inside this gallery app; file managers or MTP transfers can still delete public shared-storage files.
3. **Hardware-Level Key Extraction**: Compromised TEE hardware or unlocked-bootloader attacks against secure enclaves.
