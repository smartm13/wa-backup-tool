#!/usr/bin/env bash
# ==============================================================================
# wa-backup-tool — One-liner installer, updater & smart launcher
#
# Usage:
#   curl -fsSL https://raw.githubusercontent.com/smartm13/wa-backup-tool/main/install.sh | bash
#
# Behavior when already installed:
#   - Skips package installation if python3, git, and rclone are present
#   - Fast-forward updates the repo if newer commits exist on origin/main
#     (gracefully continues offline or if local edits exist)
#   - Launches `wa-backup` interactively (which detects any already-running job)
# ==============================================================================
set -euo pipefail

REPO_URL="${WA_BACKUP_REPO_URL:-https://github.com/smartm13/wa-backup-tool.git}"
REPO_BRANCH="${WA_BACKUP_BRANCH:-main}"
INSTALL_ROOT="${HOME}/.wa-backup-tool"
REPO_DIR="${INSTALL_ROOT}/repo"

is_termux() {
    [[ -n "${TERMUX_VERSION:-}" ]] || [[ "${PREFIX:-}" == *"/com.termux/"* ]]
}

# Detect if setup was already completed previously
ALREADY_INSTALLED=0
if [[ -d "${REPO_DIR}/.git" ]]; then
    ALREADY_INSTALLED=1
fi

if [[ "${ALREADY_INSTALLED}" == "0" ]]; then
    echo "================================================================"
    echo "  WA Backup Tool — Installer & Launcher"
    echo "================================================================"
fi

if is_termux; then
    MISSING_PKGS=()
    command -v python3 >/dev/null 2>&1 || command -v python >/dev/null 2>&1 || MISSING_PKGS+=(python)
    command -v git >/dev/null 2>&1 || MISSING_PKGS+=(git)
    command -v rclone >/dev/null 2>&1 || MISSING_PKGS+=(rclone)

    if (( ${#MISSING_PKGS[@]} > 0 )); then
        echo "[*] Installing required Termux packages: ${MISSING_PKGS[*]}"
        pkg update -y
        pkg install -y "${MISSING_PKGS[@]}"
    elif [[ "${ALREADY_INSTALLED}" == "0" ]]; then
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
        OLD_REV="$(git -C "${REPO_DIR}" rev-parse --short HEAD 2>/dev/null || echo 'unknown')"
        if git -C "${REPO_DIR}" fetch --quiet --depth 1 origin "${REPO_BRANCH}" 2>/dev/null; then
            REMOTE_REV="$(git -C "${REPO_DIR}" rev-parse --short "origin/${REPO_BRANCH}" 2>/dev/null || echo '')"
            if [[ -n "${REMOTE_REV}" && "${OLD_REV}" != "${REMOTE_REV}" ]]; then
                if [[ -z "$(git -C "${REPO_DIR}" status --porcelain 2>/dev/null)" ]]; then
                    git -C "${REPO_DIR}" checkout --quiet -B "${REPO_BRANCH}" "origin/${REPO_BRANCH}"
                    echo "[*] Updated wa-backup-tool (${OLD_REV} -> ${REMOTE_REV})."
                else
                    echo "[!] Update available (${OLD_REV} -> ${REMOTE_REV}), skipped because local files were modified."
                fi
            fi
        fi
    else
        echo "[*] Cloning ${REPO_URL} into ${REPO_DIR}..."
        git clone --depth 1 --branch "${REPO_BRANCH}" "${REPO_URL}" "${REPO_DIR}"
    fi
    APP_CLI_DIR="${REPO_DIR}/cli"
fi

# Ensure 'wa-backup' launcher command is present and up to date
LAUNCHER="${BIN_DIR}/wa-backup"
cat > "${LAUNCHER}" <<EOF
#!/usr/bin/env bash
set -euo pipefail
export PYTHONPATH="${APP_CLI_DIR}\${PYTHONPATH:+:\$PYTHONPATH}"
exec python3 -m wa_backup "\$@"
EOF
chmod +x "${LAUNCHER}"

if [[ "${ALREADY_INSTALLED}" == "0" ]]; then
    echo "[*] Installed command: ${LAUNCHER}"
    echo "[*] You can launch the tool anytime by running: wa-backup"
    echo ""
fi

# Launch interactive TUI immediately, re-attaching /dev/tty when invoked via 'curl ... | bash'
if [[ "${WA_BACKUP_NO_LAUNCH:-0}" != "1" ]]; then
    if [[ -r /dev/tty ]]; then
        exec "${LAUNCHER}" </dev/tty
    else
        exec "${LAUNCHER}"
    fi
fi
