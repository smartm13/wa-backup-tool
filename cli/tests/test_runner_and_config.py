"""Tests for active job locking, FIFO job queueing, TTY input draining, and config export/import."""

from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

from wa_backup.config_bundle import (
    COMPACT_PREFIX,
    ConfigBundleError,
    apply_imported_config,
    build_config_bundle,
    encode_compact_transfer_code,
    export_config_to_file,
    load_tool_settings,
    parse_bundle_input,
    read_rclone_remotes,
    save_tool_settings,
    unpack_config_bundle,
)
from wa_backup.db import JobStore, utc_now_iso
from wa_backup.models import FileEntry, JobRecord, ShardInfo
from wa_backup.runner import (
    ActiveJobRunningError,
    RunnerLock,
    drain_queued_jobs,
    get_active_run,
    hold_runner_lock,
)
from wa_backup.ui import drain_stdin, suppress_tty_input


def _make_dummy_job(job_id: str, status: str = "PLANNING", backup_id: str = "WA_TEST") -> JobRecord:
    now = utc_now_iso()
    return JobRecord(
        job_id=job_id,
        job_type="UPLOAD",
        status=status,
        backup_id=backup_id,
        provider_type="local",
        provider_config_json="{}",
        remote_master_path="/tmp/master",
        remote_backup_path=f"/tmp/master/{backup_id}",
        local_path="/tmp/src",
        source_device="TestPhone",
        total_files=1,
        total_bytes=1024,
        total_shards=1,
        completed_shards=0,
        transferred_bytes=0,
        created_at=now,
        updated_at=now,
    )


