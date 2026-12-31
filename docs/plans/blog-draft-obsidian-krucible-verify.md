# Blog Post Draft: Verify Any Claim Inside Obsidian — Local Knowledge Graphs Without Sending Your Vault to the Cloud

> **Channel:** Canonical post on [Kompile Substack](https://getkompile.substack.com/), then cross-post to [Kompile Medium](https://medium.com/kompile) with canonical URL pointing back to Substack and `?utm_source=medium&utm_medium=blog` on outbound links.  
> **Companion Docs Page:** `https://krucible.getkompile.com/analysts/obsidian`  
> **Suggested Substack Slug:** `verify-claims-inside-obsidian-local-kgraph`

---

**Title:** Verify Any Claim Inside Obsidian: Local Knowledge Graphs Without Sending Your Vault to the Cloud  
**Subtitle:** Highlight any sentence in your Obsidian notes and insert a cited `SUPPORTED`, `REFUTED`, or `UNKNOWN` callout backed by your local spreadsheets, PDFs, and vault links—zero cloud uploads required.

---

Analysts, operators, and researchers already keep their highest-value working context inside **Obsidian**: supplier call logs, tariff exceptions, contract clauses, product catalogs, and weekly review notes—all stored locally as plain Markdown files.

The friction starts the moment you need to fact-check a memo against twenty messy spreadsheets, scanned PDFs, and linked notes. Most AI tools force you into one of two broken workflows:
1. **Upload sensitive spreadsheets and notes to a cloud chat tab**, leaving your Obsidian vault behind and hoping the model does not hallucinate a row number or miscount a table.
2. **Rely on plain chunk-based search**, which splits tables mid-row and fails whenever a follow-up fact lives in a second document that shares zero keywords with your question.

We built the **Krucible Obsidian Plugin** (part of [Krucible](https://krucible.getkompile.com/?utm_source=substack&utm_medium=obsidian_post), our Apache-2.0 decision-support workbench built on [Kompile](https://www.getkompile.com/?utm_source=substack&utm_medium=obsidian_post)) so you can verify claims **without leaving Obsidian and without uploading a single note**.

---

### Why "Abstain When Evidence Is Missing" Changes Everything

When you are reviewing a supplier agreement, a 3-way invoice match, or a cold-chain fulfillment memo, a confident guess is worse than no answer at all.

Across our live **Claude Opus 5.5** benchmark suite (`evals/GRAPH_BENCHMARK_FINDINGS.md`, zero mocks, zero runtime errors):
- On **Multi-Domain Grounding** (`N = 20` clinical, financial, and enterprise cases with 12 unanswerable prompts), raw Opus scored **`0.100`** overall and abstained on only **`16.7%`** of unanswerable questions.
- Running the exact same model over a local **`.kgraph`** (a portable knowledge graph file built inside your project folder connecting entities, relationships, and structured table rows) with symbolic verification (`ask_graph_verify`) jumped to **`0.863` (`+76.3 pp`)**, achieved **`100%` abstention (`12/12`)**, and dropped fabrication to **`0.0%`**.
- On structured tables where LLMs quietly miscount rows even when given the full ground-truth filing (`oracle-docs`), deterministic table projection (`LocalTableGraphExtractor` + `graph_aggregate`, `$0` LLM crawl cost) swept **`12/12` (`1.000`)** on both **FinQA** (`N = 12` S&P 500 10-K tables, beating `oracle-docs 0.833`) and **WikiTableQuestions** (`N = 12` unseen tables, beating `oracle-docs 0.917`).

*(Transparency note: individual deep-dive suites use `N = 8–20` paired cases alongside our full 118-suite corpus so every run stays reproducible and auditable.)*

---

### Worked Example: Highlight-to-Verify Inside Obsidian in 5 Minutes

Everything runs strictly on your own computer. Global credentials stay in `~/.kompile/`; your project's `.kgraph` stays in your local Krucible workspace folder.

#### 1. Install Krucible and the Obsidian Plugin
Install Apache-2.0 Krucible locally:

```bash
curl -fsSL https://raw.githubusercontent.com/GetKompile/Krucible/main/install.sh | bash
```

Unzip `krucible-obsidian-bridge.zip` (from [krucible.getkompile.com/analysts/obsidian](https://krucible.getkompile.com/analysts/obsidian?utm_source=substack&utm_medium=obsidian_post) or your local `~/.krucible/` install) into:

```text
<your-obsidian-vault>/.obsidian/plugins/krucible-obsidian-bridge/
```

Enable **Krucible Decision Vault Bridge** under **Obsidian → Settings → Community Plugins**.

#### 2. Start the Local Loopback Bridge
Run this in your terminal so Obsidian can talk to Krucible on `localhost` (no notes or API keys leave your machine):

```bash
krucible acp --ws --port 9189
```

Paste the local URL it prints into **Obsidian → Settings → Krucible Decision Vault Bridge**.

#### 3. Index Your Working Vault, Spreadsheets & PDFs
Inside `krucible web` or `krucible chat`, run `/krucible-ingest` against your Obsidian folder plus your Excel/CSV/PDF source folder. Krucible preserves `[[wikilinks]]`, Markdown tables, and spreadsheet rows inside one local `.kgraph`.

#### 4. Highlight Any Sentence in Obsidian and Verify It
Open a vendor review memo in Obsidian, highlight a sentence such as:

> *"Supplier B holds cold-chain certification for SKU-4410 through Q3 and invoiced within the 3% tariff tolerance."*

Run the command **Verify selected claim in Krucible**. Krucible inserts a structured callout directly into your note:
- **`SUPPORTED`**, **`REFUTED`**, or **`UNKNOWN`** verdict
- Exact source file, page, and table-row citations
- Any open conflicts across competing spreadsheets or notes

When your review is complete, run `/krucible-brief` to write the full decision brief, citation trail, and risk flags cleanly back into `<your-vault>/Krucible Decisions/<case-name>.md`.

---

### Start Local — Scale to Your Team When Ready

- **[Krucible Obsidian Plugin Guide →](https://krucible.getkompile.com/analysts/obsidian?utm_source=substack&utm_medium=obsidian_post)**
- **[4 Step-by-Step Analyst Playbooks (SKU Cold-Chain, 3-Way Invoice Match, Tariff Audit, ERP Reconciliation) →](https://krucible.getkompile.com/playbooks/?utm_source=substack&utm_medium=obsidian_post)**
- **[Full 118-Suite Graph & Table Benchmark Findings →](https://docs.getkompile.com/concepts/graph-benchmarks?utm_source=substack&utm_medium=obsidian_post)**
- **[Want Managed Cloud or On-Premise for Your Ops Team? →](https://www.getkompile.com/#contacts?utm_source=substack&utm_medium=obsidian_post)**
- **[Join the Kompile Discord →](https://discord.gg/wjbxqVZFdF)**

---

### Ready-to-Post Social Hooks

**LinkedIn:**  
Most analysts keep their real working knowledge in Obsidian—then get forced to copy-paste spreadsheets into cloud chat tabs just to check a claim. With Krucible's local Obsidian plugin, you highlight any sentence right inside your vault, run Verify over your local spreadsheets, PDFs, and `[[wikilinks]]`, and get a cited `SUPPORTED` / `REFUTED` / `UNKNOWN` callout—with `0.0%` fabrication across 12/12 unanswerables in our live Opus 5.5 grounding eval and zero notes leaving your machine. Full 5-minute walkthrough → [Substack link]

**X / Short:**  
Keep your Obsidian vault local—and still verify claims against 20 messy Excel sheets & PDFs. Highlight any sentence in Obsidian → Krucible inserts a cited `SUPPORTED` / `REFUTED` / `UNKNOWN` callout (`0%` fabrication on unanswerables, `12/12` FinQA & WikiTableQuestions) with zero cloud uploads. Walkthrough → [Substack link]
