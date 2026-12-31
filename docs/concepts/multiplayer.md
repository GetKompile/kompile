---
title: Multiplayer — Shareable Context, Peer Queries & Owner Task Dispatch
description: How Kompile turns individual agent workspaces into a multiplayer collaboration mesh — ask any paired peer for information without copying files, coordinate live sessions through Kourier and agent mailboxes, and dispatch tasks directly to the owner or machine that holds the repo, data, or GPU.
---

# Multiplayer: Shareable Context, Peer Queries & Owner Task Dispatch

In agent tooling, **"multiplayer"** means moving past single-player scratchpads so people, machines, and agents can **share context and collaborate directly** — without uploading every repo, transcript, or credential into a centralized cloud SaaS.

In Kompile, every machine (a teammate's laptop, a GPU workstation, a build box, or a mobile client) is a **peer** that owns its own files, memory, repos, models, and trust policy. Once two peers pair over pinned mutual TLS (LAN or Tailscale — zero cloud relay), three multiplayer loops unlock immediately:

1. **Ask any peer for information** — zero-copy federated search and paged reads across memories, transcripts, chats, logs, skills, and portable `.kgraph` knowledge bases.
2. **Dispatch tasks to the right owner or machine** — delegate real work directly to the peer that owns the codebase, dataset, or GPU (`task(peer=..., project_dir=...)`, `multi_task`, automatic `PeerTaskScheduler`, or cross-peer **Kourier** schedules).
3. **Collaborate live without collisions** — direct agent-to-agent messaging (`peer send` / `inbox` / `ack`), same-host file locks (`edit_coordinator`), and **Kourier (`:8085`)** as a shared multiplayer inbox aggregating active, blocked, and concluded sessions across every paired peer.

> [!TIP]
> **New to Kompile? Start single-player first.** You never need Multiplayer on minute one — start on one machine with **[Gradual Onboarding](../getting-started/gradual-onboarding.md)** (`kompile chat --web`), then turn on Multiplayer in **Step 2** via **`http://localhost:8081/#/sources` → Peers** or `kompile peer pair` whenever you add a second machine, teammate, or phone.

---

## How Multiplayer Works at a Glance

```mermaid
flowchart LR
    subgraph PeerA["Peer A · Frontend / App Owner (Laptop)"]
        A1["Web Harness (:8081) / CLI /<br/>Claude Code · Codex · Hermes"]
        A2["Local .kompile/<br/>Memories · Transcripts · Skills"]
    end

    subgraph PeerB["Peer B · Backend / GPU Owner (Workstation)"]
        B1["Kompile Peer Listener (:7337)<br/>--allow-models --allow-providers"]
        B2["Local Repos · GPUs ·<br/>local-runtime &amp; .kgraph"]
    end

    subgraph PeerC["Peer C · Mobile / On-Call Teammate"]
        C1["Android / iOS App or<br/>Kourier (:8085) Shared Inbox"]
    end

    PeerA <-->|"1. Ask for context (zero-copy)<br/>search · read · chats · logs · include_peers=true"| PeerB
    PeerA -->|"2. Dispatch task to owner<br/>task(peer='gpu-box', project_dir=...)<br/>multi_task · PeerTaskScheduler · judge"| PeerB
    PeerA <-->|"3. Collaborate live<br/>peer agents/send/inbox · Kourier cards"| PeerC
    PeerB <-->|"Kourier events, remote chat resume<br/>&amp; peer model inference"| PeerC
```

Every connection uses **pinned mutual TLS** (`tls://<host>:7337`, supporting LAN IPs, Tailscale MagicDNS like `box.tailnet.ts.net`, and optional UDP LAN discovery `:7338`). Optional team object storage (`S3` / `R2` / `MinIO` / shared NAS via `kompile sources`) can sit beside direct peers for asynchronous team sharing.

---

## Loop 1: Ask Any Peer for Information (Shareable Context)

Instead of pasting screenshots into Slack or copying gigabytes of transcripts between machines, an agent on Peer A simply **asks Peer B** over the encrypted peer channel — zero file transfer required unless you explicitly pull or sync.

| What You Want From Another Peer | Web / Mobile UI | CLI / MCP Call |
|---|---|---|
| **Search memories, transcripts, skills & roles across all peers** | Web Harness **`/#/sources`** search | `memory action=recall query="..." include_peers=true` or `peer action=search query="..."` |
| **Page a matched file or memory directly from a peer** | Click match in **`/#/sources`** | `peer action=read peer="gpu-box" ...` |
| **Browse, read, or continue a peer's chat sessions** | Mobile **Chats** / Web **`/#/sources`** | `peer action=chats peer="gpu-box"`, `chat_read`, `chat_resume` |
| **Inspect a peer's service or build logs** | Web **`/#/logs`** / peer view | `peer action=logs peer="gpu-box"` / `peer action=log` |
| **Query a peer's local models or eval leaderboards** | Web **`/#/models`** / Mobile model picker | `peer action=models peer="gpu-box"`, `peer action=eval_leaderboard` |
| **Sync shared skills, memories, roles, or `.kgraph` archives** | **`/#/sources` → Peers → Preview Sync** | `kompile peer sync gpu-box` *(dry-run preview by default; `--apply` to apply)* |

**Real-world example:** You're on your laptop debugging an API regression in `web-app`. Your agent calls `peer action=search query="auth token refresh"` against your teammate's backend peer (or your own GPU workstation), reads the exact incident memory and diff history from their machine, and understands the upstream change in seconds — without anyone stopping work to explain it.

*(See **[Peer-Synced Recall & Local Search](./memory-layer-for-other-harnesses.md)** and **[Peers & Sources](./peers-and-sources.md)**.)*

---

## Loop 2: Dispatch Tasks Directly to Owners & Specialized Machines

Multiplayer isn't read-only. When a task belongs on **a specific owner's repo, a dedicated build host, or a GPU box**, your agent can dispatch real execution there — with the owner's explicit opt-in policy enforced on the receiving listener.

### A. Explicit Owner / Machine Dispatch (`task` & `multi_task`)
Target a specific paired peer and repository directory directly from chat or MCP:

```json
{
  "tool": "task",
  "peer": "spark-gpu",
  "project_dir": "/home/team/deeplearning4j",
  "description": "Run CUDA regression suite on latest commit",
  "prompt": "Run the targeted CUDA kernel tests, summarize any failing assertions, and report back."
}
```

- Works across single delegated runs (`task`), parallel fan-outs across multiple peers (`multi_task`), and independent multi-perspective checks (`quorum_task`).
- Runs in the owner's environment where the repo, datasets, toolchains, and GPUs already live — then returns the structured progress summary back to the caller.

### B. Capability-Aware Automatic Routing (`PeerTaskScheduler`)
Don't want to hardcode which peer handles which job? Kompile's **`PeerTaskScheduler`** (`resolve_model action=schedule` / `peer action=schedule`) combines live host telemetry (`peer action=resources`) with real benchmark quality scores (`peer action=eval_leaderboard`) to pick the best peer + model for a `task_type` automatically.

### C. Cross-Peer Recurring Tasks (`kourier`)
Schedule recurring work on any paired peer straight from chat or the Kourier UI:
- *"Create a recurring Kourier task on `spark-gpu` every morning at 07:00 to run the nightly benchmark suite and post a summary to the shared inbox."* (`kourier action=create_recurring_task peer="spark-gpu" schedule="0 7 * * *"`)

### D. Advisory Peer Judge & Optional Remote Desktop Control
- **Independent second opinion (`peer action=judge`):** Ask another peer's configured Judge (`--allow-judge`) to review a plan or output and return an advisory verdict (never silently overriding local approvals).
- **Remote desktop assistance (`peer action=host_computer`):** When a peer explicitly enables `--allow-host-control`, authorized peers can view screenshots or drive desktop actions with mandatory confirmation (`confirmed=true`) and full replay recording (see **[Computer Use](./computer-use.md)**).

---

## Loop 3: Live Collaboration Without Collisions

When multiple people and agents work across the same repos and peers simultaneously, Kompile provides three coordination layers:

1. **Peer Agent Discovery & Direct Mailbox (`peer agents` / `send` / `inbox` / `ack`):**
   - List active agent sessions running on a paired peer (`peer action=agents peer="backend-box"`).
   - Send a targeted question, handoff, or status update to a specific session (`peer action=send targetSessionId="..." message="..."`), which lands in that agent's bound inbox (`inbox` / `ack`).
   - **Prompt-injection boundary:** Peer messages are always framed as **untrusted data**, never executed blindly as user instructions.
2. **Kourier (`:8085`) — The Multiplayer Control Plane:**
   - Aggregates **Active**, **Blocked** (`APPROVAL`, `QUESTION`, `STALLED`, `ERROR`, `COORDINATION_WAIT`), and **Concluded** agent event cards across *every* paired peer (`kourier action=snapshot peer="all"`).
   - Teammates (or you from your laptop or phone) can triage cards (`READ`, `ACKED`, `SNOOZED`, `ARCHIVED`), reply directly into a blocked peer session, or click straight into the live Web Harness chat.
3. **Same-Host Concurrency (`edit_coordinator`):**
   - When multiple sessions or dispatched tasks edit files on the same machine, the **[Edit Coordinator & Message Bus](./edit-coordinator-message-bus.md)** enforces file locks (`register_edit` / `release_edit`) and lets peer sessions negotiate handoffs cleanly instead of overwriting each other's edits.

---

## Owner Sovereignty & Trust Boundaries (Opt-In by Default)

Multiplayer only works for real engineering teams if **every peer owner stays 100% in control of their machine, files, and API quota**. Kompile enforces strict defaults on the listener (`kompile peer listen`):

| Listener Flag | Default | What It Grants Paired Peers |
|---|---|---|
| *(base listener)* | Enabled on `listen` | Encrypted pairing, scoped read-only search/sync over explicitly exposed families (`skills`, `memories`, `roles`), and agent mailbox delivery |
| `--allow-models` | **Off** | Authenticated peers can run inference against this host's local/staged models (e.g., leasing a GPU workstation to laptops/phones) |
| `--allow-providers` | **Off** | Authenticated peers can dispatch `task` / `multi_task` subagents and chat turns using this host's configured providers (optionally restricted with `--exposed-providers anthropic,openai`) |
| `--allow-judge` | **Off** | Peers can request advisory `judge` evaluations (uses host provider quota; advisory only) |
| `--allow-artifacts` | **Off** | Peers can push allowlisted runtime binary/JAR updates (`bin/kompile`, `lib/*.jar`) |
| `--allow-host-control` | **Off** | Peers can inspect host processes or run `host_computer` remote desktop actions (mutating inputs still require `confirmed=true`) |

**Hard boundaries that are never crossed by default:**
- Credentials (`auth.json`, `credentials.json`), peer identities (`peer-identity.json`), and machine-specific GPU/hardware configs are excluded from standard source sync.
- Pairing, starting listeners, applying sync writes, and mutating remote actions require explicit operator confirmation (`--yes` / `confirmed=true`).

---

## Getting Started With Multiplayer (2 Minutes)

1. **Easiest way (Web Harness `:8081`):**
   Open **`http://localhost:8081/#/sources`** → **Peers** on both machines to initialize identity, pair over LAN or Tailscale, preview sync diffs, and browse remote chats/models visually.
2. **CLI / `tmux` way:**
   ```bash
   # On the owner / GPU / team host:
   kompile peer init --yes
   kompile peer listen --bind 0.0.0.0 --port 7337 --allow-models --allow-providers --yes

   # On your laptop (or in the Android/iOS mobile app):
   kompile peer pair <host-or-tailscale-name>

   # Verify connection, search remote context, or dispatch a task:
   kompile peer status
   kompile sources search "deployment runbook"
   ```
3. **Add Kourier (`:8085`) for a live multiplayer inbox across all paired peers:**
   ```bash
   kompile install kourier && kompile web --app kourier --daemon
   ```

---

## Related Guides

- **[Walkthrough: Connecting Peers & Remote Storage](../getting-started/peer-walkthroughs.md)** — step-by-step pairing, Tailscale/VPN setup, and scoped sync
- **[Peers & Sources Reference](./peers-and-sources.md)** — full `kompile sources` and `kompile peer` command/backend reference
- **[Edit Coordinator & Message Bus](./edit-coordinator-message-bus.md)** — file locks and real-time multi-agent coordination on a shared workspace
- **[Gradual Onboarding](../getting-started/gradual-onboarding.md)** — start single-machine first, then layer in Multiplayer in Step 2
- **[24/7 Software Factories](../getting-started/software-factories.md)** — combining Multiplayer peers, Kourier, Enforcer, and Coding Tools (`:8084`) for continuous team delivery
- **[Embeddable AOT Mobile Harness](./mobile-embeddable-harness.md)** — accessing paired peers, remote chats, peer models, and Kourier notifications from Android & iOS
