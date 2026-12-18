# Kompile SameDiff Eval Comparison — swebench-verified

| Arm | Cases | Errors | resolvedRate | avgToolCalls | p50Ms | p95Ms | avgInputTokens | avgOutputTokens | avgCacheReadTokens |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| kompile | 6 | 0 | 0.667 | 10.667 | 47359.267 | 99619.102 | 2040.833 | 2645.667 | 363244.000 |
| claude-code | 6 | 0 | 0.667 | 3.500 | 17842.479 | 31017.179 | 9.000 | 1300.500 | 80501.500 |

## Paired Comparison (baseline: `claude-code`)

| Vs. Arm | Common | Wins / Ties / Losses | Primary Δ (pp) |
|---|---:|---:|---:|
| kompile | 6 | 0 / 6 / 0 | +0.0 |
