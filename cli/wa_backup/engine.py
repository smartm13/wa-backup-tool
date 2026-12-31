"""Resumable Backup (Upload) and Restore (Download) orchestrators with integrity verification."""

from __future__ import annotations

import hashlib
import json
import os
import queue
import shutil
import subprocess
import threading
import time
import uuid
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path
from typing import Any, Callable, Optional

from . import DEFAULT_SHARD_BYTES, FORMAT_VERSION
from .adaptive import AdaptiveController, is_rate_limit_message
from .adb_fallback import save_adb_move_script
from .db import DEFAULT_STATE_DIR, JobStore, utc_now_iso
from .models import (
    BackupSummary,
    FileEntry,
    JobRecord,
    MsgstoreInfo,
    ScanResult,
    ShardInfo,
)
from .providers import StorageProvider, build_provider
from .runner import hold_runner_lock
from .scanner import DEFAULT_WHATSAPP_DEST, check_local_space, slugify_device
from .tar_engine import (
    compute_file_hashes,
    extract_shard_tar,
    plan_shards,
    write_shard_tar,
)

DEFAULT_REMOTE_WORKERS = 3


def choose_worker_count(
    provider: StorageProvider,
    scratch_root: Path,
    max_shard_bytes: int,
    requested: Optional[int] = None,
) -> int:
    """Pick safe parallel transfer concurrency based on provider type and available scratch space."""
    if provider.direct_local_path("") is not None:
        return 1
    target = DEFAULT_REMOTE_WORKERS if requested is None else max(1, min(6, int(requested)))
    if target <= 1:
        return 1
    sc = check_local_space(str(scratch_root), 1)
    if sc.available_bytes is None:
        return target
    unit = max(max_shard_bytes, 64 * 1024 * 1024)
    headroom = 200 * 1024 * 1024
    for w in range(target, 0, -1):
        if (w + 1) * unit + headroom <= sc.available_bytes:
            return w
    return 1


class TermuxWakeLock:
    """Acquire Termux CPU wake-lock during long transfers so Android doesn't sleep the shell."""

    def __init__(self) -> None:
        self._active = False

    def __enter__(self) -> "TermuxWakeLock":
        if shutil.which("termux-wake-lock"):
            try:
                subprocess.run(
                    ["termux-wake-lock"],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    timeout=3,
                    check=False,
                )
                self._active = True
            except Exception:
                pass
        return self

    def __exit__(self, exc_type: Any, exc_val: Any, exc_tb: Any) -> None:
        if self._active and shutil.which("termux-wake-unlock"):
            try:
                subprocess.run(
                    ["termux-wake-unlock"],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    timeout=3,
                    check=False,
                )
            except Exception:
                pass


class JobProgressEvent:
    """Structured progress callback payload for UI rendering."""

    def __init__(
        self,
        phase: str,
        shard_index: int = 0,
        total_shards: int = 0,
        completed_bytes: int = 0,
        total_bytes: int = 0,
        message: str = "",
        speed_bps: float = 0.0,
    ):
        self.phase = phase
        self.shard_index = shard_index
        self.total_shards = total_shards
        self.completed_bytes = completed_bytes
        self.total_bytes = total_bytes
        self.message = message
        self.speed_bps = speed_bps


ProgressCallback = Callable[[JobProgressEvent], None]


def make_backup_id(device_name: str, label: str = "") -> str:
    stamp = datetime.now().strftime("%Y%m%d_%H%M%S")
    dev_slug = slugify_device(device_name)
    if label.strip():
        lbl_slug = slugify_device(label.strip())
        return f"WA_{stamp}_{dev_slug}_{lbl_slug}"
    return f"WA_{stamp}_{dev_slug}"


def _build_manifest_dict(
    job: JobRecord,
    shards: list[ShardInfo],
    files: list[FileEntry],
    extra: dict[str, Any],
) -> dict[str, Any]:
    return {
        "format_version": FORMAT_VERSION,
        "backup_id": job.backup_id,
        "created_at": job.created_at,
        "source_device": job.source_device,
        "source_path": job.local_path,
        "whatsapp_variant": extra.get("variant", "com.whatsapp"),
        "latest_msgstore": extra.get("latest_msgstore"),
        "target_shard_bytes": int(extra.get("target_shard_bytes", DEFAULT_SHARD_BYTES)),
        "total_files": len(files),
        "total_dirs": int(extra.get("total_dirs", 0)),
        "total_bytes": sum(f.size for f in files),
        "empty_dirs": extra.get("empty_dirs", []),
        "shards": [s.to_dict() for s in shards],
        "files": [f.to_dict() for f in files],
    }


