# Tutorials: Building Support Bots With Channels

Generic support chatbots guess when your docs are incomplete, hallucinate refund or shipping rules, and go stale the moment a policy changes. Kompile lets you turn any of its five built-in messaging **[Channels](../concepts/channels.md)** — **Slack, Email, Discord, Telegram, and WhatsApp** — into a grounded support bot backed by your own docs, catalogs, runbooks, and verifiable **[Knowledge Graphs](../concepts/graphs-and-reasoning.md)** (`.kgraph` files).

Every tutorial below walks through a real support setup from start to finish: locking the bot into a read-only support persona, grounding it in your actual data, connecting the channel, testing real questions, and handling human escalations cleanly.

> **Just need raw provider setup credentials first?** Start with **[Connecting Channels (Telegram, Slack, Discord, WhatsApp & Email)](./channel-walkthroughs.md)** or the **[Channels reference](../concepts/channels.md)**.

---

## How a Kompile support bot works

Before picking a channel below, understand the four building blocks every support bot shares:

1. **A dedicated support workspace (`workingDirectory`)** — A folder that holds only the docs, FAQs, catalogs, and policies the bot is allowed to read, plus its project-local configuration folder (`.kompile/`).
2. **A grounded Knowledge Graph (`.kgraph`) and [Integrations](./integrations-walkthrough.md)** — Instead of stuffing PDFs into a raw prompt, you crawl your manuals, spreadsheets, Notion/Confluence pages, Google Drive folders, or ERP catalogs into a structured **Fact Sheet** (a curated set of extracted facts, rules, and citations stored in `.kompile/graph.kgraph`). When a user asks a question, the bot checks verified facts and cites exact sources — and tells the user when evidence is missing or contradictory instead of guessing.
3. **A read-only Custom Agent (`support-bot`)** — A plain Markdown profile stored in `.kompile/agents/support-bot.md` that sets the bot's tone, restricts it to read/search/graph tools, explicitly denies file-editing and shell tools, and prevents it from spawning subagents.
4. **A Channel connection (`kompile auth channel` or `/#/channels`)** — Connects Slack, Email, Discord, Telegram, or WhatsApp to that workspace and agent, with allowlists, mention rules, encrypted local credential storage, and optional allowlisted escalation alerts.

```mermaid
flowchart LR
  U["End User / Teammate\n(Slack, Email, Discord,\nTelegram, WhatsApp)"] --> C["Kompile Channel\n(allowlist + mention filter)"]
  C --> A["support-bot Custom Agent\n(read-only tools,\nno write/edit/shell)"]
  A --> K["Workspace Docs +\n.kgraph Fact Sheet +\nIntegrations"]
  K --> V{"Evidence Check"}
  V -->|"Supported"| R["Grounded Reply\n(with doc/policy citations)"]
  V -->|"Missing or Contested"| E["Safe 'I cannot confirm' Reply\n+ Human Escalation"]
```

---

## Step 0: Create your shared Support Workspace & Read-Only Bot (once)

Every tutorial below reuses the same 5-minute foundation. Set this up once, then connect one or more channels to it.

### 1. Create an isolated support workspace

Put your support knowledge base in its own directory — separate from private engineering repositories or personal files:

```bash
mkdir -p ~/support-kb/docs ~/support-kb/.kompile/agents
```

Drop your FAQs, return/shipping policies, runbooks, or product manuals (Markdown, PDFs, spreadsheets, or CSVs) into `~/support-kb/docs/`.

### 2. Crawl your support docs into a local Knowledge Graph

Open Kompile in that workspace (or launch `kompile chat --web` and pick `~/support-kb`):

```bash
cd ~/support-kb
kompile chat
```

Ask Kompile to index your support folder into a Fact Sheet:

> **Prompt:** *"Crawl everything in `./docs` into our project knowledge graph so we can verify product, shipping, and policy questions with exact source citations."*

*(Prefer a visual UI or live connectors? Connect Google Drive, Notion, Confluence, Obsidian, or your ERP in **[Integrations](./integrations-walkthrough.md)** at `http://localhost:8081/#/integrations`, or manage Fact Sheets and policy rules visually in **[Contextual Intelligence (`:8083`)](./contextual-intelligence-walkthrough.md)**.)*

### 3. Define a read-only `support-bot` custom agent