class TestRunnerLockAndQueue(unittest.TestCase):
    def test_cross_process_lock_detection_and_blocking(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            state_dir = Path(td)
            store = JobStore(state_dir / "jobs.db")
            job = _make_dummy_job("up_child001", status="RUNNING", backup_id="WA_CHILD_RUN")
            store.create_job(
                job,
                [ShardInfo(0, "shard_0001.tar", 1, 1024)],
                [FileEntry("Databases/msg.db", 1024, 0, 0)],
            )

            cli_dir = str(Path(__file__).resolve().parents[1])
            ready_file = state_dir / "child_ready.txt"
            stop_file = state_dir / "child_stop.txt"
            child_code = (
                "import os, time\n"
                "from pathlib import Path\n"
                "from wa_backup.db import JobStore\n"
                "from wa_backup.runner import hold_runner_lock\n"
                f"sdir = Path({str(state_dir)!r})\n"
                "store = JobStore(sdir / 'jobs.db')\n"
                "job = store.get_job('up_child001')\n"
                "with hold_runner_lock(store, job=job):\n"
                f"    tmp = Path({str(ready_file)!r} + '.tmp')\n"
                "    tmp.write_text(str(os.getpid()))\n"
                f"    os.replace(tmp, {str(ready_file)!r})\n"
                f"    while not Path({str(stop_file)!r}).exists():\n"
                "        time.sleep(0.05)\n"
            )
            env = dict(os.environ)
            env["PYTHONPATH"] = cli_dir
            proc = subprocess.Popen([sys.executable, "-c", child_code], env=env)
            try:
                deadline = time.monotonic() + 5.0
                while not ready_file.exists() and time.monotonic() < deadline:
                    time.sleep(0.05)
                self.assertTrue(ready_file.exists(), "Child failed to acquire lock in time")
                child_pid = int(ready_file.read_text().strip())

                # Parent terminal must detect child's active job
                active = get_active_run(store)
                self.assertIsNotNone(active)
                assert active is not None
                self.assertEqual(active.pid, child_pid)
                self.assertEqual(active.job_id, "up_child001")
                self.assertEqual(active.backup_id, "WA_CHILD_RUN")
                self.assertFalse(active.is_same_process)

                # Attempting to acquire a second runner lock must raise ActiveJobRunningError
                with self.assertRaises(ActiveJobRunningError) as ctx:
                    RunnerLock(store=store).acquire()
                self.assertEqual(ctx.exception.active.job_id, "up_child001")
            finally:
                stop_file.write_text("stop")
                proc.wait(timeout=5.0)

            # Once child exits, OS releases lock and parent sees no active job
            self.assertIsNone(get_active_run(store))
            with hold_runner_lock(store, job=job):
                active_self = get_active_run(store)
                self.assertIsNotNone(active_self)
                assert active_self is not None
                self.assertTrue(active_self.is_same_process)

    def test_stale_meta_without_lock_is_auto_cleaned(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            state_dir = Path(td)
            store = JobStore(state_dir / "jobs.db")
            meta = state_dir / "active_job.json"
            (state_dir / "active_job.lock").write_text("0")
            meta.write_text(json.dumps({"pid": 999999, "job_id": "up_dead"}))

            self.assertIsNone(get_active_run(store))
            self.assertFalse(meta.exists())

    def test_fifo_queue_drain_under_single_orchestrator(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            store = JobStore(Path(td) / "jobs.db")
            for idx, jid in enumerate(["up_q1", "up_q2"], 1):
                j = _make_dummy_job(jid, status="PAUSED", backup_id=f"WA_Q{idx}")
                j.created_at = f"2027-01-01T00:00:0{idx}+00:00"
                store.create_job(j, [ShardInfo(0, "shard_0001.tar", 1, 10)], [])
                store.enqueue_job(jid)

            self.assertEqual([j.job_id for j in store.list_queued_jobs()], ["up_q1", "up_q2"])

            executed: list[str] = []
            with hold_runner_lock(store) as lock:
                def _exec(job: JobRecord) -> None:
                    executed.append(job.job_id)
                    store.update_job_status(job.job_id, "COMPLETED")

                drain_queued_jobs(store=store, lock=lock, execute_one=_exec)

            self.assertEqual(executed, ["up_q1", "up_q2"])
            self.assertEqual(store.list_queued_jobs(), [])


class TestConfigExportImport(unittest.TestCase):
    def test_encrypted_file_and_compact_code_roundtrip(self) -> None:
        with tempfile.TemporaryDirectory() as src_td, tempfile.TemporaryDirectory() as dst_td:
            src_state = Path(src_td) / "state"
            dst_state = Path(dst_td) / "state"
            src_rclone = Path(src_td) / "rclone.conf"
            dst_rclone = Path(dst_td) / "rclone.conf"

            save_tool_settings(
                {
                    "default_provider": "gdrive",
                    "default_rclone_remote": "gdrive",
                    "default_master_dir": "gdrive:Wa-backup",
                    "default_shard_mib": 256,
                },
                state_dir=src_state,
            )
            src_rclone.write_text(
                "[gdrive]\n"
                "type = drive\n"
                "client_id = 12345.apps.googleusercontent.com\n"
                "client_secret = SUPER_SECRET_VALUE\n"
                'token = {"access_token":"abc%20def","token_type":"Bearer"}\n\n'
                "[other]\n"
                "type = local\n",
                encoding="utf-8",
            )

            # Export encrypted .wacfg containing only gdrive
            bundle_path = Path(src_td) / "my.wacfg"
            saved_path, bundle = export_config_to_file(
                dest_path=bundle_path,
                passphrase="test-passphrase-123",
                selected_remotes=["gdrive"],
                include_rclone=True,
                state_dir=src_state,
                rclone_conf_path=src_rclone,
            )
            raw_file = saved_path.read_text(encoding="utf-8")
            self.assertNotIn("SUPER_SECRET_VALUE", raw_file)
            self.assertNotIn("12345.apps.googleusercontent.com", raw_file)

            # Wrong passphrase must fail cleanly
            parsed = parse_bundle_input(raw_file)
            with self.assertRaises(ConfigBundleError):
                unpack_config_bundle(parsed, passphrase="wrong-password")

            # Tampered ciphertext must fail HMAC check
            tampered = dict(parsed)
            tampered["ciphertext"] = "AA" + tampered["ciphertext"][2:]
            with self.assertRaises(ConfigBundleError):
                unpack_config_bundle(tampered, passphrase="test-passphrase-123")

            # Compact WABCFG1:... transfer code roundtrip
            code = encode_compact_transfer_code(bundle)
            self.assertTrue(code.startswith(COMPACT_PREFIX))
            parsed_code = parse_bundle_input(code)
            payload = unpack_config_bundle(parsed_code, passphrase="test-passphrase-123")

            # Pre-seed destination rclone.conf with a different remote to verify merge + .bak
            dst_rclone.write_text("[existing_remote]\ntype = s3\n", encoding="utf-8")
            res = apply_imported_config(
                payload,
                overwrite_existing_remotes=False,
                state_dir=dst_state,
                rclone_conf_path=dst_rclone,
            )
            self.assertEqual(res["remotes_added"], ["gdrive"])
            self.assertTrue(Path(res["rclone_backup_path"]).exists())

            merged = read_rclone_remotes(dst_rclone)
            self.assertIn("existing_remote", merged)
            self.assertIn("gdrive", merged)
            self.assertNotIn("other", merged)
            self.assertEqual(merged["gdrive"]["client_secret"], "SUPER_SECRET_VALUE")
            self.assertIn("abc%20def", merged["gdrive"]["token"])

            dst_settings = load_tool_settings(dst_state)
            self.assertEqual(dst_settings["default_master_dir"], "gdrive:Wa-backup")
            self.assertEqual(dst_settings["default_shard_mib"], 256)

            # Re-import without overwrite skips gdrive; with overwrite updates gdrive
            res_skip = apply_imported_config(
                payload, overwrite_existing_remotes=False, state_dir=dst_state, rclone_conf_path=dst_rclone
            )
            self.assertEqual(res_skip["remotes_skipped"], ["gdrive"])

            res_over = apply_imported_config(
                payload, overwrite_existing_remotes=True, state_dir=dst_state, rclone_conf_path=dst_rclone
            )
            self.assertEqual(res_over["remotes_updated"], ["gdrive"])

    def test_plain_bundle_and_tty_drain_safe_in_non_tty(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            bundle = build_config_bundle(
                passphrase="",
                include_rclone=False,
                state_dir=Path(td),
            )
            self.assertFalse(bundle["encrypted"])
            payload = unpack_config_bundle(bundle)
            self.assertEqual(payload["format"], "wa-backup-config")

        # Must never raise even when stdin is redirected/non-TTY
        drain_stdin()
        with suppress_tty_input():
            pass


if __name__ == "__main__":
    unittest.main()