class BackupOrchestrator:
    """Creates and executes resumable WhatsApp upload/backup jobs."""

    def __init__(self, store: JobStore, scratch_root: Optional[Path] = None):
        self.store = store
        self.scratch_root = scratch_root or (DEFAULT_STATE_DIR / "scratch")

    def create_job(
        self,
        scan: ScanResult,
        provider: StorageProvider,
        master_dir: str,
        device_name: str,
        label: str = "",
        target_shard_bytes: int = DEFAULT_SHARD_BYTES,
        allow_scan_errors: bool = False,
    ) -> JobRecord:
        if scan.has_errors and not allow_scan_errors:
            sample = "; ".join(scan.errors[:5])
            raise RuntimeError(
                f"Refusing to create a backup with {len(scan.errors)} unreadable path(s) "
                f"(lossless guarantee violated): {sample}"
            )
        shards, assigned_files = plan_shards(scan.files, target_shard_bytes=target_shard_bytes)
        backup_id = make_backup_id(device_name, label)
        remote_backup_path = provider.join(master_dir, backup_id)
        now = utc_now_iso()

        extra = {
            "variant": scan.variant,
            "total_dirs": scan.total_dirs,
            "empty_dirs": scan.empty_dirs,
            "latest_msgstore": scan.latest_msgstore.to_dict() if scan.latest_msgstore else None,
            "target_shard_bytes": target_shard_bytes,
        }

        job = JobRecord(
            job_id=f"up_{uuid.uuid4().hex[:10]}",
            job_type="UPLOAD",
            status="PLANNING",
            backup_id=backup_id,
            provider_type=provider.provider_type,
            provider_config_json=json.dumps(provider.config_dict()),
            remote_master_path=master_dir,
            remote_backup_path=remote_backup_path,
            local_path=scan.source_path,
            source_device=device_name,
            total_files=len(assigned_files),
            total_bytes=scan.total_bytes,
            total_shards=len(shards),
            completed_shards=0,
            transferred_bytes=0,
            created_at=now,
            updated_at=now,
            extra_json=json.dumps(extra),
        )
        self.store.create_job(job, shards, assigned_files)
        return job

    def run_job(
        self,
        job_id: str,
        provider: Optional[StorageProvider] = None,
        progress_cb: Optional[ProgressCallback] = None,
        max_workers: Optional[int] = None,
    ) -> JobRecord:
        job = self.store.get_job(job_id)
        if not job:
            raise ValueError(f"Job not found: {job_id}")
        if provider is None:
            provider = build_provider(job.provider_type, job.provider_config_json)

        extra = json.loads(job.extra_json or "{}")
        shards_with_status = self.store.get_shards(job_id)
        total_shards = len(shards_with_status)
        job_scratch = self.scratch_root / job_id
        shards_remote_dir = provider.join(job.remote_backup_path, "shards")

        max_shard_raw = max((s.raw_bytes for s, _ in shards_with_status), default=DEFAULT_SHARD_BYTES)
        workers = choose_worker_count(provider, self.scratch_root, max_shard_raw, requested=max_workers)

        start_time = time.monotonic()
        session_bytes = 0
        already_done_bytes = sum(s.raw_bytes for s, st in shards_with_status if st == "DONE")

        with hold_runner_lock(self.store, job=job), TermuxWakeLock():
            self.store.update_job_status(job_id, "RUNNING")
            try:
                provider.ensure_dir(job.remote_backup_path)
                provider.ensure_dir(shards_remote_dir)

                # Write initial IN_PROGRESS manifest so interrupted backups are visible on remote
                if job.completed_shards == 0:
                    init_manifest = _build_manifest_dict(
                        job,
                        [s for s, _ in shards_with_status],
                        self.store.get_all_files(job_id),
                        extra,
                    )
                    provider.write_json(
                        provider.join(job.remote_backup_path, "manifest.json"),
                        init_manifest,
                    )

                if workers > 1 and provider.direct_local_path("") is None:
                    self._run_parallel_upload(
                        job=job,
                        provider=provider,
                        shards_with_status=shards_with_status,
                        shards_remote_dir=shards_remote_dir,
                        job_scratch=job_scratch,
                        initial_workers=workers,
                        fixed_workers=(max_workers is not None),
                        max_shard_bytes=max_shard_raw,
                        already_done_bytes=already_done_bytes,
                        start_time=start_time,
                        progress_cb=progress_cb,
                    )
                else:
                    for shard, status in shards_with_status:
                        if status == "DONE":
                            if progress_cb:
                                progress_cb(
                                    JobProgressEvent(
                                        phase="SKIP",
                                        shard_index=shard.index + 1,
                                        total_shards=total_shards,
                                        completed_bytes=already_done_bytes + session_bytes,
                                        total_bytes=job.total_bytes,
                                        message=f"Skipping already completed {shard.filename}",
                                    )
                                )
                            continue

                        shard_files = self.store.get_files_for_shard(job_id, shard.index)
                        remote_shard_path = provider.join(shards_remote_dir, shard.filename)
                        direct_dest = provider.direct_local_path(remote_shard_path)

                        if direct_dest is not None:
                            tar_dest = direct_dest
                            cleanup_after = False
                        else:
                            job_scratch.mkdir(parents=True, exist_ok=True)
                            tar_dest = job_scratch / shard.filename
                            cleanup_after = True

                        def _on_pack_bytes(n: int) -> None:
                            nonlocal session_bytes
                            session_bytes += n
                            if progress_cb:
                                elapsed = max(0.001, time.monotonic() - start_time)
                                progress_cb(
                                    JobProgressEvent(
                                        phase="PACKING",
                                        shard_index=shard.index + 1,
                                        total_shards=total_shards,
                                        completed_bytes=already_done_bytes + session_bytes,
                                        total_bytes=job.total_bytes,
                                        message=f"Packing {shard.filename} ({shard.file_count} files)",
                                        speed_bps=session_bytes / elapsed,
                                    )
                                )

                        write_shard_tar(
                            source_root=job.local_path,
                            shard=shard,
                            shard_files=shard_files,
                            dest_tar_path=tar_dest,
                            byte_progress_cb=_on_pack_bytes,
                        )

                        if not direct_dest:
                            def _on_upload_line(line: str) -> None:
                                if progress_cb:
                                    elapsed = max(0.001, time.monotonic() - start_time)
                                    progress_cb(
                                        JobProgressEvent(
                                            phase="UPLOADING",
                                            shard_index=shard.index + 1,
                                            total_shards=total_shards,
                                            completed_bytes=already_done_bytes + session_bytes,
                                            total_bytes=job.total_bytes,
                                            message=f"Uploading {shard.filename}: {line}",
                                            speed_bps=session_bytes / elapsed,
                                        )
                                    )

                            # Final verify_remote_shards audits every shard's size + MD5 in one call
                            provider.upload_file(
                                local_path=tar_dest,
                                remote_path=remote_shard_path,
                                expected_md5="",
                                progress_cb=_on_upload_line,
                            )
                            if cleanup_after and tar_dest.exists():
                                try:
                                    tar_dest.unlink()
                                except OSError:
                                    pass

                        self.store.mark_shard_done(job_id, shard, updated_files=shard_files)

                # Finalize: actively verify EVERY shard on destination BEFORE writing manifest & status.json!
                self.store.update_job_status(job_id, "VERIFYING")
                if progress_cb:
                    progress_cb(
                        JobProgressEvent(
                            phase="FINALIZING",
                            shard_index=total_shards,
                            total_shards=total_shards,
                            completed_bytes=job.total_bytes,
                            total_bytes=job.total_bytes,
                            message="Verifying all shards on destination before marking COMPLETE...",
                        )
                    )

                final_shards = [s for s, _ in self.store.get_shards(job_id)]
                remote_ok, remote_errors = provider.verify_remote_shards(shards_remote_dir, final_shards)
                if not remote_ok:
                    # Reset any missing/mismatched shards to PENDING so Resume automatically repairs them
                    for s in final_shards:
                        if any(s.filename in err for err in remote_errors):
                            self.store.reset_shard_pending(job_id, s.index)
                    detail = "; ".join(remote_errors[:5])
                    raise RuntimeError(
                        f"Destination shard verification failed ({len(remote_errors)} issue(s)); "
                        f"backup NOT marked COMPLETE: {detail}"
                    )

                final_files = self.store.get_all_files(job_id)
                final_manifest = _build_manifest_dict(job, final_shards, final_files, extra)
                manifest_bytes = json.dumps(final_manifest, indent=2, ensure_ascii=False).encode("utf-8")
                manifest_sha256 = hashlib.sha256(manifest_bytes).hexdigest()

                provider.write_bytes(
                    provider.join(job.remote_backup_path, "manifest.json"),
                    manifest_bytes,
                )

                msg_dict = extra.get("latest_msgstore") or {}
                status_payload = {
                    "format_version": FORMAT_VERSION,
                    "backup_id": job.backup_id,
                    "state": "COMPLETE",
                    "completed_at": utc_now_iso(),
                    "source_device": job.source_device,
                    "whatsapp_variant": extra.get("variant", "com.whatsapp"),
                    "total_files": len(final_files),
                    "total_bytes": sum(f.size for f in final_files),
                    "shard_count": len(final_shards),
                    "manifest_sha256": manifest_sha256,
                    "latest_msgstore_mtime": msg_dict.get("mtime_iso", ""),
                }
                provider.write_json(
                    provider.join(job.remote_backup_path, "status.json"),
                    status_payload,
                )

                self.store.update_job_status(job_id, "COMPLETED")
                if job_scratch.exists():
                    shutil.rmtree(job_scratch, ignore_errors=True)

            except KeyboardInterrupt:
                self.store.update_job_status(job_id, "PAUSED", "Paused by user (Ctrl+C)")
                raise
            except Exception as exc:
                self.store.update_job_status(job_id, "FAILED", str(exc))
                raise

        updated = self.store.get_job(job_id)
        assert updated is not None
        return updated

    def _run_parallel_upload(
        self,
        job: JobRecord,
        provider: StorageProvider,
        shards_with_status: list[tuple[ShardInfo, str]],
        shards_remote_dir: str,
        job_scratch: Path,
        initial_workers: int,
        fixed_workers: bool,
        max_shard_bytes: int,
        already_done_bytes: int,
        start_time: float,
        progress_cb: Optional[ProgressCallback],
    ) -> None:
        """Adaptive pipeline: auto-scaled packer pool -> bounded queue(2) -> auto-scaled uploader pool."""
        total_shards = len(shards_with_status)
        pending: list[ShardInfo] = []
        done_count = 0

        for shard, status in shards_with_status:
            if status == "DONE":
                done_count += 1
            else:
                pending.append(shard)

        if done_count > 0 and progress_cb:
            progress_cb(
                JobProgressEvent(
                    phase="SKIP",
                    shard_index=done_count,
                    total_shards=total_shards,
                    completed_bytes=already_done_bytes,
                    total_bytes=job.total_bytes,
                    message=f"Skipped {done_count} already-completed shard(s)",
                )
            )

        if not pending:
            return

        job_scratch.mkdir(parents=True, exist_ok=True)
        avg_files = sum(s.file_count for s in pending) / max(1, len(pending))
        init_packers = 2 if avg_files >= 400 else 1
        max_transfers = initial_workers if fixed_workers else max(initial_workers, 6)
        q_cap = 2

        controller = AdaptiveController(
            scratch_root=self.scratch_root,
            max_shard_bytes=max_shard_bytes,
            initial_packers=init_packers,
            initial_transfers=initial_workers,
            max_transfers=max_transfers,
            queue_capacity=q_cap,
        )

        pending_q: queue.Queue[ShardInfo] = queue.Queue()
        for s in pending:
            pending_q.put(s)

        work_q: queue.Queue[Optional[tuple[ShardInfo, list[FileEntry], Path]]] = queue.Queue(maxsize=q_cap)
        stop_event = threading.Event()
        packers_done = threading.Event()
        state_lock = threading.Lock()
        first_error: list[BaseException] = []
        uploaded_session_bytes = [0]
        completed_shards = [done_count]
        remaining_packers = [controller.max_packers]

        def _record_error(exc: BaseException) -> None:
            with state_lock:
                if not first_error:
                    first_error.append(exc)
            stop_event.set()
            controller.notify_all()
            term = getattr(provider, "terminate_active_transfers", None)
            if callable(term):
                term()

        def _emit_aggregate(phase: str = "PIPELINE") -> None:
            if not progress_cb:
                return
            act_p, des_p, act_u, des_u = controller.snapshot()
            with state_lock:
                elapsed = max(0.001, time.monotonic() - start_time)
                done_b = already_done_bytes + uploaded_session_bytes[0]
                spd = uploaded_session_bytes[0] / elapsed
                done_s = completed_shards[0]
            msg = f"P:{act_p}/{des_p} U:{act_u}/{des_u} Q:{work_q.qsize()}"
            progress_cb(
                JobProgressEvent(
                    phase=phase,
                    shard_index=done_s,
                    total_shards=total_shards,
                    completed_bytes=done_b,
                    total_bytes=job.total_bytes,
                    message=msg,
                    speed_bps=spd,
                )
            )

        def _packer_worker() -> None:
            try:
                while not stop_event.is_set():
                    if not controller.acquire_packer_slot(stop_event):
                        break
                    shard: Optional[ShardInfo] = None
                    try:
                        try:
                            shard = pending_q.get_nowait()
                        except queue.Empty:
                            break
                        shard_files = self.store.get_files_for_shard(job.job_id, shard.index)
                        tar_dest = job_scratch / shard.filename
                        _emit_aggregate()
                        write_shard_tar(
                            source_root=job.local_path,
                            shard=shard,
                            shard_files=shard_files,
                            dest_tar_path=tar_dest,
                        )
                        handed_off = False
                        waited_full = False
                        while not stop_event.is_set():
                            try:
                                work_q.put((shard, shard_files, tar_dest), timeout=0.2)
                                handed_off = True
                                break
                            except queue.Full:
                                if not waited_full:
                                    controller.record_backpressure()
                                    waited_full = True
                                continue
                        if not handed_off and tar_dest.exists():
                            try:
                                tar_dest.unlink()
                            except OSError:
                                pass
                            break
                    finally:
                        controller.release_packer_slot()
                    if shard is None:
                        break
            except BaseException as exc:
                _record_error(exc)
            finally:
                with state_lock:
                    remaining_packers[0] -= 1
                    is_last = remaining_packers[0] == 0
                if is_last:
                    packers_done.set()
                    for _ in range(controller.max_transfers):
                        while not stop_event.is_set():
                            try:
                                work_q.put(None, timeout=0.2)
                                break
                            except queue.Full:
                                continue

        def _uploader_worker() -> None:
            while not stop_event.is_set():
                if not controller.acquire_transfer_slot(stop_event):
                    break
                try:
                    item: Optional[tuple[ShardInfo, list[FileEntry], Path]] = None
                    got_item = False
                    starved_once = False
                    while not stop_event.is_set():
                        try:
                            item = work_q.get(timeout=0.2)
                            got_item = True
                            break
                        except queue.Empty:
                            if packers_done.is_set() and work_q.empty():
                                break
                            if not starved_once:
                                controller.record_starvation()
                                starved_once = True
                            continue
                    if not got_item or item is None:
                        break

                    shard, shard_files, tar_dest = item
                    remote_shard_path = provider.join(shards_remote_dir, shard.filename)
                    _emit_aggregate()
                    try:
                        def _on_rclone_line(line: str) -> None:
                            if is_rate_limit_message(line):
                                controller.record_rate_limit()
                            _emit_aggregate()

                        provider.upload_file(
                            local_path=tar_dest,
                            remote_path=remote_shard_path,
                            expected_md5="",
                            progress_cb=_on_rclone_line,
                        )
                        self.store.mark_shard_done(job.job_id, shard, updated_files=shard_files)
                        with state_lock:
                            uploaded_session_bytes[0] += shard.raw_bytes
                            completed_shards[0] += 1
                        controller.record_shard_transferred(shard.raw_bytes)
                        _emit_aggregate()
                    except BaseException as exc:
                        if is_rate_limit_message(str(exc)):
                            controller.record_rate_limit()
                        if not stop_event.is_set():
                            _record_error(exc)
                    finally:
                        if tar_dest.exists():
                            try:
                                tar_dest.unlink()
                            except OSError:
                                pass
                finally:
                    controller.release_transfer_slot()

        threads: list[threading.Thread] = [
            threading.Thread(target=_packer_worker, name=f"wa-packer-{i}", daemon=True)
            for i in range(controller.max_packers)
        ]
        for idx in range(controller.max_transfers):
            threads.append(
                threading.Thread(target=_uploader_worker, name=f"wa-uploader-{idx}", daemon=True)
            )
        for t in threads:
            t.start()

        try:
            while any(t.is_alive() for t in threads):
                for t in threads:
                    t.join(timeout=0.2)
        except KeyboardInterrupt:
            stop_event.set()
            controller.notify_all()
            term = getattr(provider, "terminate_active_transfers", None)
            if callable(term):
                term()
            for t in threads:
                t.join(timeout=2.0)
            shutil.rmtree(job_scratch, ignore_errors=True)
            raise

        if first_error:
            raise first_error[0]


