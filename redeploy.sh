#!/usr/bin/env bash
# ──────────────────────────────────────────────────────────────────────────────
# Kompile Redeploy — one entry point
#
#   ./redeploy.sh                          # installed lane, CLI jars only
#   ./redeploy.sh cuda-12.9                # switch lane, CLI jars only
#   ./redeploy.sh --harness                # fast slim backend-agnostic CLI harness only
#   ./redeploy.sh --harness --chat-harness # slim CLI harness + slim chat webapp (no ND4J)
#   ./redeploy.sh --local-runtime          # backend-coupled local runtime companion jar
#   ./redeploy.sh --contextual-intelligence # standalone Graphs, Ontologies & Reasoning app (:8083)
#   ./redeploy.sh --coding-tools            # standalone Coding Tools PR/Diff Reviewer app (:8084)
#   ./redeploy.sh --kourier                 # standalone Kourier Scheduling & Shared Inbox app (:8085)
#   ./redeploy.sh --model-staging           # standalone Model Staging service & UI (:8090)
#   ./redeploy.sh --chat --serving         # installed lane, add chat/serving
#   ./redeploy.sh --all                    # cli + chat + serving
#   ./redeploy.sh --check                  # dry-run: show plan, build nothing
#   ./redeploy.sh --skip-build             # deploy from existing target/ jars
#   ./redeploy.sh -Dtest=FooTest           # run focused tests instead of skipping them
#
# WHAT IT DOES
# 1. Selects the lane: explicit backend argument, else reads
#    ~/.kompile/.dist-info.json (backendProfile), else cpu.
# 2. Builds ONLY the reactor modules that back the requested jars (-pl … -am),
#    producing shaded/exec artifacts in target/ — no dist archive, no ~/.m2
#    classified-zip accumulation, no native images, no jlink runtime.
# 3. Validates each artifact (zip integrity, Main-Class + third-party deps for
#    the CLI uber jar, exact backend lane inside the jar) and refuses to touch
#    the install on any mismatch.
# 4. Atomically swaps each jar (same-dir temp + rename(2)); the rename is what
#    lets running sessions keep the old inode and stay alive. The outgoing jar
#    is kept as a hard link under ~/.kompile/backups/lib (no copy, and never in
#    RAM-backed /tmp); only the newest KOMPILE_REDEPLOY_KEEP_BACKUPS (default 1)
#    per jar are retained, 0 disables backups.
# 5. Purges ~/.kompile/lib/.boot-inf-extracted (stale subprocess classpaths go
#    silently stale after a jar swap — AGENTS.md runtime rule).
# 6. Runs `kompile doctor` for a post-install health summary.
#
# SCOPE
# Jar tier only. Native images and full-distribution builds stay with
# build-dist.sh + install.sh (see /kompile-dist-setup).
# ──────────────────────────────────────────────────────────────────────────────
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "${SCRIPT_DIR}" && pwd)"

# Platform classifier (same convention as build-dist.sh).
case "$(uname -s)" in
    Linux*)  OS="linux" ;;
    Darwin*) OS="macosx" ;;
    *)       OS="windows" ;;
esac
case "$(uname -m)" in
    x86_64|amd64)   ARCH="x86_64" ;;
    aarch64|arm64)  ARCH="arm64" ;;
    *)              ARCH="$(uname -m)" ;;
esac
PLATFORM="${OS}-${ARCH}"

# ── Defaults ─────────────────────────────────────────────────────────────────

MVN="${MVN:-${HOME}/dev-apps/mvn/bin/mvn}"
INSTALL_DIR="${KOMPILE_INSTALL_DIR:-${HOME}/.kompile}"
BACKUP_DIR="${INSTALL_DIR}/backups/lib"
KEEP_BACKUPS="${KOMPILE_REDEPLOY_KEEP_BACKUPS:-1}"
BACKEND_ARG=""
DO_CLI=true
EXPLICIT_SCOPE=false
DO_HARNESS=false
DO_CHAT_HARNESS=false
DO_LOCAL_RUNTIME=false
DO_CONTEXTUAL_INTELLIGENCE=false
DO_CODING_TOOLS=false
DO_KOURIER=false
DO_MODEL_STAGING=false
DO_CHAT=false
DO_SERVING=false
SKIP_BUILD=false
DRY_RUN=false
ALLOW_LANE_SWITCH=false
EXTRA_MVN_ARGS=()
DIST_INFO="${INSTALL_DIR}/.dist-info.json"

usage() {
    grep '^#   ' "$0" | cut -c6- || true
    exit "${1:-0}"
}

# ── Argument parsing ─────────────────────────────────────────────────────────

