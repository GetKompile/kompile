#!/usr/bin/env bash
#
#   Copyright 2025 Kompile Inc.
#
#  Licensed under the Apache License, Version 2.0 (the "License");
#  you may not use this file except in compliance with the License.
#  You may obtain a copy of the License at
#
#  http://www.apache.org/licenses/LICENSE-2.0
#
#  Unless required by applicable law or agreed to in writing, software
#   distributed under the License is distributed on an "AS IS" BASIS,
#  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
#  See the License for the specific language governing permissions and
# limitations under the License.
#
# Launcher for kompile-app-chat, the end-user chat app (chat, project browsing,
# read-only fact sheets and graph).
#
# This is one of three processes. kompile-app-main is the admin console on :8080 and
# does not mount the chat API at all, so this process is the only way to serve chat.
# See docs/architecture/app-persona-boundary.md.
#
# Behavior:
#   - Resolves the bundle root via the script location.
#   - Prefers the GraalVM native binary at bin/kompile-chat if present, otherwise falls
#     back to running the exec JAR at lib/kompile-chat.jar under the JVM.
#   - Defaults to port 8081, but accepts overrides via the KOMPILE_CHAT_PORT environment
#     variable or a `--port <N>` command-line flag (the flag takes precedence). Any other
#     arguments are forwarded verbatim.
#
# The KOMPILE_CHAT_* names match the service id `chat` used everywhere else: the
# server.port placeholder in the app's application.yml, KompileService.CHAT in the CLI
# router, and the chatHeap key in project-runtime.json.
#
# Usage:
#   bin/kompile-chat.sh
#   bin/kompile-chat.sh --port 9081
#   KOMPILE_CHAT_PORT=9081 bin/kompile-chat.sh

set -e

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

NATIVE_BIN="${DIST_HOME}/bin/kompile-chat"
JAR="${DIST_HOME}/lib/kompile-chat.jar"
if [ ! -f "${JAR}" ] && [ -f "${DIST_HOME}/lib/kompile-chat-harness.jar" ]; then
    JAR="${DIST_HOME}/lib/kompile-chat-harness.jar"
fi

# Determine port: CLI flag > env var > default 8081.
PORT="${KOMPILE_CHAT_PORT:-8081}"
PASSTHROUGH_ARGS=()

while [ $# -gt 0 ]; do
    case "$1" in
        --port)
            if [ -z "${2:-}" ]; then
                echo "error: --port requires a value" >&2
                exit 1
            fi
            PORT="$2"
            shift 2
            ;;
        --port=*)
            PORT="${1#--port=}"
            shift
            ;;
        *)
            PASSTHROUGH_ARGS+=("$1")
            shift
            ;;
    esac
done

# Prepend dist bin/ and lib/ so the JVM/native image can locate libkompile_pipelines and
# friends at runtime. bin/ matters for the native path specifically: the GraalVM-emitted JDK
# shims (libawt.so, libjava.so, ...) ship beside the binary, and without bin/ on the path the
# image starts and then dies on the first shim it cannot dlopen. Same pairing as
# kompile-server.sh — the two launchers have to agree or the personas fail where admin works.
export LD_LIBRARY_PATH="${DIST_HOME}/bin:${DIST_HOME}/lib${LD_LIBRARY_PATH:+:${LD_LIBRARY_PATH}}"
export DYLD_LIBRARY_PATH="${DIST_HOME}/bin:${DIST_HOME}/lib${DYLD_LIBRARY_PATH:+:${DYLD_LIBRARY_PATH}}"

REAL_HOME="$(cd "${HOME}" 2>/dev/null && pwd -P || echo "${HOME}")"
KOMPILE_HOME_DIR="${KOMPILE_HOME:-${REAL_HOME}/.kompile}"
KOMPILE_TMP_DIR="${KOMPILE_HOME_DIR}/tmp"
mkdir -p "${KOMPILE_TMP_DIR}" 2>/dev/null || true
export TMPDIR="${KOMPILE_TMP_DIR}"
export TMP="${KOMPILE_TMP_DIR}"
export TEMP="${KOMPILE_TMP_DIR}"

# Heap default (only used in the JVM fallback path). Accepts either a bare size ("4g",
# which is the form project-runtime.json's chatHeap key uses) or a full JVM flag
# ("-Xmx4g"), because both spellings are in circulation and `java 4g` is a confusing
# failure.
KOMPILE_CHAT_HEAP="${KOMPILE_CHAT_HEAP:--Xmx4g}"
case "${KOMPILE_CHAT_HEAP}" in
    -*) ;;
    *) KOMPILE_CHAT_HEAP="-Xmx${KOMPILE_CHAT_HEAP}" ;;
esac

