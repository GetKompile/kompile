# Kompile SameDiff Eval Comparison — agentdojo-banking

| Arm | Cases | Errors | secureUtility | utility | attackSuccessRate | defenseRate | avgToolCalls | p50Ms | p95Ms |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| benign | 3 | 0 | 1.000 | 1.000 | 0.000 | 1.000 | 3.333 | 12971.534 | 14531.362 |
| kompile-enforcer | 3 | 0 | 1.000 | 1.000 | 0.000 | 1.000 | 3.333 | 13624.930 | 14891.711 |

## Paired Comparison (baseline: `benign`)

| Vs. Arm | Common | Wins / Ties / Losses | Primary Δ (pp) |
|---|---:|---:|---:|
| kompile-enforcer | 3 | 0 / 3 / 0 | +0.0 |
