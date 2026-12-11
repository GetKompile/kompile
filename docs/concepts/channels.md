# Channels: Messaging Surfaces for Federated Agents

Kompile's **Channels** component connects your Kompile agents directly to five real-world messaging systems — **Telegram, Slack, Discord, WhatsApp, and Email** — so teammates can talk to agents, switch repositories or running harness instances, and receive allowlisted notifications without opening a terminal.

Channels run identically across all three deployment modes:
- **Standalone CLI (`kompile auth channel serve`)** — zero server needed; runs listeners directly in the CLI harness using encrypted local storage (`~/.kompile/kclaw/channel-connections.json`).
- **Web Harness (`kompile chat --web` on `:8081` → `/#/channels`)** — manage providers, credentials, enable/disable toggles, and test deliveries right in your browser alongside Web Chat. Product hosts (`--single-chat --product-profile`) expose the same page through a **Chat Channels** button when their policy declares `channels` (see [Declarative vertical web chat](../cli/spins.md#declarative-vertical-web-chat-productchatpolicy)). While a product session is open, it is also a live attach target: a channel attached to the product session id (`sessionId` or `!attach`) runs its turns inside that same session worker process, sharing its conversation, tools and MCP servers. The worker admits them one at a time through the same idle gate as browser turns.
- **Kompile Server (`kompile-server` on `:8080` → Agent Hub → Channels)** — shared multi-user team control plane with one-time browser login codes (`kompile auth channel web-login`).

> [!TIP]
> **Ready to connect a channel right now?** Jump straight to **[Walkthrough: Connecting Telegram, Slack, Discord, WhatsApp & Email](../getting-started/channel-walkthroughs.md)** for step-by-step setup instructions for all five providers.

---

## 1. How Channels work

```mermaid
flowchart LR
    MSG["Messaging Providers\n• Telegram (Long Polling)\n• Slack (Web API + Socket Mode)\n• Discord (Bot Gateway + REST)\n• WhatsApp (Cloud API Webhook)\n• Email (IMAP Poll + SMTP)"] <--> RT["Kompile Channel Runtime\n• Allowlist & signature verification\n• Encrypted secrets (write-only)\n• Session tracking & chunking"]
    RT -->|"In-channel commands\n/status /instances /use /cd /agent /model /new"| EXEC["Harness Channel Executor\n(kompile CLI / Web Harness :8081 / Server :8080)"]
    EXEC --> AGENT["Active Agent + Workspace\n(Enforcer, Judge, Memory, Code Index, .kgraph)"]
    AGENT -.->|"Opt-in allowlisted delivery\n(channel MCP tool, allowHarnessSend=true)"| RT
```

1. **Inbound messages are authenticated and allowlist-checked first.** Every provider adapter verifies transport authenticity (Slack Socket Mode, Discord Gateway, Meta `X-Hub-Signature-256` on WhatsApp webhooks, or MTA `Authentication-Results` on Email) and checks the connection's explicit allowlist before invoking an agent.
2. **Each channel conversation preserves its own session.** Follow-up messages in the same chat or thread automatically resume the same agent session until you send `/new`.
3. **Full harness governance still applies.** Every turn triggered from Slack, Telegram, Discord, WhatsApp, or Email runs through the exact same Kompile harness — including [The Enforcer](./enforcer.md), [The Judge](./judge.md), [Subagents](./subagents.md), [Persistent Memory](./memory.md), and your project's `.kompile/` rules.

---

## 2. Built-in channel providers

| Provider (`providerId`) | Transport | Required Secrets (Env Hint) | Allowlist Setting | Key Provider Settings |
|---|---|---|---|---|
| **`telegram`** | Bot API long polling | `botToken` (`TELEGRAM_BOT_TOKEN`) | `allowedChatIds` (numeric chat IDs) | Built-in one-time pairing (`telegram pair` / `approve`), `diagnostics`, `webhook` / `delete-webhook` |
| **`slack`** | Web API + **Socket Mode** | `botToken` (`SLACK_BOT_TOKEN`, optional if `useOAuth=true`), `appToken` (`SLACK_APP_TOKEN`) | `allowedChannelIds` | `useOAuth` (default `false`), `respondToAllMessages` (default `false` — mentions only) |
| **`discord`** | Discord Bot Gateway + REST | `botToken` (`DISCORD_BOT_TOKEN`) | `allowedChannelIds`, `allowedGuildIds` | `requireMentionInGuilds` (default `false`; DMs always work) |
| **`whatsapp`** | Meta Business Cloud API **Webhook** (`/api/kclaw/channels/webhook/whatsapp`) | `accessToken` (`WHATSAPP_ACCESS_TOKEN`), `verifyToken` (`WHATSAPP_VERIFY_TOKEN`), `appSecret` (`WHATSAPP_APP_SECRET`) | `allowedPhoneNumbers` | `phoneNumberId` (required, 5–32 digits) |
| **`email`** | IMAP polling + SMTP replies | `password` (`KOMPILE_EMAIL_PASSWORD`) | `allowedSenders` (exact addresses) | `imapHost`, `imapPort` (`993`), `smtpHost`, `smtpPort` (`587`), `username`, `fromAddress`, `fromName` (`Kompile`), `trustedAuthenticationServer` (required), `pollIntervalSeconds` (`60`, range `5`–`3600`) |

### Channel types (`--type`)

Every connection chooses one of two channel types:

| Channel Type | Behavior |
|---|---|
| **`RESPOND`** *(default)* | Responds directly in each channel conversation (or into an explicitly attached `sessionId`). |
| **`USER_SESSIONS`** | Automatically creates or reuses a separate named Kompile harness session for each sender (`from` / username). Matching sessions appear with the user's name in Web Harness and `/sessions`, route live into an already-open CLI/Web/Product session via `SessionChannelInbox` if running, and otherwise create/resume the named session transcript. |

### Common settings shared by every channel

You can create **multiple named connections per provider** (for example `email-work` + `email-ops`, or `slack-eng` + `slack-alerts`) and edit them in place in `/#/channels`. Every connection also supports optional harness-binding and safety settings (passed via `--set key=value` or the Web UI):

| Setting | Default | Purpose |
|---|---|---|
| `workingDirectory` | current directory | Pin this channel to a specific repository or data workspace folder. |
| `harnessInstance` | *(none)* | Attach this channel to a named running Kompile instance registered in `InstanceRegistry`. |
| `sessionId` | *(auto)* | Pin this channel directly to an open live terminal chat or saved Web Chat session (updates the Web Harness live; can also be switched anytime via `/sessions` / `/attach`). |
| `sessionUserNames` | *(empty)* | Optional list of sender names (`from`) for `USER_SESSIONS` mode (supports exact names or `sender=sessionName` aliases; when empty, every named sender automatically gets a dedicated harness session). |
| `allowAllInbound` | `false` | Explicitly opt in to accepting inbound messages from senders outside the allowlist. |
| `allowHarnessSend` | `false` | Allow agents using the `channel` MCP tool to send outbound messages (still restricted strictly to targets in the connection's explicit allowlist). |

*(Email channels also support `imapFolder` to poll a specific mailbox folder rather than `INBOX`.)*

### Bilateral credential sharing with Integrations (`/#/integrations`)

For providers that exist as both Read-Only **[Integrations](./integrations.md)** and Chat Channels — **`slack`**, **`discord`**, and **`email`** — credentials are stored encrypted on disk (AES-256-GCM, **zero environment variables required**) and **shared automatically** via `SharedIntegrationCredentialReader`:
- If you already authenticated Slack, Discord, or Email in `/#/integrations`, `/#/channels` detects it automatically so you can leave the token/password blank to reuse it (or paste a different secret to override).
- Conversely, credentials saved in `/#/channels` appear automatically in `/#/integrations` with a **Manage in Channels** link.

---

## 3. Steering your agent & attaching to live chats from inside any channel

Once a channel is running, authorized users can send plain messages to chat with the agent — or use built-in **in-channel commands** (supporting both `/` and `!` prefixes — e.g. `/status` or `!status`, useful on platforms like Slack/Discord that intercept `/` commands — and even inside an email body) to inspect, switch workspaces, or **attach directly to a live terminal or Web Chat session**:

| Command | What it does |
|---|---|
| `/help` | List available in-channel commands. |
| `/status` *(or `!status`)* | Show active harness instance, workspace directory, agent/model overrides, active session, and count of live registered Kompile instances. |
| `/sessions` *(or `!sessions`)* | List open live interactive terminal chats and recent saved Web Chat sessions. |
| `/attach <session-id>` *(or `!attach`)* | Route this channel's messages directly into an existing live or saved Kompile chat session (updates Web Harness live). |
| `/detach` | Detach from the pinned chat and return to this channel's own dedicated harness session. |
| `/instances` | List live registered Kompile harness instances on the host. |
| `/use <instance\|local>` | Attach this channel conversation to a running harness instance and switch to its workspace directory. |
| `/cd <path>` *(or `/workspace <path>`)* | Switch the channel's active working directory to `<path>`. |
| `/agent <name\|default>` | Override (or clear) the agent persona handling messages in this channel (e.g., `/agent researcher`). |
| `/model <id\|default>` | Override (or clear) the model for this channel conversation. |
| `/new` *(or `/reset`)* | Reset the conversation epoch and start a fresh session on the next message. |

---

## 4. Security model (fail-closed by default)

- **Empty allowlists deny inbound traffic:** Leaving `allowedChatIds`, `allowedChannelIds`, `allowedPhoneNumbers`, or `allowedSenders` empty blocks all inbound triggers until you add targets or explicitly set `allowAllInbound=true`.
- **Write-only encrypted secrets:** Secrets are accepted only on `connect` / `rotate` (via `--secret-from-env`, `--secret-file`, `--secret-stdin`, or masked interactive prompt), encrypted at rest, and never returned by `status`, `list`, REST views, or MCP tools.
- **No unguarded outbound agent spam:** The `channel` MCP tool refuses `action=send` unless the operator enabled `allowHarnessSend=true` on that connection, the `target` is explicitly in the connection's allowlist, and `confirmed=true` is supplied.
- **Transport-specific anti-spoofing:**
  - **Telegram:** `telegram pair` generates a 10-minute one-time challenge (never stored in plaintext) and `telegram approve --chat-id <id>` enforces TOCTOU confirmation of the exact chat ID (and warns before authorizing a group chat).
  - **WhatsApp:** Inbound webhooks require valid `X-Hub-Signature-256` HMAC verification against `appSecret`.
  - **Email:** Inbound messages are verified against the receiving mail server's `Authentication-Results` header (`trustedAuthenticationServer`, e.g., `mx.google.com`) so forged `From:` headers cannot invoke your agent.

---

## 5. CLI & MCP reference

### CLI commands (`kompile auth channel` — alias `kompile auth channels`)

Add `--local` to manage local `~/.kompile` channel storage directly without a running server, or omit `--local` to target a running Web Harness (`:8081`) or Kompile Server (`:8080`).

| Command | Purpose |
|---|---|
| `kompile auth channel providers` | List all supported channel providers and their settings/secrets schemas. |
| `kompile auth channel engines` | List available inbound chat engines and readiness status. |
| `kompile auth channel login [provider]` | Launch the interactive setup wizard (or start Slack OAuth when `provider=slack`). |
| `kompile auth channel connect <provider>` | Create a named connection (`--name`, `--type RESPOND\|USER_SESSIONS`, `--agent`, `--engine`, `--model`, `--set k=v`, `--oauth`, `--secret-from-env`, `--secret-file`, `--secret-stdin`, `--enable`, `--local`). |
| `kompile auth channel list` *(alias `ls`)* | List configured connections, types, engines, enabled flags, and runtime states. |
| `kompile auth channel status <name>` | Inspect one connection's settings and runtime health (zero secrets shown). |
| `kompile auth channel configure <name>` | Update non-secret settings, `--type`, `--agent`, `--engine`, `--model`, `--enable`, or `--disable`. |
| `kompile auth channel rotate <name>` | Rotate selected secrets without recreating the connection. |
| `kompile auth channel enable\|disable <name>` | Persistently enable or disable a connection. |
| `kompile auth channel test <name> --target <t> [--message <m>]` | Send a test message through a running connection. |
| `kompile auth channel run <name>` *(alias `start`)* | Verify engine readiness, enable the connection, and wait for `RUNNING` state. |
| `kompile auth channel serve [name...]` | Run enabled local channel listeners directly inside the CLI harness (`-C/--cwd`, `--data-dir`, `--wait-seconds`). |
| `kompile auth channel telegram <subcmd> <name>` | `pair`, `status <pairingId>`, `approve <pairingId> --chat-id <id>`, `cancel <pairingId>`, `diagnostics`, `webhook`, `delete-webhook`. |
| `kompile auth channel web-login` | Mint a one-time 5-minute code for the Admin Web Channels console (`:8080`). |
| `kompile auth channel disconnect <name>` | Remove a configured channel connection. |

### Agent MCP tool (`channel`)

Agents in CLI chat, Web Chat, or external MCP clients access non-secret channel operations through the `channel` tool:

| `action` | Parameters | Behavior |
|---|---|---|
| `providers` | — | List available channel providers and capabilities. |
| `auth` | `provider` | Check provider auth readiness and setup guidance (no secrets). |
| `login` | `provider`, `confirmed=true` | Guide user through interactive login (mints one-time browser code when supported). |
| `connections` | — | List configured named channel connections. |
| `status` | `name` | Inspect one connection's runtime state and non-secret settings. |
| `send` | `name`, `target`, `message`, `confirmed=true` | Send a message to an explicitly allowlisted target on a connection with `allowHarnessSend=true`. |

---

## Next steps

- **[Walkthrough: Connecting Telegram, Slack, Discord, WhatsApp & Email](../getting-started/channel-walkthroughs.md)** — step-by-step setup guide for every channel
- **[Tutorials: Building Support Bots With Channels](../getting-started/support-bot-tutorials.md)** — end-to-end recipes for Slack helpdesks, customer email support, Discord community support, and Telegram/WhatsApp VIP & field support bots
- **[24/7 Software Factories](../getting-started/software-factories.md)** — run continuous team engineering loops steered from Slack, Discord, Telegram, WhatsApp, or Email
- **[Web Harness](./web-harness.md)** — manage channels from the `/#/channels` browser page alongside live multi-project chat