class RestoreOrchestrator:
    """Creates and executes resumable WhatsApp download/restore jobs with SHA-256 verification."""

    def __init__(self, store: JobStore, scratch_root: Optional[Path] = None):
        self.store = store
        self.scratch_root = scratch_root or (DEFAULT_STATE_DIR / "scratch")

    def create_job(
        self,
        backup: BackupSummary,
        provider: StorageProvider,
        master_dir: str,
        local_dest_dir: str,
        use_staging_adb: bool = False,
        final_whatsapp_dest: str = DEFAULT_WHATSAPP_DEST,
        merge_strategy: str = "",
        skip_rel_paths: Optional[set[str]] = None,
        preloaded_manifest: Optional[dict[str, Any]] = None,
    ) -> JobRecord:
        if backup.state != "COMPLETE":
            raise ValueError(
                f"Backup '{backup.backup_id}' is not COMPLETE (state={backup.state}) and cannot be restored."
            )

        if preloaded_manifest is not None:
            manifest = preloaded_manifest
        else:
            manifest = load_verified_manifest(backup, provider)

        shards = [ShardInfo.from_dict(s) for s in manifest.get("shards", [])]
        files = [FileEntry.from_dict(f) for f in manifest.get("files", [])]
        now = utc_now_iso()
        skip_set = set(skip_rel_paths) if skip_rel_paths else set()

        extra = {
            "empty_dirs": manifest.get("empty_dirs", []),
            "use_staging_adb": use_staging_adb,
            "final_whatsapp_dest": final_whatsapp_dest,
            "latest_msgstore": manifest.get("latest_msgstore"),
            "adb_script_path": "",
            "merge_strategy": merge_strategy,
            "skip_rel_paths": sorted(skip_set),
        }

        job = JobRecord(
            job_id=f"dn_{uuid.uuid4().hex[:10]}",
            job_type="DOWNLOAD",
            status="PLANNING",
            backup_id=backup.backup_id,
            provider_type=provider.provider_type,
            provider_config_json=json.dumps(provider.config_dict()),
            remote_master_path=master_dir,
            remote_backup_path=backup.remote_folder,
            local_path=local_dest_dir,
            source_device=backup.source_device or manifest.get("source_device", ""),
            total_files=len(files),
            total_bytes=int(manifest.get("total_bytes", sum(f.size for f in files))),
            total_shards=len(shards),
            completed_shards=0,
            transferred_bytes=0,
            created_at=now,
            updated_at=now,
            extra_json=json.dumps(extra),
        )
        self.store.create_job(job, shards, files)

        # In Merge Mode, pre-mark shards whose files are 100% skipped as DONE so we don't download them!
        if skip_set:
            files_by_shard: dict[int, list[FileEntry]] = {}
            for fe in files:
                files_by_shard.setdefault(fe.shard_index, []).append(fe)
            for s in shards:
                s_files = files_by_shard.get(s.index, [])
                if s_files and all(f.rel_path in skip_set for f in s_files):
                    self.store.mark_shard_done(job.job_id, s)
            refreshed = self.store.get_job(job.job_id)
            if refreshed is not None:
                job = refreshed

        return job

    def run_job(
        self,
        job_id: str,
        provider: Optional[StorageProvider] = None,
        progress_cb: Optional[ProgressCallback] = None,
        max_workers: Optional[int] = None,
    ) -> tuple[JobRecord, dict[str, Any]]:
        job = self.store.get_job(job_id)
        if not job:
            raise ValueError(f"Job not found: {job_id}")
        if provider is None:
            provider = build_provider(job.provider_type, job.provider_config_json)

        extra = json.loads(job.extra_json or "{}")
        skip_rel_paths: set[str] = set(extra.get("skip_rel_paths") or [])
        shards_with_status = self.store.get_shards(job_id)
        total_shards = len(shards_with_status)
        job_scratch = self.scratch_root / job_id
        dest_root = Path(job.local_path)
        shards_remote_dir = provider.join(job.remote_backup_path, "shards")

        max_shard_sz = max((s.tar_bytes or s.raw_bytes for s, _ in shards_with_status), default=DEFAULT_SHARD_BYTES)
        workers = choose_worker_count(provider, self.scratch_root, max_shard_sz, requested=max_workers)

        start_time = time.monotonic()
        session_bytes = 0
        already_done_bytes = sum(s.raw_bytes for s, st in shards_with_status if st == "DONE")
        verification_report: dict[str, Any] = {}

        with hold_runner_lock(self.store, job=job), TermuxWakeLock():
            self.store.update_job_status(job_id, "RUNNING")
            try:
                dest_root.mkdir(parents=True, exist_ok=True)
                for empty_rel in extra.get("empty_dirs", []):
                    parts = [p for p in empty_rel.split("/") if p not in ("", ".", "..")]
                    if parts:
                        (dest_root / Path(*parts)).mkdir(parents=True, exist_ok=True)

                if workers > 1 and provider.direct_local_path("") is None:
                    self._run_parallel_download(
                        job=job,
                        provider=provider,
                        shards_with_status=shards_with_status,
                        shards_remote_dir=shards_remote_dir,
                        job_scratch=job_scratch,
                        dest_root=dest_root,
                        initial_workers=workers,
                        fixed_workers=(max_workers is not None),
                        max_shard_bytes=max_shard_sz,
                        already_done_bytes=already_done_bytes,
                        start_time=start_time,
                        progress_cb=progress_cb,
                        skip_rel_paths=skip_rel_paths,
                    )
                else:
                    for shard, status in shards_with_status:
                        if status == "DONE":
                            if progress_cb:
                                progress_cb(
                                    JobProgressEvent(
                                        phase="SKIP",
                                        shard_index=shard.index + 1,
                                        total_shards=total_shards,
                                        completed_bytes=already_done_bytes + session_bytes,
                                        total_bytes=job.total_bytes,
                                        message=f"Skipping already restored {shard.filename}",
                                    )
                                )
                            continue

                        remote_shard_path = provider.join(shards_remote_dir, shard.filename)
                        direct_src = provider.direct_local_path(remote_shard_path)

                        if direct_src is not None:
                            local_tar = direct_src
                            cleanup_after = False
                        else:
                            job_scratch.mkdir(parents=True, exist_ok=True)
                            local_tar = job_scratch / shard.filename
                            cleanup_after = True

                            def _on_dl_line(line: str) -> None:
                                if progress_cb:
                                    elapsed = max(0.001, time.monotonic() - start_time)
                                    progress_cb(
                                        JobProgressEvent(
                                            phase="DOWNLOADING",
                                            shard_index=shard.index + 1,
                                            total_shards=total_shards,
                                            completed_bytes=already_done_bytes + session_bytes,
                                            total_bytes=job.total_bytes,
                                            message=f"Downloading {shard.filename}: {line}",
                                            speed_bps=session_bytes / elapsed,
                                        )
                                    )

                            provider.download_file(
                                remote_path=remote_shard_path,
                                local_path=local_tar,
                                progress_cb=_on_dl_line,
                            )

                        shard_files = self.store.get_files_for_shard(job_id, shard.index)
                        expected_hashes = {f.rel_path: f.sha256 for f in shard_files if f.sha256}

                        def _on_extract_bytes(n: int) -> None:
                            nonlocal session_bytes
                            session_bytes += n
                            if progress_cb:
                                elapsed = max(0.001, time.monotonic() - start_time)
                                progress_cb(
                                    JobProgressEvent(
                                        phase="EXTRACTING",
                                        shard_index=shard.index + 1,
                                        total_shards=total_shards,
                                        completed_bytes=already_done_bytes + session_bytes,
                                        total_bytes=job.total_bytes,
                                        message=f"Verifying & extracting {shard.filename} ({shard.file_count} files)",
                                        speed_bps=session_bytes / elapsed,
                                    )
                                )

                        extract_shard_tar(
                            tar_path=local_tar,
                            dest_root=dest_root,
                            expected_sha256=shard.sha256,
                            expected_file_hashes=expected_hashes,
                            byte_progress_cb=_on_extract_bytes,
                            skip_rel_paths=skip_rel_paths or None,
                        )

                        if cleanup_after and local_tar.exists():
                            try:
                                local_tar.unlink()
                            except OSError:
                                pass

                        self.store.mark_shard_done(job_id, shard)

                # Post-restore verification
                self.store.update_job_status(job_id, "VERIFYING")
                if progress_cb:
                    progress_cb(
                        JobProgressEvent(
                            phase="VERIFYING",
                            shard_index=total_shards,
                            total_shards=total_shards,
                            completed_bytes=job.total_bytes,
                            total_bytes=job.total_bytes,
                            message="Running post-restore integrity audit...",
                        )
                    )

                all_files = self.store.get_all_files(job_id)
                verification_report = verify_restored_files(
                    dest_root,
                    all_files,
                    deep_sha256=False,
                    skip_rel_paths=skip_rel_paths or None,
                )
                if not verification_report["ok"]:
                    raise RuntimeError(
                        f"Post-restore verification failed: {verification_report['missing_count']} missing, "
                        f"{verification_report['mismatch_count']} mismatched"
                    )

                if extra.get("use_staging_adb"):
                    script_path = dest_root.parent / "move_to_whatsapp_adb.sh"
                    save_adb_move_script(
                        script_path=script_path,
                        staging_whatsapp_dir=str(dest_root),
                        final_whatsapp_dir=extra.get("final_whatsapp_dest", DEFAULT_WHATSAPP_DEST),
                        expected_file_count=len(all_files),
                    )
                    verification_report["adb_script_path"] = str(script_path)

                self.store.update_job_status(job_id, "COMPLETED")
                if job_scratch.exists():
                    shutil.rmtree(job_scratch, ignore_errors=True)

            except KeyboardInterrupt:
                self.store.update_job_status(job_id, "PAUSED", "Paused by user (Ctrl+C)")
                raise
            except Exception as exc:
                self.store.update_job_status(job_id, "FAILED", str(exc))
                raise

        updated = self.store.get_job(job_id)
        assert updated is not None
        return updated, verification_report

    def _run_parallel_download(
        self,
        job: JobRecord,
        provider: StorageProvider,
        shards_with_status: list[tuple[ShardInfo, str]],
        shards_remote_dir: str,
        job_scratch: Path,
        dest_root: Path,
        initial_workers: int,
        fixed_workers: bool,
        max_shard_bytes: int,
        already_done_bytes: int,
        start_time: float,
        progress_cb: Optional[ProgressCallback],
        skip_rel_paths: Optional[set[str]] = None,
    ) -> None:
        """Adaptive pipeline: auto-scaled parallel downloaders -> sequential verified extractor."""
        total_shards = len(shards_with_status)
        pending: list[ShardInfo] = []
        done_count = 0

        for shard, status in shards_with_status:
            if status == "DONE":
                done_count += 1
            else:
                pending.append(shard)

        if done_count > 0 and progress_cb:
            progress_cb(
                JobProgressEvent(
                    phase="SKIP",
                    shard_index=done_count,
                    total_shards=total_shards,
                    completed_bytes=already_done_bytes,
                    total_bytes=job.total_bytes,
                    message=f"Skipped {done_count} already-restored shard(s)",
                )
            )

        if not pending:
            return

        job_scratch.mkdir(parents=True, exist_ok=True)
        max_transfers = initial_workers if fixed_workers else max(initial_workers, 6)
        controller = AdaptiveController(
            scratch_root=self.scratch_root,
            max_shard_bytes=max_shard_bytes,
            initial_packers=1,
            max_packers=1,
            initial_transfers=initial_workers,
            max_transfers=max_transfers,
            queue_capacity=2,
        )

        pending_q: queue.Queue[ShardInfo] = queue.Queue()
        for s in pending:
            pending_q.put(s)

        ready_q: queue.Queue[tuple[ShardInfo, Path]] = queue.Queue(maxsize=2)
        stop_event = threading.Event()
        state_lock = threading.Lock()
        first_error: list[BaseException] = []
        restored_session_bytes = [0]
        completed_shards = [done_count]
        active_extract = [0]

        def _record_error(exc: BaseException) -> None:
            with state_lock:
                if not first_error:
                    first_error.append(exc)
            stop_event.set()
            controller.notify_all()
            term = getattr(provider, "terminate_active_transfers", None)
            if callable(term):
                term()

        def _emit_aggregate() -> None:
            if not progress_cb:
                return
            _, _, act_d, des_d = controller.snapshot()
            with state_lock:
                elapsed = max(0.001, time.monotonic() - start_time)
                done_b = already_done_bytes + restored_session_bytes[0]
                spd = restored_session_bytes[0] / elapsed
                done_s = completed_shards[0]
                act_e = active_extract[0]
            ext_str = f" E:#{act_e}" if act_e else ""
            progress_cb(
                JobProgressEvent(
                    phase="PIPELINE",
                    shard_index=done_s,
                    total_shards=total_shards,
                    completed_bytes=done_b,
                    total_bytes=job.total_bytes,
                    message=f"D:{act_d}/{des_d} Q:{ready_q.qsize()}{ext_str}",
                    speed_bps=spd,
                )
            )

        def _dl_worker() -> None:
            while not stop_event.is_set():
                if not controller.acquire_transfer_slot(stop_event):
                    return
                try:
                    try:
                        shard = pending_q.get_nowait()
                    except queue.Empty:
                        return
                    local_tar = job_scratch / shard.filename
                    remote_shard_path = provider.join(shards_remote_dir, shard.filename)
                    _emit_aggregate()
                    try:
                        def _on_dl_line(line: str) -> None:
                            if is_rate_limit_message(line):
                                controller.record_rate_limit()
                            _emit_aggregate()

                        provider.download_file(
                            remote_path=remote_shard_path,
                            local_path=local_tar,
                            progress_cb=_on_dl_line,
                        )
                        handed_off = False
                        while not stop_event.is_set():
                            try:
                                ready_q.put((shard, local_tar), timeout=0.2)
                                handed_off = True
                                break
                            except queue.Full:
                                continue
                        if not handed_off and local_tar.exists():
                            try:
                                local_tar.unlink()
                            except OSError:
                                pass
                    except BaseException as exc:
                        if is_rate_limit_message(str(exc)):
                            controller.record_rate_limit()
                        if local_tar.exists():
                            try:
                                local_tar.unlink()
                            except OSError:
                                pass
                        if not stop_event.is_set():
                            _record_error(exc)
                        return
                finally:
                    controller.release_transfer_slot()

        dl_threads = [
            threading.Thread(target=_dl_worker, name=f"wa-dl-{i}", daemon=True)
            for i in range(controller.max_transfers)
        ]
        for t in dl_threads:
            t.start()

        extracted_in_session = 0
        try:
            while extracted_in_session < len(pending):
                if first_error:
                    break
                try:
                    shard, local_tar = ready_q.get(timeout=0.2)
                except queue.Empty:
                    if not any(t.is_alive() for t in dl_threads) and ready_q.empty():
                        break
                    continue

                with state_lock:
                    active_extract[0] = shard.index + 1
                _emit_aggregate()
                try:
                    shard_files = self.store.get_files_for_shard(job.job_id, shard.index)
                    expected_hashes = {f.rel_path: f.sha256 for f in shard_files if f.sha256}
                    extract_shard_tar(
                        tar_path=local_tar,
                        dest_root=dest_root,
                        expected_sha256=shard.sha256,
                        expected_file_hashes=expected_hashes,
                        skip_rel_paths=skip_rel_paths or None,
                    )
                    self.store.mark_shard_done(job.job_id, shard)
                    extracted_in_session += 1
                    with state_lock:
                        restored_session_bytes[0] += shard.raw_bytes
                        completed_shards[0] += 1
                    controller.record_shard_transferred(shard.raw_bytes)
                    _emit_aggregate()
                finally:
                    with state_lock:
                        active_extract[0] = 0
                    if local_tar.exists():
                        try:
                            local_tar.unlink()
                        except OSError:
                            pass
        except KeyboardInterrupt:
            stop_event.set()
            controller.notify_all()
            term = getattr(provider, "terminate_active_transfers", None)
            if callable(term):
                term()
            for t in dl_threads:
                t.join(timeout=2.0)
            shutil.rmtree(job_scratch, ignore_errors=True)
            raise
        except BaseException:
            stop_event.set()
            controller.notify_all()
            term = getattr(provider, "terminate_active_transfers", None)
            if callable(term):
                term()
            for t in dl_threads:
                t.join(timeout=2.0)
            raise

        for t in dl_threads:
            t.join(timeout=2.0)
        if first_error:
            raise first_error[0]


