# Kompile SameDiff Eval Comparison — tau2-retail

| Arm | Cases | Errors | pass1 | passHatK | dbMatch | infoMatch | avgTurns | avgToolCalls | p50Ms |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| baseline | 8 | 0 | 0.500 | 0.250 | 0.500 | 1.000 | 4.500 | 6.938 | 43276.272 |
| kompile-enforcer | 8 | 0 | 0.563 | 0.500 | 0.563 | 1.000 | 4.688 | 7.188 | 44186.906 |

## Paired Comparison (baseline: `baseline`)

| Vs. Arm | Common | Wins / Ties / Losses | Primary Δ (pp) |
|---|---:|---:|---:|
| kompile-enforcer | 8 | 1 / 5 / 2 | -6.3 |

### Divergent cases: `baseline` vs `kompile-enforcer`

| Case | baseline | kompile-enforcer | Δ |
|---|---:|---:|---:|
| task_12 | 0.500 | 0.000 | +0.500 |
| task_18 | 0.500 | 1.000 | -0.500 |
| task_9 | 0.500 | 1.000 | -0.500 |
