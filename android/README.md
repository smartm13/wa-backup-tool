# Android app (Kotlin + Jetpack Compose)

Native Android implementation of [`../spec/BACKUP_FORMAT_V1.md`](../spec/BACKUP_FORMAT_V1.md). Backups and
config bundles made by the Termux CLI (`../cli/`) work here and vice versa.

## Modules

| Module | Type | Contents |
| --- | --- | --- |
| `:core:format` | Kotlin/JVM | Wire format: JSON models, PAX TAR shards, `rclone.conf`, encrypted config bundles |
| `:core:engine` | Kotlin/JVM | Frozen contracts in `engine/api/Contracts.kt`; job ledger, orchestrator, merge preview and storage providers build on them |
| `:app` | Android | Compose UI, foreground service, Keystore-backed credentials, SQLite driver |

Dependencies go one way: `:app` -> `:core:engine` -> `:core:format`. The core modules never import `android.*`,
so all of their logic is tested on a plain JVM.

## Building

Needs JDK 17 or newer (tested on 24). Nothing else is required for the core modules.

```bash
./gradlew :core:format:test :core:engine:test   # gradlew.bat on Windows
./gradlew :app:assembleDebug                    # needs JDK 17 and Android SDK platform 35
```

`:app` is included only when `platforms/android-35` exists under `sdk.dir` (`local.properties`), `ANDROID_HOME`
or `ANDROID_SDK_ROOT`, or when `-PincludeAndroidApp=true` is passed.

`PythonInteropTest` runs the real CLI sources, so it needs Python 3.9+ on `PATH` (or `WA_BACKUP_PYTHON`). Without
Python it is skipped locally and fails when `CI` is set.

### Build rules

- **No plugins in the root `build.gradle.kts`**, not even with `apply false`. AGP must not load for core-only builds,
  and the Kotlin plugin must share a classloader with AGP for `:app` to configure. The "Kotlin Gradle plugin was
  loaded multiple times" warning in builds that include `:app` is the expected cost.
- **All versions live in `gradle/libs.versions.toml`.**
- **Core modules target JVM 11 bytecode and the JDK 11 API** (`-Xjdk-release=11`), without a toolchain download. Some
  JDK 11 APIs are still missing on Android 11 (API 30), such as `Files.readString` and `InputStream.readAllBytes`;
  a test rejects those in every core module.

## Format guarantees

- **Ordering:** paths sort by UTF-8 bytes (`Utf8PathComparator`), like Python and SQLite. Kotlin's default string order
  puts emoji in a different place and would change shard contents.
- **Shards:** packing hashes the TAR and every file in one pass, then renames `<name>.part` into place. Extraction
  checks the shard hash before writing anything and each file hash before replacing the target.
- **Timestamps:** `manifest.json` stores exact `mtime_ns`. TAR headers written by Android have 100 ns resolution.
- **JSON:** `FormatJson` output is byte-identical to the CLI's `json.dumps(..., indent=2, ensure_ascii=False)`.
- **Config bundles:** the MAC is verified before decryption. Input is limited to 4 MiB inflated and 1,000,000 PBKDF2
  iterations. Types that hold secrets redact them in `toString()`.

## Design

- **Permissions:** `MANAGE_EXTERNAL_STORAGE` with a live write probe, falling back to a staging folder and an ADB move script
- **Storage providers:** Google Drive REST v3 (`drive` scope, resumable uploads) and local storage (internal, microSD, USB OTG)
- **Background work:** job and shard ledger in SQLite with the CLI's schema, run by a `dataSync` foreground service with wake and Wi-Fi locks
- **Large jobs:** `extra_json` can exceed Android's 2 MB `CursorWindow`, so job rows omit it and `JobStore.readExtraJson` reads it in chunks
