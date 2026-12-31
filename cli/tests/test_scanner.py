"""Unit tests for WhatsApp folder scanner, msgstore detector, space checker & write probe."""

from __future__ import annotations

import os
import tempfile
import time
import unittest
from pathlib import Path

from wa_backup.scanner import (
    check_local_space,
    estimate_tar_size,
    probe_write_access,
    scan_whatsapp_folder,
)


class TestScanner(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name) / "WhatsApp"
        (self.root / "Databases").mkdir(parents=True)
        (self.root / "Backups").mkdir(parents=True)
        (self.root / "Media" / "WhatsApp Images" / "Sent").mkdir(parents=True)
        (self.root / "Media" / "EmptyFolder").mkdir(parents=True)

        old_db = self.root / "Databases" / "msgstore-2026-12-20.1.db.crypt14"
        new_db = self.root / "Databases" / "msgstore.db.crypt15"
        old_db.write_bytes(b"old-db-content")
        new_db.write_bytes(b"new-db-content-12345")

        now = time.time()
        os.utime(old_db, (now - 86400 * 5, now - 86400 * 5))
        os.utime(new_db, (now - 60, now - 60))

        (self.root / "Backups" / "wa.db.crypt15").write_bytes(b"backup-settings")
        (self.root / "Media" / "WhatsApp Images" / "Sent" / ".nomedia").write_bytes(b"")
        (self.root / "Media" / "WhatsApp Images" / "IMG-001.jpg").write_bytes(b"x" * 4096)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_scan_counts_and_latest_msgstore(self) -> None:
        res = scan_whatsapp_folder(str(self.root))
        self.assertEqual(res.total_files, 5)
        self.assertIn("Media/EmptyFolder", res.empty_dirs)
        self.assertIsNotNone(res.latest_msgstore)
        assert res.latest_msgstore is not None
        self.assertEqual(res.latest_msgstore.rel_path, "Databases/msgstore.db.crypt15")
        self.assertEqual(res.latest_msgstore.size, 20)
        self.assertGreater(res.estimated_tar_bytes, res.total_bytes)

        breakdown_names = {b.name for b in res.breakdown}
        self.assertEqual(breakdown_names, {"Databases", "Backups", "Media"})

    def test_estimate_tar_size(self) -> None:
        est = estimate_tar_size(1000, 10_000_000, safety_buffer_bytes=1_000_000)
        self.assertGreater(est, 11_000_000)

    def test_check_local_space_existing_and_nonexistent_child(self) -> None:
        nested = str(Path(self.tmp.name) / "future_folder" / "sub")
        sc = check_local_space(nested, required_bytes=1024)
        self.assertIsNotNone(sc.available_bytes)
        self.assertTrue(sc.sufficient)

        sc_huge = check_local_space(nested, required_bytes=10**18)
        self.assertFalse(sc_huge.sufficient)

    def test_probe_write_access(self) -> None:
        target = str(Path(self.tmp.name) / "probe_target")
        ok, msg = probe_write_access(target)
        self.assertTrue(ok, msg)
        # Newly created dir should be cleaned up after probe
        self.assertFalse(Path(target).exists())


if __name__ == "__main__":
    unittest.main()