def load_verified_manifest(backup: BackupSummary, provider: StorageProvider) -> dict[str, Any]:
    """Download and SHA-256 verify `manifest.json` for a completed backup."""
    manifest_raw = provider.read_bytes(provider.join(backup.remote_folder, "manifest.json"))
    if manifest_raw is None:
        raise FileNotFoundError(f"manifest.json missing in backup {backup.remote_folder}")
    if backup.manifest_sha256:
        actual_msha = hashlib.sha256(manifest_raw).hexdigest()
        if actual_msha.lower() != backup.manifest_sha256.lower():
            raise ValueError(
                f"manifest.json SHA-256 mismatch: expected {backup.manifest_sha256}, got {actual_msha}"
            )
    return json.loads(manifest_raw.decode("utf-8"))


# 2-second mtime tolerance accounts for Android FUSE / FAT32 / TAR timestamp granularity
MERGE_MTIME_TOLERANCE_NS = 2_000_000_000


@dataclass
class MergeImpact:
    """Dry-run impact preview comparing an existing destination tree against a backup manifest."""

    strategy: str  # "override_name" | "override_date"
    will_add: list[str] = field(default_factory=list)
    will_add_bytes: int = 0
    will_override: list[str] = field(default_factory=list)
    will_override_bytes: int = 0
    will_skip: list[str] = field(default_factory=list)
    will_skip_bytes: int = 0
    skipped_newer_count: int = 0
    skipped_identical_count: int = 0
    untouched_existing: list[str] = field(default_factory=list)
    untouched_existing_bytes: int = 0
    skipped_db_files: list[str] = field(default_factory=list)
    net_extra_bytes: int = 0
    shards_to_download: int = 0
    total_shards: int = 0

    @property
    def skip_rel_paths_set(self) -> set[str]:
        return set(self.will_skip)


