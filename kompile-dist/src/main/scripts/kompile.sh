#!/usr/bin/env bash
#
# Launch the Kompile CLI uber JAR in JVM mode. Prefer an explicitly configured
# or system Java runtime; retain the bundled runtime only for self-contained
# installations without a usable JVM.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}" 2>/dev/null || echo "${BASH_SOURCE[0]}")")" && pwd)"
DIST_HOME="$(cd "${SCRIPT_DIR}/.." && pwd)"

# Full distributions carry the main CLI uber JAR; remote-only distributions
# (cli-remote variant) carry the model-free request CLI instead. bin/kompile
# stays the canonical entry point in both and dispatches to whichever shipped.
CLI_JAR="${DIST_HOME}/lib/kompile-cli.jar"
if [ ! -f "${CLI_JAR}" ]; then
    REMOTE_JAR="${DIST_HOME}/lib/kompile-remote.jar"
    if [ -f "${REMOTE_JAR}" ]; then
        CLI_JAR="${REMOTE_JAR}"
    else
        echo "error: Kompile CLI uber JAR not found: ${DIST_HOME}/lib/kompile-cli.jar" >&2
        exit 1
    fi
fi

# Delegated JVM CLI components use this root to find sibling JARs in lib/.
export KOMPILE_INSTALL_DIR="${KOMPILE_INSTALL_DIR:-${DIST_HOME}}"
export KOMPILE_DIST_HOME="${KOMPILE_DIST_HOME:-${DIST_HOME}}"
export LD_LIBRARY_PATH="${DIST_HOME}/bin:${DIST_HOME}/lib${LD_LIBRARY_PATH:+:${LD_LIBRARY_PATH}}"
export DYLD_LIBRARY_PATH="${DIST_HOME}/bin:${DIST_HOME}/lib${DYLD_LIBRARY_PATH:+:${DYLD_LIBRARY_PATH}}"

if [ -x "${KOMPILE_JAVA:-}" ]; then
    JAVA_BIN="${KOMPILE_JAVA}"
elif [ -n "${JAVA_HOME:-}" ] && [ -x "${JAVA_HOME}/bin/java" ]; then
    JAVA_BIN="${JAVA_HOME}/bin/java"
elif command -v java >/dev/null 2>&1; then
    JAVA_BIN="$(command -v java)"
elif [ -x "${DIST_HOME}/runtime/bin/java" ]; then
    JAVA_BIN="${DIST_HOME}/runtime/bin/java"
else
    echo "error: no Java runtime found. Install Java 17+, set JAVA_HOME, or rebuild the dist" >&2
    exit 1
fi

# Child JVM launchers inherit this selection (for example, the local chat server
# started while resuming a standard conversation). Prefer a working system JVM and
# retain the bundled runtime only as the final fallback for self-contained installs.
export KOMPILE_JAVA="${KOMPILE_JAVA:-${JAVA_BIN}}"

# CLI sessions are frequently left idle in parallel. Avoid the machine-sized
# initial heap and let G1 return temporary graph/tool allocations when idle.
# Cap the heap at min(8 GiB, 25% of RAM) so parallel sessions cannot each grow
# toward a quarter of the machine. KOMPILE_CLI_MAX_HEAP overrides the cap
# ("off" keeps the JVM's ergonomic maximum).
# The same defaults apply to direct JVM CLI children in CliProcessLauncher.
default_max_heap() {
    local total_mb=0
    if [ -r /proc/meminfo ]; then
        total_mb=$(awk '/^MemTotal:/ {print int($2 / 1024); exit}' /proc/meminfo)
    elif command -v sysctl >/dev/null 2>&1; then
        total_mb=$(( $(sysctl -n hw.memsize 2>/dev/null || echo 0) / 1048576 ))
    fi
    if [ "${total_mb:-0}" -gt 0 ]; then
        local quarter_mb=$(( total_mb / 4 ))
        if [ "$quarter_mb" -lt 8192 ]; then echo "${quarter_mb}m"; else echo "8192m"; fi
    fi
}
JAVA_MEMORY_ARGS=("-Xms${KOMPILE_CLI_INITIAL_HEAP:-64m}"
    "-XX:G1PeriodicGCInterval=${KOMPILE_CLI_IDLE_GC_MS:-60000}")
