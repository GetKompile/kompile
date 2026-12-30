# Blog Post Draft: Why Flat `MEMORY.md` Files Stop Working at Week Four (and How to Upgrade Without Vendor Lock-In)

> **Channel:** Canonical post on [Kompile Substack](https://getkompile.substack.com/), then cross-post to [Kompile Medium](https://medium.com/kompile) with canonical URL pointing back to Substack and `?utm_source=medium&utm_medium=blog` on outbound links.  
> **Companion Docs Walkthrough:** `https://docs.getkompile.com/getting-started/markdown-memory-to-harness-walkthrough`  
> **Suggested Substack Slug:** `flat-markdown-memory-vs-harness-memory-stack`

---

**Title:** Why Flat `MEMORY.md` Files Stop Working at Week Four (and How to Upgrade Without Vendor Lock-In)  
**Subtitle:** Vendor-agnostic Markdown is the right storage format—not the whole memory stack. Here is how to keep plain git-friendly files while gaining ranked recall, deterministic enforcement, and 91.8% LoCoMo accuracy at $0 ingest cost.

---

If you use coding agents seriously, you have almost certainly built some version of the **vendor-agnostic Markdown memory layout**: an `AGENTS.md` or `CLAUDE.md` at the root of your repo, a `MEMORY.md` index, maybe a `docs/decisions/` folder or a `~/.hermes/memories/` scratchpad.

And to be clear: **starting with plain Markdown is the right call.**

Markdown is inspectable in `git diff`, editable by humans, portable across Claude Code, Codex, OpenCode, and local models, and free from cloud memory vendor lock-in. Nobody wants their team's engineering judgment trapped inside a hosted SaaS black box.

**The problem is not Markdown as a file format. The problem is expecting a flat folder of Markdown files to behave like a memory stack.**

### What Breaks Around Week Four

For the first two weeks, pasting `AGENTS.md` or `MEMORY.md` into the prompt feels magical. By week four on an active repository, six predictable failures creep in:

1. **You either pay for everything or miss what matters.** Dumping a 600-line rules file into every turn burns tokens on unrelated notes—and once you split it into 40 topic files, the agent has to guess filenames or burn turns grepping blindly.
2. **Stale notes quietly contradict new ones.** Flat Markdown has no lineage. An old workaround from two months ago sits three lines above the new rule that replaced it, and the agent happily follows the outdated one.
3. **Active hazards drown in old preferences.** A live production gotcha looks identical to a formatting preference from six weeks ago.
4. **Long sessions forget what they loaded.** Context compaction trims earlier turns; unless the harness explicitly re-delivers loaded memory files, the agent drifts right back into old mistakes.
5. **Advisory prose is not enforcement.** Writing *"always check `policy.md` before modifying an order"* inside a Markdown file is a polite suggestion. In our live **τ²-bench Retail** runs (`N = 8` official test tasks × 2 trials = 32 live Claude Opus 5.5 episodes), putting `policy.md` in the prompt alone achieved only **`pass^2 = 0.250` (`2/8`)** multi-turn consistency. Enforcing the exact same `policy.md` inside a harness memory gate **doubled consistency to `pass^2 = 0.500` (`4/8`, `+25.0 pp`)** with less than a second of median overhead (`+0.9s`).
6. **Memory fragments across tools and machines.** Claude Code saves to `~/.claude/`, Codex reads `AGENTS.md`, Hermes writes to `~/.hermes/`, and your build workstation knows nothing about the bug your laptop just solved.

### The False Choice: Flat Scratchpad vs. Hosted Memory SaaS

Most developers assume they have to pick between two extremes:
- **Option A:** Keep manually curating flat `MEMORY.md` / `AGENTS.md` files by hand and living with context bloat, rot, and amnesia.
- **Option B:** Hand your repo's institutional knowledge over to a hosted cloud memory API that charges per-turn LLM extraction fees just to paraphrase your notes into an opaque database.

We built **[Kompile](https://www.getkompile.com/?utm_source=substack&utm_medium=markdown_memory_post)** (Apache-2.0 open source) around a third option: **keep plain, human-readable Markdown on your own disk, and wrap a real harness memory stack around it—one layer at a time.**

---

### A 5-Stage Walkthrough: Keep Your Files, Upgrade the Stack

You do not need to abandon Claude Code, Codex, OpenCode, or Hermes—and you do not need to rewrite a single existing Markdown file on day one.

#### Stage 0: Discover What You Already Have (Zero Migration)
Install Kompile in one line and run `kompile onboard`:

```bash
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
cd /path/to/your-repo && kompile onboard
```

Kompile plugs underneath your existing coding CLI over standard **MCP** (Model Context Protocol—the open tool bridge coding CLIs use to call external capabilities). Run `memory action=discover_harnesses` and Kompile automatically finds your existing Claude Code, Codex, Hermes, Antigravity, Gemini, Qwen, and OpenCode memory folders read-only (skipping credentials and auth files). You can search across all of them immediately (`include_harnesses=true`) or import specific rules when ready.

#### Stage 1: Give Your Markdown Scope, Types, and Lineage
Kompile separates plain-text memory into two obvious folders:
- **`~/.kompile/memory/`** — personal preferences and standing rules across every repo you touch.
- **`<project>/.kompile/memory/`** — architecture decisions, build workarounds, and runbooks for one repository.

Each memory is still a plain `.md` file, tagged with a lightweight YAML header (`user`, `feedback`, `project`, or `reference`), and automatically indexed in `MEMORY.md`. When a decision changes next month, saving the replacement with `supersedes="<old-name>"` cleanly retires the outdated rule instead of leaving conflicting bullets side by side.

#### Stage 2: Budgeted Pre-Turn Injection + `$0` Local Ranked Recall
Instead of pasting a giant file into every prompt, Kompile builds a bounded **`<memory_context>`** envelope before each turn:
- **Open project incidents go first** in a reserved budget so active warnings can never be buried.
- **`MEMORY.md` fits inside a smart `4,000`-char budget** (standing rules first, then newest entries), with repeated headers deduplicated on the wire to keep prompt caching intact.
- **Top 3 task-relevant memories** auto-inject per prompt (`2,400` chars max), and compaction automatically reloads previously read memories.

When an agent needs deeper recall, `memory action=recall` runs locally over SQLite FTS5 + BM25—blending text match, smooth **60-day recency decay**, a **`1.15×` boost for standing rules**, and usage frequency at **`$0.00` LLM ingest cost**. When keywords diverge from the phrasing in your notes, `semantic_memory` adds local similarity search (zero-setup TF-IDF out of the box, or local dense vectors when you add `local-runtime`).

#### Stage 3: Enforcement, Self-Cleaning Hygiene, and File-Scoped Notes
- **Deterministic turn-end memory gate (ON by default):** In `SMART` mode, if no matching memory was auto-injected for a substantive task, the harness requires a real `memory action=recall` before the agent delivers its final answer—zero extra LLM judge spend, and easy to toggle (`/enforcer memory off`).
- **Ambient Memory Gardener (`ambient_garden`):** Periodically flags near-duplicates, notes untouched for 90+ days, and contradictions; `memory action=prune` previews stale cleanups in dry-run mode before touching a file.
- **Right tool for the right scope:** Pin file-specific traps directly to a source file with `file_note` (surfaced automatically whenever an agent inspects that file), and search past work across CLIs with `transcript_search`.

#### Stage 4: Peer Sync Across Machines & Verifiable `.kgraph` Grounding
When you work across a laptop and a build workstation, pair them directly over pinned mutual TLS (`kompile peer`) or sync through your own S3/R2 bucket (`kompile sources`)—still zero cloud memory SaaS. And when prose notes aren't enough because you need exact arithmetic or citation-backed answers over spreadsheets and PDFs, add `kompile install local-runtime` to build portable **`.kgraph`** knowledge graphs with deterministic table rollups (`graph_aggregate`) and `SUPPORTED` / `REFUTED` / `UNKNOWN` verification (`ask_graph_verify`).

---

### Does This Actually Beat Full-Context Markdown and Cloud Memory SaaS?

We benchmarked Kompile's local memory stack across **6 official long-term agent memory benchmarks** (December 17, 2026, Claude Opus 5.5 low effort, **0 runtime errors**, official verbatim rubric judges):

| Benchmark | Evaluated Scope | Published Reference Baselines | Kompile Default (`$0` Local Ingest) |
|---|---:|---|---|
| **LongMemEval-S** | **`500 / 500`** *(full official dataset)* | Zep `71.2%` · Supermemory `81.6%` · Emergence `86.0%` | **`88.6%`** (`443/500`, **`99.4%` SessRecall**, `10.8s` p50) |
| **LoCoMo** | **`1,986 / 1,986`** *(full official dataset)* | Mem0 `66.9%` · Full-Context `72.9%` · Letta `74.0%` · Zep `75.1%` · Memobase `75.8%` | **`91.8%`** (`1,823/1,986`, **`99.1%` SessRecall**, `6.8s` p50) |
| **BEAM (`100K–10M`)** | `20` stratified per tier | Multi-session synthesis at scale | **`78.8%`** (100K) · **`71.3%`** (500K) · **`78.3%`** (1M); optional Haiku Observer at 10M lifts event ordering **`+51.1 pts`** (`15.8% → 66.9%`) |

*(Full per-ability breakdowns and methodological disclaimers live in our [Long-Term Memory Benchmarks](https://docs.getkompile.com/concepts/memory-benchmarks?utm_source=substack&utm_medium=markdown_memory_post) report.)*

The headline lesson surprised even us: **verbatim, well-indexed plain text on disk (`$0` ingest cost) beats lossy LLM-summarized cloud memory services by `+16 to +25 points` on full LoCoMo (`1,986` questions) and outperforms Zep, Supermemory, and Emergence on full LongMemEval-S (`500` questions).** You only need LLM-assisted observation once histories cross the multi-million-token (`1M–10M`) mark.

---

### Try the Walkthrough on One Repo Today

You don't need to migrate your workflow to test it. Start with your existing `AGENTS.md` or `MEMORY.md` and walk through Stage 0 → Stage 4 in under 10 minutes:

- **[Read the Full Step-by-Step Docs Walkthrough →](https://docs.getkompile.com/getting-started/markdown-memory-to-harness-walkthrough?utm_source=substack&utm_medium=markdown_memory_post)**
- **[Inspect the 6 Memory Benchmarks (LongMemEval, LoCoMo, BEAM) →](https://docs.getkompile.com/concepts/memory-benchmarks?utm_source=substack&utm_medium=markdown_memory_post)**
- **[Explore Kompile Open Source (Apache-2.0) →](https://www.getkompile.com/open-source?utm_source=substack&utm_medium=markdown_memory_post)**
- **[Need Managed Cloud or On-Premise for Your Team? →](https://www.getkompile.com/#contacts?utm_source=substack&utm_medium=markdown_memory_post)**
- **[Join the Kompile Discord →](https://discord.gg/wjbxqVZFdF)**

---

### Ready-to-Post Social Hooks

**LinkedIn:**  
Flat `AGENTS.md` and `MEMORY.md` files are the right storage format—just not the whole memory stack. By week four on an active repo, flat Markdown hits context bloat, silent contradictions, compaction amnesia, and rules agents politely ignore (on τ²-bench Retail, `policy.md` in the prompt alone scored `pass^2 = 0.250`, vs `0.500` when enforced by a harness). Even more surprising: keeping plain Markdown on disk with a local ranked search + timeline engine (`$0` LLM ingest cost) hit **91.8%** on full LoCoMo (`1,986/1,986`) and **88.6%** on full LongMemEval-S (`500/500`)—beating hosted memory APIs like Mem0, Zep, and Supermemory without vendor lock-in. Full 5-stage walkthrough (keeping your existing CLI) in our new post + docs → [Substack / Docs link]

**X / Short:**  
Plain Markdown is the right *format* for agent memory—not the whole *stack*. Keeping git-friendly `.md` files on disk while adding budgeted injection, BM25+recency recall (`$0` ingest), `supersedes` lineage, and a turn-end recall gate hit **91.8%** on full LoCoMo (`1,986` Qs) and **88.6%** on full LongMemEval-S (`500` Qs)—beating Mem0/Zep/Supermemory with zero cloud DB. 5-stage walkthrough → [Substack / Docs link]
