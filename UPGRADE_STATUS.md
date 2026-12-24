# Vault V2 — Premium UI and Media Controls Update

## Added in this revision
- Fingerprint setting in Settings with biometric availability checks and clear PIN fallback guidance. Existing BiometricPrompt unlock path is retained.
- Photo viewer supports pinch zoom, pan, and reset zoom; image decoding remains downsampled for large images.
- Video viewer adds 0.5x, 1x, 1.25x, 1.5x, and 2x playback speed controls on supported Android versions.
- Video sizing controls: Fit, Fill/crop, Stretch, and immersive Full screen toggle.
- Trash remains accessible from bottom navigation with restore, per-item permanent deletion, and empty-trash confirmation.

## Export and encryption
- Original per-item Android Save As (`CreateDocument`) export is preserved. It decrypts the selected encrypted item directly into the chosen output stream.
- No ZIP export flow was added.
- PIN hashing, AES-CBC media format, Android Keystore wrapping, encrypted thumbnails, and intruder selfie capture were not intentionally changed.
- Existing encrypted files are not rewritten or migrated.

## Verification status
- Source-level export flow retained.
- Gradle build and on-device testing still required. In particular, verify video resizing on multiple aspect ratios and playback speed on the target device.
