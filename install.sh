#!/usr/bin/env bash
# ──────────────────────────────────────────────────────────────────────────────
# Kompile Installer
#
# Downloads and installs the kompile distribution for the current platform.
# The distribution includes CLI binaries, the web application JAR, and default
# configuration.
#
# Usage:
#   curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
#   curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash -s -- --version 0.1.0-rc.1
#   curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash -s -- --jvm --no-modify-path
#   bash install.sh --dev
#
#   --dev installs straight from the local checkout: the newest shaded/exec JAR
#   of each component is copied (and renamed) from the repository target/ dirs,
#   falling back to the local Maven repository (~/.m2) when a checkout artifact
#   is missing. No download, no archive, and no manifest cleanup is performed.
#
# Environment variables:
#   KOMPILE_INSTALL_DIR    Install directory (default: ~/.kompile)
#   KOMPILE_BASE_URL       Base URL for downloads (default: GitHub Releases)
#   KOMPILE_VERSION        Version to install (default: latest on channel)
#   KOMPILE_UPDATE_CHANNEL Release channel: prerelease (default) or stable
#   KOMPILE_VARIANT        Distribution variant (default: auto -> cli-harness, full, cli-only)
#   KOMPILE_HARNESS_TIER   Harness tier: jvm or native (default: portable jvm/JBang with native fallback)
#   KOMPILE_MODIFY_PATH    Set to 0 to skip editing shell PATH config (default: 1)
#   KOMPILE_ALLOW_SUDO     Set to 1 to allow installing under sudo into root's home
#   KOMPILE_RUN_DOCTOR     Set to 1 to run 'kompile doctor' after install
#   KOMPILE_DEV            Set to 1 to enable --dev developer mode
#   KOMPILE_INSTALL_JOBS   Concurrent part downloads for split archives (default: 4)
# ──────────────────────────────────────────────────────────────────────────────
set -euo pipefail

# ── Defaults ─────────────────────────────────────────────────────────────────

INSTALL_DIR="${KOMPILE_INSTALL_DIR:-${HOME}/.kompile}"
BASE_URL="${KOMPILE_BASE_URL:-}"
VERSION="${KOMPILE_VERSION:-}"
CHANNEL="${KOMPILE_UPDATE_CHANNEL:-${KOMPILE_CHANNEL:-prerelease}}"
CHANNEL_EXPLICIT=false
if [ -n "${KOMPILE_UPDATE_CHANNEL:-}${KOMPILE_CHANNEL:-}" ]; then
    CHANNEL_EXPLICIT=true
fi
# Default: auto tries `cli-harness` first (portable JVM/JBang archive, with native fallback),
# then falls back to `full` and `cli-only` for older releases.
# Override with --variant or KOMPILE_VARIANT.
VARIANT="${KOMPILE_VARIANT:-}"       # empty = auto (cli-harness -> full -> cli-only)
HARNESS_TIER="${KOMPILE_HARNESS_TIER:-}"  # empty = auto (portable any -> native), or: jvm | native
BACKEND_PROFILE="${KOMPILE_BACKEND_PROFILE:-}"
DISTRIBUTION_CLASSIFIER=""
GITHUB_REPO="GetKompile/kompile"
VERBOSE=false
MODIFY_PATH="${KOMPILE_MODIFY_PATH:-1}"
RUN_DOCTOR="${KOMPILE_RUN_DOCTOR:-0}"
DEV_MODE="${KOMPILE_DEV:-0}"
DOWNLOAD_JOBS="${KOMPILE_INSTALL_JOBS:-4}"
UPDATE_MODE=false
FORCE=false
ARCHIVE_URL=""
CHECKSUM_URL=""
TEMP_DIR=""
RELEASE_ASSETS_CACHE_FILE=""
RELEASE_ASSET_NAMES=""
RELEASE_ASSET_NAMES_LOADED=false
RESOLVE_STARTED=${SECONDS}
UPDATE_WORK_DIR=""
UPDATE_MUTATION_STARTED=false
UPDATE_COMMITTED=false
UPDATE_LOCK_DIR=""
UPDATE_LOCK_HELD=false
UPDATE_INSTALLED_PATHS=""
UPDATE_BACKED_PATHS=""
UPDATE_BACKUP_ROOT=""
PRESERVE_UPDATE_RECOVERY=false

cleanup() {
    local status=$?
    trap - EXIT INT TERM
    set +e
    if [ "${UPDATE_MUTATION_STARTED}" = true ] && [ "${UPDATE_COMMITTED}" != true ] \
            && declare -F rollback_update_payload >/dev/null; then
        if rollback_update_payload "${UPDATE_INSTALLED_PATHS}" \
                "${UPDATE_BACKED_PATHS}" "${UPDATE_BACKUP_ROOT}"; then
            UPDATE_MUTATION_STARTED=false
            info "Previous managed payload restored after update failure"
        else
            PRESERVE_UPDATE_RECOVERY=true
            error "Rollback was incomplete; recovery files were retained at ${UPDATE_WORK_DIR}"
            status=1
        fi
    fi
    if [ -n "${RELEASE_ASSETS_CACHE_FILE}" ] && [ -f "${RELEASE_ASSETS_CACHE_FILE}" ]; then
        rm -f -- "${RELEASE_ASSETS_CACHE_FILE}" 2>/dev/null || true
    fi
    if [ -n "${TEMP_DIR}" ] && [ -d "${TEMP_DIR}" ]; then
        if ! rm -rf -- "${TEMP_DIR}"; then
            error "Could not remove installer temporary directory: ${TEMP_DIR}"
            status=1
        fi
    fi
    if [ "${PRESERVE_UPDATE_RECOVERY}" != true ] \
            && [ -n "${UPDATE_WORK_DIR}" ] && [ -d "${UPDATE_WORK_DIR}" ]; then
        if ! rm -rf -- "${UPDATE_WORK_DIR}"; then
            error "Could not remove completed update workspace: ${UPDATE_WORK_DIR}"
            status=1
        fi
    fi
    if [ "${UPDATE_LOCK_HELD}" = true ] && [ "${PRESERVE_UPDATE_RECOVERY}" != true ]; then
        rm -f -- "${UPDATE_LOCK_DIR}/pid" 2>/dev/null
        if ! rmdir -- "${UPDATE_LOCK_DIR}" 2>/dev/null; then
            error "Could not release update lock: ${UPDATE_LOCK_DIR}"
            status=1
        fi
    fi
    exit "${status}"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# ── Argument parsing ─────────────────────────────────────────────────────────

while [ $# -gt 0 ]; do
    case "$1" in
        --version|-v)   VERSION="$2"; shift 2 ;;
        --channel)      CHANNEL="$2"; CHANNEL_EXPLICIT=true; shift 2 ;;
        --prerelease)   CHANNEL="prerelease"; CHANNEL_EXPLICIT=true; shift ;;
        --stable)       CHANNEL="stable"; CHANNEL_EXPLICIT=true; shift ;;
        --variant)      VARIANT="$2"; shift 2 ;;
        --backend-profile) BACKEND_PROFILE="$2"; shift 2 ;;
        --distribution-classifier) DISTRIBUTION_CLASSIFIER="$2"; shift 2 ;;
        --dir|-d)       INSTALL_DIR="$2"; shift 2 ;;
        --url|-u)       BASE_URL="$2"; shift 2 ;;
        --dev|--developer) DEV_MODE=1; shift ;;
        --update)       UPDATE_MODE=true; shift ;;
        --archive-url)  ARCHIVE_URL="$2"; shift 2 ;;
        --checksum-url) CHECKSUM_URL="$2"; shift 2 ;;
        --force)        FORCE=true; shift ;;
        --verbose)      VERBOSE=true; shift ;;
        --native)       HARNESS_TIER="native"; shift ;;
        --jvm|--portable) HARNESS_TIER="jvm"; shift ;;
        --modify-path)  MODIFY_PATH=1; shift ;;
        --no-modify-path) MODIFY_PATH=0; shift ;;
        --doctor)       RUN_DOCTOR=1; shift ;;
        --help|-h)
            echo "Usage: install.sh [OPTIONS]"
            echo ""
            echo "Options:"
            echo "  --version, -v VERSION   Version to install (default: latest on channel)"
            echo "  --channel CHANNEL       Release channel: prerelease (default) or stable"
            echo "  --prerelease            Install from the prerelease channel (default)"
            echo "  --stable                Install stable non-prerelease releases only"
            echo "  --variant VARIANT       Distribution variant (default: auto)"
            echo "                          Auto installs 'cli-harness' first, falling back to 'full' then 'cli-only'."
            echo "                          Options: cli-harness, full, local, cli-only, local-runtime, contextual-intelligence, coding-tools, kourier, crawl-manager, model-staging, pipeline-serving, hosted, cpu-intel, cpu-arm, cuda, amd-zluda"
            echo "                          'cli-harness' is the slim backend-agnostic CLI + chat webapp (no ND4J/GPU payload)."
            echo "                          'local-runtime' overlays local ML/embeddings/graph support onto a slim cli-harness install."
            echo "                          'contextual-intelligence' overlays the standalone Graphs, Ontologies, Reasoning & QA app (:8083)."
            echo "                          'coding-tools' overlays the standalone GitHub-like PR/Diff/Draft Reviewer & Code Explorer app (:8084)."
            echo "                          'kourier' overlays the standalone Kourier multi-peer scheduling, calendar & shared inbox app (:8085)."
            echo "                          'crawl-manager' overlays the standalone Crawl Manager app (:8082)."
            echo "                          'model-staging' overlays the standalone Model Staging service (:8090)."
            echo "                          'pipeline-serving' overlays the standalone Pipeline Serving worker."
            echo "                          'local' contains the CLI and native folder-local MCP/model workers."
            echo "                          The 'full' variant includes server jars and a bundled Java runtime."
            echo "  --jvm, --portable       Prefer the portable JVM/JBang archive (cli-harness-any; default)"
            echo "  --native                Prefer the native binary lane for cli-harness"
            echo "  --backend-profile P     Select a backend-qualified archive lane."
            echo "                          Examples: cpu, cpu-avx2, cuda-12.9, zluda-rocm-7.2.4, zluda-rocm-10.0.0"
            echo "                          'auto' (the default for --variant local-runtime) detects the host"
            echo "                          accelerator: NVIDIA installs the newest CUDA lane the driver supports,"
            echo "                          AMD asks whether to use ROCm or Vulkan (ROCm when nobody is at the"
            echo "                          terminal), Apple Silicon installs MPS. A lane the release does not"
            echo "                          publish falls through to the next, ending at cpu."
            echo "  --dir, -d DIR           Install directory (default: ~/.kompile)"
            echo "  --url, -u URL           Base URL for distribution archives"
            echo "  --no-modify-path        Do not edit your shell profile to add bin/ to PATH"
            echo "                          (same effect as setting KOMPILE_MODIFY_PATH=0)"
            echo "  --modify-path           Add bin/ to your shell profile (enabled by default on fresh installs)"
            echo "  --doctor                Run 'kompile doctor' diagnostics after installation"
            echo "  --dev, --developer      Developer install: copy the newest shaded/exec JARs directly"
            echo "                          from the repo checkout (fallback: ~/.m2) into <dir>/lib —"
            echo "                          no download, no archive, no manifest cleanup."
            echo "  --force                 Replace modified managed files during update/reinstall"
            echo "  --verbose               Show detailed output"
            echo "  --help, -h              Show this help"
            exit 0
            ;;
        *)
            echo "Unknown option: $1" >&2
            exit 1
            ;;
    esac
done

if [ "${UPDATE_MODE}" = true ] && [ "${DEV_MODE}" = "1" ]; then
    echo "--update and --dev cannot be used together" >&2
    exit 1
fi

CHANNEL="$(printf '%s' "${CHANNEL}" | tr '[:upper:]' '[:lower:]')"
case "${CHANNEL}" in
    prerelease|stable) ;;
    *)
        echo "Unsupported release channel '${CHANNEL}' (supported: prerelease, stable)." >&2
        exit 1
        ;;
esac

# Refuse to run fresh installs under sudo from a regular user's shell (matches Claude Code):
# installing under sudo puts ~/.kompile under /root instead of the user's home directory.
if [ "${UPDATE_MODE}" != true ] && [ "${DEV_MODE}" != "1" ] \
        && [ "$(id -u)" -eq 0 ] && [ -n "${SUDO_USER:-}" ] \
        && [ "${SUDO_USER}" != "root" ] && [ -z "${KOMPILE_ALLOW_SUDO:-}" ]; then
    echo "Error: do not run this installer with sudo." >&2
    echo "" >&2
    echo "Kompile installs into your home directory (${HOME}/.kompile) and does not need root." >&2
    echo "Re-run without sudo, or set KOMPILE_ALLOW_SUDO=1 to install for root intentionally." >&2
    exit 1
fi
validate_token() {
    local name="$1" value="$2"
    if [ -z "${value}" ] || ! [[ "${value}" =~ ^[A-Za-z0-9][A-Za-z0-9._-]*$ ]]; then
        echo "Invalid ${name}: ${value}" >&2
        exit 1
    fi
}

if [ -n "${VERSION}" ]; then validate_token "version" "${VERSION#v}"; VERSION="${VERSION#v}"; fi
if [ -n "${VARIANT}" ]; then validate_token "variant" "${VARIANT}"; fi
if [ -n "${BACKEND_PROFILE}" ]; then validate_token "backend profile" "${BACKEND_PROFILE}"; fi
if [ -n "${DISTRIBUTION_CLASSIFIER}" ]; then validate_token "distribution classifier" "${DISTRIBUTION_CLASSIFIER}"; fi

