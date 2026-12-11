# Walkthrough: Connecting Channels (Telegram, Slack, Discord, WhatsApp & Email)

This walkthrough shows you how to connect each of Kompile's five built-in messaging channels — **Telegram, Slack, Discord, WhatsApp, and Email** — so you and your team can talk to Kompile agents from chat apps or email, switch active repositories on the fly, and receive allowlisted updates.

> **Want the full architecture, security model, and CLI/MCP reference?** See **[Channels: Messaging Surfaces for Federated Agents](../concepts/channels.md)**.
> **Setting up a customer, community, or internal helpdesk support bot?** Follow **[Tutorials: Building Support Bots With Channels](./support-bot-tutorials.md)** for read-only agent profiles, `.kgraph` grounding, and human escalation workflows.

---

## Before you start: pick how you want to run channels

All five channels use the exact same connection schema and encrypted storage (`~/.kompile/kclaw/channel-connections.json`), and you can set them up three ways:

1. **Interactive terminal wizard (fastest):**
   ```bash
   kompile auth channel login
   ```
   Walks you through picking a provider, entering secrets securely, setting allowlists, enabling the connection, and running a test delivery.
2. **Browser UI (`kompile chat --web` on `:8081` — zero env vars required):**
   Launch `kompile chat --web` and open **`http://localhost:8081/#/channels`**. You can add **multiple named connections per provider** (e.g., `slack-eng` + `slack-alerts`, `email-work` + `email-ops`), edit existing connections in place, **reuse credentials saved in `/#/integrations` automatically** for Slack/Discord/Email (AES-256-GCM encrypted on disk), pin a channel to an existing **live terminal or Web Chat session**, clear Telegram webhooks in one click, and send inline test deliveries.
3. **Scriptable CLI commands (shown per channel below):**
   Add `--local` to write directly to local `~/.kompile` storage (then start listeners with `kompile auth channel serve` or `kompile chat --web`), or omit `--local` when a Web Harness (`:8081`) or Kompile Server (`:8080`) is already running.

> [!TIP]
> **Already connected Slack, Discord, or Email in [Integrations](./integrations-walkthrough.md) (`/#/integrations`)?** You do **not** need to paste those secrets again in `/#/channels` — Kompile automatically detects and reuses your saved Integration credential (`botToken` or IMAP `password`/`username`/`imapHost`/`imapPort`) when you leave the secret field blank.

