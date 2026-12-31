"""WhatsApp folder discovery, recursive scanner, msgstore inspector, write probe & space check."""

from __future__ import annotations

import os
import re
import shutil
import socket
import subprocess
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable, Optional

from .models import FileEntry, FolderBreakdown, MsgstoreInfo, ScanResult, SpaceCheck

CANDIDATE_WHATSAPP_PATHS: list[tuple[str, str]] = [
    ("/sdcard/Android/media/com.whatsapp/WhatsApp", "com.whatsapp"),
    ("/storage/emulated/0/Android/media/com.whatsapp/WhatsApp", "com.whatsapp"),
    ("/sdcard/Android/media/com.whatsapp.w4b/WhatsApp Business", "com.whatsapp.w4b"),
    ("/storage/emulated/0/Android/media/com.whatsapp.w4b/WhatsApp Business", "com.whatsapp.w4b"),
    ("/sdcard/WhatsApp", "com.whatsapp (legacy)"),
    ("/storage/emulated/0/WhatsApp", "com.whatsapp (legacy)"),
]

DEFAULT_WHATSAPP_DEST = "/sdcard/Android/media/com.whatsapp/WhatsApp"
DEFAULT_WHATSAPP_BUSINESS_DEST = "/sdcard/Android/media/com.whatsapp.w4b/WhatsApp Business"
MSGSTORE_RE = re.compile(r"^msgstore.*\.db\.crypt\d+$", re.IGNORECASE)


def default_dest_for_variant(variant: str) -> str:
    if variant and "w4b" in variant.lower():
        return DEFAULT_WHATSAPP_BUSINESS_DEST
    return DEFAULT_WHATSAPP_DEST


def detect_device_name() -> str:
    """Return friendly Android device model via getprop on Termux, or hostname elsewhere."""
    try:
        brand = subprocess.check_output(
            ["getprop", "ro.product.brand"], stderr=subprocess.DEVNULL, text=True, timeout=2
        ).strip()
        model = subprocess.check_output(
            ["getprop", "ro.product.model"], stderr=subprocess.DEVNULL, text=True, timeout=2
        ).strip()
        combined = f"{brand} {model}".strip()
        if combined:
            if brand and model.lower().startswith(brand.lower()):
                return model
            return combined
    except Exception:
        pass
    return socket.gethostname() or "AndroidDevice"


def slugify_device(name: str) -> str:
    cleaned = re.sub(r"[^A-Za-z0-9]+", "", name)
    return cleaned[:24] or "Device"


def detect_whatsapp_folders() -> list[tuple[str, str]]:
    """Return list of existing (path, variant) WhatsApp folders (deduplicated by realpath)."""
    found: list[tuple[str, str]] = []
    seen_real: set[str] = set()
    for path_str, variant in CANDIDATE_WHATSAPP_PATHS:
        p = Path(path_str)
        try:
            if p.is_dir():
                real = os.path.realpath(path_str)
                if real not in seen_real:
                    seen_real.add(real)
                    found.append((path_str, variant))
        except OSError:
            continue
    return found


def estimate_tar_size(file_count: int, total_raw_bytes: int, safety_buffer_bytes: int = 50 * 1024 * 1024) -> int:
    """Estimate total disk space required for sharded PAX TAR archives + metadata + safety buffer.

    PAX headers use ~1024-1536 bytes per file (extended header + ustar header) plus up to 512 bytes
    of block alignment padding per file, plus 1024 bytes end-of-archive padding per shard.
    """
    per_file_overhead = 2048  # Conservative PAX header + 512B block padding per file
    manifest_overhead = max(2 * 1024 * 1024, file_count * 256)
    return total_raw_bytes + (file_count * per_file_overhead) + manifest_overhead + safety_buffer_bytes


