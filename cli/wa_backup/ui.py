"""Zero-dependency interactive Termux / console TUI for WhatsApp Backup & Restore."""

from __future__ import annotations

import json
import os
import shutil
import sys
import threading
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Optional

from . import DEFAULT_SHARD_BYTES, __version__
from .adb_fallback import generate_adb_move_script
from .db import JobStore
from .engine import (
    BackupOrchestrator,
    JobProgressEvent,
    RestoreOrchestrator,
    choose_worker_count,
    verify_restored_files,
)
from .models import (
    BackupSummary,
    FileEntry,
    JobRecord,
    ScanResult,
    SpaceCheck,
    format_bytes,
    format_local_timestamp,
)
from .providers import (
    GoogleDriveRcloneProvider,
    LocalFileSystemProvider,
    StorageProvider,
    StorageProviderError,
    build_provider,
)
from .providers.gdrive_rclone import (
    is_rclone_installed,
    list_rclone_remotes,
    run_interactive_rclone_setup,
)
from .scanner import (
    DEFAULT_WHATSAPP_DEST,
    check_local_space,
    default_dest_for_variant,
    detect_device_name,
    detect_whatsapp_folders,
    probe_write_access,
    scan_whatsapp_folder,
)
from .tar_engine import SourceFileMissingError
from .updater import UpdateInfo, apply_update, check_for_update, restart_self

# ANSI styling helpers (gracefully disabled when output is not a TTY)
USE_COLOR = sys.stdout.isatty() and os.environ.get("NO_COLOR") is None


def _c(code: str, text: str) -> str:
    return f"\033[{code}m{text}\033[0m" if USE_COLOR else text


def bold(t: str) -> str:
    return _c("1", t)


def green(t: str) -> str:
    return _c("32", t)


def yellow(t: str) -> str:
    return _c("33", t)


def red(t: str) -> str:
    return _c("31", t)


def cyan(t: str) -> str:
    return _c("36", t)


def dim(t: str) -> str:
    return _c("2", t)


def hr() -> None:
    print(dim("─" * 68))


def header(title: str) -> None:
    print()
    hr()
    print(bold(cyan(f"  {title}")))
    hr()


def prompt(text: str, default: str = "") -> str:
    suffix = f" [{default}]" if default else ""
    try:
        ans = input(f"{bold(text)}{suffix}: ").strip()
    except EOFError:
        return default
    return ans if ans else default


def confirm(text: str, default: bool = True) -> bool:
    hint = "Y/n" if default else "y/N"
    ans = prompt(f"{text} ({hint})").lower()
    if not ans:
        return default
    return ans in ("y", "yes")


def render_progress_bar(done: int, total: int, width: int = 24) -> str:
    if total <= 0:
        return "[" + ("#" * width) + "] 100%"
    ratio = min(1.0, max(0.0, done / total))
    filled = int(ratio * width)
    bar = "#" * filled + "-" * (width - filled)
    return f"[{bar}] {ratio * 100:5.1f}%"


def _print_space_check(sc: SpaceCheck, label: str = "Storage Space Check") -> None:
    print(f"\n{bold(label)}: {sc.target_path}")
    print(f"  Estimated required : {bold(format_bytes(sc.required_bytes))}")
    if sc.available_bytes is not None:
        avail_str = format_bytes(sc.available_bytes)
        total_str = f" / {format_bytes(sc.total_bytes)}" if sc.total_bytes else ""
        color_fn = green if sc.sufficient else red
        print(f"  Available free     : {color_fn(avail_str)}{total_str}")
        if sc.sufficient:
            margin = sc.available_bytes - sc.required_bytes
            print(f"  Status             : {green('OK')} ({format_bytes(margin)} headroom after transfer)")
        else:
            short = sc.required_bytes - sc.available_bytes
            print(f"  Status             : {red('INSUFFICIENT SPACE')} (short by {format_bytes(short)})")
    else:
        print(f"  Available free     : {yellow('Unknown')} ({sc.note})")


