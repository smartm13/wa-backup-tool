#!/usr/bin/env bash
# ==============================================================================
# wa-backup-tool — One-liner installer & launcher for Termux (Android), Linux, macOS
#
# Usage:
#   curl -fsSL https://raw.githubusercontent.com/smartm13/wa-backup-tool/main/install.sh | bash
# ==============================================================================
set -euo pipefail

REPO_URL="${WA_BACKUP_REPO_URL:-https://github.com/smartm13/wa-backup-tool.git}"
REPO_BRANCH="${WA_BACKUP_BRANCH:-main}"
INSTALL_ROOT="${HOME}/.wa-backup-tool"
REPO_DIR="${INSTALL_ROOT}/repo"

is_termux() {
    [[ -n "${TERMUX_VERSION:-}" ]] || [[ "${PREFIX:-}" == *"/com.termux/"* ]]
}

echo "================================================================"
echo "  WA Backup Tool — Installer & Launcher"
echo "================================================================"

if is_termux; then
    echo "[*] Detected Termux on Android."
    MISSING_PKGS=()
    command -v python3 >/dev/null 2>&1 || command -v python >/dev/null 2>&1 || MISSING_PKGS+=(python)
    command -v git >/dev/null 2>&1 || MISSING_PKGS+=(git)
    command -v rclone >/dev/null 2>&1 || MISSING_PKGS+=(rclone)

    if (( ${#MISSING_PKGS[@]} > 0 )); then
        echo "[*] Installing required Termux packages: ${MISSING_PKGS[*]}"
        pkg update -y
        pkg install -y "${MISSING_PKGS[@]}"
    else
        echo "[*] python, git, and rclone are already installed."
    fi

    # Check shared storage readability
    if [[ ! -d "/sdcard/Android/media" ]] || ! ls "/sdcard/Android/media" >/dev/null 2>&1; then
        echo ""
        echo "[!] Termux does not have full shared storage access yet."
        echo "    1) Running 'termux-setup-storage'..."
        termux-setup-storage || true
        echo "    2) On Android 11-16, also enable 'All files access' for Termux:"
        echo "       Settings -> Apps -> Special app access -> All files access -> Termux"
        echo ""
    fi

    BIN_DIR="${PREFIX}/bin"
else
    echo "[*] Detected standard Unix environment."
    if ! command -v python3 >/dev/null 2>&1; then
        echo "[ERROR] python3 is required (Python 3.10+)." >&2
        exit 1
    fi
    BIN_DIR="${HOME}/.local/bin"
    mkdir -p "${BIN_DIR}"
fi

# Support installing from a local checkout if SCRIPT_DIR already has cli/wa_backup
SCRIPT_SOURCE_DIR=""
if [[ -n "${BASH_SOURCE[0]:-}" ]] && [[ -f "${BASH_SOURCE[0]}" ]]; then
    CANDIDATE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
    if [[ -d "${CANDIDATE_DIR}/cli/wa_backup" ]]; then
        SCRIPT_SOURCE_DIR="${CANDIDATE_DIR}"
    fi
fi

mkdir -p "${INSTALL_ROOT}"

if [[ -n "${SCRIPT_SOURCE_DIR}" ]]; then
    echo "[*] Using local repository at: ${SCRIPT_SOURCE_DIR}"
    APP_CLI_DIR="${SCRIPT_SOURCE_DIR}/cli"
else
    if [[ -d "${REPO_DIR}/.git" ]]; then
        echo "[*] Updating existing checkout in ${REPO_DIR}..."
        git -C "${REPO_DIR}" fetch --depth 1 origin "${REPO_BRANCH}"
        git -C "${REPO_DIR}" checkout -B "${REPO_BRANCH}" "origin/${REPO_BRANCH}"
    else
        echo "[*] Cloning ${REPO_URL} into ${REPO_DIR}..."
        git clone --depth 1 --branch "${REPO_BRANCH}" "${REPO_URL}" "${REPO_DIR}"
    fi
    APP_CLI_DIR="${REPO_DIR}/cli"
fi

# Install 'wa-backup' launcher command
LAUNCHER="${BIN_DIR}/wa-backup"
cat > "${LAUNCHER}" <<EOF
#!/usr/bin/env bash
set -euo pipefail
export PYTHONPATH="${APP_CLI_DIR}\${PYTHONPATH:+:\$PYTHONPATH}"
exec python3 -m wa_backup "\$@"
EOF
chmod +x "${LAUNCHER}"

echo "[*] Installed command: ${LAUNCHER}"
echo "[*] You can launch the tool anytime by running: wa-backup"
echo ""

# Launch interactive TUI immediately, re-attaching /dev/tty when invoked via 'curl ... | bash'
if [[ "${WA_BACKUP_NO_LAUNCH:-0}" != "1" ]]; then
    if [[ -r /dev/tty ]]; then
        exec "${LAUNCHER}" </dev/tty
    else
        exec "${LAUNCHER}"
    fi
fi
