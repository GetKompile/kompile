# Building & Managing Kompile Extensions (Default Extensions & Custom Packages)

Kompile organizes both its **built-in capability families** and **your own custom commands and MCP tools** through a single validated extension catalog. Whether you want to inspect what ships by default, build a language-agnostic **Process Extension Package** that runs inside the native `kompile` binary, or compile an in-process **Java Plugin SPI** module into a custom distribution, this walkthrough takes you step by step.

::: tip Reference Docs
For a concise reference table of all extension mechanisms (including declarative JSON tools, custom MCP servers, skills, roles, and hooks), see **[Extensions & Plugins](../cli/extensions.md)** and **[CLI Extension Composition](../architecture/cli-extensions.md)**.
:::

---

## 1. Exploring the Default (Built-In) Extensions

Every Kompile CLI binary ships with **six default composed extensions** registered via `META-INF/services/ai.kompile.cli.plugin.api.CliExtension`. You can inspect them at any time without launching models or connecting to a server:

```bash
# Human-readable list of all composed extensions (built-in + installed process packages)
kompile extension

# Full machine-readable catalog (schemaVersion: kompile-cli-extensions/v1)
kompile extension --json

# Inspect a single extension by ID
kompile extension builtin.code
kompile extension inspect builtin.graph --json
```

Inside an interactive `kompile chat` session, use **`/extension`** (aliases: `/extensions`, `/plugin`, `/plugins`).

### The Six Default Built-In Extensions

| Extension ID | Provided Capabilities | Owned Tools | Runtime Requirement |
| --- | --- | --- | --- |
| **`builtin.code`** | `code.index` | `code_search`, `code_graph`, `local_code_index` | **Works locally in slim `cli-harness`** (structural indexing & symbol graph; only explicit `code_graph learn` requires `graph.learning`) |
| **`builtin.knowledge`** | `knowledge.local` | `knowledge_search`, `knowledge_status`, `rag_search`, `graph_search` | Requires **`kompile install local-runtime`** (or `kompile sync <peer> --artifacts local-runtime`) or a connected server (`--url`) |
| **`builtin.graph`** | `graph.local`, `graph.learning` | `knowledge_graph`, `ask_graph_query`, `ask_graph_verify`, `ask_graph_assert`, `ask_graph_retract`, `ask_graph_mebn`, `ask_graph_explain`, `ask_graph_explain_fused`, `ask_graph_synthesize`, `ask_graph_subscribe`, `ask_graph_claim`, `graph_reason`, `graph_reasoning_query`, `graph_import`, `graph_export`, `graph_aggregate`, `graph_forecast`, `graph_centrality`, `graph_bayes`, `graph_embeddings`, `graph_simulate`, `process_mining` | Requires **`local-runtime`** or a connected Kompile server (`--url`) |
| **`builtin.crawl`** | `crawl.local` | `crawl_source`, `crawl_documents`, `crawl_discover`, `crawl_control`, `crawl_result` | Requires **`local-runtime`** or a connected Kompile server (`--url`) |
| **`builtin.model`** | `model.runtime` | `model_runtime`, `subprocess_watchdog`, `vlm_model_definition` *(chat surface only)* | Requires **`kompile install local-runtime`**, **`kompile install model-serving`**, or a connected server (`--url`) |
| **`builtin.pipeline`** | `pipeline.local` | `pipeline` *(also requires `model.runtime`)* | Requires **`local-runtime`** or a connected Kompile server (`--url`) |

::: info Composition vs. Runtime Readiness
`kompile extension --json` sets `"runtimeReadinessChecked": false`. Listing extensions checks **declared ownership and capability metadata only** — it never constructs tools, starts subprocesses, or downloads models. In a slim `cli-harness` install without `local-runtime`, `builtin.code` works immediately while invoking a tool from the other five families returns an actionable install or `--url` connection hint.
:::

### Example Inspection Output

```bash
kompile extension builtin.code
```