def format_progress_line(ev: JobProgressEvent, max_cols: int = 80) -> str:
    """Build a single-line progress string guaranteed not to wrap past max_cols."""
    width = max(40, max_cols)
    if ev.phase == "SKIP" and ev.message:
        raw = f"SKIP  {ev.shard_index}/{ev.total_shards} | {ev.message} ({format_bytes(ev.completed_bytes)}/{format_bytes(ev.total_bytes)})"
        return raw[:width]

    if ev.phase in ("UPLOADING", "DOWNLOADING") and ev.message:
        prefix = f"{ev.phase:<9s} {ev.shard_index}/{ev.total_shards} | "
        avail = max(10, width - len(prefix))
        raw = prefix + ev.message[:avail]
        return raw[:width]

    speed_str = f" {format_bytes(ev.speed_bps)}/s" if ev.speed_bps > 0 else ""
    eta_str = ""
    if ev.speed_bps > 0 and ev.total_bytes > ev.completed_bytes:
        rem_s = int((ev.total_bytes - ev.completed_bytes) / ev.speed_bps)
        mins, secs = divmod(rem_s, 60)
        hrs, mins = divmod(mins, 60)
        eta_str = f" ETA {hrs}h{mins:02d}m" if hrs else f" ETA {mins}m{secs:02d}s"

    pct = (100.0 * ev.completed_bytes / ev.total_bytes) if ev.total_bytes > 0 else 100.0
    pct = min(100.0, max(0.0, pct))
    label = "AUTO" if ev.phase == "PIPELINE" else ev.phase
    tail = f" | {ev.message}" if (ev.phase == "PIPELINE" and ev.message) else ""

    # Choose bar width dynamically so the entire line always fits on one Termux row
    core_no_bar = (
        f"{label} {ev.shard_index}/{ev.total_shards} "
        f"{pct:5.1f}% {format_bytes(ev.completed_bytes)}/{format_bytes(ev.total_bytes)}"
        f"{speed_str}{eta_str}{tail}"
    )
    bar_room = width - len(core_no_bar) - 3
    if bar_room >= 8:
        bw = min(16, bar_room)
        filled = int((pct / 100.0) * bw)
        bar = "[" + ("#" * filled) + ("-" * (bw - filled)) + "] "
    else:
        bar = ""

    raw = (
        f"{label} {ev.shard_index}/{ev.total_shards} {bar}"
        f"{pct:5.1f}% {format_bytes(ev.completed_bytes)}/{format_bytes(ev.total_bytes)}"
        f"{speed_str}{eta_str}{tail}"
    )
    return raw[:width]


def _make_progress_printer() -> callable:
    print_lock = threading.Lock()
    last_draw = [0.0]
    on_inline_row = [False]

    def _cb(ev: JobProgressEvent) -> None:
        with print_lock:
            now = time.monotonic()
            if ev.phase in ("PACKING", "EXTRACTING", "PIPELINE") and (now - last_draw[0]) < 0.25:
                return
            last_draw[0] = now

            cols = shutil.get_terminal_size((80, 24)).columns - 1
            plain = format_progress_line(ev, max_cols=cols)
            clear_eol = "\033[K" if USE_COLOR else ""
            pad = "" if USE_COLOR else " " * max(0, cols - len(plain))

            if ev.phase in ("SKIP", "FINALIZING", "VERIFYING"):
                prefix = "\n" if on_inline_row[0] else ""
                sys.stdout.write(f"{prefix}{plain}{clear_eol}\n")
                sys.stdout.flush()
                on_inline_row[0] = False
            else:
                sys.stdout.write(f"\r{plain}{pad}{clear_eol}")
                sys.stdout.flush()
                on_inline_row[0] = True

    return _cb


def choose_storage_provider() -> Optional[StorageProvider]:
    """Interactive storage provider picker: Google Drive (rclone) or Local File System."""
    header("Choose Storage Destination / Source")
    print("  1) Google Drive (via rclone — resumable cloud backups)")
    print("  2) Local File System (Internal storage, SD card, USB OTG)")
    print("  0) Back")
    choice = prompt("Select option", "1")
    if choice == "0":
        return None
    if choice == "2":
        return LocalFileSystemProvider()
    if choice == "1":
        if not is_rclone_installed():
            print(red("\nrclone is not installed."))
            print("In Termux, install it with:  " + bold("pkg install rclone"))
            print("On Linux/macOS, see:         https://rclone.org/install/")
            return None

        remotes = list_rclone_remotes(drive_only=False)
        if not remotes:
            print(yellow("\nNo rclone remotes configured yet."))
            if confirm("Launch rclone interactive Google Drive setup now?", True):
                run_interactive_rclone_setup("gdrive")
                remotes = list_rclone_remotes(drive_only=False)
            if not remotes:
                print(red("No remote configured. Returning to menu."))
                return None

        print("\nConfigured rclone remotes:")
        for i, (rname, rtype) in enumerate(remotes, 1):
            print(f"  {i}) {bold(rname + ':')}  ({rtype})")
        print(f"  {len(remotes) + 1}) Configure a new Google Drive remote")
        print("  0) Back")

        idx_str = prompt("Select remote", "1")
        if idx_str == "0":
            return None
        try:
            idx = int(idx_str)
        except ValueError:
            return None

        if idx == len(remotes) + 1:
            run_interactive_rclone_setup("gdrive")
            return choose_storage_provider()
        if 1 <= idx <= len(remotes):
            return GoogleDriveRcloneProvider(remote_name=remotes[idx - 1][0])
        return None
    return None