def scan_existing_tree_metadata(dest_root: str | Path) -> dict[str, tuple[int, int]]:
    """Fast metadata-only scan of an existing destination folder -> {rel_posix: (size, mtime_ns)}."""
    root = Path(dest_root)
    existing: dict[str, tuple[int, int]] = {}
    if not root.is_dir():
        return existing

    root_str = str(root)
    for dirpath, _dirnames, filenames in os.walk(root_str, followlinks=False):
        rel_dir = os.path.relpath(dirpath, root_str)
        rel_dir_posix = "" if rel_dir == "." else rel_dir.replace("\\", "/")
        for fname in filenames:
            if fname.startswith(".wa_tmp_"):
                continue
            full = os.path.join(dirpath, fname)
            try:
                st = os.lstat(full)
            except OSError:
                continue
            rel_posix = f"{rel_dir_posix}/{fname}" if rel_dir_posix else fname
            existing[rel_posix] = (st.st_size, st.st_mtime_ns)
    return existing


def analyze_merge_impact(
    existing_map: dict[str, tuple[int, int]],
    backup_files: list[FileEntry],
    strategy: str,
    total_shards: int = 0,
) -> MergeImpact:
    """
    Compare `existing_map` (from destination) vs `backup_files` (from manifest.json)
    under either:
      - 'override_name': overwrite every matching path with backup's version regardless of date
      - 'override_date': keep existing file when newer (or identical date & size); overwrite older
    """
    if strategy not in ("override_name", "override_date"):
        raise ValueError(f"Unsupported merge strategy: {strategy!r}")

    impact = MergeImpact(strategy=strategy, total_shards=total_shards)
    backup_paths: set[str] = set()
    needed_shards: set[int] = set()
    override_delta = 0

    for entry in backup_files:
        rel = entry.rel_path
        backup_paths.add(rel)
        ex = existing_map.get(rel)
        if ex is None:
            impact.will_add.append(rel)
            impact.will_add_bytes += entry.size
            needed_shards.add(entry.shard_index)
            continue

        ex_size, ex_mtime_ns = ex
        if strategy == "override_name":
            impact.will_override.append(rel)
            impact.will_override_bytes += entry.size
            override_delta += max(0, entry.size - ex_size)
            needed_shards.add(entry.shard_index)
        else:
            # override_date: keep existing if strictly newer, OR same timestamp (within 2s) and same size
            diff_ns = ex_mtime_ns - entry.mtime_ns
            if diff_ns > MERGE_MTIME_TOLERANCE_NS:
                impact.will_skip.append(rel)
                impact.will_skip_bytes += entry.size
                impact.skipped_newer_count += 1
                if rel.startswith("Databases/") or rel.startswith("Backups/"):
                    impact.skipped_db_files.append(rel)
            elif abs(diff_ns) <= MERGE_MTIME_TOLERANCE_NS and ex_size == entry.size:
                impact.will_skip.append(rel)
                impact.will_skip_bytes += entry.size
                impact.skipped_identical_count += 1
            else:
                impact.will_override.append(rel)
                impact.will_override_bytes += entry.size
                override_delta += max(0, entry.size - ex_size)
                needed_shards.add(entry.shard_index)

    for rel, (ex_size, _ex_mtime) in existing_map.items():
        if rel not in backup_paths:
            impact.untouched_existing.append(rel)
            impact.untouched_existing_bytes += ex_size

    impact.will_add.sort()
    impact.will_override.sort()
    impact.will_skip.sort()
    impact.untouched_existing.sort()
    impact.skipped_db_files.sort()
    impact.net_extra_bytes = impact.will_add_bytes + override_delta
    impact.shards_to_download = len(needed_shards)
    return impact


