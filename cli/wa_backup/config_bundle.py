"""Persistent tool preferences & portable (optionally encrypted) config export/import."""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import platform
import shutil
import struct
import subprocess
import zlib
from datetime import datetime
from pathlib import Path
from typing import Any, Optional

from .db import DEFAULT_STATE_DIR, utc_now_iso

CONFIG_BUNDLE_FORMAT = "wa-backup-config"
CONFIG_BUNDLE_VERSION = 1
COMPACT_PREFIX = "WABCFG1:"
PBKDF2_ITERATIONS = 200_000

DEFAULT_TOOL_SETTINGS: dict[str, Any] = {
    "default_provider": "",
    "default_rclone_remote": "",
    "default_master_dir": "",
    "default_shard_mib": 256,
    "max_parallel_jobs": 1,
}


class ConfigBundleError(RuntimeError):
    """Raised when exporting/importing a configuration bundle fails or passphrase is wrong."""


# ---------------------------------------------------------------------------
# Tool preferences (~/.wa-backup-tool/config.json)
# ---------------------------------------------------------------------------

def get_tool_config_path(state_dir: Optional[Path] = None) -> Path:
    sdir = state_dir or DEFAULT_STATE_DIR
    sdir.mkdir(parents=True, exist_ok=True)
    return sdir / "config.json"


def load_tool_settings(state_dir: Optional[Path] = None) -> dict[str, Any]:
    path = get_tool_config_path(state_dir)
    merged = dict(DEFAULT_TOOL_SETTINGS)
    if path.exists():
        try:
            raw = json.loads(path.read_text(encoding="utf-8"))
            if isinstance(raw, dict):
                for k in DEFAULT_TOOL_SETTINGS:
                    if k in raw:
                        merged[k] = raw[k]
        except (OSError, json.JSONDecodeError):
            pass
    return merged


def save_tool_settings(updates: dict[str, Any], state_dir: Optional[Path] = None) -> dict[str, Any]:
    current = load_tool_settings(state_dir)
    for k, v in updates.items():
        if k in DEFAULT_TOOL_SETTINGS:
            current[k] = v
    path = get_tool_config_path(state_dir)
    tmp = path.with_suffix(".json.tmp")
    tmp.write_text(json.dumps(current, indent=2), encoding="utf-8")
    os.replace(tmp, path)
    return current


# ---------------------------------------------------------------------------
# rclone.conf locator & INI section parser (preserves exact values/JSON tokens)
# ---------------------------------------------------------------------------

def locate_rclone_config() -> Path:
    env_cfg = os.environ.get("RCLONE_CONFIG", "").strip()
    if env_cfg:
        return Path(env_cfg).expanduser()

    if shutil.which("rclone"):
        try:
            res = subprocess.run(
                ["rclone", "config", "file"],
                capture_output=True,
                text=True,
                timeout=5,
            )
            if res.returncode == 0:
                lines = [ln.strip() for ln in res.stdout.splitlines() if ln.strip()]
                if lines:
                    candidate = lines[-1]
                    if not candidate.lower().startswith("configuration file"):
                        return Path(candidate).expanduser()
        except Exception:
            pass

    if os.name == "nt":
        appdata = os.environ.get("APPDATA", "")
        if appdata:
            return Path(appdata) / "rclone" / "rclone.conf"
    xdg = os.environ.get("XDG_CONFIG_HOME", "")
    if xdg:
        return Path(xdg) / "rclone" / "rclone.conf"
    return Path.home() / ".config" / "rclone" / "rclone.conf"


def parse_rclone_conf(text: str) -> dict[str, dict[str, str]]:
    """Parse rclone.conf into {remote_name: {key: value}} without %-interpolation issues."""
    remotes: dict[str, dict[str, str]] = {}
    current: Optional[str] = None
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or line.startswith(";"):
            continue
        if line.startswith("[") and line.endswith("]"):
            name = line[1:-1].strip()
            if name:
                current = name
                remotes.setdefault(current, {})
            continue
        if current is not None and "=" in line:
            k, v = line.split("=", 1)
            remotes[current][k.strip()] = v.strip()
    return remotes


def format_rclone_conf(remotes: dict[str, dict[str, str]]) -> str:
    blocks: list[str] = []
    for name, kv in remotes.items():
        lines = [f"[{name}]"]
        for k, v in kv.items():
            lines.append(f"{k} = {v}")
        blocks.append("\n".join(lines))
    return ("\n\n".join(blocks) + "\n") if blocks else ""


def read_rclone_remotes(rclone_conf_path: Optional[Path] = None) -> dict[str, dict[str, str]]:
    path = rclone_conf_path or locate_rclone_config()
    if not path.exists():
        return {}
    return parse_rclone_conf(path.read_text(encoding="utf-8"))