MAX_HEAP="${KOMPILE_CLI_MAX_HEAP:-$(default_max_heap)}"
if [ -n "$MAX_HEAP" ] && [ "$MAX_HEAP" != "off" ]; then
    JAVA_MEMORY_ARGS+=("-Xmx${MAX_HEAP}")
fi

# A transcript-scoped MCP child must leave its HotSpot fatal-error report beside the
# rest of that transcript's diagnostics. Resolve the ID from the explicit MCP argument
# first (the normal injected-chat path), with the environment as a compatibility fallback.
TRANSCRIPT_ID="${KOMPILE_TRANSCRIPT_UUID:-}"
CLI_ARGS=("$@")
for ((i = 0; i < ${#CLI_ARGS[@]}; i++)); do
    if [ "${CLI_ARGS[$i]}" = "--transcript-id" ] && [ $((i + 1)) -lt ${#CLI_ARGS[@]} ]; then
        TRANSCRIPT_ID="${CLI_ARGS[$((i + 1))]}"
        break
    fi
    if [[ "${CLI_ARGS[$i]}" == --transcript-id=* ]]; then
        TRANSCRIPT_ID="${CLI_ARGS[$i]#--transcript-id=}"
        break
    fi
done

if [ -z "${TRANSCRIPT_ID}" ] && [ "${CLI_ARGS[0]:-}" = "mcp-stdio" ]; then
    if command -v uuidgen >/dev/null 2>&1; then
        TRANSCRIPT_ID="$(uuidgen | tr '[:upper:]' '[:lower:]')"
    elif [ -r /proc/sys/kernel/random/uuid ]; then
        IFS= read -r TRANSCRIPT_ID < /proc/sys/kernel/random/uuid
    else
        printf -v TRANSCRIPT_ID '%08x-%04x-4%03x-a%03x-%04x%04x%04x' \
            "$(((RANDOM << 16) | RANDOM))" "$RANDOM" "$RANDOM" \
            "$RANDOM" "$RANDOM" "$RANDOM" "$RANDOM"
    fi
    CLI_ARGS+=("--transcript-id" "${TRANSCRIPT_ID}")
fi

# Class-data sharing. Every CLI JVM, including the MCP server each delegated
# subagent starts, otherwise spends ~0.5 s loading and verifying the same classes
# from this large JAR. A dynamic AppCDS archive maps them instead. It is keyed to
# this JAR and this JVM: an mcp-stdio launch without one records it when it exits
# (exec keeps this PID, so the recording names the JVM writing it), and the next
# launch adopts it. A torn or foreign archive is rejected by the JVM, which then
# runs without it. KOMPILE_CLI_CDS=0 turns this off.
JAVA_CDS_ARGS=()
if [ "${KOMPILE_CLI_CDS:-1}" != "0" ]; then
    CDS_DIR="${HOME}/.kompile/cache/cds"
    read -r CDS_KEY _ < <({ stat -Lc '%s %Y' "${CLI_JAR}" "${JAVA_BIN}" 2>/dev/null || true
        readlink -f "${JAVA_BIN}" 2>/dev/null || true; } | cksum) || CDS_KEY=0
    CDS_ARCHIVE="${CDS_DIR}/kompile-cli-${CDS_KEY}.jsa"
    CDS_RECORDING="${CDS_ARCHIVE}.recording"
    if [ -d "${CDS_RECORDING}" ]; then
        CDS_PID=""
        read -r CDS_PID < "${CDS_RECORDING}/pid" 2>/dev/null || true
        if [ -z "${CDS_PID}" ] || ! kill -0 "${CDS_PID}" 2>/dev/null; then
            if [ -s "${CDS_RECORDING}/archive.jsa" ]; then
                mv -f "${CDS_RECORDING}/archive.jsa" "${CDS_ARCHIVE}" 2>/dev/null || true
            fi
            rm -rf "${CDS_RECORDING}" 2>/dev/null || true
        fi
    fi
    if [ -f "${CDS_ARCHIVE}" ]; then
        JAVA_CDS_ARGS=("-XX:SharedArchiveFile=${CDS_ARCHIVE}")
    elif [ "${CLI_ARGS[0]:-}" = "mcp-stdio" ] && mkdir -p "${CDS_DIR}" 2>/dev/null \
            && mkdir "${CDS_RECORDING}" 2>/dev/null; then
        echo "$$" > "${CDS_RECORDING}/pid" || true
        # Archives recorded for a JAR this one replaced.
        for CDS_OLD in "${CDS_DIR}"/kompile-cli-*.jsa; do
            if [ -f "${CDS_OLD}" ] && [ "${CDS_OLD}" -ot "${CLI_JAR}" ]; then
                rm -f "${CDS_OLD}" || true
            fi
        done
        JAVA_CDS_ARGS=("-XX:ArchiveClassesAtExit=${CDS_RECORDING}/archive.jsa")
    fi
fi
# JVM warnings (an archive this JVM rejects, for one) default to stdout, which is
# the MCP JSON-RPC channel. Send them to stderr.
JAVA_CDS_ARGS+=("-Xlog:disable" "-Xlog:all=warning:stderr")

JAVA_ERROR_ARGS=()
if [ -n "${TRANSCRIPT_ID}" ]; then
    if [[ "${TRANSCRIPT_ID}" =~ ^[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}$ ]]; then
        SAFE_TRANSCRIPT_ID="${TRANSCRIPT_ID,,}"
    else
        TRANSCRIPT_HEX="$(printf '%s' "${TRANSCRIPT_ID}" \
            | od -An -v -tx1 | tr -d ' \n')"
        SAFE_TRANSCRIPT_ID="~${TRANSCRIPT_HEX}"
    fi
    TRANSCRIPT_MCP_LOG_DIR="${HOME}/.kompile/logs/transcripts/${SAFE_TRANSCRIPT_ID}/mcp"
    mkdir -p "${TRANSCRIPT_MCP_LOG_DIR}"
    JAVA_ERROR_ARGS+=("-XX:ErrorFile=${TRANSCRIPT_MCP_LOG_DIR}/hs_err_pid%p.log")
    JVM_STDERR_LOG="${TRANSCRIPT_MCP_LOG_DIR}/jvm-stderr.log"
    if [ -f "${JVM_STDERR_LOG}" ] \
            && [ "$(wc -c < "${JVM_STDERR_LOG}")" -gt 5242880 ]; then
        mv -f "${JVM_STDERR_LOG}" "${JVM_STDERR_LOG}.1"
    fi
fi

if [ -n "${TRANSCRIPT_ID}" ]; then
    # Capture failures that happen before McpStdioCommand can install its Java-level
    # stderr sink (for example NoClassDefFoundError while loading the command itself).
    exec "${JAVA_BIN}" \
        "${JAVA_ERROR_ARGS[@]}" \
        "${JAVA_MEMORY_ARGS[@]}" \
        "${JAVA_CDS_ARGS[@]}" \
        -Dfile.encoding=UTF-8 \
        -Dkompile.dist.home="${DIST_HOME}" \
        -jar "${CLI_JAR}" \
        "${CLI_ARGS[@]}" \
        2>>"${JVM_STDERR_LOG}"
fi

exec "${JAVA_BIN}" \
    "${JAVA_ERROR_ARGS[@]}" \
    "${JAVA_MEMORY_ARGS[@]}" \
    "${JAVA_CDS_ARGS[@]}" \
    -Dfile.encoding=UTF-8 \
    -Dkompile.dist.home="${DIST_HOME}" \
    -jar "${CLI_JAR}" \
    "${CLI_ARGS[@]}"
