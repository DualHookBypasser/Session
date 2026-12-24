# Vault V2 upgrade status

## Existing security and compatibility preserved
- Existing applicationId `com.example.vault2` and namespace `com.example.vault`.
- Existing PIN setup/verification and PBKDF2-HMAC-SHA256 hash storage.
- Existing Android Keystore alias `master`, wrapped data-key preferences, and AES-CBC/PKCS5Padding media format.
- Existing encrypted `filesDir/media` and `filesDir/thumbs` storage layout and filenames.
- Existing CameraX front-camera intruder/access logging flow.
- Existing source project structure and debug signing configuration retained.

## Implemented in this upgrade archive
- Dark premium visual refresh: revised palette, typography hierarchy, spacing, rounded surfaces, ripple/press feedback, and fade transitions.
- Redesigned PIN screen with animated PIN indicators; PIN remains the authentication fallback.
- Optional Android BiometricPrompt unlock with graceful unavailable-hardware handling.
- Settings screen for biometric enablement and immediate/30-second/1-minute/5-minute/10-minute auto-lock.
- Media home dashboard with item/photo/video counts, empty state, search, media filters, and sorting.
- Long-press multi-select, selection count, select-all, clear selection, bulk move-to-trash, and ZIP export of selected media.
- Trash screen with restore, permanent delete, and clear-trash confirmation.
- Adaptive launcher icon foreground/background resources.
- ZIP export decrypts streams directly into the selected document; it does not create plaintext intermediate media files in app storage.

## Not yet implemented (do not treat as complete)
- RecyclerView/ListAdapter migration (grid remains GridView/BaseAdapter).
- Full album/folder CRUD and moving media between albums.
- Configurable trash retention period and deleted-item timestamps/details.
- Encrypted, password-protected, integrity-validated backup/restore. Current selected export is a normal ZIP of decrypted media and is **not** a vault backup.
- Pinch-to-zoom, swipe navigation between viewer items, and richer viewer controls.
- Video duration labels and optimized thumbnail caching/loading pipeline.
- Coroutine-based import pipeline with progress and cancellation.
- Comprehensive automated tests and device-level validation.

## Security caveats
- Existing AES-CBC media files are not re-encrypted. AES-CBC does not authenticate ciphertext; a future authenticated format requires explicit versioning, legacy readers, and a verified migration.
- ZIP export produces unencrypted files outside the vault. The UI warns before export.
- No encrypted backup/restore is claimed. Android Keystore-wrapped key material is device/app-install bound; a portable backup needs a separately designed passphrase-wrapped key envelope and integrity validation.
- Preserve the original app installation/data and signing key until the upgraded build is installed and existing media is verified.

## Build status
- No Gradle wrapper or Gradle executable is included/available in this environment; `assembleDebug` could not be run.
- Build using JDK 17 and Gradle 8.9 from the project root: `gradle assembleDebug`.
- APK output, if the build succeeds: `app/build/outputs/apk/debug/app-debug.apk`.
