# Persistent Debug Signing Key

This directory pins the app's debug signing key for cross-account GitHub exports and imports in Google AI Studio.

## Why This Exists

When a project is exported to GitHub and imported into another Google AI Studio account, AI Studio preserves the `applicationId` (`com.aistudio.kothapad.zhntnp`), but it may regenerate the root `debug.keystore.base64` file for the new Google account. If that happens, Android treats the newly built APK as signed by a different developer and blocks in-place updates with a signature conflict ("App not installed").

Pinning the Base64-encoded keystore at `app/signing/persistent-debug.keystore.base64` lets the `syncPersistentKeystore` Gradle task keep the root `debug.keystore` and `debug.keystore.base64` consistent across accounts so the signing certificate never changes.

## Restoring an Older Account's Key

If you need to upgrade over an existing installation created under a previous Google account without uninstalling the app:

1. Copy the contents of the older account's `debug.keystore.base64` file (or the Base64 key line from `SIGNING_KEY_BACKUP.txt`).
2. Paste it into `app/signing/persistent-debug.keystore.base64`, replacing the current contents.
3. Rebuild the debug APK (`./gradlew :app:assembleDebug`). The `syncPersistentKeystore` task will automatically decode and sync `debug.keystore` and root `debug.keystore.base64` before signing.
