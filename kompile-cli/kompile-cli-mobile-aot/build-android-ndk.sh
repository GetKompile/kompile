#!/usr/bin/env bash
# Build libkompile_harness_android.so with stock Oracle GraalVM 21 Native Image and
# Android NDK r28b. Reuses the checked-in bionic/LabsJDK compatibility layer and cached
# support archives from kompile-graph-reasoning-local (zero Gluon).
set -euo pipefail

usage() {
    cat <<'USAGE'
Usage: build-android-ndk.sh [options]

Required environment or options:
  --android-ndk <dir>            Android NDK r28b root (28.1.13356709)
  --graalvm-home <dir>           Oracle GraalVM 21.0.10 / Native Image 23.1

Options:
  --maven <command>              Maven executable (default: /home/agibsonccc/dev-apps/mvn/bin/mvn or mvn)
  --android-api <level>          Android API level (default: 28, minimum: 28)
  --jobs <n>                     Parallel native build jobs (default: 2)
  --work-dir <dir>               Build/cache root under target/ (default: target/android-ndk-work)
  --reuse-support-if-present <d> Reuse cached bionic LabsJDK + SVM support archive dir
  --reuse-object <file>          Skip GraalVM compile and link/verify an existing AArch64 .o
  --offline                      Pass -o to Maven and require cached Graal/LabsJDK sources
USAGE
}

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
GRAPH_ANDROID_SUPPORT="$REPO_ROOT/kompile-app/kompile-data/kompile-graphs/kompile-graph-reasoning-local/src/main/android"
HARNESS_EXPORTS="$SCRIPT_DIR/src/main/android/kmh_android_exports.map"
HARNESS_COMPAT_C="$SCRIPT_DIR/src/main/android/kmh_android_compat.c"
ANDROID_NDK="${ANDROID_NDK:-${ANDROID_NDK_ROOT:-${ANDROID_NDK_HOME:-}}}"
GRAALVM_HOME="${GRAALVM_HOME:-}"
MAVEN_BIN="${MAVEN_BIN:-}"
if [[ -z "$MAVEN_BIN" ]]; then
    if [[ -x /home/agibsonccc/dev-apps/mvn/bin/mvn ]]; then
        MAVEN_BIN=/home/agibsonccc/dev-apps/mvn/bin/mvn
    else
        MAVEN_BIN=mvn
    fi
fi
ANDROID_API=28
JOBS="${JOBS:-$(getconf _NPROCESSORS_ONLN 2>/dev/null || nproc 2>/dev/null || echo 4)}"
WORK_DIR="$SCRIPT_DIR/target/android-ndk-work"
REUSE_SUPPORT=""
REUSE_OBJECT=""
OFFLINE=0

while [[ $# -gt 0 ]]; do
    case "$1" in
        --android-ndk) ANDROID_NDK="${2:?missing --android-ndk}"; shift 2 ;;
        --graalvm-home) GRAALVM_HOME="${2:?missing --graalvm-home}"; shift 2 ;;
        --maven) MAVEN_BIN="${2:?missing --maven}"; shift 2 ;;
        --android-api) ANDROID_API="${2:?missing --android-api}"; shift 2 ;;
        --jobs) JOBS="${2:?missing --jobs}"; shift 2 ;;
        --work-dir) WORK_DIR="${2:?missing --work-dir}"; shift 2 ;;
        --reuse-support-if-present) REUSE_SUPPORT="${2:?missing --reuse-support-if-present}"; shift 2 ;;
        --reuse-object) REUSE_OBJECT="${2:?missing --reuse-object}"; shift 2 ;;
        --offline) OFFLINE=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) echo "Unknown argument: $1" >&2; usage >&2; exit 2 ;;
    esac
done

fail() { echo "ERROR: $*" >&2; exit 1; }

