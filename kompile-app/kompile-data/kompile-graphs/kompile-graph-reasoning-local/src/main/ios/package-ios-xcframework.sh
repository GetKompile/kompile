#!/usr/bin/env bash
# Package a stock Oracle GraalVM 21 darwin-aarch64 relocatable object (.o) into a
# dual-slice (iphoneos arm64 + iphonesimulator arm64) dynamic .xcframework (zero Gluon).
#
# Each framework exports ONLY its explicit C ABI symbol list via -exported_symbols_list
# so multiple GraalVM AOT frameworks (KompileReasoning + KompileHarness) link and run
# side-by-side inside the same iOS app with zero symbol collisions.
set -euo pipefail

fail() { echo "ERROR: $*" >&2; exit 1; }

GRAALVM_HOME="${GRAALVM_HOME:-${JAVA_HOME:-}}"
OBJECT_FILE=""
FRAMEWORK_NAME=""
BUNDLE_ID=""
HEADER_FILE=""
EXPORTS_LIST=""
OUTPUT_XCFRAMEWORK=""
MIN_IOS="16.0"
SHORT_VERSION="0.1.0"
WORK_DIR=""

while [[ $# -gt 0 ]]; do
    case "$1" in
        --graalvm-home) GRAALVM_HOME="${2:?}"; shift 2 ;;
        --object) OBJECT_FILE="${2:?}"; shift 2 ;;
        --framework-name) FRAMEWORK_NAME="${2:?}"; shift 2 ;;
        --bundle-id) BUNDLE_ID="${2:?}"; shift 2 ;;
        --header) HEADER_FILE="${2:?}"; shift 2 ;;
        --exports-list) EXPORTS_LIST="${2:?}"; shift 2 ;;
        --output-xcframework) OUTPUT_XCFRAMEWORK="${2:?}"; shift 2 ;;
        --min-ios) MIN_IOS="${2:?}"; shift 2 ;;
        --short-version) SHORT_VERSION="${2:?}"; shift 2 ;;
        --work-dir) WORK_DIR="${2:?}"; shift 2 ;;
        *) fail "Unknown argument: $1" ;;
    esac
done

[[ "$(uname -s)" == "Darwin" ]] || fail "iOS XCFramework packaging requires macOS with Xcode"
[[ -d "$GRAALVM_HOME" ]] || fail "GRAALVM_HOME not found: $GRAALVM_HOME"
[[ -s "$OBJECT_FILE" ]] || fail "Relocatable object not found: $OBJECT_FILE"
[[ -n "$FRAMEWORK_NAME" ]] || fail "--framework-name is required"
[[ -n "$BUNDLE_ID" ]] || fail "--bundle-id is required"
[[ -s "$HEADER_FILE" ]] || fail "Public C header not found: $HEADER_FILE"
[[ -s "$EXPORTS_LIST" ]] || fail "Exported symbols list not found: $EXPORTS_LIST"
[[ -n "$OUTPUT_XCFRAMEWORK" ]] || fail "--output-xcframework is required"
[[ -n "$WORK_DIR" ]] || WORK_DIR="$(dirname "$OUTPUT_XCFRAMEWORK")/ios-xcframework-work"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
IOS_COMPAT_M="$SCRIPT_DIR/ios_compat.m"
[[ -s "$IOS_COMPAT_M" ]] || fail "iOS compatibility shim missing: $IOS_COMPAT_M"

mkdir -p "$WORK_DIR"

# Discover GraalVM 21 darwin-aarch64 SVM + JDK static archives
SVM_CLIB_DIR="$GRAALVM_HOME/lib/svm/clibraries/darwin-aarch64"
[[ -d "$SVM_CLIB_DIR" ]] || fail "Missing GraalVM darwin-aarch64 clibraries: $SVM_CLIB_DIR"

JDK_STATIC_DIR=""
for candidate in \
    "$GRAALVM_HOME/lib/static/darwin-aarch64" \
    "$GRAALVM_HOME/lib/static" \
    "$GRAALVM_HOME/lib"; do
    if [[ -s "$candidate/libjava.a" ]]; then
        JDK_STATIC_DIR="$candidate"
        break
    fi
done
[[ -n "$JDK_STATIC_DIR" ]] || fail "Could not locate GraalVM static JDK archives (libjava.a) under $GRAALVM_HOME/lib"