def verify_restored_files(
    dest_root: str | Path,
    expected_files: list[FileEntry],
    deep_sha256: bool = True,
    skip_rel_paths: Optional[set[str]] = None,
) -> dict[str, Any]:
    """Verify every expected file exists at dest_root with matching size (and optional SHA-256).

    Files in `skip_rel_paths` (preserved existing files in Merge Mode) are checked for
    presence on disk without requiring size/hash equality against the backup copy.
    """
    root = Path(dest_root)
    missing: list[str] = []
    mismatched: list[str] = []
    verified_bytes = 0
    skipped_verified = 0

    for entry in expected_files:
        p = root / Path(*entry.rel_path.split("/"))
        if not p.is_file():
            missing.append(entry.rel_path)
            continue
        st_size = p.stat().st_size
        if skip_rel_paths and entry.rel_path in skip_rel_paths:
            skipped_verified += 1
            verified_bytes += st_size
            continue
        if st_size != entry.size:
            mismatched.append(f"{entry.rel_path} (size {st_size} != {entry.size})")
            continue
        if deep_sha256 and entry.sha256:
            actual_sha, _, _ = compute_file_hashes(p)
            if actual_sha.lower() != entry.sha256.lower():
                mismatched.append(f"{entry.rel_path} (sha256 mismatch)")
                continue
        verified_bytes += st_size

    return {
        "ok": not missing and not mismatched,
        "expected_files": len(expected_files),
        "verified_files": len(expected_files) - len(missing) - len(mismatched),
        "skipped_preserved_files": skipped_verified,
        "verified_bytes": verified_bytes,
        "missing_count": len(missing),
        "mismatch_count": len(mismatched),
        "missing_sample": missing[:10],
        "mismatch_sample": mismatched[:10],
    }
