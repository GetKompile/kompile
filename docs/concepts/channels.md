# Channels: Messaging Surfaces for Federated Agents

Kompile's **Channels** component connects your Kompile agents directly to five real-world messaging systems — **Telegram, Slack, Discord, WhatsApp, and Email** — so teammates can talk to agents, switch repositories or running harness instances, and receive allowlisted notifications without opening a terminal.

Channels run identically across all three deployment modes:
- **Standalone CLI (`kompile auth channel serve`)** — zero server needed; runs listeners directly in the CLI harness using encrypted local storage (`~/.kompile/kclaw/channel-connections.json`).
- **Web Harness (`kompile chat --web` on `:8081` → `/#/channels`)** — manage providers, credentials, enable/disable toggles, and test deliveries right in your browser alongside Web Chat.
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

### Common settings shared by every channel

You can create **multiple named connections per provider** (for example `email-work` + `email-ops`, or `slack-eng` + `slack-alerts`) and edit them in place in `/#/channels`. Every connection also supports five optional harness-binding and safety settings (passed via `--set key=value` or the Web UI):

| Setting | Default | Purpose |
|---|---|---|
| `workingDirectory` | current directory | Pin this channel to a specific repository or data workspace folder. |
| `harnessInstance` | *(none)* | Attach this channel to a named running Kompile instance registered in `InstanceRegistry`. |
| `sessionId` | *(auto)* | Pin this channel directly to an open live terminal chat or saved Web Chat session (updates the Web Harness live; can also be switched anytime via `/sessions` / `/attach`). |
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

Add `--data-dir <dir>` (implies `--local`) to keep a set of connections in an **isolated channel store** instead of `~/.kompile`. The directory holds its own `kclaw/channel-connections.json`, encryption key (`config/oauth-encryption.key`) and channel session state, and is served only by `kompile auth channel serve --data-dir <dir>`. Use this when a product embeds Kompile and must own its bot: connections in the shared `~/.kompile` store are auto-started by **every** `kompile chat --web`, which would put two listeners on one bot token. Isolated stores do not reuse `/#/integrations` credentials, and server-only commands (`configure`, `rotate`, `login`, `auth-status`, Telegram pairing) reject `--data-dir`. See [Elthoria's Discord bot](https://github.com/elthoria-ai/elthoria-harness) for an embedding example.

| Command | Purpose |
|---|---|
| `kompile auth channel providers` | List all supported channel providers and their settings/secrets schemas. |
| `kompile auth channel engines` | List available inbound chat engines and readiness status. |
| `kompile auth channel login [provider]` | Launch the interactive setup wizard (or start Slack OAuth when `provider=slack`). |
| `kompile auth channel connect <provider>` | Create a named connection (`--name`, `--agent`, `--engine`, `--model`, `--set k=v`, `--oauth`, `--secret-from-env`, `--secret-file`, `--secret-stdin`, `--enable`, `--local`, `--data-dir`). |
| `kompile auth channel list` *(alias `ls`)* | List configured connections, engines, enabled flags, and runtime states. |
| `kompile auth channel status <name>` | Inspect one connection's settings and runtime health (zero secrets shown). |
| `kompile auth channel configure <name>` | Update non-secret settings, `--agent`, `--engine`, `--model`, `--enable`, or `--disable`. |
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
- **[24/7 Software Factories](../getting-started/software-factories.md)** — run continuous team engineering loops steered from Slack, Discord, Telegram, WhatsApp, or Email
- **[Web Harness](./web-harness.md)** — manage channels from the `/#/channels` browser page alongside live multi-project chat
