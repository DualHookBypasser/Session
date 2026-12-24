# Vault V2 — Audio, Playback Speed and Intruder Log Fix

## Fixes in this revision
- Video playback explicitly uses Android media audio attributes and restores left/right player volume to 100% when prepared.
- Playback speed uses the active VideoView MediaPlayer PlaybackParams, retains natural pitch, reports success/failure, and applies the selected speed when playback is prepared.
- Successful PIN authentication no longer triggers an intruder selfie or creates an `OK` log entry.
- Intruder selfie logging remains enabled for failed PIN attempts and attempts made during an active lockout.
- Existing encrypted media format, PIN hash, Android Keystore wrapping, thumbnail encryption, and original per-item Android Save As export flow are unchanged.

## Important test notes
- Verify device media volume is up and the phone is not routed to a Bluetooth device when testing sound.
- Playback speed requires Android 6.0+ and codec/device support.
- Build and test on-device before replacing the installed vault.
