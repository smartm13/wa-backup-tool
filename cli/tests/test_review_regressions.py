"""Regression tests covering every real gap identified during code review."""

from __future__ import annotations

import io
import json
import os
import subprocess
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

from wa_backup.__main__ import main
from wa_backup.adb_fallback import generate_adb_move_script
from wa_backup.db import JobStore
from wa_backup.engine import BackupOrchestrator
from wa_backup.models import FileEntry, ShardInfo
from wa_backup.providers import (
    GoogleDriveRcloneProvider,
    LocalFileSystemProvider,
    StorageProviderError,
)
from wa_backup.scanner import (
    DEFAULT_WHATSAPP_BUSINESS_DEST,
    DEFAULT_WHATSAPP_DEST,
    default_dest_for_variant,
    scan_whatsapp_folder,
)
from wa_backup.tar_engine import (
    SourceFileMissingError,
    extract_shard_tar,
    write_shard_tar,
)


class TestReviewRegressions(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.base = Path(self.tmp.name)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def _make_sample_tree(self) -> Path:
        src = self.base / "src" / "WhatsApp"
        for rel in (
            "Databases/msgstore.db.crypt15",
            "Media/Images/a.jpg",
            "Media/Video/b.mp4",
            "Media/Video/c.mp4",
        ):
            p = src / Path(*rel.split("/"))
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_bytes(rel.encode() * 500)
        return src

    def test_1_unreadable_dir_is_recorded_and_blocks_backup(self) -> None:
        src = self._make_sample_tree()
        real_scandir = os.scandir

        def deny_video(path="."):
            if str(path).endswith("Video"):
                raise PermissionError(13, "Permission denied", str(path))
            return real_scandir(path)

        with patch("os.scandir", deny_video):
            scan = scan_whatsapp_folder(str(src))

        self.assertTrue(scan.has_errors)
        self.assertEqual(len(scan.errors), 1)
        self.assertIn("Video", scan.errors[0])

        store = JobStore(self.base / "state1" / "jobs.db")
        orch = BackupOrchestrator(store, self.base / "scratch1")
        with self.assertRaises(RuntimeError) as ctx:
            orch.create_job(scan, LocalFileSystemProvider(), str(self.base / "master1"), "dev")
        self.assertIn("lossless", str(ctx.exception).lower())

    def test_2_missing_remote_shard_blocks_complete_and_repairs_on_resume(self) -> None:
        src = self._make_sample_tree()
        store = JobStore(self.base / "state2" / "jobs.db")
        orch = BackupOrchestrator(store, self.base / "scratch2")
        prov = LocalFileSystemProvider()
        master = self.base / "master2"

        scan = scan_whatsapp_folder(str(src))
        job = orch.create_job(scan, prov, str(master), "dev", target_shard_bytes=10_000)

        deleted_once = [False]

        def sabotage_before_finalize(ev) -> None:
            if ev.phase == "FINALIZING" and not deleted_once[0]:
                deleted_once[0] = True
                for t in master.rglob("shard_0000.tar"):
                    t.unlink()

        with self.assertRaises(RuntimeError) as ctx:
            orch.run_job(job.job_id, prov, progress_cb=sabotage_before_finalize)
        self.assertIn("shard_0000.tar", str(ctx.exception))

        # Must NOT be listed as COMPLETE!
        backups = prov.list_backups(str(master))
        self.assertEqual(backups[0].state, "IN_PROGRESS")

        # shard_0000.tar must have been reset to PENDING so Resume repairs it cleanly!
        shards_after = dict((s.filename, st) for s, st in store.get_shards(job.job_id))
        self.assertEqual(shards_after["shard_0000.tar"], "PENDING")

        repaired = orch.run_job(job.job_id, prov)
        self.assertEqual(repaired.status, "COMPLETED")
        self.assertEqual(prov.list_backups(str(master))[0].state, "COMPLETE")

    def test_3_gdrive_md5_command_failure_raises(self) -> None:
        f = self.base / "x.tar"
        f.write_bytes(b"abc")
        prov = GoogleDriveRcloneProvider("gdrive")
        failed = subprocess.CompletedProcess([], 1, stdout="", stderr="network error")
        with (
            patch.object(prov, "_run_with_progress"),
            patch.object(prov, "_run", return_value=failed),
        ):
            with self.assertRaises(StorageProviderError) as ctx:
                prov.upload_file(f, "a/x.tar", expected_md5="deadbeef")
            self.assertIn("network error", str(ctx.exception))

    def test_4_gdrive_auth_error_propagates_instead_of_empty_list(self) -> None:
        prov = GoogleDriveRcloneProvider("gdrive")
        failed = subprocess.CompletedProcess([], 1, stdout="", stderr="invalid_grant: token expired")
        with patch.object(prov, "_run", return_value=failed):
            with self.assertRaises(StorageProviderError) as ctx:
                prov.list_backups("WhatsAppBackups")
            self.assertIn("invalid_grant", str(ctx.exception))

    def test_5_gdrive_verify_remote_shards_catches_missing_and_md5_mismatch(self) -> None:
        prov = GoogleDriveRcloneProvider("gdrive")
        lsjson_out = json.dumps(
            [{"Name": "shard_0000.tar", "Size": 512, "Hashes": {"md5": "badmd5"}}]
        )
        ok_proc = subprocess.CompletedProcess([], 0, stdout=lsjson_out, stderr="")
        shards = [
            ShardInfo(0, "shard_0000.tar", 1, 100, tar_bytes=512, md5="goodmd5"),
            ShardInfo(1, "shard_0001.tar", 1, 100, tar_bytes=512, md5="othermd5"),
        ]
        with patch.object(prov, "_run", return_value=ok_proc):
            ok, errors = prov.verify_remote_shards("WhatsAppBackups/WA_1/shards", shards)
            self.assertFalse(ok)
            self.assertEqual(len(errors), 2)
            self.assertTrue(any("MD5 mismatch" in e for e in errors))
            self.assertTrue(any("Missing shard" in e for e in errors))

    def test_6_long_utf8_filename_extracts_under_255_byte_name_max(self) -> None:
        # 82 Devanagari chars * 3 bytes + 4 bytes ('.pdf') = 250 bytes (fits Linux/Android NAME_MAX=255)
        long_name = "\u0939" * 82 + ".pdf"
        self.assertEqual(len(long_name.encode("utf-8")), 250)

        src = self.base / "long_src"
        src.mkdir()
        (src / long_name).write_bytes(b"pdf-content")
        sh = ShardInfo(0, "shard_0000.tar", 1, 11)
        tar_path = self.base / "long.tar"
        write_shard_tar(src, sh, [FileEntry(long_name, 11, 0)], tar_path)

        real_open = open

        def strict_name_max_open(file, *args, **kwargs):
            if isinstance(file, (str, Path)) and len(Path(file).name.encode("utf-8")) > 255:
                raise OSError(36, "File name too long", str(file))
            return real_open(file, *args, **kwargs)

        with patch("builtins.open", strict_name_max_open):
            count, nbytes = extract_shard_tar(tar_path, self.base / "long_out", expected_sha256=sh.sha256)
        self.assertEqual(count, 1)
        self.assertEqual(nbytes, 11)
        self.assertEqual((self.base / "long_out" / long_name).read_bytes(), b"pdf-content")

    def test_7_deleted_source_file_raises_typed_error(self) -> None:
        src = self._make_sample_tree()
        store = JobStore(self.base / "state7" / "jobs.db")
        orch = BackupOrchestrator(store, self.base / "scratch7")
        prov = LocalFileSystemProvider()
        scan = scan_whatsapp_folder(str(src))
        job = orch.create_job(scan, prov, str(self.base / "master7"), "dev", target_shard_bytes=10_000)

        (src / "Media" / "Video" / "b.mp4").unlink()
        with self.assertRaises(SourceFileMissingError) as ctx:
            orch.run_job(job.job_id, prov)
        self.assertEqual(ctx.exception.rel_path, "Media/Video/b.mp4")

    def test_8_whatsapp_business_variant_destination(self) -> None:
        self.assertEqual(default_dest_for_variant("com.whatsapp"), DEFAULT_WHATSAPP_DEST)
        self.assertEqual(default_dest_for_variant("com.whatsapp.w4b"), DEFAULT_WHATSAPP_BUSINESS_DEST)

    def test_9_adb_script_has_no_powershell_date_expansion_and_safe_backup_path(self) -> None:
        script = generate_adb_move_script(
            staging_whatsapp_dir="/sdcard/Download/wa-backup-staging/WA_1/WhatsApp",
            expected_file_count=42,
            timestamp_tag="20261231_210000",
        )
        self.assertNotIn("$(date", script)
        self.assertIn("/sdcard/Download/WhatsApp.old_20261231_210000", script)

    def test_10_ctrl_c_at_menu_exits_cleanly(self) -> None:
        with (
            patch("builtins.input", side_effect=KeyboardInterrupt),
            patch("wa_backup.ui.JobStore", lambda: JobStore(self.base / "j10.db")),
            redirect_stdout(io.StringIO()),
        ):
            rc = main([])
        self.assertEqual(rc, 130)


if __name__ == "__main__":
    unittest.main()
