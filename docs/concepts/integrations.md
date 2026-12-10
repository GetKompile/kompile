# Integrations: Read-Only Workspace, Knowledge & ERP Connectors

Kompile's **Integrations** component connects your external workspace tools, note vaults, and ERP systems directly into your local Kompile `CredentialStore` (`~/.kompile/auth.json`, **zero environment variables required**) so agents, unified **[Sources](./peers-and-sources.md)** (`/#/sources`), and **[Contextual Intelligence](../getting-started/contextual-intelligence-walkthrough.md)** (`:8083`) can browse, search, preview, and crawl your real operational data.

Manage integrations from three synchronized surfaces:
- **Web Harness (`kompile chat --web` on `:8081` → `/#/integrations`)** — full visual manager across **Cloud & SaaS**, **Obsidian Vaults**, and **ERP Connectors**, with in-browser OAuth App Registration, multi-account switching, and **1-Click Test Read (Dry-Run Preview)**.
- **Inside chat (`/integrations`)** — inspect readiness, print OAuth/token setup guides, configure Obsidian vaults, and trigger NoteSync without leaving chat.
- **Agent MCP tool (`integrations`)** — non-secret discovery, setup guidance, Obsidian profile management, and NoteSync controls (secrets are never passed through LLM tool calls).

> [!TIP]
> **Want step-by-step setup instructions for each provider?** Follow **[Walkthrough: Connecting & Using Integrations](../getting-started/integrations-walkthrough.md)**.

---

## 1. Integrations vs. Channels (and automatic credential sharing)

Kompile separates **read-only data integrations** from **bidirectional messaging channels** cleanly, while sharing credentials automatically where providers overlap:

| Surface | Web Route | Purpose |
|---|---|---|
| **Read-Only Integrations** | `/#/integrations` | Pull documents, emails, pages, messages, notes, and ERP records into `kompile sources`, hybrid search, and `.kgraph` Fact Sheets. |
| **Chat Channels** | `/#/channels` | Receive inbound messages from teammates and reply or execute agent turns across Telegram, Slack, Discord, WhatsApp, and Email. See **[Channels](./channels.md)**. |

**Bilateral credential sharing (Slack, Discord & Email):**
Providers that exist as both an Integration and a Channel — **`slack`**, **`discord`**, and **`email`** — share credentials automatically via `SharedIntegrationCredentialReader` and `LocalChannelCredentialBridge`:
- Authenticate Slack, Discord, or Email once in **`/#/integrations`** (no environment variables needed) and **`/#/channels`** automatically reuses your saved `botToken` or IMAP `password`/`username`/`imapHost`/`imapPort` (leave the secret field blank to share, or paste a token to override).
- Conversely, credentials saved in **`/#/channels`** appear as active channel-backed entries in **`/#/integrations`** with a **Manage in Channels** link.

---

## 2. Supported integration families

### Cloud & SaaS connectors (`/#/integrations` → Cloud & SaaS)

| Provider | Auth Modes | Unified Source Ref (`kompile sources`) | Highlights |
|---|---|---|---|
| **Google** | Browser OAuth (selectable read-only scopes: Drive, Gmail, Docs, Calendar) | `gmail:label:inbox`, `gdrive:folder:<id>`, `gdocs`, `google-workspace` | In-browser OAuth App Registration (Client ID/Secret + copyable Redirect URI), multi-account labels (`personal`/`work`), manual code paste for SSH |
| **Microsoft** | Browser OAuth (optional Tenant ID, default `common`) | `onedrive:folder:<id>` | OneDrive / Outlook read-only access + multi-account switching |
| **Notion** | Browser OAuth **or** Static Internal Integration Token | `notion`, `notion:<page-or-db-id>` | Workspace discovery, database/page browsing, and NoteSync support |
| **Atlassian** | Browser OAuth **or** Static API Token | `jira:https://<site>.atlassian.net\|<PROJ>`, `confluence:https://<site>.atlassian.net/wiki\|<SPACE>` | Covers both Jira projects and Confluence spaces under one setup |
| **Reddit** | Browser OAuth (or public subreddit reads) | `reddit:r/<subreddit>` | Browse and search posts/comments with zero secrets in `sources.json` |
| **Slack** | Browser OAuth **or** Bot Token *(shared with Channels)* | `slack:<channel>` | History/message reading + bilateral sharing with Slack Chat Channels |
| **Discord** | Static Bot Token *(shared with Channels)* | `discord:<guildId>[/<channelIds>]` | Guild/channel history reading + bilateral sharing with Discord Chat Channels |
| **Email (IMAP/POP3)** | Static Password / App Password *(shared with Channels)* | `email:<user>@<host>` | Inbox reading + bilateral sharing with Email Chat Channels |