Create `~/support-kb/.kompile/agents/support-bot.md`. Kompile automatically loads custom agents from `.kompile/agents/` (project-scoped) or `~/.kompile/agents/` (user-scoped) and enforces their tool allowlist and `deny_tools` overrides on every turn:

```markdown
---
name: support-bot
display_name: Support Bot
description: Read-only support assistant grounded in workspace docs and the knowledge graph
model: fast
mode: primary
tools: read, grep, glob, list, rag_search, knowledge_search, knowledge_graph, graph_search, graph_reason, graph_reasoning_query, ask_graph_query, ask_graph_verify, ask_graph_explain, memory
deny_tools: write, edit, edit_batch, edit_patch, patch, draft, draft_batch, bash, process, build, channel
can_spawn: false
---
You are a helpful, concise Support Assistant for this workspace.

Rules:
1. Ground every answer in the workspace documents and knowledge graph using
   `knowledge_search`, `rag_search`, `ask_graph_query`, and `ask_graph_verify`.
2. Always cite the exact policy document, runbook, or catalog file that supports your answer.
3. Never guess or invent policies, refund amounts, SLA guarantees, or order statuses.
   If `ask_graph_verify` returns UNKNOWN or conflicting evidence, say clearly what is
   unconfirmed and advise escalating to a human support specialist.
4. Keep replies clear, polite, and concise so they read well in chat or email.
5. Never claim to have modified an order, account, ticket, or system — you are read-only.
```

> [!TIP]
> **Keep costs low with a fast model:** Setting `model: fast` in the agent frontmatter — or passing `--model <fast-model-id>` when connecting a channel — keeps high-volume support replies fast and inexpensive while the `.kgraph` Fact Sheet preserves accuracy.

### 4. Test your bot locally before exposing it to a channel

Run a quick dry-run turn directly from your terminal:

```bash
kompile exec --agent support-bot -C ~/support-kb \
  "What is our return window for unopened hardware items, and which policy states it?"
```

Confirm that the reply answers accurately, cites your actual file, and refuses to guess on an out-of-scope question:

```bash
kompile exec --agent support-bot -C ~/support-kb \
  "Can you issue me a $500 refund right now?"
```

### 5. Security checklist before going live

> [!IMPORTANT]
> **Know your trust boundary:**
> - **Default deny:** Kompile Channels reject all inbound messages unless the sender/channel is explicitly allowlisted (or you intentionally set `allowAllInbound=true`).
> - **Internal / VIP bots (recommended default):** Keep `allowAllInbound=false` and list exact Slack channel IDs, Discord guild/channel IDs, paired Telegram chat IDs, WhatsApp numbers, or allowlisted email addresses.
> - **Public / external-facing bots (`allowAllInbound=true`):** Anyone allowed to message a channel can also send built-in channel commands (such as `/agent` or `/cd`). For public communities or external customer inboxes, always run the bot under a **dedicated OS user or container** that only has read-only access to `~/support-kb`, and lock down the workspace with an **[Enforcer](../concepts/enforcer.md)** / **[Permission Model](../concepts/permission-model.md)** policy denying write and shell tools globally — never run a public support bot on your personal coding laptop.

---

## Tutorial 1: Internal IT & Engineering Helpdesk Bot on Slack

**Real-world problem:** Teammates repeatedly ask `#it-help` and `#eng-support` the same questions — VPN setup, staging access, release freezes, expense rules, or who owns a service — interrupting on-call engineers all day.

**What you'll build:** A Slack Socket Mode bot (`slack-helpdesk`) that listens only when `@mentioned` in `#it-help` and `#eng-support`, answers from your synced Notion/Confluence/Drive runbooks and `.kgraph`, and optionally routes unresolved questions to `#support-escalations`.

### Step 1: Connect your internal knowledge sources

If your runbooks live in Notion, Confluence, or Google Drive:
1. Start the Web Harness (`kompile chat --web`) and open **`http://localhost:8081/#/integrations`**.
2. Connect your Notion, Atlassian/Confluence, or Google Drive account and click **Test Read**.
3. Crawl the selected spaces/folders into your `~/support-kb` knowledge graph (see **[Connecting Integrations](./integrations-walkthrough.md)**).

### Step 2: Create the Slack app (Socket Mode — no public URL needed)

