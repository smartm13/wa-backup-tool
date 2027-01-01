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

---

## Portable Config Bundle Specification (`wa-backup-config` v1)

Both the Python CLI (`cli/wa_backup/config_bundle.py`) and the Android APK (`android/core/format/.../ConfigBundle.kt`) share a zero-dependency portable configuration format for transferring tool settings and `rclone`/Google Drive OAuth credentials between devices and between CLI ↔ APK.

### Plain Inner Payload

```json
{
  "format": "wa-backup-config",
  "version": 1,
  "exported_at": "2027-01-01T00:00:00+00:00",
  "source_host": "OnePlusAC2001",
  "tool_settings": {
    "default_provider": "gdrive",
    "default_rclone_remote": "gdrive",
    "default_master_dir": "gdrive:Wa-backup",
    "default_shard_mib": 256,
    "max_parallel_jobs": 1
  },
  "rclone_remotes": {
    "gdrive": {
      "type": "drive",
      "client_id": "...",
      "client_secret": "...",
      "scope": "drive",
      "token": "{\"access_token\":\"...\",\"token_type\":\"Bearer\",\"refresh_token\":\"...\",\"expiry\":\"...\"}"
    }
  }
}
```

### Authenticated Encryption Envelope (Recommended Default)

When exported with a user passphrase:
1. Serialize inner payload as compact UTF-8 JSON and compress with standard `zlib` (level 9).
2. Generate random 16-byte `salt` and 16-byte `nonce`.
3. Derive 64 bytes via `PBKDF2-HMAC-SHA256(passphrase_utf8, salt, iterations=200000, dklen=64)` → `enc_key = dk[0..31]`, `mac_key = dk[32..63]`.
4. Generate CTR keystream blocks `SHA-256(enc_key || nonce || uint32_be(counter))` (`counter = 0, 1, ...`) and XOR with compressed payload to produce `ciphertext`.
5. Compute Encrypt-then-MAC `mac = HMAC-SHA256(mac_key, b"v1" || salt || nonce || ciphertext)` and verify in constant time **before** decrypting or decompressing.
6. Wrap as JSON with `format`, `version`, `encrypted: true`, `kdf: "pbkdf2_hmac_sha256"`, `iterations`, and standard Base64 `salt`, `nonce`, `mac`, `ciphertext`.

### Compact Transfer Code (`WABCFG1:`)

Either a plain or encrypted JSON bundle can be encoded as a single copy-pasteable string:

```text
WABCFG1:<urlsafe_base64_with_padding(zlib_compress(compact_json))>
```

---

## Cross-Tool Sorting & Concurrency Invariants

* **Deterministic Path Ordering:** Both tools sort POSIX relative paths by **unsigned UTF-8 byte order** (equivalent to Python's Unicode code-point order, avoiding Kotlin UTF-16 surrogate divergence for emoji vs. fullwidth characters).
* **Single Active Job Lock:** Both tools coordinate on `active_job.lock` via POSIX byte-range locking (`fcntl.lockf` / `FileChannel.tryLock`) alongside atomic `active_job.json` metadata.
* **SQLite Journal Mode on `/sdcard`:** When `jobs.db` lives under `/sdcard/` or `/storage/` (Android FUSE), both tools use `PRAGMA journal_mode=DELETE` instead of `WAL` to prevent FUSE `-shm` mmap failures.

