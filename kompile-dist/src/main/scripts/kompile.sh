#!/usr/bin/env bash
#
# Launch the Kompile CLI uber JAR in JVM mode. Prefer an explicitly configured
# or system Java runtime; retain the bundled runtime only for self-contained
# installations without a usable JVM.

set -euo pipefail

resolve_script_dir() {
    local src="$1"
    while [ -L "${src}" ]; do
        local dir
        dir="$(cd -P "$(dirname "${src}")" && pwd)"
        src="$(readlink "${src}")"
        case "${src}" in
            /*) ;;
            *) src="${dir}/${src}" ;;
        esac
    done
    cd -P "$(dirname "${src}")" && pwd
}
SCRIPT_DIR="$(resolve_script_dir "${BASH_SOURCE[0]}")"
DIST_HOME="$(cd "${SCRIPT_DIR}/.." && pwd)"
REAL_HOME="$(cd "${HOME}" 2>/dev/null && pwd -P || echo "${HOME}")"
KOMPILE_HOME_DIR="${KOMPILE_HOME:-${REAL_HOME}/.kompile}"
KOMPILE_TMP_DIR="${KOMPILE_HOME_DIR}/tmp"
mkdir -p "${KOMPILE_TMP_DIR}" 2>/dev/null || true
export TMPDIR="${KOMPILE_TMP_DIR}"
export TMP="${KOMPILE_TMP_DIR}"
export TEMP="${KOMPILE_TMP_DIR}"
JAVA_HOME_ARGS=("-Djava.io.tmpdir=${KOMPILE_TMP_DIR}")
if [ -n "${REAL_HOME}" ]; then
    JAVA_HOME_ARGS+=("-Duser.home=${REAL_HOME}")
fi

# Full distributions carry the main CLI uber JAR; slim CLI installs carry
# kompile-cli.jar (or kompile-cli-harness.jar) plus optional companion
# lib/kompile-local-runtime.jar; remote-only distributions carry kompile-remote.jar.
# bin/kompile stays the canonical entry point in every layout.
CLI_JAR="${DIST_HOME}/lib/kompile-cli.jar"
IS_REMOTE_ONLY_JAR=false
if [ ! -f "${CLI_JAR}" ]; then
    HARNESS_JAR="${DIST_HOME}/lib/kompile-cli-harness.jar"
    REMOTE_JAR="${DIST_HOME}/lib/kompile-remote.jar"
    if [ -f "${HARNESS_JAR}" ]; then
        CLI_JAR="${HARNESS_JAR}"
    elif [ -f "${REMOTE_JAR}" ]; then
        CLI_JAR="${REMOTE_JAR}"
        IS_REMOTE_ONLY_JAR=true
    else
        echo "error: Kompile CLI uber JAR not found: ${DIST_HOME}/lib/kompile-cli.jar" >&2
        exit 1
    fi
fi

# Optional local-runtime companion (ND4J, dense embeddings, graph reasoning, local crawl).
# When installed alongside a slim CLI jar, append it to the classpath so local tools,
# embeddings, and local models light up automatically with zero UX change.
# Skip when CLI_JAR is already a full fat uber JAR (>= 400 MiB) that embeds the local runtime,
# avoiding a duplicate multi-GB classpath entry on every CLI/MCP launch.
CLI_JAR_BYTES=0
if [ -f "${CLI_JAR}" ]; then
    CLI_JAR_BYTES="$(stat -c%s "${CLI_JAR}" 2>/dev/null || stat -f%z "${CLI_JAR}" 2>/dev/null || echo 0)"
fi
HAS_EMBEDDED_LOCAL_RUNTIME=false
if [ "${CLI_JAR_BYTES:-0}" -ge 419430400 ] 2>/dev/null; then
    HAS_EMBEDDED_LOCAL_RUNTIME=true
fi
LOCAL_RUNTIME_JAR=""
if [ "${IS_REMOTE_ONLY_JAR}" = "false" ] && [ "${HAS_EMBEDDED_LOCAL_RUNTIME}" = "false" ] && [ "${KOMPILE_CLI_REMOTE_ONLY:-}" = "" ]; then
    if [ -f "${DIST_HOME}/lib/kompile-local-runtime.jar" ]; then
        LOCAL_RUNTIME_JAR="${DIST_HOME}/lib/kompile-local-runtime.jar"
    elif [ -f "${KOMPILE_HOME_DIR}/lib/kompile-local-runtime.jar" ]; then
        LOCAL_RUNTIME_JAR="${KOMPILE_HOME_DIR}/lib/kompile-local-runtime.jar"
    elif [ -d "${DIST_HOME}/components/kompile-local-runtime" ]; then
        LOCAL_RUNTIME_JAR="$(find "${DIST_HOME}/components/kompile-local-runtime" -maxdepth 2 -type f -name '*.jar' 2>/dev/null | sort -r | head -1 || true)"
    elif [ -d "${KOMPILE_HOME_DIR}/components/kompile-local-runtime" ]; then
        LOCAL_RUNTIME_JAR="$(find "${KOMPILE_HOME_DIR}/components/kompile-local-runtime" -maxdepth 2 -type f -name '*.jar' 2>/dev/null | sort -r | head -1 || true)"
    fi
fi

# Optional drop-in physical extension JARs (CliExtension / CliToolProvider via ServiceLoader).
# Loaded in JVM mode from ${DIST_HOME}/lib/extensions/*.jar and ${KOMPILE_HOME_DIR}/extensions/jars/*.jar.
# Set KOMPILE_NO_EXTENSION_JARS=1 (or run `kompile extension remove <id>`) to bypass for recovery.
EXTENSION_JARS=()
SKIP_EXTENSION_JARS=false
if [ "${KOMPILE_NO_EXTENSION_JARS:-0}" = "1" ] \
        || { [ "${1:-}" = "extension" ] && [ "${2:-}" = "remove" ]; }; then
    SKIP_EXTENSION_JARS=true
fi
if [ "${IS_REMOTE_ONLY_JAR}" = "false" ] && [ "${SKIP_EXTENSION_JARS}" = "false" ]; then
    for _ext_dir in "${DIST_HOME}/lib/extensions" "${KOMPILE_HOME_DIR}/extensions/jars"; do
        if [ -d "${_ext_dir}" ]; then
            for _ext_jar in "${_ext_dir}"/*.jar; do
                if [ -f "${_ext_jar}" ]; then
                    EXTENSION_JARS+=("${_ext_jar}")
                fi
            done
        fi
    done
fi

EXTRA_CP=""
if [ -n "${LOCAL_RUNTIME_JAR}" ]; then
    EXTRA_CP="${LOCAL_RUNTIME_JAR}"
fi
for _ext_jar in ${EXTENSION_JARS[@]+"${EXTENSION_JARS[@]}"}; do
    if [ -n "${EXTRA_CP}" ]; then
        EXTRA_CP="${EXTRA_CP}:${_ext_jar}"
    else
        EXTRA_CP="${_ext_jar}"
    fi
done

if [ -n "${EXTRA_CP}" ]; then
    JAVA_LAUNCH_ARGS=(-cp "${CLI_JAR}:${EXTRA_CP}" ai.kompile.cli.main.MainCommand)
else
    JAVA_LAUNCH_ARGS=(-jar "${CLI_JAR}")
fi

# Delegated JVM CLI components use this root to find sibling JARs in lib/.
export KOMPILE_INSTALL_DIR="${KOMPILE_INSTALL_DIR:-${DIST_HOME}}"
export KOMPILE_DIST_HOME="${KOMPILE_DIST_HOME:-${DIST_HOME}}"
EXTRA_LIB_PATHS="${DIST_HOME}/bin:${DIST_HOME}/lib"
for _backend_root in "${DIST_HOME}/lib/backends" "${KOMPILE_HOME_DIR}/lib/backends"; do
    if [ -d "${_backend_root}" ]; then
        for _bdir in "${_backend_root}"/*; do
            if [ -d "${_bdir}" ]; then
                EXTRA_LIB_PATHS="${EXTRA_LIB_PATHS}:${_bdir}"
            fi
        done
    fi
done
export LD_LIBRARY_PATH="${EXTRA_LIB_PATHS}${LD_LIBRARY_PATH:+:${LD_LIBRARY_PATH}}"
export DYLD_LIBRARY_PATH="${EXTRA_LIB_PATHS}${DYLD_LIBRARY_PATH:+:${DYLD_LIBRARY_PATH}}"

resolve_jbang_java() {
    local _jbang_roots=()
    if [ -n "${JBANG_DIR:-}" ]; then
        _jbang_roots+=("${JBANG_DIR}")
    fi
    _jbang_roots+=("${REAL_HOME}/.jbang" "${KOMPILE_HOME_DIR}/runtime/jbang")

    local _root _ver _cand
    for _root in "${_jbang_roots[@]}"; do
        for _cand in \
            "${_root}/currentjdk/bin/java" \
            "${_root}/cache/jdks/21/bin/java" \
            "${_root}/cache/jdks/24/bin/java" \
            "${_root}/cache/jdks/17/bin/java"; do
            if [ -x "${_cand}" ]; then
                printf '%s\n' "${_cand}"
                return 0
            fi
        done
    done

    if [ "${KOMPILE_NO_AUTO_JAVA:-0}" = "1" ]; then
        return 1
    fi

    local _jbang_bin=""
    if command -v jbang >/dev/null 2>&1; then
        _jbang_bin="$(command -v jbang)"
    elif [ -x "${REAL_HOME}/.jbang/bin/jbang" ]; then
        _jbang_bin="${REAL_HOME}/.jbang/bin/jbang"
    elif [ -x "${KOMPILE_HOME_DIR}/runtime/jbang/bin/jbang" ]; then
        _jbang_bin="${KOMPILE_HOME_DIR}/runtime/jbang/bin/jbang"
    fi

    local _target_ver="${KOMPILE_JAVA_VERSION:-21}"
    local _jdk_home=""
    if [ -n "${_jbang_bin}" ]; then
        _jdk_home="$("${_jbang_bin}" jdk home "${_target_ver}" 2>/dev/null | tr -d '\r' || true)"
        if [ -z "${_jdk_home}" ] || [ ! -x "${_jdk_home}/bin/java" ]; then
            echo "No Java runtime found — installing Java ${_target_ver} via JBang..." >&2
            "${_jbang_bin}" jdk install "${_target_ver}" >&2 || return 1
            _jdk_home="$("${_jbang_bin}" jdk home "${_target_ver}" 2>/dev/null | tr -d '\r' || true)"
        fi
        if [ -n "${_jdk_home}" ] && [ -x "${_jdk_home}/bin/java" ]; then
            printf '%s\n' "${_jdk_home}/bin/java"
            return 0
        fi
        return 1
    fi

    local _bootstrap_dir="${JBANG_DIR:-${KOMPILE_HOME_DIR}/runtime/jbang}"
    if command -v curl >/dev/null 2>&1; then
        echo "No Java runtime found — bootstrapping Java ${_target_ver} via JBang into ${_bootstrap_dir}..." >&2
        curl -fsSL https://sh.jbang.dev \
            | JBANG_DIR="${_bootstrap_dir}" JBANG_DEFAULT_JAVA_VERSION="${_target_ver}" \
              bash -s - jdk install "${_target_ver}" >&2 || return 1
    elif command -v wget >/dev/null 2>&1; then
        echo "No Java runtime found — bootstrapping Java ${_target_ver} via JBang into ${_bootstrap_dir}..." >&2
        wget -qO- https://sh.jbang.dev \
            | JBANG_DIR="${_bootstrap_dir}" JBANG_DEFAULT_JAVA_VERSION="${_target_ver}" \
              bash -s - jdk install "${_target_ver}" >&2 || return 1
    else
        return 1
    fi

    if [ -x "${_bootstrap_dir}/bin/jbang" ]; then
        _jdk_home="$(JBANG_DIR="${_bootstrap_dir}" "${_bootstrap_dir}/bin/jbang" jdk home "${_target_ver}" 2>/dev/null | tr -d '\r' || true)"
        if [ -n "${_jdk_home}" ] && [ -x "${_jdk_home}/bin/java" ]; then
            printf '%s\n' "${_jdk_home}/bin/java"
            return 0
        fi
    fi
    for _cand in \
        "${_bootstrap_dir}/cache/jdks/${_target_ver}/bin/java" \
        "${_bootstrap_dir}/currentjdk/bin/java"; do
        if [ -x "${_cand}" ]; then
            printf '%s\n' "${_cand}"
            return 0
        fi
    done
    return 1
}

if [ -x "${KOMPILE_JAVA:-}" ]; then
    JAVA_BIN="${KOMPILE_JAVA}"
elif [ -n "${JAVA_HOME:-}" ] && [ -x "${JAVA_HOME}/bin/java" ]; then
    JAVA_BIN="${JAVA_HOME}/bin/java"
elif command -v java >/dev/null 2>&1; then
    JAVA_BIN="$(command -v java)"
elif [ -x "${DIST_HOME}/runtime/bin/java" ]; then
    JAVA_BIN="${DIST_HOME}/runtime/bin/java"
elif [ -x "${KOMPILE_HOME_DIR}/runtime/bin/java" ]; then
    JAVA_BIN="${KOMPILE_HOME_DIR}/runtime/bin/java"
elif JAVA_BIN="$(resolve_jbang_java)"; then
    :
else
    echo "error: no Java runtime found and automatic JBang JDK bootstrap failed." >&2
    echo "       Install Java 17+, set JAVA_HOME, or install JBang (https://www.jbang.dev)." >&2
    exit 1
fi

# Child JVM launchers inherit this selection (for example, the local chat server
# started while resuming a standard conversation). Prefer a working system JVM and
# retain the bundled runtime only as the final fallback for self-contained installs.
export KOMPILE_JAVA="${KOMPILE_JAVA:-${JAVA_BIN}}"

# CLI sessions are frequently left idle in parallel. Avoid the machine-sized
# initial heap and let G1 return temporary graph/tool allocations when idle.
# Cap the heap at min(2 GiB, 25% of RAM) so parallel sessions stay lean.
# KOMPILE_CLI_MAX_HEAP overrides the cap ("off" keeps the JVM's ergonomic maximum).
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
        if [ "$quarter_mb" -lt 2048 ]; then echo "${quarter_mb}m"; else echo "2048m"; fi
    fi
}
# Limit glibc per-thread malloc arenas so multi-core hosts do not accumulate dozens
# of 64 MiB native arenas per CLI/MCP JVM, and trim freed native buffers promptly.
if [ "${KOMPILE_CLI_MALLOC_ARENA_MAX:-2}" != "off" ]; then
    export MALLOC_ARENA_MAX="${MALLOC_ARENA_MAX:-${KOMPILE_CLI_MALLOC_ARENA_MAX:-2}}"
fi
if [ "${KOMPILE_CLI_MALLOC_TRIM_THRESHOLD:-131072}" != "off" ]; then
    export MALLOC_TRIM_THRESHOLD_="${MALLOC_TRIM_THRESHOLD_:-${KOMPILE_CLI_MALLOC_TRIM_THRESHOLD:-131072}}"
fi

JAVA_MEMORY_ARGS=("-Xms${KOMPILE_CLI_INITIAL_HEAP:-64m}"
    "-XX:G1PeriodicGCInterval=${KOMPILE_CLI_IDLE_GC_MS:-60000}"
    "-XX:MinHeapFreeRatio=15"
    "-XX:MaxHeapFreeRatio=30")
if [ "${KOMPILE_CLI_GC_THREADS:-2}" != "off" ]; then
    GC_THREADS="${KOMPILE_CLI_GC_THREADS:-2}"
    JAVA_MEMORY_ARGS+=("-XX:ParallelGCThreads=${GC_THREADS}"
        "-XX:ConcGCThreads=1"
        "-XX:G1ConcRefinementThreads=${GC_THREADS}"
        "-XX:CICompilerCount=2")
fi
MAX_HEAP="${KOMPILE_CLI_MAX_HEAP:-$(default_max_heap)}"
if [ -n "$MAX_HEAP" ] && [ "$MAX_HEAP" != "off" ]; then
    JAVA_MEMORY_ARGS+=("-Xmx${MAX_HEAP}")
fi

# A transcript-scoped MCP child must leave its HotSpot fatal-error report beside the
# rest of that transcript's diagnostics. Only bind transcript stderr redirection for
# mcp-stdio (or when --transcript-id is explicitly supplied), so normal CLI commands
# run inside an agent shell still emit stderr directly to the terminal.
TRANSCRIPT_ID=""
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
    TRANSCRIPT_ID="${KOMPILE_TRANSCRIPT_UUID:-}"
fi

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
    CDS_DIR="${REAL_HOME}/.kompile/cache/cds"
    read -r CDS_KEY _ < <({ stat -Lc '%s %Y' "${CLI_JAR}" ${LOCAL_RUNTIME_JAR:+"${LOCAL_RUNTIME_JAR}"} ${EXTENSION_JARS[@]+"${EXTENSION_JARS[@]}"} "${JAVA_BIN}" 2>/dev/null \
        || stat -Lf '%z %m' "${CLI_JAR}" ${LOCAL_RUNTIME_JAR:+"${LOCAL_RUNTIME_JAR}"} ${EXTENSION_JARS[@]+"${EXTENSION_JARS[@]}"} "${JAVA_BIN}" 2>/dev/null || true
        readlink -f "${JAVA_BIN}" 2>/dev/null || echo "${JAVA_BIN}"; } | cksum) || CDS_KEY=0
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
        SAFE_TRANSCRIPT_ID="$(printf '%s' "${TRANSCRIPT_ID}" | tr '[:upper:]' '[:lower:]')"
    else
        TRANSCRIPT_HEX="$(printf '%s' "${TRANSCRIPT_ID}" \
            | od -An -v -tx1 | tr -d ' \n')"
        SAFE_TRANSCRIPT_ID="~${TRANSCRIPT_HEX}"
    fi
    TRANSCRIPT_MCP_LOG_DIR="${REAL_HOME}/.kompile/logs/transcripts/${SAFE_TRANSCRIPT_ID}/mcp"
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
        "${JAVA_HOME_ARGS[@]}" \
        "${JAVA_ERROR_ARGS[@]}" \
        "${JAVA_MEMORY_ARGS[@]}" \
        "${JAVA_CDS_ARGS[@]}" \
        -Dfile.encoding=UTF-8 \
        -Dkompile.dist.home="${DIST_HOME}" \
        "${JAVA_LAUNCH_ARGS[@]}" \
        "${CLI_ARGS[@]}" \
        2>>"${JVM_STDERR_LOG}"
fi

# Interactive chat/resume sessions can request an in-terminal restart (/restart).
# Supervising the restart loop in this tiny shell (~3 MiB) lets the old JVM exit
# completely and release all heap/RSS instead of idling in child.waitFor().
if [ -z "${KOMPILE_RESTART_SHELL_MAILBOX:-}" ] \
        && { [ "${CLI_ARGS[0]:-}" = "chat" ] || [ "${CLI_ARGS[0]:-}" = "resume" ]; }; then
    RESTART_MAILBOX="$(mktemp "${KOMPILE_TMP_DIR}/kompile-restart-shell-XXXXXX.bin")"
    chmod 600 "${RESTART_MAILBOX}" 2>/dev/null || true
    export KOMPILE_RESTART_SHELL_MAILBOX="${RESTART_MAILBOX}"
    cleanup_restart_mailbox() { rm -f "${RESTART_MAILBOX}" 2>/dev/null || true; }
    trap cleanup_restart_mailbox EXIT
    # Ctrl-C belongs to the foreground CLI, not this supervisor. Use a no-op handler
    # rather than SIG_IGN so exec resets SIGINT disposition in the child JVM.
    trap ':' INT
    NEXT_DIR="${PWD}"
    NEXT_CMD=(
        "${JAVA_BIN}"
        "${JAVA_HOME_ARGS[@]}"
        "${JAVA_ERROR_ARGS[@]}"
        "${JAVA_MEMORY_ARGS[@]}"
        "${JAVA_CDS_ARGS[@]}"
        -Dfile.encoding=UTF-8
        -Dkompile.dist.home="${DIST_HOME}"
        "${JAVA_LAUNCH_ARGS[@]}"
        "${CLI_ARGS[@]}"
    )
    while true; do
        : > "${RESTART_MAILBOX}"
        set +e
        (cd "${NEXT_DIR}" && exec "${NEXT_CMD[@]}")
        RC=$?
        set -e
        if [ "${RC}" -ne 75 ] || [ ! -s "${RESTART_MAILBOX}" ]; then
            exit "${RC}"
        fi
        RESTART_PARTS=()
        while IFS= read -r -d '' _restart_part; do
            RESTART_PARTS+=("${_restart_part}")
        done < "${RESTART_MAILBOX}"
        if [ "${#RESTART_PARTS[@]}" -lt 2 ] || [ ! -d "${RESTART_PARTS[0]}" ]; then
            exit "${RC}"
        fi
        NEXT_DIR="${RESTART_PARTS[0]}"
        NEXT_CMD=("${RESTART_PARTS[@]:1}")
    done
fi

exec "${JAVA_BIN}" \
    "${JAVA_HOME_ARGS[@]}" \
    "${JAVA_ERROR_ARGS[@]}" \
    "${JAVA_MEMORY_ARGS[@]}" \
    "${JAVA_CDS_ARGS[@]}" \
    -Dfile.encoding=UTF-8 \
    -Dkompile.dist.home="${DIST_HOME}" \
    "${JAVA_LAUNCH_ARGS[@]}" \
    "${CLI_ARGS[@]}"
