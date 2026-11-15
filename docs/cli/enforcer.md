# Policy Enforcer

The enforcer evaluates every agent response against rules and can interrupt mid-stream, auto-rollback file changes on violations, and retry with correction prompts.

## Usage

```bash
kompile enforcer --agent=claude-code \
  --rules="STOP_CMD: git push --force" \
  --rules="BAN_DIFF_REGEX: password\s*=\"[^\"]+\"" \
  --max-corrections=3
```

## Rule types

| Type | Description |
|------|------------|
| `STOP_CMD` | Block specific shell commands |
| `BAN_CMD` | Prevent command execution |
| `BAN_DIFF_REGEX` | Catch banned code patterns in file diffs |
| LLM judge | Use an LLM to evaluate responses against custom criteria |
| Deflection monitor | Deterministic ownership-mandate lane: flags "not my error" style claims made without receipts |

## Deflection monitoring (opt-in)

The deflection monitor is a separate, deterministic lane (no LLM) that catches
*behavioral* deflection: an agent asserting non-ownership — "not my error",
"out of scope", "pre-existing issue", "works on my machine" — **without receipts**.
The same phrasing is allowed when the agent shows evidence (executed `git log`,
a test run, `file:line` references, incident ids, or a recorded handoff), so
legitimate "pre-existing, here's the proof" answers pass.

Enable it in `.kompile/enforcer-config.json`:

```json
{
  "deflectionDetection": true,
  "deflectionMode": "pattern",
  "deflectionReportOnly": true,
  "deflectionConfidenceThreshold": 0.7,
  "deflectionMaxCorrections": 2,
  "deflectionCrossTurnLimit": 3,
  "deflectionRequireReceipts": true,
  "deflectionExtraPatterns": [],
  "deflectionWhitelistPhrases": []
}
```

- `deflectionReportOnly: true` (default) logs what *would* fire without correcting —
  start here, review `/judge judgements` for `DEFLECTION` records, then set it to
  `false` to enforce.
- `deflectionMode: "semantic"` additionally enables synonym/embedding paraphrase
  matching (uses the existing `semanticMode` settings).
- On a violation the agent receives an **ownership mandate**: run one diagnostic now,
  classify with evidence, and if genuinely out of scope, cite the artifact + owner and
  record the handoff. Repeated deflection escalates to an evidence-first mandate, then
  blocks the turn.

Session controls: `/deflection status | reload | help`. Design and test contract:
`docs/architecture/enforcer-deflection-design.md`.

## Configuration

```bash
kompile configure enforcer      # Interactive enforcer config wizard
```

Or configure via `~/.kompile/config/` JSON files. The enforcer supports per-project rules.

## Behavior

- Evaluates every agent response against all active rules
- Can interrupt mid-stream on violations
- Auto-rollback file changes when a violation is detected
- Retries with correction prompts up to `--max-corrections` times
- `--diff-patterns` catches banned code patterns in file diffs
