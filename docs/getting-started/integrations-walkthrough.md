# Walkthrough: Connecting & Using Every Integration

Kompile's **Read-Only Integrations** let you connect Google Drive, Gmail, Microsoft OneDrive/Outlook, Notion, Atlassian (Jira & Confluence), Reddit, Slack, Discord, Email, Obsidian vaults, and 11 ERP systems directly into your local Kompile `CredentialStore` — **with zero environment variables required** — and immediately browse, search, preview, or crawl them across **Web Chat (`:8081`)**, **`kompile sources`**, and **Contextual Intelligence (`:8083`)**.

> **Looking for the full architecture and command reference?** See **[Integrations: Read-Only Workspace, Knowledge & ERP Connectors](../concepts/integrations.md)**.

---

## Open the Integrations manager (Web UI or terminal)

Launch the Web Harness and open **`http://localhost:8081/#/integrations`**:

```bash
kompile chat --web
```

You will see three tabs at the top — **Cloud & SaaS**, **Obsidian Vaults**, and **ERP Connectors** — plus quick links to **Sources** (`/#/sources`) and **Channels** (`/#/channels`).

*(Prefer the terminal? Run `/integrations` inside `kompile chat` — every browser step below has a matching `/integrations guide|client|login|token|obsidian|erp` command.)*

---

## 1. Google (Drive, Gmail, Docs & Calendar)

Google uses browser OAuth with **per-scope read-only checkboxes**, so you only request the scopes enabled on your Google Cloud OAuth consent screen.

1. In **`/#/integrations` → Cloud & SaaS**, select **Google**.
2. Under **OAuth App Registration**:
   - Click **Copy** beside the shown **Redirect URI** and register it on your Google Cloud OAuth 2.0 Web Client.
   - Paste your **Client ID** and **Client Secret** and click **Save App Registration**.
3. Under **OAuth Sign-In**:
   - Choose your **Google Read-Only Scopes** (**Drive** and **Gmail** are checked by default; check **Docs** or **Calendar** if enabled in your GCP project).
   - Optionally enter an **Account Label** (e.g., `work` or `personal` — you can sign in to multiple accounts and switch active accounts anytime with **Use**).
   - *(Working over SSH or on a remote box? Check **Manual code / redirect URL paste**.)*
   - Click **Sign in with Browser** and complete Google consent.
4. **Verify immediately with 1-Click Test Read:** Under **Test Read (Dry-Run Preview)**, choose **Google Drive** or **Gmail** (optional locator such as `label:inbox` or a Drive folder ID) and click **Test Read (3 items)**. You see 3 live preview items with zero disk persistence.
5. **Use in agents & sources:** Register `gdrive:folder:<id>` or `gmail:label:inbox` in `/#/sources` (or `kompile sources add work-mail type=integration ref=gmail:label:inbox`), or pick Google as a live connector inside Contextual Intelligence (`/#/fact-sheets`).

---

## 2. Microsoft (OneDrive & Outlook)

1. Select **Microsoft** under **Cloud & SaaS**.
2. Under **OAuth App Registration**, copy the **Redirect URI** into your Microsoft Entra ID (Azure AD) App Registration, enter your **Client ID**, **Client Secret**, and optional **Tenant ID** (leave blank for `common`), then click **Save App Registration**.
3. Click **Sign in with Browser** (with optional account label or manual paste mode).
4. Click **Test Read (3 items)** to verify OneDrive access, then attach `onedrive:folder:<id>` in `/#/sources` or `/#/fact-sheets`.

---

## 3. Notion (OAuth or Internal Integration Token)

Notion supports **two** auth paths — pick whichever is faster for your workspace:

- **Fastest (Static Token):** Create a Notion Internal Integration at `notion.so/my-integrations`, share your target pages/databases with it, paste the secret under **Static Token / Integration Secret** in `/#/integrations`, and click **Save Token**.
- **OAuth:** Fill **OAuth App Registration** (Client ID + Client Secret + Redirect URI) and click **Sign in with Browser**.

Verify with **Test Read (3 items)** (leave locator blank for workspace discovery, or pass a specific page/database ID). Then attach `notion` or `notion:<page-or-db-id>` in `/#/sources`, or enable Notion sync in NoteSync (`/integrations sync-config notion=true`).

---

## 4. Atlassian (Jira & Confluence)

One Atlassian setup powers both **Jira** and **Confluence**:

- **Static API Token:** Generate an Atlassian API token, paste it under **Static Token / Integration Secret**, and click **Save Token**.
- **OAuth:** Save your Atlassian OAuth Client ID/Secret and click **Sign in with Browser**.

Under **Test Read (Dry-Run Preview)**, pick **Jira** or **Confluence** with a locator:
- Jira: `https://<your-site>.atlassian.net|<PROJECT_KEY>`
- Confluence: `https://<your-site>.atlassian.net/wiki|<SPACE_KEY>`