# ---------------------------------------------------------------------------
# Authenticated stdlib-only encryption (PBKDF2-HMAC-SHA256 + SHA-256 CTR + HMAC)
# ---------------------------------------------------------------------------

def _ctr_keystream(enc_key: bytes, nonce: bytes, length: int) -> bytes:
    out = bytearray()
    counter = 0
    while len(out) < length:
        block = hashlib.sha256(enc_key + nonce + struct.pack(">I", counter)).digest()
        out.extend(block)
        counter += 1
    return bytes(out[:length])


def _encrypt_payload(plaintext: bytes, passphrase: str) -> dict[str, Any]:
    compressed = zlib.compress(plaintext, level=9)
    salt = os.urandom(16)
    nonce = os.urandom(16)
    derived = hashlib.pbkdf2_hmac(
        "sha256", passphrase.encode("utf-8"), salt, PBKDF2_ITERATIONS, dklen=64
    )
    enc_key, mac_key = derived[:32], derived[32:]
    ks = _ctr_keystream(enc_key, nonce, len(compressed))
    ciphertext = bytes(a ^ b for a, b in zip(compressed, ks))
    mac = hmac.new(mac_key, b"v1" + salt + nonce + ciphertext, hashlib.sha256).digest()
    return {
        "format": CONFIG_BUNDLE_FORMAT,
        "version": CONFIG_BUNDLE_VERSION,
        "encrypted": True,
        "kdf": "pbkdf2_hmac_sha256",
        "iterations": PBKDF2_ITERATIONS,
        "salt": base64.b64encode(salt).decode("ascii"),
        "nonce": base64.b64encode(nonce).decode("ascii"),
        "mac": base64.b64encode(mac).decode("ascii"),
        "ciphertext": base64.b64encode(ciphertext).decode("ascii"),
    }


def _decrypt_payload(envelope: dict[str, Any], passphrase: str) -> bytes:
    try:
        iterations = int(envelope.get("iterations", PBKDF2_ITERATIONS))
        salt = base64.b64decode(envelope["salt"])
        nonce = base64.b64decode(envelope["nonce"])
        expected_mac = base64.b64decode(envelope["mac"])
        ciphertext = base64.b64decode(envelope["ciphertext"])
    except Exception as exc:
        raise ConfigBundleError(f"Malformed encrypted config bundle: {exc}") from exc

    derived = hashlib.pbkdf2_hmac(
        "sha256", passphrase.encode("utf-8"), salt, iterations, dklen=64
    )
    enc_key, mac_key = derived[:32], derived[32:]
    actual_mac = hmac.new(mac_key, b"v1" + salt + nonce + ciphertext, hashlib.sha256).digest()
    if not hmac.compare_digest(expected_mac, actual_mac):
        raise ConfigBundleError("Wrong passphrase or corrupted config bundle.")

    ks = _ctr_keystream(enc_key, nonce, len(ciphertext))
    compressed = bytes(a ^ b for a, b in zip(ciphertext, ks))
    try:
        return zlib.decompress(compressed)
    except zlib.error as exc:
        raise ConfigBundleError(f"Could not decompress decrypted bundle: {exc}") from exc


# ---------------------------------------------------------------------------
# Public Export / Import API
# ---------------------------------------------------------------------------

def build_config_bundle(
    passphrase: str = "",
    selected_remotes: Optional[list[str]] = None,
    include_rclone: bool = True,
    state_dir: Optional[Path] = None,
    rclone_conf_path: Optional[Path] = None,
) -> dict[str, Any]:
    """Build an exportable JSON dict containing tool settings and optional rclone remotes."""
    settings = load_tool_settings(state_dir)
    remotes_out: dict[str, dict[str, str]] = {}
    if include_rclone:
        all_remotes = read_rclone_remotes(rclone_conf_path)
        if selected_remotes is None:
            remotes_out = all_remotes
        else:
            for name in selected_remotes:
                if name in all_remotes:
                    remotes_out[name] = all_remotes[name]

    payload = {
        "format": CONFIG_BUNDLE_FORMAT,
        "version": CONFIG_BUNDLE_VERSION,
        "exported_at": utc_now_iso(),
        "source_host": platform.node() or "android",
        "tool_settings": settings,
        "rclone_remotes": remotes_out,
    }

    if passphrase:
        raw = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        return _encrypt_payload(raw, passphrase)

    payload["encrypted"] = False
    return payload


def encode_compact_transfer_code(bundle: dict[str, Any]) -> str:
    """Encode a bundle into a single copy-pasteable transfer code (`WABCFG1:...`)."""
    raw = json.dumps(bundle, separators=(",", ":")).encode("utf-8")
    comp = zlib.compress(raw, level=9)
    return COMPACT_PREFIX + base64.urlsafe_b64encode(comp).decode("ascii")