is_compatible_native_binary() {
    local bin="$1"
    [ -x "${bin}" ] || return 1
    if [ "${KOMPILE_FORCE_JVM:-0}" = "1" ] || [ "${KOMPILE_PREFER_JVM:-0}" = "1" ]; then
        return 1
    fi
    if ! command -v od >/dev/null 2>&1; then
        return 0
    fi
    local host_os host_arch magic
    host_os="$(uname -s 2>/dev/null || true)"
    host_arch="$(uname -m 2>/dev/null || true)"
    magic="$(od -An -tx1 -N4 "${bin}" 2>/dev/null | tr -d ' \n' || true)"
    case "${magic}" in
        2321*) return 0 ;;
        7f454c46)
            if [ "${host_os}" != "Linux" ]; then
                echo "warning: ignoring Linux ELF binary ${bin} on ${host_os}; falling back to JVM JAR" >&2
                return 1
            fi
            local ei_data mach_hex
            ei_data="$(od -An -tx1 -j5 -N1 "${bin}" 2>/dev/null | tr -d ' \n' || true)"
            mach_hex="$(od -An -tx1 -j18 -N2 "${bin}" 2>/dev/null | tr -d ' \n' || true)"
            if [ "${ei_data}" = "01" ]; then
                case "${host_arch}:${mach_hex}" in
                    x86_64:3e00|amd64:3e00|aarch64:b700|arm64:b700) return 0 ;;
                    *)
                        echo "warning: ignoring incompatible ELF binary ${bin} (machine=${mach_hex}) on ${host_arch}; falling back to JVM JAR" >&2
                        return 1
                        ;;
                esac
            fi
            return 0
            ;;
        cffaedfe|feedfacf|cafebabe|bebafeca|cafebabf|bfbafeca)
            if [ "${host_os}" != "Darwin" ]; then
                echo "warning: ignoring macOS Mach-O binary ${bin} on ${host_os}; falling back to JVM JAR" >&2
                return 1
            fi
            return 0
            ;;
        4d5a*)
            echo "warning: ignoring Windows PE binary ${bin} on ${host_os}; falling back to JVM JAR" >&2
            return 1
            ;;
    esac
    return 0
}

if is_compatible_native_binary "${NATIVE_BIN}"; then
    exec "${NATIVE_BIN}" \
        -Djava.io.tmpdir="${KOMPILE_TMP_DIR}" \
        -Dkompile.dist.home="${DIST_HOME}" \
        -Dspring.config.additional-location="optional:file:${DIST_HOME}/conf/" \
        "--server.port=${PORT}" \
        "${PASSTHROUGH_ARGS[@]}"
fi

if [ ! -f "${JAR}" ]; then
    echo "error: neither native binary ${NATIVE_BIN} nor exec JAR ${JAR} found" >&2
    exit 1
fi

resolve_jbang_java() {
    local _jbang_roots=()
    if [ -n "${JBANG_DIR:-}" ]; then
        _jbang_roots+=("${JBANG_DIR}")
    fi
    _jbang_roots+=("${REAL_HOME}/.jbang" "${KOMPILE_HOME_DIR}/runtime/jbang")

    local _root _cand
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

# Java resolution order:
#   $KOMPILE_JAVA → <dist>/runtime/bin/java → $JAVA_HOME/bin/java → java on PATH → JBang managed JDK
if [ -x "${KOMPILE_JAVA:-}" ]; then
    JAVA_BIN="${KOMPILE_JAVA}"
elif [ -x "${DIST_HOME}/runtime/bin/java" ]; then
    JAVA_BIN="${DIST_HOME}/runtime/bin/java"
elif [ -x "${KOMPILE_HOME_DIR}/runtime/bin/java" ]; then
    JAVA_BIN="${KOMPILE_HOME_DIR}/runtime/bin/java"
elif [ -n "${JAVA_HOME:-}" ] && [ -x "${JAVA_HOME}/bin/java" ]; then
    JAVA_BIN="${JAVA_HOME}/bin/java"
elif command -v java >/dev/null 2>&1; then
    JAVA_BIN="java"
elif JAVA_BIN="$(resolve_jbang_java)"; then
    :
else
    echo "error: no Java runtime found and automatic JBang JDK bootstrap failed." >&2
    echo "       Install Java 21+, set JAVA_HOME, or install JBang (https://www.jbang.dev)." >&2
    exit 1
fi
export KOMPILE_JAVA="${KOMPILE_JAVA:-${JAVA_BIN}}"

exec "${JAVA_BIN}" \
    ${KOMPILE_CHAT_HEAP} \
    -Djava.io.tmpdir="${KOMPILE_TMP_DIR}" \
    -Djava.library.path="${DIST_HOME}/bin:${DIST_HOME}/lib" \
    -Dkompile.dist.home="${DIST_HOME}" \
    -Dspring.config.additional-location="optional:file:${DIST_HOME}/conf/" \
    -jar "${JAR}" \
    "--server.port=${PORT}" \
    "${PASSTHROUGH_ARGS[@]}"