def browse_provider_folder(provider: StorageProvider, purpose: str = "Master Backup Folder") -> Optional[str]:
    """Interactive folder browser for both Google Drive and Local File System."""
    if provider.provider_type == "local":
        default_start = "/sdcard/Download" if Path("/sdcard/Download").is_dir() else str(Path.home())
        current = default_start
    else:
        current = ""  # My Drive root

    while True:
        display_cur = current if current else "(My Drive root)"
        header(f"Select {purpose}  |  {provider.display_name}")
        print(f"Current folder: {bold(display_cur)}")
        if provider.provider_type == "local":
            sc = check_local_space(current, 1)
            if sc.available_bytes is not None:
                print(f"Free space here: {green(format_bytes(sc.available_bytes))}")

        try:
            dirs = provider.list_dirs(current)
        except (StorageProviderError, OSError) as exc:
            print(red(f"\n[ERROR] Could not list folders: {exc}"))
            if provider.provider_type == "gdrive":
                print(yellow("Tip: If your Google Drive token expired, run: rclone config reconnect <remote>:"))
            return None

        if dirs:
            print("\nSubfolders:")
            for i, d in enumerate(dirs[:30], 1):
                print(f"  {i:2d}) {d}/")
            if len(dirs) > 30:
                print(dim(f"  ... and {len(dirs) - 30} more (type 'p' to enter path directly)"))
        else:
            print(dim("\n  (No subfolders here)"))

        print("\nActions:")
        print("  [s] Select THIS folder")
        print("  [n] Create a NEW subfolder here and select it")
        print("  [p] Type a custom path directly")
        if (provider.provider_type == "gdrive" and current) or (
            provider.provider_type == "local" and Path(current).parent != Path(current)
        ):
            print("  [..] Go up one level")
        print("  [0] Cancel")

        cmd = prompt("Enter number or action", "s")
        if cmd == "0":
            return None
        try:
            if cmd.lower() == "s":
                if provider.provider_type == "gdrive" and not current:
                    if confirm("Use a dedicated 'WhatsAppBackups' folder in My Drive root instead of root?", True):
                        chosen = "WhatsAppBackups"
                        provider.ensure_dir(chosen)
                        return chosen
                provider.ensure_dir(current)
                return current
            if cmd.lower() == "n":
                name = prompt("New folder name", "WhatsAppBackups").strip("/\\ ")
                if name:
                    target = provider.join(current, name)
                    provider.ensure_dir(target)
                    return target
            elif cmd.lower() == "p":
                typed = prompt("Enter folder path", current)
                if typed:
                    typed = os.path.expanduser(typed) if provider.provider_type == "local" else typed.strip("/")
                    provider.ensure_dir(typed)
                    return typed
            elif cmd == "..":
                if provider.provider_type == "local":
                    current = str(Path(current).parent)
                else:
                    parts = current.strip("/").split("/")
                    current = "/".join(parts[:-1]) if len(parts) > 1 else ""
            else:
                try:
                    num = int(cmd)
                    if 1 <= num <= len(dirs):
                        current = provider.join(current, dirs[num - 1])
                except ValueError:
                    print(yellow("Invalid selection."))
        except (StorageProviderError, OSError) as exc:
            print(red(f"\n[ERROR] Folder operation failed: {exc}"))


def _print_scan_summary(scan: ScanResult) -> None:
    print(f"\n{bold('WhatsApp Folder Summary')}: {scan.source_path}")
    print(f"  Total files       : {bold(f'{scan.total_files:,}')} across {scan.total_dirs:,} folders")
    print(f"  Total raw size    : {bold(format_bytes(scan.total_bytes))}")
    print(f"  Est. backup size  : {bold(format_bytes(scan.estimated_tar_bytes))} (PAX TAR + metadata + buffer)")

    if scan.breakdown:
        print("\n  Top-level breakdown:")
        for b in scan.breakdown[:10]:
            print(f"    - {b.name:<22s} {b.file_count:>7,} files   {format_bytes(b.total_bytes):>10s}")

    if scan.latest_msgstore:
        age_sec = max(0.0, time.time() - scan.latest_msgstore.mtime_epoch)
        age_hrs = age_sec / 3600.0
        age_str = f"{age_hrs:.1f} hours ago" if age_hrs < 48 else f"{age_hrs / 24:.1f} days ago"
        color = green if age_hrs < 6 else yellow
        print(
            f"\n  Latest Local DB   : {color(scan.latest_msgstore.rel_path)} "
            f"({format_bytes(scan.latest_msgstore.size)}, {format_local_timestamp(scan.latest_msgstore.mtime_iso)} — {age_str})"
        )
        if age_hrs >= 6:
            print(
                yellow(
                    "  [!] Tip: Your latest msgstore DB is >6 hours old. Consider running a fresh\n"
                    "      WhatsApp backup first, then force-stopping WhatsApp / turning off network!"
                )
            )
    else:
        print(
            red(
                "\n  [!] WARNING: No Databases/msgstore*.db.crypt* file found!\n"
                "      Make sure you triggered a Local Backup inside WhatsApp before backing up."
            )
        )


