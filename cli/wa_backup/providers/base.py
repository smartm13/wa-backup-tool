"""StorageProvider abstraction shared by Local FS and Google Drive (rclone) backends."""

from __future__ import annotations

import json
from abc import ABC, abstractmethod
from pathlib import Path
from typing import Any, Callable, Optional

from ..models import BackupSummary, ShardInfo, SpaceCheck


class StorageProviderError(RuntimeError):
    """Raised when a storage backend fails due to auth, network, quota, or I/O errors."""


class StorageProvider(ABC):
    provider_type: str = "base"

    @property
    @abstractmethod
    def display_name(self) -> str:
        """Human-readable label for this storage provider."""

    @abstractmethod
    def config_dict(self) -> dict[str, Any]:
        """Return JSON-serializable configuration so interrupted jobs can reconstruct this provider."""

    @abstractmethod
    def join(self, base: str, *parts: str) -> str:
        """Join path components using the provider's path convention."""

    @abstractmethod
    def ensure_dir(self, remote_dir: str) -> None:
        """Create remote_dir (and parents) if it does not exist."""

    @abstractmethod
    def list_dirs(self, remote_dir: str) -> list[str]:
        """Return sorted list of immediate subdirectory names inside remote_dir."""

    @abstractmethod
    def exists(self, remote_path: str) -> bool:
        """Return True if remote_path exists."""

    @abstractmethod
    def upload_file(
        self,
        local_path: str | Path,
        remote_path: str,
        expected_md5: str = "",
        progress_cb: Optional[Callable[[str], None]] = None,
    ) -> None:
        """Upload a local file to remote_path (with verification if supported)."""

    @abstractmethod
    def download_file(
        self,
        remote_path: str,
        local_path: str | Path,
        progress_cb: Optional[Callable[[str], None]] = None,
    ) -> None:
        """Download remote_path to local_path (resumable where supported)."""

    @abstractmethod
    def write_bytes(self, remote_path: str, data: bytes) -> None:
        """Write small metadata payload (e.g., manifest.json, status.json) atomically."""

    @abstractmethod
    def read_bytes(self, remote_path: str) -> Optional[bytes]:
        """Read small metadata payload, returning None if not found."""

    @abstractmethod
    def check_space(self, remote_dir: str, required_bytes: int) -> SpaceCheck:
        """Inspect available free space at remote_dir vs required_bytes."""

    @abstractmethod
    def verify_remote_shards(
        self,
        shards_dir: str,
        shards: list[ShardInfo],
    ) -> tuple[bool, list[str]]:
        """Verify every shard exists in shards_dir with exact expected size (and MD5 when available).

        Returns (all_ok, list_of_error_messages).
        """

    def direct_local_path(self, remote_path: str) -> Optional[Path]:
        """If this provider writes directly to local disk, return its Path to avoid double copying."""
        return None

    def write_json(self, remote_path: str, payload: dict[str, Any]) -> None:
        raw = json.dumps(payload, indent=2, ensure_ascii=False).encode("utf-8")
        self.write_bytes(remote_path, raw)

    def read_json(self, remote_path: str) -> Optional[dict[str, Any]]:
        raw = self.read_bytes(remote_path)
        if raw is None:
            return None
        return json.loads(raw.decode("utf-8"))

    def list_backups(self, master_dir: str) -> list[BackupSummary]:
        """Scan master_dir for WA backup folders and classify COMPLETE vs IN_PROGRESS.

        Propagates StorageProviderError (e.g., expired OAuth token or network failure)
        rather than silently pretending no backups exist.
        """
        backups: list[BackupSummary] = []
        subdirs = self.list_dirs(master_dir)

        for name in sorted(subdirs, reverse=True):
            folder = self.join(master_dir, name)
            status_doc = self.read_json(self.join(folder, "status.json"))
            manifest_doc = self.read_json(self.join(folder, "manifest.json"))

            if status_doc is None and manifest_doc is None:
                continue

            variant = (
                (status_doc or {}).get("whatsapp_variant")
                or (manifest_doc or {}).get("whatsapp_variant")
                or "com.whatsapp"
            )
            largest_shard = 0
            if manifest_doc:
                for s in manifest_doc.get("shards", []):
                    sz = int(s.get("tar_bytes") or s.get("raw_bytes") or 0)
                    if sz > largest_shard:
                        largest_shard = sz

            if status_doc and status_doc.get("state") == "COMPLETE":
                state = "COMPLETE"
                if manifest_doc:
                    if (
                        manifest_doc.get("backup_id") != status_doc.get("backup_id")
                        or len(manifest_doc.get("shards", [])) != int(status_doc.get("shard_count", -1))
                    ):
                        state = "CORRUPT"
                backups.append(
                    BackupSummary(
                        backup_id=status_doc.get("backup_id", name),
                        remote_folder=folder,
                        state=state,
                        source_device=status_doc.get("source_device", ""),
                        whatsapp_variant=variant,
                        completed_at=status_doc.get("completed_at", ""),
                        created_at=(manifest_doc or {}).get("created_at", ""),
                        total_files=int(status_doc.get("total_files", 0)),
                        total_bytes=int(status_doc.get("total_bytes", 0)),
                        shard_count=int(status_doc.get("shard_count", 0)),
                        largest_shard_bytes=largest_shard,
                        latest_msgstore_mtime=status_doc.get("latest_msgstore_mtime", ""),
                        manifest_sha256=status_doc.get("manifest_sha256", ""),
                    )
                )
            elif manifest_doc:
                msg = manifest_doc.get("latest_msgstore") or {}
                backups.append(
                    BackupSummary(
                        backup_id=manifest_doc.get("backup_id", name),
                        remote_folder=folder,
                        state="IN_PROGRESS",
                        source_device=manifest_doc.get("source_device", ""),
                        whatsapp_variant=variant,
                        created_at=manifest_doc.get("created_at", ""),
                        total_files=int(manifest_doc.get("total_files", 0)),
                        total_bytes=int(manifest_doc.get("total_bytes", 0)),
                        shard_count=len(manifest_doc.get("shards", [])),
                        largest_shard_bytes=largest_shard,
                        latest_msgstore_mtime=msg.get("mtime_iso", ""),
                    )
                )
            else:
                backups.append(
                    BackupSummary(
                        backup_id=name,
                        remote_folder=folder,
                        state="IN_PROGRESS",
                        whatsapp_variant=variant,
                    )
                )
        return backups
