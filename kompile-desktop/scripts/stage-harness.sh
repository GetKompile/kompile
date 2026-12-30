#!/usr/bin/env bash
# Copyright 2026 Kompile Inc.
# Licensed under the Apache License, Version 2.0.
#
# Stages (or clears) optional bundled Kompile harness sidecar binaries/JARs into
# kompile-desktop/tauri/src-tauri/resources/harness and/or kompile-desktop/electron/resources/harness.
#
# Usage:
#   ./kompile-desktop/scripts/stage-harness.sh --mode thin [--target all|tauri|electron]
#   ./kompile-desktop/scripts/stage-harness.sh --mode bundled [--from /path/to/kompile-home-or-dist] [--target all|tauri|electron]

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DESKTOP_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

MODE="thin"
TARGET="all"
SOURCE_DIR="${KOMPILE_HOME:-${HOME}/.kompile}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --mode)
      MODE="${2:?missing value for --mode}"
      shift 2
      ;;
    --mode=*)
      MODE="${1#--mode=}"
      shift
      ;;
    --target)
      TARGET="${2:?missing value for --target}"
      shift 2
      ;;
    --target=*)
      TARGET="${1#--target=}"
      shift
      ;;
    --from)
      SOURCE_DIR="${2:?missing value for --from}"
      shift 2
      ;;
    --from=*)
      SOURCE_DIR="${1#--from=}"
      shift
      ;;
    -h|--help)
      sed -n '1,14p' "$0"
      exit 0
      ;;
    *)
      echo "Unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

case "${MODE}" in
  thin|bundled) ;;
  *) echo "Invalid --mode '${MODE}' (expected thin or bundled)" >&2; exit 2 ;;
esac

TARGETS=()
case "${TARGET}" in
  all)
    TARGETS=("${DESKTOP_ROOT}/tauri/src-tauri/resources/harness" "${DESKTOP_ROOT}/electron/resources/harness")
    ;;
  tauri)
    TARGETS=("${DESKTOP_ROOT}/tauri/src-tauri/resources/harness")
    ;;
  electron)
    TARGETS=("${DESKTOP_ROOT}/electron/resources/harness")
    ;;
  *)
    echo "Invalid --target '${TARGET}' (expected all, tauri, or electron)" >&2
    exit 2
    ;;
esac

clear_dir() {
  local dir="$1"
  mkdir -p "${dir}"
  find "${dir}" -mindepth 1 ! -name '.gitkeep' -exec rm -rf {} +
}

copy_if_present() {
  local src="$1"
  local dst="$2"
  if [[ -f "${src}" ]]; then
    mkdir -p "$(dirname "${dst}")"
    cp -f "${src}" "${dst}"
    if [[ -x "${src}" ]]; then
      chmod +x "${dst}"
    fi
    return 0
  fi
  return 1
}

for dest in "${TARGETS[@]}"; do
  clear_dir "${dest}"
  if [[ "${MODE}" == "thin" ]]; then
    echo "[stage-harness] thin mode: cleared ${dest}"
    continue
  fi

  copied=0
  # Native binaries or launchers
  for rel in \
    "bin/kompile-chat" \
    "bin/kompile-chat.exe" \
    "bin/kompile-chat.cmd" \
    "bin/kompile-chat-harness" \
    "bin/kompile-chat-harness.exe" \
    "bin/kompile-chat-harness.cmd" \
    "bin/kompile" \
    "bin/kompile.exe" \
    "bin/kompile.cmd" \
    "kompile-chat" \
    "kompile-chat.exe" \
    "kompile-chat.cmd" \
    "kompile-chat-harness" \
    "kompile-chat-harness.exe" \
    "kompile-chat-harness.cmd" \
    "kompile" \
    "kompile.exe" \
    "kompile.cmd"; do
    if copy_if_present "${SOURCE_DIR}/${rel}" "${dest}/$(basename "${rel}")"; then
      copied=$((copied + 1))
    fi
  done

  # Slim harness + CLI JARs (used when native binaries are not present)
  for rel in \
    "lib/kompile-chat-harness.jar" \
    "lib/kompile-cli.jar" \
    "kompile-chat-harness.jar" \
    "kompile-cli.jar"; do
    if copy_if_present "${SOURCE_DIR}/${rel}" "${dest}/lib/$(basename "${rel}")"; then
      copied=$((copied + 1))
    fi
  done

  # Optional bundled JRE
  if [[ -d "${SOURCE_DIR}/jre" ]]; then
    cp -R "${SOURCE_DIR}/jre" "${dest}/jre"
    copied=$((copied + 1))
  fi

  if [[ "${copied}" -eq 0 ]]; then
    echo "[stage-harness] ERROR: --mode bundled requested, but no harness binaries or JARs were found in ${SOURCE_DIR}" >&2
    exit 1
  fi
  echo "[stage-harness] bundled mode: staged ${copied} artifact(s) from ${SOURCE_DIR} into ${dest}"
done
