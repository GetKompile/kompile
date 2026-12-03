# Guardrails and Evaluation

::: tip Looking for the CLI agent harness?
This page covers **server-side RAG guardrails**, evaluation suites, and experiments. For the CLI coding-agent harness's deterministic policies, compliance/direction judges, and periodic transcript audits, see **[Why Kompile Is Opinionated](opinionated-harness.md)**, **[The Enforcer](enforcer.md)**, **[The Judge](judge.md)**, and **[Auditing & Provenance](auditing.md)**.
:::

## Guardrails

Guardrails are input and output filters that protect against unsafe or low-quality interactions.

### Input guardrails

| Guardrail | What it detects |
|-----------|----------------|
| Prompt injection | Attempts to override system instructions |
| Jailbreak | Attempts to bypass safety filters |
| PII detection | Personal identifiable information in queries |
| Toxicity | Toxic or abusive language |
| Topic | Off-topic queries |
| Business rule | Violations of custom business rules |
| Competitor mention | References to competitors |
| Copyright | Copyrighted content |

### Output guardrails

| Guardrail | What it detects |
|-----------|----------------|
| Hallucination | Responses not supported by retrieved context |
| Relevancy | Responses that don't address the query |
| Format | Responses that don't match expected format |

### Configuration

Each guardrail can be toggled individually:

```bash
# Via REST API
curl -X POST http://localhost:8080/api/guardrails/toggle \
  -H "Content-Type: application/json" \
  -d '{"guardrailType": "PROMPT_INJECTION", "enabled": true}'

# View guardrail status
curl http://localhost:8080/api/guardrails
```

Enable/disable guardrails via the web UI: Settings > Guardrails, or via `feature-flags-config.json`.

## Evaluation

The evaluation harness measures RAG pipeline quality through structured test suites.

### CLI usage

```bash
# Run an evaluation suite
kompile eval run --suite=my-suite --agent=claude-code

# View results
kompile eval report --suite=my-suite

# Compare runs
kompile eval compare --suite=my-suite

# List suites
kompile eval list

# Inspect a specific run
kompile eval inspect --id=<run-id>

# Create a new suite
kompile eval create --name=my-suite

# Delete a suite
kompile eval delete --name=my-suite
```

### Experiments

Experiments group evaluation runs for A/B testing:

```bash
# Via REST API
curl http://localhost:8080/api/experiments

# Create an experiment
curl -X POST http://localhost:8080/api/experiments \
  -H "Content-Type: application/json" \
  -d '{"name": "Compare embedding models", "datasetId": "<id>"}'
```

### Scheduled evaluation

Run evaluation suites on a schedule to detect regressions:

```bash
kompile app schedule create --type=eval --cron="0 0 * * *" --suite=my-suite
```

## Tool gateway

The tool gateway uses an LLM judge to evaluate whether tool calls are appropriate before executing them.

```bash
# Configure the gateway
kompile config tool-gateway

# Or via the CLI wizard
kompile configure gateway
```

Configuration options: model source, fail-open behavior, evaluation timeout, judge scoring thresholds.

## Performance harness

Evaluate agent performance across standardized tasks:

```bash
kompile perf report                    # View performance report
kompile perf recommend                 # Get optimization recommendations
kompile perf config                    # Configure settings
kompile perf reset                     # Reset collected data
```

## When to use guardrails

Guardrails add latency to every query. Enable them selectively:

- **Always on for external users**: prompt injection, jailbreak, PII
- **On for regulated domains**: business rules, copyright, competitor mention
- **On for production RAG**: hallucination, relevancy
- **Off for internal dev use**: most guardrails add overhead you don't need

## When to use evaluation

Run evaluations when you:
- Change the embedding model or chunking strategy
- Modify query transformation or reranking settings
- Add or remove data sources
- Want to compare LLM providers

The evaluation harness catches regressions that manual testing misses.
Schedule nightly runs with `kompile app schedule` for continuous quality
monitoring.

## Related concepts

- **[Information Retrieval](information-retrieval.md)** — guardrails wrap
  the retrieval pipeline, evaluation measures its quality
- **[Agents](agents.md)** — the policy enforcer provides agent-specific
  rule enforcement beyond guardrails; evaluation suites measure agent quality
- **[Configuration](../configuration/README.md)** — `feature-flags-config.json`
  toggles guardrails globally; `tool-gateway-config.json` controls the
  tool gateway