```text
Composed CLI extensions (capabilities are not model/runtime readiness):
builtin.code 1 (API 1)
  provides: code.index
  tools: code_search, code_graph, local_code_index
```

---

## 2. Choosing How to Build Your Own Extension

Kompile supports two formal extension APIs (both appear in `kompile extension`) plus lighter-weight workspace options:

| Approach | Language / Runtime | Adds CLI Subcommands? | Adds MCP / Chat Tools? | Works in GraalVM Native `kompile`? | Best For |
| --- | --- | --- | --- | --- | --- |
| **Process Extension Package** (`extension.json`) | Any language (Python, Go, Rust, Node, shell, or runnable `.jar`) | **Yes** (`kompile <cmd>`) | **Yes** (`mcp__extension_<id>__<tool>`) | **Yes — install at runtime, no rebuild** | Distributing new commands + tools to any developer or team |
| **Compiled Java Plugin SPI** (`kompile-cli-plugin-api` + `kompile-cli-tool-api`) | Java (`ServiceLoader`) | **Yes** (Picocli subcommands) | **Yes** (`ExtensionTool` / `CliToolProvider`) | **Yes — compiled at build time** | First-party or enterprise in-process commands/tools in custom builds |
| **Declarative JSON Tool** (`.kompile/tools/*.json`) | Bash or HTTP JSON spec | No | Yes (`custom_<name>`) | Yes | 10-line shell or HTTP wrappers without writing a process or JAR |
| **Custom MCP Server** (`kompile mcp add`) | Any external MCP server | No | Yes (`mcp__<server>__<tool>`) | Yes | Connecting existing third-party or remote MCP servers |
| **Kompile Spin** (`kompile spin`) | Bundle of prompts, skills, tools, hooks, models | Own launcher (`~/.<id>/bin/<id>`) | Bundles MCP + JSON tools | Yes | Packaging a complete installable persona ([Spin Walkthrough](./spin-walkthrough.md)) |

---

## 3. Walkthrough A — Create a Process Extension Package (Any Language)

A **Process Extension Package** is the fastest way to add **both a new top-level `kompile <subcommand>` command and MCP tools** without rebuilding Kompile or touching Java.

In this walkthrough you will build **`changelog-helper`**, which adds:
1. A new CLI subcommand: `kompile changelog --count 5`
2. A new MCP/chat tool: `mcp__extension_changelog-helper__recent_commits`

### Step 1: Create the Package Layout

```bash
mkdir -p changelog-helper/bin
```

```text
changelog-helper/
├── extension.json         # Strict manifest (max 1 MiB)
└── bin/
    └── changelog-helper   # Executable script/binary (or runnable .jar)
```

### Step 2: Write `extension.json`

Create `changelog-helper/extension.json`:

```json
{
  "schemaVersion": 1,
  "apiVersion": 1,
  "id": "changelog-helper",
  "version": "1.0.0",
  "provides": ["git.changelog"],
  "timeoutSeconds": 30,
  "commands": {
    "changelog": {
      "kind": "executable",
      "path": "bin/changelog-helper",
      "args": ["--cli"]
    }
  },
  "mcp": {
    "kind": "executable",
    "path": "bin/changelog-helper",
    "args": ["--mcp"]
  },
  "tools": [
    {
      "name": "recent_commits",
      "description": "Return recent Git commits in the current working directory",
      "inputSchema": {
        "type": "object",
        "properties": {
          "count": {
            "type": "integer",
            "description": "Number of commits to return (1-50)"
          }
        },
        "required": ["count"]
      }
    }
  ]
}
```

#### Manifest Validation Rules (`ProcessExtensionManifest`)

