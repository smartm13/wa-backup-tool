"""Runs the real CLI code on behalf of PythonInteropTest.

Usage: python interop_driver.py <command> <work_dir>
Reads <work_dir>/args.json and writes <work_dir>/result.json. Requires PYTHONPATH=<repo>/cli.
"""

import json
import os
import sys
from pathlib import Path

from wa_backup import config_bundle, models, scanner, tar_engine


def export_config(work, args):
    common = {"state_dir": work / "state", "rclone_conf_path": work / "rclone.conf"}
    _, encrypted = config_bundle.export_config_to_file(
        work / "py_encrypted.wacfg", passphrase=args["passphrase"], **common
    )
    config_bundle.export_config_to_file(work / "py_plain.wacfg", **common)
    code = config_bundle.encode_compact_transfer_code(encrypted)
    (work / "py_code.txt").write_text(code, encoding="utf-8")
    return config_bundle.unpack_config_bundle(encrypted, args["passphrase"])


def import_config(work, args):
    payloads = []
    for name in args["inputs"]:
        bundle = config_bundle.parse_bundle_input((work / name).read_text(encoding="utf-8"))
        payloads.append(config_bundle.unpack_config_bundle(bundle, args["passphrase"]))
    config_bundle.apply_imported_config(
        payloads[0], state_dir=work / "imported_state", rclone_conf_path=work / "imported_rclone.conf"
    )
    wrong_passphrase_error = ""
    try:
        bundle = config_bundle.parse_bundle_input((work / args["inputs"][0]).read_text(encoding="utf-8"))
        config_bundle.unpack_config_bundle(bundle, args["passphrase"] + "x")
    except config_bundle.ConfigBundleError as exc:
        wrong_passphrase_error = str(exc)
    return {"payloads": payloads, "wrong_passphrase_error": wrong_passphrase_error}


def write_shard(work, args):
    shard = models.ShardInfo.from_dict(args["shard"])
    files = [models.FileEntry.from_dict(f) for f in args["files"]]
    tar_engine.write_shard_tar(work / "src", shard, files, work / shard.filename)
    return {"shard": shard.to_dict(), "files": [f.to_dict() for f in files]}


def extract_shard(work, args):
    shard = models.ShardInfo.from_dict(args["shard"])
    dest = work / "py_dest"
    count, total = tar_engine.extract_shard_tar(
        work / shard.filename,
        dest,
        expected_sha256=shard.sha256,
        expected_file_hashes={f["rel_path"]: f["sha256"] for f in args["files"]},
    )
    extracted = []
    for dirpath, _, names in os.walk(dest):
        for name in names:
            path = Path(dirpath) / name
            extracted.append(
                {
                    "rel_path": path.relative_to(dest).as_posix(),
                    "size": path.stat().st_size,
                    "mtime_ns": path.stat().st_mtime_ns,
                    "sha256": tar_engine.compute_file_hashes(path)[0],
                }
            )
    return {"count": count, "bytes": total, "files": extracted}


def plan(work, args):
    files = [models.FileEntry.from_dict(f) for f in args["files"]]
    shards, assigned = tar_engine.plan_shards(files, target_shard_bytes=args["target"])
    return {"shards": [s.to_dict() for s in shards], "files": [f.to_dict() for f in assigned]}


def reserialize(work, args):
    for name in args["inputs"]:
        doc = json.loads((work / name).read_text(encoding="utf-8"))
        (work / f"py_{name}").write_bytes(json.dumps(doc, indent=2, ensure_ascii=False).encode("utf-8"))
    return {}


def helpers(work, args):
    return {
        "format_bytes": [models.format_bytes(n) for n in args["sizes"]],
        "slugs": [scanner.slugify_device(n) for n in args["names"]],
        "default_settings": config_bundle.DEFAULT_TOOL_SETTINGS,
    }


COMMANDS = {
    f.__name__: f
    for f in (export_config, import_config, write_shard, extract_shard, plan, reserialize, helpers)
}

if __name__ == "__main__":
    work_dir = Path(sys.argv[2])
    arguments = json.loads((work_dir / "args.json").read_text(encoding="utf-8"))
    result = COMMANDS[sys.argv[1]](work_dir, arguments)
    (work_dir / "result.json").write_text(json.dumps(result), encoding="utf-8")
