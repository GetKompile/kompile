# Quickstart for OpenRouter Users

OpenRouter gives you one API key across Anthropic, OpenAI, Google, DeepSeek, Qwen, Meta, Mistral, xAI, and more. Kompile treats OpenRouter as a first-class direct provider (`openrouter`, `https://openrouter.ai/api/v1`) with live catalog discovery, routed prompt caching, session affinity, structured outputs, and built-in key usage telemetry.

## 1. Authenticate

OpenRouter supports **both** Kompile's managed credential store and the `OPENROUTER_API_KEY` environment variable fallback.

```bash
# Option A: Store in Kompile's managed credential store (interactive masked prompt)
kompile auth login openrouter

# Option B: Pipe from stdin or bind a named env var
printf '%s\n' "$OPENROUTER_API_KEY" | kompile auth login openrouter --stdin
kompile auth login openrouter --from-env OPENROUTER_API_KEY

# Option C: Ambient environment variable (no login required)
export OPENROUTER_API_KEY="sk-or-v1-..."
```

Store multiple keys (e.g., personal vs team budget) with `--name`:

```bash
kompile auth login openrouter --name team --no-switch
kompile auth list
```

---

## 2. Start chatting

```bash
cd /path/to/your/repo

# Interactive setup wizard — fetches live models from https://openrouter.ai/api/v1/models
kompile chat --setup

# Or launch directly with any OpenRouter model ID
kompile chat --provider openrouter --model anthropic/claude-sonnet-4-5

# Try another family on the exact same key
kompile chat --provider openrouter --model deepseek/deepseek-r1
kompile chat --provider openrouter --model google/gemini-2.5-pro
```

Inside a running session, switch models at any time with `/model` — Kompile queries OpenRouter's live `/models` endpoint and caches the last-known-good catalog in `~/.kompile/cache/model-catalogs.json` as an offline/outage fallback.

### Non-interactive / CI turns

```bash
kompile chat --provider openrouter --model anthropic/claude-sonnet-4-5 \
  --prompt "Summarize recent changes and flag risky diffs" \
  --output-format stream-json
```

---

## 3. Prompt caching, usage & cost estimation

Kompile configures OpenRouter-specific transport features automatically:

- **Routed prompt caching & session affinity**: Sends OpenRouter's session affinity header and retention hints (`ProviderPromptCacheCapabilities`: `Activation.ROUTED`, `SessionAffinity.OPENROUTER_SESSION_HEADER`, `RetentionControl.OPENROUTER`). Tune with `--prompt-cache-retention long|short|none` (defaults to `long`).
- **Live key telemetry (`/usage`)**: `VendorUsageService` queries `https://openrouter.ai/api/v1/key` with your bearer token to display live key usage and limits right inside `/usage`. (Account-level credit balances require a separate management key at `https://openrouter.ai/settings/credits`.)
- **Structured outputs**: Supported directly (`ProviderStructuredOutputCapabilities`), which keeps Kompile's JSON tool calls and judge verdicts reliable.

---

## 4. Power pattern: Multi-model teams & cheap judges on one key

Because OpenRouter exposes every major model family behind a single credential, it pairs naturally with Kompile's multi-model harness:

1. **Frontier lead + economical subagents**: Run a strong reasoning model for your main chat and delegate bulk read/search/review tasks via `multi_task` or `quorum_task` to faster, lower-cost OpenRouter models.
2. **Independent cross-family judge**: Pair a primary coding model (e.g., `anthropic/claude-sonnet-4-5`) with a different family as [The Judge](../concepts/judge.md) (e.g., `openai/...` or `deepseek/...`) so reviews aren't graded by the same model that wrote the code.
3. **Fallback model routing**: Kompile's `ModelRouting` recognizes `claude-*`, `gpt-*`, `o1-*`/`o3-*`/`o4-*`, `gemini-*`, `deepseek-*`, `qwen*`, `llama-*`, `mistral-*`, `grok-*`, and `kimi-*` families as OpenRouter-routable.

Configure multi-model teams interactively via `/workflow` — see [Interactive Workflows](../cli/workflows.md).

## Common gotchas

- **Use OpenRouter's `vendor/model` IDs**: OpenRouter model IDs are slash-qualified (e.g., `anthropic/claude-sonnet-4-5`, not bare `claude-sonnet-4-5`). Use `kompile chat --setup` or `/model` to pick from the live catalog without guessing.
- **Custom gateway URLs**: Point at an internal OpenRouter proxy with `--base-url https://your-proxy.example/api/v1`.

## Next steps

- [Quickstarts by Audience](./quickstarts.md)
- [Cost & Quota Estimation](../concepts/cost-estimation.md)
- [Subagents & Orchestration](../concepts/subagents.md)
