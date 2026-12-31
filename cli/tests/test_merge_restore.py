"""Unit & E2E tests for Restore Merge Mode (Override by Name / Override by Date + dry-run preview)."""

from __future__ import annotations

import os
import tempfile
import unittest
from pathlib import Path

from wa_backup.db import JobStore
from wa_backup.engine import (
    BackupOrchestrator,
    RestoreOrchestrator,
    analyze_merge_impact,
    load_verified_manifest,
    scan_existing_tree_metadata,
)
from wa_backup.models import FileEntry
from wa_backup.providers.local import LocalFileSystemProvider
from wa_backup.scanner import scan_whatsapp_folder


class TestMergeRestore(unittest.TestCase):
    def test_analyze_merge_impact_both_strategies(self) -> None:
        t0 = 1_700_000_000_000_000_000
        backup_files = [
            FileEntry("Databases/msgstore.db.crypt14", 500, t0, shard_index=0),  # existing is newer
            FileEntry("Media/old_on_phone.jpg", 400, t0 + 10_000_000_000, shard_index=0),  # backup is newer
            FileEntry("Media/same_file.jpg", 300, t0, shard_index=1),  # identical date & size
            FileEntry("Media/same_date_corrupt.jpg", 350, t0, shard_index=1),  # same date, diff size
            FileEntry("Media/only_in_backup.jpg", 600, t0, shard_index=2),  # brand new
        ]
        existing_map = {
            "Databases/msgstore.db.crypt14": (520, t0 + 60_000_000_000),  # newer on device
            "Media/old_on_phone.jpg": (400, t0),  # older on device
            "Media/same_file.jpg": (300, t0 + 500_000_000),  # within 2s tolerance + same size
            "Media/same_date_corrupt.jpg": (100, t0),  # same date, truncated on device
            "Media/only_on_device.jpg": (999, t0),  # untouched device-only file
        }

        imp_name = analyze_merge_impact(existing_map, backup_files, "override_name", total_shards=3)
        self.assertEqual(imp_name.will_add, ["Media/only_in_backup.jpg"])
        self.assertEqual(len(imp_name.will_override), 4)
        self.assertEqual(imp_name.will_skip, [])
        self.assertEqual(imp_name.untouched_existing, ["Media/only_on_device.jpg"])
        self.assertEqual(imp_name.shards_to_download, 3)

        imp_date = analyze_merge_impact(existing_map, backup_files, "override_date", total_shards=3)
        self.assertEqual(imp_date.will_add, ["Media/only_in_backup.jpg"])
        self.assertEqual(imp_date.will_override, ["Media/old_on_phone.jpg", "Media/same_date_corrupt.jpg"])
        self.assertEqual(imp_date.will_skip, ["Databases/msgstore.db.crypt14", "Media/same_file.jpg"])
        self.assertEqual(imp_date.skipped_newer_count, 1)
        self.assertEqual(imp_date.skipped_identical_count, 1)
        self.assertEqual(imp_date.skipped_db_files, ["Databases/msgstore.db.crypt14"])
        self.assertEqual(imp_date.untouched_existing, ["Media/only_on_device.jpg"])
        # Net extra bytes = 600 (new) + max(0, 400-400) + max(0, 350-100) = 850
        self.assertEqual(imp_date.net_extra_bytes, 850)

    def test_e2e_merge_override_by_date_and_by_name(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            src = root / "src_wa"
            master = root / "master"
            dest_date = root / "dest_date"
            dest_name = root / "dest_name"
            store = JobStore(root / "jobs.db")
            prov = LocalFileSystemProvider()

            # Build source backup files with controlled mtimes
            (src / "Databases").mkdir(parents=True)
            (src / "Media").mkdir(parents=True)
            f_db = src / "Databases" / "msgstore.db.crypt14"
            f_older = src / "Media" / "photo_older_on_dest.jpg"
            f_newer = src / "Media" / "photo_newer_on_dest.jpg"
            f_new = src / "Media" / "photo_only_in_backup.jpg"

            f_db.write_bytes(b"BACKUP_DB_CONTENT")
            f_older.write_bytes(b"BACKUP_NEWER_PHOTO")
            f_newer.write_bytes(b"BACKUP_OLDER_PHOTO")
            f_new.write_bytes(b"BRAND_NEW_FROM_BACKUP")

            t_base = 1_700_000_000.0
            os.utime(f_db, (t_base, t_base))
            os.utime(f_older, (t_base + 100, t_base + 100))
            os.utime(f_newer, (t_base, t_base))
            os.utime(f_new, (t_base, t_base))

            # Run backup
            scan = scan_whatsapp_folder(str(src))
            b_orch = BackupOrchestrator(store, scratch_root=root / "scratch")
            b_job = b_orch.create_job(scan, prov, str(master), "TestPhone", "merge_test", target_shard_bytes=1024 * 1024)
            b_orch.run_job(b_job.job_id, provider=prov)

            backups = prov.list_backups(str(master))
            self.assertEqual(len(backups), 1)
            backup = backups[0]
            manifest = load_verified_manifest(backup, prov)
            backup_files = [FileEntry.from_dict(f) for f in manifest["files"]]

            def _seed_existing(target: Path) -> None:
                (target / "Databases").mkdir(parents=True)
                (target / "Media").mkdir(parents=True)
                (target / "Databases" / "msgstore.db.crypt14").write_bytes(b"EXISTING_NEWER_DB")
                os.utime(target / "Databases" / "msgstore.db.crypt14", (t_base + 500, t_base + 500))

                (target / "Media" / "photo_older_on_dest.jpg").write_bytes(b"EXISTING_STALE_PHOTO")
                os.utime(target / "Media" / "photo_older_on_dest.jpg", (t_base - 500, t_base - 500))

                (target / "Media" / "photo_newer_on_dest.jpg").write_bytes(b"EXISTING_NEWER_PHOTO")
                os.utime(target / "Media" / "photo_newer_on_dest.jpg", (t_base + 500, t_base + 500))

                (target / "Media" / "only_on_device.txt").write_bytes(b"KEEP_ME_UNTOUCHED")

            # 1) Override by Date: keeps newer existing files, overwrites older, adds new, preserves device-only
            _seed_existing(dest_date)
            ex_date = scan_existing_tree_metadata(dest_date)
            imp_date = analyze_merge_impact(ex_date, backup_files, "override_date", total_shards=len(manifest["shards"]))
            r_orch = RestoreOrchestrator(store, scratch_root=root / "scratch")
            dj1 = r_orch.create_job(
                backup=backup,
                provider=prov,
                master_dir=str(master),
                local_dest_dir=str(dest_date),
                merge_strategy="override_date",
                skip_rel_paths=imp_date.skip_rel_paths_set,
                preloaded_manifest=manifest,
            )
            _, rep1 = r_orch.run_job(dj1.job_id, provider=prov)
            self.assertTrue(rep1["ok"])
            self.assertEqual((dest_date / "Databases" / "msgstore.db.crypt14").read_bytes(), b"EXISTING_NEWER_DB")
            self.assertEqual((dest_date / "Media" / "photo_newer_on_dest.jpg").read_bytes(), b"EXISTING_NEWER_PHOTO")
            self.assertEqual((dest_date / "Media" / "photo_older_on_dest.jpg").read_bytes(), b"BACKUP_NEWER_PHOTO")
            self.assertEqual((dest_date / "Media" / "photo_only_in_backup.jpg").read_bytes(), b"BRAND_NEW_FROM_BACKUP")
            self.assertEqual((dest_date / "Media" / "only_on_device.txt").read_bytes(), b"KEEP_ME_UNTOUCHED")

            # 2) Override by Name: overwrites ALL matching paths even if existing was newer, preserves device-only
            _seed_existing(dest_name)
            ex_name = scan_existing_tree_metadata(dest_name)
            imp_name = analyze_merge_impact(ex_name, backup_files, "override_name", total_shards=len(manifest["shards"]))
            dj2 = r_orch.create_job(
                backup=backup,
                provider=prov,
                master_dir=str(master),
                local_dest_dir=str(dest_name),
                merge_strategy="override_name",
                skip_rel_paths=imp_name.skip_rel_paths_set,
                preloaded_manifest=manifest,
            )
            _, rep2 = r_orch.run_job(dj2.job_id, provider=prov)
            self.assertTrue(rep2["ok"])
            self.assertEqual((dest_name / "Databases" / "msgstore.db.crypt14").read_bytes(), b"BACKUP_DB_CONTENT")
            self.assertEqual((dest_name / "Media" / "photo_newer_on_dest.jpg").read_bytes(), b"BACKUP_OLDER_PHOTO")
            self.assertEqual((dest_name / "Media" / "photo_older_on_dest.jpg").read_bytes(), b"BACKUP_NEWER_PHOTO")
            self.assertEqual((dest_name / "Media" / "photo_only_in_backup.jpg").read_bytes(), b"BRAND_NEW_FROM_BACKUP")
            self.assertEqual((dest_name / "Media" / "only_on_device.txt").read_bytes(), b"KEEP_ME_UNTOUCHED")

            # 3) All-skipped shards are pre-marked DONE (0 shards to download when already synced!)
            ex_after = scan_existing_tree_metadata(dest_name)
            imp_synced = analyze_merge_impact(ex_after, backup_files, "override_date", total_shards=len(manifest["shards"]))
            self.assertEqual(imp_synced.shards_to_download, 0)
            dj3 = r_orch.create_job(
                backup=backup,
                provider=prov,
                master_dir=str(master),
                local_dest_dir=str(dest_name),
                merge_strategy="override_date",
                skip_rel_paths=imp_synced.skip_rel_paths_set,
                preloaded_manifest=manifest,
            )
            self.assertEqual(dj3.completed_shards, dj3.total_shards)


if __name__ == "__main__":
    unittest.main()
