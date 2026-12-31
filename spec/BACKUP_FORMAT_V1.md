# WhatsApp Local Backup Format Specification (v1)

This specification defines the storage-agnostic, lossless backup format shared by:
- **`cli/`** — Termux / Linux / macOS Python CLI tool
- **`android/`** — Native Kotlin Android APK (Phase 2)

A backup produced by either tool can be verified and restored by the other.

## Directory Layout Inside Master Folder

```text
<master_folder>/
└── WA_<YYYYMMDD>_<HHMMSS>_<device_slug>[_<label>]/
    ├── manifest.json          # Deterministic inventory of all dirs, files, shards & SHA-256 hashes
    ├── shards/
    │   ├── shard_0000.tar     # Uncompressed PAX TAR (Databases/ & Backups/ prioritized first)
    │   ├── shard_0001.tar     # ~200 MiB uncompressed PAX TAR
    │   └── ...
    └── status.json            # Atomic completion marker — written LAST ONLY after all shards pass
```

## Design Principles

1. **Uncompressed PAX TAR (`STORE` mode)**
   - WhatsApp files (`.jpg`, `.mp4`, `.webp`, `.opus`, `.crypt14`, `.crypt15`) are already compressed or encrypted.
   - Skipping compression avoids hours of mobile CPU/battery burn with <1% size difference.
   - PAX format (`tarfile.PAX_FORMAT`) preserves arbitrary UTF-8 / emoji filenames, long paths (>100 chars), large files (>8 GiB), and sub-second `mtime`.
2. **Sharding (~200 MiB target per shard)**
   - Avoids Google Drive's ~2–3 writes/sec file creation rate limit when backing up 50,000+ small media files.
   - Enables **shard-level resumption** in the Termux `rclone` CLI (completed shards are skipped; at most the single active shard is retried on interruption) and **byte-level resumable upload sessions** in the Phase 2 native Android Drive API client.
   - Temp scratch space required for remote providers is `max(target_shard_bytes, largest_single_file_bytes) + 100 MiB` (only one shard buffered at a time).
   - Files larger than the target shard size are placed into their own single-file shard (never split across TAR members).
3. **Priority Ordering**
   - `Databases/` and `Backups/` files are always packed into the earliest shard(s) first, followed by remaining paths sorted lexicographically (POSIX `/` separators).
   - Empty directories are recorded explicitly in `manifest.json` so directory structure is faithfully recreated even if empty.
4. **Atomic Completion Marker (`status.json`)**
   - Restore mode scans `<master_folder>/*/` and treats a backup as **Complete & Restorable** ONLY when `status.json` exists with `"state": "COMPLETE"` and matches `manifest.json`'s `backup_id` and `shard_count`.
   - Any folder missing `status.json` or marked `IN_PROGRESS` is shown as **Incomplete** (resumable from the source device, protected from accidental partial restore).
5. **Dual Checksums**
   - Every shard has both `sha256` (end-to-end cryptographic verification) and `md5` (fast verification against Google Drive's `md5Checksum` metadata).
   - Every file entry inside `manifest.json` records `rel_path`, `size`, `mtime_ns`, and `sha256` (computed during TAR packing — single read pass over disk!).

## `manifest.json` Schema (v1)

```json
{
  "format_version": 1,
  "backup_id": "WA_20261231_201500_OnePlusNord",
  "created_at": "2026-12-31T20:15:00+05:30",
  "source_device": "OnePlus Nord",
  "source_path": "/sdcard/Android/media/com.whatsapp/WhatsApp",
  "whatsapp_variant": "com.whatsapp",
    "latest_msgstore": {
    "rel_path": "Databases/msgstore.db.crypt14",
    "size": 128450560,
    "mtime_iso": "2026-12-31T02:35:12+00:00",
    "mtime_epoch": 1798684512.0
  },
  "target_shard_bytes": 209715200,
  "total_files": 48210,
  "total_dirs": 41,
  "total_bytes": 25769803776,
  "empty_dirs": ["Media/WhatsApp Animated Gifs/Sent"],
  "shards": [
    {
      "index": 0,
      "filename": "shard_0000.tar",
      "file_count": 14,
      "raw_bytes": 412876800,
      "tar_bytes": 412897280,
      "sha256": "...",
      "md5": "..."
    }
  ],
  "files": [
    {
      "rel_path": "Databases/msgstore.db.crypt14",
      "size": 128450560,
      "mtime_ns": 1798684512000000000,
      "shard_index": 0,
      "sha256": "..."
    }
  ]
}
```

## `status.json` Schema (v1)

```json
{
  "format_version": 1,
  "backup_id": "WA_20261231_201500_OnePlusNord",
  "state": "COMPLETE",
  "completed_at": "2026-12-31T21:04:19+05:30",
  "source_device": "OnePlus Nord",
  "whatsapp_variant": "com.whatsapp",
  "total_files": 48210,
  "total_bytes": 25769803776,
  "shard_count": 124,
  "manifest_sha256": "...",
  "latest_msgstore_mtime": "2026-12-31T02:35:12+00:00"
}
```
