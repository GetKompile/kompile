---
title: From Flat Markdown "Memory" to a Full Harness Memory Stack
description: A practical comparison of vendor-agnostic Markdown layouts (AGENTS.md, CLAUDE.md, MEMORY.md) versus a structured local harness memory stack — plus a 5-stage walkthrough into Kompile's plain-text memory, ranked recall, gardening, peer sync, and .kgraph verification.
---

# From Flat Markdown "Memory" to a Full Harness Memory Stack

Almost every engineering team using AI coding agents starts in the same place: a handful of vendor-agnostic Markdown files committed to the repository or kept in a home folder — `AGENTS.md`, `CLAUDE.md`, `MEMORY.md`, `USER.md`, or a `docs/decisions/` folder.

**That is a good place to start.** Plain Markdown is human-readable, works in `git diff`, locks you into zero vendors, and runs with every coding CLI.

The trouble shows up around week four, when a single repo has accumulated dozens of lessons, multiple engineers or agents are editing in parallel, and your "memory file" quietly stops working. This walkthrough explains **why flat Markdown breaks down at scale** and walks you step by step — without throwing away plain Markdown or your existing coding CLI — from a single `MEMORY.md` to Kompile's full local memory stack.

> [!TIP]
> **Keep your files, upgrade the engine underneath them.** Kompile never locks your memories inside a proprietary cloud database. Everything stays in plain, git-friendly Markdown under **`~/.kompile/memory/`** (your personal rules across all repos) and **`<project>/.kompile/memory/`** (rules and facts for one repository).

---

## 1. Flat Markdown vs. a Harness Memory Stack

Before changing anything, it helps to see what plain Markdown handles well and where a real harness makes a measurable difference:

| Capability | Vendor-Agnostic Flat Markdown (`AGENTS.md` / `MEMORY.md`) | Kompile Harness Memory Stack (Plain Markdown + Local Engine) |
|---|---|---|
| **Storage format** | Plain `.md` files in repo or `$HOME` | **Still plain `.md` files** (`~/.kompile/memory/` + `<project>/.kompile/memory/`) with lightweight YAML frontmatter |
| **How rules reach the model** | Full file pasted into the system prompt every turn (or manually `@`-mentioned) | **Budgeted `<memory_context>` auto-injection**: open incidents first, standing rules prioritized inside a `4,000`-char index budget, plus top 3 query-matched memories per turn |
| **When notes grow past 50+ entries** | Context bloat, higher token bills, or silent mid-file truncation | **Ranked local search (`SQLite FTS5 + BM25`)** blending keyword match, 60-day recency decay, `1.15×` standing-rule boost, and usage frequency — plus local `semantic_memory` |
| **Preventing stale / conflicting notes** | Manual cleanup (rarely happens) | **`supersedes` lineage on save**, background **`ambient_garden`** (flags duplicates, 90+ day staleness, and contradictions), and dry-run **`memory action=prune`** |
| **Making sure the agent actually checks memory** | Polite prompt instruction (easy for agents to skip or lose after compaction) | **Deterministic turn-end memory gate** (`SMART` mode ON by default, zero LLM judge cost) + automatic **compaction reload** |
| **Working across CLIs & machines** | Fragmented across `~/.claude/`, `~/.codex/`, `~/.hermes/`, laptop vs. build box | **Cross-harness discovery** (`discover_harnesses` / `import_harness`), unified `transcript_search`, and **pinned-TLS peer sync** (`kompile peer`) or your own S3/R2 bucket |
| **Verifying factual claims over docs/tables** | Prose notes only — no provenance or arithmetic checks | Optional **`.kgraph` knowledge graph** (`crawl_source`, `graph_aggregate`, `ask_graph_verify` returning `SUPPORTED` / `REFUTED` / `UNKNOWN` with citations) |

### Six Failure Modes You Hit With Flat Markdown Alone