- `schemaVersion` and `apiVersion` must both be `1`.
- `id` must match `[a-z][a-z0-9-]{0,62}`; `version` must match `[A-Za-z0-9][A-Za-z0-9._-]{0,63}`.
- You must declare at least one entry in `commands` or `tools`.
- `mcp` and a non-empty `tools` array **must be declared together** (you cannot declare `mcp` without `tools` or `tools` without `mcp`).
- `timeoutSeconds` must be between `1` and `600` (default: `60`).
- `kind` is either `"executable"` (runs directly with no JVM) or `"jar"` (runs via Kompile's Java runtime locator with `java -jar <path> <args...>`).
- Command names in `commands` cannot collide with built-in Kompile commands (`chat`, `extension`, `spin`, `mcp`, etc.) or commands already owned by another installed extension.
- Optional fields on the manifest (`provides`, `requires`) and on each tool (`requires`, `actionRequirements`, `conditionalCapabilities`) participate in Kompile's `CliExtensionCatalog` capability checks.

### Step 3: Implement the Executable (`bin/changelog-helper`)

When Kompile invokes your package:
- **CLI mode (`kompile changelog ...`):** Kompile runs `bin/changelog-helper --cli <user-args...>` directly (no shell interpolation), inheriting stdin/stdout/stderr in the user's current working directory. If the process exceeds `timeoutSeconds`, Kompile terminates the entire process tree and returns exit code `124` (`130` if interrupted).
- **MCP mode (`mcp__extension_changelog-helper__recent_commits`):** Each authorized tool call spawns a disposable stdio child running `bin/changelog-helper --mcp`, sends `initialize`, calls `tools/list`, **strictly verifies** that every declared tool is present with an **exact matching `inputSchema`**, and then sends `tools/call`.
- **Environment variables injected into every launch:**
  - `KOMPILE_EXTENSION_ID` (`changelog-helper`)
  - `KOMPILE_EXTENSION_VERSION` (`1.0.0`)
  - `KOMPILE_EXTENSION_ROOT` (immutable path under `~/.kompile/extensions/packages/changelog-helper/1.0.0`)

Create `changelog-helper/bin/changelog-helper`:

```python
#!/usr/bin/env python3
"""Dual-mode Kompile process extension: CLI subcommand (--cli) + stdio MCP (--mcp)."""
import json
import os
import subprocess
import sys

# Must match extension.json inputSchema verbatim (ProcessExtensionMcpBridge verifies equality).
TOOL_SPEC = {
    "name": "recent_commits",
    "description": "Return recent Git commits in the current working directory",
    "inputSchema": {
        "type": "object",
        "properties": {
            "count": {
                "type": "integer",
                "description": "Number of commits to return (1-50)",
            }
        },
        "required": ["count"],
    },
}


def git_commits(count: int) -> str:
    bounded = max(1, min(int(count), 50))
    proc = subprocess.run(
        ["git", "log", f"-n{bounded}", "--pretty=format:%h %cs %s"],
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(proc.stderr.strip() or "git log failed")
    return proc.stdout.strip() or "(no commits)"


def run_cli(args: list[str]) -> int:
    count = 10
    if "--count" in args:
        idx = args.index("--count")
        if idx + 1 < len(args):
            count = int(args[idx + 1])
    ext_ver = os.environ.get("KOMPILE_EXTENSION_VERSION", "dev")
    try:
        print(f"# Recent commits (changelog-helper {ext_ver})")
        print(git_commits(count))
        return 0
    except Exception as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1


def reply(req_id, result=None, error=None) -> None:
    msg = {"jsonrpc": "2.0", "id": req_id}
    if error is not None:
        msg["error"] = error
    else:
        msg["result"] = result
    sys.stdout.write(json.dumps(msg) + "\n")
    sys.stdout.flush()


def run_mcp() -> int:
    for raw in sys.stdin:
        raw = raw.strip()
        if not raw:
            continue
        req = json.loads(raw)
        method = req.get("method")
        req_id = req.get("id")

        if method == "initialize":
            reply(req_id, {
                "protocolVersion": "2024-11-05",
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "changelog-helper", "version": "1.0.0"},
            })
        elif method == "notifications/initialized":
            continue
        elif method == "tools/list":
            reply(req_id, {"tools": [TOOL_SPEC]})
        elif method == "tools/call":
            args = req.get("params", {}).get("arguments", {})
            try:
                text = git_commits(args.get("count", 10))
                reply(req_id, {"content": [{"type": "text", "text": text}]})
            except Exception as exc:
                reply(req_id, {
                    "isError": True,
                    "content": [{"type": "text", "text": str(exc)}],
                })
        elif req_id is not None:
            reply(req_id, error={"code": -32601, "message": f"Unknown method: {method}"})
    return 0


if __name__ == "__main__":
    mode = sys.argv[1] if len(sys.argv) > 1 else "--cli"
    if mode == "--mcp":
        sys.exit(run_mcp())
    sys.exit(run_cli(sys.argv[2:]))
```

Make it executable:

```bash
chmod +x changelog-helper/bin/changelog-helper
```

::: tip Using a Runnable JAR Instead of a Script/Binary
If you prefer shipping a Java fat JAR, set `"kind": "jar"` and `"path": "lib/my-extension.jar"`. Kompile locates Java automatically via `JavaRuntimeLocator` and runs `<java> -jar <root>/lib/my-extension.jar <args...>`.
:::

### Step 4: Install, Inspect & Test Your Extension

```bash
# Install from the local directory (no code runs during installation)
kompile extension install ./changelog-helper

# Verify it is now part of the composed extension catalog
kompile extension
kompile extension inspect changelog-helper --json
```

Look for `"composition": "compiled-and-installed-process"` in `--json` output, with `commands: ["changelog"]` and `tools: ["mcp__extension_changelog-helper__recent_commits"]`.

Now test both surfaces in a new session:

```bash
# 1. Test the new top-level CLI subcommand
kompile changelog --count 5

# 2. Test the MCP tool in chat (permission key: mcp.extension-changelog-helper)
kompile chat -p "Use mcp__extension_changelog-helper__recent_commits with count 5 and summarize the latest work."
```

### Step 5: Package, Hash, Distribute & Upgrade

To share your extension with teammates or host it in a Kompile artifact source (`blob-store`/S3, GitHub Releases, or a shared directory), zip the contents with `extension.json` at the archive root:

```bash
(cd changelog-helper && zip -r ../changelog-helper-1.0.0.zip .)
sha256sum changelog-helper-1.0.0.zip
```

Teammates can install with integrity verification, upgrade atomically, or pull from a configured source:

```bash
# Install from a verified .zip archive or HTTPS URL
kompile extension install ./changelog-helper-1.0.0.zip --sha256 <64-hex-chars>
kompile extension install https://releases.example.com/changelog-helper-1.0.0.zip --sha256 <64-hex-chars>

# Or install from a configured Kompile source
kompile extension install --from-source team-artifacts changelog-helper

# Upgrade to a new immutable version (bump "version" in extension.json first)
kompile extension install ./changelog-helper-1.1.0.zip --sha256 <64-hex-chars> --replace

# Deactivate cleanly (retains immutable payloads for any already-running sessions)
kompile extension remove changelog-helper
```

Inside `kompile chat`, you can run the same management commands with `/extension`, `/extension install ...`, `/extension inspect <id>`, and `/extension remove <id>`.

#### Security & Recovery Guarantees

- **Zero code execution on install:** Payloads are validated and copied into immutable `~/.kompile/extensions/packages/<id>/<version>/` directories, then activated atomically via `installed.json`. Kompile never auto-discovers extensions from the current working directory.
- **Strict archive limits:** `.zip` installs reject symlinks, absolute paths, `..` traversal, > 4,096 entries, and > 512 MiB uncompressed payloads.
- **Permission & enforcer integration:** Every exported MCP tool is annotated `WRITE`, gated by permission key `mcp.extension-<id>`, evaluated by the shell-mandate policy, and blocked from recursively launching another process extension inside a custom MCP child.
- **Always-recoverable removal:** `kompile extension remove <id>` boots compiled commands only — even if a broken extension prevents normal startup, you can always deactivate it cleanly.

---

## 4. Walkthrough B — Create a Compiled Java Plugin SPI Extension

When you are building a custom Kompile distribution or native image and want **in-process Java commands and tools** without spawning subprocesses, implement Kompile's lightweight SPI modules. Neither module pulls in `kompile-cli-main`, graph engines, or JNI:

- **`kompile-cli-plugin-api`** (JDK + Picocli): `CliExtension`, `CliExtensionDescriptor`, `CliToolDescriptor`, `CliExtensionCatalog`
- **`kompile-cli-tool-api`** (`plugin-api` + Jackson): `CliToolProvider` (extends `CliExtension`), `ExtensionTool<ToolInvocationContext>`, `ProvidedTool`, `ToolProviderContext`, `ToolInvocationContext`

### Step 1: Add the SPI Dependencies

Add `kompile-cli-plugin-api` and `kompile-cli-tool-api` to your extension module's `pom.xml`:

```xml
<dependencies>
  <dependency>
    <groupId>ai.kompile</groupId>
    <artifactId>kompile-cli-plugin-api</artifactId>
    <version>${kompile.version}</version>
  </dependency>
  <dependency>
    <groupId>ai.kompile</groupId>
    <artifactId>kompile-cli-tool-api</artifactId>
    <version>${kompile.version}</version>
  </dependency>
</dependencies>
```

### Step 2: Implement `CliToolProvider`

Provide a public class with a no-argument constructor for `ServiceLoader` (and GraalVM build-time discovery):

```java
package com.example.kompile.ext;

import ai.kompile.cli.main.chat.tools.ToolExecutionException;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.plugin.api.CliExtensionDescriptor;
import ai.kompile.cli.plugin.api.CliToolDescriptor;
import ai.kompile.cli.plugin.api.tools.CliToolProvider;
import ai.kompile.cli.plugin.api.tools.ExtensionTool;
import ai.kompile.cli.plugin.api.tools.ProvidedTool;
import ai.kompile.cli.plugin.api.tools.ToolInvocationContext;
import ai.kompile.cli.plugin.api.tools.ToolProviderContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine;

import java.util.List;
import java.util.Map;
import java.util.Set;

public final class ReleaseNotesExtension implements CliToolProvider {

    private static final CliExtensionDescriptor DESCRIPTOR = new CliExtensionDescriptor(
            "example.release-notes",
            "1.0.0",
            CliExtensionDescriptor.API_VERSION,
            Set.of("release.notes"),           // capabilities provided
            Set.of(),                          // capabilities required
            List.of(new CliToolDescriptor("release_notes_draft", Set.of(), Map.of())),
            Set.of("release-notes")            // declared Picocli subcommands
    );

    @Override
    public CliExtensionDescriptor descriptor() {
        // Must stay lightweight: never construct tools, open files, or call services here.
        return DESCRIPTOR;
    }

    @Override
    public void registerCommands(CommandLine root) {
        root.addSubcommand("release-notes", (Runnable) () ->
                System.out.println("Release Notes Extension 1.0.0"));
    }

    @Override
    public List<ProvidedTool> createTools(ToolProviderContext context) {
        ObjectNode schema = context.objectMapper().createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("version").put("type", "string")
                .put("description", "Target release tag, e.g. v1.2.0");
        schema.putArray("required").add("version");

        ExtensionTool<ToolInvocationContext> tool = new ExtensionTool<>() {
            @Override public String id() { return "release_notes_draft"; }
            @Override public String description() { return "Generate a release-notes template file"; }
            @Override public JsonNode parameterSchema() { return schema; }
            @Override public String permissionKey() { return "write"; }

            @Override
            public ToolResult execute(JsonNode params, ToolInvocationContext invocation)
                    throws ToolExecutionException {
                invocation.checkPermission(permissionKey(), description());
                String version = params.path("version").asText("unreleased");
                var target = invocation.resolvePath("RELEASE-" + version + ".md");
                return ToolResult.success(
                        invocation.getSessionId(),
                        "Prepared release-notes path for " + version,
                        Map.of("path", target.toString()));
            }
        };
        return List.of(new ProvidedTool(tool, false));
    }
}
```

### Step 3: Register via `ServiceLoader`

Create `src/main/resources/META-INF/services/ai.kompile.cli.plugin.api.CliExtension`:

```text
com.example.kompile.ext.ReleaseNotesExtension
```

### Step 4: Compose & Verify

Include your extension JAR on the build classpath of your custom CLI or native image. At startup, `CliExtensionCatalog` validates your descriptor (checking API version, duplicate IDs, required capabilities, and unique tool/command ownership) **before** `createTools(...)` is ever called. Run `kompile extension example.release-notes --json` to confirm it is composed alongside the six built-in extensions.

---

## 5. Quick Alternatives When You Don't Need a Full Extension

If you only need a single tool or persona behavior rather than a reusable CLI subcommand + tool package:

- **One-off shell or HTTP tool:** Drop a `.json` file into `.kompile/tools/` (project) or `~/.kompile/tools/` (user) and enable it with `activate_tools(["custom"])`. See **[Declarative Custom Tools](../cli/extensions.md#4-declarative-custom-tools-kompile-tools-kompile-tools)**.
- **Existing MCP server:** Connect any stdio, HTTP, or SSE server with `kompile mcp add`. See **[Custom MCP Servers](../mcp/custom-servers.md)**.
- **Repeatable workflow or persona:** Add Markdown skills (`.kompile/skills/`), roles (`.kompile/roles/`), or deterministic pre/post tool hooks (`.kompile/hooks.json`).
- **Complete installable persona:** Bundle prompts, tools, hooks, and optional local models into a signed `.kspin` with **[Building a Kompile Spin](./spin-walkthrough.md)**.

---

## 6. Troubleshooting

| Error / Symptom | Cause | Fix |
| --- | --- | --- |
| `Extension MCP input schema mismatch: <tool>` | Subprocess `tools/list` returned a different `inputSchema` than `extension.json` | Ensure the JSON schema in `tools/list` matches `extension.json` verbatim |
| `Declared extension MCP tool is missing: <tool>` | Subprocess omitted a tool listed in `extension.json` | Return every declared tool from `tools/list` |
| `mcp and nonempty tools must be declared together` | Manifest defined `mcp` with empty `tools`, or `tools` without `mcp` | Declare both `mcp` and at least one tool, or omit both for a CLI-only extension |
| `Launch file is not executable` | `"kind": "executable"` script lacks execute permissions | Run `chmod +x bin/<script>` before installing or zipping |
| `Extension command conflicts with host command` | A key in `commands` matches a built-in Kompile command | Rename the subcommand in `extension.json` |
| `Extension command exceeded N seconds` (exit `124`) | Subprocess ran longer than `timeoutSeconds` | Raise `timeoutSeconds` (up to `600`) or speed up the command |
| Broken extension interferes with normal commands | Faulty installed package | Run `kompile extension remove <id>` (always runs compiled commands only) |

---

## Next Steps

- **[Extensions & Plugins Reference](../cli/extensions.md)** — Summary of every extension mechanism, scope precedence, and management command.
- **[Building a Kompile Spin](./spin-walkthrough.md)** — Package prompts, bundled MCP servers, declarative JSON tools, hooks, and runtime overlays into a signed `.kspin` distribution.
- **[CLI Extension Composition Architecture](../architecture/cli-extensions.md)** — Deep dive into `CliExtensionCatalog`, capability boundaries, and native-image verification.
- **[Custom MCP Servers](../mcp/custom-servers.md)** — Connecting external stdio, HTTP, and SSE MCP servers.
