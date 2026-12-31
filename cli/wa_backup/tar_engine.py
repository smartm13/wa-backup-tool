"""Deterministic sharded uncompressed PAX TAR writer & SHA-256 verified extractor."""

from __future__ import annotations

import hashlib
import io
import os
import tarfile
import uuid
from pathlib import Path
from typing import Callable, Optional

from . import DEFAULT_SHARD_BYTES
from .models import FileEntry, ShardInfo

COPY_CHUNK_SIZE = 1024 * 1024  # 1 MiB streaming buffer


class SourceFileMissingError(FileNotFoundError):
    """Raised when a planned source file vanished between scan and shard packing."""

    def __init__(self, rel_path: str, full_path: str):
        self.rel_path = rel_path
        self.full_path = full_path
        super().__init__(f"Source file vanished after scan: {rel_path} ({full_path})")


def _priority_sort_key(entry: FileEntry) -> tuple[int, str]:
    """Order Databases/ and Backups/ first so critical chat DBs land in shard_0000.tar."""
    top = entry.rel_path.split("/", 1)[0]
    if top == "Databases":
        return (0, entry.rel_path)
    if top == "Backups":
        return (1, entry.rel_path)
    return (2, entry.rel_path)


def plan_shards(
    files: list[FileEntry],
    target_shard_bytes: int = DEFAULT_SHARD_BYTES,
) -> tuple[list[ShardInfo], list[FileEntry]]:
    """Deterministically assign every FileEntry to a shard (~200 MiB target).

    Files larger than target_shard_bytes receive their own dedicated shard (never split).
    Returns (shards, sorted_assigned_files).
    """
    sorted_files = sorted(files, key=_priority_sort_key)
    shards: list[ShardInfo] = []

    current_files: list[FileEntry] = []
    current_bytes = 0

    def flush_shard() -> None:
        nonlocal current_files, current_bytes
        if not current_files:
            return
        idx = len(shards)
        for f in current_files:
            f.shard_index = idx
        shards.append(
            ShardInfo(
                index=idx,
                filename=f"shard_{idx:04d}.tar",
                file_count=len(current_files),
                raw_bytes=current_bytes,
            )
        )
        current_files = []
        current_bytes = 0

    for entry in sorted_files:
        if current_files and (current_bytes + entry.size > target_shard_bytes):
            flush_shard()
        current_files.append(entry)
        current_bytes += entry.size
        if current_bytes >= target_shard_bytes:
            flush_shard()

    flush_shard()
    return shards, sorted_files


class _HashingReader(io.RawIOBase):
    """Streaming wrapper that computes per-file SHA-256 while tarfile reads chunks."""

    def __init__(self, file_obj: io.BufferedReader, on_bytes: Optional[Callable[[int], None]] = None):
        self._f = file_obj
        self._sha = hashlib.sha256()
        self._on_bytes = on_bytes
        self.bytes_read = 0

    def readable(self) -> bool:
        return True

    def read(self, size: int = -1) -> bytes:
        data = self._f.read(size)
        if data:
            self._sha.update(data)
            self.bytes_read += len(data)
            if self._on_bytes:
                self._on_bytes(len(data))
        return data

    @property
    def hexdigest(self) -> str:
        return self._sha.hexdigest()


class _DualHashingWriter:
    """File-like writer that writes to disk while computing shard SHA-256 and MD5 in one pass."""

    def __init__(self, file_obj: io.BufferedWriter):
        self._f = file_obj
        self._sha256 = hashlib.sha256()
        self._md5 = hashlib.md5()
        self.bytes_written = 0

    def write(self, data: bytes | bytearray | memoryview) -> int:
        mv = memoryview(data)
        self._sha256.update(mv)
        self._md5.update(mv)
        written = self._f.write(mv)
        self.bytes_written += written
        return written

    def flush(self) -> None:
        self._f.flush()

    @property
    def sha256_hex(self) -> str:
        return self._sha256.hexdigest()

    @property
    def md5_hex(self) -> str:
        return self._md5.hexdigest()


def write_shard_tar(
    source_root: str | Path,
    shard: ShardInfo,
    shard_files: list[FileEntry],
    dest_tar_path: str | Path,
    byte_progress_cb: Optional[Callable[[int], None]] = None,
) -> ShardInfo:
    """Pack shard_files into an uncompressed PAX TAR at dest_tar_path.

    Computes per-file SHA-256 (mutating each FileEntry.sha256) and full shard SHA-256 + MD5
    in a single streaming pass over disk. Writes to a temporary .part file and atomically renames.
    """
    src_root = Path(source_root)
    dest_path = Path(dest_tar_path)
    dest_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = dest_path.with_suffix(dest_path.suffix + ".part")

    try:
        with open(tmp_path, "wb", buffering=COPY_CHUNK_SIZE) as raw_out:
            hash_writer = _DualHashingWriter(raw_out)
            with tarfile.open(
                fileobj=hash_writer,  # type: ignore[arg-type]
                mode="w|",
                format=tarfile.PAX_FORMAT,
                bufsize=COPY_CHUNK_SIZE,
            ) as tf:
                for entry in shard_files:
                    full_path = src_root / Path(*entry.rel_path.split("/"))
                    try:
                        st = os.stat(full_path)
                    except FileNotFoundError:
                        raise SourceFileMissingError(entry.rel_path, str(full_path))
                    actual_size = int(st.st_size)
                    actual_mtime_ns = int(st.st_mtime_ns)

                    info = tarfile.TarInfo(name=entry.rel_path)
                    info.size = actual_size
                    info.mtime = actual_mtime_ns / 1_000_000_000
                    info.mode = 0o660
                    info.type = tarfile.REGTYPE

                    with open(full_path, "rb", buffering=COPY_CHUNK_SIZE) as fin:
                        reader = _HashingReader(fin, on_bytes=byte_progress_cb)
                        tf.addfile(info, fileobj=reader)  # type: ignore[arg-type]
                        entry.sha256 = reader.hexdigest
                        entry.size = actual_size
                        entry.mtime_ns = actual_mtime_ns

            hash_writer.flush()
            raw_out.flush()
            os.fsync(raw_out.fileno())

        os.replace(tmp_path, dest_path)

        shard.tar_bytes = hash_writer.bytes_written
        shard.sha256 = hash_writer.sha256_hex
        shard.md5 = hash_writer.md5_hex
        return shard
    except BaseException:
        if tmp_path.exists():
            try:
                tmp_path.unlink()
            except OSError:
                pass
        raise