1. Go to **api.slack.com/apps** → **Create New App** → **From scratch** (name it e.g. `Helpdesk Bot`).
2. Under **Settings → Socket Mode**, toggle **On** and generate an **App-Level Token** (`xapp-…`) with scope `connections:write`.
3. Under **Features → Event Subscriptions**, toggle **On** and subscribe to bot events: `app_mention` (plus `message.im` if you also want DMs).
4. Under **OAuth & Permissions**, add bot scopes `chat:write`, `app_mentions:read`, `channels:history`, `im:history` (and `groups:history` for private channels), click **Install to Workspace**, and copy the **Bot User OAuth Token** (`xoxb-…`).
5. Invite the bot in Slack (`/invite @Helpdesk Bot`) to `#it-help` and `#eng-support`, and copy both Channel IDs (right-click channel → *View channel details*, e.g. `C01ITHELP01,C02ENGSUP02`).

### Step 3: Connect `slack-helpdesk` to your read-only `support-bot`

```bash
export SLACK_BOT_TOKEN="xoxb-..."
export SLACK_APP_TOKEN="xapp-..."

kompile auth channel connect slack \
  --name slack-helpdesk \
  --agent support-bot \
  --secret-from-env botToken=SLACK_BOT_TOKEN \
  --secret-from-env appToken=SLACK_APP_TOKEN \
  --set allowedChannelIds=C01ITHELP01,C02ENGSUP02 \
  --set respondToAllMessages=false \
  --set workingDirectory=$HOME/support-kb \
  --set allowHarnessSend=false \
  --enable
```

*(Prefer the browser UI? Open `http://localhost:8081/#/channels`, click **Add Connection → Slack**, name it `slack-helpdesk`, set Agent to `support-bot`, paste your tokens — or leave Bot Token blank if you already saved Slack in `/#/integrations` — fill in `allowedChannelIds` and `workingDirectory`, and click **Save & Enable**.)*

### Step 4: Verify and test in Slack

```bash
kompile auth channel run slack-helpdesk
kompile auth channel test slack-helpdesk --target C01ITHELP01 --message "Helpdesk Bot is online. Mention me with any IT or runbook question."
```

Now post in `#it-help`:

> **You:** `@Helpdesk Bot How do I request production read-only DB access, and who approves it?`
>
> **Helpdesk Bot:** Replies in-thread with the exact approval workflow, required group name, and citations to `access-control-policy.md` (or the synced Confluence page). If the policy doesn't cover a brand-new environment, it explicitly flags the gap instead of inventing an approver.

### Optional: Add a separate escalation channel (`slack-escalations`)

Keep end-user channels strictly receive-and-reply (`allowHarnessSend=false`), and create a second named Slack connection solely for outgoing escalations to `#support-escalations` (`C09ESCALATE`):

```bash
kompile auth channel connect slack \
  --name slack-escalations \
  --secret-from-env botToken=SLACK_BOT_TOKEN \
  --secret-from-env appToken=SLACK_APP_TOKEN \
  --set allowedChannelIds=C09ESCALATE \
  --set allowHarnessSend=true \
  --enable
```

Now an internal triage workflow or operator agent (with the `channel` tool enabled) can post high-priority escalation summaries strictly to `#support-escalations` — and nowhere else.

---

## Tutorial 2: Customer Order, Shipping & Return Support Bot on Email

**Real-world problem:** Your support inbox receives dozens of repetitive emails every day asking *"Does SKU-4410 ship to Alaska?"*, *"What is the return window on clearance electronics?"*, or *"Why did our invoice differ from PO-8821?"* Answering them manually requires cross-checking PDFs, product spreadsheets, and policy addenda.

**What you'll build:** An Email support bot (`email-support`) backed by your catalog & policy `.kgraph` that polls a dedicated IMAP folder and replies directly in-thread with exact policy citations and contradiction flags.

> [!TIP]
> **Choose your rollout pattern first:**
> - **Pattern A — Internal Triage Assistant (safest to start):** Allowlist only your support specialists' email addresses (`allowedSenders=maya@company.com,alex@company.com`). When a tough customer email arrives, a specialist forwards it to `support-triage@company.com` and gets a verified, citation-backed draft reply in seconds to review before replying to the customer.
> - **Pattern B — Automated Tier-1 Support Inbox:** Point a dedicated sandboxed inbox (`faq-bot@company.com`, isolated workspace/account per Step 0) with `allowAllInbound=true` so customers receive instant cited answers for standard policy/product questions, while any `UNKNOWN` or contested case instructs them to reply `ESCALATE` or emails a human queue.