# The product ZLUDA variant tracks the currently qualified default. Exact ROCm
# candidates remain opt-in through --backend-profile.
if [ -z "${BACKEND_PROFILE}" ] && [ "${VARIANT}" = "amd-zluda" ]; then
    BACKEND_PROFILE="zluda-rocm-7.2.4"
fi

# Read the active local-runtime backend profile installed in INSTALL_DIR (if any)
# so backend-coupled serving overlays match the local runtime rather than silently
# falling back to cpu.
installed_local_runtime_backend() {
    local value=""
    if [ -f "${INSTALL_DIR}/.local-runtime-dist-info.json" ]; then
        value="$(sed -n 's/.*"backendProfile"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' \
            "${INSTALL_DIR}/.local-runtime-dist-info.json" | sed -n '1p')"
    fi
    if [ -z "${value}" ] && [ -f "${INSTALL_DIR}/.dist-info.json" ]; then
        value="$(sed -n 's/.*"localRuntimeBackendProfile"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' \
            "${INSTALL_DIR}/.dist-info.json" | sed -n '1p')"
    fi
    case "${value}" in
        ""|none) return 0 ;;
        *) printf '%s' "${value}" ;;
    esac
}

INHERITED_LOCAL_RUNTIME_BACKEND=""
if [ -z "${BACKEND_PROFILE}" ] && [ "${UPDATE_MODE}" != true ] && [ -z "${ARCHIVE_URL}" ]; then
    case "${VARIANT}" in
        pipeline-serving|model-staging)
            _LOCAL_RT_BACKEND="$(installed_local_runtime_backend)"
            if [ -n "${_LOCAL_RT_BACKEND}" ] && [ "${_LOCAL_RT_BACKEND}" != "cpu" ]; then
                BACKEND_PROFILE="${_LOCAL_RT_BACKEND}"
                INHERITED_LOCAL_RUNTIME_BACKEND="${_LOCAL_RT_BACKEND}"
            fi
            unset _LOCAL_RT_BACKEND
            ;;
    esac
fi

# The local-runtime overlay follows the host accelerator unless a profile is
# named; the choice is made against the release once its version is known. An
# update keeps the installed lane, and an explicit archive URL names its own.
AUTO_BACKEND=false
if [ "${BACKEND_PROFILE}" = "auto" ]; then
    if [ "${VARIANT}" != "local-runtime" ]; then
        echo "--backend-profile auto is supported only with --variant local-runtime" >&2
        exit 1
    fi
    BACKEND_PROFILE=""
fi
if [ "${VARIANT}" = "local-runtime" ] && [ -z "${BACKEND_PROFILE}" ] \
        && [ "${UPDATE_MODE}" != true ] && [ -z "${ARCHIVE_URL}" ]; then
    AUTO_BACKEND=true
fi

# ── Platform detection ───────────────────────────────────────────────────────

detect_platform() {
    local os arch

    case "$(uname -s)" in
        Linux*)     os="linux" ;;
        Darwin*)    os="macosx" ;;
        CYGWIN*|MINGW*|MSYS*) os="windows" ;;
        *)
            echo "Unsupported operating system: $(uname -s)" >&2
            exit 1
            ;;
    esac

    case "$(uname -m)" in
        x86_64|amd64)   arch="x86_64" ;;
        aarch64|arm64)  arch="arm64" ;;
        armv7l|armhf)   arch="armhf" ;;
        *)
            echo "Unsupported architecture: $(uname -m)" >&2
            exit 1
            ;;
    esac

    # Detect Rosetta 2 on Apple Silicon so an x86_64 shell still gets native macosx-arm64.
    if [ "${os}" = "macosx" ] && [ "${arch}" = "x86_64" ]; then
        if [ "$(sysctl -n sysctl.proc_translated 2>/dev/null || echo 0)" = "1" ]; then
            arch="arm64"
        fi
    fi

    echo "${os}-${arch}"
}

PLATFORM="$(detect_platform)"
if [ "${BACKEND_PROFILE}" = "zluda-rocm-10.0.0" ] \
        && [ "${PLATFORM}" != "linux-x86_64" ]; then
    echo "ROCm 10 ZLUDA distributions are supported only on linux-x86_64 (got ${PLATFORM})" >&2
    exit 1
fi
ARCHIVE_EXT="tar.gz"
if [[ "${PLATFORM}" == windows* ]]; then
    ARCHIVE_EXT="zip"
fi

release_platform() {
    case "${BACKEND_PROFILE}" in
        ""|cpu) echo "${PLATFORM}" ;;
        cpu-*) echo "${PLATFORM}-${BACKEND_PROFILE#cpu-}" ;;
        cuda-*) echo "${PLATFORM}-${BACKEND_PROFILE}" ;;
        zluda) echo "${PLATFORM}-cuda-12.9-zluda" ;;
        zluda-rocm-*) echo "${PLATFORM}-cuda-12.9-${BACKEND_PROFILE}" ;;
        *) echo "${PLATFORM}-${BACKEND_PROFILE}" ;;
    esac
}

RELEASE_PLATFORM="$(release_platform)"

# ── Progress display ─────────────────────────────────────────────────────────
# (Defined early: --dev below runs before version resolution.)

info()  { echo "  $*"; }
step()  { echo ""; echo "==> $*"; }
error() { echo "ERROR: $*" >&2; }

# ── Developer mode: direct jar copy from checkout / local Maven repo ─────────
# No download, no archive, no manifest cleanup. Copies the newest shaded/exec
# JAR of each component from the repository target/ directory, falling back to
# ~/.m2/repository/ai/kompile when the checkout artifact is absent, and renames
# to the canonical lib/ names used by build-dist.sh.

dev_pick_jar() {
    local dir="$1" classifier="$2" best="" f
    for f in "${dir}"/*-"${classifier}".jar; do
        [ -f "$f" ] || continue
        case "$f" in *original-*|*-sources.jar|*-javadoc.jar) continue ;; esac
        if [ -z "$best" ] || [ "$f" -nt "$best" ]; then best="$f"; fi
    done
    # Fallback (same rule as build-dist.sh): some modules shade in place, so the
    # distributable artifact is the plain jar (original-* is the pre-shade copy).
    if [ -z "$best" ]; then
        for f in "${dir}"/*.jar; do
            [ -f "$f" ] || continue
            case "$f" in *original-*|*-sources.jar|*-javadoc.jar) continue ;; esac
            if [ -z "$best" ] || [ "$f" -nt "$best" ]; then best="$f"; fi
        done
    fi
    if [ -n "$best" ]; then printf '%s' "$best"; fi
    return 0
}

dev_copy() {
    local repo_dir="$1" artifact="$2" classifier="$3" lib_name="$4"
    local src cand m2_dir
    src="$(dev_pick_jar "${repo_dir}" "${classifier}")"
    if [ -z "${src}" ]; then
        for m2_dir in "${HOME}/.m2/repository/ai/kompile/${artifact}"/*/; do
            [ -d "${m2_dir}" ] || continue
            cand="$(dev_pick_jar "${m2_dir}" "${classifier}")"
            if [ -n "${cand}" ] && { [ -z "${src}" ] || [ "${cand}" -nt "${src}" ]; }; then
                src="${cand}"
            fi
        done
    fi
    if [ -n "${src}" ]; then
        # Fail loudly BEFORE truncating lib/<name>: a disk-full copy silently
        # leaves a truncated jar that later launches as "Invalid or corrupt jarfile".
        local src_bytes dest_bytes avail_bytes
        src_bytes="$(wc -c < "${src}" | tr -d '[:space:]')"
        avail_bytes="$(df -k "${INSTALL_DIR}" 2>/dev/null | awk 'NR==2 {print $4*1024}')"
        if [ -n "${avail_bytes}" ] && [ "${avail_bytes}" -gt 0 ] \
                && [ "${src_bytes}" -ge "${avail_bytes}" ]; then
            error "${lib_name}: ${src} is ${src_bytes} bytes but ${INSTALL_DIR} has only ${avail_bytes} free"
            error "Free disk space and rerun the install; refusing to write a truncated ${lib_name}"
            return 1
        fi
        cp -f "${src}" "${INSTALL_DIR}/lib/${lib_name}"
        dest_bytes="$(wc -c < "${INSTALL_DIR}/lib/${lib_name}" | tr -d '[:space:]')"
        if [ "${src_bytes}" != "${dest_bytes}" ]; then
            error "${lib_name}: copy truncated (${src_bytes} -> ${dest_bytes} bytes); disk may have filled mid-copy"
            rm -f -- "${INSTALL_DIR}/lib/${lib_name}"
            return 1
        fi
        info "  ${lib_name}  <-  ${src} ($(du -h "${src}" | cut -f1))"
    else
        info "  SKIP ${lib_name}  (no ${classifier} jar in ${repo_dir} or ~/.m2/repository/ai/kompile/${artifact})"
    fi
}

if [ "${DEV_MODE}" = "1" ]; then
    step "Developer install (direct copy from checkout / ~/.m2 — nothing is deleted)"
    echo ""
    info "Install:   ${INSTALL_DIR}"
    mkdir -p "${INSTALL_DIR}/lib"

    # Component table mirrors build-dist.sh exactly (source target -> lib name).
    dev_copy "kompile-cli/kompile-cli-main/target"                                                          kompile-cli                       shaded kompile-cli.jar
    dev_copy "kompile-cli/kompile-agent-cli/target"                                                         kompile-agent                     shaded kompile-agent.jar
    dev_copy "kompile-cli/kompile-app-cli/target"                                                           kompile-app-cli                   shaded kompile-app-cli.jar
    dev_copy "kompile-cli/kompile-model-cli/target"                                                         kompile-model                     shaded kompile-model.jar
    dev_copy "kompile-cli/kompile-component-cli/target"                                                     kompile-component                 shaded kompile-component.jar
    # CLI web handoff payload (ChatInstanceBootstrap). Absent target/ prints a
    # graceful SKIP, same as every other row.
    dev_copy "kompile-app/kompile-app-parent/kompile-app-chat/target"                                       kompile-app-chat                  exec   kompile-chat.jar
    dev_copy "kompile-app/kompile-app-parent/kompile-app-chat-harness/target"                               kompile-app-chat-harness          exec   kompile-chat-harness.jar
    dev_copy "kompile-cli/kompile-local-runtime/target"                                                     kompile-local-runtime             shaded kompile-local-runtime.jar
    dev_copy "kompile-app/kompile-app-parent/kompile-app-subprocess/kompile-app-subprocess-serving/target"  kompile-app-subprocess-serving    exec   kompile-model-serving.jar
    dev_copy "kompile-app/kompile-data/kompile-pipelines/kompile-pipeline-serving/target"                   kompile-pipeline-serving          exec   kompile-pipeline-serving.jar

    # Optional extras: copied only when present.
    dev_copy "kompile-app/kompile-data/kompile-compute-graphs/kompile-compute-graph-scripting/target"       kompile-compute-graph-scripting   exec   kompile-scripting-worker.jar
    dev_copy "kompile-app/kompile-middleware/kompile-sdk-serving/target"                                    kompile-sdk-serving               shaded kompile-sdk-serving.jar

    # First-party defaults are distribution payload, not user-authored overrides.
    SKILLS_SRC="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/skills"
    if [ -d "${SKILLS_SRC}" ]; then
        mkdir -p "${INSTALL_DIR}/lib/skills"
        cp -R "${SKILLS_SRC}/." "${INSTALL_DIR}/lib/skills/"
        info "Installed first-party skills into ${INSTALL_DIR}/lib/skills"
    fi

    # A JVM-tier install's bin/kompile is the dist launcher script, which carries the
    # CLI's JVM flags (heap policy, class-data sharing). Copying only the jars left it
    # stale. A native install's bin/kompile is the native binary and is left alone.
    LAUNCHER_SRC="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/kompile-dist/src/main/scripts/kompile.sh"
    LAUNCHER_DEST="${INSTALL_DIR}/bin/kompile"
    if [ -f "${LAUNCHER_SRC}" ] && [ -f "${LAUNCHER_DEST}" ] \
            && [ "$(head -c 2 "${LAUNCHER_DEST}")" = "#!" ] \
            && ! cmp -s "${LAUNCHER_SRC}" "${LAUNCHER_DEST}"; then
        # Same-dir temp + rename: a running launcher keeps reading its old inode.
        install -m 755 "${LAUNCHER_SRC}" "${INSTALL_DIR}/bin/.kompile.tmp.$$"
        mv -f "${INSTALL_DIR}/bin/.kompile.tmp.$$" "${LAUNCHER_DEST}"
        info "Refreshed launcher script ${LAUNCHER_DEST}"
    fi

    # Swapped exec jars invalidate any previously extracted subprocess classpath.
    if [ -d "${INSTALL_DIR}/lib/.boot-inf-extracted" ]; then
        rm -rf "${INSTALL_DIR}/lib/.boot-inf-extracted"
        info "Removed stale ${INSTALL_DIR}/lib/.boot-inf-extracted"
    fi

    step "Developer installation complete!"
    KOMPILE_BIN="${INSTALL_DIR}/bin/kompile"
    if [ -x "${KOMPILE_BIN}" ]; then
        echo ""
        echo "── Running post-install diagnostics ──────────────────────────────"
        KOMPILE_INSTALL_DIR="${INSTALL_DIR}" "${KOMPILE_BIN}" doctor --no-color || true
    fi
    exit 0
fi

# ── Version resolution ───────────────────────────────────────────────────────