def flow_backup(store: JobStore) -> None:
    header("Backup Mode (Upload / Archive WhatsApp Folder)")

    # 1. Detect WhatsApp folder
    detected = detect_whatsapp_folders()
    source_path = ""
    variant = "com.whatsapp"

    if detected:
        print("Detected WhatsApp folder(s):")
        for i, (p, v) in enumerate(detected, 1):
            print(f"  {i}) {bold(p)}  [{v}]")
        print(f"  {len(detected) + 1}) Enter custom source folder path")
        print("  0) Back")
        sel = prompt("Select WhatsApp folder", "1")
        if sel == "0":
            return
        try:
            idx = int(sel)
            if 1 <= idx <= len(detected):
                source_path, variant = detected[idx - 1]
        except ValueError:
            pass

    if not source_path:
        print(yellow("No default WhatsApp folder detected automatically."))
        print(dim("Tip on Termux: run 'termux-setup-storage' and enable 'All files access' for Termux."))
        source_path = prompt("Enter WhatsApp folder path (or leave blank to cancel)")
        if not source_path:
            return

    # 2. Scan folder
    print(f"\nScanning {source_path} ...")
    try:
        scan = scan_whatsapp_folder(
            source_path,
            variant=variant,
            progress_cb=lambda cnt, b: sys.stdout.write(
                f"\r  Scanned {cnt:,} files ({format_bytes(b)})...   "
            )
            or sys.stdout.flush(),
        )
        print()
    except Exception as exc:
        print(red(f"\nFailed to scan folder: {exc}"))
        return

    _print_scan_summary(scan)
    if scan.has_errors:
        print(red(f"\n[BLOCKED] Scan encountered {len(scan.errors)} unreadable file(s)/folder(s):"))
        for err in scan.errors[:10]:
            print(red(f"  - {err}"))
        if len(scan.errors) > 10:
            print(red(f"  ... and {len(scan.errors) - 10} more"))
        print(
            yellow(
                "\nRefusing to create a partial backup (lossless guarantee).\n"
                "Fix permissions first (e.g., Android Settings -> Special app access -> All files access -> Termux)."
            )
        )
        return

    if scan.total_files == 0:
        print(red("Source folder has 0 files. Nothing to back up."))
        return

    if not confirm("\nHave you paused WhatsApp / network so files won't change mid-backup?", True):
        print(yellow("Good call — trigger a fresh backup in WhatsApp, stop WhatsApp, and run this again."))
        return

    # 3. Choose storage provider & master folder
    provider = choose_storage_provider()
    if not provider:
        return
    master_dir = browse_provider_folder(provider, purpose="Master Backup Folder")
    if master_dir is None:
        return

    # 4. Label & shard size before checking scratch space (oversized videos determine max scratch)
    device_name = prompt("Source device name", detect_device_name())
    label = prompt("Optional backup label (e.g. 'before_reset')", "")
    shard_mb_str = prompt("Target shard size in MiB", "200")
    try:
        shard_bytes = max(10, int(shard_mb_str)) * 1024 * 1024
    except ValueError:
        shard_bytes = DEFAULT_SHARD_BYTES

    # 5. Space check (Local FS exact check / Drive quota check + worst-case local scratch check)
    sc = provider.check_space(master_dir, scan.estimated_tar_bytes)
    _print_space_check(sc, label="Destination Space Check")
    if not sc.sufficient:
        if not confirm(red("Destination reports insufficient free space! Continue anyway?"), False):
            return

    if provider.provider_type != "local":
        max_single_shard = max(shard_bytes, scan.largest_file_bytes)
        scratch_need = max_single_shard + 100 * 1024 * 1024
        scratch_label = "Local Temp Scratch Space (largest single shard + 100 MiB buffer)"
        scratch_sc = check_local_space(str(store.db_path.parent), scratch_need)
        _print_space_check(scratch_sc, label=scratch_label)
        if not scratch_sc.sufficient:
            print(red("Not enough local temp space to buffer the largest shard!"))
            return

    orch = BackupOrchestrator(store)
    job = orch.create_job(
        scan=scan,
        provider=provider,
        master_dir=master_dir,
        device_name=device_name,
        label=label,
        target_shard_bytes=shard_bytes,
    )

    workers = choose_worker_count(provider, orch.scratch_root, max(shard_bytes, scan.largest_file_bytes))
    pipe_note = (
        f"  Pipeline  : Auto-scaling (starts at {workers} uploaders + adaptive packers, 64M chunks)\n"
        if workers > 1
        else ""
    )
    print(
        f"\n{green('Created resumable backup job')} {bold(job.job_id)}\n"
        f"  Backup ID : {bold(job.backup_id)}\n"
        f"  Shards    : {job.total_shards} (~{shard_bytes // (1024 * 1024)} MiB target)\n"
        f"{pipe_note}"
        f"  Target    : {job.remote_backup_path}\n"
        f"  {dim('Press Ctrl+C anytime to pause cleanly — resume later from Job History.')}\n"
    )

    try:
        done_job = orch.run_job(job.job_id, provider=provider, progress_cb=_make_progress_printer())
        print(f"\n\n{green(bold('BACKUP COMPLETE & DESTINATION VERIFIED!'))}")
        print(f"  Job ID     : {done_job.job_id}")
        print(f"  Backup ID  : {done_job.backup_id}")
        print(f"  Location   : {done_job.remote_backup_path}")
        print(f"  Files      : {done_job.total_files:,} ({format_bytes(done_job.total_bytes)})")
    except KeyboardInterrupt:
        print(
            f"\n\n{yellow(bold('Backup PAUSED cleanly.'))} "
            f"Resume job {bold(job.job_id)} anytime from 'Job History & Resume'."
        )
    except SourceFileMissingError as exc:
        print(f"\n\n{red(bold('Backup FAILED — Source file disappeared after scan:'))} {exc.rel_path}")
        print(
            yellow(
                "WhatsApp or Android modified/deleted a file after the initial scan.\n"
                "Please ensure WhatsApp is force-stopped and start a fresh Backup scan."
            )
        )
    except Exception as exc:
        print(f"\n\n{red(bold('Backup FAILED:'))} {exc}")
        print(f"You can fix the issue and resume job {bold(job.job_id)} from 'Job History & Resume'.")


