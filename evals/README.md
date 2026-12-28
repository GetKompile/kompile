# Kompile Pure-Java Evaluation Harness

Zero Docker, zero Python, zero PyTorch — runs directly on the host JVM (`ai.kompile.evaluation.benchmark` in `kompile-evaluation`) via **`evals/run.sh`**, driving either Kompile's persistent ACP server (`kompile acp`) across all configured Kompile cloud/local providers or direct lightweight OpenAI-compatible HTTP runners (`--runner`).

> **Date Written & Baseline Disclaimer (2026-12-17):** All baseline scores cited in [`evals/GRAPH_BENCHMARK_FINDINGS.md`](GRAPH_BENCHMARK_FINDINGS.md) and [`docs/concepts/graph-benchmarks.md`](../docs/concepts/graph-benchmarks.md) were measured on **December 16–17, 2026** on **Anthropic Claude Opus 5.5** (`claude-opus-5-5`, via `--provider anthropic --auth oauth --credential default --model opus --effort low`) across **112 live-verified RAG/Graph/OfficeQA suites** (`1,380+` live cases) plus **6 full-dataset AI Agent Memory suites = 118 total live suites** (**0 runtime errors**), using **Claude Haiku** (`--crawl-model haiku`) for semantic `.kgraph` extraction and zero-LLM deterministic extraction for tabular/lexical suites. Re-run `evals/run.sh` locally when benchmarking newer models, vendors, or Kompile commits.

---

## Quickstart: Run Any Suite

```bash
# 1. Anthropic Claude Opus 5.5 (low) baseline — crawl once & evaluate paired arms:
evals/run.sh squadv1 --limit 12 --arms no-kb,rag,oracle-docs \
  --crawl-corpus true --project-dir /tmp/eval-squadv1 \
  --provider anthropic --auth oauth --credential default --model opus --effort low

# 2. Semantic `.kgraph` multi-hop 5-arm benchmark (Haiku extractor + Opus 5.5 evaluator):
evals/run.sh musique-hard --limit 8 --arms no-kb,rag,graph-rag,kompile-kb-agent,oracle-docs \
  --crawl-corpus true --project-dir /tmp/eval-musique-hard \
  --crawl-provider anthropic --crawl-auth oauth --crawl-credential default --crawl-model haiku \
  --provider anthropic --auth oauth --credential default --model opus --effort low

# 3. Deterministic zero-LLM tabular `.kgraph` benchmark (OfficeQA / WikiTableQuestions / FinQA / TAT-QA):
evals/run.sh wikitableqa --limit 12 --arms no-kb,rag,kompile-kb-agent,oracle-docs \
  --crawl-corpus true --project-dir /tmp/eval-wtq \
  --provider anthropic --auth oauth --credential default --model opus --effort low

# 4. Zero-cost in-process symbolic PSL verification (no LLM calls):
evals/run.sh graph --mode symbolic --in-process

# 5. Live symbolic grounding A/B (`no-kb` vs. `symbolic-kb`):
evals/run.sh graph --mode grounding --in-process --arms no-kb,symbolic-kb \
  --provider anthropic --auth oauth --credential default --model opus --effort low

# 6. Public HaluEval QA + Hallucination Detection:
evals/run.sh qa --mode both --limit 20 \
  --provider anthropic --auth oauth --credential default --model opus --effort low

# 7. AI Agent Long-Term Memory Benchmarks (Full LongMemEval-S 500, Full LoCoMo 1,986, BEAM 100K/500K/1M/10M):
evals/run.sh longmemeval --arms memory-timeline --limit 500 --top-k 20 --concurrency 4 --resume \
  --reuse-project evals/memory/projects/cache --job longmemeval-500-full \
  --provider anthropic --auth oauth --credential default --model opus --effort low --judge-model opus

evals/run.sh locomo --arms memory-timeline --limit 1986 --top-k 20 --concurrency 4 --resume \
  --reuse-project evals/memory/projects/cache --job locomo-1986-full \
  --provider anthropic --auth oauth --credential default --model opus --effort low --judge-model opus

evals/run.sh beam-10m --arms memory-observer --limit 20 --top-k 20 --observer-model haiku --observer-concurrency 4 \
  --concurrency 2 --resume --reuse-project evals/memory/projects/cache \
  --provider anthropic --auth oauth --credential default --model opus --effort low --judge-model opus

# 8. Chat Tokens-Per-Second (tok/s) & Serving-Latency Evals (Kompile chat vs direct SSE):
#    Always preview the token & worst-case USD ceiling first with --plan-only (0 requests sent):
evals/run.sh chat-speed --plan-only --arms kompile-chat,direct-api \
  --provider openrouter --model openai/gpt-4o-mini --max-tokens 256 \
  --input-price-per-1m 0.15 --output-price-per-1m 0.60

#    Run interactive decode tok/s + TTFT/TTFAT/TPOT/ITL p95 with a hard --max-cost-usd circuit breaker:
evals/run.sh chat-speed --arms kompile-chat,direct-api --limit 5 --max-tokens 256 \
  --max-cost-usd 0.25 --input-price-per-1m 0.15 --output-price-per-1m 0.60 \
  --provider openrouter --credential default --model openai/gpt-4o-mini

#    Prefill scaling (512/2048/8192 tok), prompt-cache speedup, or parallel concurrency goodput:
evals/run.sh chat-prefill --plan-only --prompt-tokens 512,2048,8192 --provider anthropic --model sonnet
evals/run.sh chat-cache --plan-only --cache-warm-turns 3 --provider anthropic --model sonnet
evals/run.sh chat-concurrency --plan-only --concurrency 1,2,4 --slo-ttft-ms 2000 --slo-tpot-ms 50 --provider vllm --model Qwen/Qwen2.5-7B-Instruct
```

