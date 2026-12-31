"""Active job runner lock, multi-terminal awareness, and single-orchestrator FIFO queue."""

from __future__ import annotations

import json
import os
import threading
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Iterator, Optional

from .db import DEFAULT_STATE_DIR, JobStore, utc_now_iso
from .models import JobRecord

try:
    import fcntl  # type: ignore[import-not-found]
except ImportError:
    fcntl = None  # type: ignore[assignment]

try:
    import msvcrt  # type: ignore[import-not-found]
except ImportError:
    msvcrt = None  # type: ignore[assignment]


def _win_lock_fd(fd: int, unlock: bool = False) -> bool:
    """Instant non-blocking exclusive file lock on Windows via LockFileEx/UnlockFileEx."""
    import ctypes
    from ctypes import wintypes

    class OVERLAPPED(ctypes.Structure):
        _fields_ = [
            ("Internal", ctypes.c_void_p),
            ("InternalHigh", ctypes.c_void_p),
            ("Offset", wintypes.DWORD),
            ("OffsetHigh", wintypes.DWORD),
            ("hEvent", wintypes.HANDLE),
        ]

    handle = msvcrt.get_osfhandle(fd)
    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    ov = OVERLAPPED()
    if unlock:
        kernel32.UnlockFileEx.argtypes = [
            wintypes.HANDLE,
            wintypes.DWORD,
            wintypes.DWORD,
            wintypes.DWORD,
            ctypes.POINTER(OVERLAPPED),
        ]
        kernel32.UnlockFileEx.restype = wintypes.BOOL
        return bool(kernel32.UnlockFileEx(handle, 0, 1, 0, ctypes.byref(ov)))

    LOCKFILE_FAIL_IMMEDIATELY = 0x00000001
    LOCKFILE_EXCLUSIVE_LOCK = 0x00000002
    kernel32.LockFileEx.argtypes = [
        wintypes.HANDLE,
        wintypes.DWORD,
        wintypes.DWORD,
        wintypes.DWORD,
        wintypes.DWORD,
        ctypes.POINTER(OVERLAPPED),
    ]
    kernel32.LockFileEx.restype = wintypes.BOOL
    return bool(
        kernel32.LockFileEx(
            handle,
            LOCKFILE_EXCLUSIVE_LOCK | LOCKFILE_FAIL_IMMEDIATELY,
            0,
            1,
            0,
            ctypes.byref(ov),
        )
    )


@dataclass
class ActiveRunInfo:
    """Snapshot of the currently active job running under the orchestrator lock."""

    pid: int
    job_id: str
    job_type: str
    backup_id: str
    started_at: str
    updated_at: str
    max_parallel_jobs: int = 1
    completed_shards: int = 0
    total_shards: int = 0
    transferred_bytes: int = 0
    total_bytes: int = 0
    status: str = "RUNNING"

    @property
    def is_same_process(self) -> bool:
        return self.pid == os.getpid()


class ActiveJobRunningError(RuntimeError):
    """Raised when attempting to execute a job while another orchestrator holds the active lock."""

    def __init__(self, active: ActiveRunInfo):
        self.active = active
        super().__init__(
            f"Another wa-backup job is already running: {active.job_type} {active.backup_id} "
            f"(job {active.job_id}, PID {active.pid})"
        )


def _state_dir_for_store(store: Optional[JobStore] = None) -> Path:
    if store is not None:
        return store.db_path.parent
    DEFAULT_STATE_DIR.mkdir(parents=True, exist_ok=True)
    return DEFAULT_STATE_DIR


def _lock_paths(state_dir: Path) -> tuple[Path, Path]:
    return state_dir / "active_job.lock", state_dir / "active_job.json"


def _try_lock_fd(fd: int) -> bool:
    if fcntl is not None:
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            try:
                # Also take POSIX byte-range lock so JVM FileChannel.tryLock sees CLI locks on Android
                fcntl.lockf(fd, fcntl.LOCK_EX | fcntl.LOCK_NB, 1, 0)
            except OSError:
                fcntl.flock(fd, fcntl.LOCK_UN)
                return False
            return True
        except OSError:
            return False
    if msvcrt is not None:
        try:
            return _win_lock_fd(fd, unlock=False)
        except OSError:
            return False
    return True


