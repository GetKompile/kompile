#!/usr/bin/env bash
# Build kompile-reasoning-ios-arm64.xcframework (iphoneos arm64 + iphonesimulator arm64)
# using stock Oracle GraalVM 21 Native Image on Apple Silicon macOS (zero Gluon).
set -euo pipefail

fail() { echo "ERROR: $*" >&2; exit 1; }

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
GRAALVM_HOME="${GRAALVM_HOME:-${JAVA_HOME:-}}"
MAVEN_BIN="${MAVEN_BIN:-mvn}"
JOBS="${JOBS:-$(sysctl -n hw.ncpu 2>/dev/null || echo 3)}"
MIN_IOS="${MIN_IOS:-16.0}"
SHORT_VERSION="${SHORT_VERSION:-0.1.0}"
WORK_DIR="$SCRIPT_DIR/target/ios-aot-work"
OUTPUT_DIR="$SCRIPT_DIR/target/ios-aot"
NATIVE_IMAGE_MAX_HEAP="${SDX_NATIVE_IMAGE_MAX_HEAP:-10g}"

while [[ $# -gt 0 ]]; do
    case "$1" in
        --graalvm-home) GRAALVM_HOME="${2:?}"; shift 2 ;;
        --maven) MAVEN_BIN="${2:?}"; shift 2 ;;
        --jobs) JOBS="${2:?}"; shift 2 ;;
        --min-ios) MIN_IOS="${2:?}"; shift 2 ;;
        --short-version) SHORT_VERSION="${2:?}"; shift 2 ;;
        --work-dir) WORK_DIR="${2:?}"; shift 2 ;;
        --output-dir) OUTPUT_DIR="${2:?}"; shift 2 ;;
        *) fail "Unknown argument: $1" ;;
    esac
done

[[ "$(uname -s)" == "Darwin" && "$(uname -m)" == "arm64" ]] || \
    fail "build-ios-xcframework.sh requires Apple Silicon macOS (arm64)"
[[ -x "$GRAALVM_HOME/bin/native-image" ]] || fail "native-image not found in $GRAALVM_HOME"

mkdir -p "$WORK_DIR" "$OUTPUT_DIR"

CP_FILE="$WORK_DIR/graph-runtime.cp"
"$MAVEN_BIN" -B -ntp -q -DskipTests -f "$SCRIPT_DIR/pom.xml" \
    compile dependency:build-classpath \
    -DincludeScope=runtime \
    -DexcludeScope=provided \
    -Dmdep.includeScope=runtime \
    -Dmdep.excludeScope=provided \
    -Dmdep.outputFile="$CP_FILE"
[[ -s "$CP_FILE" ]] || fail "Failed to generate graph reasoning runtime classpath"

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
GRAPH_CP="$SCRIPT_DIR/target/classes:$FILTERED_CP"

GENERATED_DIR="$WORK_DIR/generated"
IMAGE_TMP="$WORK_DIR/native-image-tmp"
rm -rf "$GENERATED_DIR" "$IMAGE_TMP"
mkdir -p "$GENERATED_DIR" "$IMAGE_TMP"

"$GRAALVM_HOME/bin/native-image" \
    -J-Xmx"$NATIVE_IMAGE_MAX_HEAP" \
    -J-XX:+UseParallelGC \
    -J-XX:ActiveProcessorCount="$JOBS" \
    --shared --no-fallback \
    --initialize-at-build-time=org.slf4j \
    --exclude-config 'nd4j-.*\.jar' 'META-INF/native-image/.*' \
    --exclude-config 'javacpp.*\.jar' 'META-INF/native-image/.*' \
    -H:+UnlockExperimentalVMOptions \
    -H:NumberOfThreads="$JOBS" \
    -H:Name="$GENERATED_DIR/libkompile_reasoning_ios" \
    -H:+AddAllCharsets \
    -H:+ReportExceptionStackTraces \
    -H:+RemoveSaturatedTypeFlows \
    -H:+ExitAfterRelocatableImageWrite \
    -H:TempDirectory="$IMAGE_TMP" \
    -H:IncludeResources='META-INF/services/.*' \
    -H:IncludeResources='META-INF/native-image/.*' \
    --allow-incomplete-classpath \
    -H:-SpawnIsolates \
    -H:-UnlockExperimentalVMOptions \
    -cp "$GRAPH_CP"

shopt -s nullglob
GRAPH_OBJECTS=("$IMAGE_TMP"/SVM-*/libkompile_reasoning_ios.o)
shopt -u nullglob
[[ ${#GRAPH_OBJECTS[@]} -eq 1 ]] || \
    fail "Expected 1 GraalVM relocatable object under $IMAGE_TMP/SVM-*, found ${#GRAPH_OBJECTS[@]}"

bash "$SCRIPT_DIR/src/main/ios/package-ios-xcframework.sh" \
    --graalvm-home "$GRAALVM_HOME" \
    --object "${GRAPH_OBJECTS[0]}" \
    --framework-name "KompileReasoning" \
    --bundle-id "ai.kompile.reasoning" \
    --header "$SCRIPT_DIR/include/kompile_reasoning.h" \
    --exports-list "$SCRIPT_DIR/src/main/ios/kgr_ios_exports.txt" \
    --output-xcframework "$OUTPUT_DIR/kompile-reasoning-ios-arm64.xcframework" \
    --min-ios "$MIN_IOS" \
    --short-version "$SHORT_VERSION" \
    --work-dir "$WORK_DIR/xcframework"