while [ $# -gt 0 ]; do
    case "$1" in
        --cli)           DO_CLI=true; EXPLICIT_SCOPE=true; shift ;;
        --harness)       DO_HARNESS=true; if [ "${EXPLICIT_SCOPE}" = false ]; then DO_CLI=false; fi; EXPLICIT_SCOPE=true; shift ;;
        --chat-harness)  DO_CHAT_HARNESS=true; if [ "${EXPLICIT_SCOPE}" = false ]; then DO_CLI=false; fi; EXPLICIT_SCOPE=true; shift ;;
        --local-runtime) DO_LOCAL_RUNTIME=true; if [ "${EXPLICIT_SCOPE}" = false ]; then DO_CLI=false; fi; EXPLICIT_SCOPE=true; shift ;;
        --contextual-intelligence) DO_CONTEXTUAL_INTELLIGENCE=true; if [ "${EXPLICIT_SCOPE}" = false ]; then DO_CLI=false; fi; EXPLICIT_SCOPE=true; shift ;;
        --coding-tools)  DO_CODING_TOOLS=true; if [ "${EXPLICIT_SCOPE}" = false ]; then DO_CLI=false; fi; EXPLICIT_SCOPE=true; shift ;;
        --kourier)       DO_KOURIER=true; if [ "${EXPLICIT_SCOPE}" = false ]; then DO_CLI=false; fi; EXPLICIT_SCOPE=true; shift ;;
        --model-staging) DO_MODEL_STAGING=true; if [ "${EXPLICIT_SCOPE}" = false ]; then DO_CLI=false; fi; EXPLICIT_SCOPE=true; shift ;;
        --chat)          DO_CHAT=true; EXPLICIT_SCOPE=true; shift ;;
        --serving)       DO_SERVING=true; EXPLICIT_SCOPE=true; shift ;;
        --all)           DO_CLI=true; DO_CHAT=true; DO_SERVING=true; EXPLICIT_SCOPE=true; shift ;;
        --skip-build)    SKIP_BUILD=true; shift ;;
        --check)         DRY_RUN=true; shift ;;
        --allow-lane-switch) ALLOW_LANE_SWITCH=true; shift ;;
        -D*)            EXTRA_MVN_ARGS+=("$1"); shift ;;
        -h|--help)      usage 0 ;;
        --*)            echo "Unknown option: $1" >&2; usage 1 ;;
        -*)             echo "Unknown option: $1" >&2; usage 1 ;;
        *)
            if [ -z "${BACKEND_ARG}" ]; then
                BACKEND_ARG="$1"
            else
                echo "Unexpected positional argument: $1" >&2
                usage 1
            fi
            shift
            ;;
    esac
done

if [ ! -x "${MVN}" ]; then
    echo "ERROR: maven not found at ${MVN} (override with MVN=…)" >&2
    exit 1
fi

case "${KEEP_BACKUPS}" in
    ''|*[!0-9]*)
        echo "ERROR: KOMPILE_REDEPLOY_KEEP_BACKUPS must be a non-negative integer (got '${KEEP_BACKUPS}')" >&2
        exit 1
        ;;
esac

# ── Lane selection ───────────────────────────────────────────────────────────

NEEDS_BACKEND=false
if [ "${DO_CLI}" = true ] || [ "${DO_LOCAL_RUNTIME}" = true ] || [ "${DO_CHAT}" = true ] || [ "${DO_SERVING}" = true ] || [ "${DO_MODEL_STAGING}" = true ]; then
    NEEDS_BACKEND=true
fi

# Explicit backend wins. Otherwise the installed dist tells us the truth: this
# script must NEVER build a lane the launcher would refuse to run.
if [ "${NEEDS_BACKEND}" = false ]; then
    BACKEND_PROFILE="${BACKEND_ARG:-none}"
    ND4J_BACKEND=""
elif [ -n "${BACKEND_ARG}" ]; then
    BACKEND_PROFILE="${BACKEND_ARG}"
elif [ -f "${DIST_INFO}" ]; then
    BACKEND_PROFILE="$(sed -n 's/.*"backendProfile"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "${DIST_INFO}" | head -1)"
    if [ "${BACKEND_PROFILE}" = "none" ]; then
        BACKEND_PROFILE=""
    fi
    if [ -z "${BACKEND_PROFILE}" ]; then
        echo "ERROR: ${DIST_INFO} has backendProfile=none and no backend argument was given." >&2
        echo "       Pass one explicitly: ./redeploy.sh cpu|cuda-12.9|cuda-13.1|… [--all]" >&2
        exit 1
    fi
else
    BACKEND_PROFILE=""
    echo "NOTE: no backend argument and no ${DIST_INFO} — defaulting to cpu (nd4j-native)." >&2
fi

if [ "${NEEDS_BACKEND}" = true ]; then
case "${BACKEND_PROFILE}" in
    ""|cpu)            ND4J_BACKEND="nd4j-native" ;;
    cpu-*)             ND4J_BACKEND="nd4j-native" ;;
    cuda-12.6)         ND4J_BACKEND="nd4j-cuda-12.6" ;;
    cuda-12.9)         ND4J_BACKEND="nd4j-cuda-12.9" ;;
    cuda-13.1)         ND4J_BACKEND="nd4j-cuda-13.1" ;;
    zluda)             ND4J_BACKEND="nd4j-zluda" ;;
    zluda-rocm-*)      ND4J_BACKEND="nd4j-zluda-12.9" ;;
    vulkan*)           ND4J_BACKEND="nd4j-vulkan" ;;
    hexagon)           ND4J_BACKEND="nd4j-hexagon" ;;
    tpu)               ND4J_BACKEND="nd4j-tpu" ;;
    *)
        echo "ERROR: unsupported backend profile: ${BACKEND_PROFILE}" >&2
        echo "       Valid: cpu[-<flavor>], cuda-12.6, cuda-12.9, cuda-13.1, zluda, zluda-rocm-7.2.4, vulkan, hexagon, tpu" >&2
        exit 1
        ;;
esac
fi

