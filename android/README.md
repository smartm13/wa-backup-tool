# WA Backup Tool — Native Android App (Kotlin + Jetpack Compose)

Native Android 11–16 implementation of [`../spec/BACKUP_FORMAT_V1.md`](../spec/BACKUP_FORMAT_V1.md). Backups and encrypted config bundles (`.wacfg` / `WABCFG1:`) created by the Termux CLI (`../cli/`) work here and vice versa.

Built for the real-world migration workflow: **install during migration, uninstall afterwards, and reinstall months later to come straight back to life** from `/sdcard/Documents/WABackupTool/`.

---

## Installing (End Users)

1. Download **`wa-backup-tool-vX.Y.Z-android.apk`** from **[GitHub Releases](https://github.com/smartm13/wa-backup-tool/releases/latest)** (not distributed on Play Store because Play restricts `MANAGE_EXTERNAL_STORAGE`).
2. Install on Android 11–16 (`minSdk 30`, `targetSdk 35`).
3. On **Home**, grant **All Files Access** so the app can read/write `/sdcard/Android/media/com.whatsapp/WhatsApp` and persist state in `/sdcard/Documents/WABackupTool/`.
4. **In-App Updates:** The app checks GitHub Releases automatically on launch and under **Config → App & updates**, verifies downloaded APKs against the release's `SHA256SUMS.txt`, and launches Android's package installer (disabled during active transfers so migrations are never interrupted).

---

## Uninstall-Surviving External State (`/sdcard/Documents/WABackupTool/`)

`android:allowBackup="false"` keeps tokens and job data out of Google Play Cloud Backup. All durable state lives in `/sdcard/Documents/WABackupTool/`:

```text
/sdcard/Documents/WABackupTool/
├── .nomedia                # Prevents Android MediaStore from indexing scratch files
├── config.json             # CLI-compatible 5-key tool preferences
├── android_prefs.json      # Android-only UI preferences & offline checklist state
├── auth_store.wacfg        # Passphrase-encrypted Google Drive vault (wa-backup-config v1)
├── jobs.db                 # SQLite job/shard ledger (exact CLI schema, FUSE-safe DELETE journal)
├── active_job.lock         # Cross-process POSIX byte-range lock (shared with Termux CLI)
├── active_job.json         # Live active job metadata
└── scratch/<job_id>/       # Single-shard staging buffer + crash-recovery sidecars
```

After uninstalling and reinstalling the APK later, granting All Files Access lets the app detect `/sdcard/Documents/WABackupTool/`, restore your preferences and job history, and prompt to unlock your encrypted Drive vault.

---

## Modules

| Module | Type | Contents |
| --- | --- | --- |
| `:core:format` | Kotlin/JVM | Wire format: JSON models, PAX TAR shards, `rclone.conf`, encrypted config bundles (`wa-backup-config` v1 / `WABCFG1:`) |
| `:core:engine` | Kotlin/JVM | Frozen contracts (`engine/api/Contracts.kt`), `SqlJobStore`, `ExternalStateManager`, `FileRunnerLock`, `WhatsAppScanner`, `AdbFallback`, `LocalStorageProvider`, `MergeAnalyzer` (0-shard dry-run preview), `AdaptiveController`, `DefaultJobOrchestrator`, `GoogleDriveProvider` (API v3 `64 MiB` resumable), `DriveOAuthClient` (`drive` scope, PKCE S256), and `GitHubReleaseChecker` |
| `:app` | Android | Jetpack Compose Material 3 UI, `MigrationForegroundService` (`dataSync`), `AndroidSqlDriver`, `AppUpdater` (`FileProvider`), permissions & settings deep links |

Dependencies go one way: `:app` -> `:core:engine` -> `:core:format`. Core modules never import `android.*`, so all 200+ core & cross-interop tests run on any standard JVM.

---

## Building & Testing

Needs JDK 17 or newer (core modules tested on JDK 17 and JDK 24).

```bash
cd android
./gradlew :core:format:test :core:engine:test          # No Android SDK needed
./gradlew :app:assembleDebug :app:lintDebug :app:assembleRelease  # JDK 17 + Android SDK 35
```

`:app` is included only when `platforms/android-35` exists under `sdk.dir` (`local.properties`), `ANDROID_HOME`, or `ANDROID_SDK_ROOT`, or when `-PincludeAndroidApp=true` is passed.

`PythonInteropTest` invokes the real CLI sources (`cli/`) and needs Python 3.9+ on `PATH` (or `WA_BACKUP_PYTHON`). Without Python it skips locally and fails when `CI` is set.

### Build Rules
- **No plugins in root `build.gradle.kts`**, not even `apply false` (keeps AGP off core-only JDK 24 builds and shares one classloader with AGP when `:app` is included).
- **All versions live in `gradle/libs.versions.toml`.**
- **Core modules target JVM 11 bytecode (`-Xjdk-release=11`)** without JDK 17+ APIs missing on Android 11 (API 30).

---

## Format & Safety Guarantees

- **Ordering:** paths sort by unsigned UTF-8 bytes (`Utf8PathComparator`), matching Python code-point order and SQLite.
- **Shards:** packing hashes TAR + every file in one pass, detects mid-read file mutations, and atomically renames `<name>.part`. Extraction verifies shard SHA-256 first, rejects undeclared/duplicate members, verifies per-file SHA-256, and `fsync`s temp files before atomic rename.
- **Timestamps & JSON:** `manifest.json` stores exact `mtime_ns`; `FormatJson` output is byte-identical to Python `json.dumps(..., indent=2, ensure_ascii=False)`.
- **Large jobs:** `extra_json` can exceed Android's 2 MB `CursorWindow` on large merge skip lists, so `getJob`/`listJobs` omit it and `JobStore.readExtraJson` reads 512 KiB BLOB chunks.
- **Config bundles:** HMAC-SHA256 verified in constant time before decryption; capped at 4 MiB inflated and 1,000,000 PBKDF2 iterations.

---

## Publishing Signed GitHub Releases (Seamless In-Place Updates)

Pushing a semver tag (`git tag v0.1.0 && git push origin v0.1.0`) triggers [`.github/workflows/release.yml`](../.github/workflows/release.yml), which runs all Python CLI + Kotlin + interop tests, runs Android Lint, builds the R8-minified Release APK, generates `SHA256SUMS.txt`, and publishes a GitHub Release automatically.

To enable **seamless in-place upgrades** via the in-app updater (Android requires matching signing keys across versions without uninstalling), add these 4 GitHub Repository Secrets (**Settings → Secrets and variables → Actions**):

1. Generate a permanent release keystore once (keep private — never commit to git):
   ```bash
   keytool -genkeypair -v -keystore wa-backup-release.jks -keyalg RSA -keysize 2048 -validity 10000 -alias wa-backup
   base64 -w 0 wa-backup-release.jks > keystore.b64.txt
   ```
2. Configure the 4 repository secrets:
   - `ANDROID_KEYSTORE_BASE64` — contents of `keystore.b64.txt`
   - `ANDROID_KEYSTORE_PASSWORD` — keystore password
   - `ANDROID_KEY_ALIAS` — `wa-backup`
   - `ANDROID_KEY_PASSWORD` — key password

*(Without these secrets, `release.yml` falls back to debug signing so the APK is still immediately sideloadable, though future releases signed by fresh CI debug keys require uninstalling first — `/sdcard/Documents/WABackupTool/` preserves your setup and jobs either way.)*
