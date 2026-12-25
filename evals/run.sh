#!/usr/bin/env bash
# Kompile Pure-Java Evaluation Runner (zero Docker, zero Python, zero PyTorch).
#
# Drives Kompile's persistent ACP server (`kompile acp`) using your configured
# Kompile subscriptions/accounts (--provider, --auth, --credential, --model, --effort).
#
# Subcommands:
#   qa          Public HaluEval QA multi-hop grounding A/B + hallucination detection
#               (auto-downloads ~5 MB plain JSONL on first run; zero Docker)
#   retrieval   Retrieval arm comparison (knowledge vs graph-local/global/hybrid/compact)
#   graph       Symbolic PSL KB verification + multi-hop queries + grounding A/B
#
# Examples:
#   # 1. Anthropic / OpenAI / Gemini / DeepSeek / Groq / OpenRouter via Kompile ACP (default):
#   evals/run.sh hotpotqa --limit 12 --arms no-kb,rag,oracle-docs --crawl-corpus true \
#     --project-dir /tmp/eval-hotpot --provider anthropic --auth oauth --credential default --model opus --effort low
#
#   # 2. Kompile native local model (auto-boots LocalServingRuntimePool via `kompile acp`):
#   evals/run.sh officeqa --limit 14 --arms no-kb,rag,kompile-kb-agent,oracle-docs --crawl-corpus true \
#     --project-dir /tmp/eval-local --provider kompile-local --model Qwen2.5-7B-Instruct
#
#   # 3. Ollama / vLLM / LM Studio / llama.cpp / SameDiff-LLM small local models:
#   #    (via `kompile acp` — supports tool-using `kompile-kb-agent` arm too!)
#   evals/run.sh hotpotqa --limit 12 --arms no-kb,rag,kompile-kb-agent,oracle-docs --crawl-corpus true \
#     --project-dir /tmp/eval-ollama --provider ollama --model qwen2.5:7b
#   #    (or direct lightweight HTTP with --runner ollama|vllm|lmstudio|samediff-llm|openai-compat)
#   evals/run.sh popqa --limit 12 --arms no-kb,rag,oracle-docs --crawl-corpus true \
#     --project-dir /tmp/eval-vllm --runner vllm --api-base http://localhost:8000/v1 --model Qwen/Qwen2.5-7B-Instruct
#
#   # 4. Cross-vendor cloud models (OpenAI, Gemini, DeepSeek, Groq, xAI, OpenRouter, OpenCode, agy):
#   evals/run.sh popqa --limit 12 --arms no-kb,rag,oracle-docs --crawl-corpus true \
#     --project-dir /tmp/eval-openai --provider openai --auth oauth --model gpt-5.4
#   # 5. Chat tokens-per-second (tok/s) & serving-latency evals (Kompile chat vs direct SSE):
#   #    Zero-spend budget plan first (--plan-only makes 0 API calls):
#   evals/run.sh chat-speed --plan-only --arms kompile-chat,direct-api \
#     --provider openrouter --model openai/gpt-4o-mini --max-tokens 256 \
#     --input-price-per-1m 0.15 --output-price-per-1m 0.60
#   #    Live run with --max-cost-usd circuit breaker:
#   evals/run.sh chat-speed --arms kompile-chat,direct-api --limit 5 --max-tokens 256 \
#     --max-cost-usd 0.25 --provider openrouter --credential default --model openai/gpt-4o-mini
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
MODULE_DIR="${REPO_ROOT}/kompile-app/kompile-middleware/kompile-evaluation"
CP_FILE="${MODULE_DIR}/target/benchmark.cp"
MVN_BIN="${MVN_BIN:-/home/agibsonccc/dev-apps/mvn/bin/mvn}"
if [ ! -x "${MVN_BIN}" ]; then MVN_BIN="$(command -v mvn)"; fi

