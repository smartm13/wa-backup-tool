"""Resumable Backup (Upload) and Restore (Download) orchestrators with integrity verification."""

from __future__ import annotations

import hashlib
import json
import os
import shutil
import subprocess
import time
import uuid
from datetime import datetime
from pathlib import Path
from typing import Any, Callable, Optional

from . import DEFAULT_SHARD_BYTES, FORMAT_VERSION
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
from .scanner import DEFAULT_WHATSAPP_DEST, slugify_device
from .tar_engine import (
    compute_file_hashes,
    extract_shard_tar,
    plan_shards,
    write_shard_tar,
)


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

        self.store.update_job_status(job_id, "RUNNING")
        start_time = time.monotonic()
        session_bytes = 0
        already_done_bytes = sum(s.raw_bytes for s, st in shards_with_status if st == "DONE")

        with TermuxWakeLock():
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

                    shard_bytes_read = 0

                    def _on_pack_bytes(n: int) -> None:
                        nonlocal shard_bytes_read, session_bytes
                        shard_bytes_read += n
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

                        provider.upload_file(
                            local_path=tar_dest,
                            remote_path=remote_shard_path,
                            expected_md5=shard.md5,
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
    ) -> JobRecord:
        if backup.state != "COMPLETE":
            raise ValueError(
                f"Backup '{backup.backup_id}' is not COMPLETE (state={backup.state}) and cannot be restored."
            )

        manifest_raw = provider.read_bytes(provider.join(backup.remote_folder, "manifest.json"))
        if manifest_raw is None:
            raise FileNotFoundError(f"manifest.json missing in backup {backup.remote_folder}")

        if backup.manifest_sha256:
            actual_msha = hashlib.sha256(manifest_raw).hexdigest()
            if actual_msha.lower() != backup.manifest_sha256.lower():
                raise ValueError(
                    f"manifest.json SHA-256 mismatch: expected {backup.manifest_sha256}, got {actual_msha}"
                )

        manifest = json.loads(manifest_raw.decode("utf-8"))
        shards = [ShardInfo.from_dict(s) for s in manifest.get("shards", [])]
        files = [FileEntry.from_dict(f) for f in manifest.get("files", [])]
        now = utc_now_iso()

        extra = {
            "empty_dirs": manifest.get("empty_dirs", []),
            "use_staging_adb": use_staging_adb,
            "final_whatsapp_dest": final_whatsapp_dest,
            "latest_msgstore": manifest.get("latest_msgstore"),
            "adb_script_path": "",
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
        return job

    def run_job(
        self,
        job_id: str,
        provider: Optional[StorageProvider] = None,
        progress_cb: Optional[ProgressCallback] = None,
    ) -> tuple[JobRecord, dict[str, Any]]:
        job = self.store.get_job(job_id)
        if not job:
            raise ValueError(f"Job not found: {job_id}")
        if provider is None:
            provider = build_provider(job.provider_type, job.provider_config_json)

        extra = json.loads(job.extra_json or "{}")
        shards_with_status = self.store.get_shards(job_id)
        total_shards = len(shards_with_status)
        job_scratch = self.scratch_root / job_id
        dest_root = Path(job.local_path)
        shards_remote_dir = provider.join(job.remote_backup_path, "shards")

        self.store.update_job_status(job_id, "RUNNING")
        start_time = time.monotonic()
        session_bytes = 0
        already_done_bytes = sum(s.raw_bytes for s, st in shards_with_status if st == "DONE")
        verification_report: dict[str, Any] = {}

        with TermuxWakeLock():
            try:
                dest_root.mkdir(parents=True, exist_ok=True)
                for empty_rel in extra.get("empty_dirs", []):
                    parts = [p for p in empty_rel.split("/") if p not in ("", ".", "..")]
                    if parts:
                        (dest_root / Path(*parts)).mkdir(parents=True, exist_ok=True)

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
                verification_report = verify_restored_files(dest_root, all_files, deep_sha256=False)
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


def verify_restored_files(
    dest_root: str | Path,
    expected_files: list[FileEntry],
    deep_sha256: bool = True,
) -> dict[str, Any]:
    """Verify every expected file exists at dest_root with matching size (and optional SHA-256)."""
    root = Path(dest_root)
    missing: list[str] = []
    mismatched: list[str] = []
    verified_bytes = 0

    for entry in expected_files:
        p = root / Path(*entry.rel_path.split("/"))
        if not p.is_file():
            missing.append(entry.rel_path)
            continue
        st_size = p.stat().st_size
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
        "verified_bytes": verified_bytes,
        "missing_count": len(missing),
        "mismatch_count": len(mismatched),
        "missing_sample": missing[:10],
        "mismatch_sample": mismatched[:10],
    }
