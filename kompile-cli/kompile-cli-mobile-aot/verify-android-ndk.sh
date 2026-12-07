#!/usr/bin/env bash
# Fail-closed ELF audit for the Android AArch64 mobile Kompile harness library.
set -euo pipefail

LIBRARY=""
ANDROID_NDK="${ANDROID_NDK:-${ANDROID_NDK_ROOT:-${ANDROID_NDK_HOME:-}}}"
NDK_HOST_TAG="${NDK_HOST_TAG:-linux-x86_64}"

while [[ $# -gt 0 ]]; do
    case "$1" in
        --library) LIBRARY="${2:?missing --library}"; shift 2 ;;
        --android-ndk) ANDROID_NDK="${2:?missing --android-ndk}"; shift 2 ;;
        *) echo "Unknown argument: $1" >&2; exit 2 ;;
    esac
done

[[ -f "$LIBRARY" ]] || { echo "Android harness library not found: $LIBRARY" >&2; exit 3; }
[[ -d "$ANDROID_NDK" ]] || { echo "Android NDK not found: $ANDROID_NDK" >&2; exit 3; }

TOOLCHAIN="$ANDROID_NDK/toolchains/llvm/prebuilt/$NDK_HOST_TAG/bin"
READELF="$TOOLCHAIN/llvm-readelf"
NM="$TOOLCHAIN/llvm-nm"
for tool in "$READELF" "$NM"; do
    [[ -x "$tool" ]] || { echo "Required NDK tool not found: $tool" >&2; exit 3; }
done

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

"$READELF" -h "$LIBRARY" > "$TMP_DIR/header.txt"
"$READELF" -d "$LIBRARY" > "$TMP_DIR/dynamic.txt"
"$READELF" -n "$LIBRARY" > "$TMP_DIR/notes.txt"
"$READELF" -l "$LIBRARY" > "$TMP_DIR/programs.txt"
"$NM" -D --defined-only --format=posix "$LIBRARY" | awk '{print $1}' | sort -u > "$TMP_DIR/actual-exports.txt"

require_match() {
    grep -Eq "$1" "$2" || { echo "$3" >&2; exit 4; }
}
reject_match() {
    ! grep -Eiq "$1" "$2" || { echo "$3" >&2; exit 4; }
}

require_match 'Class:[[:space:]]+ELF64' "$TMP_DIR/header.txt" "Library is not ELF64"
require_match 'Type:[[:space:]]+DYN' "$TMP_DIR/header.txt" "Library is not a shared object"
require_match 'Machine:[[:space:]]+AArch64' "$TMP_DIR/header.txt" "Library is not AArch64"
require_match 'Android[[:space:]]+0x[0-9a-f]+[[:space:]]+NT_ANDROID_TYPE_IDENT' "$TMP_DIR/notes.txt" "Missing Android NDK identity note"
require_match '\(SONAME\).*\[libkompile_harness_android\.so\]' "$TMP_DIR/dynamic.txt" "Unexpected SONAME"
require_match 'BIND_NOW' "$TMP_DIR/dynamic.txt" "Missing BIND_NOW"
require_match 'GNU_RELRO' "$TMP_DIR/programs.txt" "Missing GNU_RELRO"
reject_match '\(RPATH\)|\(RUNPATH\)|TEXTREL' "$TMP_DIR/dynamic.txt" "Forbidden RPATH/RUNPATH/TEXTREL"

awk '/LOAD/ {print $NF}' "$TMP_DIR/programs.txt" | sort -u > "$TMP_DIR/load-align.txt"
[[ "$(cat "$TMP_DIR/load-align.txt")" == "0x4000" ]] || {
    echo "Every LOAD segment must use 16 KiB alignment; found:" >&2
    cat "$TMP_DIR/load-align.txt" >&2
    exit 4
}

cat > "$TMP_DIR/expected-exports.txt" <<'EXPORTS'
kmh_abi_version
kmh_attach_thread
kmh_call
kmh_chat_cancel
kmh_chat_poll
kmh_chat_start
kmh_chat_tool_result
kmh_create_isolate
kmh_detach_thread
kmh_free
kmh_init
kmh_last_error
kmh_shutdown
kmh_tear_down_isolate
EXPORTS
sort -o "$TMP_DIR/expected-exports.txt" "$TMP_DIR/expected-exports.txt"
cmp -s "$TMP_DIR/expected-exports.txt" "$TMP_DIR/actual-exports.txt" || {
    echo "Android harness public ABI mismatch:" >&2
    diff -u "$TMP_DIR/expected-exports.txt" "$TMP_DIR/actual-exports.txt" >&2 || true
    exit 4
}

awk '/\(NEEDED\)/ {name=$NF; gsub(/^\[/, "", name); gsub(/\]$/, "", name); print name}' \
    "$TMP_DIR/dynamic.txt" | sort -u > "$TMP_DIR/actual-needed.txt"
cat > "$TMP_DIR/expected-needed.txt" <<'NEEDED'
libc.so
libdl.so
liblog.so
libm.so
libz.so
NEEDED
sort -o "$TMP_DIR/expected-needed.txt" "$TMP_DIR/expected-needed.txt"
cmp -s "$TMP_DIR/expected-needed.txt" "$TMP_DIR/actual-needed.txt" || {
    echo "Unexpected DT_NEEDED closure for Android harness:" >&2
    diff -u "$TMP_DIR/expected-needed.txt" "$TMP_DIR/actual-needed.txt" >&2 || true
    exit 4
}

echo "Verified Android AArch64 mobile harness library: $LIBRARY"
