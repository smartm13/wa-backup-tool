"""Core data models shared across scanner, TAR engine, DB ledger, and providers."""

from __future__ import annotations

from dataclasses import dataclass, field, asdict
from datetime import datetime, timezone, tzinfo
from typing import Any, Optional


@dataclass
class MsgstoreInfo:
    rel_path: str
    size: int
    mtime_iso: str
    mtime_epoch: float

    def to_dict(self) -> dict[str, Any]:
        return {
            "rel_path": self.rel_path,
            "size": self.size,
            "mtime_iso": self.mtime_iso,
            "mtime_epoch": self.mtime_epoch,
        }

    @classmethod
    def from_dict(cls, data: Optional[dict[str, Any]]) -> Optional["MsgstoreInfo"]:
        if not data:
            return None
        return cls(
            rel_path=data["rel_path"],
            size=int(data["size"]),
            mtime_iso=data["mtime_iso"],
            mtime_epoch=float(data.get("mtime_epoch", 0.0)),
        )


@dataclass
class FileEntry:
    rel_path: str  # POSIX forward-slash relative path inside WhatsApp/
    size: int
    mtime_ns: int
    shard_index: int = -1
    sha256: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "rel_path": self.rel_path,
            "size": self.size,
            "mtime_ns": self.mtime_ns,
            "shard_index": self.shard_index,
            "sha256": self.sha256,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "FileEntry":
        return cls(
            rel_path=data["rel_path"],
            size=int(data["size"]),
            mtime_ns=int(data["mtime_ns"]),
            shard_index=int(data.get("shard_index", -1)),
            sha256=data.get("sha256", ""),
        )


@dataclass
class ShardInfo:
    index: int
    filename: str
    file_count: int
    raw_bytes: int
    tar_bytes: int = 0
    sha256: str = ""
    md5: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "index": self.index,
            "filename": self.filename,
            "file_count": self.file_count,
            "raw_bytes": self.raw_bytes,
            "tar_bytes": self.tar_bytes,
            "sha256": self.sha256,
            "md5": self.md5,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "ShardInfo":
        return cls(
            index=int(data["index"]),
            filename=data["filename"],
            file_count=int(data["file_count"]),
            raw_bytes=int(data["raw_bytes"]),
            tar_bytes=int(data.get("tar_bytes", 0)),
            sha256=data.get("sha256", ""),
            md5=data.get("md5", ""),
        )


@dataclass
class FolderBreakdown:
    name: str
    file_count: int
    total_bytes: int


@dataclass
class ScanResult:
    source_path: str
    variant: str
    files: list[FileEntry]
    empty_dirs: list[str]
    total_dirs: int
    total_bytes: int
    estimated_tar_bytes: int
    breakdown: list[FolderBreakdown]
    latest_msgstore: Optional[MsgstoreInfo]
    errors: list[str] = field(default_factory=list)
    largest_file_bytes: int = 0

    @property
    def total_files(self) -> int:
        return len(self.files)

    @property
    def has_errors(self) -> bool:
        return len(self.errors) > 0


@dataclass
class SpaceCheck:
    target_path: str
    required_bytes: int
    available_bytes: Optional[int]
    total_bytes: Optional[int]
    sufficient: bool
    note: str = ""


@dataclass
class BackupSummary:
    backup_id: str
    remote_folder: str  # Full provider path to the backup folder
    state: str  # COMPLETE | IN_PROGRESS | CORRUPT
    source_device: str = ""
    whatsapp_variant: str = "com.whatsapp"
    completed_at: str = ""
    created_at: str = ""
    total_files: int = 0
    total_bytes: int = 0
    shard_count: int = 0
    largest_shard_bytes: int = 0
    latest_msgstore_mtime: str = ""
    manifest_sha256: str = ""


@dataclass
class JobRecord:
    job_id: str
    job_type: str  # UPLOAD | DOWNLOAD
    status: str  # PLANNING | RUNNING | PAUSED | VERIFYING | COMPLETED | FAILED
    backup_id: str
    provider_type: str  # local | gdrive
    provider_config_json: str
    remote_master_path: str
    remote_backup_path: str
    local_path: str
    source_device: str
    total_files: int
    total_bytes: int
    total_shards: int
    completed_shards: int
    transferred_bytes: int
    created_at: str
    updated_at: str
    error_message: str = ""
    extra_json: str = "{}"


def format_bytes(num_bytes: int | float) -> str:
    """Human-readable binary byte size (e.g., 24.12 GiB)."""
    value = float(num_bytes)
    for unit in ("B", "KiB", "MiB", "GiB", "TiB"):
        if abs(value) < 1024.0 or unit == "TiB":
            if unit == "B":
                return f"{int(value)} B"
            return f"{value:.2f} {unit}"
        value /= 1024.0
    return f"{value:.2f} TiB"


def format_local_timestamp(iso_str: str, target_tz: Optional[tzinfo] = None) -> str:
    """Convert a stored ISO-8601 UTC timestamp string into local human-readable time for display."""
    if not iso_str:
        return "-"
    try:
        cleaned = iso_str.strip()
        if cleaned.endswith("Z"):
            cleaned = cleaned[:-1] + "+00:00"
        dt = datetime.fromisoformat(cleaned)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=timezone.utc)
        local_dt = dt.astimezone(target_tz) if target_tz is not None else dt.astimezone()
        tz_label = local_dt.tzname() or local_dt.strftime("%z")
        return f"{local_dt.strftime('%Y-%m-%d %H:%M:%S')} {tz_label}".strip()
    except Exception:
        return iso_str
