"""SQLite persistent job ledger for resumable upload & download jobs."""

from __future__ import annotations

import json
import os
import sqlite3
import threading
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path
from typing import Iterator, Optional

from .models import FileEntry, JobRecord, ShardInfo

DEFAULT_STATE_DIR = Path(os.environ.get("WA_BACKUP_STATE_DIR", Path.home() / ".wa-backup-tool"))


def utc_now_iso() -> str:
    return datetime.now(tz=timezone.utc).isoformat(timespec="seconds")


class JobStore:
    """Thread-safe SQLite repository for backup/restore jobs, shards, and file inventories."""

    def __init__(self, db_path: Optional[str | Path] = None):
        self._lock = threading.RLock()
        if db_path is None:
            DEFAULT_STATE_DIR.mkdir(parents=True, exist_ok=True)
            self.db_path = DEFAULT_STATE_DIR / "jobs.db"
        else:
            self.db_path = Path(db_path)
            self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._init_schema()

    @contextmanager
    def _connect(self) -> Iterator[sqlite3.Connection]:
        with self._lock:
            conn = sqlite3.connect(str(self.db_path), timeout=30.0)
            conn.row_factory = sqlite3.Row
            db_str = str(self.db_path).replace("\\", "/")
            # FUSE /sdcard storage does not reliably support WAL -shm mmap; use DELETE journal there
            if db_str.startswith("/sdcard/") or db_str.startswith("/storage/"):
                conn.execute("PRAGMA journal_mode=DELETE;")
            else:
                conn.execute("PRAGMA journal_mode=WAL;")
            conn.execute("PRAGMA foreign_keys=ON;")
            try:
                with conn:
                    yield conn
            finally:
                conn.close()

    def _init_schema(self) -> None:
        with self._connect() as conn:
            conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS jobs (
                    job_id TEXT PRIMARY KEY,
                    job_type TEXT NOT NULL,
                    status TEXT NOT NULL,
                    backup_id TEXT NOT NULL,
                    provider_type TEXT NOT NULL,
                    provider_config_json TEXT NOT NULL,
                    remote_master_path TEXT NOT NULL,
                    remote_backup_path TEXT NOT NULL,
                    local_path TEXT NOT NULL,
                    source_device TEXT NOT NULL,
                    total_files INTEGER NOT NULL,
                    total_bytes INTEGER NOT NULL,
                    total_shards INTEGER NOT NULL,
                    completed_shards INTEGER NOT NULL DEFAULT 0,
                    transferred_bytes INTEGER NOT NULL DEFAULT 0,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    error_message TEXT NOT NULL DEFAULT '',
                    extra_json TEXT NOT NULL DEFAULT '{}'
                );

                CREATE TABLE IF NOT EXISTS job_shards (
                    job_id TEXT NOT NULL,
                    shard_index INTEGER NOT NULL,
                    filename TEXT NOT NULL,
                    file_count INTEGER NOT NULL,
                    raw_bytes INTEGER NOT NULL,
                    tar_bytes INTEGER NOT NULL DEFAULT 0,
                    sha256 TEXT NOT NULL DEFAULT '',
                    md5 TEXT NOT NULL DEFAULT '',
                    status TEXT NOT NULL DEFAULT 'PENDING',
                    PRIMARY KEY (job_id, shard_index),
                    FOREIGN KEY (job_id) REFERENCES jobs(job_id) ON DELETE CASCADE
                );

                CREATE TABLE IF NOT EXISTS job_files (
                    job_id TEXT NOT NULL,
                    shard_index INTEGER NOT NULL,
                    rel_path TEXT NOT NULL,
                    size INTEGER NOT NULL,
                    mtime_ns INTEGER NOT NULL,
                    sha256 TEXT NOT NULL DEFAULT '',
                    PRIMARY KEY (job_id, rel_path),
                    FOREIGN KEY (job_id) REFERENCES jobs(job_id) ON DELETE CASCADE
                );

                CREATE INDEX IF NOT EXISTS idx_job_files_shard
                    ON job_files(job_id, shard_index);
                """
            )

    def create_job(
        self,
        job: JobRecord,
        shards: list[ShardInfo],
        files: list[FileEntry],
    ) -> None:
        with self._connect() as conn:
            conn.execute(
                """
                INSERT INTO jobs (
                    job_id, job_type, status, backup_id, provider_type, provider_config_json,
                    remote_master_path, remote_backup_path, local_path, source_device,
                    total_files, total_bytes, total_shards, completed_shards, transferred_bytes,
                    created_at, updated_at, error_message, extra_json
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    job.job_id,
                    job.job_type,
                    job.status,
                    job.backup_id,
                    job.provider_type,
                    job.provider_config_json,
                    job.remote_master_path,
                    job.remote_backup_path,
                    job.local_path,
                    job.source_device,
                    job.total_files,
                    job.total_bytes,
                    job.total_shards,
                    job.completed_shards,
                    job.transferred_bytes,
                    job.created_at,
                    job.updated_at,
                    job.error_message,
                    job.extra_json,
                ),
            )
            conn.executemany(
                """
                INSERT INTO job_shards (
                    job_id, shard_index, filename, file_count, raw_bytes,
                    tar_bytes, sha256, md5, status
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'PENDING')
                """,
                [
                    (
                        job.job_id,
                        s.index,
                        s.filename,
                        s.file_count,
                        s.raw_bytes,
                        s.tar_bytes,
                        s.sha256,
                        s.md5,
                    )
                    for s in shards
                ],
            )
            conn.executemany(
                """
                INSERT INTO job_files (job_id, shard_index, rel_path, size, mtime_ns, sha256)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                [
                    (job.job_id, f.shard_index, f.rel_path, f.size, f.mtime_ns, f.sha256)
                    for f in files
                ],
            )

    def _row_to_job(self, row: sqlite3.Row) -> JobRecord:
        return JobRecord(
            job_id=row["job_id"],
            job_type=row["job_type"],
            status=row["status"],
            backup_id=row["backup_id"],
            provider_type=row["provider_type"],
            provider_config_json=row["provider_config_json"],
            remote_master_path=row["remote_master_path"],
            remote_backup_path=row["remote_backup_path"],
            local_path=row["local_path"],
            source_device=row["source_device"],
            total_files=int(row["total_files"]),
            total_bytes=int(row["total_bytes"]),
            total_shards=int(row["total_shards"]),
            completed_shards=int(row["completed_shards"]),
            transferred_bytes=int(row["transferred_bytes"]),
            created_at=row["created_at"],
            updated_at=row["updated_at"],
            error_message=row["error_message"],
            extra_json=row["extra_json"],
        )

    def get_job(self, job_id: str) -> Optional[JobRecord]:
        with self._connect() as conn:
            row = conn.execute("SELECT * FROM jobs WHERE job_id = ?", (job_id,)).fetchone()
            return self._row_to_job(row) if row else None

    def list_jobs(self, limit: int = 50) -> list[JobRecord]:
        with self._connect() as conn:
            rows = conn.execute(
                "SELECT * FROM jobs ORDER BY updated_at DESC, created_at DESC LIMIT ?", (limit,)
            ).fetchall()
            return [self._row_to_job(r) for r in rows]

    def update_job_status(self, job_id: str, status: str, error_message: str = "") -> None:
        with self._connect() as conn:
            conn.execute(
                "UPDATE jobs SET status = ?, error_message = ?, updated_at = ? WHERE job_id = ?",
                (status, error_message, utc_now_iso(), job_id),
            )

    def enqueue_job(self, job_id: str) -> None:
        """Mark a job as QUEUED so the active orchestrator runs it next in FIFO order."""
        with self._connect() as conn:
            conn.execute(
                "UPDATE jobs SET status = 'QUEUED', error_message = '', updated_at = ? WHERE job_id = ?",
                (utc_now_iso(), job_id),
            )

    def get_next_queued_job(self) -> Optional[JobRecord]:
        with self._connect() as conn:
            row = conn.execute(
                "SELECT * FROM jobs WHERE status = 'QUEUED' ORDER BY created_at ASC LIMIT 1"
            ).fetchone()
            return self._row_to_job(row) if row else None

    def list_queued_jobs(self) -> list[JobRecord]:
        with self._connect() as conn:
            rows = conn.execute(
                "SELECT * FROM jobs WHERE status = 'QUEUED' ORDER BY created_at ASC"
            ).fetchall()
            return [self._row_to_job(r) for r in rows]

    def get_shards(self, job_id: str) -> list[tuple[ShardInfo, str]]:
        with self._connect() as conn:
            rows = conn.execute(
                "SELECT * FROM job_shards WHERE job_id = ? ORDER BY shard_index ASC", (job_id,)
            ).fetchall()
            result: list[tuple[ShardInfo, str]] = []
            for r in rows:
                s = ShardInfo(
                    index=int(r["shard_index"]),
                    filename=r["filename"],
                    file_count=int(r["file_count"]),
                    raw_bytes=int(r["raw_bytes"]),
                    tar_bytes=int(r["tar_bytes"]),
                    sha256=r["sha256"],
                    md5=r["md5"],
                )
                result.append((s, r["status"]))
            return result

    def get_files_for_shard(self, job_id: str, shard_index: int) -> list[FileEntry]:
        with self._connect() as conn:
            rows = conn.execute(
                "SELECT rel_path, size, mtime_ns, shard_index, sha256 "
                "FROM job_files WHERE job_id = ? AND shard_index = ? ORDER BY rel_path ASC",
                (job_id, shard_index),
            ).fetchall()
            return [
                FileEntry(
                    rel_path=r["rel_path"],
                    size=int(r["size"]),
                    mtime_ns=int(r["mtime_ns"]),
                    shard_index=int(r["shard_index"]),
                    sha256=r["sha256"],
                )
                for r in rows
            ]

    def get_all_files(self, job_id: str) -> list[FileEntry]:
        with self._connect() as conn:
            rows = conn.execute(
                "SELECT rel_path, size, mtime_ns, shard_index, sha256 "
                "FROM job_files WHERE job_id = ? ORDER BY shard_index ASC, rel_path ASC",
                (job_id,),
            ).fetchall()
            return [
                FileEntry(
                    rel_path=r["rel_path"],
                    size=int(r["size"]),
                    mtime_ns=int(r["mtime_ns"]),
                    shard_index=int(r["shard_index"]),
                    sha256=r["sha256"],
                )
                for r in rows
            ]

    def mark_shard_done(
        self,
        job_id: str,
        shard: ShardInfo,
        updated_files: Optional[list[FileEntry]] = None,
    ) -> None:
        with self._connect() as conn:
            conn.execute(
                """
                UPDATE job_shards
                SET tar_bytes = ?, sha256 = ?, md5 = ?, status = 'DONE'
                WHERE job_id = ? AND shard_index = ?
                """,
                (shard.tar_bytes, shard.sha256, shard.md5, job_id, shard.index),
            )
            if updated_files:
                conn.executemany(
                    """
                    UPDATE job_files
                    SET size = ?, mtime_ns = ?, sha256 = ?
                    WHERE job_id = ? AND rel_path = ?
                    """,
                    [(f.size, f.mtime_ns, f.sha256, job_id, f.rel_path) for f in updated_files],
                )
            row = conn.execute(
                "SELECT COUNT(*) AS cnt, COALESCE(SUM(raw_bytes), 0) AS raw_sum "
                "FROM job_shards WHERE job_id = ? AND status = 'DONE'",
                (job_id,),
            ).fetchone()
            conn.execute(
                """
                UPDATE jobs
                SET completed_shards = ?, transferred_bytes = ?, updated_at = ?
                WHERE job_id = ?
                """,
                (int(row["cnt"]), int(row["raw_sum"]), utc_now_iso(), job_id),
            )

    def reset_shard_pending(self, job_id: str, shard_index: int) -> None:
        """Reset a shard back to PENDING (e.g. if remote verification found it missing/corrupt)."""
        with self._connect() as conn:
            conn.execute(
                "UPDATE job_shards SET status = 'PENDING' WHERE job_id = ? AND shard_index = ?",
                (job_id, shard_index),
            )
            row = conn.execute(
                "SELECT COUNT(*) AS cnt, COALESCE(SUM(raw_bytes), 0) AS raw_sum "
                "FROM job_shards WHERE job_id = ? AND status = 'DONE'",
                (job_id,),
            ).fetchone()
            conn.execute(
                "UPDATE jobs SET completed_shards = ?, transferred_bytes = ?, updated_at = ? WHERE job_id = ?",
                (int(row["cnt"]), int(row["raw_sum"]), utc_now_iso(), job_id),
            )

    def delete_job(self, job_id: str) -> None:
        with self._connect() as conn:
            conn.execute("DELETE FROM jobs WHERE job_id = ?", (job_id,))