def compute_file_hashes(path: str | Path) -> tuple[str, str, int]:
    """Return (sha256_hex, md5_hex, size_bytes) for a file on disk."""
    sha = hashlib.sha256()
    md5 = hashlib.md5()
    total = 0
    with open(path, "rb", buffering=COPY_CHUNK_SIZE) as f:
        while True:
            chunk = f.read(COPY_CHUNK_SIZE)
            if not chunk:
                break
            sha.update(chunk)
            md5.update(chunk)
            total += len(chunk)
    return sha.hexdigest(), md5.hexdigest(), total


def _safe_target_path(dest_root: Path, member_name: str) -> Path:
    """Resolve member_name under dest_root while rejecting absolute paths or '..' traversal."""
    normalized = member_name.replace("\\", "/").lstrip("/")
    parts = [p for p in normalized.split("/") if p not in ("", ".")]
    if not parts or any(p == ".." for p in parts):
        raise ValueError(f"Unsafe TAR member path rejected: {member_name!r}")
    target = (dest_root / Path(*parts)).resolve()
    root_resolved = dest_root.resolve()
    if root_resolved != target and root_resolved not in target.parents:
        raise ValueError(f"TAR member escapes destination root: {member_name!r}")
    return target


def extract_shard_tar(
    tar_path: str | Path,
    dest_root: str | Path,
    expected_sha256: str = "",
    expected_file_hashes: Optional[dict[str, str]] = None,
    byte_progress_cb: Optional[Callable[[int], None]] = None,
    skip_rel_paths: Optional[set[str]] = None,
) -> tuple[int, int]:
    """Verify shard SHA-256 (if provided) and safely extract all files, preserving mtime.

    Files whose normalized POSIX relative path appears in `skip_rel_paths` are skipped
    without touching any existing file at the destination (used by Merge Mode).

    Returns (extracted_file_count, extracted_bytes).
    """
    tar_p = Path(tar_path)
    dst_root = Path(dest_root)
    dst_root.mkdir(parents=True, exist_ok=True)

    if expected_sha256:
        actual_sha, _, _ = compute_file_hashes(tar_p)
        if actual_sha.lower() != expected_sha256.lower():
            raise ValueError(
                f"Shard checksum mismatch for {tar_p.name}: expected {expected_sha256}, got {actual_sha}"
            )

    file_count = 0
    total_bytes = 0

    with tarfile.open(tar_p, mode="r:*") as tf:
        for member in tf:
            if member.isdir():
                target_dir = _safe_target_path(dst_root, member.name)
                target_dir.mkdir(parents=True, exist_ok=True)
                continue
            if not member.isfile():
                continue

            rel_posix = member.name.replace("\\", "/").lstrip("/")
            if skip_rel_paths and rel_posix in skip_rel_paths:
                continue
            target = _safe_target_path(dst_root, rel_posix)
            target.parent.mkdir(parents=True, exist_ok=True)

            src = tf.extractfile(member)
            if src is None:
                continue

            sha = hashlib.sha256()
            # Short fixed-length temp name avoids exceeding Android/Linux 255-byte NAME_MAX
            # when extracting long UTF-8 filenames (e.g., Devanagari/CJK documents).
            tmp_target = target.parent / f".wa_tmp_{os.getpid()}_{uuid.uuid4().hex[:8]}"
            try:
                with src, open(tmp_target, "wb", buffering=COPY_CHUNK_SIZE) as fout:
                    while True:
                        chunk = src.read(COPY_CHUNK_SIZE)
                        if not chunk:
                            break
                        fout.write(chunk)
                        sha.update(chunk)
                        total_bytes += len(chunk)
                        if byte_progress_cb:
                            byte_progress_cb(len(chunk))

                if expected_file_hashes and rel_posix in expected_file_hashes:
                    exp = expected_file_hashes[rel_posix]
                    if exp and sha.hexdigest().lower() != exp.lower():
                        raise ValueError(
                            f"Extracted file SHA-256 mismatch for {rel_posix}: expected {exp}, got {sha.hexdigest()}"
                        )

                os.replace(tmp_target, target)
                # Preserve modification time (best-effort on Android FUSE)
                if member.mtime:
                    try:
                        os.utime(target, (member.mtime, member.mtime))
                    except OSError:
                        pass
                file_count += 1
            except BaseException:
                if tmp_target.exists():
                    try:
                        tmp_target.unlink()
                    except OSError:
                        pass
                raise

    return file_count, total_bytes