def parse_bundle_input(raw_text: str) -> dict[str, Any]:
    """Parse either a JSON `.wacfg` file content OR a compact `WABCFG1:...` transfer code."""
    text = raw_text.strip()
    if text.startswith(COMPACT_PREFIX):
        b64 = "".join(text[len(COMPACT_PREFIX):].split())
        try:
            comp = base64.urlsafe_b64decode(b64.encode("ascii"))
            text = zlib.decompress(comp).decode("utf-8")
        except Exception as exc:
            raise ConfigBundleError(f"Invalid transfer code: {exc}") from exc

    try:
        obj = json.loads(text)
    except json.JSONDecodeError as exc:
        raise ConfigBundleError(f"Invalid config bundle JSON: {exc}") from exc

    if not isinstance(obj, dict) or obj.get("format") != CONFIG_BUNDLE_FORMAT:
        raise ConfigBundleError("Not a valid wa-backup-tool configuration bundle.")
    return obj


def unpack_config_bundle(bundle: dict[str, Any], passphrase: str = "") -> dict[str, Any]:
    """Decrypt (if encrypted) and return the inner config payload."""
    if bundle.get("encrypted"):
        if not passphrase:
            raise ConfigBundleError("This config bundle is encrypted — passphrase required.")
        plaintext = _decrypt_payload(bundle, passphrase)
        try:
            payload = json.loads(plaintext.decode("utf-8"))
        except Exception as exc:
            raise ConfigBundleError(f"Decrypted payload is invalid JSON: {exc}") from exc
    else:
        payload = bundle

    if not isinstance(payload, dict) or payload.get("format") != CONFIG_BUNDLE_FORMAT:
        raise ConfigBundleError("Invalid inner config payload.")
    return payload


def export_config_to_file(
    dest_path: str | Path,
    passphrase: str = "",
    selected_remotes: Optional[list[str]] = None,
    include_rclone: bool = True,
    state_dir: Optional[Path] = None,
    rclone_conf_path: Optional[Path] = None,
) -> tuple[Path, dict[str, Any]]:
    bundle = build_config_bundle(
        passphrase=passphrase,
        selected_remotes=selected_remotes,
        include_rclone=include_rclone,
        state_dir=state_dir,
        rclone_conf_path=rclone_conf_path,
    )
    out = Path(dest_path)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(bundle, indent=2), encoding="utf-8")
    try:
        os.chmod(out, 0o600)
    except OSError:
        pass
    return out, bundle


def apply_imported_config(
    payload: dict[str, Any],
    overwrite_existing_remotes: bool = False,
    remotes_to_import: Optional[list[str]] = None,
    state_dir: Optional[Path] = None,
    rclone_conf_path: Optional[Path] = None,
) -> dict[str, Any]:
    """
    Merge imported tool settings and rclone remotes onto this device.
    Creates a timestamped `.bak` of any existing rclone.conf and enforces 0600 permissions.
    """
    imported_settings = payload.get("tool_settings") or {}
    if isinstance(imported_settings, dict) and imported_settings:
        save_tool_settings(imported_settings, state_dir=state_dir)

    incoming_remotes = payload.get("rclone_remotes") or {}
    added: list[str] = []
    updated: list[str] = []
    skipped: list[str] = []
    backup_path_str = ""

    conf_path = rclone_conf_path or locate_rclone_config()

    if isinstance(incoming_remotes, dict) and incoming_remotes:
        existing = read_rclone_remotes(conf_path)
        for name, kv in incoming_remotes.items():
            if remotes_to_import is not None and name not in remotes_to_import:
                continue
            if not isinstance(kv, dict):
                continue
            clean_kv = {str(k): str(v) for k, v in kv.items()}
            if name in existing:
                if overwrite_existing_remotes:
                    existing[name] = clean_kv
                    updated.append(name)
                else:
                    skipped.append(name)
            else:
                existing[name] = clean_kv
                added.append(name)

        if added or updated:
            conf_path.parent.mkdir(parents=True, exist_ok=True)
            if conf_path.exists():
                bak = conf_path.with_name(
                    f"{conf_path.name}.bak_{datetime.now().strftime('%Y%m%d_%H%M%S')}"
                )
                shutil.copy2(conf_path, bak)
                backup_path_str = str(bak)
            tmp = conf_path.with_suffix(".conf.tmp")
            tmp.write_text(format_rclone_conf(existing), encoding="utf-8")
            try:
                os.chmod(tmp, 0o600)
            except OSError:
                pass
            os.replace(tmp, conf_path)
            try:
                os.chmod(conf_path, 0o600)
            except OSError:
                pass

    return {
        "rclone_conf_path": str(conf_path),
        "rclone_backup_path": backup_path_str,
        "remotes_added": added,
        "remotes_updated": updated,
        "remotes_skipped": skipped,
        "settings_applied": bool(imported_settings),
    }
