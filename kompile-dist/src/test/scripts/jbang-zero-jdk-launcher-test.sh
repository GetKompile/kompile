#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../../../.." && pwd)"
KOMPILE_SH="${REPO_ROOT}/kompile-dist/src/main/scripts/kompile.sh"
CHAT_SH="${REPO_ROOT}/kompile-dist/src/main/scripts/kompile-chat.sh"

TMP_ROOT="$(mktemp -d)"
trap 'rm -rf "${TMP_ROOT}"' EXIT

FAKE_DIST="${TMP_ROOT}/dist"
mkdir -p "${FAKE_DIST}/bin" "${FAKE_DIST}/lib"
cp "${KOMPILE_SH}" "${FAKE_DIST}/bin/kompile"
cp "${CHAT_SH}" "${FAKE_DIST}/bin/kompile-chat.sh"
chmod +x "${FAKE_DIST}/bin/kompile" "${FAKE_DIST}/bin/kompile-chat.sh"
touch "${FAKE_DIST}/lib/kompile-cli.jar" "${FAKE_DIST}/lib/kompile-chat-harness.jar"

# Minimal PATH containing only POSIX utilities (no java, no curl, no wget)
SAFE_PATH="${TMP_ROOT}/safe-bin"
mkdir -p "${SAFE_PATH}"
for tool in bash sh env dirname basename mkdir rm mv cp cat tr wc awk head sort find chmod mktemp uname od; do
    tpath="$(command -v "${tool}" 2>/dev/null || true)"
    if [ -n "${tpath}" ]; then
        ln -sf "${tpath}" "${SAFE_PATH}/${tool}"
    fi
done

# Helper: create a fake JDK bin/java that prints its own path and args
make_fake_jdk() {
    local jdk_home="$1"
    mkdir -p "${jdk_home}/bin"
    cat > "${jdk_home}/bin/java" <<'EOF'
#!/usr/bin/env bash
echo "FAKE_JAVA_BIN=$0"
echo "EXPORTED_KOMPILE_JAVA=${KOMPILE_JAVA:-}"
echo "ARGS=$*"
EOF
    chmod +x "${jdk_home}/bin/java"
}

echo "=== Case 1: Cached JBang JDK under ~/.kompile/runtime/jbang (zero fork) ==="
HOME_1="${TMP_ROOT}/home1"
make_fake_jdk "${HOME_1}/.kompile/runtime/jbang/cache/jdks/21"
OUT_1="$(env -i HOME="${HOME_1}" PATH="${SAFE_PATH}" "${FAKE_DIST}/bin/kompile" --version)"
case "${OUT_1}" in
    *"FAKE_JAVA_BIN=${HOME_1}/.kompile/runtime/jbang/cache/jdks/21/bin/java"*) ;;
    *) echo "FAIL Case 1 (kompile): unexpected output: ${OUT_1}" >&2; exit 1 ;;
esac
case "${OUT_1}" in
    *"EXPORTED_KOMPILE_JAVA=${HOME_1}/.kompile/runtime/jbang/cache/jdks/21/bin/java"*) ;;
    *) echo "FAIL Case 1 (KOMPILE_JAVA export): unexpected output: ${OUT_1}" >&2; exit 1 ;;
esac
OUT_1_CHAT="$(env -i HOME="${HOME_1}" PATH="${SAFE_PATH}" "${FAKE_DIST}/bin/kompile-chat.sh" --port 18081)"
case "${OUT_1_CHAT}" in
    *"FAKE_JAVA_BIN=${HOME_1}/.kompile/runtime/jbang/cache/jdks/21/bin/java"*) ;;
    *) echo "FAIL Case 1 (kompile-chat.sh): unexpected output: ${OUT_1_CHAT}" >&2; exit 1 ;;
esac
echo "PASS Case 1"

echo "=== Case 2: JBang CLI on PATH provisions JDK 21 on demand ==="
HOME_2="${TMP_ROOT}/home2"
JBANG_HOME_2="${TMP_ROOT}/jbang-jdk-21"
mkdir -p "${HOME_2}" "${TMP_ROOT}/jbang-bin"
cat > "${TMP_ROOT}/jbang-bin/jbang" <<EOF
#!/usr/bin/env bash
if [ "\$1" = "jdk" ] && [ "\$2" = "install" ]; then
    mkdir -p "${JBANG_HOME_2}/bin"
    cat > "${JBANG_HOME_2}/bin/java" <<'INNER'
#!/usr/bin/env bash
echo "FAKE_JAVA_BIN=\$0"
echo "EXPORTED_KOMPILE_JAVA=\${KOMPILE_JAVA:-}"
INNER
    chmod +x "${JBANG_HOME_2}/bin/java"
    exit 0
fi
if [ "\$1" = "jdk" ] && [ "\$2" = "home" ]; then
    if [ -x "${JBANG_HOME_2}/bin/java" ]; then
        echo "${JBANG_HOME_2}"
        exit 0
    fi
    exit 1
fi
exit 1
EOF
chmod +x "${TMP_ROOT}/jbang-bin/jbang"
OUT_2="$(env -i HOME="${HOME_2}" PATH="${TMP_ROOT}/jbang-bin:${SAFE_PATH}" "${FAKE_DIST}/bin/kompile" --version 2>/dev/null)"
case "${OUT_2}" in
    *"FAKE_JAVA_BIN=${JBANG_HOME_2}/bin/java"*) ;;
    *) echo "FAIL Case 2 (jbang jdk install): unexpected output: ${OUT_2}" >&2; exit 1 ;;
esac
echo "PASS Case 2"

echo "=== Case 3: KOMPILE_NO_AUTO_JAVA=1 fails closed without Java or JBang ==="
HOME_3="${TMP_ROOT}/home3"
mkdir -p "${HOME_3}"
set +e
ERR_3="$(env -i HOME="${HOME_3}" PATH="${SAFE_PATH}" KOMPILE_NO_AUTO_JAVA=1 "${FAKE_DIST}/bin/kompile" --version 2>&1)"
RC_3=$?
set -e
if [ "${RC_3}" -eq 0 ]; then
    echo "FAIL Case 3: expected non-zero exit without Java when KOMPILE_NO_AUTO_JAVA=1" >&2
    exit 1
fi
case "${ERR_3}" in
    *"no Java runtime found"*) ;;
    *) echo "FAIL Case 3: unexpected error message: ${ERR_3}" >&2; exit 1 ;;
esac
echo "PASS Case 3"

echo "ALL JBANG ZERO-JDK LAUNCHER TESTS PASSED"