# When the caller picks an explicit lane, refuse to overlay a differently-laned
# installation by default (mixed lanes in ~/.kompile/lib are how CUDA jars end
# up under a CPU launcher). Use --allow-lane-switch to accept it.
LANE_SWITCH=false
if [ -f "${DIST_INFO}" ] && [ -n "${BACKEND_ARG}" ]; then
    INSTALLED_PROFILE="$(sed -n 's/.*"backendProfile"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "${DIST_INFO}" | head -1)"
    if [ -n "${INSTALLED_PROFILE}" ] && [ "${INSTALLED_PROFILE}" != "none" ] \
            && [ "${INSTALLED_PROFILE}" != "${BACKEND_PROFILE}" ]; then
        if [ "${ALLOW_LANE_SWITCH}" = true ]; then
            echo "NOTE: switching lane ${INSTALLED_PROFILE} → ${BACKEND_PROFILE} (--allow-lane-switch); module target/ dirs will be rebuilt from scratch." >&2
        else
            LANE_SWITCH=true
        fi
    fi
fi

# ── Scope selection ──────────────────────────────────────────────────────────

# Jar manifest: module → target artifact pattern → installed lib name → needs backend closure.
# CLI jars are shaded; chat/serving are Spring Boot exec jars.
declare -a JAR_SPECS=()
if [ "${DO_CLI}" = true ]; then
    JAR_SPECS+=(
        "kompile-cli/kompile-cli-main|*-shaded.jar|kompile-cli.jar|cli"
        "kompile-cli/kompile-agent-cli/target|*-shaded.jar|kompile-agent.jar|cli"
        "kompile-cli/kompile-app-cli/target|*-shaded.jar|kompile-app-cli.jar|cli"
        "kompile-cli/kompile-model-cli/target|*-shaded.jar|kompile-model.jar|cli"
        "kompile-cli/kompile-component-cli/target|*-shaded.jar|kompile-component.jar|cli"
        # Model-free remote request CLI: lane-agnostic (no nd4j), so kind=remote
        # skips the backend probe; uber-jar and boot-smoke guards still apply.
        "kompile-cli/kompile-cli-remote/target|*-exec.jar|kompile-remote.jar|remote"
    )
fi
if [ "${DO_HARNESS}" = true ]; then
    JAR_SPECS+=(
        "kompile-cli/kompile-cli-harness/target|*-shaded.jar|kompile-cli.jar|remote"
    )
fi
if [ "${DO_CHAT_HARNESS}" = true ]; then
    JAR_SPECS+=(
        "kompile-app/kompile-app-parent/kompile-app-chat-harness/target|*-exec.jar|kompile-chat-harness.jar|server-agnostic"
    )
fi
if [ "${DO_LOCAL_RUNTIME}" = true ]; then
    JAR_SPECS+=(
        "kompile-cli/kompile-local-runtime/target|*-shaded.jar|kompile-local-runtime.jar|companion"
    )
fi
if [ "${DO_CONTEXTUAL_INTELLIGENCE}" = true ]; then
    JAR_SPECS+=(
        "kompile-app/kompile-app-parent/kompile-app-contextual-intelligence/target|*-exec.jar|kompile-contextual-intelligence.jar|server-agnostic"
    )
fi
if [ "${DO_CODING_TOOLS}" = true ]; then
    JAR_SPECS+=(
        "kompile-app/kompile-app-parent/kompile-app-coding-tools/target|*-exec.jar|kompile-coding-tools.jar|server-agnostic"
    )
fi
if [ "${DO_KOURIER}" = true ]; then
    JAR_SPECS+=(
        "kompile-app/kompile-app-parent/kompile-app-kourier/target|*-exec.jar|kompile-kourier.jar|server-agnostic"
    )
fi
if [ "${DO_MODEL_STAGING}" = true ]; then
    JAR_SPECS+=(
        "kompile-app/kompile-models/kompile-model-staging/target|*-exec.jar|kompile-model-staging.jar|server"
    )
fi
if [ "${DO_CHAT}" = true ]; then
    JAR_SPECS+=(
        "kompile-app/kompile-app-parent/kompile-app-chat/target|*-exec.jar|kompile-chat.jar|server"
    )
fi
if [ "${DO_SERVING}" = true ]; then
    JAR_SPECS+=(
        "kompile-app/kompile-app-parent/kompile-app-subprocess/kompile-app-subprocess-serving/target|*-exec.jar|kompile-model-serving.jar|serving"
        "kompile-app/kompile-data/kompile-pipelines/kompile-pipeline-serving/target|*-exec.jar|kompile-pipeline-serving.jar|serving"
    )
fi

if [ "${#JAR_SPECS[@]}" -eq 0 ]; then
    echo "Nothing selected to redeploy (scope flags empty after parsing)." >&2
    exit 1
fi

echo "Redeploy plan"
echo "  Repo:        ${REPO}"
echo "  Install:     ${INSTALL_DIR}"
echo "  Backend:     ${BACKEND_PROFILE:-cpu (none)}  →  ${ND4J_BACKEND:-<no nd4j>}"
[ "${LANE_SWITCH}" = true ] && echo "  ⚠ lane switch: installed lane is ${INSTALLED_PROFILE}; pass --allow-lane-switch if intended" && exit 1
echo "  Scope:       cli=$DO_CLI harness=$DO_HARNESS chat-harness=$DO_CHAT_HARNESS local-runtime=$DO_LOCAL_RUNTIME contextual-intelligence=$DO_CONTEXTUAL_INTELLIGENCE coding-tools=$DO_CODING_TOOLS kourier=$DO_KOURIER model-staging=$DO_MODEL_STAGING chat=$DO_CHAT serving=$DO_SERVING"
echo ""