1. **The "dump everything or miss everything" trap:** Pasting a 600-line `AGENTS.md` into every prompt wastes context tokens on unrelated sections. Splitting it into 40 Markdown files forces the model to guess filenames or burn tool calls grepping blindly.
2. **Silent rot and contradictions:** One note says *"run integration tests with flag A"*; three months later a second note says *"flag A is deprecated, use flag B."* Flat files have no `supersedes` pointer, so the agent picks whichever paragraph appears first.
3. **Zero priority for active hazards:** A critical open incident gets buried below twenty historical preferences because flat Markdown treats every bullet with equal weight.
4. **Compaction amnesia:** In long sessions, context compaction drops earlier instructions unless the harness explicitly re-injects loaded memories and skills.
5. **Unenforced rules:** Telling an agent *"always check `policy.md` first"* in a Markdown prompt is advisory, not deterministic. On **τ²-bench Retail** (`N = 8` official test tasks × 2 trials = 32 live Claude Opus 5.5 episodes), putting `policy.md` in the prompt alone achieved **`pass^2 = 0.250`** (`2/8`), whereas enforcing the exact same `policy.md` as a Kompile Required Workflow Memory + Enforcer **doubled multi-turn consistency to `pass^2 = 0.500`** (`4/8`, `+25.0 pp`) with `<1s` median overhead.
6. **Multi-tool, multi-machine drift:** Your Claude Code session on your laptop learns a build workaround; your Codex or OpenCode session on the workstation hits the exact same error an hour later because nothing bridges the two folders.

---

## 2. Gradual Walkthrough: Upgrade One Layer at a Time

You do not need to adopt everything on day one. Follow the five stages below in order and stop at whichever layer fits your workflow today.

```mermaid
flowchart LR
    S0["Stage 0 · Keep Existing .md\nAGENTS.md · CLAUDE.md · MEMORY.md\n(discover_harnesses)"]
    S1["Stage 1 · Scoped Typed Memory\n~/.kompile/memory/ & .kompile/memory/\n(save · supersedes · MEMORY.md index)"]
    S2["Stage 2 · Budgeted Injection & Recall\n<memory_context> · BM25 + Recency\nsemantic_memory ($0 ingest)"]
    S3["Stage 3 · Enforcement & Hygiene\nTurn-End Memory Gate · ambient_garden\nfile_note · transcript_search"]
    S4["Stage 4 · Federation & Grounding\nkompile peer (mTLS) · sources (S3/R2)\n.kgraph + ask_graph_verify"]

    S0 --> S1 --> S2 --> S3 --> S4
```

---

### Stage 0: Start With the Markdown Files You Already Have (2 Minutes)

Keep your existing `AGENTS.md`, `CLAUDE.md`, `MEMORY.md`, or Hermes memory files untouched. Install the slim Kompile CLI (zero cloud database, zero background servers required):

```bash
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
cd /path/to/your-repo
kompile onboard
```