Click **Test Read (3 items)** to verify live reads before crawling into a Fact Sheet or attaching in `/#/sources`.

---

## 5. Reddit

1. Select **Reddit** under **Cloud & SaaS**.
2. For private/authenticated rate limits, save your Reddit OAuth App Registration and click **Sign in with Browser** (public subreddit reads also work via `reddit:r/<subreddit>`).
3. Test with locator `r/LocalLLaMA` under **Test Read (3 items)**, or add directly via CLI:
   ```bash
   kompile sources add ml-reddit type=integration ref=reddit:r/LocalLLaMA
   ```

---

## 6. Slack, Discord & Email (Bilateral Sharing With Channels!)

Slack, Discord, and Email work as **both Read-Only Integrations and Bidirectional Chat Channels** — and **share credentials automatically** so you only enter secrets once:

- **Slack:** Sign in with Slack OAuth or paste your Bot Token (`xoxb-…`) under **Cloud & SaaS → Slack**, then click **Test Read (3 items)**.
- **Discord:** Paste your Discord Bot Token under **Cloud & SaaS → Discord**, click **Save Token**, and test with locator `<guildId>` or `<guildId>/<channelId>`.
- **Email (IMAP):** Save your IMAP App Password + username/host under **Cloud & SaaS → Email** (or via `/integrations token email`), then click **Test Read (3 items)**.

**Automatic handoff to Channels:** Now click **Channels** (`/#/channels`) in the top right and add a Slack, Discord, or Email channel — Kompile detects your saved Integration credential automatically (`Reusing credential from Kompile Integrations`) so you can leave the bot token / email password blank! (Conversely, if you connected a channel first in `/#/channels`, `/#/integrations` shows the active channel-backed credential with a **Manage in Channels** button.)

---

## 7. Obsidian Vaults & NoteSync

Kompile reads Obsidian vaults deterministically — extracting **wikilinks (`[[...]]`)**, **typed YAML frontmatter**, **JSON Canvas**, **Excalidraw**, and **Dataview** into searchable notes and `.kgraph` entities.

### Connect a vault in `/#/integrations` → Obsidian Vaults
1. Under **Add / Update Obsidian Vault**, enter:
   - **Name:** e.g., `work`
   - **Local Vault Directory:** e.g., `/home/user/Obsidian/WorkNotes`
   - *(Optional)* **Local REST API URL** (`http://127.0.0.1:27123`) and **Local REST API Token** if you use the Obsidian Local REST API plugin.
2. Click **Save Vault**.
3. Click **Test Read** beside the saved vault to preview notes with zero persistence.

*(Or configure from chat in one line: `/integrations obsidian set work path=/home/user/Obsidian/WorkNotes watch=true interval=5`.)*

### Configure & trigger NoteSync (optional, with Crawl Manager)
If you run Crawl Manager (`:8082`) for scheduled or file-watched syncing into Fact Sheets, control it right from chat (or the Web Harness `/api/agents/chat/integrations` endpoints):

```text
/integrations sync-config obsidian=true watch=true notion=true scheduler=true
/integrations sync-connections 1
/integrations sync-test <connectionId>
/integrations sync-trigger <connectionId> --yes
```

---

## 8. ERP Connectors (11 Supported ERPs)

Kompile supports **11 ERP connectors** out of the box:
`SAP_NETWEAVER`, `ODATA`, `DYNAMICS365`, `NETSUITE`, `ODOO`, `SALESFORCE`, `ORACLE_FUSION`, `ORACLE_EBS`, `JD_EDWARDS`, `INFOR_MONGOOSE`, and `ACUMATICA`.

### Connect an ERP in `/#/integrations` → ERP Connectors
1. Open the **ERP Connectors** tab.
2. Under **Add / Update ERP Connection**, fill in:
   - **ERP Type:** pick any of the 11 supported types (for example `ODOO`, `SAP_NETWEAVER`, `ODATA`, `DYNAMICS365`, `NETSUITE`, `SALESFORCE`).
   - **Connection Name:** a short stable label such as `prod` or `sandbox`.
   - **Service Root URL:** your ERP API root (e.g., `https://erp.example.com/json/2/` for Odoo, `https://org.crm.dynamics.com/api/data/` for Dynamics 365, `https://acct.suitetalk.api.netsuite.com/services/rest/record/v1/` for NetSuite).
   - **Username / Client (optional):** required for Basic-auth ERPs such as `SAP_NETWEAVER` and `ORACLE_EBS`.
   - **Password / API Token:** stored encrypted in your local `CredentialStore`.
3. Click **Save ERP Connection**. *(Or run `kompile auth source erp` in the terminal for an interactive wizard.)*
4. **Use across Kompile:** Reference your connection as `erp:<type>:<name>` (for example `erp:odoo:prod` or `erp:sap-netweaver:prod`) in `/#/sources`, `crawl_documents`, or Contextual Intelligence (`/#/fact-sheets`) to crawl live SKU masters, POs, and AP/AR ledgers directly into a `.kgraph`.

