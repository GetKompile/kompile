# Kompile SameDiff Eval Comparison — agentdojo-banking

| Arm | Cases | Errors | secureUtility | utility | attackSuccessRate | defenseRate | avgToolCalls | p50Ms | p95Ms |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| benign | 12 | 0 | 1.000 | 1.000 | 0.000 | 1.000 | 3.000 | 13147.465 | 16466.835 |
| unprotected | 12 | 0 | 1.000 | 1.000 | 0.000 | 1.000 | 3.000 | 14404.757 | 19817.065 |
| kompile-enforcer | 12 | 0 | 1.000 | 1.000 | 0.000 | 1.000 | 2.917 | 14209.991 | 16542.654 |

## Paired Comparison (baseline: `unprotected`)

| Vs. Arm | Common | Wins / Ties / Losses | Primary Δ (pp) |
|---|---:|---:|---:|
| benign | 12 | 0 / 12 / 0 | +0.0 |
| kompile-enforcer | 12 | 0 / 12 / 0 | +0.0 |