# ── Module derivation ────────────────────────────────────────────────────────

# build-only-what's-needed: -pl each backing module, -am for its closure. The
# CLI uber jar is a -pl + shade build; sibling CLIs and exec jars come along
# because their backing modules are listed explicitly.
MODULES=""
for spec in "${JAR_SPECS[@]}"; do
    IFS='|' read -r module_dir pattern lib_name kind <<<"${spec}"
    module_dir="${module_dir%/target}"
    if [ -n "${MODULES}" ]; then MODULES+=","; fi
    MODULES+="${module_dir}"
done

# ── Build ────────────────────────────────────────────────────────────────────

MAVEN_LANE_ARGS=()
if [ -n "${ND4J_BACKEND}" ]; then
    MAVEN_LANE_ARGS+=(
        "-Dnd4j.backend=${ND4J_BACKEND}"
        "-Dkompile.backend=${BACKEND_PROFILE}"
        "-Djavacpp.platform=${PLATFORM}"
    )
    case "${ND4J_BACKEND}" in
        nd4j-cuda-*) MAVEN_LANE_ARGS+=("-Dkompile.cuda=true") ;;
    esac
fi

# ── One redeploy per checkout at a time ──────────────────────────────────────

# Two redeploys in one checkout write the same target/ directories. On
# 2026-11-14 that failed the Anserini frontend build (ENOENT on .next files the
# other build had removed) and stretched one jar-shading step to six minutes.
# The coordinator's named lock serializes them on every platform: it is held
# for this script's process, ends when the script exits, and is listed by
# `kompile edit-coordinator locks`. A second redeploy queues behind the first
# for up to KOMPILE_REDEPLOY_LOCK_WAIT seconds (default 3600).
if [ "${DRY_RUN}" = false ]; then
    KOMPILE_BIN="$(command -v kompile || true)"
    # Ask the installed CLI what it has: an older one answers `lock-hold --help`
    # with the parent's help and exit 0, so the exit code proves nothing.
    COORDINATOR_HELP=""
    if [ -n "${KOMPILE_BIN}" ]; then
        COORDINATOR_HELP="$("${KOMPILE_BIN}" edit-coordinator --help 2>/dev/null || true)"
    fi
    if [[ "${COORDINATOR_HELP}" == *lock-hold* ]]; then
        REDEPLOY_LOCK_WAIT="${KOMPILE_REDEPLOY_LOCK_WAIT:-3600}"
        echo "── Redeploy lock (waits up to ${REDEPLOY_LOCK_WAIT}s behind a running redeploy) ──"
        lock_status=0
        "${KOMPILE_BIN}" edit-coordinator --work-dir "${REPO}" lock-hold --name kompile-redeploy \
            --pid "$$" --wait "${REDEPLOY_LOCK_WAIT}" || lock_status=$?
        if [ "${lock_status}" -eq 75 ]; then
            echo "Another redeploy of this checkout still holds the lock after ${REDEPLOY_LOCK_WAIT}s; nothing was built." >&2
            exit 75
        elif [ "${lock_status}" -ne 0 ]; then
            echo "Could not take the redeploy lock (kompile edit-coordinator lock-hold exited ${lock_status}); nothing was built." >&2
            exit 1
        fi
        echo ""
    else
        # First install, or an installed CLI from before lock-hold existed.
        echo "  NOTE: the installed kompile CLI has no 'edit-coordinator lock-hold'; this redeploy is not serialized."
        echo ""
    fi
fi

# A lane change (explicit backend ≠ installed backend) must not reuse target/
# artifacts from the old lane — that is exactly the stale-CUDA-under-CPU trap.
# Same-lane refreshes keep target/ for Maven's incremental compile; we never run
# `mvn clean` implicitly (memory rule: iterative native builds must not clean).
if [ "${LANE_SWITCH}" = true ] || [ "${ALLOW_LANE_SWITCH}" = true ]; then
    for spec in "${JAR_SPECS[@]}"; do
        IFS='|' read -r module_dir pattern lib_name kind <<<"${spec}"
        module_dir="${module_dir%/target}"
        if [ -d "${REPO}/${module_dir}/target" ]; then
            echo "  lane change: removing ${module_dir}/target"
            rm -rf "${REPO}/${module_dir}/target"
        fi
    done
fi

if [ "${SKIP_BUILD}" = false ]; then
    echo "── Building (only the modules backing the requested jars) ────────"
    # install (not package): the -am closure must land in ~/.m2 so future scoped
    # module tests resolve fresh artifacts (stale-m2 NoSuchMethodError trap).
    BUILD_CMD=("${MVN}" -B -pl "${MODULES}" -am install "${MAVEN_LANE_ARGS[@]}" "${EXTRA_MVN_ARGS[@]}")
    if [ "${#EXTRA_MVN_ARGS[@]}" -eq 0 ]; then
        BUILD_CMD+=(-DskipTests)
    else
        echo "  NOTE: user-supplied -D flags override default -DskipTests — tests will run."
    fi
    printf '  '; printf ' %q' "${BUILD_CMD[@]}"; printf '\n\n'
    if [ "${DRY_RUN}" = true ]; then
        echo "  (--check: plan only, nothing built)"
        exit 0
    fi
    (cd "${REPO}" && "${BUILD_CMD[@]}")
    echo ""
    echo "  ✓ Build complete"