def flow_restore(store: JobStore) -> None:
    header("Restore Mode (Download & Verify WhatsApp Backup)")

    provider = choose_storage_provider()
    if not provider:
        return
    master_dir = browse_provider_folder(provider, purpose="Master Backup Folder")
    if master_dir is None:
        return

    print(f"\nScanning {master_dir} for backups...")
    try:
        backups = provider.list_backups(master_dir)
    except (StorageProviderError, OSError) as exc:
        print(red(f"\n[ERROR] Could not read backups from {master_dir}: {exc}"))
        if provider.provider_type == "gdrive":
            print(yellow("Tip: Check network or re-authenticate with: rclone config reconnect <remote>:"))
        return

    if not backups:
        print(yellow("No WhatsApp backups found in that folder."))
        return

    complete_backups = [b for b in backups if b.state == "COMPLETE"]
    incomplete_backups = [b for b in backups if b.state != "COMPLETE"]

    print(f"\n{bold('Available Complete Backups')}:")
    if complete_backups:
        for i, b in enumerate(complete_backups, 1):
            print(
                f"  {i}) {green(bold(b.backup_id))}\n"
                f"     Device: {b.source_device or 'Unknown'} | Variant: {b.whatsapp_variant} | "
                f"Size: {format_bytes(b.total_bytes)} | "
                f"Files: {b.total_files:,} | Shards: {b.shard_count}\n"
                f"     Completed: {format_local_timestamp(b.completed_at)} | "
                f"DB Date: {format_local_timestamp(b.latest_msgstore_mtime)}"
            )
    else:
        print(yellow("  (No COMPLETE backups found yet.)"))

    if incomplete_backups:
        print(f"\n{yellow('Incomplete / Corrupt Backups (not restorable)')}:")
        for b in incomplete_backups:
            print(f"  - {b.backup_id}  [{b.state}]  ({format_bytes(b.total_bytes)})")

    if not complete_backups:
        return

    sel = prompt("Select backup number to restore (0 to cancel)", "1")
    if sel == "0":
        return
    try:
        chosen = complete_backups[int(sel) - 1]
    except (ValueError, IndexError):
        print(red("Invalid selection."))
        return

    target_wa_dest = default_dest_for_variant(chosen.whatsapp_variant)

    # Choose restore destination
    header("Choose Restore Destination")
    print(f"  1) Direct to WhatsApp path: {bold(target_wa_dest)}")
    print("  2) Custom local folder (choose or type any directory)")
    print("  3) Staging folder + Generate ADB Move Script (if you prefer manual ADB move)")
    print("  0) Cancel")
    dest_mode = prompt("Select destination option", "1")
    if dest_mode == "0":
        return

    use_staging_adb = False
    dest_dir = ""
    pending_existing_action = ""

    if dest_mode == "1":
        dest_dir = target_wa_dest
        print(f"\nProbing direct write access to {dest_dir} ...")
        ok, msg = probe_write_access(dest_dir)
        if ok:
            print(green(f"  [OK] {msg}"))
            existing = Path(dest_dir)
            if existing.is_dir() and any(existing.iterdir()):
                print(yellow(f"\n  [!] Existing files found inside {dest_dir}!"))
                print(
                    yellow(
                        "      Note: Moving/keeping the old folder requires free space for BOTH copies.\n"
                        "      On Android 13+, uninstalling WhatsApp can wipe files left inside Android/media/com.whatsapp/."
                    )
                )
                print("      1) Move existing folder safely to /sdcard/Download/WhatsApp.bak_<timestamp>")
                print("      2) Delete existing folder first (ONLY if already safely backed up!)")
                print("      0) Cancel")
                ex_choice = prompt("Choose how to handle existing WhatsApp folder", "1")
                if ex_choice == "0":
                    return
                elif ex_choice == "1":
                    pending_existing_action = "move_outside"
                elif ex_choice == "2":
                    if not confirm(red(f"PERMANENTLY delete existing {dest_dir} before restoring?"), False):
                        return
                    pending_existing_action = "delete"
                else:
                    return
        else:
            print(red(f"  [BLOCKED] Direct write failed: {msg}"))
            print(yellow("  Falling back automatically to Staging Folder + ADB Move Script!"))
            use_staging_adb = True
            base_stage = "/sdcard/Download/wa-backup-staging" if Path("/sdcard/Download").is_dir() else str(Path.home() / "wa-backup-staging")
            dest_dir = str(Path(base_stage) / chosen.backup_id / Path(target_wa_dest).name)

    elif dest_mode == "2":
        local_browser = LocalFileSystemProvider()
        picked = browse_provider_folder(local_browser, purpose="Restore Destination Folder")
        if picked is None:
            return
        folder_leaf = Path(target_wa_dest).name
        dest_dir = str(Path(picked) / folder_leaf) if not picked.rstrip("/\\").endswith(folder_leaf) else picked

    elif dest_mode == "3":
        use_staging_adb = True
        folder_leaf = Path(target_wa_dest).name
        default_stage = (
            f"/sdcard/Download/wa-backup-staging/{chosen.backup_id}/{folder_leaf}"
            if Path("/sdcard/Download").is_dir()
            else str(Path.home() / "wa-backup-staging" / chosen.backup_id / folder_leaf)
        )
        dest_dir = prompt("Staging WhatsApp directory", default_stage)
    else:
        return

    # Space check BEFORE modifying/moving any existing folder!
    if provider.provider_type != "local":
        scratch_extra = max(DEFAULT_SHARD_BYTES, chosen.largest_shard_bytes) + 100 * 1024 * 1024
    else:
        scratch_extra = 50 * 1024 * 1024

    sc = check_local_space(dest_dir, chosen.total_bytes + scratch_extra)
    _print_space_check(sc, label="Restore Destination Space Check (files + largest shard scratch)")
    if not sc.sufficient:
        if pending_existing_action == "delete":
            print(yellow("  (Deleting the existing WhatsApp folder next will free its space before restoring.)"))
        elif not confirm(red("Destination currently reports insufficient free space! Continue anyway?"), False):
            return

    # Now execute any confirmed existing-folder action
    if pending_existing_action == "move_outside":
        bak_parent = Path("/sdcard/Download") if Path("/sdcard/Download").is_dir() else Path(dest_dir).parent
        bak_target = bak_parent / f"WhatsApp.bak_{datetime.now().strftime('%Y%m%d_%H%M%S')}"
        shutil.move(dest_dir, str(bak_target))
        print(green(f"  Moved old folder safely to: {bak_target}"))
    elif pending_existing_action == "delete":
        print(yellow(f"  Deleting old folder {dest_dir} ..."))
        shutil.rmtree(dest_dir)
        print(green(f"  Deleted old folder: {dest_dir}"))
        sc_after = check_local_space(dest_dir, chosen.total_bytes + scratch_extra)
        _print_space_check(sc_after, label="Space Check After Cleanup")
        if not sc_after.sufficient:
            if not confirm(red("Still insufficient free space after cleanup! Continue anyway?"), False):
                return

    orch = RestoreOrchestrator(store)
    try:
        job = orch.create_job(
            backup=chosen,
            provider=provider,
            master_dir=master_dir,
            local_dest_dir=dest_dir,
            use_staging_adb=use_staging_adb,
            final_whatsapp_dest=target_wa_dest,
        )
    except Exception as exc:
        print(red(f"Could not initialize restore job: {exc}"))
        return

    dl_workers = choose_worker_count(
        provider, orch.scratch_root, max(DEFAULT_SHARD_BYTES, chosen.largest_shard_bytes)
    )
    dl_pipe_note = (
        f"  Pipeline    : Auto-scaling (starts at {dl_workers} downloaders + verified extractor)\n"
        if dl_workers > 1
        else ""
    )
    print(
        f"\n{green('Created resumable restore job')} {bold(job.job_id)}\n"
        f"  Backup      : {bold(job.backup_id)}\n"
        f"  Destination : {bold(job.local_path)}\n"
        f"  Shards      : {job.total_shards} ({format_bytes(job.total_bytes)})\n"
        f"{dl_pipe_note}"
        f"  {dim('Press Ctrl+C anytime to pause cleanly — resume later from Job History.')}\n"
    )

    try:
        done_job, report = orch.run_job(job.job_id, provider=provider, progress_cb=_make_progress_printer())
        print(f"\n\n{green(bold('RESTORE COMPLETE & SHA-256 VERIFIED!'))}")
        print(f"  Destination : {done_job.local_path}")
        print(
            f"  Verified    : {report['verified_files']:,} / {report['expected_files']:,} files "
            f"({format_bytes(report['verified_bytes'])})"
        )
        if use_staging_adb:
            script_path = report.get("adb_script_path", "")
            print(f"\n{yellow(bold('ADB Move Commands (run from your PC terminal; also saved on phone at ' + script_path + '):'))}\n")
            print(
                generate_adb_move_script(
                    staging_whatsapp_dir=done_job.local_path,
                    final_whatsapp_dir=target_wa_dest,
                    expected_file_count=done_job.total_files,
                )
            )
        if confirm("\nShow the step-by-step WhatsApp Offline Restore Checklist now?", True):
            show_whatsapp_restore_guide()
    except KeyboardInterrupt:
        print(
            f"\n\n{yellow(bold('Restore PAUSED cleanly.'))} "
            f"Resume job {bold(job.job_id)} anytime from 'Job History & Resume'."
        )
    except Exception as exc:
        print(f"\n\n{red(bold('Restore FAILED:'))} {exc}")
        print(f"Resume job {bold(job.job_id)} from 'Job History & Resume' once resolved.")