> [!IMPORTANT]
> **Safety default:** Empty allowlists deny all inbound messages by default. Every walkthrough below sets an explicit allowlist (or uses Telegram's one-time pairing flow) so only authorized chats, channels, phone numbers, or email addresses can invoke your agent.

---

## 1. Connect Telegram (Bot API Long Polling + One-Time Pairing)

Telegram is the fastest channel to get running because it uses outbound long polling — **no public webhook URL or port forwarding required**.

### Step 1: Create a Telegram bot
1. Open Telegram and message **`@BotFather`**.
2. Send `/newbot`, choose a name and username, and copy the **Bot Token** (`123456:ABC-DEF…`).

### Step 2: Connect & enable in Kompile
```bash
export TELEGRAM_BOT_TOKEN="<your-bot-token>"

# Connect against a running Web Harness (`kompile chat --web`) or server:
kompile auth channel connect telegram \
  --name ops-telegram \
  --secret-from-env botToken=TELEGRAM_BOT_TOKEN \
  --set workingDirectory=/path/to/your-repo \
  --set allowHarnessSend=true \
  --enable
```
*(Running headless with no Web Harness? Add `--local`, then start the listener with `kompile auth channel serve ops-telegram`.)*

### Step 3: Pair your chat securely (no guessing numeric chat IDs)
Instead of manually hunting for your Telegram chat ID, use Kompile's one-time pairing flow:

```bash
# 1. Start a 10-minute one-time pairing challenge
kompile auth channel telegram pair ops-telegram
# Prints a Pairing ID and a one-time command to send to your bot in Telegram.

# 2. Send that exact command to your bot in Telegram, then inspect the discovered candidate:
kompile auth channel telegram status ops-telegram <pairing-id>
# Prints the exact Chat ID, chat type, and sender (warns if it is a group chat).

# 3. Approve the exact Chat ID (TOCTOU-verified):
kompile auth channel telegram approve ops-telegram <pairing-id> --chat-id <chat-id>
```

### Step 4: Verify & test
```bash
kompile auth channel telegram diagnostics ops-telegram
kompile auth channel test ops-telegram --target <chat-id> --message "Hello from Kompile"
```

*(If your bot previously had a webhook registered elsewhere, inspect it with `kompile auth channel telegram webhook ops-telegram` and clear it with `kompile auth channel telegram delete-webhook ops-telegram` so long polling takes over cleanly.)*

---

## 2. Connect Slack (Web API + Socket Mode)

Kompile connects to Slack using **Socket Mode**, so Slack streams events over an outbound WebSocket — **no public HTTPS endpoint required**.

### Step 1: Configure your Slack app
1. Go to **api.slack.com/apps** → **Create New App** → **From scratch**.
2. **Enable Socket Mode:** Under **Settings → Socket Mode**, toggle it **On**, generate an **App-Level Token** (`xapp-…`) with scope **`connections:write`**.
3. **Subscribe to events:** Under **Features → Event Subscriptions**, toggle **On** and subscribe to bot events: `app_mention` (and `message.channels` / `message.im` if you want DMs or `respondToAllMessages=true`).
4. **Add Bot Token Scopes:** Under **OAuth & Permissions**, add `chat:write`, `app_mentions:read`, `channels:history`, `im:history` (and `groups:history` for private channels), then click **Install to Workspace** and copy the **Bot User OAuth Token** (`xoxb-…`).
5. Invite the bot to your target channel in Slack (`/invite @YourBot`) and copy the Slack **Channel ID** (e.g., `C0123456789` — right-click channel → *View channel details*).

### Step 2: Connect & enable in Kompile
```bash
export SLACK_BOT_TOKEN="xoxb-..."
export SLACK_APP_TOKEN="xapp-..."

kompile auth channel connect slack \
  --name team-slack \
  --secret-from-env botToken=SLACK_BOT_TOKEN \
  --secret-from-env appToken=SLACK_APP_TOKEN \
  --set allowedChannelIds=C0123456789 \
  --set respondToAllMessages=false \
  --set workingDirectory=/path/to/your-repo \
  --set allowHarnessSend=true \
  --enable
```

*(Already connected Slack via Kompile OAuth? Run `kompile auth channel login slack` first, then pass `--oauth` instead of `SLACK_BOT_TOKEN` — the Socket Mode `appToken` is still supplied separately.)*

### Step 3: Verify & test
```bash
kompile auth channel run team-slack
kompile auth channel test team-slack --target C0123456789 --message "Kompile Slack bridge online"
```
Now mention `@YourBot /status` in `#your-channel` (set `--set respondToAllMessages=true` if you want the bot to reply without an `@mention`).

---

## 3. Connect Discord (Bot Gateway + REST API)

Discord uses an outbound Gateway WebSocket — **no public webhook required**.

### Step 1: Create a Discord bot
1. Open the **Discord Developer Portal** → **Applications** → **New Application**.
2. Under **Bot**, click **Reset Token** and copy the **Bot Token**.
3. Under **Bot → Privileged Gateway Intents**, enable **Message Content Intent** so your bot can read message text.
4. Under **OAuth2 → URL Generator**, select scope **`bot`** and permissions **Send Messages**, **Read Message History**, and **View Channels**, open the generated invite URL, and add the bot to your server (guild).
5. Enable **Developer Mode** in Discord settings to right-click and copy your **Server (Guild) ID** and **Channel ID**.

### Step 2: Connect & enable in Kompile
```bash
export DISCORD_BOT_TOKEN="<your-discord-bot-token>"

kompile auth channel connect discord \
  --name eng-discord \
  --secret-from-env botToken=DISCORD_BOT_TOKEN \
  --set allowedGuildIds=123456789012345678 \
  --set allowedChannelIds=987654321098765432 \
  --set requireMentionInGuilds=true \
  --set workingDirectory=/path/to/your-repo \
  --set allowHarnessSend=true \
  --enable
```
*(Setting `requireMentionInGuilds=true` keeps noisy team channels clean — the bot responds when `@mentioned` in server channels while DMs always work.)*

### Step 3: Verify & test
```bash
kompile auth channel run eng-discord
kompile auth channel test eng-discord --target 987654321098765432 --message "Kompile Discord bot ready"
```

---

## 4. Connect WhatsApp (Meta Business Cloud API Webhook)

WhatsApp uses Meta's **WhatsApp Business Cloud API**, which delivers inbound messages to Kompile's signed HTTPS webhook endpoint:
**`/api/kclaw/channels/webhook/whatsapp`** (verified with `X-Hub-Signature-256`).

### Step 1: Gather Meta WhatsApp credentials
1. In the **Meta for Developers** dashboard, open (or create) a Business app with the **WhatsApp** product enabled.
2. From **WhatsApp → API Setup**, copy:
   - **Phone number ID** (`phoneNumberId`, 5–32 digits — *not* the display phone number)
   - A permanent System User **Access Token** (`WHATSAPP_ACCESS_TOKEN`)
3. From **App Settings → Basic**, copy your **App Secret** (`WHATSAPP_APP_SECRET`).
4. Choose a random **Webhook Verify Token** string (`WHATSAPP_VERIFY_TOKEN`) that you will enter in both Kompile and Meta.

### Step 2: Connect & enable in Kompile
```bash
export WHATSAPP_ACCESS_TOKEN="<meta-access-token>"
export WHATSAPP_VERIFY_TOKEN="<your-random-verify-token>"
export WHATSAPP_APP_SECRET="<meta-app-secret>"

kompile auth channel connect whatsapp \
  --name ops-whatsapp \
  --secret-from-env accessToken=WHATSAPP_ACCESS_TOKEN \
  --secret-from-env verifyToken=WHATSAPP_VERIFY_TOKEN \
  --secret-from-env appSecret=WHATSAPP_APP_SECRET \
  --set phoneNumberId=123456789012345 \
  --set allowedPhoneNumbers=+15551234567 \
  --set workingDirectory=/path/to/your-repo \
  --set allowHarnessSend=true \
  --enable
```

### Step 3: Register the webhook URL in Meta
1. Expose your running Web Harness (`:8081`) or Kompile Server (`:8080`) over HTTPS (for example via a reverse proxy, Tailscale Funnel, or cloud load balancer).
2. In Meta **WhatsApp → Configuration → Webhook**:
   - **Callback URL:** `https://<your-public-host>/api/kclaw/channels/webhook/whatsapp`
   - **Verify token:** the exact `WHATSAPP_VERIFY_TOKEN` you configured above
3. Click **Verify and save**, then subscribe to the **`messages`** webhook field.

### Step 4: Verify & test
```bash
kompile auth channel run ops-whatsapp
kompile auth channel test ops-whatsapp --target +15551234567 --message "Kompile WhatsApp bridge active"
```

---

## 5. Connect Email (IMAP Polling + SMTP Replies)

Email polls an IMAP inbox on a schedule and replies over SMTP — **no public webhook required**. To prevent forged `From:` headers from triggering your agent, Kompile requires `trustedAuthenticationServer`: the authserv-id prepended to `Authentication-Results` headers by your receiving mail server (for example `mx.google.com` for Gmail/Google Workspace).

### Step 1: Prepare mailbox credentials
1. Create a dedicated agent mailbox (e.g., `kompile-bot@yourdomain.com`) and generate an **App Password** (recommended over your main account password).
2. Note your provider's IMAP host/port (default `993`), SMTP host/port (default `587`), and receiving MTA `Authentication-Results` server name (inspect raw headers on any received email — the first token after `Authentication-Results:` is your `trustedAuthenticationServer`, such as `mx.google.com`).

### Step 2: Connect & enable in Kompile
```bash
export KOMPILE_EMAIL_PASSWORD="<your-imap-smtp-app-password>"

kompile auth channel connect email \
  --name ops-email \
  --secret-from-env password=KOMPILE_EMAIL_PASSWORD \
  --set imapHost=imap.gmail.com \
  --set imapPort=993 \
  --set smtpHost=smtp.gmail.com \
  --set smtpPort=587 \
  --set username=kompile-bot@yourdomain.com \
  --set fromAddress=kompile-bot@yourdomain.com \
  --set fromName="Kompile Ops" \
  --set trustedAuthenticationServer=mx.google.com \
  --set pollIntervalSeconds=60 \
  --set allowedSenders=alice@yourdomain.com,bob@yourdomain.com \
  --set workingDirectory=/path/to/your-repo \
  --set allowHarnessSend=true \
  --enable
```

### Step 3: Verify & test
```bash
kompile auth channel run ops-email
kompile auth channel test ops-email --target alice@yourdomain.com --message "Kompile email channel ready"
```
Send an email from an allowlisted address (`alice@yourdomain.com`) with `/status` in the body (or a real task) and Kompile replies directly in the same thread.

---

## 6. Steer live chats & attach to running sessions from inside any channel

Once any of the five channels is running (via `kompile chat --web`, `kompile auth channel serve`, or `kompile-server`), send these commands from your chat app or email (use `!` instead of `/` on platforms like Slack or Discord if `/` is captured by native slash commands):

1. `/status` *(or `!status`)* — confirms the active workspace directory, agent/model, active session, and live registered Kompile instances.
2. `/sessions` *(or `!sessions`)* — lists open live terminal chats and recent saved Web Chat sessions.
3. `/attach <session-id>` *(or `!attach <session-id>`)* — routes your Slack/Telegram/Discord/WhatsApp/Email messages straight into an existing terminal or Web Chat session (updates Web Harness live; send `/detach` to return to the channel's own dedicated session). You can also pin `sessionId` directly in the `/#/channels` UI form.
4. `/instances` & `/use <instance-name>` (or `/cd /path/to/other-repo`) — switches your channel conversation to another running harness instance or repository.
5. Send a real task: *"Check open test failures and summarize the latest diff."*
6. Send `/new` *(or `/reset`)* whenever you want to start a clean session on a new topic.

---

## 7. Optional: let agents send allowlisted notifications (`channel` MCP tool)

Because you passed `--set allowHarnessSend=true` above, any agent in CLI chat, Web Chat, or a 24/7 software factory workflow can send status updates **strictly to targets already in your connection's allowlist**:

> **Prompt:** *"When the nightly build finishes, use the `channel` tool to check status on `team-slack` and send a short build summary to `C0123456789` (confirm before sending)."*

Kompile enforces two hard rails on agent delivery:
- The target **must** already exist in the connection's allowlist (`allowedChannelIds` / `allowedChatIds` / `allowedPhoneNumbers` / `allowedSenders`).
- `allowHarnessSend=true` must be enabled by the operator, and `confirmed=true` must be approved.

---

## 8. Vertical use cases: how teams use each channel

| Channel | Best-Fit Verticals | Example Workflow |
|---|---|---|
| **Telegram** | **24/7 Software Factories (On-Call)** & **Field Logistics** | An on-call engineer or operations lead messages `ops-telegram` from mobile, runs `!sessions` → `!attach <id>` to jump into a live overnight build session (or asks *"Which Q4 cold-chain SKUs are exposed to the AlpineFoods port delay?"*), and receives a concise answer with exact test milestones or source-row citations — with zero inbound webhook setup. |
| **Slack** | **24/7 Software Factories** & **E-Commerce / Merchandising Ops** | Run two named connections side by side: `slack-eng` (pinned to your service repo with `respondToAllMessages=false`) where teammates `@mention` the bot in `#release-ops` to triage failing builds, inspect `/diffs`, stage a `draft` fix, and post nightly build summaries (`allowHarnessSend=true`); and `slack-ops` (pinned to your catalog workspace) where merchandisers ask which storefront bundles violate shipping rules. |
| **Discord** | **Developer Studios / Open-Source Factories** & **Marketplace Ops** | Pin `eng-discord` (`requireMentionInGuilds=true`) to a dev server so contributors can query `code_graph` callers or check recent test milestones by `@mentioning` the bot without noise — or let marketplace ops teams query which seller listings inherit lithium-battery air-shipping restrictions from component SKUs. |
| **WhatsApp** | **Warehouse Floors, Freight Logistics** & **Executive Ops** | Allowlisted warehouse managers or freight coordinators message a Meta WhatsApp Business number from the floor (*"Can WH-NE-02 receive SKU-4410 from AlpineFoods?"*) and get an instant grounded reply citing `warehouse-capabilities.pdf` and `vendor-handling-sheets.xlsx`, plus opt-in alerts when high-priority port delays or cold-chain conflicts surface. |
| **Email** | **Finance / AP Invoice Reconciliation**, **Procurement** & **Async Engineering Digests** | Bind `ap-triage@yourdomain.com` (`imapFolder=AP-Review`, `trustedAuthenticationServer=mx.google.com`, allowlisted finance controllers) to your finance `.kgraph` workspace: forwarding a vendor dispute or scanned invoice triggers a 3-way match (`PO → Invoice → Bank Settlement`) and replies directly in-thread with exact variance citations and duplicate-posting flags. |

---

## Troubleshooting & day-2 operations

- **Rotate a token without recreating the connection:**
  ```bash
  kompile auth channel rotate team-slack --secret-from-env botToken=NEW_SLACK_BOT_TOKEN
  ```
- **Run local channels headless in a background terminal (no Web UI):**
  ```bash
  kompile auth channel serve -C /path/to/your-repo
  ```
- **Temporarily pause or remove a channel:**
  ```bash
  kompile auth channel disable ops-telegram
  kompile auth channel disconnect ops-telegram
  ```

## Next steps

- **[Tutorials: Building Support Bots With Channels](./support-bot-tutorials.md)** — step-by-step recipes for read-only Slack helpdesks, customer email support, Discord community support, and VIP Telegram/WhatsApp bots
- **[Channels: Overview, Security & CLI/MCP Reference](../concepts/channels.md)** — full settings table, security model, and command reference
- **[Walkthrough: Connecting & Using Integrations](./integrations-walkthrough.md)** — connect Google, Microsoft, Notion, Atlassian, Reddit, Obsidian, and 11 ERPs (and share Slack/Discord/Email credentials bilaterally)
- **[24/7 Software Factories](./software-factories.md)** — pair channels with background monitors, failover, staged drafts, and quorum reviews
- **[Connecting Peers & Remote Storage](./peer-walkthroughs.md)** — share memories, skills, and transcripts across machines
