"""Local filesystem storage provider (internal storage, SD card, USB OTG, mounted drives)."""

from __future__ import annotations

import os
import shutil
from pathlib import Path
from typing import Any, Callable, Optional

from ..models import ShardInfo, SpaceCheck
from ..scanner import check_local_space
from ..tar_engine import compute_file_hashes
from .base import StorageProvider, StorageProviderError

COPY_BUF = 1024 * 1024


class LocalFileSystemProvider(StorageProvider):
    provider_type = "local"

    def __init__(self, root_hint: str = ""):
        self.root_hint = root_hint

    @property
    def display_name(self) -> str:
        return "Local File System (Internal / SD / USB OTG)"

    def config_dict(self) -> dict[str, Any]:
        return {"root_hint": self.root_hint}

    def join(self, base: str, *parts: str) -> str:
        return str(Path(base).joinpath(*parts))

    def ensure_dir(self, remote_dir: str) -> None:
        Path(remote_dir).mkdir(parents=True, exist_ok=True)

    def list_dirs(self, remote_dir: str) -> list[str]:
        p = Path(remote_dir)
        if not p.is_dir():
            return []
        result: list[str] = []
        for child in p.iterdir():
            try:
                if child.is_dir():
                    result.append(child.name)
            except OSError:
                continue
        return sorted(result)

    def exists(self, remote_path: str) -> bool:
        return Path(remote_path).exists()

    def direct_local_path(self, remote_path: str) -> Optional[Path]:
        return Path(remote_path)

    def upload_file(
        self,
        local_path: str | Path,
        remote_path: str,
        expected_md5: str = "",
        progress_cb: Optional[Callable[[str], None]] = None,
    ) -> None:
        src = Path(local_path).resolve()
        dst = Path(remote_path).resolve()
        if src == dst:
            return
        dst.parent.mkdir(parents=True, exist_ok=True)
        tmp = dst.with_suffix(dst.suffix + ".part")
        try:
            with open(src, "rb", buffering=COPY_BUF) as fin, open(tmp, "wb", buffering=COPY_BUF) as fout:
                shutil.copyfileobj(fin, fout, length=COPY_BUF)
                fout.flush()
                os.fsync(fout.fileno())
            os.replace(tmp, dst)
        except Exception:
            if tmp.exists():
                try:
                    tmp.unlink()
                except OSError:
                    pass
            raise

    def download_file(
        self,
        remote_path: str,
        local_path: str | Path,
        progress_cb: Optional[Callable[[str], None]] = None,
    ) -> None:
        self.upload_file(remote_path, str(local_path), progress_cb=progress_cb)

    def write_bytes(self, remote_path: str, data: bytes) -> None:
        dst = Path(remote_path)
        dst.parent.mkdir(parents=True, exist_ok=True)
        tmp = dst.with_suffix(dst.suffix + ".part")
        try:
            with open(tmp, "wb") as f:
                f.write(data)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp, dst)
        except Exception:
            if tmp.exists():
                try:
                    tmp.unlink()
                except OSError:
                    pass
            raise

    def read_bytes(self, remote_path: str) -> Optional[bytes]:
        p = Path(remote_path)
        if not p.is_file():
            return None
        return p.read_bytes()

    def check_space(self, remote_dir: str, required_bytes: int) -> SpaceCheck:
        return check_local_space(remote_dir, required_bytes)

    def verify_remote_shards(
        self,
        shards_dir: str,
        shards: list[ShardInfo],
    ) -> tuple[bool, list[str]]:
        errors: list[str] = []
        base = Path(shards_dir)
        for s in shards:
            p = base / s.filename
            if not p.is_file():
                errors.append(f"Missing shard on destination: {s.filename}")
                continue
            actual_size = p.stat().st_size
            if s.tar_bytes and actual_size != s.tar_bytes:
                errors.append(
                    f"Shard size mismatch for {s.filename}: expected {s.tar_bytes}, got {actual_size}"
                )
                continue
            if s.sha256:
                actual_sha, _, _ = compute_file_hashes(p)
                if actual_sha.lower() != s.sha256.lower():
                    errors.append(
                        f"Shard SHA-256 mismatch for {s.filename}: expected {s.sha256}, got {actual_sha}"
                    )
        return (len(errors) == 0), errors