---

## Comparing Vendors, Small Models & Local Models on the Same Index

Crawl a dataset **once** into `--project-dir /tmp/eval-<suite>`, then pass `--reuse-project /tmp/eval-<suite>` for every vendor or local model so every run queries the **exact same BM25 index and `.kgraph`**:

```bash
# Cross-vendor small model via Kompile ACP (uses Kompile managed credentials; auto-passes `--no-tools` on non-agent arms):
evals/run.sh squadv1 --limit 12 --arms no-kb,rag,oracle-docs \
  --reuse-project /tmp/eval-squadv1 \
  --job squadv1-openrouter-4omini \
  --provider openrouter --credential default --model openai/gpt-4o-mini

# Kompile native local model (auto-boots LocalServingRuntimePool once and stays warm across turns; supports `kompile-kb-agent`):
evals/run.sh squadv1 --limit 12 --arms no-kb,rag,kompile-kb-agent,oracle-docs \
  --reuse-project /tmp/eval-squadv1 \
  --job squadv1-local \
  --provider local --model <local-model-id-or-.sdz-path>

# Ollama / vLLM / LM Studio / llama.cpp / SameDiff-LLM via Kompile ACP (full tool-using `kompile-kb-agent` support):
evals/run.sh hotpotqa --limit 12 --arms no-kb,rag,kompile-kb-agent,oracle-docs \
  --reuse-project /tmp/eval-hotpotqa \
  --provider ollama --model qwen2.5:7b

# Direct lightweight OpenAI-compatible HTTP runner (zero ACP overhead, auto-strips `<think>...</think>`, 300s default timeout):
evals/run.sh popqa --limit 12 --arms no-kb,rag,oracle-docs \
  --reuse-project /tmp/eval-popqa \
  --runner vllm --api-base http://localhost:8000/v1 --model Qwen/Qwen3-8B

# OpenAI / Codex, DeepSeek, Groq, Gemini, xAI, Together, Fireworks, Z.AI:
evals/run.sh popqa --limit 12 --arms no-kb,rag,oracle-docs \
  --reuse-project /tmp/eval-popqa \
  --provider openai --auth oauth --credential kompile-3 --model <model-id>
```

> **Automatic `--no-tools` isolation:** `JudgeLlm.KompileAcpClient` automatically passes `--no-tools` to `kompile acp` on `no-kb`, `rag`, `graph-rag`, and `oracle-docs` arms (leaving full Kompile MCP tools enabled only on `kompile-kb-agent`). This prevents small/cross-vendor models from leaking global memory tools, prevents provider tool-result 400 errors, and eliminates prompt bloat on local models.

---

## Available Subcommands (118+ Live-Verified Suites)

