# Kompile App Interop Framework (Developer Guide)

> [!NOTE]
> **Library Development** — This page is part of Kompile's separate **Library Development** site (SDKs, embedding, extensions, and codebase internals). End users running the Kompile harness do not need anything on this page.


Kompile is built around a **harness-first, modular companion architecture**: the slim CLI harness runs chat and owns agent execution, and specialized applications — **Contextual Intelligence (`:8083`)**, **Coding Tools (`:8084`)**, **Crawl Manager (`:8082`)**, and **Model Staging (`:8090`)** — extend that core as isolated, independently installable web apps that discover, deep-link, invoke, and launch one another symmetrically.

This guide documents the **Kompile App Interop Framework** for developers: how the harness hosts chat, how companion apps plug into the shared `/api/interop` contract and MCP tool bridge, how Model Staging follows the same contract under its stricter security filter, and how to build a new companion application.

---

## 1. Architecture Overview: Harness Chat First, Companions Second

Every Kompile deployment starts with the slim CLI harness (`kompile`) and its thin Web Harness (`kompile-app-chat-harness` on `:8081`). Rather than piling every UI and heavy ML/JPA dependency into one monolith, specialized surfaces run as separate classpath-isolated processes and coordinate through one shared interop layer in `kompile-cli-common`:

```mermaid
flowchart TB
    CLI["kompile CLI Harness (kompile-cli-main)\n• Agent turns, provider auth, Enforcer, Judge, Subagents\n• Local memory, code index, drafts, peers, MCP stdio/HTTP\n• InstanceRegistry + CompanionModuleDetector + WebHarnessLauncher"]

    CLI -->|"kompile chat --web\n(thin UI transport)"| CHAT["Web Harness (:8081)\nkompile-app-chat-harness\n• kompile-app-web-chat-harness\n• kompile-app-web-interop"]

    subgraph CORE["Shared Interop Core (kompile-cli-common — zero Spring, zero ML)"]
        REG["AppInteropRegistry + KompileAppId\n• discoverTopology(self) -> InteropTopology\n• launch(appId, timeout) -> AppLaunchResult\n• buildConfigInteropFields / buildServiceEndpointsPayload"]
        MCP["HarnessMcpClient\n• Per-workspace pool of kompile mcp-stdio\n• Unwraps McpToolResultSerializer envelopes"]
    end

    CHAT <-->|"/api/interop/*"| REG

    subgraph APPS["Extended Companion Applications (Independent Processes)"]
        CI["Contextual Intelligence (:8083)\nkompile-app-contextual-intelligence\n• kompile-app-web-interop\n• HarnessMcpCrawlBridge -> HarnessMcpClient\n• Graph Explorer, Fact Sheets, OWL-RL, Traces"]
        CT["Coding Tools (:8084)\nkompile-app-coding-tools (zero-ML, zero-JPA)\n• kompile-app-web-interop\n• Diff Index, Drafts, Reviews, Code Index, Milestones"]
        CM["Crawl Manager (:8082)\nkompile-app-crawl-manager\n• Crawl pool, connectors, shared :8096 graph authority"]
        MS["Model Staging (:8090)\nkompile-model-staging (standalone)\n• StagingInteropController -> AppInteropRegistry\n• Guarded by StagingRequestSecurityFilter"]
    end

    CI <-->|"/api/interop/*"| REG
    CT <-->|"/api/interop/*"| REG
    CM <-->|"InstanceRegistry + service-endpoints.json"| REG
    MS <-->|"/api/interop/* (CSRF/Origin guarded)"| REG

    CI -->|"tool calls"| MCP
    MCP -->|"stdio JSON-RPC"| CLI
```

### How the harness runs chat

