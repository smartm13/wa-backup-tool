"""Tests for pipelined parallel upload/download engine, worker auto-scaling, and resume recovery."""

from __future__ import annotations

import shutil
import tempfile
import threading
import time
import unittest
from pathlib import Path
from typing import Any, Callable, Optional
from unittest.mock import patch

from wa_backup.db import JobStore
from wa_backup.engine import (
    BackupOrchestrator,
    RestoreOrchestrator,
    choose_worker_count,
)
from wa_backup.models import ShardInfo, SpaceCheck
from wa_backup.providers import LocalFileSystemProvider, StorageProvider
from wa_backup.scanner import scan_whatsapp_folder
from wa_backup.tar_engine import compute_file_hashes


class SimulatedRemoteProvider(StorageProvider):
    """Remote-like provider (direct_local_path=None) backed by a temp folder with artificial delay."""

    provider_type = "gdrive"

    def __init__(self, backing_root: Path, delay_s: float = 0.08, fail_shard_once: str = ""):
        self.backing_root = backing_root
        self.delay_s = delay_s
        self.fail_shard_once = fail_shard_once
        self._failed_already = False
        self._lock = threading.Lock()
        self.in_flight = 0
        self.max_in_flight = 0

    @property
    def display_name(self) -> str:
        return "Simulated Remote"

    def config_dict(self) -> dict[str, Any]:
        return {"remote_name": "sim"}

    def join(self, base: str, *parts: str) -> str:
        segs = [base.strip("/")] if base.strip("/") else []
        for p in parts:
            s = p.strip("/")
            if s:
                segs.append(s)
        return "/".join(segs)

    def _to_path(self, remote_path: str) -> Path:
        return self.backing_root / Path(*[p for p in remote_path.split("/") if p])

    def ensure_dir(self, remote_dir: str) -> None:
        self._to_path(remote_dir).mkdir(parents=True, exist_ok=True)

    def list_dirs(self, remote_dir: str) -> list[str]:
        p = self._to_path(remote_dir)
        if not p.is_dir():
            return []
        return sorted(c.name for c in p.iterdir() if c.is_dir())

    def exists(self, remote_path: str) -> bool:
        return self._to_path(remote_path).exists()

    def upload_file(
        self,
        local_path: str | Path,
        remote_path: str,
        expected_md5: str = "",
        progress_cb: Optional[Callable[[str], None]] = None,
    ) -> None:
        with self._lock:
            self.in_flight += 1
            if self.in_flight > self.max_in_flight:
                self.max_in_flight = self.in_flight
            should_fail = (
                bool(self.fail_shard_once)
                and remote_path.endswith(self.fail_shard_once)
                and not self._failed_already
            )
            if should_fail:
                self._failed_already = True
        try:
            time.sleep(self.delay_s)
            if should_fail:
                raise RuntimeError(f"Simulated network drop on {self.fail_shard_once}")
            dst = self._to_path(remote_path)
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(local_path, dst)
            if progress_cb:
                progress_cb("100%, 20 MiB/s")
        finally:
            with self._lock:
                self.in_flight -= 1

    def download_file(
        self,
        remote_path: str,
        local_path: str | Path,
        progress_cb: Optional[Callable[[str], None]] = None,
    ) -> None:
        with self._lock:
            self.in_flight += 1
            if self.in_flight > self.max_in_flight:
                self.max_in_flight = self.in_flight
        try:
            time.sleep(self.delay_s)
            dst = Path(local_path)
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(self._to_path(remote_path), dst)
            if progress_cb:
                progress_cb("100%, 25 MiB/s")
        finally:
            with self._lock:
                self.in_flight -= 1

    def write_bytes(self, remote_path: str, data: bytes) -> None:
        dst = self._to_path(remote_path)
        dst.parent.mkdir(parents=True, exist_ok=True)
        dst.write_bytes(data)

    def read_bytes(self, remote_path: str) -> Optional[bytes]:
        p = self._to_path(remote_path)
        return p.read_bytes() if p.is_file() else None

    def check_space(self, remote_dir: str, required_bytes: int) -> SpaceCheck:
        return SpaceCheck(remote_dir, required_bytes, 10**12, 10**12, True)

    def verify_remote_shards(self, shards_dir: str, shards: list[ShardInfo]) -> tuple[bool, list[str]]:
        base = self._to_path(shards_dir)
        errors: list[str] = []
        for s in shards:
            p = base / s.filename
            if not p.is_file():
                errors.append(f"Missing {s.filename}")
                continue
            _, actual_md5, actual_size = compute_file_hashes(p)
            if s.tar_bytes and actual_size != s.tar_bytes:
                errors.append(f"Size mismatch {s.filename}")
            elif s.md5 and actual_md5.lower() != s.md5.lower():
                errors.append(f"MD5 mismatch {s.filename}")
        return (len(errors) == 0), errors