If you want to keep using Claude Code, Codex, OpenCode, Hermes, or Antigravity as your primary CLI, attach Kompile as a local **MCP (Model Context Protocol)** sidecar (a standard tool bridge that lets external agents call Kompile's memory tools). See **[Peer-Synced Recall & Local Search for Any Harness](../concepts/memory-layer-for-other-harnesses.md)** for drop-in configs.

Now ask your agent (or run in `kompile chat`):

> *"Run `memory` with `action="discover_harnesses"` to show what existing Markdown memories are on this machine."*

Kompile scans read-only locations across Claude Code (`CLAUDE.md`, `~/.claude/projects/.../memory/`), Codex (`AGENTS.md`, `~/.codex/memories/`), Hermes (`~/.hermes/memories/`), Antigravity, Gemini, Qwen, and OpenCode — strictly skipping credentials and auth files.

- Want to search those existing files immediately without migrating them? Pass `include_harnesses=true` to `memory action=recall`.
- Want to pull a specific rule into Kompile's unified store? Call `memory action=import_harness`.

---

### Stage 1: Move From One Flat File to Scoped, Typed Markdown

Before writing your first managed memory, understand the two plain-text folders Kompile uses:

- **`~/.kompile/memory/` (Global scope):** Personal workflow preferences and standing rules that apply to every repo you touch.
- **`<project>/.kompile/memory/` (Project scope):** Architecture decisions, build traps, and runbooks specific to the current repository.

Instead of appending another bullet to a growing wall of text, save a **typed memory** with one of four clear categories (`user`, `feedback`, `project`, or `reference`):

```json
{
  "action": "save",
  "scope": "project",
  "memoryType": "feedback",
  "name": "staging-migrations-require-dry-run",
  "description": "Always run db:migrate --dry-run before applying schema changes in staging",
  "content": "Staging shares read replicas with analytics jobs. Run `db:migrate --dry-run` first and confirm zero full-table locks before applying."
}
```

**What Kompile writes to disk:**
1. A clean, git-friendly Markdown file with YAML frontmatter under `.kompile/memory/feedback/staging_migrations_require_dry_run.md`.
2. An updated summary line in `.kompile/memory/MEMORY.md` (automatically rolling older index entries into archive index files when the index grows large).

**When a rule changes next month**, save the replacement with `supersedes`:

```json
{
  "action": "save",
  "scope": "project",
  "memoryType": "feedback",
  "name": "staging-migrations-use-online-ddl",
  "supersedes": "staging-migrations-require-dry-run",
  "description": "Use online-ddl wrapper for staging migrations (replaces manual dry-run rule)",
  "content": "The online-ddl wrapper now enforces lock timeouts automatically. Always invoke `scripts/migrate-online.sh` instead of raw `db:migrate`."
}
```

No stale bullet left behind to confuse future sessions — and your full decision history stays inspectable in plain text.

---

### Stage 2: Budgeted Pre-Turn Injection + Ranked Local Search (`$0` Ingest)

Once you have dozens (or hundreds) of memories, pasting everything into the system prompt stops working. Before every turn, Kompile builds a bounded **`<memory_context>`** block automatically:

```text
<memory_context>
  1. [Relevant incidents — warn-only historical evidence]   # Reserved leading budget
  2. [Persistent memory]                                    # Global + Project MEMORY.md (4,000-char smart budget)
  3. [Task-relevant memories]                               # Top 3 query-matched bodies (2,400 chars max)
  4. [Previous conversations]                               # Matching past transcripts (if budget allows)
  5. [Retrieved documents]                                  # Connected RAG hits (if budget allows)
</memory_context>
```

**Why this beats pasting flat Markdown:**
- **Active warnings stay at the top:** Open project incidents from `IncidentStore` have a reserved leading slot so a large `MEMORY.md` never pushes an active regression warning out of view.
- **Standing rules beat stale chatter:** Inside the `4,000`-char index budget, Kompile selects standing rules/mandates first, then newest entries — and deduplicates repeated index headers across multi-turn HTTP requests so prompt caching stays hot.
- **Compaction reload:** When a long session compacts, Kompile automatically re-delivers previously loaded memory files and skills.
- **Multi-signal local recall (`memory action=recall`):** Backed by a local SQLite FTS5 + BM25 index, recall scores every memory using four signals:
  - BM25 text match
  - Smooth **60-day recency decay**
  - **`1.15×` boost** for `feedback` and `user` standing rules
  - Up to **`+20%` usage boost** for frequently recalled entries
- **Conceptual recall (`semantic_memory`):** When your prompt uses different words than the original note, `semantic_memory` searches by similarity using fast local TF-IDF out of the box (and upgrades automatically to local dense embeddings once `local-runtime` is installed).

---

### Stage 3: Enforcement, Hygiene, File Notes & Cross-Harness History

Good memory is not only about writing notes — it is about **making sure agents consult them and keeping them clean over months of work**:

1. **Deterministic turn-end memory gate (ON by default):**
   In `SMART` mode, if `<memory_context>` already injected matching memories for the turn (or the user sent a short continuation like `"proceed"`), the agent answers immediately. Otherwise, the harness requires a real `memory action=recall` before the agent delivers a final answer — zero extra LLM judge calls, and configurable anytime with `/enforcer memory off`.
2. **Ambient Memory Gardener (`ambient_garden`) & Safe Pruning (`memory action=prune`):**
   Every 30 minutes (or on demand), Kompile scans your memory directory to flag near-duplicates, notes untouched for **90+ days**, and contradictory rules, proposing clean consolidations. Running `memory action=prune` defaults to a read-only dry run before archiving anything (`apply=true`).
3. **Right scope for the right fact:**
   - Use **`memory`** for repo-wide or personal standing rules and decisions.
   - Use **`file_note`** to pin a trap directly to one source file (for example, *"never remove this lock ordering in `OrderBook.java`"*). Kompile surfaces it automatically whenever an agent opens that file via `file_context`.
   - Use **`transcript_search`** to look up how a bug was fixed last week across Claude Code, Codex, OpenCode, Hermes, Antigravity, and Kompile sessions.
   - Use **`progress`** for throwaway per-session handoff reports (`/progress-reports`) so temporary status noise never pollutes durable memory.

---

### Stage 4: Graduate to Multi-Machine Peer Sync & Verifiable `.kgraph` Facts

When one machine or prose notes are no longer enough, add only the pieces you need:

- **Sync memory across laptop and workstation (zero cloud memory SaaS):**
  Pair two machines over pinned mutual TLS with `kompile peer` (see **[Connecting Peers & Remote Storage](./peer-walkthroughs.md)**), or point `kompile sources` at your own S3 / R2 / MinIO bucket or shared folder. Query across machines on demand with `memory action=recall include_peers=true`.
- **Upgrade prose notes to verifiable `.kgraph` evidence:**
  When your agent needs to answer questions over hundreds of PDFs, contracts, or messy spreadsheets — where a Markdown summary would miss rows or hallucinate — install the optional local compute pack:
  ```bash
  kompile install local-runtime
  ```
  Crawl a folder into a portable **`.kgraph`** (a local knowledge graph file connecting entities, relationships, and structured table rows), then run exact rollups with `graph_aggregate` and citation-backed checks with `ask_graph_verify` (`SUPPORTED`, `REFUTED`, or `UNKNOWN`).

---

## 3. What the Benchmarks Show (Verified Numbers)

To test whether a structured local memory stack actually outperforms both flat full-context dumps and hosted cloud memory services, we ran **6 official long-term AI agent memory benchmarks** alongside **112 RAG, graph, and tabular suites** (`118` live suites total, **0 runtime errors**, evaluated Dec 16–18, 2026 on **Claude Opus 5.5**, low effort — see **[Long-Term Memory Benchmarks](../concepts/memory-benchmarks.md)** for full tables and methodology):

| Benchmark | Evaluated `N` | Reference Baselines | Kompile Default (`$0` Local Ingest) | Notes |
|---|---:|---|---|---|
| **LongMemEval-S** *(full official dataset)* | **`500 / 500`** | Zep `71.2%` · Supermemory `81.6%` · Emergence `86.0%` | **`88.6%`** (`443/500`, **`99.4%` SessRecall**, `10.8s` p50) | Zero LLM ingest cost (`$0.00`); `single-session-user` `98.6%`, `preference` `96.7%`, `temporal` `91.0%` |
| **LoCoMo** *(full official dataset)* | **`1,986 / 1,986`** | Mem0 `66.9%` · Full-Context `72.9%` · Letta `74.0%` · Zep `75.1%` · Memobase `75.8%` | **`91.8%`** (`1,823/1,986`, **`99.1%` SessRecall**, `6.8s` p50) | Beats Mem0/Zep/Letta/Memobase by **`+16 to +25 pts`** at `$0` ingest cost |
| **BEAM (`100K–10M` tokens)** *(stratified)* | `20` per tier | Long-horizon multi-session synthesis | **`78.8%`** (100K) · **`71.3%`** (500K) · **`78.3%`** (1M) | Adding optional Haiku `memory-observer` + temporal shards at 10M lifts `event_ordering` **`+51.1 pts`** (`15.8% → 66.9%`) and `summarization` **`+36.7 pts`** (`25.8% → 62.5%`) |
| **τ²-bench Retail** *(policy enforcement)* | `8` tasks × `2` trials (`32` episodes) | `policy.md` in prompt only: `pass^2 = 0.250` (`2/8`) | **Required Workflow Memory + Enforcer: `pass^2 = 0.500` (`4/8`)** | **2× multi-turn consistency (`+25.0 pp`)** with `+0.9s` median overhead |

> [!NOTE]
> **Honest scope note:** `LongMemEval-S` (`500/500`) and `LoCoMo` (`1,986/1,986`) are full official datasets; `BEAM` (`N = 20` per tier) and `τ²-bench` (`N = 8` × 2 trials) are stratified live slices. Verbatim `$0` local timelines outperform LLM-paraphrased memory through `500K–1M` tokens, while `1M–10M` multi-month histories benefit from adding Kompile's optional `memory-observer` + temporal shards.

---

## 4. Next Steps

- **[Persistent Memory Reference](../concepts/memory.md)** — full `memory` tool actions, ranking formula, and Enforcer controls
- **[Long-Term Memory Benchmarks](../concepts/memory-benchmarks.md)** — complete per-ability breakdowns for LongMemEval, LoCoMo, and BEAM `100K–10M`
- **[Peer-Synced Recall & Local Search for Any Harness](../concepts/memory-layer-for-other-harnesses.md)** — drop-in MCP configs for Claude Code, Codex, OpenCode, Hermes, and Antigravity
- **[Connecting Peers & Remote Storage](./peer-walkthroughs.md)** — pair two machines over pinned mutual TLS in 5 minutes
- **[Gradual Onboarding](./gradual-onboarding.md)** — choose between Web Harness (`:8081`), keeping your existing CLI, or adding `.kgraph` grounding