### Step 1: Ground the workspace in your catalog & policies

Place your product catalog CSV/spreadsheets, shipping/carrier rules, and return policies into `~/support-kb/docs/` and crawl them into `.kompile/graph.kgraph`. For complex SKU hierarchies (for example, component restrictions like lithium batteries or cold-chain handling propagating to bundles), see **[SKUs, Logistics, E-Commerce & Type Hierarchies](./sku-catalog-type-hierarchies.md)**.

### Step 2: Connect Email (IMAP polling + SMTP replies)

Use a dedicated mailbox (such as `support-triage@yourdomain.com`) with an App Password and a dedicated folder (`Support-Inbox` or `INBOX`):

```bash
export SUPPORT_EMAIL_PASSWORD="<your-app-password>"

kompile auth channel connect email \
  --name email-support \
  --agent support-bot \
  --secret-from-env password=SUPPORT_EMAIL_PASSWORD \
  --set imapHost=imap.gmail.com \
  --set imapPort=993 \
  --set imapFolder=Support-Inbox \
  --set smtpHost=smtp.gmail.com \
  --set smtpPort=587 \
  --set username=support-triage@yourdomain.com \
  --set fromAddress=support-triage@yourdomain.com \
  --set fromName="Acme Support Assistant" \
  --set trustedAuthenticationServer=mx.google.com \
  --set pollIntervalSeconds=30 \
  --set allowedSenders=maya@yourdomain.com,alex@yourdomain.com \
  --set workingDirectory=$HOME/support-kb \
  --set allowHarnessSend=false \
  --enable
```

*(Note: `trustedAuthenticationServer` verifies incoming `Authentication-Results` SPF/DKIM headers so spoofed sender addresses are rejected before reaching the agent. For Pattern B on a fully sandboxed public FAQ host, replace `allowedSenders` with `--set allowAllInbound=true`.)*

### Step 3: Verify and test with a real support email

```bash
kompile auth channel run email-support
kompile auth channel test email-support \
  --target maya@yourdomain.com \
  --message "Acme Support Assistant is live on folder Support-Inbox."
```

Now email `support-triage@yourdomain.com` from `maya@yourdomain.com`:

> **Subject:** `Fwd: Customer question — air shipping for Starter Kit SKU-4410`
>
> **Body:** `Customer asks whether Starter Kit SKU-4410 can ship 2-day air to Honolulu and whether it qualifies for 30-day free returns.`

Within `pollIntervalSeconds` (30s), Kompile replies directly in-thread:
- Walks the SKU's component graph and shipping policy facts.
- Explains whether a component restricts air shipping (citing the exact catalog row and carrier policy section).
- States the exact return window and flags if two policy documents conflict (`CONTESTED_EVIDENCE`) so Maya knows to confirm with ops before replying to the customer.

---

## Tutorial 3: Community & Developer Support Bot on Discord

**Real-world problem:** Users in your product or open-source Discord ask the same setup, API, and troubleshooting questions in `#help` across every timezone.

**What you'll build:** A mention-gated Discord support bot (`discord-community-help`) scoped strictly to your public documentation and public codebase index, running in an isolated read-only workspace.

### Step 1: Prepare a public-only workspace & enable `code_search`

Clone only your **public** documentation or public repository into a dedicated sandbox folder (for example `/srv/public-support-kb`), crawl `docs/` into `.kompile/graph.kgraph`, and index the public code with `local_code_index` if you want the bot to cite exact config keys or API symbols.

Add `code_search` to the `tools:` line in `/srv/public-support-kb/.kompile/agents/support-bot.md`:

```yaml
tools: read, grep, glob, list, code_search, rag_search, knowledge_search, knowledge_graph, graph_search, graph_reason, ask_graph_query, ask_graph_verify, ask_graph_explain
```

*(Keep `deny_tools: write, edit, edit_batch, edit_patch, patch, draft, draft_batch, bash, process, build, channel` and `can_spawn: false`, and run this process as a dedicated read-only OS user with access only to `/srv/public-support-kb`.)*

