# Kompile & Konduit Blog Publishing Queue — Ready for Stable Launch (Jan 2027)

> **Purpose:** Single master index of all **10 publication-ready Substack + Medium drafts**, **8 worked examples**, and **external channel banners** drafted during our Dec 30–Jan 2 portfolio analytics cycle. Nothing is published externally yet—work straight down this list once the stable release is cut.
>
> **Canonical Publishing Flow:**
> 1. Publish the canonical article first on **[Kompile Substack](https://getkompile.substack.com/)** using the suggested slug below.
> 2. Import / cross-post to **[Kompile Medium](https://medium.com/kompile)** with the canonical URL pointing back to `https://getkompile.substack.com/p/<slug>` and replace `utm_source=substack` → `utm_source=medium&utm_medium=blog` on outbound links.
> 3. Post the included **LinkedIn** and **X** social hooks right after publishing.

---

## Pre-Publish Stability Checklist (Run Once Before Post #1)

- [ ] Cut/verify final stable release tag (replace `v0.1.0-rc.3` mentions in Post #3 if promoting to `v0.1.0`).
- [x] Deployed all 4 queued `2027-01-01` & `2027-01-02` portfolio updates from `~/.kompile/kourier/proposals/backlog.jsonl` (Desktop Apps + Memory Walkthrough on `www.getkompile.com` & `/getting-started/`, canonical `*.getkompile.com` links across all 3 docs sites + Foundry/Obsidian manifests, VitePress `button.copy` → `install_cmd_copied` + `asset_downloaded` PostHog tracking, and `2027` copyright rollover).
- [ ] Pin the 2026/2027 maintainer banner on **[community.konduit.ai](https://community.konduit.ai/)** (copy in `blog-drafts-2026-12-30.md`).
- [ ] In **GitBook** (`deeplearning4j.konduit.ai`), switch the PostHog host from `https://us.i.posthog.com` to `https://www.konduit.ai/ph-k`.

---

## Recommended Publishing Order (10 Ready-to-Paste Posts)

| Order | Target Audience / Signal | Title | Draft File | Suggested Substack Slug | Primary CTA Target |
|---:|---|---|---|---|---|
| **1** | **Launch Anchor #1 (Highest Dev Virality)** — pairs with live `docs.getkompile.com` walkthrough | *Why Flat `MEMORY.md` Files Stop Working at Week Four (and How to Upgrade Without Vendor Lock-In)* | [`blog-draft-markdown-memory-vs-harness.md`](./blog-draft-markdown-memory-vs-harness.md) | `flat-markdown-memory-vs-harness-memory-stack` | [Memory Walkthrough](https://docs.getkompile.com/getting-started/markdown-memory-to-harness-walkthrough) · [Memory Benchmarks](https://docs.getkompile.com/concepts/memory-benchmarks) |
| **2** | **Launch Anchor #2 (Enterprise / Finance Proof)** — targets `/finance`, `/knowledge`, `/concepts/graph-benchmarks` | *Why Frontier Models Still Miss Multi-Hop & Table Questions (and How Local Knowledge Graphs Fix It)* | [`blog-drafts-2026-12-30.md`](./blog-drafts-2026-12-30.md) *(Article #1 + Worked Example #1)* | `why-frontier-models-still-miss-multi-hop-tables` | [Graph Benchmarks](https://docs.getkompile.com/concepts/graph-benchmarks) · [Managed Cloud & On-Prem](https://www.getkompile.com/#contacts) |
| **3** | **Release Launch (Broadest Adoption)** — unlocks non-CLI macOS/Windows/Linux evaluators | *No Terminal Required: Kompile Desktop Brings Local-First AI Agents, Shared Memory & WebGPU to macOS, Windows, and Linux* | [`blog-draft-kompile-desktop-launch.md`](./blog-draft-kompile-desktop-launch.md) | `kompile-desktop-local-first-agents-macos-windows-linux` | [Kompile Releases](https://github.com/GetKompile/kompile/releases) · [Open Source](https://www.getkompile.com/open-source) |
| **4** | **Breakout Traffic Capture** — targets 4× surge on `krucible.getkompile.com/analysts/obsidian` | *Verify Any Claim Inside Obsidian: Local Knowledge Graphs Without Sending Your Vault to the Cloud* | [`blog-draft-obsidian-krucible-verify.md`](./blog-draft-obsidian-krucible-verify.md) | `verify-claims-inside-obsidian-local-kgraph` | [Krucible Obsidian Plugin](https://krucible.getkompile.com/analysts/obsidian) · [Krucible Playbooks](https://krucible.getkompile.com/playbooks/) |
| **5** | **DL4J → Konduit/Kompile Bridge** — targets 85%+ of total portfolio traffic (`community.konduit.ai` + `deeplearning4j.konduit.ai`) | *Eclipse Deeplearning4j in 2026: The 1.0.0-Rewrite, SameDiff, PyTorch/ONNX Import, and CUDA 12 — Plus How It Powers Kompile* | [`blog-drafts-2026-12-30.md`](./blog-drafts-2026-12-30.md) *(Article #2 + Discourse Banner)* | `eclipse-deeplearning4j-2026-rewrite-samediff-cuda12-kompile` | [Konduit DL4J Consulting](https://www.konduit.ai/dl4j-consulting) · [DL4J 1.0.0-rewrite Snapshots](https://deeplearning4j.konduit.ai/en-1.0.0-rewrite/getting-started/snapshots) |
| **6** | **#1 Forum Pain-Point Deep Dive** — targets top `GPU memory not freed` & `Android ARM` threads | *Why JVM GPU Memory Leaks Happen (and How DL4J 1.0.0-Rewrite Workspaces, Memory Pools & Android SDX Fix Them)* | [`blog-drafts-2026-12-31.md`](./blog-drafts-2026-12-31.md) *(Article #1 + Java Fix)* | `jvm-gpu-memory-dl4j-rewrite-workspaces-sdx` | [Konduit DL4J Consulting](https://www.konduit.ai/dl4j-consulting) · [Memory Pools Docs](https://deeplearning4j.konduit.ai/en-1.0.0-rewrite/core-concepts/memory-pools-failover-and-dsp-lifecycle) |
| **7** | **DevOps / Container Activation** — targets `/open-source` & Docker/GPU Compose evaluators | *Run Local AI Agent Workbenches Anywhere: One-Line CLI, GHCR Docker, and GPU Compose Presets* | [`blog-drafts-2026-12-31.md`](./blog-drafts-2026-12-31.md) *(Article #2)* + [`blog-drafts-2026-12-30.md`](./blog-drafts-2026-12-30.md) *(Article #3 + Worked Example #2)* | `run-kompile-anywhere-cli-ghcr-docker-gpu-compose` | [Open Source](https://www.getkompile.com/open-source) · [Docker Guide](https://docs.getkompile.com/getting-started/docker) |
| **8** | **Multimodal / Live Streaming** — rides 70.8% scroll on `/concepts/computer-use` + Jan 1 Web Harness live streaming | *Permission-Gated Computer Use Across Desktop, Browser, Phone, and Paired PCs — Without Blind Click Loops* | [`blog-drafts-2027-01-02.md`](./blog-drafts-2027-01-02.md) *(Draft #1 + Worked Example #1)* | `permission-gated-computer-use-desktop-browser-phone` | [Computer Use](https://docs.getkompile.com/concepts/computer-use) · [Desktop Apps](https://docs.getkompile.com/getting-started/desktop-apps) |
| **9** | **DL4J SameDiff & DSP Bridge** — rides 5-page Google organic SameDiff/DSP session + CUDA 11.6 & Snapshots threads | *Inside SameDiff & DynamicShapePlan (DSP) in DL4J 1.0.0-Rewrite: Moving From Legacy `org.nd4j` / CUDA 11 to `org.eclipse.deeplearning4j` + CUDA 12* | [`blog-drafts-2027-01-02.md`](./blog-drafts-2027-01-02.md) *(Draft #2 + Worked Example #2)* | `samediff-dsp-dl4j-rewrite-maven-cuda12` | [Konduit DL4J Consulting](https://www.konduit.ai/dl4j-consulting) · [DL4J Snapshots](https://deeplearning4j.konduit.ai/en-1.0.0-rewrite/getting-started/snapshots) |
| **10** | **Elthoria Organic Capture** — rides first Google organic hit on `elthoria.getkompile.com/gm/vtt` | *Bringing a Local AI Game Master Into Foundry VTT Without Spoiling Your Players (ACP v1 Bridge Walkthrough)* | [`blog-drafts-2027-01-02.md`](./blog-drafts-2027-01-02.md) *(Draft #3)* | `local-ai-game-master-foundry-vtt-acp-bridge` | [Elthoria Foundry VTT](https://elthoria.getkompile.com/gm/vtt) · [World Setup](https://elthoria.getkompile.com/walkthroughs/world-setup-with-an-agent) |

---

## Tracking Verification After Publishing Post #1

Once Post #1 goes live on Substack, PostHog Project `850267` will start receiving `utm_source=substack` / `utm_source=medium` traffic automatically (our daily PostHog agent will track click-throughs, `install_cmd_copied`, `subscribe_cta_clicked`, `asset_downloaded`, and `lead_submitted` conversion rates by post slug).
