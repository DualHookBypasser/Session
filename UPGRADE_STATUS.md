# Vault V2 — Premium Interface Revision

## UI work in this revision
- Redesigned PIN entry screen with a premium dark visual system and animated PIN dots.
- Redesigned vault home with a collection summary card, search, filters, sort controls, empty state, and bottom navigation.
- Redesigned activity, settings, trash, and media viewer screens.
- Added reusable typography, surface cards, button ripple feedback, and screen transitions.
- No new runtime dependencies.

## Export behavior
- Preserved the existing per-item Android Storage Access Framework `CreateDocument("*/*")` export flow.
- The media viewer's Export action still opens Android's Save As document picker.
- The encrypted source file is decrypted directly into the selected destination stream.
- No ZIP export code or ZIP export action is included.

## Security and compatibility
- Existing PIN hashing, AES-CBC media format, Android Keystore key wrapping, encrypted thumbnail storage, and intruder-selfie logging were not changed by this UI revision.
- Existing media files are not migrated or rewritten.
- Existing application ID and signing configuration are retained.

## Verification
- Source-level checks confirm the original Save As export callback is retained and ZIP export code is absent.
- A Gradle build and device UI test have not been run in this environment.
