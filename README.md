# WA Backup Tool — Lossless WhatsApp Local Migration Utility

A resumable, checksum-verified backup & migration utility for Android WhatsApp local folders (`/sdcard/Android/media/com.whatsapp/WhatsApp`), designed to preserve **100% of chats and media** across device migrations without needing a laptop or external disk.

Built as a **dual-track monorepo** sharing a single open backup specification (`spec/BACKUP_FORMAT_V1.md`):
1. **`cli/` (Ready now)** — Zero-dependency Python 3 console utility for **Termux (Android)**, Linux, and macOS.
2. **`android/` (Phase 2)** — Native Kotlin + Jetpack Compose Android APK reading/writing the exact same backup format.

---

## Why This Exists

WhatsApp's built-in Google Drive backup is opaque and frequently drops or fails to restore full media libraries cleanly. Moving `/sdcard/Android/media/com.whatsapp/WhatsApp` manually via ADB works, but requires a PC and 24+ GB of disk space. Meanwhile, uploading 50,000+ small WhatsApp media files individually to Google Drive hits Drive's hard **~2–3 file creations/sec API limit** (taking 6–9+ hours).

**WA Backup Tool solves this by:**
* **Sharded Streaming Uncompressed PAX TAR (~200 MiB shards):** Turns 60,000+ small files into ~120 shards so Google Drive uploads saturate your full Wi-Fi speed without wasting phone CPU/battery compressing already-compressed `.jpg`/`.mp4`/`.opus`/`.crypt14` files.
* **Prioritized Databases:** `Databases/` and `Backups/` are packed first into `shard_0000.tar`.
* **Two Storage Backends:**
  * **Google Drive** (via `rclone` on Termux — authenticates right in your phone's browser using your own free Google Cloud Desktop OAuth client ID, supports chunked uploads, MD5 verification, and full destination shard audit before marking complete).
  * **Local File System** (Internal storage, microSD card, USB OTG drive — checks **estimated space needed vs. available free space** before starting and writes shards directly without double-copying).
* **Resumable & Trackable Jobs (SQLite):** Press `Ctrl+C` (or lose Wi-Fi) anytime — completed shards are checkpointed so you can resume from the next shard in **Job History** (at most the single in-flight shard restarts).
* **End-to-End Lossless Verification:** Refuses to mark a backup `COMPLETE` if any source file/folder was unreadable during scan OR if any shard is missing/mismatched on the destination during the final pre-completion audit.
* **Atomic Completion (`status.json`):** Restore mode only offers backups whose `status.json` is `COMPLETE` and matches `manifest.json` SHA-256.
* **Direct `Android/media` Write + Automatic ADB Fallback:** Probes write access to `/sdcard/Android/media/com.whatsapp/WhatsApp`; if an OEM ROM blocks direct write, automatically downloads to a staging folder and generates exact copy-paste `adb shell` move commands.
* **Built-in WhatsApp Offline Local-Restore Checklist:** Guides you through the offline cutover trick so WhatsApp restores 100% from your local backup instead of cloud.

---

## Quick Start on Termux (Android — No Laptop Required)

1. Install **Termux** from [F-Droid](https://f-droid.org/packages/com.termux/) or [GitHub Releases](https://github.com/termux/termux-app/releases) *(do not use the outdated Play Store build)*.
2. Grant Termux full storage access (so it can read and write `/sdcard/Android/media/com.whatsapp/WhatsApp`):
   * Run `termux-setup-storage` in Termux.
   * On Android 11–16, also enable: **Settings → Apps → Special app access → All files access → Termux**.
3. Run the one-liner installer & interactive console:

```bash
curl -fsSL https://raw.githubusercontent.com/smartm13/wa-backup-tool/main/install.sh | bash
```

After installation, launch anytime with:

```bash
wa-backup
```

### Quick Local CLI Subcommands

```bash
wa-backup                 # Launch interactive console menu
wa-backup scan            # Auto-detect WhatsApp folder, print size & latest msgstore DB date
wa-backup scan /path/dir  # Scan a custom directory
wa-backup jobs            # Show past upload/download jobs and statuses
```

---

## Running From a Cloned Checkout (or Testing on Desktop)

```bash
git clone https://github.com/smartm13/wa-backup-tool.git
cd wa-backup-tool
PYTHONPATH=cli python3 -m wa_backup
```

Run the automated test suite (requires only Python 3.10+ stdlib):

```bash
PYTHONPATH=cli python3 -m unittest discover -s cli/tests -v
```

---

## Backup Format Compatibility

See [`spec/BACKUP_FORMAT_V1.md`](spec/BACKUP_FORMAT_V1.md) for the exact `manifest.json`, `shards/shard_XXXX.tar`, and `status.json` format shared between the Termux CLI and the upcoming Kotlin Android APK.

## License

MIT — see [`LICENSE`](LICENSE).