else
    echo "── Build skipped (--skip-build) — deploying from existing target/ ──"
    if [ "${DRY_RUN}" = true ]; then
        echo "  (--check: plan only, nothing deployed)"
        exit 0
    fi
fi

# ── Artifact resolution + validation ────────────────────────────────────────

# Resolve the newest non-source jar matching a pattern; skip original-*
# (pre-shade copy) and -sources/-javadoc. Mirrors build-dist.sh/dev_pick_jar.
pick_newest_jar() {
    local dir="$1" pattern="$2" best="" f
    for f in "${dir}"/${pattern}; do
        [ -f "$f" ] || continue
        case "$f" in *original-*|*-sources.jar|*-javadoc.jar|*-tests.jar) continue ;; esac
        if [ -z "$best" ] || [ "$f" -nt "$best" ]; then best="$f"; fi
    done
    # Always exit 0 (empty output = not found): under set -e a non-zero here
    # would abort the caller's assignment before its -z fallback can run.
    if [ -n "$best" ]; then printf '%s' "$best"; fi
    return 0
}

# The artifact must carry the lane's numerical backend. Layouts differ: Spring
# Boot exec jars nest the backend at BOOT-INF/lib/<backend>-<version>.jar;
# shaded CLI jars fuse it at org/nd4j/linalg/<backend-specific-package>/, so a
# versioned-path grep would reject a CORRECT shaded jar. Both probe the exact
# backend-identifying path (nd4j-cuda vs nativecpu nativeblas) — the stale-CUDA-
# under-CPU trap this guard exists for.
#
    # Delegated sibling CLIs (agent/app-cli/model/component, ~500 entries) and the
    # model-free remote request CLI bundle NO nd4j at all — the main CLI uber jar
    # carries the whole closure and dispatches to them — so they are lane-agnostic
    # and skip the probe. A jar that DOES carry nd4j must carry the RIGHT lane.
    jar_matches_backend() {
        local jar="$1"
        [ -n "${ND4J_BACKEND}" ] || return 0
        local nd4j_entries
        nd4j_entries=$(unzip -l "${jar}" 2>/dev/null | grep -c "nd4j" || true)
        [ "${nd4j_entries:-0}" -gt 0 ] || return 0
        case "${ND4J_BACKEND}" in
        nd4j-native)
            unzip -l "${jar}" 2>/dev/null | grep "org/nd4j/linalg/cpu/nativecpu/" >/dev/null ;;
        nd4j-cuda-*|nd4j-zluda*)
            unzip -l "${jar}" 2>/dev/null | grep -E "org/nd4j/linalg/jcublas/|BOOT-INF/lib/${ND4J_BACKEND}" >/dev/null ;;
        nd4j-vulkan)
            unzip -l "${jar}" 2>/dev/null | grep -E "org/nd4j/linalg/vulkan/|BOOT-INF/lib/${ND4J_BACKEND}" >/dev/null ;;
        *)
            unzip -l "${jar}" 2>/dev/null | grep "BOOT-INF/lib/${ND4J_BACKEND}" >/dev/null ;;
    esac
}

# Thin-jar guard (launcher execs `java -jar`): uber jar must carry a
# Main-Class and third-party deps. Two independent signals, per the 2026-09-16
# thin-jar bricking incident. picocli matches both its original coordinates
# (info/picocli/) and the shade-relocated top-level package (picocli/) the
# remote request CLI uses.
jar_is_executable_uber() {
    local jar="$1" main_class third_party
    main_class=$(unzip -p "$jar" META-INF/MANIFEST.MF 2>/dev/null | grep -c '^Main-Class:' || true)
    third_party=$(unzip -l "$jar" 2>/dev/null | grep -cE '(^| )(info/)?picocli/|ch/qos/logback/' || true)
    [ "${main_class:-0}" -ge 1 ] && [ "${third_party:-0}" -ge 1 ]
}

jar_is_spring_boot_exec() {
    local jar="$1" main_class boot_libs
    main_class=$(unzip -p "$jar" META-INF/MANIFEST.MF 2>/dev/null | grep -c '^Main-Class:' || true)
    boot_libs=$(unzip -l "$jar" 2>/dev/null | grep -c 'BOOT-INF/lib/.*\.jar$' || true)
    [ "${main_class:-0}" -ge 1 ] && [ "${boot_libs:-0}" -ge 1 ]
}

