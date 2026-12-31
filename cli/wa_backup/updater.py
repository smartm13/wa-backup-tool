"""Git-based self-update checker and in-place updater for wa-backup-tool."""

from __future__ import annotations

import os
import shutil
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Optional


@dataclass
class UpdateInfo:
    repo_dir: Path
    branch: str
    local_commit: str
    remote_commit: str
    commits_behind: int
    summary_lines: list[str]

    @property
    def available(self) -> bool:
        return self.commits_behind > 0


def find_repo_dir() -> Optional[Path]:
    """Locate the git repository root hosting this wa_backup package."""
    # cli/wa_backup/updater.py -> parents[2] is repo root
    candidate = Path(__file__).resolve().parents[2]
    if (candidate / ".git").exists():
        return candidate
    fallback = Path.home() / ".wa-backup-tool" / "repo"
    if (fallback / ".git").exists():
        return fallback
    return None


def _run_git(repo_dir: Path, args: list[str], timeout: float = 5.0) -> subprocess.CompletedProcess:
    return subprocess.run(
        ["git", "-C", str(repo_dir), *args],
        capture_output=True,
        text=True,
        timeout=timeout,
        check=False,
    )


def check_for_update(repo_dir: Optional[Path] = None, timeout: float = 4.0) -> Optional[UpdateInfo]:
    """Check origin for newer commits without disturbing working tree.

    Returns None silently if git is unavailable, repo is not a git clone, or device is offline.
    """
    if shutil.which("git") is None:
        return None
    rdir = repo_dir or find_repo_dir()
    if rdir is None or not (rdir / ".git").exists():
        return None

    try:
        br_res = _run_git(rdir, ["rev-parse", "--abbrev-ref", "HEAD"], timeout=timeout)
        branch = br_res.stdout.strip() if br_res.returncode == 0 and br_res.stdout.strip() else "main"
        if branch == "HEAD":
            branch = "main"

        fetch_res = _run_git(rdir, ["fetch", "--quiet", "origin", branch], timeout=timeout)
        if fetch_res.returncode != 0:
            return None

        local_res = _run_git(rdir, ["rev-parse", "--short", "HEAD"], timeout=timeout)
        remote_res = _run_git(rdir, ["rev-parse", "--short", f"origin/{branch}"], timeout=timeout)
        if local_res.returncode != 0 or remote_res.returncode != 0:
            return None

        local_sha = local_res.stdout.strip()
        remote_sha = remote_res.stdout.strip()

        cnt_res = _run_git(rdir, ["rev-list", "--count", f"HEAD..origin/{branch}"], timeout=timeout)
        behind = int(cnt_res.stdout.strip()) if cnt_res.returncode == 0 and cnt_res.stdout.strip().isdigit() else 0

        summary: list[str] = []
        if behind > 0:
            log_res = _run_git(
                rdir, ["log", "--oneline", f"HEAD..origin/{branch}", "-n", "5"], timeout=timeout
            )
            if log_res.returncode == 0:
                summary = [ln.strip() for ln in log_res.stdout.splitlines() if ln.strip()]

        return UpdateInfo(
            repo_dir=rdir,
            branch=branch,
            local_commit=local_sha,
            remote_commit=remote_sha,
            commits_behind=behind,
            summary_lines=summary,
        )
    except Exception:
        return None


def apply_update(info: UpdateInfo, timeout: float = 20.0) -> tuple[bool, str]:
    """Pull latest commits from origin/<branch>. Returns (ok, message)."""
    try:
        # Check for uncommitted local edits so we don't clobber developer changes
        st_res = _run_git(info.repo_dir, ["status", "--porcelain"], timeout=timeout)
        if st_res.returncode == 0 and st_res.stdout.strip():
            return (
                False,
                "Local uncommitted changes detected in repository; please commit or stash before updating.",
            )

        pull_res = _run_git(info.repo_dir, ["pull", "--ff-only", "origin", info.branch], timeout=timeout)
        if pull_res.returncode != 0:
            # Shallow clone fallback (e.g., if install.sh cloned with --depth 1)
            fetch_res = _run_git(info.repo_dir, ["fetch", "--depth", "1", "origin", info.branch], timeout=timeout)
            if fetch_res.returncode != 0:
                detail = (fetch_res.stderr or fetch_res.stdout or "fetch failed").strip()
                return False, f"git fetch failed: {detail}"
            co_res = _run_git(
                info.repo_dir, ["checkout", "-B", info.branch, f"origin/{info.branch}"], timeout=timeout
            )
            if co_res.returncode != 0:
                detail = (co_res.stderr or co_res.stdout or "checkout failed").strip()
                return False, f"git checkout failed: {detail}"

        new_res = _run_git(info.repo_dir, ["rev-parse", "--short", "HEAD"], timeout=timeout)
        new_sha = new_res.stdout.strip() if new_res.returncode == 0 else info.remote_commit
        return True, f"Updated {info.local_commit} -> {new_sha}"
    except Exception as exc:
        return False, f"Update failed: {exc}"


def restart_self() -> None:
    """Re-exec the current wa-backup process so newly pulled code loads immediately."""
    os.execv(sys.executable, [sys.executable, "-m", "wa_backup", *sys.argv[1:]])