def _unlock_fd(fd: int) -> None:
    if fcntl is not None:
        try:
            fcntl.lockf(fd, fcntl.LOCK_UN, 1, 0)
        except OSError:
            pass
        try:
            fcntl.flock(fd, fcntl.LOCK_UN)
        except OSError:
            pass
    elif msvcrt is not None:
        try:
            _win_lock_fd(fd, unlock=True)
        except OSError:
            pass


# Track locks held by the current process (re-entrant within one orchestrator session)
_PROCESS_LOCK_GUARD = threading.RLock()
_HELD_LOCKS: dict[Path, "RunnerLock"] = {}


def _write_meta_atomic(meta_path: Path, payload: dict[str, Any]) -> None:
    tmp = meta_path.with_suffix(".json.tmp")
    tmp.write_text(json.dumps(payload, indent=2), encoding="utf-8")
    os.replace(tmp, meta_path)


def _read_meta(meta_path: Path) -> Optional[dict[str, Any]]:
    if not meta_path.exists():
        return None
    try:
        data = json.loads(meta_path.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else None
    except (OSError, json.JSONDecodeError):
        return None


def get_active_run(store: Optional[JobStore] = None, state_dir: Optional[Path] = None) -> Optional[ActiveRunInfo]:
    """
    Non-blockingly inspect whether any wa-backup orchestrator is currently executing a job.
    Auto-ignores stale files left behind by crashed processes because the OS releases file locks on exit.
    """
    sdir = (state_dir or _state_dir_for_store(store)).resolve()
    lock_path, meta_path = _lock_paths(sdir)

    with _PROCESS_LOCK_GUARD:
        in_proc = _HELD_LOCKS.get(lock_path)

    is_locked = in_proc is not None
    if not is_locked:
        if not lock_path.exists():
            return None
        fd = -1
        try:
            fd = os.open(str(lock_path), os.O_RDWR | os.O_CREAT, 0o600)
            if os.fstat(fd).st_size == 0:
                os.write(fd, b"0")
            if _try_lock_fd(fd):
                # Lock was free -> any leftover metadata is stale from a crashed process
                _unlock_fd(fd)
                try:
                    meta_path.unlink(missing_ok=True)
                except OSError:
                    pass
                return None
            is_locked = True
        except OSError:
            is_locked = True
        finally:
            if fd >= 0:
                try:
                    os.close(fd)
                except OSError:
                    pass

    if not is_locked:
        return None

    meta = _read_meta(meta_path) or {}
    job_id = str(meta.get("job_id", ""))
    info = ActiveRunInfo(
        pid=int(meta.get("pid", 0)),
        job_id=job_id,
        job_type=str(meta.get("job_type", "JOB")),
        backup_id=str(meta.get("backup_id", "")),
        started_at=str(meta.get("started_at", "")),
        updated_at=str(meta.get("updated_at", "")),
        max_parallel_jobs=int(meta.get("max_parallel_jobs", 1)),
    )

    if store is not None and job_id:
        rec = store.get_job(job_id)
        if rec is not None:
            info.job_type = rec.job_type
            info.backup_id = rec.backup_id
            info.completed_shards = rec.completed_shards
            info.total_shards = rec.total_shards
            info.transferred_bytes = rec.transferred_bytes
            info.total_bytes = rec.total_bytes
            info.status = rec.status
            info.updated_at = rec.updated_at

    return info


class RunnerLock:
    """
    Exclusive OS file lock guaranteeing at most `max_parallel_jobs` (currently 1) active job
    across all terminals on the device, while exposing live metadata to other terminals.
    """

    def __init__(
        self,
        store: Optional[JobStore] = None,
        state_dir: Optional[Path] = None,
        max_parallel_jobs: int = 1,
    ):
        self.store = store
        self.state_dir = (state_dir or _state_dir_for_store(store)).resolve()
        self.state_dir.mkdir(parents=True, exist_ok=True)
        self.lock_path, self.meta_path = _lock_paths(self.state_dir)
        self.max_parallel_jobs = max(1, int(max_parallel_jobs))
        self._fd: int = -1
        self._owns_os_lock = False
        self._started_at = ""

    def acquire(self, job: Optional[JobRecord] = None) -> None:
        with _PROCESS_LOCK_GUARD:
            if self.lock_path in _HELD_LOCKS:
                # Re-entrant inside the same orchestrator session
                if job is not None:
                    _HELD_LOCKS[self.lock_path].update_job(job)
                return

            fd = os.open(str(self.lock_path), os.O_RDWR | os.O_CREAT, 0o600)
            if os.fstat(fd).st_size == 0:
                os.write(fd, b"0")
            if not _try_lock_fd(fd):
                os.close(fd)
                active = get_active_run(store=self.store, state_dir=self.state_dir)
                if active is None:
                    active = ActiveRunInfo(
                        pid=0,
                        job_id="unknown",
                        job_type="JOB",
                        backup_id="",
                        started_at="",
                        updated_at="",
                    )
                raise ActiveJobRunningError(active)

            self._fd = fd
            self._owns_os_lock = True
            self._started_at = utc_now_iso()
            _HELD_LOCKS[self.lock_path] = self
            self._write_job_meta(job)

    def _write_job_meta(self, job: Optional[JobRecord]) -> None:
        payload = {
            "pid": os.getpid(),
            "job_id": job.job_id if job else "",
            "job_type": job.job_type if job else "ORCHESTRATOR",
            "backup_id": job.backup_id if job else "",
            "started_at": self._started_at or utc_now_iso(),
            "updated_at": utc_now_iso(),
            "max_parallel_jobs": self.max_parallel_jobs,
        }
        try:
            _write_meta_atomic(self.meta_path, payload)
        except OSError:
            pass

    def update_job(self, job: JobRecord) -> None:
        self._write_job_meta(job)

    def release(self) -> None:
        if not self._owns_os_lock:
            return
        with _PROCESS_LOCK_GUARD:
            if _HELD_LOCKS.get(self.lock_path) is self:
                del _HELD_LOCKS[self.lock_path]
            try:
                self.meta_path.unlink(missing_ok=True)
            except OSError:
                pass
            if self._fd >= 0:
                _unlock_fd(self._fd)
                try:
                    os.close(self._fd)
                except OSError:
                    pass
                self._fd = -1
            self._owns_os_lock = False

    def __enter__(self) -> "RunnerLock":
        self.acquire()
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.release()


@contextmanager
def hold_runner_lock(
    store: JobStore,
    job: Optional[JobRecord] = None,
    max_parallel_jobs: int = 1,
) -> Iterator[RunnerLock]:
    lock = RunnerLock(store=store, max_parallel_jobs=max_parallel_jobs)
    lock.acquire(job=job)
    try:
        yield lock
    finally:
        lock.release()


def drain_queued_jobs(
    store: JobStore,
    lock: RunnerLock,
    execute_one: Callable[[JobRecord], Any],
    on_next_queued: Optional[Callable[[JobRecord], None]] = None,
    on_queued_error: Optional[Callable[[JobRecord, Exception], None]] = None,
) -> list[JobRecord]:
    """
    While holding `lock`, execute any jobs that were enqueued (status='QUEUED')
    from another terminal while the primary job was running.
    """
    ran: list[JobRecord] = []
    while True:
        next_job = store.get_next_queued_job()
        if next_job is None:
            break
        lock.update_job(next_job)
        if on_next_queued:
            on_next_queued(next_job)
        try:
            execute_one(next_job)
            ran.append(next_job)
        except KeyboardInterrupt:
            raise
        except Exception as exc:
            if on_queued_error:
                on_queued_error(next_job, exc)
            else:
                raise
    return ran