usage() {
    sed -n '2,32p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

if [ $# -eq 0 ] || [ "$1" = "-h" ] || [ "$1" = "--help" ]; then
    usage
    exit 0
fi

SUBCMD="$1"
shift

case "${SUBCMD}" in
    coding|agentdojo|agentdojo-banking|tau2-retail|tau2|swebench-verified|swebench|binary-dense|binary-formats|dense-hybrid|chat-speed|tok-s|tps|chat-tps|chat-prefill|chat-cache|chat-concurrency|qa|halueval|officeqa|officeqa-pro|officeqa-full|officeqa-pro-v2|tatqa|finqa|convfinqa|financebench|wikitableqa|wtq|multihiertt|tablebench|docfinqa|docmath|hitab|tabmwp|bizbench-sec|bizbench-codetatqa|bizbench-codefinqa|bizbench-convfinqa|chartqa|scitableqa|longmemeval|locomo|beam|beam-100k|beam-500k|beam-1m|beam-10m|hotpotqa|multihop-rag|multihop|musique|musique-hard|squadv2|2wikimultihop|2wiki|pubmedqa|faitheval|scifact|drop|boolq|ragbench|tabfact|frames|hover|hybridqa|fever|strategyqa|multirc|narrativeqa|quality|triviaqa|sciq|contractnli|halubench|finder|fetaqa|longbench-v2|asqa|qasper|qmsum|legalbench-privacy|record|coqa|legalbench-contractqa|bioasq|msmarco|legalbench-cuad|natural-questions|nq|newsqa|wikiqa|tydiqa|squadv1|qasc|legalbench-maud|race|xquad|openbookqa|bamboogle|popqa|financial-qa-10k|lexglue-casehold|legalbench-cuad-law|legalbench-lobbying|lexglue-ledgar|medmcqa|legalbench-cuad-assign|korquad|cmrc2018|lexglue-scotus|graphrag-bench-medical|graphrag-bench-novel|clapnq|multidoc2dial|rgb-integration|rgb-counterfactual|rgb-negative|ragtruth|qtsumm|wice|scitab|infotabs|averitec|climate-fever|timeqa|healthver|proofwriter|cwq|webqsp|logic2text|folio|ropes|logiqa|vitaminc|adversarialqa|retrieval|graph) ;;
    *)
        echo "evals/run.sh: unknown subcommand '${SUBCMD}'" >&2
        usage >&2
        exit 2
        ;;
esac

DRY_RUN=false
CLI_ARGS=()
HAS_DATASET=false
HAS_DATASET_DIR=false
HAS_RUNS_DIR=false
for arg in "$@"; do
    case "${arg}" in
        --dry-run)     DRY_RUN=true ;;
        --dataset)     HAS_DATASET=true; CLI_ARGS+=("${arg}") ;;
        --dataset-dir) HAS_DATASET_DIR=true; CLI_ARGS+=("${arg}") ;;
        --runs-dir)    HAS_RUNS_DIR=true; CLI_ARGS+=("${arg}") ;;
        -h|--help)     usage; exit 0 ;;
        *)             CLI_ARGS+=("${arg}") ;;
    esac
done