1. **The CLI owns state and execution.** All conversation ledgers, persistent memory (`.kompile/memory/`), provider sign-ins (`~/.kompile/`), guardrails (`The Enforcer`, `The Judge`), subagent containment, draft staging (`.kompile/drafts.git`), and MCP tools live in the `kompile` CLI harness.
2. **Web Chat is a slim companion host (`kompile-app-chat-harness`, `:8081`).** Launching `kompile chat --web` (or triggering a 1-click launch from another app via `WebHarnessLauncher`) boots `kompile-app-chat-harness`, which mounts `kompile-app-web-chat-harness` and `kompile-app-web-interop` with **zero ND4J, DL4J, Hibernate/JPA, or Anserini dependencies**.
3. **Live discovery without tight coupling.** On startup, the Web Harness (and every companion app) registers in `InstanceRegistry` and queries `AppInteropRegistry` / `CompanionModuleDetector` to expose running companions, install/launch hints, and cross-app API routes through `/api/interop/topology`, `/api/config`, and `/api/service-endpoints`.

---

## 2. Canonical Participating Surfaces (`KompileAppId`)

All participating web surfaces are registered in one zero-Spring enum:
`kompile-cli/kompile-cli-common/src/main/java/ai/kompile/cli/common/interop/KompileAppId.java`

| `KompileAppId` | `appId` | Default Port | Artifact (`bin/` / `lib/`) | Named `deepLinks` | Install / Launch Commands |
|---|---|---|---|---|---|
| `CHAT_HARNESS` | `chat-harness` | `:8081` *(or ephemeral via `--web-port 0`)* | `kompile` / `kompile-chat-harness.jar` | `home` (`/#/chat`), `chat`, `settings` (`/#/settings`), `sources` (`/#/sources`) | `kompile install chat-harness` / `kompile chat --web` |
| `CONTEXTUAL_INTELLIGENCE` | `contextual-intelligence` | `:8083` | `kompile-contextual-intelligence` / `kompile-contextual-intelligence.jar` | `home` (`/#/kgraph`), `kgraph`, `fact-sheets`, `ask`, `ontology` | `kompile install contextual-intelligence` / `kompile web --app contextual-intelligence` |
| `CODING_TOOLS` | `coding-tools` | `:8084` | `kompile-coding-tools` / `kompile-coding-tools.jar` | `home` (`/#/diffs`), `diffs`, `builds`, `milestones`, `scripts` | `kompile install coding-tools` / `kompile web --app coding-tools` |
| `CRAWL_MANAGER` | `crawl-manager` | `:8082` | `kompile-crawl-manager` / `kompile-crawl-manager.jar` | `home` (`/#/sources`), `sources` | `kompile install crawl-manager` / `kompile web --app crawl-manager` |
| `MODEL_STAGING` | `model-staging` | `:8090` | `kompile-model-staging` / `kompile-model-staging.jar` | `home` (`/dashboard`), `dashboard`, `catalog`, `download`, `staging`, `registry`, `connections`, `experiments`, `config` | `kompile install model-staging` / `kompile-model-staging` |

---

## 3. Backend Interop Layer (`kompile-cli-common` + `kompile-app-web-interop`)

### 3.1 `AppInteropRegistry` (zero-Spring discovery & lifecycle)

`ai.kompile.cli.common.interop.AppInteropRegistry` is the single source of truth shared across the CLI, `kompile-app-web-interop`, and `kompile-model-staging`:

- **`discoverTopology(KompileAppId self)`** returns an `InteropTopology`:
  ```json
  {
    "selfAppId": "chat-harness",
    "harnessMcpAvailable": true,
    "peers": [
      {
        "appId": "contextual-intelligence",
        "displayName": "Contextual Intelligence",
        "shortLabel": "Graphs",
        "icon": "hub",
        "installed": true,
        "running": true,
        "self": false,
        "launchable": false,
        "url": "http://localhost:8083",
        "source": "instance-registry",
        "deepLinks": {
          "home": "http://localhost:8083/#/kgraph",
          "fact-sheets": "http://localhost:8083/#/fact-sheets",
          "ask": "http://localhost:8083/#/ask",
          "ontology": "http://localhost:8083/#/ontology"
        },
        "installHint": "kompile install contextual-intelligence"
      }
    ],
    "routes": {
      "/api/graph": "http://localhost:8083",
      "/api/diff-index": "http://localhost:8084"
    }
  }
  ```
