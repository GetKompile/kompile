#!/usr/bin/env bash
# ──────────────────────────────────────────────────────────────────────────────
# Kompile Remote CLI launcher
#
# Launch the model-free remote request CLI (kompile-remote). Prefers the
# GraalVM native binary at bin/kompile-remote; falls back to the shaded exec
# jar at lib/kompile-remote.jar under the JVM. In an installed distribution
# (~/.kompile), the same resolution applies against the install root.
#
# Usage:
#   bin/kompile-remote.sh request --base-url https://... --model m --prompt p
#   lib/kompile-remote.jar invoked directly also works (java -jar).
# ──────────────────────────────────────────────────────────────────────────────
set -e

SCRIPT_DIR="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}" 2>/dev/null || echo "${BASH_SOURCE[0]}")")" && pwd)"
DIST_HOME="$(cd "${SCRIPT_DIR}/.." && pwd)"

NATIVE_BIN="${DIST_HOME}/bin/kompile-remote"
JAR="${DIST_HOME}/lib/kompile-remote.jar"

JAVA_BIN="${JAVA_HOME:+${JAVA_HOME}/bin/}java"

REAL_HOME="$(cd "${HOME}" 2>/dev/null && pwd -P || echo "${HOME}")"
KOMPILE_TMP_DIR="${KOMPILE_HOME:-${REAL_HOME}/.kompile}/tmp"
mkdir -p "${KOMPILE_TMP_DIR}" 2>/dev/null || true
export TMPDIR="${KOMPILE_TMP_DIR}"
export TMP="${KOMPILE_TMP_DIR}"
export TEMP="${KOMPILE_TMP_DIR}"

if [ -x "${NATIVE_BIN}" ]; then
    exec "${NATIVE_BIN}" -Djava.io.tmpdir="${KOMPILE_TMP_DIR}" "$@"
elif [ -f "${JAR}" ]; then
    exec "${JAVA_BIN}" -Djava.io.tmpdir="${KOMPILE_TMP_DIR}" -jar "${JAR}" "$@"
else
    echo "error: kompile-remote component not found in ${DIST_HOME}" >&2
    echo "       expected bin/kompile-remote or lib/kompile-remote.jar" >&2
    exit 1
fi
