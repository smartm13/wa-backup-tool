# WA Backup Tool — Lossless WhatsApp Local Migration Utility

[![CLI Tests](https://github.com/smartm13/wa-backup-tool/actions/workflows/cli-tests.yml/badge.svg)](https://github.com/smartm13/wa-backup-tool/actions/workflows/cli-tests.yml)
[![Android Build, Tests & Interop CI](https://github.com/smartm13/wa-backup-tool/actions/workflows/android-build.yml/badge.svg)](https://github.com/smartm13/wa-backup-tool/actions/workflows/android-build.yml)
[![Latest Release](https://img.shields.io/github/v/release/smartm13/wa-backup-tool)](https://github.com/smartm13/wa-backup-tool/releases/latest)

A resumable, checksum-verified backup and migration utility for Android WhatsApp local folders (`/sdcard/Android/media/com.whatsapp/WhatsApp` and WhatsApp Business `com.whatsapp.w4b`), built to move **20–50+ GB of chats and media losslessly** between phones without relying on WhatsApp's cloud backup or requiring a laptop.

Available as a **dual-track monorepo** with **100% two-way wire-format & configuration interoperability**:

1. **[Native Android APK (`android/`)](android/README.md)** — Kotlin + Jetpack Compose (Material 3) app for Android 11–16. Download directly from **[GitHub Releases](https://github.com/smartm13/wa-backup-tool/releases/latest)** — includes an **in-app GitHub Releases auto-updater** (SHA-256 verified) and saves all state/config to `/sdcard/Documents/WABackupTool/` so you can uninstall after migration and come right back to life on reinstall.
2. **Termux / Unix CLI (`cli/`)** — Zero-dependency Python 3 interactive console utility for **Termux (Android)**, Linux, and macOS with built-in self-updater (`[u]`).

Backups created by the CLI can be restored by the Android APK, backups created by the APK can be restored by the CLI, and Google Drive OAuth credentials + settings can be transferred seamlessly between phones (and between CLI ↔ APK) using encrypted `.wacfg` bundles or compact `WABCFG1:...` transfer codes.

---

## Key Capabilities

| Feature | Android APK | Termux CLI |
|---|:---:|:---:|
| Sharded uncompressed PAX TAR (`~256 MiB`, `Databases/` & `Backups/` first) | Yes | Yes |
| Adaptive auto-scaling parallel packers + uploaders/downloaders (`429` backoff + disk guard) | Yes | Yes |
| Google Drive backend (user's own Google Cloud Desktop OAuth — full Wi-Fi speed) | Native API v3 (64 MiB resumable) | `rclone` (64 MiB chunks) |
| Local File System backend (Internal / microSD / USB OTG) + free-space pre-checks | Yes | Yes |
| **Merge Mode** (`Override by Name` / `Override by Date`) + **0-shard Dry-Run Impact Preview** + bucket samples | Yes | Yes |
| Resumable SQLite job ledger + single active job lock + FIFO queue | Yes | Yes |
| Direct `/sdcard/Android/media` write-probe + automatic Staging & ADB Move Script fallback | Yes | Yes |
| Portable encrypted config export/import (`.wacfg` file + `WABCFG1:...` code) | Yes | Yes |
| Uninstall-surviving external state (`/sdcard/Documents/WABackupTool/`) | Yes | `~/.wa-backup-tool/` |
| Built-in auto-updater | GitHub Releases (SHA-256 verified) | `git pull` (`[u]` / `install.sh`) |
| WhatsApp Lossless Offline Local-Restore Checklist | Interactive 5-step checklist | Built-in CLI guide |

---

## Option 1 — Quick Start: Native Android APK (Recommended)

1. Download the latest **`wa-backup-tool-vX.Y.Z-android.apk`** from **[GitHub Releases](https://github.com/smartm13/wa-backup-tool/releases/latest)** (not distributed on Google Play because Play restricts `MANAGE_EXTERNAL_STORAGE`).
2. Sideload the APK on your Android 11–16 phone (or install via `adb install -r wa-backup-tool-*.apk`).
3. On the **Home** screen, grant **All Files Access** (required to read/write `/sdcard/Android/media/com.whatsapp/WhatsApp` and `/sdcard/Documents/WABackupTool/`).
4. Set up Google Drive once (either import a `.wacfg` / `WABCFG1:...` bundle from the CLI or another phone under **Config → Import**, or sign in directly with your own Google Cloud Desktop OAuth `client_id` + `client_secret`).
5. **Reinstall-friendly:** Uninstall the app once your migration is done. Your settings, encrypted auth vault, and job ledger remain safely in `/sdcard/Documents/WABackupTool/` — reinstalling later automatically detects and restores your setup.
6. **Auto-updates:** The app checks GitHub Releases automatically and lets you download, SHA-256 verify, and install updates right from **Home** or **Config → App & updates**.

---

## Option 2 — Quick Start: Termux CLI (Android, Linux, macOS)

1. Install **Termux** from [F-Droid](https://f-droid.org/packages/com.termux/) or [GitHub Releases](https://github.com/termux/termux-app/releases).
2. Grant Termux full storage access:
   * Run `termux-setup-storage`.
   * On Android 11–16, enable **Settings → Apps → Special app access → All files access → Termux**.
3. Run the smart one-liner installer / updater / launcher:

```bash
curl -fsSL https://raw.githubusercontent.com/smartm13/wa-backup-tool/main/install.sh | bash
```

Re-running that one-liner on an already-configured phone automatically checks for updates and launches `wa-backup`. After installation you can also run:

```bash
wa-backup                     # Interactive console menu
wa-backup scan [path]         # Inspect WhatsApp folder size & latest msgstore DB date
wa-backup jobs                # Print recorded upload/download/queued jobs
wa-backup status              # Show active running job & FIFO queue across terminals
wa-backup export-config out.wacfg --passphrase "..."
wa-backup import-config out.wacfg --passphrase "..."
```

---

## Sharing Your Google Drive Setup Between Phones (CLI ↔ APK)

You only need to configure your Google Cloud Desktop OAuth `client_id` & `client_secret` **once**:

1. Create a free Desktop OAuth 2.0 client in Google Cloud Console (enable **Google Drive API**, add your Gmail as a Test User).
2. Authenticate on your first phone (either `rclone config` in Termux or **Config → Google Drive** in the Android APK).
3. Export your setup:
   * **CLI:** Option **`6) Config Export / Import` → `1) Export config`**
   * **Android APK:** **Config → Transfer setup → Export**
   * Choose an encryption passphrase (`PBKDF2-HMAC-SHA256` + `HMAC-SHA256`) and export either a **`.wacfg` file** or a compact **`WABCFG1:...` copy-paste transfer code**.
4. Import on the second phone (CLI or APK) via **Config → Import** — your Google Drive connection and preferences are immediately ready.

---

## Restore Merge Mode & Dry-Run Impact Preview

When restoring onto a phone that already has an older WhatsApp folder, you don't have to delete everything first. Choosing **Merge with existing folder** runs a **0-shard dry-run comparison** (downloading only `manifest.json` — a few MB — and scanning local file metadata) and shows both strategies side-by-side before touching any files:

* **Override by Name:** Backup always replaces matching paths regardless of local file date; device-only files remain untouched.
* **Override by Date:** Keeps existing files when newer on device OR identical date & size (within 2s FUSE/FAT tolerance), warns if any `Databases/` or `Backups/` files would be skipped, and skips downloading shards whose files are 100% unchanged!
* **Inspect Samples:** Preview sample file paths from each bucket (**Added**, **Overridden**, **Skipped**, **Untouched**) before confirming.

---

## WhatsApp Lossless Offline Local-Restore Checklist

Built into both the Android APK (**Home → Offline restore checklist**) and CLI (Option `4`):

1. **Prepare WhatsApp** on the target phone (install fresh or Clear Storage *before* restoring files — Android 13+ wipes `Android/media/com.whatsapp` on Clear Storage). Open once to the language screen, then force-stop.
2. **Restore & Verify Files** to `/sdcard/Android/media/com.whatsapp/WhatsApp` (confirm `Databases/msgstore.db.crypt14` or `.crypt15` has your latest timestamp).
3. **Pre-grant Storage & Contacts permissions** in Android App Info for WhatsApp.
4. **Offline Cutover Trick:** Open WhatsApp with internet ON → verify phone number & OTP → stop at the "Looking for backups / Restore from Google Drive" screen → turn **ON Airplane Mode** (cutting Wi-Fi + mobile data completely) → tap Restore / Skip Drive so WhatsApp falls back to your **local backup**.
5. **Turn OFF Airplane Mode** right when WhatsApp asks to verify your backup / E2E key, then let it finish restoring 100% of chats and immediately bind to your already-restored `Media/` folder.

---

## Development & Testing

### Python CLI Tests (Python 3.10+ stdlib only)
```bash
PYTHONPATH=cli python3 -m unittest discover -s cli/tests -v
```

### Android Core JVM + Python CLI ↔ Kotlin Interop Tests (No Android SDK required!)
```bash
cd android
./gradlew :core:format:test :core:engine:test
```

### Full Android APK Build (Requires JDK 17 + Android SDK 35)
```bash
cd android
./gradlew :app:assembleDebug :app:lintDebug :app:assembleRelease
```

See [`android/README.md`](android/README.md) for Android architecture & release signing setup, and [`spec/BACKUP_FORMAT_V1.md`](spec/BACKUP_FORMAT_V1.md) for the complete cross-platform format & `.wacfg` wire specification.

## License

MIT — see [`LICENSE`](LICENSE).