echo "── Resolving + validating artifacts ──────────────────────────────"
declare -a PLAN=()
for spec in "${JAR_SPECS[@]}"; do
    IFS='|' read -r module_dir pattern lib_name kind <<<"${spec}"
    module_dir="${module_dir%/target}"
    jar="$(pick_newest_jar "${REPO}/${module_dir}/target" "${pattern}")"
    if [ -z "${jar}" ]; then
        # Fall back to any distributable jar (some modules shade in place).
        jar="$(pick_newest_jar "${REPO}/${module_dir}/target" "*.jar")"
    fi
    if [ -z "${jar}" ]; then
        echo "  ERROR: no jar found in ${module_dir}/target for ${lib_name} — build first" >&2
        exit 1
    fi

    if ! unzip -t -qq "${jar}" >/dev/null 2>&1; then
        echo "  ERROR: ${jar} failed zip integrity — refusing to deploy" >&2
        exit 1
    fi

    if [ "${kind}" = "cli" ] || [ "${kind}" = "remote" ]; then
        if ! jar_is_executable_uber "${jar}"; then
            echo "  ERROR: ${jar} looks like a THIN jar (no Main-Class / third-party deps)" >&2
            echo "         refusing to deploy — the launcher needs the SHADED uber-jar" >&2
            exit 1
        fi
    elif [ "${kind}" = "server" ] || [ "${kind}" = "server-agnostic" ]; then
        if ! jar_is_spring_boot_exec "${jar}"; then
            echo "  ERROR: ${jar} looks like a THIN jar (no Main-Class / BOOT-INF/lib jars)" >&2
            echo "         refusing to deploy — the server launcher needs the Spring Boot -exec.jar" >&2
            exit 1
        fi
    elif [ "${kind}" = "serving" ]; then
        if ! jar_is_spring_boot_exec "${jar}" && ! jar_is_executable_uber "${jar}"; then
            echo "  ERROR: ${jar} looks like a THIN jar (no Main-Class / BOOT-INF/lib or shaded deps)" >&2
            echo "         refusing to deploy — the serving launcher needs a fat -exec.jar" >&2
            exit 1
        fi
    fi
    if [ "${kind}" != "server-agnostic" ] && ! jar_matches_backend "${jar}"; then
        echo "  ERROR: ${jar} does not contain ${ND4J_BACKEND} (built on another lane?)" >&2
        echo "         rerun without --skip-build so the lane flags reach Maven" >&2
        exit 1
    fi

    PLAN+=("${jar}|${lib_name}|${kind}")
    echo "  ${lib_name}  ←  $(basename "${jar}") ($(du -h "${jar}" | cut -f1))"
done

# ── Atomic deploy ────────────────────────────────────────────────────────────

# Pin the outgoing jar before the swap. A hard link costs no copy and no space
# beyond the inode the rename would otherwise release; a cross-device install
# falls back to a copy. A failed backup never blocks the deploy.
backup_one() {
    local name="$1" src="${INSTALL_DIR}/lib/$1" backup stale
    [ -f "${src}" ] || return 0
    [ "${KEEP_BACKUPS}" -gt 0 ] || return 0
    mkdir -p "${BACKUP_DIR}"
    backup="${BACKUP_DIR}/${name}.bak-$(date +%Y%m%d-%H%M%S)"
    if ! ln -f "${src}" "${backup}" 2>/dev/null && ! cp "${src}" "${backup}"; then
        rm -f "${backup}"
        echo "  WARNING: could not back up ${name} (disk full?); deploying without a backup" >&2
        return 0
    fi
    echo "  backup:  ${backup}"
    # The timestamp suffix sorts chronologically; drop all but the newest.
    while IFS= read -r stale; do
        rm -f -- "${stale}"
    done < <(printf '%s\n' "${BACKUP_DIR}/${name}".bak-* | sort -r | tail -n +"$((KEEP_BACKUPS + 1))")
}

# replace via same-dir temp + rename(2): running JVMs keep the old inode and
# never observe a partially-written or size-changed jar.
deploy_one() {
    local jar="$1" name="$2" kind="$3" tmp dest_bytes src_bytes smoke
    src_bytes="$(wc -c < "${jar}" | tr -d '[:space:]')"

    # Smoke CLI uber jars and the remote request CLI BEFORE touching the
    # install: a jar that cannot boot must never reach ~/.kompile/lib. (Same
    # protection the deploy-local-cli profile gives its .candidate.) Exec jars
    # are heavy service bootstraps; unzip -t above is the integrity signal
    # there.
    if [ "${kind}" = "cli" ] || [ "${kind}" = "remote" ]; then
        smoke="$(mktemp)"
        if ! java -Djarmode=tools -jar "${jar}" --version >"${smoke}" 2>&1 \
                && ! java -jar "${jar}" --version >"${smoke}" 2>&1; then
            echo "  ERROR: ${jar} failed boot smoke (java -jar --version):" >&2
            grep -iE "error|exception" "${smoke}" | grep -v "at " >&2 || true
            rm -f "${smoke}"
            exit 1
        fi
        echo "  smoke:   $(basename "${jar}") boot --version OK"
        rm -f "${smoke}"
    fi

    backup_one "${name}"

    tmp="${INSTALL_DIR}/lib/.${name}.tmp.$$"
    install -m 644 "${jar}" "${tmp}"
    mv -f "${tmp}" "${INSTALL_DIR}/lib/${name}"

    dest_bytes="$(wc -c < "${INSTALL_DIR}/lib/${name}" | tr -d '[:space:]')"
    if [ "${src_bytes}" != "${dest_bytes}" ]; then
        echo "  ERROR: ${name} copy truncated (${src_bytes} -> ${dest_bytes}); disk may be full" >&2
        rm -f "${INSTALL_DIR}/lib/${name}"
        exit 1
    fi
    echo "  deployed: ${INSTALL_DIR}/lib/${name} ($(du -h "${INSTALL_DIR}/lib/${name}" | cut -f1))"
}

