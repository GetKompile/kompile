# Kompile Harness SDK (Multi-Language)

Script the Kompile Harness from **Java/Kotlin, TypeScript/JavaScript, Python, Go, and Rust** with a unified Mastra-style API backed by one lightweight pure-JDK runtime protocol (`/v1/**`) served alongside MCP on `kompile serve --port`.

## Architecture

- **Canonical Contract**: [sdks/protocol/openapi.yaml](../../sdks/protocol/openapi.yaml) (OpenAPI 3.1 + SSE events).
- **Zero-Spring-Boot Runtime**: `kompile serve --port 8787 --work-dir <repo>` mounts `/v1/**` directly on `McpHttpServer` with the same loopback Origin checks, Bearer token auth (`--token-env`), and native-image compatibility.
- **Host-Language Callback Tools & Hooks**: Define tools and `PreToolUse`/`PostToolUse` hooks natively in your scripting language. Kompile still enforces deterministic guardrails, permissions, budgets, and audit trails before dispatching `host_tool_call` / `hook_call` callbacks over SSE.
- **Structured Outputs**: Pass any JSON Schema (`outputSchema`) — Kompile validates the model response (including fenced JSON blocks) and performs automatic repair retries if needed.
- **Dual-Mode Durable Workflows**:
  1. **Hybrid Client-Driven Workflows**: Write native-language DAGs (`.then()`, `.parallel()`, `.branch()`, `.dowhile()`) with durable `suspend()` / `resume()` checkpoints persisted under `.kompile/workflow-runs/`.
  2. **Declarative Server-Side Workflows**: Register JSON DAGs (`agent`, `tool`, `parallel`, `branch`, `foreach`, `transform`, `suspend`) that run and pause/resume directly on the harness server.
- **Memory, `.kgraph` & Evals**: First-class facades over persistent memory recall/save, `.kgraph` verification/query/explain, RAG search, guardrails, and deterministic/LLM-judge eval scorers.

## Start the Harness Server

```bash
kompile serve --port 8787 --work-dir /path/to/repo --token-env KOMPILE_MCP_TOKEN
```

Endpoints exposed:
- Streamable HTTP MCP: `http://127.0.0.1:8787/mcp`
- Legacy SSE MCP: `http://127.0.0.1:8787/sse`
- Harness SDK API: `http://127.0.0.1:8787/v1/**`

## Packages in this Monorepo

| Language | Path | Transport | Runtime Deps |
| --- | --- | --- | --- |
| **Java / Kotlin** | `kompile-cli/kompile-harness-sdk` | Remote HTTP+SSE **and** zero-network in-process | `jackson-databind` |
| **TypeScript / JS** | `sdks/typescript` (`@kompile/sdk`) | HTTP+SSE (`fetch`) | None (Node 18+) |
| **Python** | `sdks/python` (`kompile-sdk`) | HTTP+SSE (`http.client`) | None (Python 3.10+) |
| **Go** | `sdks/go` | HTTP+SSE (`net/http`) | None (Go 1.22+) |
| **Rust** | `sdks/rust` (`kompile-sdk`) | HTTP+SSE (`std::net::TcpStream`) | `serde`, `serde_json` |

## Quick Examples

### TypeScript (`@kompile/sdk`)

```ts
import { Kompile, createTool, createWorkflow } from "@kompile/sdk";

const kompile = new Kompile({ baseUrl: "http://127.0.0.1:8787" });

const lookupTicket = createTool({
  id: "lookup_ticket",
  description: "Fetch ticket details",
  inputSchema: { type: "object", properties: { id: { type: "string" } }, required: ["id"] },
  execute: async ({ id }: { id: string }) => ({ id, status: "OPEN" }),
});

const reviewer = await kompile.agent({
  name: "pr-reviewer",
  instructions: "Audit changes for regressions and race conditions.",
  tools: ["read", "grep", "lsp", lookupTicket],
  guardrails: { mode: "strict", maxCostUsd: 0.50 },
});

const result = await reviewer.generate("Audit the OAuth refresh flow", {
  outputSchema: {
    type: "object",
    required: ["risk", "findings"],
    properties: {
      risk: { type: "string", enum: ["low", "medium", "high"] },
      findings: { type: "array", items: { type: "string" } },
    },
  },
});

const workflow = createWorkflow<{ repo: string }>({ id: "pr-audit" })
  .then("review", async ({ input }) => reviewer.generate(`Audit ${input.repo}`))
  .then("approval", async ({ prev, resumeData, suspend }) => {
    if (!resumeData) suspend({ reason: "Human approval required", prev });
    return { approvedBy: (resumeData as any).by, review: prev };
  })
  .commit();

const paused = await kompile.workflows.runHybrid(workflow, { repo: "kompile" });
const completed = await kompile.workflows.resumeHybrid(workflow, paused.runId, { by: "alice" });
```

### Python (`kompile-sdk`)

```python
from kompile_sdk import Kompile, Workflow, tool

kompile = Kompile("http://127.0.0.1:8787")

@tool
def lookup_ticket(ticket_id: str) -> dict:
    """Fetch ticket details."""
    return {"id": ticket_id, "status": "OPEN"}

reviewer = kompile.agent(
    "pr-reviewer",
    instructions="Audit changes for regressions.",
    tools=["read", "grep", "lsp", lookup_ticket],
    guardrails={"mode": "strict"},
)

res = reviewer.generate("Audit the auth module")
verdict = kompile.graph.verify("dependsOn(AuthService, TokenStore)")
```

### Java (`ai.kompile:kompile-harness-sdk`)

```java
// Works both remotely (KompileHarness.connect) and in-process (KompileHarness.inProcess)
try (KompileHarness harness = KompileHarness.connect("http://127.0.0.1:8787")) {
    var agent = harness.agent("pr-reviewer")
            .instructions("Audit changes.")
            .tools("read", "grep", "lsp")
            .register();
    JsonNode res = agent.generate("Audit OAuth refresh");
}
```

### Go (`github.com/GetKompile/kompile/sdks/go`)

```go
client := kompile.New(kompile.Config{BaseURL: "http://127.0.0.1:8787"})
agent, _ := client.RegisterAgent(ctx, kompile.AgentConfig{
    Name:         "pr-reviewer",
    Instructions: "Audit changes.",
    Tools:        []string{"read", "grep", "lsp"},
})
res, _ := agent.Generate(ctx, "Audit OAuth refresh", nil)
```

### Rust (`kompile-sdk`)

```rust
let kompile = kompile_sdk::Kompile::new("http://127.0.0.1:8787", None);
let agent = kompile.agent("pr-reviewer")
    .instructions("Audit changes.")
    .tools(["read", "grep", "lsp"])
    .register()?;
let res = agent.generate("Audit OAuth refresh", None)?;
```