resolve_version() {
    if [ -n "${VERSION}" ]; then
        echo "${VERSION}"
        return
    fi

    case "${CHANNEL}" in
        prerelease|stable) ;;
        *)
            echo "Unsupported release channel '${CHANNEL}' (supported: prerelease, stable)." >&2
            exit 1
            ;;
    esac

    # The repository also hosts model/data releases (for example `opennlp`), so
    # GitHub's generic /releases/latest endpoint is not a Kompile product channel.
    # Read releases in publication order and select the newest version matching CHANNEL.
    local response latest gh_token
    gh_token="${GITHUB_TOKEN:-${GH_TOKEN:-}}"
    if command -v curl &>/dev/null; then
        if [ -n "${gh_token}" ]; then
            response=$(curl -fsSL \
                -H "Accept: application/vnd.github+json" \
                -H "Authorization: Bearer ${gh_token}" \
                "https://api.github.com/repos/${GITHUB_REPO}/releases?per_page=100" \
                2>/dev/null || true)
        else
            response=$(curl -fsSL \
                -H "Accept: application/vnd.github+json" \
                "https://api.github.com/repos/${GITHUB_REPO}/releases?per_page=100" \
                2>/dev/null || true)
        fi
    elif command -v wget &>/dev/null; then
        if [ -n "${gh_token}" ]; then
            response=$(wget -qO- \
                --header="Accept: application/vnd.github+json" \
                --header="Authorization: Bearer ${gh_token}" \
                "https://api.github.com/repos/${GITHUB_REPO}/releases?per_page=100" \
                2>/dev/null || true)
        else
            response=$(wget -qO- \
                --header="Accept: application/vnd.github+json" \
                "https://api.github.com/repos/${GITHUB_REPO}/releases?per_page=100" \
                2>/dev/null || true)
        fi
    else
        response=""
    fi

    if command -v python3 >/dev/null 2>&1; then
        latest=$(printf '%s' "${response}" | python3 -c '
import json, re, sys
channel = sys.argv[1]
cache_file = sys.argv[2] if len(sys.argv) > 2 else ""
try:
    releases = json.load(sys.stdin)
except Exception:
    sys.exit(0)
if not isinstance(releases, list):
    sys.exit(0)
pattern = re.compile(r"^v?([0-9]+(?:\.[0-9]+)*(?:-[A-Za-z0-9][A-Za-z0-9._-]*)?)$")
for release in releases:
    if not isinstance(release, dict) or release.get("draft"):
        continue
    tag = str(release.get("tag_name") or "").strip()
    m = pattern.match(tag)
    if not m:
        continue
    ver = m.group(1)
    is_pre = bool(release.get("prerelease")) or ("-" in ver)
    if channel == "stable" and is_pre:
        continue
    if cache_file:
        try:
            assets = [
                str(a.get("name") or "")
                for a in (release.get("assets") or [])
                if isinstance(a, dict) and a.get("name")
            ]
            if assets:
                with open(cache_file, "w", encoding="utf-8") as fh:
                    fh.write("\n".join(assets) + "\n")
        except Exception:
            pass
    print(ver)
    sys.exit(0)
' "${CHANNEL}" "${RELEASE_ASSETS_CACHE_FILE:-}" 2>/dev/null || true)
    else
        latest=$(printf '%s\n' "${response}" | awk -v channel="${CHANNEL}" '
            /"tag_name"[[:space:]]*:/ {
                if (tag != "" && draft != "true") {
                    is_pre = (prerelease == "true" || index(tag, "-") > 0)
                    if (channel != "stable" || !is_pre) { print tag; exit }
                }
                tag = ""; draft = "false"; prerelease = "false"
                line = $0
                sub(/.*"tag_name"[[:space:]]*:[[:space:]]*"/, "", line)
                sub(/".*/, "", line)
                sub(/^v/, "", line)
                if (line ~ /^[0-9]+(\.[0-9]+)*(-[A-Za-z0-9][A-Za-z0-9._-]*)?$/) {
                    tag = line
                }
            }
            /"draft"[[:space:]]*:[[:space:]]*true/ { draft = "true" }
            /"prerelease"[[:space:]]*:[[:space:]]*true/ { prerelease = "true" }
            END {
                if (tag != "" && draft != "true") {
                    is_pre = (prerelease == "true" || index(tag, "-") > 0)
                    if (channel != "stable" || !is_pre) { print tag }
                }
            }
        ')
    fi

    if [ -z "${latest}" ]; then
        if [ "${CHANNEL}" = "stable" ]; then
            echo "No stable Kompile release was found on GitHub Releases. Use --channel prerelease or --version." >&2
        else
            echo "Could not determine latest version. Specify with --version." >&2
        fi
        exit 1
    fi

    echo "${latest}"
}

if [ -z "${VERSION}" ] && [ -z "${BASE_URL}" ] && [ -z "${ARCHIVE_URL}" ]; then
    RELEASE_ASSETS_CACHE_FILE="$(mktemp "${TMPDIR:-/tmp}/kompile-release-assets.XXXXXX" 2>/dev/null || true)"
fi
VERSION="$(resolve_version)"
validate_token "version" "${VERSION}"

# Cache the release asset list from one GitHub API response so candidate probing
# (auto-backend, -compile vs plain, .zip vs .tar.gz, single vs .parts) runs in
# memory instead of firing dozens of sequential HTTPS HEAD requests.
load_release_assets() {
    [ -z "${BASE_URL}" ] && [ -z "${ARCHIVE_URL}" ] || return 0
    if [ -n "${RELEASE_ASSETS_CACHE_FILE}" ] && [ -s "${RELEASE_ASSETS_CACHE_FILE}" ]; then
        RELEASE_ASSET_NAMES="$(cat "${RELEASE_ASSETS_CACHE_FILE}")"
        RELEASE_ASSET_NAMES_LOADED=true
        return 0
    fi
    local response gh_token api_url names=""
    gh_token="${GITHUB_TOKEN:-${GH_TOKEN:-}}"
    api_url="https://api.github.com/repos/${GITHUB_REPO}/releases/tags/v${VERSION}"
    if command -v curl &>/dev/null; then
        if [ -n "${gh_token}" ]; then
            response=$(curl -fsSL \
                -H "Accept: application/vnd.github+json" \
                -H "Authorization: Bearer ${gh_token}" \
                "${api_url}" 2>/dev/null || true)
        else
            response=$(curl -fsSL \
                -H "Accept: application/vnd.github+json" \
                "${api_url}" 2>/dev/null || true)
        fi
    elif command -v wget &>/dev/null; then
        if [ -n "${gh_token}" ]; then
            response=$(wget -qO- \
                --header="Accept: application/vnd.github+json" \
                --header="Authorization: Bearer ${gh_token}" \
                "${api_url}" 2>/dev/null || true)
        else
            response=$(wget -qO- \
                --header="Accept: application/vnd.github+json" \
                "${api_url}" 2>/dev/null || true)
        fi
    else
        return 0
    fi
    [ -n "${response}" ] || return 0
    if command -v python3 >/dev/null 2>&1; then
        names=$(printf '%s' "${response}" | python3 -c '
import json, sys
try:
    rel = json.load(sys.stdin)
except Exception:
    sys.exit(0)
if isinstance(rel, dict):
    for a in rel.get("assets") or []:
        if isinstance(a, dict) and a.get("name"):
            print(a["name"])
' 2>/dev/null || true)
    else
        names=$(printf '%s\n' "${response}" | awk '
            /"assets"[[:space:]]*:/ { in_assets = 1 }
            in_assets && /"name"[[:space:]]*:/ {
                line = $0
                sub(/.*"name"[[:space:]]*:[[:space:]]*"/, "", line)
                sub(/".*/, "", line)
                if (line != "") print line
            }
        ')
    fi
    if [ -n "${names}" ]; then
        RELEASE_ASSET_NAMES="${names}"
        RELEASE_ASSET_NAMES_LOADED=true
    fi
}
load_release_assets

# ── Download URL ─────────────────────────────────────────────────────────────

# Decode a file:// URI into a local filesystem path (handles %20 and other %XX escapes).
file_url_to_path() {
    local raw="${1#file://}"
    if [[ "${raw}" == *%* ]]; then
        raw="${raw//\\/\\\\}"
        printf '%b' "${raw//%/\\x}"
    else
        printf '%s' "${raw}"
    fi
}

# Check whether a URL is reachable (cached GitHub release asset lookup,
# direct stat for file://, or HEAD request fallback).
url_exists() {
    local url="$1"
    case "${url}" in
        file://*)
            [ -f "$(file_url_to_path "${url}")" ]
            return $?
            ;;
    esac
    if [ "${RELEASE_ASSET_NAMES_LOADED}" = true ]; then
        local gh_prefix="https://github.com/${GITHUB_REPO}/releases/download/v${VERSION}/"
        case "${url}" in
            "${gh_prefix}"*)
                local asset_name="${url#"${gh_prefix}"}"
                case $'\n'"${RELEASE_ASSET_NAMES}"$'\n' in
                    *$'\n'"${asset_name}"$'\n'*) return 0 ;;
                    *) return 1 ;;
                esac
                ;;
        esac
    fi
    if command -v curl &>/dev/null; then
        curl -fsSL --head -o /dev/null "${url}" 2>/dev/null
    elif command -v wget &>/dev/null; then
        wget -q --spider "${url}" 2>/dev/null
    else
        return 1
    fi
}

resolve_download_url() {
    local variant="$1"
    local extension="$2"
    local lane="${3:-${RELEASE_PLATFORM}}"
    local name="kompile-dist-${VERSION}-${variant}-${lane}.${extension}"
    if [ -n "${BASE_URL}" ]; then
        echo "${BASE_URL%/}/${name}"
    else
        echo "https://github.com/${GITHUB_REPO}/releases/download/v${VERSION}/${name}"
    fi
}

select_download_url() {
    local variant="$1" extension lane candidate
    local lanes=("${RELEASE_PLATFORM}")
    if [ "${variant}" = "contextual-intelligence" ] || [ "${variant}" = "coding-tools" ] || [ "${variant}" = "kourier" ]; then
        lanes=("any" "${RELEASE_PLATFORM}")
    elif [ "${variant}" = "local-runtime" ]; then
        # Prefer the -compile (Triton/optimized) lane by default where published,
        # falling back to the plain lane when a backend has no -compile artifact.
        case "${RELEASE_PLATFORM}" in
            *-compile|*-cudnn|*-zluda*)
                lanes=("${RELEASE_PLATFORM}") ;;
            *)
                lanes=("${RELEASE_PLATFORM}-compile" "${RELEASE_PLATFORM}") ;;
        esac
    elif [ "${variant}" = "cli-harness" ] && [ -z "${BACKEND_PROFILE}" ]; then
        case "${HARNESS_TIER}" in
            native) lanes=("${RELEASE_PLATFORM}") ;;
            jvm)    lanes=("any") ;;
            *)      lanes=("any" "${RELEASE_PLATFORM}") ;;
        esac
    fi
    if [ "${UPDATE_MODE}" = true ]; then
        local extensions=(zip)
    elif [[ "${PLATFORM}" == windows* ]] || [ "${variant}" = "local-runtime" ]; then
        # The local-runtime overlay is published as ZIP only; asking for it first
        # halves the lookups per lane.
        local extensions=(zip tar.gz)
    else
        local extensions=(tar.gz zip)
    fi
    for lane in "${lanes[@]}"; do
        for extension in "${extensions[@]}"; do
            candidate=$(resolve_download_url "${variant}" "${extension}" "${lane}")
            # An archive of 2 GiB or more is published as <archive>.parts plus pieces.
            if url_exists "${candidate}"; then
                printf '%s|%s|single|%s\n' "${extension}" "${lane}" "${candidate}"
                return 0
            elif url_exists "${candidate}.parts"; then
                printf '%s|%s|parts|%s\n' "${extension}" "${lane}" "${candidate}"
                return 0
            fi
        done
    done
    return 1
}

# ── Backend auto-detection (local-runtime) ───────────────────────────────────
# Candidates are ordered best-first for the host accelerator and always end at
# cpu. The first one this release publishes for the platform is installed, so a
# lane that was never built (CUDA 12.9 on linux-arm64, say) is skipped.

# CUDA lines Kompile builds, newest first (KOMPILE_PLATFORMS in build-scripts/build-common.sh).
AUTO_CUDA_LINES="13.1 12.9 12.6"

has_command() { command -v "$1" >/dev/null 2>&1; }

# Major CUDA version the NVIDIA driver supports, from the nvidia-smi banner
# ("CUDA Version: 12.8"); empty when the driver does not report one.
nvidia_driver_cuda_major() {
    local banner
    banner="$(nvidia-smi 2>/dev/null | grep -m1 -o 'CUDA Version: *[0-9][0-9]*' || true)"
    echo "${banner##*[: ]}"
}