| Family | Subcommands (`evals/run.sh <subcommand>`) | Runner Class |
|---|---|---|
| **Core & Grounding** | `qa` (`halueval`), `graph`, `retrieval`, `coding` | `QaHallucinationBenchmarkRunner`, `GraphBenchmarkRunner`, `RetrievalBenchmarkRunner`, `CodingHarnessBenchmarkRunner` |
| **Chat Throughput & Serving (`tok/s`)** | `chat-speed` (`tok-s`, `tps`, `chat-tps`), `chat-prefill`, `chat-cache`, `chat-concurrency` | `ChatThroughputBenchmarkRunner` (`kompile-chat`, `kompile-chat-tools`, `direct-api` OpenAI/Anthropic SSE, `claude-code`; `--plan-only` + `--max-cost-usd`) |
| **Agentic Ecosystem (Security, Policy & SWE)** | `agentdojo` (`agentdojo-banking`), `tau2-retail` (`tau2`), `swebench-verified` (`swebench`) | `AgentDojoBenchmarkRunner` + `AgentDojoMcpServer`, `Tau2BenchmarkRunner` + `Tau2RetailMcpServer`, `SweBenchBenchmarkRunner` |
| **Binary Formats (`.xlsx`/`.pdf`) & Dense SameDiff Hybrid** | `binary-dense` (`binary-formats`, `dense-hybrid`) | `BinaryAndDenseEvalRunner` (`ExcelLoaderImpl` + `PdfExtendedLoaderImpl` + `bge-base-en-v1.5` hybrid vs BM25) |
| **AI Agent Long-Term Memory (6 Results)** | `longmemeval`, `locomo`, `beam`, `beam-100k`, `beam-500k`, `beam-1m`, `beam-10m` | `MemoryBenchmarkRunner` + `MemoryBenchmarkScorer` |
| **OfficeQA, Financial & Tabular** | `officeqa`, `officeqa-pro`, `officeqa-full`, `officeqa-pro-v2`, `tatqa`, `finqa`, `convfinqa`, `financebench`, `wikitableqa` (`wtq`), `multihiertt`, `tablebench`, `docfinqa`, `docmath`, `hitab`, `tabmwp`, `bizbench-sec`, `bizbench-codetatqa`, `bizbench-codefinqa`, `bizbench-convfinqa`, `chartqa`, `scitableqa` | `OfficeQaBenchmarkRunner` + `OfficeQaScorer` |
| **Multi-Hop, GraphRAG, KGQA, Logic, Robustness & Verification** | `hotpotqa`, `multihop-rag`, `musique`, `musique-hard`, `2wikimultihop` (`2wiki`), `hybridqa`, `frames`, `hover`, `fever`, `strategyqa`, `scifact`, `wice`, `scitab`, `infotabs`, `averitec`, `climate-fever`, `healthver`, `vitaminc`, `proofwriter`, `folio`, `logiqa`, `ropes`, `cwq`, `webqsp`, `logic2text`, `faitheval`, `halubench`, `tabfact`, `graphrag-bench-medical`, `graphrag-bench-novel`, `rgb-integration`, `rgb-counterfactual`, `rgb-negative`, `ragtruth` | `MultiHopRagBenchmarkRunner` + `MultiHopQaScorer` |
| **RAGBench (8 Domains)** | `ragbench --ragbench-domain delucionqa\|techqa\|covidqa\|expertqa\|hagrid\|msmarco\|emanual\|cuad` | `MultiHopRagBenchmarkRunner` + `MultiHopQaScorer` |
| **Legal, Regulatory & 10-K** | `legalbench-cuad`, `legalbench-cuad-law`, `legalbench-cuad-assign`, `legalbench-contractqa`, `legalbench-privacy`, `legalbench-maud`, `legalbench-lobbying`, `lexglue-casehold`, `lexglue-ledgar`, `lexglue-scotus`, `contractnli`, `financial-qa-10k`, `finder` | `MultiHopRagBenchmarkRunner` + `MultiHopQaScorer` |
| **Multilingual (18 Languages / 11 Scripts)** | `tydiqa`, `xquad`, `korquad`, `cmrc2018` | `MultiHopRagBenchmarkRunner` + `MultiHopQaScorer` |
| **Long-Doc, Dialogue, Reading, Biomedical & Open QA** | `narrativeqa`, `quality`, `longbench-v2`, `qasper`, `qmsum`, `asqa`, `coqa`, `clapnq`, `multidoc2dial`, `qtsumm`, `timeqa`, `record`, `race`, `squadv1`, `squadv2`, `adversarialqa`, `drop`, `triviaqa`, `natural-questions` (`nq`), `newsqa`, `wikiqa`, `msmarco`, `popqa`, `bamboogle`, `bioasq`, `pubmedqa`, `medmcqa`, `sciq`, `openbookqa`, `qasc`, `boolq`, `multirc`, `fetaqa` | `MultiHopRagBenchmarkRunner` + `MultiHopQaScorer` |

---

## How Benchmarks Are Ported & Executed

1. **Zero-Python Ingestion:** Upstream JSON/JSONL/TSV/ZIP/Parquet files are fetched directly via Java `HttpClient` (with streaming Jackson parsing for large datasets) from GitHub, Hugging Face Datasets Server, Google Research, Project Gutenberg, Wikipedia, and NCBI PubMed, then cached under `evals/*/datasets/`.
2. **Real Corpus Crawling:** Passages, tables, filings, and articles are materialized as real `.md`/`.txt` files and crawled via `kompile project crawl` (`KompileLocalMcpClient`). Lexical/tabular arms auto-default to zero-LLM `LOADING,MARKDOWN_EXTRACTION,CHUNKING,LEXICAL_INDEX` + `LocalTableGraphExtractor`; semantic graph arms run `GRAPH_EXTRACTION` with `--crawl-model`.
3. **Official Python Scorers Ported to Java:** `OfficeQaScorer` (Databricks numeric tolerance `Acc@0%/1%/5%` + unit/scale normalization), `MultiHopQaScorer` (SQuAD/HotpotQA/MuSiQue/TriviaQA token F1, EM, multi-alias max, MC letters, abstention, `Hits@4`/`MAP@10`/`MRR@10`/`GoldDocCov`), and `SymbolicGroundingMetrics` / `RagJudgeMetrics`.
4. **Reports:** Every run writes paired Markdown and JSON comparison reports (`<runs-dir>/<job>-compare.{md,json}`) with per-case deltas and win/tie/loss summaries.

---

## Full Findings & Documentation

- **Full 112-suite scoreboard & per-run artifact index (`2026-12-17`):** [`evals/GRAPH_BENCHMARK_FINDINGS.md`](GRAPH_BENCHMARK_FINDINGS.md)
- **Published documentation guide (with cross-vendor protocol & porting breakdown):** [`docs/concepts/graph-benchmarks.md`](../docs/concepts/graph-benchmarks.md)
