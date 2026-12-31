"""Generate verified ADB shell move commands when direct Android/media write is blocked."""

from __future__ import annotations

import shlex
from pathlib import Path

from .scanner import DEFAULT_WHATSAPP_DEST


def generate_adb_move_script(
    staging_whatsapp_dir: str,
    final_whatsapp_dir: str = DEFAULT_WHATSAPP_DEST,
    expected_file_count: int = 0,
) -> str:
    """Return a clean, safe set of ADB commands to move staged WhatsApp files into Android/media."""
    src = shlex.quote(staging_whatsapp_dir)
    dst = shlex.quote(final_whatsapp_dir)
    parent = shlex.quote(str(Path(final_whatsapp_dir).parent).replace("\\", "/"))

    lines = [
        "# ============================================================================",
        "# WA Backup Tool - ADB Move Script (Fallback when direct Android/media write",
        "# is blocked on this device).",
        "#",
        "# Prerequisites on target phone:",
        "#   1. Install WhatsApp and open it ONCE to the language screen, then close it.",
        "#   2. Enable USB Debugging (Developer Options) and connect phone to PC.",
        "#   3. Run: adb devices   (confirm your phone shows as 'device')",
        "# ============================================================================",
        "",
        "# 1. Enter adb shell (or run the one-liner below directly from your PC terminal):",
        f'adb shell "mkdir -p {parent}"',
        "",
        "# 2. If a WhatsApp folder already exists at destination, back it up safely:",
        f'adb shell "if [ -d {dst} ]; then mv {dst} {dst}.old_$(date +%Y%m%d_%H%M%S); fi"',
        "",
        "# 3. Move the verified staged WhatsApp folder into the final destination (instant rename on same volume):",
        f'adb shell "mv {src} {dst}"',
        "",
        "# 4. Verify folder structure, total size, and file count:",
        f'adb shell "ls -la {dst} && du -sh {dst} && find {dst} -type f | wc -l"',
    ]
    if expected_file_count > 0:
        lines.append(f"#    Expected file count: {expected_file_count}")
    lines.extend(
        [
            "",
            "# 5. Verify latest Databases/msgstore*.crypt* exists:",
            f'adb shell "ls -lh {dst}/Databases/"',
            "",
            "# 6. Now proceed with the WhatsApp Offline Restore Checklist!",
        ]
    )
    return "\n".join(lines) + "\n"


def save_adb_move_script(
    script_path: str | Path,
    staging_whatsapp_dir: str,
    final_whatsapp_dir: str = DEFAULT_WHATSAPP_DEST,
    expected_file_count: int = 0,
) -> Path:
    p = Path(script_path)
    p.parent.mkdir(parents=True, exist_ok=True)
    content = generate_adb_move_script(staging_whatsapp_dir, final_whatsapp_dir, expected_file_count)
    p.write_text(content, encoding="utf-8")
    return p
