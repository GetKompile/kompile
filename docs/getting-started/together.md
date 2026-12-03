# Quickstart for Together AI Users

Together AI hosts a broad catalog of open-weight coding and reasoning models (Llama, Qwen, DeepSeek, Kimi, Mistral, and custom fine-tunes) over the OpenAI Chat Completions protocol (`https://api.together.xyz/v1`). Kompile supports Together AI natively (`together` provider) with live model discovery and Kompile's full opinionated harness.

## 1. Authenticate (important: managed store only)

> [!IMPORTANT]
> Together AI keys in Kompile are **managed credentials only** — there is intentionally **no** ambient `TOGETHER_API_KEY` environment-variable fallback (`TogetherChatProvider`). Always register your key once with `kompile auth login together`.

```bash
# Option A: Interactive masked prompt (recommended)
kompile auth login together

# Option B: Pipe from stdin (CI / scripts)
printf '%s\n' "$TOGETHER_API_KEY" | kompile auth login together --stdin

# Option C: Store a reference to an environment variable you manage yourself
export TOGETHER_API_KEY="tgp_v1_..."
kompile auth login together --from-env TOGETHER_API_KEY
```

Store separate personal/org keys with `--name`:

```bash
kompile auth login together --name org --no-switch
kompile auth list
```

---

## 2. Discover models & start chatting

Kompile fetches live models from `https://api.together.xyz/v1/models` and caches the last-known-good catalog in `~/.kompile/cache/model-catalogs.json`.

```bash
cd /path/to/your/repo

# Interactive setup wizard — selects Together AI and lets you search the live catalog
kompile chat --setup
```

Or launch directly with any Together `org/model` identifier:

```bash
kompile chat --provider together --model deepseek-ai/DeepSeek-V3

# Pin a named credential to one session without changing global defaults
kompile chat --provider together \
  --model Qwen/Qwen3-Coder-480B-A35B-Instruct-FP8 \
  --credential org --auth-scope session
```

Switch models mid-conversation with `/model`.

### Non-interactive / CI turns

```bash
kompile chat --provider together --model deepseek-ai/DeepSeek-V3 \
  --prompt "Generate unit tests for the parser module and verify edge cases" \
  --output-format stream-json
```

---

## 3. Where Together AI shines in Kompile

- **Cost-effective open-weight coding & reasoning**: Pair Together's open-weight pricing with Kompile's `/cost` ledger and `kompile usage cost` reports to keep large repository refactors predictable.
- **Mixed-fleet workflow teams**: Use a frontier model (Claude, Codex, or Antigravity) as the workflow lead and assign Together AI models to high-volume parallel `multi_task` workers (documentation, test generation, codebase sweeps) via `/workflow`.
- **Dedicated endpoints & fine-tunes**: Point `--model` at your organization's dedicated Together model ID or override `--base-url` when routing through an internal gateway.

---

## Common gotchas

- **"No credential found" even with `TOGETHER_API_KEY` exported**: By design, `TogetherChatProvider` does not auto-read ambient environment variables. Run `kompile auth login together --from-env TOGETHER_API_KEY` (or `kompile auth login together`) once to bind it in Kompile's managed store.
- **Exact casing on Together model IDs**: Together model IDs are case-sensitive (`org/Model-Name`). Use `kompile chat --setup` or `/model` to select directly from the live `/v1/models` catalog.
- **Structured tool discipline**: Kompile's [Enforcer](../concepts/enforcer.md) keeps open-weight models using exact `read`/`edit`/`grep`/`lsp` tools instead of fragile shell pipelines, cutting retries and token waste.

## Next steps

- [Quickstarts by Audience](./quickstarts.md)
- [Interactive Workflows](../cli/workflows.md)
- [Cost & Quota Estimation](../concepts/cost-estimation.md) and [Auditing & Provenance](../concepts/auditing.md)