def flow_jobs(store: JobStore) -> None:
    while True:
        header("Job History & Resume")
        jobs = store.list_jobs(limit=30)
        if not jobs:
            print(dim("No jobs recorded yet."))
            return

        for i, j in enumerate(jobs, 1):
            st_color = (
                green if j.status == "COMPLETED" else (yellow if j.status in ("PAUSED", "RUNNING", "PLANNING") else red)
            )
            print(
                f"  {i:2d}) [{st_color(j.status):9s}] {bold(j.job_type):8s} {j.backup_id}\n"
                f"      ID: {j.job_id} | Shards: {j.completed_shards}/{j.total_shards} "
                f"({format_bytes(j.transferred_bytes)}/{format_bytes(j.total_bytes)}) | "
                f"Provider: {j.provider_type}"
            )
            if j.error_message:
                print(f"      {red('Last note: ' + j.error_message[:100])}")

        print("\nEnter a job number to Resume / Inspect, or 0 to go back.")
        sel = prompt("Select job", "0")
        if sel == "0":
            return
        try:
            job = jobs[int(sel) - 1]
        except (ValueError, IndexError):
            continue

        print(f"\nJob {bold(job.job_id)} ({job.job_type}) — Status: {bold(job.status)}")
        print(f"  Local path  : {job.local_path}")
        print(f"  Remote path : {job.remote_backup_path}")
        print(
            f"  Created     : {format_local_timestamp(job.created_at)}  |  "
            f"Updated: {format_local_timestamp(job.updated_at)}"
        )

        if job.status != "COMPLETED":
            if confirm("Resume this incomplete job now?", True):
                try:
                    provider = build_provider(job.provider_type, job.provider_config_json)
                    if job.job_type == "UPLOAD":
                        BackupOrchestrator(store).run_job(
                            job.job_id, provider=provider, progress_cb=_make_progress_printer()
                        )
                        print(f"\n\n{green(bold('RESUMED BACKUP COMPLETED & DESTINATION VERIFIED!'))}")
                    else:
                        done_job, report = RestoreOrchestrator(store).run_job(
                            job.job_id, provider=provider, progress_cb=_make_progress_printer()
                        )
                        print(
                            f"\n\n{green(bold('RESUMED RESTORE COMPLETED & VERIFIED!'))} "
                            f"({report['verified_files']:,} files)"
                        )
                        extra = json.loads(done_job.extra_json or "{}")
                        if extra.get("use_staging_adb"):
                            script_path = report.get("adb_script_path", "")
                            print(
                                f"\n{yellow(bold('ADB Move Commands (run from your PC terminal; also saved on phone at ' + script_path + '):'))}\n"
                            )
                            print(
                                generate_adb_move_script(
                                    staging_whatsapp_dir=done_job.local_path,
                                    final_whatsapp_dir=extra.get("final_whatsapp_dest", DEFAULT_WHATSAPP_DEST),
                                    expected_file_count=done_job.total_files,
                                )
                            )
                except KeyboardInterrupt:
                    print(f"\n\n{yellow('Job paused cleanly again.')}")
                except SourceFileMissingError as exc:
                    print(f"\n\n{red(f'Resume blocked — source file vanished after initial scan: {exc.rel_path}')}")
                    print(yellow("Start a fresh Backup scan after ensuring WhatsApp is force-stopped."))
                except Exception as exc:
                    print(f"\n\n{red(f'Resume failed: {exc}')}")
        else:
            if confirm("Re-verify local files (full SHA-256 check) against this job's ledger?", False):
                print("Running deep SHA-256 verification...")
                all_files = store.get_all_files(job.job_id)
                rep = verify_restored_files(job.local_path, all_files, deep_sha256=True)
                if rep["ok"]:
                    print(
                        green(
                            f"  [OK] All {rep['verified_files']:,} files ({format_bytes(rep['verified_bytes'])}) "
                            f"matched SHA-256!"
                        )
                    )
                else:
                    print(
                        red(
                            f"  [FAIL] Missing: {rep['missing_count']}, Mismatched: {rep['mismatch_count']}"
                        )
                    )