mkdir -p "${INSTALL_DIR}/lib" "${INSTALL_DIR}/bin"
echo ""
echo "── Deploying (atomic swap; running sessions keep the old inode) ──"
for entry in "${PLAN[@]}"; do
    IFS='|' read -r jar name kind <<<"${entry}"
    deploy_one "${jar}" "${name}" "${kind}"
done

# A JVM-tier install's bin/kompile is the dist launcher script, which carries the
# CLI's JVM flags (heap policy, class-data sharing, local-runtime companion lookup).
# Swapping only the jars left it stale. A native install's bin/kompile is the native
# binary and is left alone. Fresh isolated installs (e.g. KOMPILE_INSTALL_DIR=/tmp/kompile-slim)
# get bin/kompile bootstrapped automatically.
LAUNCHER_SRC="${REPO}/kompile-dist/src/main/scripts/kompile.sh"
LAUNCHER_DEST="${INSTALL_DIR}/bin/kompile"
if { [ "${DO_CLI}" = true ] || [ "${DO_HARNESS}" = true ]; } && [ -f "${LAUNCHER_SRC}" ]; then
    if [ ! -f "${LAUNCHER_DEST}" ] \
            || { [ "$(head -c 2 "${LAUNCHER_DEST}")" = "#!" ] && ! cmp -s "${LAUNCHER_SRC}" "${LAUNCHER_DEST}"; }; then
        # Same-dir temp + rename: a running launcher keeps reading its old inode.
        install -m 755 "${LAUNCHER_SRC}" "${INSTALL_DIR}/bin/.kompile.tmp.$$"
        mv -f "${INSTALL_DIR}/bin/.kompile.tmp.$$" "${LAUNCHER_DEST}"
        echo "  deployed: ${LAUNCHER_DEST} (launcher script)"
    fi
fi

if [ "${DO_CONTEXTUAL_INTELLIGENCE}" = true ]; then
    CI_LAUNCHER="${INSTALL_DIR}/bin/kompile-contextual-intelligence"
    CI_LAUNCHER_TMP="${INSTALL_DIR}/bin/.kompile-contextual-intelligence.tmp.$$"
    cat > "${CI_LAUNCHER_TMP}" << 'CIEOF'
#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
INSTALL_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
APP_JAR="${INSTALL_DIR}/lib/kompile-contextual-intelligence.jar"
if [ ! -f "${APP_JAR}" ]; then
    echo "ERROR: ${APP_JAR} not found. Install with: kompile install contextual-intelligence" >&2
    exit 1
fi
JAVA_BIN="${JAVA_HOME:+${JAVA_HOME}/bin/java}"
JAVA_BIN="${JAVA_BIN:-java}"
LOADER_PATHS=()
if [ -f "${INSTALL_DIR}/lib/kompile-local-runtime.jar" ]; then
    LOADER_PATHS+=("${INSTALL_DIR}/lib/kompile-local-runtime.jar")
fi
if [ -d "${INSTALL_DIR}/lib/backends" ]; then
    LOADER_PATHS+=("${INSTALL_DIR}/lib/backends")
fi
export KOMPILE_DIST_HOME="${KOMPILE_DIST_HOME:-${INSTALL_DIR}}"
LOADER_ARG=()
if [ "${#LOADER_PATHS[@]}" -gt 0 ]; then
    IFS=,
    LOADER_ARG=("-Dloader.path=${LOADER_PATHS[*]}")
    unset IFS
fi
exec "${JAVA_BIN}" "${LOADER_ARG[@]}" ${KOMPILE_CI_JVM_OPTS:-} -jar "${APP_JAR}" "$@"
CIEOF
    chmod 755 "${CI_LAUNCHER_TMP}"
    mv -f "${CI_LAUNCHER_TMP}" "${CI_LAUNCHER}"
    echo "  deployed: ${CI_LAUNCHER} (launcher script)"
fi

if [ "${DO_CHAT_HARNESS}" = true ]; then
    CH_LAUNCHER="${INSTALL_DIR}/bin/kompile-chat-harness"
    CH_LAUNCHER_TMP="${INSTALL_DIR}/bin/.kompile-chat-harness.tmp.$$"
    cat > "${CH_LAUNCHER_TMP}" << 'CHEOF'
#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
INSTALL_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
APP_JAR="${INSTALL_DIR}/lib/kompile-chat-harness.jar"
if [ ! -f "${APP_JAR}" ]; then
    echo "ERROR: ${APP_JAR} not found. Run ./redeploy.sh --chat-harness to install." >&2
    exit 1
fi
JAVA_BIN="${JAVA_HOME:+${JAVA_HOME}/bin/java}"
JAVA_BIN="${JAVA_BIN:-java}"
export KOMPILE_DIST_HOME="${KOMPILE_DIST_HOME:-${INSTALL_DIR}}"
exec "${JAVA_BIN}" ${KOMPILE_CHAT_HARNESS_JVM_OPTS:-} -jar "${APP_JAR}" "$@"
CHEOF
    chmod 755 "${CH_LAUNCHER_TMP}"
    mv -f "${CH_LAUNCHER_TMP}" "${CH_LAUNCHER}"
    echo "  deployed: ${CH_LAUNCHER} (launcher script)"
fi

if [ "${DO_CODING_TOOLS}" = true ]; then
    CT_LAUNCHER="${INSTALL_DIR}/bin/kompile-coding-tools"
    CT_LAUNCHER_TMP="${INSTALL_DIR}/bin/.kompile-coding-tools.tmp.$$"
    cat > "${CT_LAUNCHER_TMP}" << 'CTEOF'
