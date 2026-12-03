#!/usr/bin/env bash
set -euo pipefail

ZIP_PATH="${1:-dist/kompile-dist-0.1.0-SNAPSHOT-cli-harness-linux-x86_64.zip}"
if [ ! -f "${ZIP_PATH}" ]; then
    echo "ERROR: archive not found: ${ZIP_PATH}" >&2
    exit 1
fi

WORKDIR="$(mktemp -d)"
CHAT_PID=""
cleanup() {
    if [ -n "${CHAT_PID}" ]; then
        kill "${CHAT_PID}" 2>/dev/null || true
        wait "${CHAT_PID}" 2>/dev/null || true
    fi
    rm -rf "${WORKDIR}"
}
trap cleanup EXIT

unzip -q "${ZIP_PATH}" -d "${WORKDIR}"
DIST="$(cd "$(dirname "$(echo "${WORKDIR}"/*/bin/kompile)")/.." && pwd)"

echo "=== 1. Verify native ELF binaries ==="
file "${DIST}/bin/kompile" "${DIST}/bin/kompile-chat"
du -h "${DIST}/bin/kompile" "${DIST}/bin/kompile-chat"

echo "=== 2. Smoke-test native bin/kompile with ZERO Java on PATH ==="
env -i HOME="${HOME}" PATH="/usr/bin:/bin" "${DIST}/bin/kompile" --version
env -i HOME="${HOME}" PATH="/usr/bin:/bin" "${DIST}/bin/kompile" local-models status
env -i HOME="${HOME}" PATH="/usr/bin:/bin" "${DIST}/bin/kompile" explain install
env -i HOME="${HOME}" PATH="/usr/bin:/bin" "${DIST}/bin/kompile" code-index status

echo "=== 3. Smoke-test native bin/kompile-chat with ZERO Java on PATH ==="
PORT="${KOMPILE_SMOKE_PORT:-18193}"
LOG_FILE="${WORKDIR}/kompile-chat.log"
env -i HOME="${HOME}" PATH="/usr/bin:/bin" \
    "${DIST}/bin/kompile-chat" "--server.port=${PORT}" >"${LOG_FILE}" 2>&1 &
CHAT_PID=$!

# Wait up to 15s for HTTP readiness
READY=0
for _i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
    if exec 3<>/dev/tcp/127.0.0.1/"${PORT}" 2>/dev/null; then
        exec 3<&-
        READY=1
        break
    fi
    sleep 1
done
if [ "${READY}" -ne 1 ]; then
    echo "ERROR: native kompile-chat did not bind port ${PORT}" >&2
    cat "${LOG_FILE}" >&2
    exit 1
fi

probe_endpoint() {
    local path="$1"
    local expect="$2"
    local resp
    exec 3<>/dev/tcp/127.0.0.1/"${PORT}"
    printf 'GET %s HTTP/1.1\r\nHost: 127.0.0.1:%s\r\nConnection: close\r\n\r\n' "${path}" "${PORT}" >&3
    resp="$(cat <&3)"
    exec 3<&-
    case "${resp}" in
        *"HTTP/1.1 200"*) ;;
        *)
            echo "FAIL ${path}: non-200 response:" >&2
            printf '%s\n' "${resp}" | head -c 500 >&2
            exit 1
            ;;
    esac
    if [ -n "${expect}" ]; then
        case "${resp}" in
            *"${expect}"*) ;;
            *)
                echo "FAIL ${path}: missing expected token '${expect}'" >&2
                printf '%s\n' "${resp}" | head -c 500 >&2
                exit 1
                ;;
        esac
    fi
    echo "PASS GET ${path} -> HTTP 200 (matched '${expect}')"
}

probe_endpoint "/" "<!doctype html"
probe_endpoint "/api/setup/status" "setupComplete"
probe_endpoint "/api/agents/chat/sources/local-models/status" "hostPlatform"
probe_endpoint "/api/agents/chat/sources/peers" "peers"

echo "ALL NATIVE CLI-HARNESS SMOKE TESTS PASSED"
