"""End-to-end tests: Backup -> Interrupt/Resume -> Atomic status.json -> Restore -> Interrupt/Resume -> Diff."""

from __future__ import annotations

import os
import tempfile
import unittest
from pathlib import Path

from wa_backup.db import JobStore
from wa_backup.engine import BackupOrchestrator, RestoreOrchestrator, verify_restored_files
from wa_backup.providers import LocalFileSystemProvider
from wa_backup.scanner import scan_whatsapp_folder


class TestLocalEndToEnd(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.base = Path(self.tmp.name)
        self.wa_src = self.base / "source_phone" / "WhatsApp"
        self.master = self.base / "master_backups"
        self.wa_dst = self.base / "target_phone" / "WhatsApp"
        self.store = JobStore(self.base / "state" / "jobs.db")
        self.scratch = self.base / "state" / "scratch"

        # Populate realistic WhatsApp tree (including extra legacy dir, .nomedia, empty dir, multi-shards)
        extra_db_dir = "Databases." if os.name == "posix" else "Databases_old"
        (self.wa_src / "Databases").mkdir(parents=True)
        (self.wa_src / extra_db_dir).mkdir(parents=True)
        (self.wa_src / "Backups").mkdir(parents=True)
        (self.wa_src / "Media" / "WhatsApp Images" / "Sent").mkdir(parents=True)
        (self.wa_src / "Media" / "WhatsApp Voice Notes" / "202652").mkdir(parents=True)
        (self.wa_src / "Media" / "WhatsApp Animated Gifs" / "EmptySent").mkdir(parents=True)

        (self.wa_src / "Databases" / "msgstore.db.crypt14").write_bytes(b"DB-HDR" + os_bytes(40_000))
        (self.wa_src / extra_db_dir / "legacy.db").write_bytes(b"legacy-2021")
        (self.wa_src / "Backups" / "chatsettingsbackup.db.crypt14").write_bytes(os_bytes(10_000))
        (self.wa_src / "Media" / "WhatsApp Images" / "Sent" / ".nomedia").write_bytes(b"")
        for i in range(6):
            (self.wa_src / "Media" / "WhatsApp Images" / f"IMG_{i:02d}.jpg").write_bytes(
                os_bytes(35_000, seed=i)
            )
        (self.wa_src / "Media" / "WhatsApp Voice Notes" / "202652" / "PTT-001.opus").write_bytes(
            os_bytes(25_000, seed=99)
        )

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_backup_resume_and_restore_resume_lossless(self) -> None:
        provider = LocalFileSystemProvider()
        scan = scan_whatsapp_folder(str(self.wa_src))
        self.assertEqual(scan.total_files, 11)
        self.assertIn("Media/WhatsApp Animated Gifs/EmptySent", scan.empty_dirs)

        # Target tiny 60 KiB shards so we force multiple shards (~5 shards)
        up_orch = BackupOrchestrator(self.store, scratch_root=self.scratch)
        job = up_orch.create_job(
            scan=scan,
            provider=provider,
            master_dir=str(self.master),
            device_name="OnePlus Nord",
            label="e2e",
            target_shard_bytes=60_000,
        )
        self.assertGreaterEqual(job.total_shards, 4)

        # 1. Simulate Ctrl+C interruption during shard 2
        def interrupt_on_shard_2(ev) -> None:
            if ev.phase == "PACKING" and ev.shard_index == 2:
                raise KeyboardInterrupt()

        with self.assertRaises(KeyboardInterrupt):
            up_orch.run_job(job.job_id, provider=provider, progress_cb=interrupt_on_shard_2)

        paused_job = self.store.get_job(job.job_id)
        assert paused_job is not None
        self.assertEqual(paused_job.status, "PAUSED")
        self.assertEqual(paused_job.completed_shards, 1)

        # Remote listing must show IN_PROGRESS (NOT COMPLETE!)
        mid_backups = provider.list_backups(str(self.master))
        self.assertEqual(len(mid_backups), 1)
        self.assertEqual(mid_backups[0].state, "IN_PROGRESS")

        # 2. Resume upload job to completion
        skipped_shards: list[int] = []

        def track_skip(ev) -> None:
            if ev.phase == "SKIP":
                skipped_shards.append(ev.shard_index)

        done_up = up_orch.run_job(job.job_id, provider=provider, progress_cb=track_skip)
        self.assertEqual(done_up.status, "COMPLETED")
        self.assertEqual(done_up.completed_shards, done_up.total_shards)
        self.assertEqual(skipped_shards, [1])  # Shard 1 (index 0) was skipped on resume!

        # Remote listing now shows COMPLETE
        ready_backups = provider.list_backups(str(self.master))
        self.assertEqual(len(ready_backups), 1)
        self.assertEqual(ready_backups[0].state, "COMPLETE")
        self.assertEqual(ready_backups[0].total_files, 11)

        # 3. Create Restore Job with staging ADB fallback script enabled
        dn_orch = RestoreOrchestrator(self.store, scratch_root=self.scratch)
        dn_job = dn_orch.create_job(
            backup=ready_backups[0],
            provider=provider,
            master_dir=str(self.master),
            local_dest_dir=str(self.wa_dst),
            use_staging_adb=True,
        )

        # Interrupt restore mid-way on shard 3
        def interrupt_restore(ev) -> None:
            if ev.phase == "EXTRACTING" and ev.shard_index == 3:
                raise KeyboardInterrupt()

        with self.assertRaises(KeyboardInterrupt):
            dn_orch.run_job(dn_job.job_id, provider=provider, progress_cb=interrupt_restore)

        paused_dn = self.store.get_job(dn_job.job_id)
        assert paused_dn is not None
        self.assertEqual(paused_dn.status, "PAUSED")
        self.assertEqual(paused_dn.completed_shards, 2)

        # Resume restore to completion
        done_dn, report = dn_orch.run_job(dn_job.job_id, provider=provider)
        self.assertEqual(done_dn.status, "COMPLETED")
        self.assertTrue(report["ok"])
        self.assertEqual(report["verified_files"], 11)

        # ADB fallback move script must exist
        adb_script = Path(report["adb_script_path"])
        self.assertTrue(adb_script.is_file())
        self.assertIn("adb shell", adb_script.read_text(encoding="utf-8"))

        # Deep SHA-256 verification + exact byte-for-byte comparison with original source
        all_files = self.store.get_all_files(done_dn.job_id)
        deep_report = verify_restored_files(self.wa_dst, all_files, deep_sha256=True)
        self.assertTrue(deep_report["ok"])

        for f in all_files:
            orig = (self.wa_src / Path(*f.rel_path.split("/"))).read_bytes()
            restored = (self.wa_dst / Path(*f.rel_path.split("/"))).read_bytes()
            self.assertEqual(orig, restored, f"Byte mismatch on {f.rel_path}")

        # Empty directory was faithfully recreated
        self.assertTrue((self.wa_dst / "Media" / "WhatsApp Animated Gifs" / "EmptySent").is_dir())


def os_bytes(n: int, seed: int = 1) -> bytes:
    """Deterministic pseudo-binary bytes for reproducible tests."""
    pattern = bytes((i * 31 + seed * 17) % 256 for i in range(256))
    return (pattern * ((n // 256) + 1))[:n]


if __name__ == "__main__":
    unittest.main()