#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
INSTALL_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
APP_JAR="${INSTALL_DIR}/lib/kompile-coding-tools.jar"
if [ ! -f "${APP_JAR}" ]; then
    echo "ERROR: ${APP_JAR} not found. Install with: kompile install coding-tools" >&2
    exit 1
fi
JAVA_BIN="${JAVA_HOME:+${JAVA_HOME}/bin/java}"
JAVA_BIN="${JAVA_BIN:-java}"
export KOMPILE_DIST_HOME="${KOMPILE_DIST_HOME:-${INSTALL_DIR}}"
exec "${JAVA_BIN}" ${KOMPILE_CODING_TOOLS_JVM_OPTS:-} -jar "${APP_JAR}" "$@"
CTEOF
    chmod 755 "${CT_LAUNCHER_TMP}"
    mv -f "${CT_LAUNCHER_TMP}" "${CT_LAUNCHER}"
    echo "  deployed: ${CT_LAUNCHER} (launcher script)"
fi

if [ "${DO_KOURIER}" = true ]; then
    KR_LAUNCHER="${INSTALL_DIR}/bin/kompile-kourier"
    KR_LAUNCHER_TMP="${INSTALL_DIR}/bin/.kompile-kourier.tmp.$$"
    cat > "${KR_LAUNCHER_TMP}" << 'KREOF'
#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
INSTALL_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
APP_JAR="${INSTALL_DIR}/lib/kompile-kourier.jar"
if [ ! -f "${APP_JAR}" ]; then
    echo "ERROR: ${APP_JAR} not found. Install with: kompile install kourier" >&2
    exit 1
fi
JAVA_BIN="${JAVA_HOME:+${JAVA_HOME}/bin/java}"
JAVA_BIN="${JAVA_BIN:-java}"
export KOMPILE_DIST_HOME="${KOMPILE_DIST_HOME:-${INSTALL_DIR}}"
exec "${JAVA_BIN}" ${KOMPILE_KOURIER_JVM_OPTS:-} -jar "${APP_JAR}" "$@"
KREOF
    chmod 755 "${KR_LAUNCHER_TMP}"
    mv -f "${KR_LAUNCHER_TMP}" "${KR_LAUNCHER}"
    echo "  deployed: ${KR_LAUNCHER} (launcher script)"
fi

if [ "${DO_MODEL_STAGING}" = true ]; then
    MS_LAUNCHER="${INSTALL_DIR}/bin/kompile-model-staging"
    MS_LAUNCHER_TMP="${INSTALL_DIR}/bin/.kompile-model-staging.tmp.$$"
    cat > "${MS_LAUNCHER_TMP}" << 'MSEOF'
#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
INSTALL_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
APP_JAR="${INSTALL_DIR}/lib/kompile-model-staging.jar"
if [ ! -f "${APP_JAR}" ]; then
    echo "ERROR: ${APP_JAR} not found. Install with: kompile install model-staging" >&2
    exit 1
fi
JAVA_BIN="${JAVA_HOME:+${JAVA_HOME}/bin/java}"
JAVA_BIN="${JAVA_BIN:-java}"
export KOMPILE_DIST_HOME="${KOMPILE_DIST_HOME:-${INSTALL_DIR}}"
export KOMPILE_NATIVE_LIB_DIR="${INSTALL_DIR}/lib"
export LD_LIBRARY_PATH="${INSTALL_DIR}/lib${LD_LIBRARY_PATH:+:${LD_LIBRARY_PATH}}"
exec "${JAVA_BIN}" ${KOMPILE_STAGING_JVM_OPTS:-} -jar "${APP_JAR}" "$@"
MSEOF
    chmod 755 "${MS_LAUNCHER_TMP}"
    mv -f "${MS_LAUNCHER_TMP}" "${MS_LAUNCHER}"
    echo "  deployed: ${MS_LAUNCHER} (launcher script)"
fi

# Swapped exec jars invalidate any previously extracted subprocess classpath
# (AGENTS.md: subprocess classpaths are extracted there and silently go stale).
if [ -d "${INSTALL_DIR}/lib/.boot-inf-extracted" ]; then
    rm -rf "${INSTALL_DIR}/lib/.boot-inf-extracted"
    echo "  removed stale ${INSTALL_DIR}/lib/.boot-inf-extracted"
fi

# Earlier versions of this script copied a backup into /tmp on every deploy and
# never pruned them; on a tmpfs /tmp that is RAM + swap. Report, never delete.
if compgen -G "/tmp/*.jar.bak-*" >/dev/null; then
    echo "  NOTE: legacy redeploy backups in /tmp: $(du -csh /tmp/*.jar.bak-* | tail -1 | cut -f1)"
    echo "        (remove with: rm -f /tmp/*.jar.bak-*)"
fi

# ── Post-install diagnostics ────────────────────────────────────────────────

KOMPILE_BIN="${INSTALL_DIR}/bin/kompile"
if [ -x "${KOMPILE_BIN}" ]; then
    echo ""
    echo "── Post-install doctor ───────────────────────────────────────────"
    KOMPILE_INSTALL_DIR="${INSTALL_DIR}" "${KOMPILE_BIN}" doctor --no-color || true
fi

echo ""
echo "Done. Restart running kompile chat/agent sessions to load the new jars."

