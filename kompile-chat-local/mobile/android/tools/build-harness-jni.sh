#!/usr/bin/env bash
# Compile libjnikompile_harness.so linking against libkompile_harness_android.so (arm64-v8a).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ANDROID_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$ANDROID_ROOT/../../.." && pwd)"
HARNESS_MODULE="$REPO_ROOT/kompile-cli/kompile-cli-mobile-aot"
ANDROID_NDK="${ANDROID_NDK_ROOT:-${ANDROID_NDK_HOME:-}}"
ANDROID_API=28
HARNESS_LIBRARY=""
HARNESS_HEADER=""
OUTPUT_DIR="$ANDROID_ROOT/app/src/main/jniLibs/arm64-v8a"

while [[ $# -gt 0 ]]; do
    case "$1" in
        --android-ndk) ANDROID_NDK="$2"; shift 2 ;;
        --android-api) ANDROID_API="$2"; shift 2 ;;
        --harness-library) HARNESS_LIBRARY="$2"; shift 2 ;;
        --harness-header) HARNESS_HEADER="$2"; shift 2 ;;
        --output-dir) OUTPUT_DIR="$2"; shift 2 ;;
        *) echo "Unknown argument: $1" >&2; exit 2 ;;
    esac
done

[[ -n "$ANDROID_NDK" ]] || { echo "--android-ndk is required" >&2; exit 2; }
[[ -n "$HARNESS_LIBRARY" ]] || HARNESS_LIBRARY="$HARNESS_MODULE/target/android-aot/jni/arm64-v8a/libkompile_harness_android.so"
[[ -n "$HARNESS_HEADER" ]] || HARNESS_HEADER="$HARNESS_MODULE/include/kompile_harness.h"
[[ -s "$HARNESS_LIBRARY" ]] || { echo "Missing libkompile_harness_android.so: $HARNESS_LIBRARY" >&2; exit 3; }
[[ -s "$HARNESS_HEADER" ]] || { echo "Missing kompile_harness.h: $HARNESS_HEADER" >&2; exit 3; }

TOOLCHAIN="$ANDROID_NDK/toolchains/llvm/prebuilt/${NDK_HOST_TAG:-linux-x86_64}/bin"
CLANGXX="$TOOLCHAIN/aarch64-linux-android${ANDROID_API}-clang++"
[[ -x "$CLANGXX" ]] || { echo "Missing clang++: $CLANGXX" >&2; exit 3; }

mkdir -p "$OUTPUT_DIR"
cp -f "$HARNESS_LIBRARY" "$OUTPUT_DIR/libkompile_harness_android.so"

"$CLANGXX" \
    -shared -fPIC -O2 -std=c++17 -DANDROID \
    -Wl,--no-undefined -Wl,--build-id=sha1 \
    -Wl,-z,relro,-z,now -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
    -Wl,-soname,libjnikompile_harness.so \
    -I"$(dirname "$HARNESS_HEADER")" \
    "$ANDROID_ROOT/app/src/main/cpp/kompile_harness_android_jni.cpp" \
    "$OUTPUT_DIR/libkompile_harness_android.so" \
    -o "$OUTPUT_DIR/libjnikompile_harness.so" \
    -llog -ldl -lm

echo "Built Android mobile harness JNI bridge: $OUTPUT_DIR/libjnikompile_harness.so"