def show_whatsapp_restore_guide() -> None:
    header("WhatsApp Lossless Offline Local-Restore Checklist")
    steps = [
        ("1. Prepare WhatsApp on Target Phone",
         "Install WhatsApp fresh (or Clear Storage if previously opened — note Android 13+ wipes "
         "Android/media/com.whatsapp on Clear Storage, so do this BEFORE restoring files!).\n"
         "Open WhatsApp ONCE to the language selection screen so it creates its package directory, "
         "then force-close WhatsApp."),
        ("2. Restore Files to Final Destination",
         f"Ensure the full WhatsApp folder (Backups/, Databases/, Media/) is restored & verified at:\n"
         f"  {DEFAULT_WHATSAPP_DEST}\n"
         "Confirm Databases/msgstore.db.crypt14 (or .crypt15) exists with your latest backup timestamp."),
        ("3. Pre-grant Storage Permissions (Recommended)",
         "Settings -> Apps -> WhatsApp -> Permissions -> Allow Photos & Videos / Contacts / Notifications."),
        ("4. Sign In & Trigger Local Backup Fallback (The Offline Trick)",
         "a) Open WhatsApp with internet ON, verify your phone number & OTP.\n"
         "b) Stop right at the 'Looking for backups / Restore from Google Drive' prompt (or Give Permission).\n"
         "c) Turn ON Airplane Mode (cut Wi-Fi + Mobile Data completely!).\n"
         "d) Tap Restore / Skip Drive -> WhatsApp will say Google Drive failed/unavailable and detect\n"
         "   your LOCAL backup instead! Tap Restore."),
        ("5. Re-enable Internet to Verify Key & Finish",
         "Right when WhatsApp asks to verify your backup (or shows network needed for E2E key/password),\n"
         "turn OFF Airplane Mode (re-enable Wi-Fi/Data) and tap Retry/Next.\n"
         "WhatsApp will restore 100% of chats AND bind directly to your already-copied Media/ folder!"),
    ]
    for title, body in steps:
        print(f"\n{bold(cyan(title))}")
        for line in body.splitlines():
            print(f"  {line}")
    print()
    input(dim("Press Enter to continue..."))


