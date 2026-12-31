"""Unit tests for deterministic TAR sharding, Unicode PAX handling, and SHA-256 verification."""

from __future__ import annotations

import os
import tarfile
import tempfile
import unittest
from pathlib import Path

from wa_backup.models import FileEntry
from wa_backup.tar_engine import (
    extract_shard_tar,
    plan_shards,
    write_shard_tar,
)


class TestTarEngine(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.src = Path(self.tmp.name) / "src"
        self.dst = Path(self.tmp.name) / "dst"
        self.tar_dir = Path(self.tmp.name) / "tars"
        self.src.mkdir()
        self.tar_dir.mkdir()

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_priority_ordering_and_oversized_file_shard(self) -> None:
        files = [
            FileEntry("Media/video_big.mp4", 5000, 1000),
            FileEntry("Media/img1.jpg", 600, 1000),
            FileEntry("Media/img2.jpg", 600, 1000),
            FileEntry("Backups/stickers.crypt15", 300, 1000),
            FileEntry("Databases/msgstore.db.crypt15", 400, 1000),
        ]
        shards, ordered = plan_shards(files, target_shard_bytes=1000)

        # Databases & Backups must be placed first
        self.assertEqual(ordered[0].rel_path, "Databases/msgstore.db.crypt15")
        self.assertEqual(ordered[1].rel_path, "Backups/stickers.crypt15")
        self.assertEqual(ordered[0].shard_index, 0)
        self.assertEqual(ordered[1].shard_index, 0)

        # Oversized file gets its own dedicated shard without splitting
        big_entry = [f for f in ordered if f.rel_path == "Media/video_big.mp4"][0]
        big_shard = shards[big_entry.shard_index]
        self.assertEqual(big_shard.file_count, 1)
        self.assertEqual(big_shard.raw_bytes, 5000)

    def test_unicode_roundtrip_and_checksum_verification(self) -> None:
        rel_unicode = "Media/WhatsApp Documents/résumé_🎉_日本語_very_long_" + ("a" * 80) + ".txt"
        payload = b"Lossless WhatsApp backup payload \x00\xff\xfe" * 200
        full = self.src / Path(*rel_unicode.split("/"))
        full.parent.mkdir(parents=True, exist_ok=True)
        full.write_bytes(payload)
        fixed_mtime = 1700000000
        os.utime(full, (fixed_mtime, fixed_mtime))

        st = os.stat(full)
        entry = FileEntry(rel_unicode, st.st_size, st.st_mtime_ns, shard_index=0)
        shards, assigned = plan_shards([entry], target_shard_bytes=1024 * 1024)
        tar_path = self.tar_dir / shards[0].filename

        updated_shard = write_shard_tar(self.src, shards[0], assigned, tar_path)
        self.assertTrue(len(updated_shard.sha256) == 64)
        self.assertTrue(len(updated_shard.md5) == 32)
        self.assertTrue(len(assigned[0].sha256) == 64)

        # Extract with SHA-256 verification
        count, nbytes = extract_shard_tar(
            tar_path,
            self.dst,
            expected_sha256=updated_shard.sha256,
            expected_file_hashes={assigned[0].rel_path: assigned[0].sha256},
        )
        self.assertEqual(count, 1)
        self.assertEqual(nbytes, len(payload))

        restored = self.dst / Path(*rel_unicode.split("/"))
        self.assertEqual(restored.read_bytes(), payload)
        self.assertAlmostEqual(os.stat(restored).st_mtime, fixed_mtime, delta=2)

        # Tampered checksum must fail
        with self.assertRaises(ValueError):
            extract_shard_tar(tar_path, self.dst / "bad", expected_sha256="0" * 64)

    def test_rejects_path_traversal_tar(self) -> None:
        evil_tar = self.tar_dir / "evil.tar"
        with tarfile.open(evil_tar, "w") as tf:
            info = tarfile.TarInfo(name="../escape.txt")
            info.size = 4
            import io

            tf.addfile(info, io.BytesIO(b"evil"))

        with self.assertRaises(ValueError):
            extract_shard_tar(evil_tar, self.dst)


if __name__ == "__main__":
    unittest.main()
