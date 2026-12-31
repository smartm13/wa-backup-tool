"""Unit tests for AdaptiveController auto-scaling, self-updater, and single-line ticker."""

from __future__ import annotations

import subprocess
import tempfile
import unittest
from datetime import timedelta, timezone
from pathlib import Path
from unittest.mock import patch

from wa_backup.adaptive import AdaptiveController, is_rate_limit_message
from wa_backup.engine import JobProgressEvent
from wa_backup.models import format_local_timestamp
from wa_backup.ui import _make_progress_printer, format_progress_line
from wa_backup.updater import UpdateInfo, apply_update, check_for_update


class FakeClock:
    def __init__(self, t: float = 0.0):
        self.t = t

    def __call__(self) -> float:
        return self.t

    def advance(self, dt: float) -> None:
        self.t += dt


class TestAdaptiveController(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.scratch = Path(self.tmp.name)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_hill_climbing_scales_up_on_gain_and_backs_off_on_plateau(self) -> None:
        clock = FakeClock(0.0)
        ctrl = AdaptiveController(
            scratch_root=self.scratch,
            max_shard_bytes=256 * 1024 * 1024,
            initial_packers=1,
            max_packers=3,
            initial_transfers=3,
            max_transfers=6,
            eval_interval_s=10.0,
            space_checker=lambda _p, _n: 20 * 1024**3,  # 20 GiB free
            clock=clock,
        )
        self.assertEqual(ctrl.desired_transfers, 3)

        # Window 1: baseline 10 MiB/s -> probes up to 4
        clock.advance(10.0)
        ctrl.record_shard_transferred(50 * 1024 * 1024)
        ctrl.record_shard_transferred(50 * 1024 * 1024)
        self.assertEqual(ctrl.desired_transfers, 4)

        # Window 2: 14 MiB/s (+40% gain!) -> probes up to 5
        clock.advance(10.0)
        ctrl.record_shard_transferred(70 * 1024 * 1024)
        ctrl.record_shard_transferred(70 * 1024 * 1024)
        self.assertEqual(ctrl.desired_transfers, 5)

        # Window 3: 14.2 MiB/s (only +1.4% plateau!) -> steps back down to 4 and cools down
        clock.advance(10.0)
        ctrl.record_shard_transferred(71 * 1024 * 1024)
        ctrl.record_shard_transferred(71 * 1024 * 1024)
        self.assertEqual(ctrl.desired_transfers, 4)

    def test_rate_limit_immediately_scales_down(self) -> None:
        self.assertTrue(is_rate_limit_message("googleapi: Error 429: rateLimitExceeded"))
        self.assertFalse(is_rate_limit_message("Transferred: 128 MiB / 256 MiB, 50%"))

        clock = FakeClock(0.0)
        ctrl = AdaptiveController(
            scratch_root=self.scratch,
            max_shard_bytes=256 * 1024 * 1024,
            initial_transfers=4,
            max_transfers=6,
            space_checker=lambda _p, _n: 20 * 1024**3,
            clock=clock,
        )
        ctrl.record_rate_limit()
        self.assertEqual(ctrl.desired_transfers, 3)

    def test_packers_scale_up_on_starvation_and_down_on_backpressure(self) -> None:
        clock = FakeClock(0.0)
        ctrl = AdaptiveController(
            scratch_root=self.scratch,
            max_shard_bytes=256 * 1024 * 1024,
            initial_packers=1,
            max_packers=3,
            initial_transfers=3,
            max_transfers=6,
            eval_interval_s=10.0,
            space_checker=lambda _p, _n: 20 * 1024**3,
            clock=clock,
        )
        # Uploaders starved waiting on empty queue -> packers scale 1 -> 2 (and uploaders don't bloat!)
        for _ in range(5):
            ctrl.record_starvation()
        clock.advance(10.0)
        ctrl.record_shard_transferred(100 * 1024 * 1024)
        ctrl.record_shard_transferred(100 * 1024 * 1024)
        self.assertEqual(ctrl.desired_packers, 2)
        self.assertEqual(ctrl.desired_transfers, 3)

        # Now packers face backpressure (queue stays full) -> packers scale back down 2 -> 1
        for _ in range(5):
            ctrl.record_backpressure()
        clock.advance(10.0)
        ctrl.force_evaluate()
        self.assertEqual(ctrl.desired_packers, 1)

    def test_disk_drop_clamps_workers_safely(self) -> None:
        free_space = [20 * 1024**3]
        clock = FakeClock(0.0)
        ctrl = AdaptiveController(
            scratch_root=self.scratch,
            max_shard_bytes=256 * 1024 * 1024,
            initial_packers=2,
            max_packers=3,
            initial_transfers=4,
            max_transfers=6,
            eval_interval_s=10.0,
            space_checker=lambda _p, _n: free_space[0],
            clock=clock,
        )
        self.assertEqual(ctrl.desired_transfers, 4)

        # Suddenly free disk drops to 800 MiB -> total slots ~2 -> clamps transfers down to 1!
        free_space[0] = 800 * 1024 * 1024
        clock.advance(10.0)
        ctrl.force_evaluate()
        self.assertEqual(ctrl.desired_transfers, 1)
        self.assertEqual(ctrl.desired_packers, 1)


class TestUpdaterAndTicker(unittest.TestCase):
    def test_progress_line_never_exceeds_terminal_width(self) -> None:
        ev = JobProgressEvent(
            phase="PIPELINE",
            shard_index=48,
            total_shards=97,
            completed_bytes=12 * 1024**3,
            total_bytes=24 * 1024**3,
            message="P:2/2 U:4/4 Q:2",
            speed_bps=12.4 * 1024 * 1024,
        )
        for cols in (55, 72, 80, 108):
            line = format_progress_line(ev, max_cols=cols)
            self.assertLessEqual(len(line), cols)
            self.assertNotIn("\n", line)

    def test_check_for_update_detects_behind_commits(self) -> None:
        with tempfile.TemporaryDirectory() as d:
            repo = Path(d)
            (repo / ".git").mkdir()

            def fake_git(_rdir, args, timeout=5.0):
                key = " ".join(args[:2])
                if key == "rev-parse --abbrev-ref":
                    return subprocess.CompletedProcess(args, 0, "main\n", "")
                if key == "fetch --quiet":
                    return subprocess.CompletedProcess(args, 0, "", "")
                if args == ["rev-parse", "--short", "HEAD"]:
                    return subprocess.CompletedProcess(args, 0, "abc1234\n", "")
                if args == ["rev-parse", "--short", "origin/main"]:
                    return subprocess.CompletedProcess(args, 0, "def5678\n", "")
                if key == "rev-list --count":
                    return subprocess.CompletedProcess(args, 0, "2\n", "")
                if key == "log --oneline":
                    return subprocess.CompletedProcess(args, 0, "def5678 Add adaptive workers\n1112223 Fix ticker\n", "")
                return subprocess.CompletedProcess(args, 1, "", "")

            with patch("wa_backup.updater._run_git", side_effect=fake_git):
                info = check_for_update(repo_dir=repo)
            self.assertIsNotNone(info)
            assert info is not None
            self.assertTrue(info.available)
            self.assertEqual(info.commits_behind, 2)
            self.assertEqual(len(info.summary_lines), 2)

    def test_apply_update_refuses_dirty_tree(self) -> None:
        info = UpdateInfo(Path("."), "main", "abc", "def", 1, ["def msg"])
        dirty = subprocess.CompletedProcess([], 0, " M cli/wa_backup/ui.py\n", "")
        with patch("wa_backup.updater._run_git", return_value=dirty):
            ok, msg = apply_update(info)
        self.assertFalse(ok)
        self.assertIn("uncommitted", msg.lower())

    def test_format_local_timestamp_converts_utc_to_local(self) -> None:
        ist = timezone(timedelta(hours=5, minutes=30), name="IST")
        self.assertEqual(
            format_local_timestamp("2026-12-31T18:53:26+00:00", target_tz=ist),
            "2027-01-01 00:23:26 IST",
        )
        self.assertEqual(
            format_local_timestamp("2026-12-31T17:57:22Z", target_tz=ist),
            "2026-12-31 23:27:22 IST",
        )
        self.assertEqual(format_local_timestamp(""), "-")
        self.assertEqual(format_local_timestamp("not-a-date"), "not-a-date")

    def test_skip_summary_line_and_thread_safe_printer(self) -> None:
        import io
        import threading

        skip_ev = JobProgressEvent(
            phase="SKIP",
            shard_index=80,
            total_shards=97,
            completed_bytes=20 * 1024**3,
            total_bytes=24 * 1024**3,
            message="Skipped 80 already-completed shard(s)",
        )
        line = format_progress_line(skip_ev, max_cols=78)
        self.assertLessEqual(len(line), 78)
        self.assertIn("SKIP  80/97", line)

        buf = io.StringIO()
        printer = _make_progress_printer()
        with patch("sys.stdout", buf):
            threads = []
            for i in range(4):
                t = threading.Thread(
                    target=lambda idx=i: printer(
                        JobProgressEvent(
                            phase="FINALIZING",
                            shard_index=97,
                            total_shards=97,
                            completed_bytes=100,
                            total_bytes=100,
                            message=f"done-{idx}",
                        )
                    )
                )
                threads.append(t)
                t.start()
            for t in threads:
                t.join()

        lines = [ln for ln in buf.getvalue().splitlines() if ln.strip()]
        self.assertEqual(len(lines), 4)
        for ln in lines:
            self.assertTrue(ln.startswith("FINALIZING 97/97"))


if __name__ == "__main__":
    unittest.main()