- **`launch(KompileAppId target, Duration timeout)`** idempotently starts an installed-but-stopped peer (guarded by per-target locks) and waits until its health probe succeeds, returning `AppLaunchResult(ok, started, appId, url, deepLinks, error)`.
- **Backward-compatible payload helpers:** `buildConfigInteropFields(topology)` and `buildServiceEndpointsPayload(topology)` keep legacy `/api/config` and `/api/service-endpoints` callers (such as `HarnessFrontendConfigController` and `HarnessServiceEndpointsController`) synchronized with `/api/interop/topology`.

### 3.2 `kompile-app-web-interop` (the unified `/api/interop` controller)

`kompile-app/kompile-app-parent/kompile-app-web-interop` is a slim, zero-ML, zero-JPA Spring Web module that mounts **`AppInteropController`** at `/api/interop`:

| Method & Path | Behavior |
|---|---|
| `GET /api/interop/topology` | Returns `InteropTopology` for the hosting app (`self` resolved from `kompile.interop.app-id` or `spring.application.name`). |
| `GET /api/interop/apps/{appId}/health` | Returns `AppPeerStatus` for a single peer (400 on unknown `appId`). |
| `POST /api/interop/apps/{appId}/launch` | Idempotently starts an installed peer and returns `200 OK` (`AppLaunchResult`) or `503 Service Unavailable` on failure. |

Any app inside `kompile-app-parent` joins the interop mesh simply by adding `<artifactId>kompile-app-web-interop</artifactId>` to its `pom.xml`, setting `kompile.interop.app-id` (or matching `spring.application.name`), and allowing `/api/interop` in its `*PersonaBoundaryTest` (already listed in `PersonaSurfaces`).

### 3.3 Calling back into the harness via `HarnessMcpClient`

Companion backends never need to import `kompile-cli-main` internals to run harness tools (crawling, memory, search, code index, drafts, etc.). Instead, they use **`HarnessMcpClient`** (`ai.kompile.cli.common.interop.mcp.HarnessMcpClient`):

- Spawns and pools long-lived `kompile mcp-stdio --work-dir <dir> --profile full` child processes per workspace directory.
- Auto-evicts dead child sessions and retries cleanly on restart.
- Unwraps Kompile's `McpToolResultSerializer` envelopes (`"title\n{json}"` and `structuredContent`) into `McpToolResponse(ok, JsonNode data, rawText, error)`.

For example, Contextual Intelligence wraps `HarnessMcpClient` in `HarnessMcpCrawlBridge` (`kompile-app-web-contextual-intelligence`) so its `:8083` web API can trigger folder-local crawls, source discovery, and graph operations using the exact same harness runtime that `kompile chat` uses.

---

## 4. Frontend Interop Layer (`kompile-ui-shared`)

All Angular SPAs built in `kompile-app-ui` (`chat-app`, `contextual-intelligence-app`, `coding-tools-app`, `crawl-app`) inherit cross-app interop automatically through `kompile-ui-shared`:

1. **`AppInteropService`** (`projects/kompile-ui-shared/src/lib/services/app-interop.service.ts`)
   - Fetches `GET /api/interop/topology` (gracefully synthesizing topology from `ConfigService.config$` against older backends).
   - Auto-refreshes when the browser tab regains focus (15s cooldown) so newly started or stopped companions appear without reloading.
   - Exposes `launchApp(appId)` and `openApp(appId, { deepLink, route, queryParams, autoLaunch })` for symmetric navigation across apps.
2. **`AppInteropBarComponent`** (`projects/kompile-ui-shared/src/lib/components/app-interop-bar/app-interop-bar.component.ts`)
   - Rendered automatically in the shared `AppShellComponent` header.
   - Shows a **Harness** pill (`/#/settings`) in every sub-app when Web Harness is live, plus 1-click **Start `<ShortLabel>`** pills for any installed-but-stopped peer (calling `POST /api/interop/apps/{appId}/launch` and opening the target in a new tab).