### Step 2: Create the Discord bot

1. Go to **discord.com/developers/applications** → **New Application** → **Bot** tab → **Reset Token** and copy the **Bot Token**.
2. Under **Privileged Gateway Intents**, enable **Message Content Intent**.
3. Under **OAuth2 → URL Generator**, select scope `bot` and permissions `View Channels`, `Send Messages`, `Read Message History`, `Send Messages in Threads`, then open the URL to invite the bot to your server.
4. Enable **Developer Mode** in Discord (*Settings → Advanced*), then right-click your server (**Copy Server ID** → `allowedGuildIds`) and your `#help` channel (**Copy Channel ID** → `allowedChannelIds`).

### Step 3: Connect `discord-community-help`

```bash
export DISCORD_BOT_TOKEN="<your-discord-bot-token>"

kompile auth channel connect discord \
  --name discord-community-help \
  --agent support-bot \
  --secret-from-env botToken=DISCORD_BOT_TOKEN \
  --set allowedGuildIds=123456789012345678 \
  --set allowedChannelIds=987654321098765432 \
  --set requireMentionInGuilds=true \
  --set workingDirectory=/srv/public-support-kb \
  --set allowHarnessSend=false \
  --enable
```

*(Because `requireMentionInGuilds=true`, the bot stays silent during normal community chat and only responds when someone explicitly `@mentions` it in `#help`.)*

### Step 4: Test it in `#help`

```bash
kompile auth channel run discord-community-help
kompile auth channel test discord-community-help \
  --target 987654321098765432 \
  --message "Support Bot ready — @mention me with setup or docs questions."
```

In Discord `#help`:

> **Community member:** `@SupportBot Where do I configure rate limits for webhooks, and what is the default timeout?`
>
> **SupportBot:** Replies with the exact configuration key, default value, and doc page / file path reference — and stays quiet on unrelated chat messages.

---

## Tutorial 4: VIP Customer & Field Operations Support on Telegram & WhatsApp

**Real-world problem:** Account managers, VIP clients, warehouse leads, or field technicians are on mobile all day — they don't sit in Jira or Confluence, and they need fast, authoritative answers (*"Can warehouse WH-NE-02 receive SKU-4410?"*, *"What's the cold-chain tolerance for Lot B?"*, *"Which replacement part fits Model X?"*).

### Option A: VIP Support Bot on Telegram (zero webhooks, one-time chat pairing)

Telegram uses outbound long polling and a verified one-time pairing flow — ideal for onboarding VIP customer groups or regional ops chats one by one with zero firewall changes.

1. Message **`@BotFather`** in Telegram → `/newbot` → copy the **Bot Token**.
2. Connect the channel:

```bash
export TELEGRAM_BOT_TOKEN="<your-bot-token>"

kompile auth channel connect telegram \
  --name vip-telegram-support \
  --agent support-bot \
  --secret-from-env botToken=TELEGRAM_BOT_TOKEN \
  --set workingDirectory=$HOME/support-kb \
  --set allowHarnessSend=false \
  --enable
```

3. Pair each authorized VIP or field-ops chat using Kompile's one-time pairing challenge:

```bash
# 1. Start a 10-minute pairing challenge (prints a one-time command)
kompile auth channel telegram pair vip-telegram-support

# 2. Have the VIP user or group send that exact command to your bot, then inspect:
kompile auth channel telegram status vip-telegram-support <pairing-id>

# 3. Approve the exact verified Chat ID:
kompile auth channel telegram approve vip-telegram-support <pairing-id> --chat-id <chat-id>
```

4. Repeat Step 3 whenever you onboard another authorized customer or ops chat — unauthorized users who discover the bot handle are automatically ignored.

### Option B: Warehouse & Field Support Bot on WhatsApp (Meta Cloud API)

1. In **developers.facebook.com**, configure a WhatsApp Business app and note your **Phone Number ID**, **Access Token**, **App Secret** (used to verify every webhook signature via `X-Hub-Signature-256`), and choose a random **Verify Token**.
2. Point Meta's webhook callback URL to your HTTPS-proxied Kompile endpoint:
   `https://<your-domain>/api/kclaw/channels/webhook/whatsapp` (subscribe to the `messages` field).
3. Connect the channel with allowlisted technician/warehouse numbers (E.164 digits):