def _flow_self_update(update_info: UpdateInfo) -> bool:
    header("Update WA Backup Tool")
    print(f"  Current commit : {update_info.local_commit}")
    print(f"  Latest commit  : {green(update_info.remote_commit)} ({update_info.commits_behind} commit(s) behind)")
    if update_info.summary_lines:
        print("\n  What's new:")
        for ln in update_info.summary_lines:
            print(f"    - {ln}")
    if not confirm("\nPull latest update and restart wa-backup now?", True):
        return False
    ok, msg = apply_update(update_info)
    if ok:
        print(green(f"\n[OK] {msg}. Restarting..."))
        restart_self()
        return True
    print(red(f"\n[ERROR] {msg}"))
    input(dim("Press Enter to continue..."))
    return False


def run_interactive_menu(store: Optional[JobStore] = None) -> None:
    store = store or JobStore()
    update_info: Optional[UpdateInfo] = check_for_update()
    last_update_check = time.monotonic()

    while True:
        if (time.monotonic() - last_update_check) >= 300.0:
            update_info = check_for_update()
            last_update_check = time.monotonic()

        header(f"WA Backup Tool v{__version__}  (Lossless WhatsApp Local Migration)")
        detected = detect_whatsapp_folders()
        if detected:
            print(f"  WhatsApp path : {green(detected[0][0])} [{detected[0][1]}]")
        else:
            print(f"  WhatsApp path : {yellow('Not auto-detected')} (you can enter any path)")

        jobs = store.list_jobs(limit=5)
        incomplete = [j for j in jobs if j.status in ("PAUSED", "FAILED", "RUNNING")]
        if incomplete:
            print(f"  Resumable jobs: {yellow(f'{len(incomplete)} incomplete job(s) ready to resume')}")

        if update_info and update_info.available:
            print(
                f"  Update ready  : {green(bold(f'{update_info.commits_behind} new commit(s) available'))} "
                f"({update_info.local_commit} -> {update_info.remote_commit})"
            )

        print("\n  1) Backup WhatsApp Folder (Upload to Google Drive or Local Path)")
        print("  2) Restore WhatsApp Backup (Download to WhatsApp Path or Custom Path)")
        print("  3) Job History & Resume Incomplete Jobs")
        print("  4) WhatsApp Lossless Offline Restore Checklist")
        print("  5) Storage / Termux Permission Diagnostics")
        if update_info and update_info.available:
            print(f"  {green(bold('u) Update wa-backup-tool to latest version'))}")
        print("  0) Exit")

        choice = prompt("\nChoose an option").lower()
        if not choice:
            continue
        if choice == "1":
            flow_backup(store)
        elif choice == "2":
            flow_restore(store)
        elif choice == "3":
            flow_jobs(store)
        elif choice == "4":
            show_whatsapp_restore_guide()
        elif choice == "5":
            _run_diagnostics()
        elif choice == "u" and update_info and update_info.available:
            _flow_self_update(update_info)
        elif choice == "0":
            print("Goodbye!")
            return


def _run_diagnostics() -> None:
    header("Environment & Permission Diagnostics")
    print(f"  Device name   : {detect_device_name()}")
    print(f"  Python        : {sys.version.split()[0]}")
    print(f"  rclone        : {green('Installed') if is_rclone_installed() else yellow('Not installed (pkg install rclone)')}")
    remotes = list_rclone_remotes()
    if remotes:
        print("  rclone remotes: " + ", ".join(f"{n}: ({t})" for n, t in remotes))
    print(f"  wake-lock     : {green('Available') if shutil.which('termux-wake-lock') else dim('Not in Termux')}")

    detected = detect_whatsapp_folders()
    if detected:
        for p, v in detected:
            ok, msg = probe_write_access(p)
            status = green(f"READ+WRITE OK ({msg})") if ok else yellow(f"READ-ONLY / BLOCKED ({msg})")
            print(f"  Folder check  : {p} -> {status}")
    else:
        ok, msg = probe_write_access(DEFAULT_WHATSAPP_DEST)
        status = green(f"WRITABLE ({msg})") if ok else yellow(f"NOT WRITABLE ({msg})")
        print(f"  Default path  : {DEFAULT_WHATSAPP_DEST} -> {status}")
        print(dim("\n  On Termux (Android 11-16):"))
        print(dim("    1. Run: termux-setup-storage"))
        print(dim("    2. Android Settings -> Apps -> Special app access -> All files access -> Enable Termux"))
    input(dim("\nPress Enter to continue..."))