3. **`ServiceEndpointRouter`** (`projects/kompile-ui-shared/src/lib/services/service-endpoint-routing.ts`)
   - Runs as an `APP_INITIALIZER` before Angular boots, reading `/api/service-endpoints` and registering an `HTTP_INTERCEPTOR`.
   - Routes persona-owned API prefixes to their owning companion while keeping shared endpoints same-origin, using `CURRENT_SERVICE_PERSONA` (`'admin' | 'chat' | 'crawl' | 'contextual-intelligence' | 'coding-tools'`).
   - Rewrites loopback URLs (`localhost` / `127.0.0.1` / `::1`) via `reachableFromBrowser(...)` to match the browser's current hostname and protocol (so Tailscale, LAN IPs, and HTTPS reverse proxies reach sibling companion ports cleanly).

---

## 5. How Extended Applications Follow This Pattern

### 5.1 Contextual Intelligence (`:8083`)
- **Modules:** `kompile-app-contextual-intelligence` mounts `kompile-app-web-interop`, `web-shared`, `web-graph`, `web-reasoning`, and `web-contextual-intelligence` (plus `kompile-app-ui:contextual-intelligence` SPA).
- **Routed API prefixes** (aligned between `CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_ROUTE_PREFIXES` and `service-endpoint-routing.ts`):
  `/api/graph`, `/api/graph-rag`, `/api/graph-extraction`, `/api/graph-eval`, `/api/graph-health`, `/api/graph-maintenance`, `/api/graph-ontology`, `/api/graph-sim`, `/api/kb-config`, `/api/kb/verify`, `/api/kb/weights`, `/api/process/ontology`, `/api/explain`, `/api/grounding`, `/api/kb-grounding`, `/api/attribution`, `/api/entity-resolution`, `/api/events/observation`.
- **Harness interop:** Uses `HarnessMcpCrawlBridge` (`HarnessMcpClient`) to call harness MCP tools and auto-attaches to Crawl Manager's shared `:8096` graph-matrix authority when targeting the same canonical `dataDir` and `indexPath`.

### 5.2 Coding Tools (`:8084`)
- **Modules:** `kompile-app-coding-tools` (`CodingToolsApplication`) mounts `kompile-app-web-coding-tools` and `kompile-app-web-interop` with **zero ND4J, DL4J, Hibernate/JPA, or Anserini dependencies** — pairing with the `kompile-app-ui:coding-tools` SPA for a PR/diff browser, versioned JGit drafts, conversation diffs, build provenance, script runs, test milestones, and code-index browsing.
- **Workspace sharing:** Resolves the active repository directory from `WebChatContext.WORKING_DIRECTORY` (system property or env var) or `KompileHome.resolvedProjectDirectory()`, reading the exact same `.kompile/` diff index, drafts repo, and SQLite code index written by the CLI/Web Harness.
- **Routed API prefixes** (`CompanionModuleDetector.CODING_TOOLS_ROUTE_PREFIXES` & `service-endpoint-routing.ts`):
  `/api/diff-index`, `/api/drafts`, `/api/code-reviews`, `/api/coding/builds`, `/api/coding/milestones`, `/api/coding/conversations`, `/api/coding/code-index`, `/api/coding/scripts`, `/api/git`.
- **Boundary enforcement:** `CodingToolsPersonaBoundaryTest` verifies classpath isolation while permitting `/api/interop`.

### 5.3 Model Staging (`:8090`)
`kompile-model-staging` lives outside `kompile-app-parent` with its own standalone Angular frontend, yet implements the **exact same interop contract**:

- **Discovery & registration:** `StagingInstanceRegistration` registers the running `:8090` server in `InstanceRegistry`; `ServiceEndpointsConfigController` reads/writes the shared `service-endpoints.json` (`stagingUrl`, `servingUrl`); `AppInteropRegistry` discovers Model Staging via `KOMPILE_MODEL_STAGING_URL` / `-Dkompile.model-staging.url`, `InstanceRegistry`, or live `:8090` probe.
- **Unified `/api/interop` controller with stricter security:** `StagingInteropController` (`ai.kompile.staging.web.StagingInteropController`) exposes the identical `GET /api/interop/topology`, `GET /api/interop/apps/{appId}/health`, and `POST /api/interop/apps/{appId}/launch` contract delegating directly to `AppInteropRegistry` with `KompileAppId.MODEL_STAGING`.
  - Unlike `AppInteropController`, `StagingInteropController` **deliberately omits `@CrossOrigin("*")`** so `StagingRequestSecurityFilter` stays the single authoritative loopback/Host/Origin/CSRF and LAN-pairing boundary.
- **Standalone Angular interop client:** `kompile-model-staging/src/main/frontend/src/app/services/app-interop.service.ts` and `app-interop-bar.component.ts` implement the exact same `InteropTopology` / `AppLaunchResult` interface through Angular `HttpClient`, so `StagingSecurityInterceptor` automatically attaches `X-Kompile-Staging-Request: 1` (and `X-Kompile-Staging-Token` in LAN mode) on `POST /api/interop/apps/{appId}/launch`.

---

## 6. Developer Checklist: Adding a New Companion App

To build a new companion application that plugs cleanly into the Kompile harness and all peer apps:

1. **Declare the surface in `KompileAppId`** (`kompile-cli-common`): add enum entry with canonical `id`, default port, artifact names, `deepLinks`, `installCommand`, and `launchCommand`.
2. **Add detection & route prefixes** in `CompanionModuleDetector` + `AppInteropRegistry` (and `WebHarnessLauncher` if launched on demand via `kompile web --app <id>`).
3. **Create a slim web + app module pair** (follow `kompile-app-web-coding-tools` + `kompile-app-coding-tools` for zero-ML apps, or `kompile-app-web-contextual-intelligence` + `kompile-app-contextual-intelligence` for graph/ML apps):
   - Add `<artifactId>kompile-app-web-interop</artifactId>` (or delegate to `AppInteropRegistry` directly if you enforce a custom security filter like `StagingInteropController`).
   - Set `spring.application.name` / `kompile.interop.app-id` to match `KompileAppId`.
   - Resolve the active workspace via `WebChatContext.WORKING_DIRECTORY` / `KompileHome.resolvedProjectDirectory()`.
4. **Call harness tools through `HarnessMcpClient`** whenever your backend needs CLI harness capabilities instead of depending on `kompile-cli-main`.
5. **Wire the Angular SPA**:
   - Provide `CURRENT_SERVICE_PERSONA` and register your API prefixes in `service-endpoint-routing.ts`.
   - Wrap the app in `AppShellComponent` (which mounts `AppInteropBarComponent` automatically) or inject `AppInteropService` directly.
6. **Enforce classpath isolation**: add a `*PersonaBoundaryTest` (and register `/api/interop` in its allowlist) so unrelated admin or peer controllers can never leak onto your companion's classpath. See **[App Persona Boundary](./app-persona-boundary.md)**.
7. **Wire CLI install & launch**: register the artifact in `ComponentRegistry` / `InstallMain` and add the `--app <id>` route in `WebCommand`.

---

## Related Documentation

- **[App Persona Boundary](./app-persona-boundary.md)** — Classpath isolation matrix and `*PersonaBoundaryTest` contracts across personas
- **[Modular Companion Apps Quickstart](../getting-started/companion-modules.md)** — End-user guide for installing and running companions alongside `cli-harness`
- **[Web Harness Deep Dive](../concepts/web-harness.md)** — How the browser UI streams from the CLI harness
- **[Model Staging Guide](/model-staging/)** — Model Staging (`:8090`) lifecycle, serving, and security boundary
- **[Underneath the Hood: How the Engine Works](/under-the-hood/)** — Local runtime, DSP compilation, MCP server architecture, and distributed crawl infrastructure