[[ -d "$ANDROID_NDK" ]] || fail "Android NDK not found: $ANDROID_NDK"
[[ -x "$GRAALVM_HOME/bin/native-image" ]] || fail "native-image not found: $GRAALVM_HOME/bin/native-image"
[[ -d "$GRAPH_ANDROID_SUPPORT" ]] || fail "Shared Android AOT support dir missing: $GRAPH_ANDROID_SUPPORT"
[[ -f "$HARNESS_EXPORTS" ]] || fail "Export map missing: $HARNESS_EXPORTS"

NDK_HOST_TAG="${NDK_HOST_TAG:-linux-x86_64}"
TOOLCHAIN="$ANDROID_NDK/toolchains/llvm/prebuilt/$NDK_HOST_TAG/bin"
CLANG="$TOOLCHAIN/aarch64-linux-android${ANDROID_API}-clang"
LLVM_STRIP="$TOOLCHAIN/llvm-strip"
LLVM_READELF="$TOOLCHAIN/llvm-readelf"
[[ -x "$CLANG" ]] || fail "NDK clang not found: $CLANG"
[[ -x "$GRAPH_ANDROID_SUPPORT/ndk-compiler-wrapper.sh" ]] || fail "NDK compiler wrapper missing"
[[ -f "$HARNESS_COMPAT_C" ]] || fail "Android compat shim missing: $HARNESS_COMPAT_C"

mkdir -p "$WORK_DIR"
OUTPUT_ROOT="$SCRIPT_DIR/target/android-aot"
mkdir -p "$OUTPUT_ROOT/jni/arm64-v8a" "$OUTPUT_ROOT/include" "$OUTPUT_ROOT/metadata"

# 1. Locate or build Android LabsJDK + SVM bionic static archives
has_complete_bionic_support() {
    local dir="$1"
    for archive in libjava.a libnet.a libnio.a libzip.a libprefs.a libextnet.a libjvm.a liblibchelper.a; do
        [[ -s "$dir/$archive" ]] || return 1
    done
    return 0
}

GRAPH_MODULE="$REPO_ROOT/kompile-app/kompile-data/kompile-graphs/kompile-graph-reasoning-local"
GRAPH_WORK_DIR="$GRAPH_MODULE/target/android-ndk-aot"
SUPPORT_DIR="$REUSE_SUPPORT"
if [[ -z "$SUPPORT_DIR" ]]; then
    for candidate in \
        "$REPO_ROOT/kompile-chat-local/mobile/android/build/sdx-android-build/graph-aot-work/clibraries/bionic" \
        "$GRAPH_WORK_DIR/clibraries/bionic" \
        "$GRAPH_MODULE/target/android-ndk-work/clibraries/bionic" \
        "$WORK_DIR/clibraries/bionic"; do
        if has_complete_bionic_support "$candidate"; then
            SUPPORT_DIR="$candidate"
            break
        fi
    done
fi
if [[ -z "$SUPPORT_DIR" ]] || ! has_complete_bionic_support "$SUPPORT_DIR"; then
    echo "Building shared Android AArch64 LabsJDK + SVM support archives via graph-reasoning-local..."
    GRAPH_BUILD="$GRAPH_MODULE/build-android-ndk.sh"
    EXTRA_GRAPH=(--support-libraries-only --work-dir "$GRAPH_WORK_DIR")
    (( OFFLINE == 1 )) && EXTRA_GRAPH+=(--offline)
    bash "$GRAPH_BUILD" \
        --android-ndk "$ANDROID_NDK" \
        --graalvm-home "$GRAALVM_HOME" \
        --maven "$MAVEN_BIN" \
        --jobs "$JOBS" \
        "${EXTRA_GRAPH[@]}"
    SUPPORT_DIR="$GRAPH_WORK_DIR/clibraries/bionic"
fi
has_complete_bionic_support "$SUPPORT_DIR" || \
    fail "Missing Android bionic support archives in $SUPPORT_DIR"
echo "Using Android bionic support archives: $SUPPORT_DIR"

if [[ -n "$REUSE_OBJECT" ]]; then
    [[ -s "$REUSE_OBJECT" ]] || fail "Reused object not found: $REUSE_OBJECT"
    HARNESS_OBJECT="$REUSE_OBJECT"
    echo "Reusing prebuilt GraalVM AArch64 relocatable object: $HARNESS_OBJECT"