def scan_whatsapp_folder(
    source_path: str,
    variant: str = "com.whatsapp",
    progress_cb: Optional[Callable[[int, int], None]] = None,
) -> ScanResult:
    """Walk the WhatsApp directory deterministically, collecting files, empty dirs, and msgstore info."""
    root = Path(source_path)
    if not root.is_dir():
        raise FileNotFoundError(f"Source directory does not exist or is not readable: {source_path}")

    files: list[FileEntry] = []
    empty_dirs: list[str] = []
    scan_errors: list[str] = []
    total_dirs = 0
    total_bytes = 0
    largest_file_bytes = 0
    breakdown_map: dict[str, list[int]] = {}  # top_dir -> [file_count, total_bytes]
    latest_msgstore: Optional[MsgstoreInfo] = None

    def _on_walk_error(exc: OSError) -> None:
        bad_path = getattr(exc, "filename", None) or "<unknown>"
        scan_errors.append(f"Directory unreadable: {bad_path} ({exc})")

    for dirpath, dirnames, filenames in os.walk(root, followlinks=False, onerror=_on_walk_error):
        dirnames.sort()
        filenames.sort()

        rel_dir = os.path.relpath(dirpath, root)
        rel_dir_posix = "" if rel_dir == "." else rel_dir.replace(os.sep, "/")

        if rel_dir_posix:
            total_dirs += 1
            if not dirnames and not filenames:
                empty_dirs.append(rel_dir_posix)

        top_bucket = rel_dir_posix.split("/", 1)[0] if rel_dir_posix else "(root)"

        for fname in filenames:
            if fname.startswith(".wa_tmp_"):
                continue
            full_path = os.path.join(dirpath, fname)
            rel_file = f"{rel_dir_posix}/{fname}" if rel_dir_posix else fname
            try:
                st = os.lstat(full_path)
            except OSError as exc:
                scan_errors.append(f"File unreadable: {rel_file} ({exc})")
                continue
            # Skip symlinks / sockets / FIFOs; keep regular files only
            if not os.path.isfile(full_path) or os.path.islink(full_path):
                continue

            size = int(st.st_size)
            mtime_ns = int(st.st_mtime_ns)

            files.append(FileEntry(rel_path=rel_file, size=size, mtime_ns=mtime_ns))
            total_bytes += size
            if size > largest_file_bytes:
                largest_file_bytes = size

            bucket = breakdown_map.setdefault(top_bucket, [0, 0])
            bucket[0] += 1
            bucket[1] += size

            # Inspect Databases/msgstore*.db.crypt* for latest local backup timestamp
            if top_bucket == "Databases" and MSGSTORE_RE.match(fname):
                mtime_epoch = mtime_ns / 1_000_000_000
                if latest_msgstore is None or mtime_epoch > latest_msgstore.mtime_epoch:
                    mtime_iso = datetime.fromtimestamp(mtime_epoch, tz=timezone.utc).isoformat()
                    latest_msgstore = MsgstoreInfo(
                        rel_path=rel_file,
                        size=size,
                        mtime_iso=mtime_iso,
                        mtime_epoch=mtime_epoch,
                    )

            if progress_cb and (len(files) % 500 == 0):
                progress_cb(len(files), total_bytes)

    if progress_cb:
        progress_cb(len(files), total_bytes)

    breakdown = [
        FolderBreakdown(name=k, file_count=v[0], total_bytes=v[1])
        for k, v in sorted(breakdown_map.items(), key=lambda kv: kv[1][1], reverse=True)
    ]

    est_tar = estimate_tar_size(len(files), total_bytes)
    return ScanResult(
        source_path=str(root),
        variant=variant,
        files=files,
        empty_dirs=sorted(empty_dirs),
        total_dirs=total_dirs,
        total_bytes=total_bytes,
        estimated_tar_bytes=est_tar,
        breakdown=breakdown,
        latest_msgstore=latest_msgstore,
        errors=scan_errors,
        largest_file_bytes=largest_file_bytes,
    )


def find_existing_ancestor(path_str: str) -> Path:
    """Walk up from path_str until an existing directory is found (for disk_usage checks)."""
    p = Path(os.path.expanduser(path_str)).resolve(strict=False)
    cur = p
    while not cur.exists():
        parent = cur.parent
        if parent == cur:
            break
        cur = parent
    return cur


def check_local_space(target_path: str, required_bytes: int) -> SpaceCheck:
    """Check free disk space on the filesystem hosting target_path."""
    ancestor = find_existing_ancestor(target_path)
    try:
        usage = shutil.disk_usage(ancestor)
        sufficient = usage.free >= required_bytes
        note = "" if sufficient else (
            f"Short by {required_bytes - usage.free} bytes on filesystem mounted at {ancestor}"
        )
        return SpaceCheck(
            target_path=target_path,
            required_bytes=required_bytes,
            available_bytes=usage.free,
            total_bytes=usage.total,
            sufficient=sufficient,
            note=note,
        )
    except OSError as exc:
        return SpaceCheck(
            target_path=target_path,
            required_bytes=required_bytes,
            available_bytes=None,
            total_bytes=None,
            sufficient=False,
            note=f"Could not inspect disk space at {ancestor}: {exc}",
        )


def probe_write_access(target_dir: str) -> tuple[bool, str]:
    """Run a non-destructive 1-byte write + delete probe on target_dir (creating it if needed)."""
    p = Path(target_dir)
    created_dir = False
    try:
        if not p.exists():
            p.mkdir(parents=True, exist_ok=True)
            created_dir = True
        probe_file = p / f".wa_backup_write_probe_{os.getpid()}"
        probe_file.write_bytes(b"1")
        data = probe_file.read_bytes()
        probe_file.unlink()
        if data != b"1":
            return False, "Probe read-back mismatch"
        if created_dir:
            try:
                p.rmdir()
            except OSError:
                pass
        return True, "Direct read/write verified"
    except OSError as exc:
        return False, f"{type(exc).__name__}: {exc}"
