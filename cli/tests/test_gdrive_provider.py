"""Unit tests for GoogleDriveRcloneProvider path handling, backup discovery & quota parsing."""

from __future__ import annotations

import json
import subprocess
import unittest
from unittest.mock import patch

from wa_backup.providers.gdrive_rclone import GoogleDriveRcloneProvider


class TestGoogleDriveRcloneProvider(unittest.TestCase):
    def setUp(self) -> None:
        self.provider = GoogleDriveRcloneProvider(remote_name="gdrive:")

    def test_join_and_spec(self) -> None:
        self.assertEqual(self.provider.remote_name, "gdrive")
        self.assertEqual(self.provider.join("", "WhatsAppBackups"), "WhatsAppBackups")
        self.assertEqual(
            self.provider.join("WhatsAppBackups/", "WA_1", "shards", "shard_0000.tar"),
            "WhatsAppBackups/WA_1/shards/shard_0000.tar",
        )
        self.assertEqual(self.provider._spec("WhatsAppBackups/WA_1"), "gdrive:WhatsAppBackups/WA_1")
        self.assertEqual(self.provider._spec(""), "gdrive:")

    def test_check_space_parses_rclone_about(self) -> None:
        fake_stdout = json.dumps({"total": 100_000_000_000, "used": 20_000_000_000, "free": 80_000_000_000})
        fake_proc = subprocess.CompletedProcess(args=[], returncode=0, stdout=fake_stdout, stderr="")
        with patch.object(self.provider, "_run", return_value=fake_proc):
            sc = self.provider.check_space("WhatsAppBackups", required_bytes=25_000_000_000)
            self.assertTrue(sc.sufficient)
            self.assertEqual(sc.available_bytes, 80_000_000_000)

            sc_fail = self.provider.check_space("WhatsAppBackups", required_bytes=90_000_000_000)
            self.assertFalse(sc_fail.sufficient)

    def test_list_backups_classifies_complete_vs_incomplete(self) -> None:
        status_complete = json.dumps(
            {
                "format_version": 1,
                "backup_id": "WA_20261231_100000_Nord",
                "state": "COMPLETE",
                "completed_at": "2026-12-31T10:45:00+00:00",
                "source_device": "OnePlus Nord",
                "total_files": 100,
                "total_bytes": 500000,
                "shard_count": 2,
                "manifest_sha256": "abc",
                "latest_msgstore_mtime": "2026-12-31T02:35:00+00:00",
            }
        ).encode("utf-8")
        manifest_complete = json.dumps(
            {
                "backup_id": "WA_20261231_100000_Nord",
                "shards": [{"index": 0}, {"index": 1}],
            }
        ).encode("utf-8")
        manifest_incomplete = json.dumps(
            {
                "backup_id": "WA_20261230_090000_Nord",
                "source_device": "OnePlus Nord",
                "total_files": 50,
                "total_bytes": 200000,
                "shards": [{"index": 0}],
            }
        ).encode("utf-8")

        def fake_read_bytes(remote_path: str):
            mapping = {
                "WhatsAppBackups/WA_20261231_100000_Nord/status.json": status_complete,
                "WhatsAppBackups/WA_20261231_100000_Nord/manifest.json": manifest_complete,
                "WhatsAppBackups/WA_20261230_090000_Nord/manifest.json": manifest_incomplete,
            }
            return mapping.get(remote_path)

        with (
            patch.object(
                self.provider,
                "list_dirs",
                return_value=["WA_20261231_100000_Nord", "WA_20261230_090000_Nord", "RandomFolder"],
            ),
            patch.object(self.provider, "read_bytes", side_effect=fake_read_bytes),
        ):
            backups = self.provider.list_backups("WhatsAppBackups")
            self.assertEqual(len(backups), 2)  # RandomFolder ignored!
            by_id = {b.backup_id: b for b in backups}
            self.assertEqual(by_id["WA_20261231_100000_Nord"].state, "COMPLETE")
            self.assertEqual(by_id["WA_20261230_090000_Nord"].state, "IN_PROGRESS")


if __name__ == "__main__":
    unittest.main()
