"""Google Drive (and any rclone remote) storage provider using rclone CLI."""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import tempfile
import threading
from pathlib import Path
from typing import Any, Callable, Optional

from ..models import ShardInfo, SpaceCheck
from .base import StorageProvider, StorageProviderError


def is_rclone_installed() -> bool:
    return shutil.which("rclone") is not None


def list_rclone_remotes(drive_only: bool = False) -> list[tuple[str, str]]:
    """Return list of (remote_name_without_colon, remote_type) configured in rclone."""
    if not is_rclone_installed():
        return []
    try:
        out = subprocess.check_output(
            ["rclone", "listremotes", "--long"],
            stderr=subprocess.DEVNULL,
            text=True,
            timeout=10,
        )
    except Exception:
        return []

    remotes: list[tuple[str, str]] = []
    for line in out.splitlines():
        line = line.strip()
        if not line or ":" not in line:
            continue
        name_part, rest = line.split(":", 1)
        rtype = rest.strip()
        if drive_only and rtype.lower() != "drive":
            continue
        remotes.append((name_part.strip(), rtype))
    return remotes


def run_interactive_rclone_setup(remote_name: str = "gdrive") -> bool:
    """Launch rclone interactive config for Google Drive directly on Termux (phone browser OAuth)."""
    if not is_rclone_installed():
        raise RuntimeError("rclone is not installed. Run: pkg install rclone")
    print("\n--- rclone Google Drive Setup ---")
    print("IMPORTANT: Create your own free Google Cloud Desktop OAuth Client ID (takes ~3 min):")
    print("  https://rclone.org/drive/#making-your-own-client-id")
    print("  (rclone's shared client_id is being retired/rate-limited; use the SAME client_id on both phones!)")
    print("\nRecommended answers when prompted by rclone:")
    print(f"  1) n (New remote) -> name: {remote_name}")
    print("  2) Storage: drive (Google Drive)")
    print("  3) client_id / client_secret: paste YOUR Google Cloud Desktop OAuth credentials")
    print("  4) scope: 1 (drive - REQUIRED if you want to browse existing Drive folders)")
    print("            or 3 (drive.file - only sees folders created inside this tool with same client_id)")
    print("  5) Edit advanced config? -> n")
    print("  6) Use web browser to automatically authenticate? -> y")
    print("     (Open the http://127.0.0.1:53682/auth link in Chrome on your phone!)")
    print("  7) Configure as Shared Drive? -> n  |  Keep remote? -> y  |  Quit? -> q\n")
    proc = subprocess.run(["rclone", "config"])
    return proc.returncode == 0


