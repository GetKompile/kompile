#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../../../.." && pwd)"
KOMPILE_SH="${REPO_ROOT}/kompile-dist/src/main/scripts/kompile.sh"
KOMPILE_CMD="${REPO_ROOT}/kompile-dist/src/main/scripts/kompile.cmd"

TMP_ROOT="$(mktemp -d)"
trap 'rm -rf "${TMP_ROOT}"' EXIT

FAKE_DIST="${TMP_ROOT}/dist"
mkdir -p "${FAKE_DIST}/bin" "${FAKE_DIST}/lib"
cp "${KOMPILE_SH}" "${FAKE_DIST}/bin/kompile"
chmod +x "${FAKE_DIST}/bin/kompile"
touch "${FAKE_DIST}/lib/kompile-cli.jar"

FAKE_JDK="${TMP_ROOT}/jdk"
mkdir -p "${FAKE_JDK}/bin"
cat > "${FAKE_JDK}/bin/java" <<'EOF'
#!/usr/bin/env bash
printf 'ARGS=%s\n' "$*"
EOF
chmod +x "${FAKE_JDK}/bin/java"

echo "=== Case 1: No extension JARs uses -jar fast path ==="
HOME_1="${TMP_ROOT}/home1"
mkdir -p "${HOME_1}"
OUT_1="$(HOME="${HOME_1}" KOMPILE_JAVA="${FAKE_JDK}/bin/java" KOMPILE_CLI_CDS=0 "${FAKE_DIST}/bin/kompile" extension)"
case "${OUT_1}" in
    *"-jar ${FAKE_DIST}/lib/kompile-cli.jar extension"*) ;;
    *) echo "FAIL Case 1: unexpected output: ${OUT_1}" >&2; exit 1 ;;
esac
echo "PASS Case 1"

echo "=== Case 2: Drop-in user JAR under ~/.kompile/extensions/jars/ switches to -cp ==="
HOME_2="${TMP_ROOT}/home2"
mkdir -p "${HOME_2}/.kompile/extensions/jars"
touch "${HOME_2}/.kompile/extensions/jars/acme-ext-1.0.jar"
OUT_2="$(HOME="${HOME_2}" KOMPILE_JAVA="${FAKE_JDK}/bin/java" KOMPILE_CLI_CDS=0 "${FAKE_DIST}/bin/kompile" extension)"
EXPECTED_CP_2="${FAKE_DIST}/lib/kompile-cli.jar:${HOME_2}/.kompile/extensions/jars/acme-ext-1.0.jar"
case "${OUT_2}" in
    *"-cp ${EXPECTED_CP_2} ai.kompile.cli.main.MainCommand extension"*) ;;
    *) echo "FAIL Case 2: unexpected output: ${OUT_2}" >&2; exit 1 ;;
esac
echo "PASS Case 2"

echo "=== Case 3: Combines local-runtime + dist/lib/extensions + user extensions/jars ==="
HOME_3="${TMP_ROOT}/home3"
mkdir -p "${FAKE_DIST}/lib/extensions" "${HOME_3}/.kompile/extensions/jars"
touch "${FAKE_DIST}/lib/kompile-local-runtime.jar"
touch "${FAKE_DIST}/lib/extensions/01-dist-ext.jar"
touch "${HOME_3}/.kompile/extensions/jars/02-user-ext.jar"
OUT_3="$(HOME="${HOME_3}" KOMPILE_JAVA="${FAKE_JDK}/bin/java" KOMPILE_CLI_CDS=0 "${FAKE_DIST}/bin/kompile" extension)"
EXPECTED_CP_3="${FAKE_DIST}/lib/kompile-cli.jar:${FAKE_DIST}/lib/kompile-local-runtime.jar:${FAKE_DIST}/lib/extensions/01-dist-ext.jar:${HOME_3}/.kompile/extensions/jars/02-user-ext.jar"
case "${OUT_3}" in
    *"-cp ${EXPECTED_CP_3} ai.kompile.cli.main.MainCommand extension"*) ;;
    *) echo "FAIL Case 3: unexpected output: ${OUT_3}" >&2; exit 1 ;;
esac
echo "PASS Case 3"

echo "=== Case 4: KOMPILE_NO_EXTENSION_JARS=1 bypasses drop-in JARs ==="
rm -f "${FAKE_DIST}/lib/kompile-local-runtime.jar"
OUT_4="$(HOME="${HOME_3}" KOMPILE_JAVA="${FAKE_JDK}/bin/java" KOMPILE_CLI_CDS=0 KOMPILE_NO_EXTENSION_JARS=1 "${FAKE_DIST}/bin/kompile" extension)"
case "${OUT_4}" in
    *"-jar ${FAKE_DIST}/lib/kompile-cli.jar extension"*) ;;
    *) echo "FAIL Case 4: unexpected output: ${OUT_4}" >&2; exit 1 ;;
esac
echo "PASS Case 4"

echo "=== Case 5: kompile extension remove bypasses drop-in JARs for safe recovery ==="
OUT_5="$(HOME="${HOME_3}" KOMPILE_JAVA="${FAKE_JDK}/bin/java" KOMPILE_CLI_CDS=0 "${FAKE_DIST}/bin/kompile" extension remove broken-ext)"
case "${OUT_5}" in
    *"-jar ${FAKE_DIST}/lib/kompile-cli.jar extension remove broken-ext"*) ;;
    *) echo "FAIL Case 5: unexpected output: ${OUT_5}" >&2; exit 1 ;;
esac
echo "PASS Case 5"

echo "=== Case 6: kompile.cmd carries matching Windows drop-in JAR wiring ==="
CMD_CONTENT="$(<"${KOMPILE_CMD}")"
for token in 'lib\extensions' 'extensions\jars' 'KOMPILE_NO_EXTENSION_JARS' 'EXTRA_CP' 'ai.kompile.cli.main.MainCommand'; do
    case "${CMD_CONTENT}" in
        *"${token}"*) ;;
        *) echo "FAIL Case 6: kompile.cmd missing expected token: ${token}" >&2; exit 1 ;;
    esac
done
echo "PASS Case 6"

echo "=== Case 7: Windows .cmd wrappers avoid backslash-escaped quotes and unbalanced cmd.exe blocks ==="
for cmd_file in "${KOMPILE_CMD}" "${REPO_ROOT}/kompile-dist/src/main/scripts/kompile-chat.cmd"; do
    cmd_text="$(<"${cmd_file}")"
    case "${cmd_text}" in
        *'\"'*)
            echo "FAIL Case 7: ${cmd_file} contains '\\\"' which cmd.exe parses as closing quote (breaks if (...) blocks with '} was unexpected at this time.')" >&2
            exit 1
            ;;
    esac
    case "${cmd_text}" in
        *':jbang_bootstrap'*'& ([scriptblock]::Create((irm https://ps.jbang.dev)))'*) ;;
        *)
            echo "FAIL Case 7: ${cmd_file} missing safe flat :jbang_bootstrap PowerShell invocation" >&2
            exit 1
            ;;
    esac
done
echo "PASS Case 7"

echo "ALL EXTENSION JAR LAUNCHER TESTS PASSED"
