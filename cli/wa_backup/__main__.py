"""CLI entry point supporting interactive TUI (default) and scriptable subcommands."""

from __future__ import annotations

import argparse
import sys

from . import __version__
from .db import JobStore
from .models import format_bytes, format_local_timestamp
from .scanner import detect_whatsapp_folders, scan_whatsapp_folder
from .ui import run_interactive_menu


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="wa-backup",
        description="Lossless WhatsApp local folder backup & migration utility (Google Drive + Local FS).",
    )
    parser.add_argument("--version", action="version", version=f"wa-backup {__version__}")
    sub = parser.add_subparsers(dest="command")

    scan_p = sub.add_parser("scan", help="Scan a WhatsApp folder and print size/DB summary")
    scan_p.add_argument("path", nargs="?", default="", help="Path to WhatsApp folder (auto-detected if omitted)")

    sub.add_parser("jobs", help="Print recorded upload/download jobs")

    args = parser.parse_args(argv)

    if args.command == "scan":
        target = args.path
        if not target:
            found = detect_whatsapp_folders()
            if not found:
                print("No WhatsApp folder auto-detected. Pass path explicitly: wa-backup scan <path>", file=sys.stderr)
                return 1
            target = found[0][0]
        res = scan_whatsapp_folder(target)
        print(f"Source       : {res.source_path}")
        print(f"Files        : {res.total_files:,} ({res.total_dirs:,} dirs)")
        print(f"Raw size     : {format_bytes(res.total_bytes)}")
        print(f"Est TAR size : {format_bytes(res.estimated_tar_bytes)}")
        if res.latest_msgstore:
            print(
                f"Latest DB    : {res.latest_msgstore.rel_path} "
                f"({format_local_timestamp(res.latest_msgstore.mtime_iso)})"
            )
        for b in res.breakdown:
            print(f"  - {b.name:<20s} {b.file_count:>7,} files  {format_bytes(b.total_bytes)}")
        return 0

    if args.command == "jobs":
        store = JobStore()
        jobs = store.list_jobs(limit=50)
        if not jobs:
            print("No jobs recorded.")
            return 0
        for j in jobs:
            print(
                f"{j.job_id}  {j.job_type:<8s}  {j.status:<10s}  "
                f"{j.completed_shards}/{j.total_shards} shards  "
                f"{format_bytes(j.transferred_bytes)}/{format_bytes(j.total_bytes)}  "
                f"{j.backup_id}"
            )
        return 0

    # Default: launch full interactive console TUI
    try:
        run_interactive_menu()
    except KeyboardInterrupt:
        print("\nInterrupted. Exiting cleanly.")
        return 130
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