class GoogleDriveRcloneProvider(StorageProvider):
    """Resumable Google Drive backend powered by rclone.

    Path convention: remote paths are slash-separated relative to the rclone remote root
    (e.g., 'WhatsAppBackups' or 'Backups/WhatsApp'). Empty string '' represents My Drive root.
    """

    provider_type = "gdrive"

    def __init__(
        self,
        remote_name: str,
        chunk_size: str = "64M",
        retries: int = 5,
        low_level_retries: int = 10,
    ):
        self.remote_name = remote_name.rstrip(":")
        self.chunk_size = chunk_size
        self.retries = retries
        self.low_level_retries = low_level_retries
        self._proc_lock = threading.Lock()
        self._active_procs: set[subprocess.Popen] = set()

    def terminate_active_transfers(self) -> None:
        """Terminate any in-flight rclone subprocesses promptly on user pause/cancel."""
        with self._proc_lock:
            procs = list(self._active_procs)
        for p in procs:
            try:
                p.terminate()
            except OSError:
                pass

    @property
    def display_name(self) -> str:
        return f"Google Drive (rclone remote '{self.remote_name}:')"

    def config_dict(self) -> dict[str, Any]:
        return {
            "remote_name": self.remote_name,
            "chunk_size": self.chunk_size,
            "retries": self.retries,
            "low_level_retries": self.low_level_retries,
        }

    def _spec(self, remote_path: str) -> str:
        cleaned = remote_path.strip("/")
        return f"{self.remote_name}:{cleaned}"

    def join(self, base: str, *parts: str) -> str:
        segs = [base.strip("/")] if base.strip("/") else []
        for p in parts:
            s = p.strip("/")
            if s:
                segs.append(s)
        return "/".join(segs)

    def _common_flags(self) -> list[str]:
        return [
            "--drive-chunk-size",
            self.chunk_size,
            "--retries",
            str(self.retries),
            "--low-level-retries",
            str(self.low_level_retries),
            "--contimeout",
            "30s",
        ]

    def _run(self, args: list[str], capture: bool = True, check: bool = True) -> subprocess.CompletedProcess:
        cmd = ["rclone", *args]
        if capture:
            res = subprocess.run(cmd, capture_output=True, text=True, check=False)
            if check and res.returncode != 0:
                detail = (res.stderr or res.stdout or f"exit code {res.returncode}").strip()
                raise StorageProviderError(f"rclone {' '.join(args[:2])} failed: {detail}")
            return res
        res = subprocess.run(cmd, check=False)
        if check and res.returncode != 0:
            raise StorageProviderError(f"rclone {' '.join(args[:2])} failed with exit code {res.returncode}")
        return res

    @staticmethod
    def _is_not_found_error(stderr: str) -> bool:
        low = stderr.lower()
        return (
            "directory not found" in low
            or "object not found" in low
            or "file not found" in low
            or "not found" in low
        )

    def ensure_dir(self, remote_dir: str) -> None:
        if not remote_dir.strip("/"):
            return
        self._run(["mkdir", self._spec(remote_dir), *self._common_flags()])

    def list_dirs(self, remote_dir: str) -> list[str]:
        res = self._run(
            ["lsf", "--dirs-only", self._spec(remote_dir), *self._common_flags()],
            capture=True,
            check=False,
        )
        if res.returncode != 0:
            if self._is_not_found_error(res.stderr or ""):
                return []
            detail = (res.stderr or res.stdout or f"exit {res.returncode}").strip()
            raise StorageProviderError(
                f"Failed to list folders in {self._spec(remote_dir)} (check Google Drive login/network): {detail}"
            )
        dirs = [line.strip().rstrip("/") for line in res.stdout.splitlines() if line.strip()]
        return sorted(dirs)

    def exists(self, remote_path: str) -> bool:
        res = self._run(
            ["lsf", self._spec(remote_path), "--max-depth", "1", *self._common_flags()],
            capture=True,
            check=False,
        )
        return res.returncode == 0 and bool(res.stdout.strip())

    def _run_with_progress(
        self,
        args: list[str],
        progress_cb: Optional[Callable[[str], None]] = None,
    ) -> None:
        cmd = [
            "rclone",
            *args,
            *self._common_flags(),
            "--stats",
            "1s",
            "--stats-one-line",
            "-v",
        ]
        proc = subprocess.Popen(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            bufsize=1,
        )
        with self._proc_lock:
            self._active_procs.add(proc)
        last_lines: list[str] = []
        try:
            assert proc.stdout is not None
            for raw_line in proc.stdout:
                line = raw_line.strip()
                if not line:
                    continue
                last_lines.append(line)
                if len(last_lines) > 20:
                    last_lines.pop(0)
                if progress_cb and ("%" in line or "Transferred:" in line or "/s" in line):
                    progress_cb(line)
            rc = proc.wait()
        finally:
            with self._proc_lock:
                self._active_procs.discard(proc)
        if rc != 0:
            tail = "\n".join(last_lines[-8:])
            raise StorageProviderError(f"rclone failed (exit {rc}):\n{tail}")

    def upload_file(
        self,
        local_path: str | Path,
        remote_path: str,
        expected_md5: str = "",
        progress_cb: Optional[Callable[[str], None]] = None,
    ) -> None:
        self._run_with_progress(
            ["copyto", str(local_path), self._spec(remote_path), "--checksum"],
            progress_cb=progress_cb,
        )
        if expected_md5:
            res = self._run(
                ["md5sum", self._spec(remote_path), *self._common_flags()],
                capture=True,
                check=False,
            )
            if res.returncode != 0 or not res.stdout.strip():
                detail = (res.stderr or res.stdout or f"exit {res.returncode}").strip()
                raise StorageProviderError(
                    f"Could not verify Google Drive MD5 for {remote_path}: {detail}"
                )
            remote_md5 = res.stdout.strip().split()[0].lower()
            if remote_md5 != expected_md5.lower():
                raise StorageProviderError(
                    f"Google Drive MD5 mismatch for {remote_path}: expected {expected_md5}, got {remote_md5}"
                )

    def download_file(
        self,
        remote_path: str,
        local_path: str | Path,
        progress_cb: Optional[Callable[[str], None]] = None,
    ) -> None:
        dst = Path(local_path)
        dst.parent.mkdir(parents=True, exist_ok=True)
        self._run_with_progress(
            ["copyto", self._spec(remote_path), str(dst), "--partial-suffix", ".part"],
            progress_cb=progress_cb,
        )

    def write_bytes(self, remote_path: str, data: bytes) -> None:
        fd, tmp_name = tempfile.mkstemp(prefix="wa_meta_", suffix=".json")
        try:
            with os.fdopen(fd, "wb") as f:
                f.write(data)
            self._run(["copyto", tmp_name, self._spec(remote_path), *self._common_flags()])
        finally:
            try:
                os.unlink(tmp_name)
            except OSError:
                pass

    def read_bytes(self, remote_path: str) -> Optional[bytes]:
        cmd = ["rclone", "cat", self._spec(remote_path), *self._common_flags()]
        res = subprocess.run(cmd, capture_output=True, check=False)
        if res.returncode != 0:
            err_text = res.stderr.decode("utf-8", errors="replace") if res.stderr else ""
            if self._is_not_found_error(err_text):
                return None
            raise StorageProviderError(
                f"Failed to read {self._spec(remote_path)}: {err_text.strip() or f'exit {res.returncode}'}"
            )
        return res.stdout

    def verify_remote_shards(
        self,
        shards_dir: str,
        shards: list[ShardInfo],
    ) -> tuple[bool, list[str]]:
        """Verify all shards exist on Google Drive with matching size and MD5 in one lsjson call."""
        res = self._run(
            ["lsjson", "--files-only", "--hash", self._spec(shards_dir), *self._common_flags()],
            capture=True,
            check=False,
        )
        if res.returncode != 0:
            detail = (res.stderr or res.stdout or f"exit {res.returncode}").strip()
            return False, [f"Could not list remote shards directory {shards_dir}: {detail}"]

        try:
            items = json.loads(res.stdout or "[]")
        except Exception as exc:
            return False, [f"Could not parse rclone lsjson output: {exc}"]

        by_name = {item.get("Name", ""): item for item in items}
        errors: list[str] = []
        for s in shards:
            meta = by_name.get(s.filename)
            if not meta:
                errors.append(f"Missing shard on remote: {s.filename}")
                continue
            remote_size = int(meta.get("Size", -1))
            if s.tar_bytes and remote_size != s.tar_bytes:
                errors.append(
                    f"Remote size mismatch for {s.filename}: expected {s.tar_bytes}, got {remote_size}"
                )
                continue
            hashes = meta.get("Hashes") or {}
            remote_md5 = (hashes.get("md5") or hashes.get("MD5") or "").lower()
            if s.md5 and remote_md5 and remote_md5 != s.md5.lower():
                errors.append(
                    f"Remote MD5 mismatch for {s.filename}: expected {s.md5}, got {remote_md5}"
                )
        return (len(errors) == 0), errors

    def check_space(self, remote_dir: str, required_bytes: int) -> SpaceCheck:
        res = self._run(
            ["about", f"{self.remote_name}:", "--json", *self._common_flags()],
            capture=True,
            check=False,
        )
        if res.returncode != 0 or not res.stdout.strip():
            return SpaceCheck(
                target_path=self._spec(remote_dir),
                required_bytes=required_bytes,
                available_bytes=None,
                total_bytes=None,
                sufficient=True,
                note="Could not query Google Drive quota; proceeding.",
            )
        try:
            info = json.loads(res.stdout)
            free = info.get("free")
            total = info.get("total")
            if free is None:
                return SpaceCheck(
                    target_path=self._spec(remote_dir),
                    required_bytes=required_bytes,
                    available_bytes=None,
                    total_bytes=int(total) if total is not None else None,
                    sufficient=True,
                    note="Google Drive reported unlimited/unspecified free quota.",
                )
            free_i = int(free)
            total_i = int(total) if total is not None else None
            sufficient = free_i >= required_bytes
            return SpaceCheck(
                target_path=self._spec(remote_dir),
                required_bytes=required_bytes,
                available_bytes=free_i,
                total_bytes=total_i,
                sufficient=sufficient,
                note="" if sufficient else "Insufficient Google Drive quota!",
            )
        except Exception as exc:
            return SpaceCheck(
                target_path=self._spec(remote_dir),
                required_bytes=required_bytes,
                available_bytes=None,
                total_bytes=None,
                sufficient=True,
                note=f"Could not parse Drive quota: {exc}",
            )