### Obsidian Vaults & NoteSync (`/#/integrations` → Obsidian Vaults)

- **Two connection modes:** Point at a **local vault directory** on disk (e.g. `/home/user/Obsidian/Notes`) and/or the **Obsidian Local REST API** (`http://127.0.0.1:27123` + API token).
- **Deterministic vault extraction:** Kompile extracts Obsidian vaults deterministically — preserving **wikilinks (`[[...]]`)**, **typed YAML frontmatter**, **JSON Canvas (`.canvas`)**, **Excalidraw drawings**, and **Dataview** queries directly into searchable chunks and `.kgraph` entities/relations.
- **NoteSync controls (CLI + Web Harness `/api/agents/chat/integrations`):** Configure and trigger Crawl Manager NoteSync (`obsidianEnabled`, `obsidianFileWatchEnabled`, `notionEnabled`, `schedulerEnabled`, `schedulerCheckIntervalMs`, plus `test`, `pull`, and bidirectional `sync`).

### ERP Connectors (`/#/integrations` → ERP Connectors)

Kompile supports **11 built-in ERP connector types**, stored securely in `CredentialStore` and referenced in `/sources` as `erp:<type>:<name>` (for example `erp:odoo:prod` or `erp:sap-netweaver:prod`):

`SAP_NETWEAVER` · `ODATA` · `DYNAMICS365` · `NETSUITE` · `ODOO` · `SALESFORCE` · `ORACLE_FUSION` · `ORACLE_EBS` · `JD_EDWARDS` · `INFOR_MONGOOSE` · `ACUMATICA`

---

## 3. Zero-secret security model

- **No environment variables required:** OAuth client registrations, refresh tokens, static API keys, Obsidian REST tokens, and ERP credentials are stored locally in `~/.kompile/auth.json` — never committed to `.kompile/` or `sources.json`.
- **Agents never see raw secrets:** The `integrations` MCP tool and `/integrations` command strictly separate non-secret status/config actions from interactive authentication (`client`, `login`, `token`, `obsidian-token`, `erp`), which run exclusively in your terminal or `/#/integrations` browser UI.
- **1-Click Dry-Run Test Read:** Every connector in `/#/integrations` includes a zero-persistence **Test Read (up to 3 items)** preview so you can verify credentials and locators before crawling or indexing anything.

---

## 4. `/integrations` slash commands & `integrations` MCP tool

Run these directly in `kompile chat` (or ask your agent to call the `integrations` MCP tool for non-secret checks):

```text
/integrations                                             # Show readiness of all external integrations
/integrations status                                      # Detailed OAuth, token, Obsidian, ERP & NoteSync status
/integrations guide <provider>                            # Print OAuth/token setup steps & Redirect URI
/integrations client <provider>                           # [terminal/web UI] Register OAuth Client ID & Secret
/integrations login <provider>                            # [terminal/web UI] Run browser OAuth sign-in
/integrations token <provider>                            # [terminal/web UI] Store static bot/API/app-password token
/integrations erp [list]                                  # List configured ERP connections (or open setup wizard)
/integrations obsidian                                    # List configured Obsidian vault profiles
/integrations obsidian set <name> path=<dir> [rest=<url>] [enabled=true|false] [watch=true|false] [interval=<min>]
/integrations obsidian remove <name> --yes                # Remove an Obsidian vault profile
/integrations obsidian-token <name>                       # [terminal/web UI] Store Obsidian Local REST API token
/integrations sync-config [obsidian=true|false] [watch=true|false] [notion=true|false] [scheduler=true|false] [interval-ms=<ms>]
/integrations sync-connections <factSheetId>              # List Crawl Manager NoteSync connections
/integrations sync-test <connectionId>                    # Test a Crawl Manager NoteSync connection
/integrations sync-trigger <connectionId> [--pull-only] --yes
```

---

## Next steps

- **[Walkthrough: Connecting & Using Integrations](../getting-started/integrations-walkthrough.md)** — step-by-step setup for Google, Microsoft, Notion, Atlassian, Reddit, Slack, Discord, Email, Obsidian, and all 11 ERP connectors
- **[Channels: Messaging Surfaces](./channels.md)** & **[Connecting Channels Walkthrough](../getting-started/channel-walkthroughs.md)** — bidirectional agent messaging & bilateral credential sharing
- **[Peers & Sources](./peers-and-sources.md)** — how connected integrations auto-appear in `kompile sources` and `/#/sources`
