# Android APK (Phase 2 — Kotlin + Jetpack Compose)

This directory will host the native Android app implementing the exact same backup specification defined in [`../spec/BACKUP_FORMAT_V1.md`](../spec/BACKUP_FORMAT_V1.md).

## Planned Architecture
- **UI:** Kotlin + Jetpack Compose (Material 3)
- **Permissions:** `MANAGE_EXTERNAL_STORAGE` (direct read/write to `/sdcard/Android/media/com.whatsapp/WhatsApp`) + live write-probe + automatic Staging + ADB fallback
- **Storage Providers:**
  - Google Drive REST API v3 (`drive.file` non-sensitive scope via Credential Manager + `AuthorizationClient`, silent token refresh, resumable uploads)
  - Local File System (Internal / microSD / USB OTG) with free-space pre-check
- **Background Engine:** Room DB job/shard ledger + `ForegroundService` (`foregroundServiceType="dataSync"`) + partial `WakeLock` + `WifiLock`
- **Interoperability:** Backups created by the Termux CLI (`cli/`) are directly restorable by this APK and vice-versa.