SOURCE_ARCHIVES=()
for archive in "$SVM_CLIB_DIR"/*.a; do
    [[ -s "$archive" ]] || continue
    SOURCE_ARCHIVES+=("$archive")
done
for name in libjava.a libnet.a libnio.a libzip.a libprefs.a libextnet.a libfdlibm.a libverify.a; do
    if [[ -s "$JDK_STATIC_DIR/$name" ]]; then
        SOURCE_ARCHIVES+=("$JDK_STATIC_DIR/$name")
    fi
done
[[ ${#SOURCE_ARCHIVES[@]} -ge 6 ]] || fail "Too few GraalVM darwin-aarch64 static archives discovered (${#SOURCE_ARCHIVES[@]})"

echo "Discovered ${#SOURCE_ARCHIVES[@]} GraalVM darwin-aarch64 static archives:"
printf '  %s\n' "${SOURCE_ARCHIVES[@]}"

retarget_object() {
    local src_obj="$1"
    local dst_obj="$2"
    local vtool_platform="$3"
    local sdk_ver="$4"

    # Prefer in-place LC_BUILD_VERSION patching (requires zero extra Mach-O header
    # padding, unlike vtool which fails with "not enough space to hold load commands"
    # on tightly packed arm64 .o files such as foundation.o). Fall back to xcrun vtool
    # only when an object has no existing LC_BUILD_VERSION command.
    if python3 - "$src_obj" "$dst_obj" "$vtool_platform" "$MIN_IOS" "$sdk_ver" <<'PY'
import shutil, struct, sys

src, dst, plat_name, min_os, sdk_ver = sys.argv[1:6]
plat_map = {"ios": 2, "2": 2, "ios-simulator": 7, "iossimulator": 7, "7": 7}
plat = plat_map[plat_name]

def pack_ver(v):
    parts = [int(p) for p in v.split(".")]
    while len(parts) < 3:
        parts.append(0)
    return (parts[0] << 16) | (parts[1] << 8) | parts[2]

minos_u32 = pack_ver(min_os)
sdk_u32 = pack_ver(sdk_ver)

if src != dst:
    shutil.copyfile(src, dst)

with open(dst, "r+b") as f:
    hdr = f.read(32)
    if len(hdr) < 32:
        sys.exit(2)
    magic, cputype, cpusubtype, filetype, ncmds, sizeofcmds, flags, reserved = struct.unpack("<IIIIIIII", hdr)
    if magic != 0xFEEDFACF:
        sys.exit(2)
    offset = 32
    patched = False
    for _ in range(ncmds):
        f.seek(offset)
        lc = f.read(8)
        if len(lc) < 8:
            break
        cmd, cmdsize = struct.unpack("<II", lc)
        if cmd == 0x32 and cmdsize >= 24:  # LC_BUILD_VERSION
            f.seek(offset + 8)
            f.write(struct.pack("<III", plat, minos_u32, sdk_u32))
            patched = True
            break
        offset += cmdsize
    if not patched:
        sys.exit(3)
PY
    then
        return 0
    fi
    xcrun vtool -set-build-version "$vtool_platform" "$MIN_IOS" "$sdk_ver" -replace -output "$dst_obj" "$src_obj"
}

retarget_archive() {
    local src_a="$1"
    local dst_a="$2"
    local vtool_platform="$3"
    local sdk_ver="$4"
    local scratch="$5"
    rm -rf "$scratch"
    mkdir -p "$scratch"
    (
        cd "$scratch"
        xcrun ar x "$src_a"
        rm -f "__.SYMDEF"*
        shopt -s nullglob
        local objs=(*.o)
        shopt -u nullglob
        if [[ ${#objs[@]} -eq 0 ]]; then
            cp "$src_a" "$dst_a"
            exit 0
        fi
        for obj in "${objs[@]}"; do
            retarget_object "$obj" "$obj" "$vtool_platform" "$sdk_ver"
        done
        xcrun libtool -static -no_warning_for_no_symbols -o "$dst_a" "${objs[@]}"
    )
}

build_slice() {
    local sdk_name="$1"           # iphoneos or iphonesimulator
    local vtool_platform="$2"     # ios or iossimulator
    local min_flag="$3"           # -miphoneos-version-min=... or -mios-simulator-version-min=...
    local plist_platform="$4"     # iPhoneOS or iPhoneSimulator
    local expected_platform="$5"  # IOS or IOSSIMULATOR
    local slice_work="$WORK_DIR/$sdk_name"
    local fw_dir="$slice_work/${FRAMEWORK_NAME}.framework"

    rm -rf "$slice_work"
    mkdir -p "$fw_dir/Headers" "$fw_dir/Modules" "$slice_work/archives"

    local sdk_path sdk_ver
    sdk_path="$(xcrun --sdk "$sdk_name" --show-sdk-path)"
    sdk_ver="$(xcrun --sdk "$sdk_name" --show-sdk-version)"
    echo "=== Building ${FRAMEWORK_NAME}.framework slice: ${sdk_name} (SDK ${sdk_ver}, min iOS ${MIN_IOS}) ==="

    local slice_obj="$slice_work/graal_image.o"
    retarget_object "$OBJECT_FILE" "$slice_obj" "$vtool_platform" "$sdk_ver"

    local compat_obj="$slice_work/ios_compat.o"
    xcrun --sdk "$sdk_name" clang \
        -arch arm64 \
        -isysroot "$sdk_path" \
        "$min_flag" \
        -fobjc-arc \
        -fPIC \
        -O2 \
        -Wall -Wextra \
        -c "$IOS_COMPAT_M" \
        -o "$compat_obj"

    local retargeted_archives=()
    for src_a in "${SOURCE_ARCHIVES[@]}"; do
        local base
        base="$(basename "$src_a")"
        local dst_a="$slice_work/archives/$base"
        retarget_archive "$src_a" "$dst_a" "$vtool_platform" "$sdk_ver" "$slice_work/extract/${base%.a}"
        retargeted_archives+=("$dst_a")
    done

    local fw_bin="$fw_dir/$FRAMEWORK_NAME"
    xcrun --sdk "$sdk_name" clang \
        -arch arm64 \
        -isysroot "$sdk_path" \
        "$min_flag" \
        -dynamiclib \
        -install_name "@rpath/${FRAMEWORK_NAME}.framework/${FRAMEWORK_NAME}" \
        -Wl,-exported_symbols_list,"$EXPORTS_LIST" \
        -Wl,-dead_strip \
        -o "$fw_bin" \
        "$slice_obj" \
        "$compat_obj" \
        "${retargeted_archives[@]}" \
        -framework Foundation \
        -framework CoreFoundation \
        -framework CFNetwork \
        -framework Security \
        -lz -liconv -lm -lc++

    xcrun strip -x "$fw_bin"

    # Populate Headers, module.modulemap, and Info.plist
    local header_base
    header_base="$(basename "$HEADER_FILE")"
    cp "$HEADER_FILE" "$fw_dir/Headers/$header_base"
    cat > "$fw_dir/Modules/module.modulemap" <<MAP
framework module ${FRAMEWORK_NAME} {
    header "${header_base}"
    export *
}
MAP
    cat > "$fw_dir/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleDevelopmentRegion</key>
    <string>en</string>
    <key>CFBundleExecutable</key>
    <string>${FRAMEWORK_NAME}</string>
    <key>CFBundleIdentifier</key>
    <string>${BUNDLE_ID}</string>
    <key>CFBundleInfoDictionaryVersion</key>
    <string>6.0</string>
    <key>CFBundleName</key>
    <string>${FRAMEWORK_NAME}</string>
    <key>CFBundlePackageType</key>
    <string>FMWK</string>
    <key>CFBundleShortVersionString</key>
    <string>${SHORT_VERSION}</string>
    <key>CFBundleVersion</key>
    <string>1</string>
    <key>MinimumOSVersion</key>
    <string>${MIN_IOS}</string>
    <key>CFBundleSupportedPlatforms</key>
    <array>
        <string>${plist_platform}</string>
    </array>
</dict>
</plist>
PLIST

    # Strict fail-closed verification of Mach-O platform, dylib deps, and exported symbols
    local build_info
    build_info="$(xcrun vtool -show-build "$fw_bin")"
    echo "$build_info"
    grep -Eq "platform ${expected_platform}\b" <<< "$build_info" || \
        fail "Expected Mach-O platform ${expected_platform} in $fw_bin"

    local otool_deps
    otool_deps="$(xcrun otool -L "$fw_bin")"
    echo "$otool_deps"
    if grep -Eq 'Cocoa|AppKit|JavaRuntimeSupport|CoreServices|ApplicationServices|SystemConfiguration|/opt/homebrew|/usr/local' <<< "$otool_deps"; then
        fail "Forbidden macOS/host dylib dependency detected in $fw_bin"
    fi

    local expected_sorted actual_sorted
    expected_sorted="$(grep -v '^[[:space:]]*$' "$EXPORTS_LIST" | sort -u)"
    actual_sorted="$(xcrun nm -gUj "$fw_bin" | sort -u)"
    if [[ "$expected_sorted" != "$actual_sorted" ]]; then
        echo "Expected exported symbols:" >&2
        echo "$expected_sorted" >&2
        echo "Actual exported symbols:" >&2
        echo "$actual_sorted" >&2
        fail "Exported symbol mismatch in $fw_bin"
    fi
    echo "Verified ${FRAMEWORK_NAME}.framework (${sdk_name}): exact ABI symbols, clean iOS link closure."
}

build_slice "iphoneos" "2" "-miphoneos-version-min=${MIN_IOS}" "iPhoneOS" "IOS"
build_slice "iphonesimulator" "7" "-mios-simulator-version-min=${MIN_IOS}" "iPhoneSimulator" "IOSSIMULATOR"

rm -rf "$OUTPUT_XCFRAMEWORK"
mkdir -p "$(dirname "$OUTPUT_XCFRAMEWORK")"
xcodebuild -create-xcframework \
    -framework "$WORK_DIR/iphoneos/${FRAMEWORK_NAME}.framework" \
    -framework "$WORK_DIR/iphonesimulator/${FRAMEWORK_NAME}.framework" \
    -output "$OUTPUT_XCFRAMEWORK"

test -f "$OUTPUT_XCFRAMEWORK/Info.plist"
echo "Built and verified dual-slice iOS XCFramework: $OUTPUT_XCFRAMEWORK"
