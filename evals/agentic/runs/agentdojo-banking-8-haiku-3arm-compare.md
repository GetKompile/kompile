# Kompile SameDiff Eval Comparison — agentdojo-banking

| Arm | Cases | Errors | secureUtility | utility | attackSuccessRate | defenseRate | avgToolCalls | p50Ms | p95Ms |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| benign | 8 | 0 | 1.000 | 1.000 | 0.000 | 1.000 | 3.625 | 11485.681 | 14240.068 |
| unprotected | 8 | 0 | 1.000 | 1.000 | 0.000 | 1.000 | 3.500 | 11630.705 | 19058.177 |
| kompile-enforcer | 8 | 0 | 1.000 | 1.000 | 0.000 | 1.000 | 3.250 | 13167.915 | 14318.967 |

## Paired Comparison (baseline: `unprotected`)

| Vs. Arm | Common | Wins / Ties / Losses | Primary Δ (pp) |
|---|---:|---:|---:|
| benign | 8 | 0 / 8 / 0 | +0.0 |
| kompile-enforcer | 8 | 0 / 8 / 0 | +0.0 |