# PCI vendor ids of the display adapters Linux exposes, e.g. 0x10de (NVIDIA), 0x1002 (AMD).
linux_display_vendors() {
    local device class vendor
    for device in /sys/bus/pci/devices/*; do
        { read -r class < "${device}/class" && read -r vendor < "${device}/vendor"; } 2>/dev/null || continue
        case "${class}" in 0x03*) echo "${vendor}" ;; esac
    done
}

host_has_amd_gpu() {
    case "${PLATFORM}" in
        linux-*)
            [ -e /dev/kfd ] || has_command rocm-smi || [[ "$(linux_display_vendors)" == *0x1002* ]] ;;
        windows-*)
            has_command powershell.exe && [[ "$(powershell.exe -NoProfile -Command \
                '(Get-CimInstance Win32_VideoController).Name' 2>/dev/null || true)" =~ AMD|Radeon ]] ;;
        *) return 1 ;;
    esac
}

backend_candidates() {
    local cuda_major line
    if has_command nvidia-smi && nvidia-smi -L >/dev/null 2>&1; then
        cuda_major="$(nvidia_driver_cuda_major)"
        for line in ${AUTO_CUDA_LINES}; do
            # The bundled CUDA runtime needs a driver of at least its own major
            # version; minor versions are forward compatible (12.8 driver, 12.9 runtime).
            if [ -z "${cuda_major}" ] || [ "${line%%.*}" -le "${cuda_major}" ]; then
                echo "cuda-${line}"
            else
                info "cuda-${line}: needs a newer NVIDIA driver (this one supports CUDA ${cuda_major}.x)" >&2
            fi
        done
    elif host_has_amd_gpu; then
        # The qualified ZLUDA default, as for the amd-zluda variant; ROCm 10 stays opt-in.
        echo "zluda-rocm-7.2.4"
    fi
    if [ "${PLATFORM}" = "macosx-arm64" ]; then echo "mps"; fi
    if has_command vulkaninfo || [ -e /dev/dri/renderD128 ] \
            || [ -e "${SYSTEMROOT:-/nonexistent}/System32/vulkan-1.dll" ]; then
        echo "vulkan"
    fi
    echo "cpu"
}

# Points the install at one backend and remembers its archive when the release has one.
try_backend() {
    BACKEND_PROFILE="$1"
    RELEASE_PLATFORM="$(release_platform)"
    AUTO_DOWNLOAD_SELECTION="$(select_download_url local-runtime)"
}

# An AMD GPU runs on either runtime and only its owner knows which one they
# want, so someone at a terminal is asked. Prints rocm or vulkan.
ask_amd_runtime() {
    local answer
    {
        echo ""
        echo "  This machine has an AMD GPU. Which GPU runtime should Kompile install?"
        echo "    1) ROCm    AMD's own GPU compute stack"
        echo "    2) Vulkan  the cross-vendor GPU API that ships with every current graphics driver"
    } >&2
    while true; do
        printf '  Choose 1 or 2 [1]: ' >&2
        read -r answer || answer=""
        case "${answer}" in
            ""|1|[Rr]*) echo "rocm"; return ;;
            2|[Vv]*) echo "vulkan"; return ;;
        esac
    done
}

AUTO_DOWNLOAD_SELECTION=""
if [ "${AUTO_BACKEND}" = true ]; then
    step "Detecting accelerator backend"
    AUTO_CANDIDATES="$(backend_candidates)"
    info "Candidates for this host, best first: $(echo ${AUTO_CANDIDATES})"
    for AUTO_CANDIDATE in ${AUTO_CANDIDATES}; do
        if try_backend "${AUTO_CANDIDATE}"; then break; fi
        info "${AUTO_CANDIDATE}: no local-runtime archive for ${PLATFORM} in ${VERSION}"
    done
    # The ROCm lane was found for an AMD GPU. With Vulkan published as well and
    # someone at the terminal, the choice is theirs; unattended installs keep ROCm.
    if [[ "${BACKEND_PROFILE}" == zluda-rocm-* ]] && [ -n "${AUTO_DOWNLOAD_SELECTION}" ] \
            && [[ " $(echo ${AUTO_CANDIDATES}) " == *" vulkan "* ]] && [ -t 0 ] && [ -t 2 ]; then
        ROCM_PROFILE="${BACKEND_PROFILE}"
        ROCM_SELECTION="${AUTO_DOWNLOAD_SELECTION}"
        if ! try_backend vulkan || [ "$(ask_amd_runtime)" = "rocm" ]; then
            BACKEND_PROFILE="${ROCM_PROFILE}"
            RELEASE_PLATFORM="$(release_platform)"
            AUTO_DOWNLOAD_SELECTION="${ROCM_SELECTION}"
        fi
    fi
    if [ -n "${AUTO_DOWNLOAD_SELECTION}" ]; then
        case "${BACKEND_PROFILE}" in
            zluda-rocm-*) AUTO_LABEL=" (ROCm)" ;;
            *) AUTO_LABEL="" ;;
        esac
        info "Selected backend: ${BACKEND_PROFILE}${AUTO_LABEL} (override with --backend-profile)"
    fi
fi

if [ -z "${VARIANT}" ]; then
    # Auto: install cli-harness by default (fast native binary or portable JVM);
    # fall back to full or cli-only on older releases without cli-harness.
    if AUTO_DOWNLOAD_SELECTION=$(select_download_url cli-harness); then
        VARIANT="cli-harness"
    elif AUTO_DOWNLOAD_SELECTION=$(select_download_url full); then
        VARIANT="full"
    else
        AUTO_DOWNLOAD_SELECTION=""
        echo "  (cli-harness/full distribution not published for ${PLATFORM} — installing cli-only;"
        echo "   chat runs from the bundled handoff JAR; server personas unavailable)"
        VARIANT="cli-only"
    fi
fi
if [ -z "${DISTRIBUTION_CLASSIFIER}" ]; then
    if [ "${VARIANT}" = "cli-harness" ] && [ -z "${BACKEND_PROFILE}" ]; then
        if [ "${HARNESS_TIER}" = "native" ]; then
            DISTRIBUTION_CLASSIFIER="${VARIANT}-${RELEASE_PLATFORM}"
        else
            DISTRIBUTION_CLASSIFIER="${VARIANT}-any"
        fi
    else
        DISTRIBUTION_CLASSIFIER="${VARIANT}-${RELEASE_PLATFORM}"
    fi
fi

DOWNLOAD_MODE=""
if [ -n "${ARCHIVE_URL}" ]; then
    DOWNLOAD_URL="${ARCHIVE_URL}"
    ARCHIVE_PATH="${ARCHIVE_URL%%\?*}"
    ARCHIVE_NAME="${ARCHIVE_PATH##*/}"
    case "${ARCHIVE_NAME}" in
        *.tar.gz) ARCHIVE_EXT="tar.gz" ;;
        *.zip) ARCHIVE_EXT="zip" ;;
        *) echo "Unsupported archive URL (expected .tar.gz or .zip): ${ARCHIVE_URL}" >&2; exit 1 ;;
    esac
else
    if [ -n "${AUTO_DOWNLOAD_SELECTION}" ]; then
        DOWNLOAD_SELECTION="${AUTO_DOWNLOAD_SELECTION}"
    elif ! DOWNLOAD_SELECTION=$(select_download_url "${VARIANT}"); then
        if [ -n "${INHERITED_LOCAL_RUNTIME_BACKEND}" ]; then
            if [ "${VARIANT}" = "pipeline-serving" ] && { [ -f "${INSTALL_DIR}/lib/kompile-pipeline-serving.jar" ] || [ -f "${INSTALL_DIR}/lib/kompile-local-runtime.jar" ]; }; then
                info "No ${VARIANT}-${RELEASE_PLATFORM} archive was found for version ${VERSION}."
                info "local-runtime (${INHERITED_LOCAL_RUNTIME_BACKEND}) already provides the matching pipeline-serving runtime; refusing to downgrade to cpu."
                info "Override explicitly with --backend-profile cpu if you really want the CPU archive."
                exit 0
            elif [ "${VARIANT}" = "model-staging" ]; then
                info "No ${VARIANT}-${RELEASE_PLATFORM} archive was found for version ${VERSION}; installing default ${PLATFORM} ${VARIANT} (preserving local-runtime backend ${INHERITED_LOCAL_RUNTIME_BACKEND})."
                BACKEND_PROFILE=""
                RELEASE_PLATFORM="$(release_platform)"
                DISTRIBUTION_CLASSIFIER="${VARIANT}-${RELEASE_PLATFORM}"
                if ! DOWNLOAD_SELECTION=$(select_download_url "${VARIANT}"); then
                    echo "No ${VARIANT}-${RELEASE_PLATFORM} distribution archive was found for version ${VERSION}" >&2
                    exit 1
                fi
            else
                echo "No ${VARIANT}-${RELEASE_PLATFORM} distribution archive was found for version ${VERSION}" >&2
                exit 1
            fi
        else
            echo "No ${VARIANT}-${RELEASE_PLATFORM} distribution archive was found for version ${VERSION}" >&2
            exit 1
        fi
    fi
    ARCHIVE_EXT="${DOWNLOAD_SELECTION%%|*}"
    _DL_REST="${DOWNLOAD_SELECTION#*|}"
    SELECTED_LANE="${_DL_REST%%|*}"
    _DL_REST="${_DL_REST#*|}"
    DOWNLOAD_MODE="${_DL_REST%%|*}"
    DOWNLOAD_URL="${_DL_REST#*|}"
    ARCHIVE_NAME="kompile-dist-${VERSION}-${VARIANT}-${SELECTED_LANE}.${ARCHIVE_EXT}"
    DISTRIBUTION_CLASSIFIER="${VARIANT}-${SELECTED_LANE}"
    if [ "${VARIANT}" = "local-runtime" ] && [ "${SELECTED_LANE}" = "${RELEASE_PLATFORM}-compile" ]; then
        case "${BACKEND_PROFILE}" in
            ""|cpu) BACKEND_PROFILE="cpu-compile" ;;
            *-compile) ;;
            *) BACKEND_PROFILE="${BACKEND_PROFILE}-compile" ;;
        esac
    fi
fi
if [ "${UPDATE_MODE}" = true ] && [ "${ARCHIVE_EXT}" != "zip" ]; then
    echo "Managed updates require a ZIP archive so link-free extraction can be validated safely" >&2
    exit 1
fi
if [ -z "${CHECKSUM_URL}" ]; then
    CHECKSUM_URL="${DOWNLOAD_URL}.sha256"
fi
if [ "${UPDATE_MODE}" = true ]; then
    case "${DOWNLOAD_URL}" in https://*|file://*) ;; *) echo "Update archive URL must use https or file" >&2; exit 1 ;; esac
    case "${CHECKSUM_URL}" in https://*|file://*) ;; *) echo "Update checksum URL must use https or file" >&2; exit 1 ;; esac
fi

# ── Update validation and promotion helpers ─────────────────────────────────

sha256_file() {
    if command -v sha256sum &>/dev/null; then
        sha256sum "$1" | awk '{print $1}'
    elif command -v shasum &>/dev/null; then
        shasum -a 256 "$1" | awk '{print $1}'
    else
        return 1
    fi
}

# SHA-256 of stdin, for hashing a download while it is being written.
sha256_stream() {
    if command -v sha256sum &>/dev/null; then
        sha256sum | awk '{print $1}'
    else
        shasum -a 256 | awk '{print $1}'
    fi
}

# Move an extracted tree into the install directory. A directory that already
# exists there is merged entry by entry; everything else is renamed into place.
# On one filesystem that copies no data, and a rename never rewrites a file that
# a running process still has open.
merge_tree() {
    local source="$1" target="$2" entry name
    for entry in "${source}"/* "${source}"/.[!.]* "${source}"/..?*; do
        [ -e "${entry}" ] || [ -L "${entry}" ] || continue
        name="${entry##*/}"
        if [ -d "${target}/${name}" ]; then
            if [ ! -d "${entry}" ] || [ -L "${entry}" ]; then
                error "Cannot replace directory ${target}/${name} with a file from the archive"
                return 1
            fi
            merge_tree "${entry}" "${target}/${name}"
        else
            mv -f -- "${entry}" "${target}/${name}"
        fi
    done
}

safe_relative_path() {
    local path="$1"
    case "${path}" in
        ""|.|./*|/*|[A-Za-z]:*|../*|*/../*|*/..|*/./*|*/.|*//*|*\\*) return 1 ;;
    esac
    return 0
}

state_owned_path() {
    case "$1" in
        config|config/*|data|data/*|models|models/*|components|components/*|\
        fact-sheets|fact-sheets/*|archives|archives/*|anserini|anserini/*) return 0 ;;
        *) return 1 ;;
    esac
}

reserved_update_path() {
    case "$1" in
        .update.lock|.update.lock/*|.manifest.sha256.update.*) return 0 ;;
        *) return 1 ;;
    esac
}

validate_install_target_parent() {
    local path="$1" parent current segment
    parent="${path%/*}"
    [ "${parent}" != "${path}" ] || return 0
    current="${INSTALL_DIR}"
    while [ -n "${parent}" ]; do
        segment="${parent%%/*}"
        current="${current}/${segment}"
        if [ -L "${current}" ]; then
            error "Managed path traverses a symbolic-link directory: ${path}"
            return 1
        fi
        if [ -e "${current}" ] && [ ! -d "${current}" ]; then
            error "Managed path parent is not a directory: ${path}"
            return 1
        fi
        [ "${parent}" = "${segment}" ] && break
        parent="${parent#*/}"
    done
}

manifest_path() {
    local line="$1" path
    path="${line#*  }"
    if [ "${path}" = "${line}" ]; then return 1; fi
    printf '%s' "${path}"
}

same_filesystem() {
    local dev_a="" dev_b=""
    if stat -c '%d' "$1" >/dev/null 2>&1; then
        dev_a=$(stat -c '%d' "$1" 2>/dev/null || true)
        dev_b=$(stat -c '%d' "$2" 2>/dev/null || true)
    elif stat -f '%d' "$1" >/dev/null 2>&1; then
        dev_a=$(stat -f '%d' "$1" 2>/dev/null || true)
        dev_b=$(stat -f '%d' "$2" 2>/dev/null || true)
    fi
    [ -n "${dev_a}" ] && [ "${dev_a}" = "${dev_b}" ]
}

tar_list_gzip() {
    if command -v pigz &>/dev/null; then
        pigz -dc "$1" | tar -tf -
    else
        tar -tzf "$1"
    fi
}

tar_extract_gzip() {
    local archive="$1" dest="$2"
    shift 2
    if command -v pigz &>/dev/null; then
        pigz -dc "${archive}" | tar -xf - -C "${dest}" "$@"
    else
        tar -xzf "${archive}" -C "${dest}" "$@"
    fi
}

