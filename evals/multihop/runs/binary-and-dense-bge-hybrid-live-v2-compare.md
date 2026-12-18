# Kompile SameDiff Eval Comparison — binary-and-dense-hybrid

| Arm | Cases | Errors | score | passage_recall | p50_ms | p95_ms |
|---|---:|---:|---:|---:|---:|---:|
| no-kb | 21 | 0 | 0.191 | 0.000 | 2593.0ms | 4408.0ms |
| rag-lexical | 21 | 0 | 0.648 | 0.714 | 2979.0ms | 3968.0ms |
| rag-hybrid | 21 | 0 | 0.697 | 0.857 | 2766.0ms | 4673.0ms |

## Paired Comparison (baseline: `rag-lexical`)

| Vs. Arm | Common | Wins / Ties / Losses | Primary Δ (pp) |
|---|---:|---:|---:|
| no-kb | 21 | 11 / 6 / 4 | +45.7 |
| rag-hybrid | 21 | 2 / 15 / 4 | -4.9 |

### Divergent cases: `rag-lexical` vs `no-kb`

| Case | rag-lexical | no-kb | Δ |
|---|---:|---:|---:|
| adv_advqa-11-deb3b5dd | 1.000 | 0.000 | +1.000 |
| adv_advqa-4-54eb6055 | 1.000 | 0.000 | +1.000 |
| adv_advqa-9-a3c0334d | 1.000 | 0.000 | +1.000 |
| bin_pdf_carrier_best | 1.000 | 0.000 | +1.000 |
| bin_xlsx_total_usd | 1.000 | 0.000 | +1.000 |
| bin_xlsx_stockout_delta | 1.000 | 0.030 | +0.970 |
| bin_cross_doc_po | 1.000 | 0.044 | +0.956 |
| adv_advqa-5-84a8007b | 1.000 | 0.048 | +0.952 |
| bin_cross_doc_variance | 1.000 | 0.187 | +0.813 |
| adv_advqa-6-db2e86f4 | 0.577 | 0.075 | +0.501 |
| bin_pdf_rebate_carrier | 1.000 | 0.500 | +0.500 |
| bin_xlsx_apac_duty | 0.000 | 0.038 | -0.038 |
| bin_xlsx_emea_units | 0.000 | 0.028 | -0.028 |
| adv_advqa-13-a8eab081 | 0.000 | 0.019 | -0.019 |
| adv_advqa-3-47ac942c | 0.038 | 0.048 | -0.009 |

### Divergent cases: `rag-lexical` vs `rag-hybrid`

| Case | rag-lexical | rag-hybrid | Δ |
|---|---:|---:|---:|
| adv_advqa-10-c37ed5a7 | 0.000 | 1.000 | -1.000 |
| adv_advqa-9-a3c0334d | 1.000 | 0.000 | +1.000 |
| bin_xlsx_apac_duty | 0.000 | 1.000 | -1.000 |
| bin_xlsx_emea_units | 0.000 | 0.018 | -0.018 |
| adv_advqa-3-47ac942c | 0.038 | 0.051 | -0.013 |
| adv_advqa-6-db2e86f4 | 0.577 | 0.566 | +0.011 |

## Ingestion & Retrieval Mode Telemetry

| Track / Arm | Mode Observed | Embedding Model | Docs Crawled | Hybrid Queries | Lexical Fallbacks |
|---|---|---|---:|---:|---:|
| `binary:rag-lexical` | `lexical-fallback` | `none` | 4 | 0 | 8 |
| `binary:rag-hybrid` | `hybrid` | `none` | 4 | 8 | 0 |
| `adversarialqa:rag-lexical` | `lexical-fallback` | `none` | 13 | 0 | 12 |
| `adversarialqa:rag-hybrid` | `hybrid` | `none` | 13 | 13 | 0 |