case "${SUBCMD}" in
    coding)
        if [ "${HAS_RUNS_DIR}" = false ]; then
            CLI_ARGS+=(--runs-dir "${SCRIPT_DIR}/runs")
        fi
        ;;
    agentdojo|agentdojo-banking|tau2-retail|tau2|swebench-verified|swebench)
        if [ "${HAS_RUNS_DIR}" = false ]; then
            CLI_ARGS+=(--runs-dir "${SCRIPT_DIR}/agentic/runs")
        fi
        ;;
    binary-dense|binary-formats|dense-hybrid)
        if [ "${HAS_RUNS_DIR}" = false ]; then
            CLI_ARGS+=(--runs-dir "${SCRIPT_DIR}/multihop/runs")
        fi
        ;;
    chat-speed|tok-s|tps|chat-tps|chat-prefill|chat-cache|chat-concurrency)
        if [ "${HAS_RUNS_DIR}" = false ]; then
            CLI_ARGS+=(--runs-dir "${SCRIPT_DIR}/throughput/runs")
        fi
        ;;
    qa|halueval)
        if [ "${HAS_DATASET}" = false ]; then
            CLI_ARGS=(--dataset "${SCRIPT_DIR}/qa/datasets/halueval-qa.jsonl" "${CLI_ARGS[@]}")
        fi
        if [ "${HAS_RUNS_DIR}" = false ]; then
            CLI_ARGS+=(--runs-dir "${SCRIPT_DIR}/runs")
        fi
        ;;
    officeqa|officeqa-pro|officeqa-full|officeqa-pro-v2|tatqa|finqa|convfinqa|financebench|wikitableqa|wtq|multihiertt|tablebench|docfinqa|docmath|hitab|tabmwp|bizbench-sec|bizbench-codetatqa|bizbench-codefinqa|bizbench-convfinqa|chartqa|scitableqa)
        if [ "${HAS_RUNS_DIR}" = false ]; then
            CLI_ARGS+=(--runs-dir "${SCRIPT_DIR}/officeqa/runs")
        fi
        ;;
    longmemeval|locomo|beam|beam-100k|beam-500k|beam-1m|beam-10m)
        if [ "${HAS_RUNS_DIR}" = false ]; then
            CLI_ARGS+=(--runs-dir "${SCRIPT_DIR}/memory/runs")
        fi
        ;;
    hotpotqa|multihop-rag|multihop|musique|musique-hard|squadv2|2wikimultihop|2wiki|pubmedqa|faitheval|scifact|drop|boolq|ragbench|tabfact|frames|hover|hybridqa|fever|strategyqa|multirc|narrativeqa|quality|triviaqa|sciq|contractnli|halubench|finder|fetaqa|longbench-v2|asqa|qasper|qmsum|legalbench-privacy|record|coqa|legalbench-contractqa|bioasq|msmarco|legalbench-cuad|natural-questions|nq|newsqa|wikiqa|tydiqa|squadv1|qasc|legalbench-maud|race|xquad|openbookqa|bamboogle|popqa|financial-qa-10k|lexglue-casehold|legalbench-cuad-law|legalbench-lobbying|lexglue-ledgar|medmcqa|legalbench-cuad-assign|korquad|cmrc2018|lexglue-scotus|graphrag-bench-medical|graphrag-bench-novel|clapnq|multidoc2dial|rgb-integration|rgb-counterfactual|rgb-negative|ragtruth|qtsumm|wice|scitab|infotabs|averitec|climate-fever|timeqa|healthver|proofwriter|cwq|webqsp|logic2text|folio|ropes|logiqa|vitaminc|adversarialqa)
        if [ "${HAS_RUNS_DIR}" = false ]; then
            CLI_ARGS+=(--runs-dir "${SCRIPT_DIR}/multihop/runs")
        fi
        ;;
    retrieval)
        if [ "${HAS_DATASET}" = false ]; then
            CLI_ARGS=(--dataset "${SCRIPT_DIR}/retrieval/datasets/sample.jsonl" "${CLI_ARGS[@]}")
        fi
        if [ "${HAS_RUNS_DIR}" = false ]; then
            CLI_ARGS+=(--runs-dir "${SCRIPT_DIR}/retrieval/runs")
        fi
        ;;
    graph)
        if [ "${HAS_DATASET_DIR}" = false ]; then
            CLI_ARGS=(--dataset-dir "${SCRIPT_DIR}/graph/datasets/synthetic-employment" "${CLI_ARGS[@]}")
        fi
        if [ "${HAS_RUNS_DIR}" = false ]; then
            CLI_ARGS+=(--runs-dir "${SCRIPT_DIR}/graph/runs")
        fi
        ;;
esac

if [ "${DRY_RUN}" = true ]; then
    printf 'java -cp <kompile-evaluation-classpath> ai.kompile.evaluation.benchmark.BenchmarkCli %s' "${SUBCMD}"
    printf ' %q' "${CLI_ARGS[@]}"
    printf '\n'
    exit 0
fi

if [ ! -f "${CP_FILE}" ] || [ "${MODULE_DIR}/pom.xml" -nt "${CP_FILE}" ] || [ ! -d "${MODULE_DIR}/target/classes/ai/kompile/evaluation/benchmark" ]; then
    "${MVN_BIN}" -f "${REPO_ROOT}/pom.xml" -pl :kompile-evaluation -q \
        test-compile dependency:build-classpath -Dmdep.outputFile="${CP_FILE}"
fi

CLASSPATH="${MODULE_DIR}/target/classes:$(cat "${CP_FILE}")"
exec java -cp "${CLASSPATH}" ai.kompile.evaluation.benchmark.BenchmarkCli "${SUBCMD}" "${CLI_ARGS[@]}"