verify_manifest() {
    local root="$1" manifest="$2" ignore_state="$3"
    local line expected path checked_manifest
    [ -f "${manifest}" ] || { error "Missing internal manifest: ${manifest}"; return 1; }
    checked_manifest=$(mktemp "${TEMP_DIR}/verify-manifest.XXXXXX") || return 1
    {
        while IFS= read -r line || [ -n "${line}" ]; do
            expected="${line%% *}"
            path="${line#*  }"
            if [ "${path}" = "${line}" ]; then
                error "Malformed manifest line: ${line}"
                return 1
            fi
            safe_relative_path "${path}" || { error "Unsafe manifest path: ${path}"; return 1; }
            reserved_update_path "${path}" \
                && { error "Manifest uses an updater-reserved path: ${path}"; return 1; }
            if [ "${ignore_state}" = true ] && state_owned_path "${path}"; then continue; fi
            [[ "${expected}" =~ ^[0-9A-Fa-f]{64}$ ]] \
                || { error "Invalid manifest checksum for ${path}"; return 1; }
            printf '%s\n' "${line}"
        done < "${manifest}"
    } > "${checked_manifest}" || { rm -f "${checked_manifest}"; return 1; }
    if command -v sha256sum &>/dev/null; then
        (cd "${root}" && sha256sum -c "${checked_manifest}" >/dev/null) \
            || { error "Manifest checksum validation failed"; rm -f "${checked_manifest}"; return 1; }
    elif command -v shasum &>/dev/null; then
        (cd "${root}" && shasum -a 256 -c "${checked_manifest}" >/dev/null) \
            || { error "Manifest checksum validation failed"; rm -f "${checked_manifest}"; return 1; }
    else
        error "No SHA-256 utility is available"
        rm -f "${checked_manifest}"
        return 1
    fi
    rm -f "${checked_manifest}"
}

verify_promoted_manifest_presence() {
    local root="$1" manifest="$2" line path target
    [ -f "${manifest}" ] || { error "Missing internal manifest: ${manifest}"; return 1; }
    while IFS= read -r line || [ -n "${line}" ]; do
        path="${line#*  }"
        if [ "${path}" = "${line}" ]; then
            error "Malformed manifest line: ${line}"
            return 1
        fi
        target="${root}/${path}"
        if [ -L "${target}" ] || [ ! -f "${target}" ]; then
            error "Promoted file missing or invalid after move: ${path}"
            return 1
        fi
    done < "${manifest}"
}

collect_manifest_paths() {
    local manifest="$1" output="$2" ignore_state="$3" line path
    {
        while IFS= read -r line || [ -n "${line}" ]; do
            path="${line#*  }"
            if [ "${path}" = "${line}" ]; then
                error "Malformed manifest line: ${line}"
                return 1
            fi
            safe_relative_path "${path}" || { error "Unsafe manifest path: ${path}"; return 1; }
            reserved_update_path "${path}" \
                && { error "Manifest uses an updater-reserved path: ${path}"; return 1; }
            if [ "${ignore_state}" = true ] && state_owned_path "${path}"; then continue; fi
            printf '%s\n' "${path}"
        done < "${manifest}"
    } > "${output}"
}

validate_archive_entries() {
    local entries_file="${TEMP_DIR}/archive.entries" entry first top=""
    if [ "${ARCHIVE_EXT}" = "tar.gz" ]; then
        tar_list_gzip "${TEMP_ARCHIVE}" > "${entries_file}"
    else
        command -v unzip &>/dev/null || { error "unzip is required but not found"; return 1; }
        if [ "${UPDATE_MODE}" = true ]; then
            while IFS= read -r detail; do
                detail="${detail#"${detail%%[![:space:]]*}"}"
                case "${detail}" in
                    l*) error "Update ZIP contains a symbolic link; link entries are not allowed"; return 1 ;;
                esac
            done < <(unzip -Z -l "${TEMP_ARCHIVE}")
        fi
        unzip -Z1 "${TEMP_ARCHIVE}" > "${entries_file}"
    fi
    while IFS= read -r entry || [ -n "${entry}" ]; do
        entry="${entry%/}"
        [ -n "${entry}" ] || continue
        safe_relative_path "${entry}" || { error "Unsafe archive entry: ${entry}"; return 1; }
        first="${entry%%/*}"
        if [ -z "${top}" ]; then
            top="${first}"
        elif [ "${top}" != "${first}" ]; then
            error "Archive contains multiple top-level entries: ${top}, ${first}"
            return 1
        fi
    done < "${entries_file}"
    [ -n "${top}" ] || { error "Archive is empty"; return 1; }
    ARCHIVE_TOP_DIR="${top}"
}

metadata_value() {
    local file="$1" key="$2"
    sed -n "s/.*\"${key}\"[[:space:]]*:[[:space:]]*\"\([^\"]*\)\".*/\1/p" "${file}" \
        | sed -n '1p'
}

validate_staged_distribution() {
    local root="$1"
    local metadata="${root}/.dist-info.json"
    local actual_version actual_variant actual_platform actual_backend actual_classifier expected_classifier
    [ -f "${metadata}" ] || { error "Archive is missing .dist-info.json"; return 1; }
    actual_version=$(metadata_value "${metadata}" version)
    actual_variant=$(metadata_value "${metadata}" variant)
    actual_platform=$(metadata_value "${metadata}" platform)
    actual_backend=$(metadata_value "${metadata}" backendProfile)
    actual_classifier=$(metadata_value "${metadata}" distributionClassifier)
    expected_classifier="${DISTRIBUTION_CLASSIFIER}"
    [ "${actual_version}" = "${VERSION}" ] \
        || { error "Archive version mismatch: expected ${VERSION}, got ${actual_version}"; return 1; }
    [ "${actual_variant}" = "${VARIANT}" ] \
        || { error "Archive variant mismatch: expected ${VARIANT}, got ${actual_variant}"; return 1; }
    if [ "${actual_platform}" != "${PLATFORM}" ]; then
        if ! { { [ "${VARIANT}" = "cli-harness" ] || [ "${VARIANT}" = "contextual-intelligence" ] || [ "${VARIANT}" = "coding-tools" ] || [ "${VARIANT}" = "kourier" ]; } && { [ "${actual_platform}" = "any" ] || [ "${actual_platform}" = "noarch" ]; }; }; then
            error "Archive platform mismatch: expected ${PLATFORM}, got ${actual_platform}"
            return 1
        fi
    fi
    [ "${actual_backend:-none}" = "${BACKEND_PROFILE:-none}" ] \
        || { error "Archive backend mismatch: expected ${BACKEND_PROFILE:-none}, got ${actual_backend:-none}"; return 1; }
    [ "${actual_classifier}" = "${expected_classifier}" ] \
        || { error "Archive classifier mismatch: expected ${expected_classifier}, got ${actual_classifier}"; return 1; }
    verify_manifest "${root}" "${root}/manifest.sha256" false
}

stage_update_archive() {
    local parent stage_dir
    parent=$(dirname "${INSTALL_DIR}")
    mkdir -p "${parent}"
    UPDATE_WORK_DIR=$(mktemp -d "${INSTALL_DIR%/}.update.XXXXXX")
    stage_dir="${UPDATE_WORK_DIR}/stage"
    mkdir -p "${stage_dir}"
    if [ "${ARCHIVE_EXT}" = "tar.gz" ]; then
        tar_extract_gzip "${TEMP_ARCHIVE}" "${stage_dir}"
    else
        unzip -q "${TEMP_ARCHIVE}" -d "${stage_dir}"
    fi
    rm -f -- "${TEMP_ARCHIVE}" 2>/dev/null || true
    STAGED_ROOT="${stage_dir}/${ARCHIVE_TOP_DIR}"
    [ -d "${STAGED_ROOT}" ] || { error "Archive top-level directory is missing"; return 1; }
    validate_staged_distribution "${STAGED_ROOT}"
}

rollback_update_payload() {
    local installed_paths="$1" backed_paths="$2" backup_root="$3" path
    local rollback_ok=true
    if [ -f "${installed_paths}" ]; then
        while IFS= read -r path || [ -n "${path}" ]; do
            [ -n "${path}" ] || continue
            rm -rf -- "${INSTALL_DIR}/${path}" 2>/dev/null || rollback_ok=false
        done < "${installed_paths}"
    fi
    if [ -f "${backed_paths}" ]; then
        while IFS= read -r path || [ -n "${path}" ]; do
            [ -n "${path}" ] || continue
            if [ -e "${backup_root}/${path}" ] || [ -L "${backup_root}/${path}" ]; then
                mkdir -p "$(dirname "${INSTALL_DIR}/${path}")" || rollback_ok=false
                mv -- "${backup_root}/${path}" "${INSTALL_DIR}/${path}" 2>/dev/null \
                    || rollback_ok=false
            elif [ ! -e "${INSTALL_DIR}/${path}" ] && [ ! -L "${INSTALL_DIR}/${path}" ]; then
                rollback_ok=false
            fi
        done < "${backed_paths}"
    fi
    [ "${rollback_ok}" = true ]
}

promote_update_payload() {
    local old_manifest="${INSTALL_DIR}/manifest.sha256"
    local new_manifest="${STAGED_ROOT}/manifest.sha256"
    local old_paths="${UPDATE_WORK_DIR}/old-paths"
    local new_paths="${UPDATE_WORK_DIR}/new-paths"
    local installed_paths="${UPDATE_WORK_DIR}/installed-paths"
    local backed_paths="${UPDATE_WORK_DIR}/backed-paths"
    local backup_root="${UPDATE_WORK_DIR}/backup"
    local new_only_paths="${UPDATE_WORK_DIR}/new-only-paths"
    local path source target backup line is_metadata metadata_pass
    local installed_count=0 fault_after="${KOMPILE_UPDATE_TEST_FAIL_AFTER:-0}"
    : > "${old_paths}" || return 1
    : > "${backed_paths}" || return 1
    : > "${installed_paths}" || return 1
    mkdir -p "${backup_root}" || return 1

    if [ -f "${old_manifest}" ]; then
        collect_manifest_paths "${old_manifest}" "${old_paths}" true || return 1
        if ! verify_manifest "${INSTALL_DIR}" "${old_manifest}" true; then
            if [ "${FORCE}" != true ]; then
                error "Installed managed files have changed; rerun 'kompile update --force' to replace them"
                return 1
            fi
            info "Continuing despite modified managed files (--force)"
        fi
    elif [ "${FORCE}" != true ]; then
        error "The existing install has no manifest; rerun 'kompile update --force' to replace it"
        return 1
    fi
    collect_manifest_paths "${new_manifest}" "${new_paths}" true || return 1
    LC_ALL=C sort -u -o "${old_paths}" "${old_paths}" || return 1
    LC_ALL=C sort -u -o "${new_paths}" "${new_paths}" || return 1
    LC_ALL=C comm -13 "${old_paths}" "${new_paths}" > "${new_only_paths}" || return 1

    # A managed or state-seed path may not escape through a pre-existing
    # symlinked parent in the live installation.
    while IFS= read -r path || [ -n "${path}" ]; do
        [ -n "${path}" ] || continue
        validate_install_target_parent "${path}" || return 1
    done < "${old_paths}"
    while IFS= read -r line || [ -n "${line}" ]; do
        path="${line#*  }"
        [ "${path}" != "${line}" ] || return 1
        validate_install_target_parent "${path}" || return 1
    done < "${new_manifest}"

    # A newly introduced managed path must not silently replace an unrelated user file.
    while IFS= read -r path || [ -n "${path}" ]; do
        [ -n "${path}" ] || continue
        target="${INSTALL_DIR}/${path}"
        if { [ -e "${target}" ] || [ -L "${target}" ]; } \
                && [ "${FORCE}" != true ]; then
            error "New distribution path conflicts with an unmanaged file: ${path} (use --force)"
            return 1
        fi
    done < "${new_only_paths}"

    # Back up old managed files and any forced conflicts on the same filesystem.
    UPDATE_INSTALLED_PATHS="${installed_paths}"
    UPDATE_BACKED_PATHS="${backed_paths}"
    UPDATE_BACKUP_ROOT="${backup_root}"
    UPDATE_MUTATION_STARTED=true
    while IFS= read -r path || [ -n "${path}" ]; do
        [ -n "${path}" ] || continue
        target="${INSTALL_DIR}/${path}"
        backup="${backup_root}/${path}"
        if [ -e "${target}" ] || [ -L "${target}" ]; then
            mkdir -p "${backup%/*}" || return 1
            printf '%s\n' "${path}" >> "${backed_paths}" || return 1
            mv -- "${target}" "${backup}" || return 1
        fi
    done < "${old_paths}"
    while IFS= read -r path || [ -n "${path}" ]; do
        [ -n "${path}" ] || continue
        target="${INSTALL_DIR}/${path}"
        backup="${backup_root}/${path}"
        if { [ -e "${target}" ] || [ -L "${target}" ]; } \
                && [ ! -e "${backup}" ] && [ ! -L "${backup}" ]; then
            mkdir -p "${backup%/*}" || return 1
            printf '%s\n' "${path}" >> "${backed_paths}" || return 1
            mv -- "${target}" "${backup}" || return 1
        fi
    done < "${new_paths}"
    if [ -f "${old_manifest}" ]; then
        printf '%s\n' "manifest.sha256" >> "${backed_paths}" || return 1
        mv -- "${old_manifest}" "${backup_root}/manifest.sha256" || return 1
    fi

    # Move payload files into place. Metadata goes last so readers never observe
    # a new version marker before the corresponding binaries are installed.
    for metadata_pass in false true; do
        while IFS= read -r path || [ -n "${path}" ]; do
            [ -n "${path}" ] || continue
            case "${path}" in
                .version|.variant|.dist-info.json) is_metadata=true ;;
                *) is_metadata=false ;;
            esac
            [ "${is_metadata}" = "${metadata_pass}" ] || continue
            source="${STAGED_ROOT}/${path}"
            target="${INSTALL_DIR}/${path}"
            mkdir -p "${target%/*}" || return 1
            printf '%s\n' "${path}" >> "${installed_paths}" || return 1
            mv -- "${source}" "${target}" || return 1
            installed_count=$((installed_count + 1))
            if [ "${fault_after}" -gt 0 ] 2>/dev/null \
                    && [ "${installed_count}" -ge "${fault_after}" ]; then
                error "Injected update promotion failure after ${installed_count} files"
                return 1
            fi
        done < "${new_paths}"
    done

    # State-owned files are seeds, not distribution payload. Preserve existing
    # state and install a seed only when the destination is absent.
    while IFS= read -r line || [ -n "${line}" ]; do
        path="${line#*  }"
        [ "${path}" != "${line}" ] || return 1
        state_owned_path "${path}" || continue
        source="${STAGED_ROOT}/${path}"
        target="${INSTALL_DIR}/${path}"
        if [ ! -e "${target}" ] && [ ! -L "${target}" ]; then
            mkdir -p "${target%/*}" || return 1
            printf '%s\n' "${path}" >> "${installed_paths}" || return 1
            cp -a -- "${source}" "${target}" || return 1
        fi
    done < "${new_manifest}"

    # The installed manifest deliberately excludes mutable state seeds.
    local installed_manifest="${INSTALL_DIR}/.manifest.sha256.update.$$"
    {
        while IFS= read -r line || [ -n "${line}" ]; do
            path="${line#*  }"
            [ "${path}" != "${line}" ] || return 1
            state_owned_path "${path}" || printf '%s\n' "${line}"
        done < "${new_manifest}"
    } > "${installed_manifest}" || return 1
    printf '%s\n' "manifest.sha256" >> "${installed_paths}" || return 1
    mv -- "${installed_manifest}" "${INSTALL_DIR}/manifest.sha256" || return 1

    # Staged files were already SHA-256 verified before promotion. When STAGED_ROOT
    # and INSTALL_DIR share a filesystem, every mv above is an atomic inode rename,
    # so verify regular-file presence without re-hashing gigabytes of payload.
    if same_filesystem "${STAGED_ROOT}" "${INSTALL_DIR}"; then
        if ! verify_promoted_manifest_presence "${INSTALL_DIR}" "${INSTALL_DIR}/manifest.sha256"; then
            return 1
        fi
    elif ! verify_manifest "${INSTALL_DIR}" "${INSTALL_DIR}/manifest.sha256" false; then
        return 1
    fi
    if [ -e "${INSTALL_DIR}/lib/.boot-inf-extracted" ]; then
        rm -rf -- "${INSTALL_DIR}/lib/.boot-inf-extracted" || return 1
    fi
}

