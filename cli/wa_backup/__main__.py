"""CLI entry point supporting interactive TUI (default) and scriptable subcommands."""

from __future__ import annotations

import argparse
import sys

from . import __version__
from .config_bundle import (
    ConfigBundleError,
    apply_imported_config,
    export_config_to_file,
    parse_bundle_input,
    unpack_config_bundle,
)
from .db import JobStore
from .models import format_bytes, format_local_timestamp
from .runner import get_active_run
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
    sub.add_parser("status", help="Show active running job and queued jobs across terminals")

    exp_p = sub.add_parser("export-config", help="Export tool settings & rclone config bundle")
    exp_p.add_argument("output", help="Destination .wacfg file path")
    exp_p.add_argument("--passphrase", default="", help="Optional encryption passphrase")
    exp_p.add_argument("--no-rclone", action="store_true", help="Exclude rclone.conf credentials")

    imp_p = sub.add_parser("import-config", help="Import a .wacfg config bundle")
    imp_p.add_argument("source", help="Path to .wacfg file (or WABCFG1:... transfer code)")
    imp_p.add_argument("--passphrase", default="", help="Decryption passphrase if encrypted")
    imp_p.add_argument("--overwrite", action="store_true", help="Overwrite existing rclone remotes of the same name")

    args = parser.parse_args(argv)

    if args.command == "status":
        store = JobStore()
        active = get_active_run(store)
        if active:
            print(
                f"ACTIVE: {active.job_type} {active.backup_id} "
                f"(job {active.job_id}, PID {active.pid}) — "
                f"{active.completed_shards}/{active.total_shards} shards "
                f"({format_bytes(active.transferred_bytes)}/{format_bytes(active.total_bytes)})"
            )
        else:
            print("ACTIVE: none")
        queued = store.list_queued_jobs()
        print(f"QUEUED: {len(queued)}")
        for q in queued:
            print(f"  - {q.job_id}  {q.job_type}  {q.backup_id}")
        return 0

    if args.command == "export-config":
        saved, _ = export_config_to_file(
            dest_path=args.output,
            passphrase=args.passphrase,
            include_rclone=not args.no_rclone,
        )
        print(f"Exported config bundle to {saved}")
        return 0

    if args.command == "import-config":
        from pathlib import Path

        src_path = Path(args.source).expanduser()
        raw = src_path.read_text(encoding="utf-8") if src_path.is_file() else args.source
        try:
            bundle = parse_bundle_input(raw)
            payload = unpack_config_bundle(bundle, passphrase=args.passphrase)
        except ConfigBundleError as exc:
            print(f"Error: {exc}", file=sys.stderr)
            return 1
        res = apply_imported_config(payload, overwrite_existing_remotes=args.overwrite)
        print(
            f"Imported config into {res['rclone_conf_path']} "
            f"(added={res['remotes_added']}, updated={res['remotes_updated']}, skipped={res['remotes_skipped']})"
        )
        return 0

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