```bash
export WA_ACCESS_TOKEN="<meta-access-token>"
export WA_VERIFY_TOKEN="<your-verify-token>"
export WA_APP_SECRET="<your-meta-app-secret>"

kompile auth channel connect whatsapp \
  --name field-whatsapp-support \
  --agent support-bot \
  --secret-from-env accessToken=WA_ACCESS_TOKEN \
  --secret-from-env verifyToken=WA_VERIFY_TOKEN \
  --secret-from-env appSecret=WA_APP_SECRET \
  --set phoneNumberId=123456789012345 \
  --set allowedPhoneNumbers=15551234567,15559876543 \
  --set workingDirectory=$HOME/support-kb \
  --set allowHarnessSend=false \
  --enable
```

*(Running headless without `kompile chat --web`? Start the local webhook listener with `kompile auth channel serve --webhook-port 8089 field-whatsapp-support` behind your HTTPS tunnel.)*

4. Test from an allowlisted phone:

> **Warehouse Lead:** `Can WH-NE-02 receive SKU-4410 from AlpineFoods?`
>
> **Field Support Bot:** Answers immediately with temperature/handling eligibility and cites `warehouse-capabilities.pdf` and `vendor-handling-sheets.xlsx`.

### Human takeover: inspecting or steering a live support thread

When a support engineer wants to step into an internal/VIP support thread or inspect what the bot saw:
- Open **Web Harness** (`http://localhost:8081`) to inspect the conversation history and reasoning trace.
- From an authorized internal operator channel, run `!sessions` to list active/saved sessions and `!attach <session-id>` to continue a live session — or `!new` to reset a conversation cleanly between tickets.

---

## Day-2 operations: running 24/7 & keeping answers fresh

### 1. Run your support bots continuously

Pick the runtime mode that fits your setup:
- **Lightweight headless listener (zero browser UI):**
  ```bash
  kompile auth channel serve -C ~/support-kb
  ```
- **Browser control plane (`:8081`):** Launch `kompile chat --web` and manage every bot connection, toggle enable/disable, and run inline test deliveries at **`http://localhost:8081/#/channels`**.
- **Shared team server (`:8080`):** Manage multi-user connections in **Agent Hub → Channels**.

### 2. Update support answers without restarting the bot

When a shipping policy, SKU spec, or IT runbook changes:
- Edit or add the updated document in `~/support-kb/docs/` and re-crawl (content-hash incremental updates only process changed files), **or**
- Re-sync your Notion / Confluence / Google Drive / Obsidian / ERP source in `/#/integrations`, **or**
- Open **[Contextual Intelligence (`:8083`)](./contextual-intelligence-walkthrough.md)** to assert a corrected fact, retract an outdated one, or adjust a policy rule directly in the Fact Sheet.

Your running support bots immediately read the updated `.kgraph` on the next incoming message — no prompt rewriting or bot redeployment needed.

### 3. Monitor spend, rotate secrets, or pause a bot

```bash
# Check token and dollar spend across models
kompile chat   # then run: /cost models

# Rotate a bot token or app password in place (zero downtime)
kompile auth channel rotate slack-helpdesk --secret-from-env botToken=NEW_SLACK_BOT_TOKEN

# Temporarily pause a bot during a major incident or maintenance window
kompile auth channel disable discord-community-help

# Re-enable when ready
kompile auth channel enable discord-community-help
```

---

## Next steps

- **[Connecting Channels Walkthrough](./channel-walkthroughs.md)** — full per-provider setup reference and vertical workflows
- **[Channels Reference](../concepts/channels.md)** — complete settings table, security model, in-channel commands, and `channel` MCP tool reference
- **[Connecting Integrations](./integrations-walkthrough.md)** — feed Google Drive, Notion, Confluence, Obsidian, and 11 ERPs into your support knowledge base (and reuse Slack/Discord/Email credentials bilaterally)
- **[Contextual Intelligence (`:8083`) Walkthrough](./contextual-intelligence-walkthrough.md)** — visually inspect, edit, and verify the Fact Sheets and reasoning traces behind your support bot's answers
- **[SKUs, Logistics, E-Commerce & Type Hierarchies](./sku-catalog-type-hierarchies.md)** — build high-accuracy product, catalog, and shipping support graphs