class TestParallelPipeline(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.base = Path(self.tmp.name)
        self.src = self.base / "WhatsApp"
        (self.src / "Databases").mkdir(parents=True)
        (self.src / "Media").mkdir(parents=True)
        (self.src / "Databases" / "msgstore.db.crypt15").write_bytes(b"D" * 15_000)
        for i in range(10):
            (self.src / "Media" / f"vid_{i:02d}.mp4").write_bytes(bytes([i + 1]) * 18_000)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_parallel_upload_and_parallel_restore_concurrency_and_lossless(self) -> None:
        store = JobStore(self.base / "jobs.db")
        scratch = self.base / "scratch"
        remote = SimulatedRemoteProvider(self.base / "remote", delay_s=0.1)

        scan = scan_whatsapp_folder(str(self.src))
        up_orch = BackupOrchestrator(store, scratch_root=scratch)
        job = up_orch.create_job(scan, remote, "WhatsAppBackups", "Nord", target_shard_bytes=20_000)
        self.assertGreaterEqual(job.total_shards, 6)

        done_up = up_orch.run_job(job.job_id, provider=remote, max_workers=3)
        self.assertEqual(done_up.status, "COMPLETED")
        self.assertGreaterEqual(remote.max_in_flight, 2, "Expected >=2 concurrent shard uploads")
        self.assertFalse((scratch / job.job_id).exists(), "Scratch dir should be cleaned up")

        backups = remote.list_backups("WhatsAppBackups")
        self.assertEqual(len(backups), 1)
        self.assertEqual(backups[0].state, "COMPLETE")

        # Now test parallel pipelined restore!
        remote.max_in_flight = 0
        dst = self.base / "RestoredWhatsApp"
        dn_orch = RestoreOrchestrator(store, scratch_root=scratch)
        dn_job = dn_orch.create_job(backups[0], remote, "WhatsAppBackups", str(dst))
        done_dn, report = dn_orch.run_job(dn_job.job_id, provider=remote, max_workers=3)

        self.assertEqual(done_dn.status, "COMPLETED")
        self.assertTrue(report["ok"])
        self.assertGreaterEqual(remote.max_in_flight, 2, "Expected >=2 concurrent shard downloads")

        for f in scan.files:
            self.assertEqual(
                (self.src / Path(*f.rel_path.split("/"))).read_bytes(),
                (dst / Path(*f.rel_path.split("/"))).read_bytes(),
            )

    def test_auto_scaling_default_mode_shuts_down_cleanly(self) -> None:
        """Verify default max_workers=None (desired < max_packers / max_transfers) completes cleanly."""
        store = JobStore(self.base / "jobs_auto.db")
        scratch = self.base / "scratch_auto"
        remote = SimulatedRemoteProvider(self.base / "remote_auto", delay_s=0.04)

        scan = scan_whatsapp_folder(str(self.src))
        up_orch = BackupOrchestrator(store, scratch_root=scratch)
        job = up_orch.create_job(scan, remote, "WhatsAppBackups", "Nord", target_shard_bytes=20_000)

        done_up = up_orch.run_job(job.job_id, provider=remote, max_workers=None)
        self.assertEqual(done_up.status, "COMPLETED")

        backups = remote.list_backups("WhatsAppBackups")
        dn_orch = RestoreOrchestrator(store, scratch_root=scratch)
        dn_job = dn_orch.create_job(backups[0], remote, "WhatsAppBackups", str(self.base / "auto_dst"))
        done_dn, report = dn_orch.run_job(dn_job.job_id, provider=remote, max_workers=None)
        self.assertEqual(done_dn.status, "COMPLETED")
        self.assertTrue(report["ok"])

    def test_parallel_upload_failure_and_resume_recovery(self) -> None:
        store = JobStore(self.base / "jobs2.db")
        scratch = self.base / "scratch2"
        remote = SimulatedRemoteProvider(self.base / "remote2", delay_s=0.05, fail_shard_once="shard_0003.tar")

        scan = scan_whatsapp_folder(str(self.src))
        up_orch = BackupOrchestrator(store, scratch_root=scratch)
        job = up_orch.create_job(scan, remote, "WhatsAppBackups", "Nord", target_shard_bytes=20_000)

        with self.assertRaises(RuntimeError):
            up_orch.run_job(job.job_id, provider=remote, max_workers=3)

        failed = store.get_job(job.job_id)
        assert failed is not None
        self.assertEqual(failed.status, "FAILED")
        # Not marked COMPLETE yet!
        self.assertEqual(remote.list_backups("WhatsAppBackups")[0].state, "IN_PROGRESS")

        # Resume should succeed without redoing already completed shards
        resumed = up_orch.run_job(job.job_id, provider=remote, max_workers=3)
        self.assertEqual(resumed.status, "COMPLETED")
        self.assertEqual(remote.list_backups("WhatsAppBackups")[0].state, "COMPLETE")

    def test_choose_worker_count_scales_with_free_space(self) -> None:
        local_p = LocalFileSystemProvider()
        self.assertEqual(choose_worker_count(local_p, self.base, 256 * 1024 * 1024), 1)

        remote_p = SimulatedRemoteProvider(self.base / "r")
        # 20 GiB free -> 3 workers
        with patch("wa_backup.engine.check_local_space", return_value=SpaceCheck("", 1, 20 * 1024**3, 100 * 1024**3, True)):
            self.assertEqual(choose_worker_count(remote_p, self.base, 256 * 1024**2), 3)
        # 1.0 GiB free with 256 MiB shards -> (2+1)*256+200=968MiB fits -> 2 workers
        with patch("wa_backup.engine.check_local_space", return_value=SpaceCheck("", 1, 1024 * 1024**2, 100 * 1024**3, True)):
            self.assertEqual(choose_worker_count(remote_p, self.base, 256 * 1024**2), 2)
        # 600 MiB free -> falls back safely to 1 worker
        with patch("wa_backup.engine.check_local_space", return_value=SpaceCheck("", 1, 600 * 1024**2, 100 * 1024**3, True)):
            self.assertEqual(choose_worker_count(remote_p, self.base, 256 * 1024**2), 1)


if __name__ == "__main__":
    unittest.main()