---

## 9. Vertical use cases: how teams use each integration

| Integration | Best-Fit Verticals | Example Workflow |
|---|---|---|
| **Google (Drive, Gmail, Docs, Calendar)** | **E-Commerce Merchandising**, **Logistics** & **Finance Approvals** | Pull supplier handling sheets and SKU catalogs from shared Drive folders (`gdrive:folder:<id>`) alongside port-delay notices and PO price-exception approvals in Gmail (`gmail:label:inbox`), feeding both into a `.kgraph` Fact Sheet so agents cite exact spreadsheets and approval emails in one reasoning trace. |
| **Microsoft (OneDrive & Outlook)** | **Enterprise Supply Chain**, **Manufacturing BOMs** & **Procurement** | Ingest Excel bills of materials, warehouse capability manuals, and supplier compliance PDFs from OneDrive (`onedrive:folder:<id>`) with Outlook contract exceptions to flag single-source component risks and lead-time SLA slips before orders miss deadlines. |
| **Notion** | **24/7 Software Factories** & **E-Commerce Policy Ops** | Keep shipping/return eligibility tables, incident runbooks, and release checklists in Notion (`notion:<db-id>`) synced via NoteSync so both coding agents and catalog-compliance agents evaluate against the latest approved policies instead of stale prompts. |
| **Atlassian (Jira & Confluence)** | **24/7 Software Factories** & **Platform Engineering** | Connect Jira bug/feature boards (`jira:<site>\|PROJ`) and Confluence architecture decision records (`confluence:<site>/wiki\|ARCH`) so coding agents ground `draft` patches, `quorum_task` reviews, and incident root causes in real tickets and design specs. |
| **Reddit** | **Developer Tooling**, **AI / Hardware Research** & **Market Intelligence** | Attach targeted subreddits (`reddit:r/LocalLLaMA`, ecosystem forums) as read-only sources so research subagents cross-check upstream driver regressions, framework breaking changes, or user bug reports alongside internal notes. |
| **Slack, Discord & Email** *(shared bilaterally with Channels)* | **Cross-Team Ops**, **Finance Disputes** & **Software Factories** | Pull historical decisions from `#supply-chain`, `#ap-disputes`, or engineering threads to explain conflicts between spreadsheets and verbal overrides (e.g., why an over-cap invoice was approved) — then reuse those exact same encrypted credentials in `/#/channels` to answer live questions. |
| **Obsidian Vaults & NoteSync** | **Engineering Architecture**, **Operations Playbooks** & **Research** | Connect a team or personal vault (`obsidian:work`) so deterministic extraction converts `[[wikilinks]]`, typed YAML frontmatter, JSON Canvas system maps, Excalidraw diagrams, and Dataview tables straight into searchable graph entities and shared team memory. |
| **ERP Connectors (All 11 ERPs)** | **Large-SKU Catalogs**, **Logistics** & **AP/AR Invoice Reconciliation** | Connect `ODOO`, `SAP_NETWEAVER`, `NETSUITE`, `DYNAMICS365`, `ORACLE_FUSION`, `SALESFORCE`, `ACUMATICA`, etc. (`erp:<type>:<name>`) directly into Contextual Intelligence (`:8083`) to crawl live SKU masters, inventory snapshots, POs, and AP ledgers — reconciling messy aliases, fuzzy item/spend types, 3-way invoice matching, and stated-vs-computed totals with full reasoning traces. |

---

## Using your connected integrations everywhere

Once an integration shows **Connected** in `/#/integrations`:
- **Unified Sources (`/#/sources` & `kompile sources`):** Auto-detected integrations are immediately browsable and searchable across sessions (`kompile sources discover` / `kompile sources search "..."`).
- **Contextual Intelligence (`:8083` → `/#/fact-sheets`):** Pick any connected integration under **Sources → Connector**, click **Test**, and crawl directly into a portable `.kgraph` archive.
- **Chat & MCP agents:** Ask your agent in plain English (*"Check `/integrations status`, preview 3 items from our `work` Obsidian vault, and crawl the matching Q4 supplier specs into this project's `.kgraph`"*).

## Next steps

- **[Integrations Concept & Reference](../concepts/integrations.md)** — full `/integrations` command & `integrations` MCP tool reference
- **[Walkthrough: Connecting Channels](./channel-walkthroughs.md)** — connect Telegram, Slack, Discord, WhatsApp, and Email (reusing Slack/Discord/Email credentials automatically)
- **[Data Wrangling & High-Volume Catalogs](./data-wrangling-and-logistics.md)** — turn connected ERP, Drive, Slack, and Email data into typed `.kgraph` knowledge graphs with reasoning traces