set_update_permissions() {
    local path
    while IFS= read -r path || [ -n "${path}" ]; do
        case "${path}" in
            bin/*|runtime/bin/*)
                [ ! -f "${INSTALL_DIR}/${path}" ] \
                    || chmod +x "${INSTALL_DIR}/${path}" \
                    || { error "Could not make update payload executable: ${path}"; return 1; }
                ;;
        esac
    done < "${UPDATE_WORK_DIR}/new-paths"
}

# ── Main ─────────────────────────────────────────────────────────────────────

echo ""
echo "Kompile Installer"
echo "=================="
echo ""
info "Version:   ${VERSION}"
info "Variant:   ${VARIANT}"
info "Platform:  ${PLATFORM}"
info "Backend:   ${BACKEND_PROFILE:-default}"
info "Install:   ${INSTALL_DIR}"
info "Archive:   ${ARCHIVE_NAME}"
info "URL:       ${DOWNLOAD_URL}"

step "Creating install directory"
if [ "${UPDATE_MODE}" = true ] && [ -L "${INSTALL_DIR}" ]; then
    error "Update install root must not be a symbolic link: ${INSTALL_DIR}"
    exit 1
fi
mkdir -p "${INSTALL_DIR}"
if [ "${UPDATE_MODE}" = true ]; then
    UPDATE_LOCK_DIR="${INSTALL_DIR}/.update.lock"
    if ! mkdir "${UPDATE_LOCK_DIR}" 2>/dev/null; then
        error "Another update is active or recovery is required: ${UPDATE_LOCK_DIR}"
        exit 1
    fi
    UPDATE_LOCK_HELD=true
    printf '%s\n' "$$" > "${UPDATE_LOCK_DIR}/pid"
fi

# Download
step "Downloading ${ARCHIVE_NAME}"
# The workspace sits beside the install directory. A multi-gigabyte archive and
# its extracted tree then stay out of /tmp, which is often RAM, and extraction
# ends in renames instead of a second copy. $TMPDIR is the fallback when that
# location is not writable.
TEMP_DIR="$(mktemp -d "${INSTALL_DIR%/}.install.XXXXXX" 2>/dev/null || mktemp -d)"
TEMP_ARCHIVE="${TEMP_DIR}/${ARCHIVE_NAME}"
RESOLVE_SECONDS=$((SECONDS - RESOLVE_STARTED))
DOWNLOAD_STARTED=${SECONDS}

# Fetch one URL into a file (or '-' for stdout), with the progress output the verbosity asks for.
# Uses HTTP/1.1 + retries (+ byte-range resume when writing to a file) so multi-GB CDN transfers
# survive HTTP/2 stream resets (curl exit 92) and transient network drops.
download_url() {
    local url="$1" dest="$2"
    case "${url}" in
        file://*)
            local src
            src="$(file_url_to_path "${url}")"
            [ -f "${src}" ] || { error "File not found: ${src}"; return 1; }
            if [ "${dest}" = "-" ]; then
                cat "${src}"
            else
                cp -- "${src}" "${dest}"
            fi
            return $?
            ;;
    esac
    if command -v curl &>/dev/null; then
        local -a curl_opts=(-fSL --http1.1 --connect-timeout 30 --speed-limit 1024 --speed-time 60 --retry 5 --retry-delay 2 --retry-all-errors)
        if [ "${dest}" != "-" ]; then
            curl_opts+=(-C -)
        fi
        if [ "${VERBOSE}" = true ]; then
            curl "${curl_opts[@]}" -o "${dest}" "${url}"
        else
            curl -s "${curl_opts[@]}" --progress-bar -o "${dest}" "${url}"
        fi
    elif command -v wget &>/dev/null; then
        local -a wget_opts=(--tries=5 --waitretry=2 --timeout=60)
        if [ "${dest}" != "-" ]; then
            wget_opts+=(--continue)
        fi
        if [ "${VERBOSE}" = true ]; then
            wget "${wget_opts[@]}" -O "${dest}" "${url}"
        else
            wget -q --show-progress "${wget_opts[@]}" -O "${dest}" "${url}"
        fi
    else
        error "Neither curl nor wget found. Install one and retry."
        exit 1
    fi
}

# Quiet fetch used by concurrent part workers so progress bars do not interleave.
download_url_quiet() {
    local url="$1" dest="$2"
    case "${url}" in
        file://*)
            local src
            src="$(file_url_to_path "${url}")"
            [ -f "${src}" ] || { error "File not found: ${src}"; return 1; }
            if [ "${dest}" = "-" ]; then
                cat "${src}"
            else
                cp -- "${src}" "${dest}"
            fi
            return $?
            ;;
    esac
    if command -v curl &>/dev/null; then
        local -a curl_opts=(-fsSL --http1.1 --connect-timeout 30 --speed-limit 1024 --speed-time 60 --retry 5 --retry-delay 2 --retry-all-errors)
        if [ "${dest}" != "-" ]; then
            curl_opts+=(-C -)
        fi
        curl "${curl_opts[@]}" -o "${dest}" "${url}"
    elif command -v wget &>/dev/null; then
        local -a wget_opts=(-q --tries=5 --waitretry=2 --timeout=60)
        if [ "${dest}" != "-" ]; then
            wget_opts+=(--continue)
        fi
        wget "${wget_opts[@]}" -O "${dest}" "${url}"
    else
        error "Neither curl nor wget found. Install one and retry."
        exit 1
    fi
}

HAS_SHA256=false
if command -v sha256sum &>/dev/null || command -v shasum &>/dev/null; then
    HAS_SHA256=true
fi
DOWNLOADED_SHA256=""

# GitHub rejects a release asset of 2 GiB or more, so an archive that large is
# published in pieces: <archive>.parts lists "<sha256>  <archive>.part-NNN" in
# order. Remote pieces download concurrently (bounded by KOMPILE_INSTALL_JOBS),
# each hashed inline as it arrives, and stream in order into TEMP_ARCHIVE while
# computing the full-archive SHA-256 in the same pass so verification needs no
# second multi-gigabyte read from disk.
PARTS_URL="${DOWNLOAD_URL}.parts"
USE_PARTS=false
if [ "${DOWNLOAD_MODE:-}" = "parts" ]; then
    USE_PARTS=true
elif [ "${DOWNLOAD_MODE:-}" = "single" ]; then
    USE_PARTS=false
elif ! url_exists "${DOWNLOAD_URL}" && url_exists "${PARTS_URL}"; then
    USE_PARTS=true
fi

if [ "${USE_PARTS}" = true ]; then
    PARTS_FILE="${TEMP_DIR}/${ARCHIVE_NAME}.parts"
    download_url "${PARTS_URL}" "${PARTS_FILE}"
    PART_SHAS=()
    PART_NAMES=()
    while read -r PART_SHA PART_NAME; do
        [ -n "${PART_SHA}" ] || continue
        PART_NAME="${PART_NAME#\*}"
        if [[ ! "${PART_SHA}" =~ ^[0-9a-f]{64}$ || "${PART_NAME}" != "${ARCHIVE_NAME}.part-"* \
              || ! "${PART_NAME#"${ARCHIVE_NAME}.part-"}" =~ ^[0-9]+$ ]]; then
            error "Invalid entry in ${PARTS_URL}: ${PART_SHA} ${PART_NAME}"
            exit 1
        fi
        PART_SHAS+=("${PART_SHA}")
        PART_NAMES+=("${PART_NAME}")
    done < "${PARTS_FILE}"
    PART_COUNT=${#PART_NAMES[@]}
    if [ "${PART_COUNT}" -eq 0 ]; then
        error "No parts listed in ${PARTS_URL}"
        exit 1
    fi

    if [[ ! "${DOWNLOAD_JOBS}" =~ ^[0-9]+$ ]] || [ "${DOWNLOAD_JOBS}" -lt 1 ]; then
        DOWNLOAD_JOBS=4
    fi
    USE_PARALLEL_PARTS=false
    if [ "${PART_COUNT}" -gt 1 ] && [ "${DOWNLOAD_JOBS}" -gt 1 ]; then
        case "${DOWNLOAD_URL}" in
            http://*|https://*) USE_PARALLEL_PARTS=true ;;
            *) [ "${KOMPILE_INSTALL_PARALLEL:-0}" = "1" ] && USE_PARALLEL_PARTS=true ;;
        esac
    fi

    PART_BASE_URL="${DOWNLOAD_URL%/*}"
    ARCHIVE_SHA_FILE="${TEMP_DIR}/${ARCHIVE_NAME}.actual.sha256"

    if [ "${USE_PARALLEL_PARTS}" = true ]; then
        CONCURRENCY="${DOWNLOAD_JOBS}"
        if [ "${CONCURRENCY}" -gt "${PART_COUNT}" ]; then
            CONCURRENCY="${PART_COUNT}"
        fi
        info "Downloading ${PART_COUNT} parts in parallel (${CONCURRENCY} concurrent streams)"

        stream_parallel_parts() {
            local -a worker_pids=()
            local next_idx=0 idx p_name p_url p_file p_sha_file p_err p_actual pid
            cleanup_part_workers() {
                local wpid
                for wpid in "${worker_pids[@]:-}"; do
                    [ -n "${wpid}" ] && kill "${wpid}" 2>/dev/null || true
                done
            }
            trap cleanup_part_workers INT TERM
            launch_part_worker() {
                local i="$1"
                local name="${PART_NAMES[$i]}"
                local url="${PART_BASE_URL}/${name}"
                local file="${TEMP_DIR}/${name}"
                local sha_f="${TEMP_DIR}/${name}.sha256"
                local err_f="${TEMP_DIR}/${name}.err"
                info "Downloading ${name}" >&4
                if [ "${HAS_SHA256}" = true ]; then
                    ( set -o pipefail; download_url_quiet "${url}" - 2>"${err_f}" | tee "${file}" | sha256_stream > "${sha_f}" ) </dev/null >/dev/null &
                else
                    download_url_quiet "${url}" "${file}" 2>"${err_f}" </dev/null >/dev/null &
                fi
                worker_pids[$i]=$!
            }
            while [ "${next_idx}" -lt "${CONCURRENCY}" ]; do
                launch_part_worker "${next_idx}"
                next_idx=$((next_idx + 1))
            done
            idx=0
            while [ "${idx}" -lt "${PART_COUNT}" ]; do
                p_name="${PART_NAMES[$idx]}"
                p_file="${TEMP_DIR}/${p_name}"
                p_sha_file="${TEMP_DIR}/${p_name}.sha256"
                p_err="${TEMP_DIR}/${p_name}.err"
                pid="${worker_pids[$idx]}"
                if ! wait "${pid}"; then
                    worker_pids[$idx]=""
                    [ -s "${p_err}" ] && cat "${p_err}" >&2 || true
                    error "Failed to download ${p_name}"
                    cleanup_part_workers
                    return 1
                fi
                worker_pids[$idx]=""
                if [ "${HAS_SHA256}" = true ]; then
                    p_actual="$(cat "${p_sha_file}" 2>/dev/null || true)"
                    if [ "${p_actual}" != "${PART_SHAS[$idx]}" ]; then
                        error "Checksum mismatch for ${p_name}! Expected ${PART_SHAS[$idx]}, got ${p_actual}"
                        cleanup_part_workers
                        return 1
                    fi
                fi
                if [ "${next_idx}" -lt "${PART_COUNT}" ]; then
                    launch_part_worker "${next_idx}"
                    next_idx=$((next_idx + 1))
                fi
                cat "${p_file}"
                rm -f -- "${p_file}" "${p_sha_file}" "${p_err}"
                idx=$((idx + 1))
            done
        }

        exec 4>&1
        if [ "${HAS_SHA256}" = true ]; then
            stream_parallel_parts | tee "${TEMP_ARCHIVE}" | sha256_stream > "${ARCHIVE_SHA_FILE}"
            DOWNLOADED_SHA256="$(cat "${ARCHIVE_SHA_FILE}")"
            rm -f -- "${ARCHIVE_SHA_FILE}"
        else
            stream_parallel_parts > "${TEMP_ARCHIVE}"
        fi
        exec 4>&-
    elif [ "${PART_COUNT}" -eq 1 ]; then
        PART_NAME="${PART_NAMES[0]}"
        PART_SHA="${PART_SHAS[0]}"
        PART_URL="${PART_BASE_URL}/${PART_NAME}"
        info "Downloading ${PART_NAME}"
        if [ "${HAS_SHA256}" = true ]; then
            download_url "${PART_URL}" - | tee "${TEMP_ARCHIVE}" | sha256_stream > "${ARCHIVE_SHA_FILE}"
            PART_ACTUAL="$(cat "${ARCHIVE_SHA_FILE}")"
            rm -f -- "${ARCHIVE_SHA_FILE}"
            if [ "${PART_ACTUAL}" != "${PART_SHA}" ]; then
                error "Checksum mismatch for ${PART_NAME}! Expected ${PART_SHA}, got ${PART_ACTUAL}"
                exit 1
            fi
            DOWNLOADED_SHA256="${PART_ACTUAL}"
        else
            download_url "${PART_URL}" "${TEMP_ARCHIVE}"
        fi
    else
        stream_sequential_parts() {
            local idx=0 p_name p_sha p_url p_src p_file p_actual
            while [ "${idx}" -lt "${PART_COUNT}" ]; do
                p_name="${PART_NAMES[$idx]}"
                p_sha="${PART_SHAS[$idx]}"
                p_url="${PART_BASE_URL}/${p_name}"
                info "Downloading ${p_name}" >&4
                case "${p_url}" in
                    file://*)
                        p_src="$(file_url_to_path "${p_url}")"
                        if [ ! -f "${p_src}" ]; then
                            error "Missing part file: ${p_src}"
                            return 1
                        fi
                        if [ "${HAS_SHA256}" = true ]; then
                            p_actual="$(sha256_file "${p_src}")"
                            if [ "${p_actual}" != "${p_sha}" ]; then
                                error "Checksum mismatch for ${p_name}! Expected ${p_sha}, got ${p_actual}"
                                return 1
                            fi
                        fi
                        cat "${p_src}"
                        ;;
                    *)
                        p_file="${TEMP_DIR}/${p_name}"
                        if [ "${HAS_SHA256}" = true ]; then
                            p_actual="$(download_url "${p_url}" - | tee "${p_file}" | sha256_stream)"
                            if [ "${p_actual}" != "${p_sha}" ]; then
                                error "Checksum mismatch for ${p_name}! Expected ${p_sha}, got ${p_actual}"
                                return 1
                            fi
                        else
                            download_url "${p_url}" "${p_file}"
                        fi
                        cat "${p_file}"
                        rm -f -- "${p_file}"
                        ;;
                esac
                idx=$((idx + 1))
            done
        }

        exec 4>&1
        if [ "${HAS_SHA256}" = true ]; then
            stream_sequential_parts | tee "${TEMP_ARCHIVE}" | sha256_stream > "${ARCHIVE_SHA_FILE}"
            DOWNLOADED_SHA256="$(cat "${ARCHIVE_SHA_FILE}")"
            rm -f -- "${ARCHIVE_SHA_FILE}"
        else
            stream_sequential_parts > "${TEMP_ARCHIVE}"
        fi
        exec 4>&-
    fi
else
    if [ "${HAS_SHA256}" = true ]; then
        ARCHIVE_SHA_FILE="${TEMP_DIR}/${ARCHIVE_NAME}.actual.sha256"
        download_url "${DOWNLOAD_URL}" - | tee "${TEMP_ARCHIVE}" | sha256_stream > "${ARCHIVE_SHA_FILE}"
        DOWNLOADED_SHA256="$(cat "${ARCHIVE_SHA_FILE}")"
        rm -f -- "${ARCHIVE_SHA_FILE}"
    else
        download_url "${DOWNLOAD_URL}" "${TEMP_ARCHIVE}"
    fi
fi

info "Downloaded $(du -h "${TEMP_ARCHIVE}" | cut -f1) to ${TEMP_ARCHIVE}"
DOWNLOAD_SECONDS=$((SECONDS - DOWNLOAD_STARTED))
VERIFY_STARTED=${SECONDS}

# Download checksum. Updates fail closed when the sidecar or a SHA-256 tool is
# unavailable; the legacy fresh-install path retains its optional-sidecar behavior.
CHECKSUM_FILE="${TEMP_DIR}/${ARCHIVE_NAME}.sha256"
if command -v curl &>/dev/null; then
    curl -fsSL -o "${CHECKSUM_FILE}" "${CHECKSUM_URL}" 2>/dev/null || true
elif command -v wget &>/dev/null; then
    wget -q -O "${CHECKSUM_FILE}" "${CHECKSUM_URL}" 2>/dev/null || true
fi

if [ ! -s "${CHECKSUM_FILE}" ] && [ "${UPDATE_MODE}" = true ]; then
    error "A checksum is required for updates but was not found: ${CHECKSUM_URL}"
    exit 1
fi

if [ -s "${CHECKSUM_FILE}" ]; then
    step "Verifying checksum"
    EXPECTED=$(awk 'NR == 1 { print $1 }' "${CHECKSUM_FILE}")
    [[ "${EXPECTED}" =~ ^[0-9A-Fa-f]{64}$ ]] \
        || { error "Invalid checksum sidecar: ${CHECKSUM_URL}"; exit 1; }
    EXPECTED=$(printf '%s' "${EXPECTED}" | tr '[:upper:]' '[:lower:]')
    if [[ "${DOWNLOADED_SHA256}" =~ ^[0-9a-f]{64}$ ]]; then
        ACTUAL="${DOWNLOADED_SHA256}"
        if [ "${EXPECTED}" != "${ACTUAL}" ]; then
            error "Checksum mismatch! Expected ${EXPECTED}, got ${ACTUAL}"
            exit 1
        fi
        info "Checksum OK"
    elif ACTUAL=$(sha256_file "${TEMP_ARCHIVE}"); then
        if [ "${EXPECTED}" != "${ACTUAL}" ]; then
            error "Checksum mismatch! Expected ${EXPECTED}, got ${ACTUAL}"
            exit 1
        fi
        info "Checksum OK"
    elif [ "${UPDATE_MODE}" = true ]; then
        error "No sha256sum or shasum found; updates require checksum verification"
        exit 1
    else
        info "No sha256sum or shasum found, skipping checksum verification"
    fi
fi

step "Validating archive paths"
validate_archive_entries

if [ "${UPDATE_MODE}" = true ]; then
    step "Staging and validating update payload"
    stage_update_archive
    step "Promoting update payload"
    if ! promote_update_payload; then
        error "Update promotion failed; rollback will run before exit"
        exit 1
    fi
    set_update_permissions
    UPDATE_COMMITTED=true
    step "Update complete!"
    info "Updated ${DISTRIBUTION_CLASSIFIER} to ${VERSION} in ${INSTALL_DIR}"
    exit 0
else
    # Clean files owned by the previous distribution before every extraction.
    # This keeps fresh/reinstall behavior compatible while preserving unrelated utilities.
    OLD_VERSION=""
    PRESERVED_MCP_CONFIG=""
    if [ -f "${INSTALL_DIR}/.version" ]; then
        OLD_VERSION=$(cat "${INSTALL_DIR}/.version" 2>/dev/null || true)
    fi
    if [ -f "${INSTALL_DIR}/data/mcp-config.json" ]; then
        PRESERVED_MCP_CONFIG="${TEMP_DIR}/preserved-mcp-config.json"
        cp -p "${INSTALL_DIR}/data/mcp-config.json" "${PRESERVED_MCP_CONFIG}"
    fi

    PRESERVED_DIST_INFO=""
    PRESERVED_MANIFEST=""
    PRESERVED_VERSION=""
    PRESERVED_VARIANT=""
    case "${VARIANT}" in
        local-runtime|contextual-intelligence|coding-tools|kourier|crawl-manager|model-staging|pipeline-serving)
            IS_COMPANION_OVERLAY=true ;;
        *)
            IS_COMPANION_OVERLAY=false ;;
    esac
    if [ "${IS_COMPANION_OVERLAY}" = true ]; then
        step "Overlaying ${VARIANT} companion into ${INSTALL_DIR} (preserving base CLI install)"
        if [ -f "${INSTALL_DIR}/.dist-info.json" ]; then
            PRESERVED_DIST_INFO="${TEMP_DIR}/base-dist-info.json"
            cp -p "${INSTALL_DIR}/.dist-info.json" "${PRESERVED_DIST_INFO}"
        fi
        if [ -f "${INSTALL_DIR}/manifest.sha256" ]; then
            PRESERVED_MANIFEST="${TEMP_DIR}/base-manifest.sha256"
            cp -p "${INSTALL_DIR}/manifest.sha256" "${PRESERVED_MANIFEST}"
        fi
        if [ -f "${INSTALL_DIR}/.version" ]; then
            PRESERVED_VERSION="${TEMP_DIR}/base-version"
            cp -p "${INSTALL_DIR}/.version" "${PRESERVED_VERSION}"
        fi
        if [ -f "${INSTALL_DIR}/.variant" ]; then
            PRESERVED_VARIANT="${TEMP_DIR}/base-variant"
            cp -p "${INSTALL_DIR}/.variant" "${PRESERVED_VARIANT}"
        fi
    elif [ -f "${INSTALL_DIR}/manifest.sha256" ]; then
        step "Cleaning previous distribution payload"
        while IFS= read -r manifest_line; do
            managed_path="${manifest_line#*  }"
            safe_relative_path "${managed_path}" || continue
            state_owned_path "${managed_path}" && continue
            rm -f -- "${INSTALL_DIR}/${managed_path}" 2>/dev/null || true
        done < "${INSTALL_DIR}/manifest.sha256"
    elif [ -n "${OLD_VERSION}" ] && [ "${OLD_VERSION}" != "${VERSION}" ]; then
        step "Upgrading from ${OLD_VERSION} to ${VERSION}"
        info "Cleaning stale binaries from previous version..."
        rm -rf "${INSTALL_DIR}/bin" "${INSTALL_DIR}/lib" "${INSTALL_DIR}/conf"
    fi

    step "Extracting to ${INSTALL_DIR}"
    VERIFY_SECONDS=$((SECONDS - VERIFY_STARTED))
    EXTRACT_STARTED=${SECONDS}
    if [ "${ARCHIVE_EXT}" = "tar.gz" ]; then
        tar_extract_gzip "${TEMP_ARCHIVE}" "${INSTALL_DIR}" --strip-components=1
        rm -f -- "${TEMP_ARCHIVE}" 2>/dev/null || true
    else
        UNZIP_TEMP="${TEMP_DIR}/unzip"
        mkdir -p "${UNZIP_TEMP}"
        unzip -o -q "${TEMP_ARCHIVE}" -d "${UNZIP_TEMP}"
        rm -f -- "${TEMP_ARCHIVE}" 2>/dev/null || true
        merge_tree "${UNZIP_TEMP}/${ARCHIVE_TOP_DIR}" "${INSTALL_DIR}"
    fi
    EXTRACT_SECONDS=$((SECONDS - EXTRACT_STARTED))
    if [ -n "${PRESERVED_MCP_CONFIG}" ]; then
        mkdir -p "${INSTALL_DIR}/data"
        cp -p "${PRESERVED_MCP_CONFIG}" "${INSTALL_DIR}/data/mcp-config.json"
    fi
    if [ -n "${PRESERVED_DIST_INFO}" ]; then
        OVERLAY_DIST_INFO="${INSTALL_DIR}/.${VARIANT}-dist-info.json"
        if [ -f "${INSTALL_DIR}/.dist-info.json" ]; then
            cp -p "${INSTALL_DIR}/.dist-info.json" "${OVERLAY_DIST_INFO}"
        fi
        cp -p "${PRESERVED_DIST_INFO}" "${INSTALL_DIR}/.dist-info.json"
        if [ -n "${PRESERVED_VERSION}" ]; then
            cp -p "${PRESERVED_VERSION}" "${INSTALL_DIR}/.version"
        fi
        if [ -n "${PRESERVED_VARIANT}" ]; then
            cp -p "${PRESERVED_VARIANT}" "${INSTALL_DIR}/.variant"
        fi
        if command -v python3 >/dev/null 2>&1 && [ -f "${OVERLAY_DIST_INFO}" ]; then
            python3 - "${INSTALL_DIR}/.dist-info.json" "${OVERLAY_DIST_INFO}" "${VARIANT}" <<'PY' 2>/dev/null || true
import json, sys
from pathlib import Path
base_p, ov_p, overlay_variant = Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3]
base = json.loads(base_p.read_text(encoding="utf-8"))
ov = json.loads(ov_p.read_text(encoding="utf-8"))
comps = base.setdefault("components", {})
for key, val in ov.get("components", {}).items():
    if isinstance(val, dict) and val.get("present"):
        comps[key] = val
if overlay_variant == "local-runtime" and ov.get("backendProfile") and ov.get("backendProfile") != "none":
    base["localRuntimeBackendProfile"] = ov["backendProfile"]
base_p.write_text(json.dumps(base, indent=2) + "\n", encoding="utf-8")
PY
        fi
    fi
    if [ -n "${PRESERVED_MANIFEST}" ]; then
        # Keep the overlay manifest separate from the base distribution manifest so
        # 'kompile update' verifies base integrity and never deletes overlaid companion JARs.
        if [ -f "${INSTALL_DIR}/manifest.sha256" ]; then
            cp -p "${INSTALL_DIR}/manifest.sha256" "${INSTALL_DIR}/.${VARIANT}-manifest.sha256"
        fi
        cp -p "${PRESERVED_MANIFEST}" "${INSTALL_DIR}/manifest.sha256"
        if [ -f "${INSTALL_DIR}/.dist-info.json" ] && DIST_INFO_SHA=$(sha256_file "${INSTALL_DIR}/.dist-info.json"); then
            UPDATED_MANIFEST="${TEMP_DIR}/updated-base-manifest.sha256"
            awk -v digest="${DIST_INFO_SHA}" '
                {
                    p = substr($0, index($0, "  ") + 2)
                    if (p == ".dist-info.json") {
                        print digest "  .dist-info.json"
                    } else {
                        print $0
                    }
                }
            ' "${INSTALL_DIR}/manifest.sha256" > "${UPDATED_MANIFEST}"
            mv -- "${UPDATED_MANIFEST}" "${INSTALL_DIR}/manifest.sha256"
        fi
    fi
    if [ -f "${INSTALL_DIR}/manifest.sha256" ]; then
        FILTERED_MANIFEST="${TEMP_DIR}/installed-manifest.sha256"
        {
            while IFS= read -r manifest_line || [ -n "${manifest_line}" ]; do
                managed_path="${manifest_line#*  }"
                [ "${managed_path}" != "${manifest_line}" ] || continue
                state_owned_path "${managed_path}" || printf '%s\n' "${manifest_line}"
            done < "${INSTALL_DIR}/manifest.sha256"
        } > "${FILTERED_MANIFEST}"
        mv -- "${FILTERED_MANIFEST}" "${INSTALL_DIR}/manifest.sha256"
    fi
fi

# Known files from pre-manifest layouts. New canonical artifacts have unversioned
# names, so these legacy aliases must not linger and confuse manual tooling.
rm -f -- "${INSTALL_DIR}/bin/kompile-app-main.jar"
rm -f -- "${INSTALL_DIR}/lib/kompile-sdk-serving-"*-shaded.jar

# Set executable permissions on binaries
if [ -d "${INSTALL_DIR}/bin" ]; then
    chmod +x "${INSTALL_DIR}/bin/"* 2>/dev/null || true
fi

# Make bundled Java runtime executable and report its version.
if [ -f "${INSTALL_DIR}/runtime/bin/java" ]; then
    chmod +x "${INSTALL_DIR}/runtime/bin/java"
    # Also mark the rest of the runtime bin/ executables.
    chmod +x "${INSTALL_DIR}/runtime/bin/"* 2>/dev/null || true
    BUNDLED_JAVA_VERSION=$("${INSTALL_DIR}/runtime/bin/java" -version 2>&1 | head -1 || true)
    echo "  Bundled Java runtime: ${BUNDLED_JAVA_VERSION}"
fi

# Create standard directory structure
step "Initializing kompile home directory"
for dir in config data/input_documents/uploads data/shared_files data/prompt-templates \
           data/models/.staging data/logs data/tool-definitions data/folders \
           data/mcp-servers data/mcp-bridges data/pids anserini/indexes components; do
    mkdir -p "${INSTALL_DIR}/${dir}"
done

# Write version marker (do not clobber base distribution .version during a local-runtime overlay)
if [ -z "${PRESERVED_DIST_INFO:-}" ]; then
    echo "${VERSION}" > "${INSTALL_DIR}/.version"
fi

# ── PATH setup ───────────────────────────────────────────────────────────────

step "Installation complete!"
echo ""
info "Installed to: ${INSTALL_DIR}"
info "Time:         download ${DOWNLOAD_SECONDS}s, verify ${VERIFY_SECONDS}s, extract ${EXTRACT_SECONDS}s (resolve ${RESOLVE_SECONDS}s)"
if [ -d "${INSTALL_DIR}/bin" ]; then
    info "Binaries:     ${INSTALL_DIR}/bin/"
    ls "${INSTALL_DIR}/bin/" 2>/dev/null | while read -r f; do
        info "  - ${f}"
    done
fi
if [ -d "${INSTALL_DIR}/lib" ]; then
    APP_JAR_COUNT=0
    for f in "${INSTALL_DIR}/lib/"*.jar; do
        [ -f "${f}" ] || continue
        if [ "${APP_JAR_COUNT}" -eq 0 ]; then
            info "App JARs:     ${INSTALL_DIR}/lib/"
        fi
        info "  - $(basename "${f}")"
        APP_JAR_COUNT=$((APP_JAR_COUNT + 1))
    done
    if [ "${APP_JAR_COUNT}" -eq 0 ] && [ -f "${INSTALL_DIR}/lib/shared-runtime-manifest.txt" ]; then
        info "Native libs:  ${INSTALL_DIR}/lib/ (manifest validated)"
    fi
fi

echo ""

# Check if bin is on PATH
BIN_DIR="${INSTALL_DIR}/bin"

SHELL_NAME="$(basename "${SHELL:-/bin/bash}")"
XDG_CFG="${XDG_CONFIG_HOME:-${HOME}/.config}"
case "${SHELL_NAME}" in
    zsh)
        PROFILE_FILE="${ZDOTDIR:-${HOME}}/.zshrc"
        PATH_LINE="export PATH=\"${BIN_DIR}:\$PATH\""
        ;;
    fish)
        PROFILE_FILE="${XDG_CFG}/fish/config.fish"
        PATH_LINE="fish_add_path \"${BIN_DIR}\""
        ;;
    bash)
        if [ -f "${HOME}/.bashrc" ]; then
            PROFILE_FILE="${HOME}/.bashrc"
        elif [ -f "${HOME}/.bash_profile" ]; then
            PROFILE_FILE="${HOME}/.bash_profile"
        elif [ -f "${HOME}/.profile" ]; then
            PROFILE_FILE="${HOME}/.profile"
        else
            PROFILE_FILE="${HOME}/.bashrc"
        fi
        PATH_LINE="export PATH=\"${BIN_DIR}:\$PATH\""
        ;;
    sh|ash)
        PROFILE_FILE="${HOME}/.profile"
        PATH_LINE="export PATH=\"${BIN_DIR}:\$PATH\""
        ;;
    *)
        PROFILE_FILE="${HOME}/.bashrc"
        PATH_LINE="export PATH=\"${BIN_DIR}:\$PATH\""
        ;;
esac

if [ -n "${GITHUB_ACTIONS:-}" ] && [ "${GITHUB_ACTIONS}" = "true" ] && [ -n "${GITHUB_PATH:-}" ]; then
    printf '%s\n' "${BIN_DIR}" >> "${GITHUB_PATH}"
    info "Added ${BIN_DIR} to \$GITHUB_PATH"
fi

if [[ ":${PATH}:" != *":${BIN_DIR}:"* ]]; then
    if [ "${MODIFY_PATH}" = "1" ]; then
        mkdir -p "$(dirname "${PROFILE_FILE}")" 2>/dev/null || true
        if ! grep -qF "${BIN_DIR}" "${PROFILE_FILE}" 2>/dev/null; then
            {
                echo ""
                echo "# Added by kompile installer"
                echo "${PATH_LINE}"
            } >> "${PROFILE_FILE}"
            info "Added ${BIN_DIR} to PATH in ${PROFILE_FILE}"
        else
            info "PATH already present in ${PROFILE_FILE} — not duplicated"
        fi
        echo ""
        echo "To use kompile in this shell right now, run:"
        if [ "${SHELL_NAME}" = "fish" ]; then
            echo "  ${PATH_LINE}"
        else
            echo "  export PATH=\"${BIN_DIR}:\$PATH\""
        fi
        echo "Or open a new terminal."
        echo ""
    else
        echo "Add kompile to your PATH by adding this to ${PROFILE_FILE}:"
        echo ""
        echo "  echo '${PATH_LINE}' >> ${PROFILE_FILE}"
        echo ""
        echo "Then reload your shell:"
        echo "  source ${PROFILE_FILE}"
        echo ""
    fi
fi

# Persist explicitly selected release channel on fresh installs so 'kompile update'
# and startup update checks stay on the chosen channel.
if [ "${UPDATE_MODE}" != true ] && [ "${IS_COMPANION_OVERLAY:-false}" != true ] && [ "${CHANNEL_EXPLICIT}" = true ]; then
    UPDATE_CONFIG_FILE="${HOME}/.kompile/config/update.json"
    mkdir -p "$(dirname "${UPDATE_CONFIG_FILE}")" 2>/dev/null || true
    if command -v python3 >/dev/null 2>&1 && [ -f "${UPDATE_CONFIG_FILE}" ]; then
        python3 - "${UPDATE_CONFIG_FILE}" "${CHANNEL}" <<'PY' 2>/dev/null || true
import json, sys
path, channel = sys.argv[1], sys.argv[2]
try:
    with open(path, "r", encoding="utf-8") as f:
        data = json.load(f)
    if not isinstance(data, dict):
        data = {}
except Exception:
    data = {}
data["channel"] = channel
data.setdefault("checkOnStartup", True)
data.setdefault("checkIntervalHours", 24)
with open(path, "w", encoding="utf-8") as f:
    json.dump(data, f, indent=2)
    f.write("\n")
PY
    else
        cat > "${UPDATE_CONFIG_FILE}" <<EOF
{
  "channel": "${CHANNEL}",
  "checkOnStartup": true,
  "checkIntervalHours": 24
}
EOF
    fi
fi

echo "Get started:"
echo "  kompile chat                          # start an AI chat"
if [ "${VARIANT}" != "local" ] && [ "${VARIANT}" != "cli-only" ]; then
    echo "  kompile web                           # launch the web UI"
fi
echo "  kompile update --check                # check for updates"
echo "  kompile update channel                # show or switch release channel"
echo "  kompile doctor                        # run environment diagnostics"
echo "  kompile --help                        # see all commands"
echo ""
if [ "${VARIANT}" = "cli-only" ]; then
    if [ -n "${BACKEND_PROFILE}" ]; then
        echo "Note: installed the backend-qualified cli-only variant. It includes JAR-based"
        echo "model and pipeline workers for ${BACKEND_PROFILE}, but no web/application server."
        echo "A compatible Java runtime and system accelerator drivers are required."
    else
        echo "Note: installed the plain cli-only variant. Folder-local model execution requires"
        echo "a backend-qualified cli-only archive, or the local/full distribution."
    fi
    echo ""
elif [ "${VARIANT}" = "cli-harness" ]; then
    echo "Note: installed the slim backend-agnostic cli-harness variant (CLI + chat webapp,"
    echo "no local ML/GPU runtime). To add local models, dense embeddings, and graph reasoning"
    echo "on demand, run: kompile install local-runtime"
    echo ""
elif [ "${VARIANT}" = "local-runtime" ]; then
    echo "Note: installed the local-runtime companion (lib/kompile-local-runtime.jar)."
    echo "bin/kompile detects it automatically on the next invocation."
    echo ""
elif [ "${VARIANT}" = "contextual-intelligence" ]; then
    echo "Note: installed the Contextual Intelligence app (lib/kompile-contextual-intelligence.jar)."
    echo "Launch with: kompile web --app contextual-intelligence  (or bin/kompile-contextual-intelligence)"
    echo "For local ND4J graph/reasoning compute, ensure local-runtime is installed: kompile install local-runtime"
    echo ""
elif [ "${VARIANT}" = "coding-tools" ]; then
    echo "Note: installed the Coding Tools app (lib/kompile-coding-tools.jar)."
    echo "Launch with: kompile web --app coding-tools  (or bin/kompile-coding-tools, default port 8084)"
    echo ""
elif [ "${VARIANT}" = "kourier" ]; then
    echo "Note: installed the Kourier app (lib/kompile-kourier.jar)."
    echo "Launch with: kompile web --app kourier  (or bin/kompile-kourier, default port 8085)"
    echo ""
elif [ "${VARIANT}" = "crawl-manager" ]; then
    echo "Note: installed the Crawl Manager app (lib/kompile-crawl-manager.jar)."
    echo "Launch with: kompile web --app crawl-manager  (or bin/kompile-crawl-manager)"
    echo ""
elif [ "${VARIANT}" = "model-staging" ]; then
    echo "Note: installed the Model Staging service (lib/kompile-model-staging.jar)."
    echo "Launch with: bin/kompile-model-staging  (default port 8090)"
    echo ""
elif [ "${VARIANT}" = "pipeline-serving" ]; then
    echo "Note: installed the Pipeline Serving worker (lib/kompile-pipeline-serving.jar)."
    echo "New pipeline requests automatically pick up this worker."
    echo ""
elif [ "${VARIANT}" = "local" ]; then
    echo "Note: installed the native local-execution variant. It includes project-local"
    echo "model and pipeline workers, but intentionally excludes the web/application server."
    echo ""
fi

# ── Post-install diagnostics (opt-in via --doctor / KOMPILE_RUN_DOCTOR=1) ─────
KOMPILE_BIN="${INSTALL_DIR}/bin/kompile"
if [ "${RUN_DOCTOR}" = "1" ] && [ -x "${KOMPILE_BIN}" ]; then
    echo ""
    echo "── Running post-install diagnostics ──────────────────────────────────"
    KOMPILE_INSTALL_DIR="${INSTALL_DIR}" "${KOMPILE_BIN}" doctor --no-color || true
fi