else
# 2. Resolve runtime classpath for kompile-cli-mobile-aot (never include provided GraalVM/SVM jars)
MVN_FLAGS=(-q -DskipTests)
(( OFFLINE == 1 )) && MVN_FLAGS+=(-o)
CP_FILE="$WORK_DIR/harness-runtime.cp"
"$MAVEN_BIN" "${MVN_FLAGS[@]}" -f "$SCRIPT_DIR/pom.xml" compile \
    dependency:build-classpath \
    -DincludeScope=runtime \
    -DexcludeScope=provided \
    -Dmdep.includeScope=runtime \
    -Dmdep.excludeScope=provided \
    -Dmdep.outputFile="$CP_FILE"
[[ -s "$CP_FILE" ]] || fail "Failed to build runtime classpath"
RAW_CP="$(<"$CP_FILE")"
FILTERED_CP=""
IFS=':' read -r -a CP_ENTRIES <<< "$RAW_CP"
for entry in "${CP_ENTRIES[@]}"; do
    [[ -n "$entry" ]] || continue
    case "$entry" in
        */org/graalvm/*) continue ;;
    esac
    if [[ -z "$FILTERED_CP" ]]; then
        FILTERED_CP="$entry"
    else
        FILTERED_CP="$FILTERED_CP:$entry"
    fi
done
HARNESS_CP="$SCRIPT_DIR/target/classes:$FILTERED_CP"

# 3. Stage private GraalVM tree with materialized linux-aarch64/bionic clibraries
STAGED_GRAAL="$WORK_DIR/graalvm-android"
if [[ ! -x "$STAGED_GRAAL/bin/native-image" ]]; then
    mkdir -p "$STAGED_GRAAL"
    cp -as "$GRAALVM_HOME"/. "$STAGED_GRAAL"/
    rm -f "$STAGED_GRAAL/bin/native-image"
    cp -L "$GRAALVM_HOME/bin/native-image" "$STAGED_GRAAL/bin/native-image"
    chmod +x "$STAGED_GRAAL/bin/native-image"
fi

STAGED_CLIB_ROOT="$STAGED_GRAAL/lib/svm/clibraries"
if [[ -e "$STAGED_CLIB_ROOT" ]]; then
    chmod -R u+w -- "$STAGED_CLIB_ROOT"
    rm -rf -- "$STAGED_CLIB_ROOT"
fi
mkdir -p -- "$(dirname -- "$STAGED_CLIB_ROOT")"
cp -a -- "$GRAALVM_HOME/lib/svm/clibraries" "$STAGED_CLIB_ROOT"
STAGED_CLIB="$STAGED_CLIB_ROOT/linux-aarch64/bionic"
mkdir -p -- "$STAGED_CLIB"
for archive in libjvm.a liblibchelper.a; do
    cp -f -- "$SUPPORT_DIR/$archive" "$STAGED_CLIB/$archive"
done
chmod -R a-w -- "$STAGED_CLIB_ROOT"

# Bake toolchain env vars into target-local compiler wrapper (GraalVM sanitizes child env)
COMPILER_WRAPPER="$WORK_DIR/ndk-compiler/gcc"
mkdir -p "$(dirname "$COMPILER_WRAPPER")"
{
    printf '#!/usr/bin/env bash\n'
    printf 'ANDROID_NDK=%q\n' "$ANDROID_NDK"
    printf 'ANDROID_API=%q\n' "$ANDROID_API"
    printf 'NDK_HOST_TAG=%q\n' "$NDK_HOST_TAG"
    printf 'QEMU_AARCH64=%q\n' "${QEMU_AARCH64:-qemu-aarch64-static}"
    tail -n +2 "$GRAPH_ANDROID_SUPPORT/ndk-compiler-wrapper.sh"
} > "$COMPILER_WRAPPER"
chmod +x "$COMPILER_WRAPPER"
ln -sfn gcc "$(dirname "$COMPILER_WRAPPER")/cc"

# 4. Generate bionic CAP cache (via qemu-aarch64-static) and emit relocatable AArch64 object
NATIVE_IMAGE_TMP_ROOT="${TMPDIR:-$WORK_DIR/tmp}"
mkdir -p "$NATIVE_IMAGE_TMP_ROOT"
CAP_MAX_HEAP="${MOBILE_HARNESS_CAP_MAX_HEAP:-10g}"
NATIVE_IMAGE_MAX_HEAP="${MOBILE_HARNESS_NATIVE_IMAGE_MAX_HEAP:-12g}"
CAP_CACHE="$WORK_DIR/capcache"
if [[ ! -s "$CAP_CACHE/AArch64LibCHelperDirectives.cap" ]]; then
    command -v "${QEMU_AARCH64:-qemu-aarch64-static}" >/dev/null 2>&1 || \
        fail "qemu-aarch64-static is required to generate the bionic CAP cache"
    mkdir -p "$CAP_CACHE"
    ANDROID_NDK="$ANDROID_NDK" ANDROID_API="$ANDROID_API" \
    QEMU_AARCH64="${QEMU_AARCH64:-qemu-aarch64-static}" \
    "$GRAALVM_HOME/bin/native-image" \
        -J-Xmx"$CAP_MAX_HEAP" \
        -J-Djava.io.tmpdir="$NATIVE_IMAGE_TMP_ROOT" \
        -J-XX:ActiveProcessorCount="$JOBS" \
        --shared --no-fallback \
        -H:+UnlockExperimentalVMOptions \
        -H:NumberOfThreads="$JOBS" \
        -H:Name="$WORK_DIR/cap-probe" \
        -H:CCompilerPath="$COMPILER_WRAPPER" \
        -H:+NewCAPCache -H:+UseCAPCache -H:+QueryIfNotInCAPCache \
        -H:+ExitAfterCAPCache \
        -H:CAPCacheDir="$CAP_CACHE" \
        -H:-SpawnIsolates \
        -Dsvm.targetArch=aarch64 \
        -H:TargetPlatform=linux-aarch64 \
        --libc=bionic \
        -H:CompilerBackend=lir \
        -H:-UnlockExperimentalVMOptions \
        -cp "$HARNESS_CP"
fi

IMAGE_CAP_CACHE="$WORK_DIR/image-capcache"
rm -rf "$IMAGE_CAP_CACHE"
cp -a "$CAP_CACHE" "$IMAGE_CAP_CACHE"
GENERATED_DIR="$WORK_DIR/generated"
IMAGE_TMP="$WORK_DIR/native-image-tmp"
rm -rf "$IMAGE_TMP" "$GENERATED_DIR"
mkdir -p "$IMAGE_TMP" "$GENERATED_DIR"

ANDROID_NDK="$ANDROID_NDK" ANDROID_API="$ANDROID_API" \
QEMU_AARCH64="${QEMU_AARCH64:-qemu-aarch64-static}" \
    "$STAGED_GRAAL/bin/native-image" \
    -J-Xmx"$NATIVE_IMAGE_MAX_HEAP" \
    -J-XX:+UseParallelGC \
    -J-Djava.io.tmpdir="$NATIVE_IMAGE_TMP_ROOT" \
    -J-XX:ActiveProcessorCount="$JOBS" \
    --shared --no-fallback \
    --enable-url-protocols=https,http \
    --initialize-at-build-time=org.slf4j \
    --exclude-config 'kompile-cli-main.*\.jar' 'META-INF/native-image/.*' \
    -H:+UnlockExperimentalVMOptions \
    -H:NumberOfThreads="$JOBS" \
    -H:Name="$GENERATED_DIR/libkompile_harness_android" \
    -H:CCompilerPath="$COMPILER_WRAPPER" \
    -H:CLibraryPath="$SUPPORT_DIR" \
    -H:+AddAllCharsets \
    -H:+ReportExceptionStackTraces \
    -H:+RemoveSaturatedTypeFlows \
    -H:+ExitAfterRelocatableImageWrite \
    -H:TempDirectory="$IMAGE_TMP" \
    -H:IncludeResources='META-INF/services/.*' \
    -H:IncludeResources='META-INF/native-image/.*' \
    -H:IncludeResources='ai/kompile/sdx/web/.*' \
    -H:IncludeResources='ai/kompile/.*\.json' \
    -H:IncludeResources='cli-agents\.json' \
    -H:IncludeResources='version\.properties' \
    -H:-SpawnIsolates \
    -Dsvm.targetArch=aarch64 \
    -H:TargetPlatform=linux-aarch64 \
    -H:+ForceNoROSectionRelocations \
    --libc=bionic \
    -H:+UseCAPCache \
    -H:CAPCacheDir="$IMAGE_CAP_CACHE" \
    -H:CompilerBackend=lir \
    -H:-UnlockExperimentalVMOptions \
    -cp "$HARNESS_CP"

shopt -s nullglob
HARNESS_OBJECTS=("$IMAGE_TMP"/SVM-*/libkompile_harness_android.o)
shopt -u nullglob
[[ ${#HARNESS_OBJECTS[@]} -eq 1 ]] || fail "Expected 1 relocatable object under $IMAGE_TMP/SVM-*, found ${#HARNESS_OBJECTS[@]}"
HARNESS_OBJECT="${HARNESS_OBJECTS[0]}"
fi
"$LLVM_READELF" -h "$HARNESS_OBJECT" | grep -q 'Machine:.*AArch64' || fail "Relocatable object is not AArch64"

# 5. Link, harden, 16 KiB align, version-script, and strip final Android shared library
COMPAT_OBJ="$WORK_DIR/kmh_android_compat.o"
"$CLANG" -c -fPIC -O2 -Wall -Wextra -o "$COMPAT_OBJ" "$HARNESS_COMPAT_C"

UNSTRIPPED="$WORK_DIR/libkompile_harness_android.unstripped.so"
FINAL_SO="$OUTPUT_ROOT/jni/arm64-v8a/libkompile_harness_android.so"

"$CLANG" -shared \
    -o "$UNSTRIPPED" \
    "$HARNESS_OBJECT" \
    "$COMPAT_OBJ" \
    -Wl,--start-group \
        "$SUPPORT_DIR/libjvm.a" \
        "$SUPPORT_DIR/liblibchelper.a" \
        "$SUPPORT_DIR/libjava.a" \
        "$SUPPORT_DIR/libnet.a" \
        "$SUPPORT_DIR/libnio.a" \
        "$SUPPORT_DIR/libzip.a" \
        "$SUPPORT_DIR/libprefs.a" \
        "$SUPPORT_DIR/libextnet.a" \
    -Wl,--end-group \
    -ldl -lz -lm -llog \
    -Wl,--no-undefined \
    -Wl,--gc-sections \
    -Wl,--build-id=sha1 \
    -Wl,-z,relro,-z,now \
    -Wl,-z,max-page-size=16384 \
    -Wl,-z,common-page-size=16384 \
    -Wl,-soname,libkompile_harness_android.so \
    -Wl,--version-script="$HARNESS_EXPORTS"

"$LLVM_STRIP" --strip-unneeded -o "$FINAL_SO" "$UNSTRIPPED"

cp "$SCRIPT_DIR/include/kompile_harness.h" "$OUTPUT_ROOT/include/kompile_harness.h"
cat > "$OUTPUT_ROOT/metadata/build.properties" <<PROPS
abi=arm64-v8a
androidApi=${ANDROID_API}
library=jni/arm64-v8a/libkompile_harness_android.so
header=include/kompile_harness.h
abiVersion=1
PROPS

bash "$SCRIPT_DIR/verify-android-ndk.sh" --library "$FINAL_SO" --android-ndk "$ANDROID_NDK"
echo "Built and verified Android AOT mobile harness: $FINAL_SO"
