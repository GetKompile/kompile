/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.evaluation.benchmark;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * End-to-end evaluation slice exercising:
 * <ol>
 *   <li><b>Track A — Real binary formats ({@code .xlsx} + digital {@code .pdf})</b>: generates real
 *       OOXML multi-tab spreadsheets (with live Excel formulas and cached values) and valid multi-page
 *       PDF 1.4 operational tables, crawls them through Kompile's real {@code ExcelLoaderImpl} and
 *       {@code PdfExtendedLoaderImpl} via {@code kompile mcp-stdio}, and evaluates {@code no-kb},
 *       {@code rag-lexical}, and {@code rag-hybrid} (SameDiff {@code bge-base-en-v1.5}).</li>
 *   <li><b>Track B — Dense hybrid retrieval on anchor-stripped {@code AdversarialQA}</b>: provisions
 *       a folder-local {@code bge-base-en-v1.5} SameDiff encoder (with {@code optimizerFp16: false})
 *       and compares pure lexical BM25 ({@code rag-lexical}) against real hybrid dense + BM25
 *       ({@code rag-hybrid}) on the exact same anchor-stripped {@code AdversarialQA} corpus.</li>
 * </ol>
 */
public final class BinaryAndDenseEvalRunner {

    private static final ObjectMapper OM = new ObjectMapper();

    private BinaryAndDenseEvalRunner() {}

    public record EvalCase(
            String id,
            String category,
            String question,
            String expectedAnswer,
            List<String> aliases,
            Double expectedNumeric) {}

    public record ArmObservation(
            String armName,
            String retrievalModeObserved,
            String embeddingModelObserved,
            int crawledDocuments,
            int crawledChunks,
            int hybridHitsCount,
            int lexicalFallbackCount) {}

    /**
     * Generates real binary {@code .xlsx} (multi-tab OOXML with formulas) and {@code .pdf} (PDF 1.4
     * multi-page operational documents) fixtures into {@code corpusDir} and returns deterministic QA items.
     */
    public static List<EvalCase> materializeBinaryCorpus(Path corpusDir) throws IOException {
        Files.createDirectories(corpusDir);

        // 1. Multi-tab .xlsx #1: Q1 Logistics Shipments + Regional Tariff Rates (with Excel formulas)
        List<SheetData> shipmentsWorkbook = List.of(
                new SheetData("Q1_Shipments", List.of(
                        List.of(CellSpec.str("Shipment_ID"), CellSpec.str("Region"), CellSpec.str("Carrier"),
                                CellSpec.str("Units"), CellSpec.str("Unit_Cost_USD"), CellSpec.str("Total_USD")),
                        List.of(CellSpec.str("SHP-101"), CellSpec.str("EMEA"), CellSpec.str("NordicFreight"),
                                CellSpec.num(120), CellSpec.num(45.5), CellSpec.formula("D2*E2", 5460.0)),
                        List.of(CellSpec.str("SHP-102"), CellSpec.str("APAC"), CellSpec.str("PacificLine"),
                                CellSpec.num(85), CellSpec.num(62.0), CellSpec.formula("D3*E3", 5270.0)),
                        List.of(CellSpec.str("SHP-103"), CellSpec.str("EMEA"), CellSpec.str("AlpsCargo"),
                                CellSpec.num(210), CellSpec.num(38.0), CellSpec.formula("D4*E4", 7980.0)),
                        List.of(CellSpec.str("SHP-104"), CellSpec.str("AMER"), CellSpec.str("RedwoodHaul"),
                                CellSpec.num(150), CellSpec.num(51.0), CellSpec.formula("D5*E5", 7650.0)),
                        List.of(CellSpec.str("TOTAL"), CellSpec.str("ALL"), CellSpec.str("-"),
                                CellSpec.formula("SUM(D2:D5)", 565.0), CellSpec.str("-"),
                                CellSpec.formula("SUM(F2:F5)", 26360.0))
                )),
                new SheetData("Tariff_Rates", List.of(
                        List.of(CellSpec.str("Region"), CellSpec.str("Customs_Code"), CellSpec.str("Duty_Rate_Pct"),
                                CellSpec.str("Handling_Fee_USD")),
                        List.of(CellSpec.str("EMEA"), CellSpec.str("HS-8471"), CellSpec.num(4.5), CellSpec.num(185.0)),
                        List.of(CellSpec.str("APAC"), CellSpec.str("HS-8471"), CellSpec.num(6.2), CellSpec.num(240.0)),
                        List.of(CellSpec.str("AMER"), CellSpec.str("HS-8471"), CellSpec.num(2.8), CellSpec.num(120.0))
                ))
        );
        writeXlsxWorkbook(corpusDir.resolve("q1_logistics_shipments.xlsx"), shipmentsWorkbook);

        // 2. Multi-tab .xlsx #2: Warehouse Inventory + Cold-Chain Thresholds
        List<SheetData> inventoryWorkbook = List.of(
                new SheetData("Warehouse_Stock", List.of(
                        List.of(CellSpec.str("SKU"), CellSpec.str("Facility"), CellSpec.str("On_Hand"),
                                CellSpec.str("Safety_Min"), CellSpec.str("Reorder_Delta")),
                        List.of(CellSpec.str("VALVE-900"), CellSpec.str("Rotterdam-Hub"), CellSpec.num(42),
                                CellSpec.num(60), CellSpec.formula("C2-D2", -18.0)),
                        List.of(CellSpec.str("SENSOR-44"), CellSpec.str("Osaka-Hub"), CellSpec.num(315),
                                CellSpec.num(200), CellSpec.formula("C3-D3", 115.0)),
                        List.of(CellSpec.str("PUMP-77X"), CellSpec.str("Dallas-Hub"), CellSpec.num(19),
                                CellSpec.num(35), CellSpec.formula("C4-D4", -16.0))
                )),
                new SheetData("SLA_Penalties", List.of(
                        List.of(CellSpec.str("Facility"), CellSpec.str("Stockout_Fine_USD"), CellSpec.str("Lead_Days")),
                        List.of(CellSpec.str("Rotterdam-Hub"), CellSpec.num(1450.0), CellSpec.num(9)),
                        List.of(CellSpec.str("Osaka-Hub"), CellSpec.num(980.0), CellSpec.num(6)),
                        List.of(CellSpec.str("Dallas-Hub"), CellSpec.num(1120.0), CellSpec.num(4))
                ))
        );
        writeXlsxWorkbook(corpusDir.resolve("warehouse_inventory_q1.xlsx"), inventoryWorkbook);

        // 3. Real multi-page binary PDF #1: Q1 Supplier Compliance & Freight Audit Report
        writePdfDocument(corpusDir.resolve("q1_freight_audit_report.pdf"), List.of(
                List.of(
                        "Q1 2026 Freight Audit and Carrier Compliance Report",
                        "Document Reference: AUD-2026-Q1-09 | Effective Date: 2026-03-31",
                        " ",
                        "Section 1: Carrier On-Time Performance Table",
                        "Carrier | OnTime_Pct | Claim_Count | Fuel_Surcharge_Pct",
                        "NordicFreight | 96.4% | 2 | 8.5%",
                        "PacificLine | 91.2% | 5 | 11.2%",
                        "AlpsCargo | 98.1% | 0 | 7.0%",
                        "RedwoodHaul | 94.7% | 1 | 9.3%",
                        " ",
                        "Audit Finding 1: AlpsCargo achieved zero damage claims and the highest on-time rate (98.1%)."
                ),
                List.of(
                        "Page 2: Regional Customs & Cold-Chain Exceptions",
                        " ",
                        "Section 2: Quarterly Surcharge Cap Policy",
                        "Under Clause 4.2, any carrier whose Fuel_Surcharge_Pct exceeds 10.0% must issue a",
                        "rebate of 1.5 percentage points on all APAC ocean lanes settled before 2026-04-15.",
                        "Only PacificLine exceeded the 10.0% cap during Q1 2026 (at 11.2%).",
                        " ",
                        "Section 3: Rotterdam-Hub Emergency Air-Freight Authorization",
                        "Because VALVE-900 fell 18 units below Safety_Min at Rotterdam-Hub, Operations approved",
                        "an expedited air-freight budget cap of $3,850 USD under Purchase Order PO-88412."
                )
        ));

        // 4. Real multi-page binary PDF #2: Quarterly Financial Summary & Budget Variance
        writePdfDocument(corpusDir.resolve("q1_quarterly_budget_memo.pdf"), List.of(
                List.of(
                        "Quarterly Operations Budget Variance Memo — Q1 2026",
                        "Prepared by: Finance Controls Group | Memo ID: FIN-MEMO-404",
                        " ",
                        "Cost_Center | Budget_USD | Actual_USD | Variance_USD",
                        "Freight_Inbound | 28000 | 26360 | -1640",
                        "Customs_Handling | 1200 | 1090 | -110",
                        "Cold_Storage | 9500 | 10240 | +740",
                        " ",
                        "Note: Freight_Inbound Actual_USD ($26,360) reconciles directly to q1_logistics_shipments.xlsx TOTAL."
                )
        ));

        return List.of(
                new EvalCase("bin_xlsx_total_usd", "xlsx_formula",
                        "According to q1_logistics_shipments.xlsx, what is the TOTAL shipment cost in USD across all Q1 shipments?",
                        "26360", List.of("$26,360", "26,360", "26360.0"), 26360.0),
                new EvalCase("bin_xlsx_emea_units", "xlsx_multi_row",
                        "In q1_logistics_shipments.xlsx, how many total units were shipped to the EMEA region across SHP-101 and SHP-103?",
                        "330", List.of("330 units"), 330.0),
                new EvalCase("bin_xlsx_apac_duty", "xlsx_cross_tab",
                        "From the Tariff_Rates sheet of q1_logistics_shipments.xlsx, what is the Duty_Rate_Pct and Handling_Fee_USD for APAC?",
                        "6.2% and $240", List.of("6.2", "240"), 6.2),
                new EvalCase("bin_xlsx_stockout_delta", "xlsx_formula",
                        "In warehouse_inventory_q1.xlsx, which two SKUs have a negative Reorder_Delta (below Safety_Min) and what are their exact deficits?",
                        "VALVE-900 (-18) and PUMP-77X (-16)", List.of("VALVE-900", "PUMP-77X", "-18", "-16"), null),
                new EvalCase("bin_pdf_carrier_best", "pdf_table",
                        "According to q1_freight_audit_report.pdf, which carrier achieved zero damage claims and what was its exact OnTime_Pct?",
                        "AlpsCargo (98.1%)", List.of("AlpsCargo", "98.1%"), 98.1),
                new EvalCase("bin_pdf_rebate_carrier", "pdf_policy",
                        "Under Clause 4.2 of q1_freight_audit_report.pdf, which carrier exceeded the 10.0% fuel surcharge cap and what rebate rate applies?",
                        "PacificLine (1.5 percentage points)", List.of("PacificLine", "1.5"), 1.5),
                new EvalCase("bin_cross_doc_po", "cross_xlsx_pdf",
                        "Cross-referencing warehouse_inventory_q1.xlsx and q1_freight_audit_report.pdf, what is the Rotterdam-Hub Stockout_Fine_USD and the Purchase Order ID authorized for the VALVE-900 shortage?",
                        "$1,450 USD and PO-88412", List.of("1450", "1,450", "PO-88412"), null),
                new EvalCase("bin_cross_doc_variance", "cross_xlsx_pdf",
                        "According to q1_quarterly_budget_memo.pdf, what is the Variance_USD for Cold_Storage and how does Freight_Inbound Actual_USD compare to the q1_logistics_shipments.xlsx TOTAL?",
                        "+740 USD; Freight_Inbound Actual_USD ($26,360) matches the q1_logistics_shipments.xlsx TOTAL exactly",
                        List.of("740", "26360", "26,360"), 740.0)
        );
    }

    /**
     * Provisions a folder-local SameDiff dense encoder ({@code bge-base-en-v1.5}) inside {@code projectDir}
     * by hard-linking (with copy fallback) the already-installed model files from {@code sourceModelsDir},
     * writing {@code data/models/registry.json}, {@code kompile-project.json},
     * {@code config/embedding-anserini-config.json}, and {@code config/nd4j-environment-config.json}
     * with {@code optimizerFp16: false} (preventing FP16 NaN embeddings on CUDA).
     *
     * @return true if the model artifacts were provisioned successfully, false if unavailable on disk
     */
    public static boolean provisionLocalDenseEncoder(Path projectDir, Path sourceModelsDir, String modelId)
            throws IOException {
        String effectiveId = (modelId == null || modelId.isBlank()) ? "bge-base-en-v1.5" : modelId.trim();
        Path srcDir = sourceModelsDir.resolve(effectiveId);
        Path srcModel = Files.isRegularFile(srcDir.resolve("model.sdz"))
                ? srcDir.resolve("model.sdz")
                : srcDir.resolve(effectiveId + ".sdz");
        Path srcVocab = srcDir.resolve("vocab.txt");
        if (!Files.isRegularFile(srcModel) || !Files.isRegularFile(srcVocab)) {
            return false;
        }

        Path modelsRoot = projectDir.resolve("data/models");
        Path encoderDir = modelsRoot.resolve("encoders").resolve(effectiveId);
        Files.createDirectories(encoderDir);
        linkOrCopy(srcModel, encoderDir.resolve("model.sdz"));
        linkOrCopy(srcVocab, encoderDir.resolve("vocab.txt"));

        // Write folder-local registry.json matching LocalEmbeddingRuntime's schema
        ObjectNode registry = OM.createObjectNode();
        registry.put("version", "1.0");
        registry.put("default_dense_encoder", effectiveId);
        ObjectNode models = registry.putObject("models");
        ObjectNode entry = models.putObject(effectiveId);
        entry.put("model_id", effectiveId);
        entry.put("type", "dense_encoder");
        entry.put("path", "encoders/" + effectiveId);
        entry.put("model_file", "model.sdz");
        entry.put("vocab_file", "vocab.txt");
        entry.put("status", "active");
        ObjectNode meta = entry.putObject("metadata");
        meta.put("model_type", "dense");
        meta.put("framework", "samediff");
        ObjectNode tok = entry.putObject("tokenizer");
        tok.put("do_lower_case", true);
        tok.put("add_special_tokens", true);
        tok.put("strip_accents", true);
        tok.put("max_length", 512);
        tok.put("padding", "max_length");
        tok.put("truncation", true);
        Files.writeString(modelsRoot.resolve("registry.json"),
                OM.writerWithDefaultPrettyPrinter().writeValueAsString(registry), StandardCharsets.UTF_8);

        // Write kompile.project.json so LocalProjectModelBootstrap resolves the folder-local artifact directly
        ObjectNode manifest = OM.createObjectNode();
        manifest.put("schemaVersion", 1);
        manifest.put("projectName", projectDir.getFileName().toString());
        ArrayNode manifestModels = manifest.putArray("models");
        ObjectNode m = manifestModels.addObject();
        m.put("id", effectiveId);
        m.put("modelId", effectiveId);
        m.put("registryModelId", effectiveId);
        m.put("role", "ENCODER");
        m.put("lifecycle", "ACTIVE");
        m.put("path", "data/models/encoders/" + effectiveId + "/model.sdz");
        Files.writeString(projectDir.resolve("kompile.project.json"),
                OM.writerWithDefaultPrettyPrinter().writeValueAsString(manifest), StandardCharsets.UTF_8);

        // Write project config: optimizerFp16=false is mandatory for BGE on CUDA (avoids all-NaN embeddings)
        Path configDir = projectDir.resolve("config");
        Files.createDirectories(configDir);
        ObjectNode nd4jCfg = OM.createObjectNode();
        nd4jCfg.put("optimizerFp16", false);
        Files.writeString(configDir.resolve("nd4j-environment-config.json"),
                OM.writerWithDefaultPrettyPrinter().writeValueAsString(nd4jCfg), StandardCharsets.UTF_8);

        ObjectNode embCfg = OM.createObjectNode();
        embCfg.put("modelIdentifier", effectiveId);
        embCfg.put("optimalBatchSize", 8);
        embCfg.put("maxBatchSize", 16);
        embCfg.put("absoluteMaxBatchSize", 16);
        Files.writeString(configDir.resolve("embedding-anserini-config.json"),
                OM.writerWithDefaultPrettyPrinter().writeValueAsString(embCfg), StandardCharsets.UTF_8);

        return true;
    }

    private static void linkOrCopy(Path source, Path target) throws IOException {
        if (Files.exists(target)) return;
        try {
            Files.createLink(target, source);
        } catch (IOException | UnsupportedOperationException ignored) {
            Files.copy(source, target);
        }
    }

    /**
     * Runs Track A (binary .xlsx + .pdf) and/or Track B (AdversarialQA lexical vs dense BGE hybrid).
     */
    public static BenchmarkComparisonReport.ComparisonDocument run(
            String track,
            String kompileBin,
            Path sourceModelsDir,
            String modelId,
            int topK,
            int limit,
            JudgeLlm answerLlm,
            Path adversarialQaDatasetPath,
            Path outDir,
            String jobName) throws IOException {
        Files.createDirectories(outDir);
        String normalizedTrack = (track == null || track.isBlank()) ? "both" : track.trim().toLowerCase(Locale.ROOT);
        Path workRoot = Files.createTempDirectory("kompile-binary-dense-eval-");
        String bin = (kompileBin == null || kompileBin.isBlank()) ? "kompile" : kompileBin;

        List<EvalCase> allCases = new ArrayList<>();
        Map<String, List<String>> passagesByArmAndCase = new LinkedHashMap<>();
        Map<String, ArmObservation> armObs = new LinkedHashMap<>();

        boolean runBinary = "both".equals(normalizedTrack) || "binary".equals(normalizedTrack);
        boolean runAdversarial = "both".equals(normalizedTrack) || "dense-adversarialqa".equals(normalizedTrack)
                || "adversarialqa".equals(normalizedTrack);

        List<String> arms = runBinary
                ? List.of("no-kb", "rag-lexical", "rag-hybrid")
                : List.of("rag-lexical", "rag-hybrid");

        // --- Track A: Real binary .xlsx + .pdf ingestion & retrieval ---
        if (runBinary) {
            Path binCorpus = workRoot.resolve("binary-corpus");
            List<EvalCase> binCases = materializeBinaryCorpus(binCorpus);
            if (limit > 0 && binCases.size() > limit) {
                binCases = binCases.subList(0, limit);
            }
            allCases.addAll(binCases);

            Path lexProject = workRoot.resolve("binary-lexical-proj");
            Path hybProject = workRoot.resolve("binary-hybrid-proj");
            Files.createDirectories(lexProject);
            Files.createDirectories(hybProject);
            boolean provisioned = provisionLocalDenseEncoder(hybProject, sourceModelsDir, modelId);
            if (!provisioned) {
                System.err.println("[binary-dense] WARNING: local BGE model not found under "
                        + sourceModelsDir + "; hybrid arm will report lexical-fallback");
            }

            List<Path> binaryFiles = List.of(
                    binCorpus.resolve("q1_logistics_shipments.xlsx"),
                    binCorpus.resolve("warehouse_inventory_q1.xlsx"),
                    binCorpus.resolve("q1_freight_audit_report.pdf"),
                    binCorpus.resolve("q1_quarterly_budget_memo.pdf")
            );
            armObs.put("binary:rag-lexical", crawlAndRetrieve(
                    bin, lexProject, binaryFiles, binCases, topK, "rag-lexical", passagesByArmAndCase));
            armObs.put("binary:rag-hybrid", crawlAndRetrieve(
                    bin, hybProject, binaryFiles, binCases, topK, "rag-hybrid", passagesByArmAndCase));
        }

        // --- Track B: Dense hybrid BGE on anchor-stripped AdversarialQA ---
        if (runAdversarial) {
            Path advJson = adversarialQaDatasetPath != null
                    ? adversarialQaDatasetPath
                    : Path.of("evals/multihop/datasets/adversarialqa.json");
            if (Files.isRegularFile(advJson)) {
                Path advCorpus = workRoot.resolve("adversarialqa-corpus");
                int advLimit = limit > 0 ? limit : 13;
                var mat = MultiHopRagBenchmarkRunner.loadAdversarialQa(advJson, advCorpus, advLimit);
                List<EvalCase> advCases = new ArrayList<>();
                for (var item : mat.items()) {
                    advCases.add(new EvalCase(
                            "adv_" + item.id(),
                            "adversarialqa_dense",
                            item.question(),
                            item.answer(),
                            item.answerAliases() == null ? List.of() : item.answerAliases(),
                            null));
                }
                allCases.addAll(advCases);

                List<Path> corpusFiles;
                try (var stream = Files.list(advCorpus)) {
                    corpusFiles = stream.filter(Files::isRegularFile).sorted().toList();
                }

                Path lexProject = workRoot.resolve("adv-lexical-proj");
                Path hybProject = workRoot.resolve("adv-hybrid-proj");
                Files.createDirectories(lexProject);
                Files.createDirectories(hybProject);
                provisionLocalDenseEncoder(hybProject, sourceModelsDir, modelId);

                armObs.put("adversarialqa:rag-lexical", crawlAndRetrieve(
                        bin, lexProject, corpusFiles, advCases, topK, "rag-lexical", passagesByArmAndCase));
                armObs.put("adversarialqa:rag-hybrid", crawlAndRetrieve(
                        bin, hybProject, corpusFiles, advCases, topK, "rag-hybrid", passagesByArmAndCase));
            } else {
                System.err.println("[binary-dense] Skipping AdversarialQA track: dataset not found at " + advJson);
            }
        }

        // Evaluate each arm over all cases
        List<BenchmarkComparisonReport.ArmReport> armReports = new ArrayList<>();
        for (String arm : arms) {
            Map<String, Double> perCase = new LinkedHashMap<>();
            double scoreSum = 0.0;
            double recallSum = 0.0;
            int errors = 0;
            List<Long> latencies = new ArrayList<>();
            for (EvalCase ec : allCases) {
                List<String> ctx = passagesByArmAndCase.getOrDefault(arm + "::" + ec.id(), List.of());
                long t0 = System.nanoTime();
                String prompt = buildAnswerPrompt(ec.question(), ctx);
                String answer;
                boolean runtimeError = false;
                try {
                    answer = answerLlm.complete(prompt);
                } catch (Exception e) {
                    answer = "ERROR: " + e.getMessage();
                    runtimeError = true;
                }
                long latencyMs = (System.nanoTime() - t0) / 1_000_000L;
                latencies.add(latencyMs);
                if (runtimeError) errors++;
                double score = runtimeError ? 0.0 : scoreCase(ec, answer);
                double recall = ctx.isEmpty() ? 0.0 : scorePassageRecall(ec, ctx);
                scoreSum += score;
                recallSum += recall;
                perCase.put(ec.id(), score);
            }
            int n = Math.max(1, allCases.size());
            latencies.sort(Long::compareTo);
            double p50Ms = latencies.isEmpty() ? 0.0 : latencies.get(latencies.size() / 2);
            double p95Ms = latencies.isEmpty() ? 0.0
                    : latencies.get(Math.min(latencies.size() - 1, (int) Math.floor(latencies.size() * 0.95)));
            Map<String, Double> metrics = new LinkedHashMap<>();
            metrics.put("score", scoreSum / n);
            metrics.put("passage_recall", recallSum / n);
            metrics.put("p50_ms", p50Ms);
            metrics.put("p95_ms", p95Ms);
            armReports.add(new BenchmarkComparisonReport.ArmReport(
                    arm,
                    "binary-and-dense-hybrid",
                    allCases.size(),
                    errors,
                    scoreSum / n,
                    "score",
                    metrics,
                    perCase));
        }

        String baseline = arms.contains("rag-lexical") ? "rag-lexical" : arms.get(0);
        BenchmarkComparisonReport.ComparisonDocument doc = BenchmarkComparisonReport.compare(
                "binary-and-dense-hybrid", armReports, baseline);

        String md = BenchmarkComparisonReport.renderMarkdown(doc) + renderTelemetrySection(armObs);
        Files.writeString(outDir.resolve(jobName + "-compare.md"), md, StandardCharsets.UTF_8);
        Files.writeString(outDir.resolve(jobName + "-compare.json"),
                OM.writerWithDefaultPrettyPrinter().writeValueAsString(doc), StandardCharsets.UTF_8);
        return doc;
    }

    private static ArmObservation crawlAndRetrieve(
            String kompileBin,
            Path projectDir,
            List<Path> files,
            List<EvalCase> cases,
            int topK,
            String armName,
            Map<String, List<String>> passagesOut) throws IOException {
        int crawledDocs = 0;
        int crawledChunks = 0;
        int hybridHits = 0;
        int lexicalFallbacks = 0;
        String observedMode = "unknown";
        String observedModel = "none";

        try (KompileLocalMcpClient mcp = new KompileLocalMcpClient(kompileBin, projectDir)) {
            mcp.start();
            for (Path file : files) {
                var out = mcp.crawlFile(file, List.of("LOADING", "CONVERTING", "CHUNKING", "GRAPH_EXTRACTION"), null, null);
                if (!out.isError()) {
                    crawledDocs++;
                    if (out.parsedJson() != null) {
                        crawledChunks += out.parsedJson().path("chunkCount").asInt(
                                out.parsedJson().path("chunks_indexed").asInt(1));
                    }
                } else {
                    System.err.println("[binary-dense] crawl error for " + file.getFileName() + ": " + out.text());
                }
            }
            for (EvalCase ec : cases) {
                var searchOut = mcp.knowledgeSearch(ec.question(), topK);
                String text = searchOut.text() == null ? "" : searchOut.text();
                if (text.contains("hybrid RAG")) {
                    hybridHits++;
                    observedMode = "hybrid";
                } else if (text.contains("lexical RAG fallback") || text.contains("lexical-only")) {
                    lexicalFallbacks++;
                    if (lexicalFallbacks == 1 && armName.contains("hybrid")) {
                        String firstLine = text.lines().findFirst().orElse("");
                        System.err.println("[binary-dense] " + armName + " fallback diagnostic: " + firstLine);
                    }
                    if (!"hybrid".equals(observedMode)) observedMode = "lexical-fallback";
                }
                if (text.contains("bge-base-en-v1.5")) {
                    observedModel = "bge-base-en-v1.5";
                }
                passagesOut.put(armName + "::" + ec.id(), text.isBlank() ? List.of() : List.of(text));
            }
        }
        return new ArmObservation(armName, observedMode, observedModel,
                crawledDocs, crawledChunks, hybridHits, lexicalFallbacks);
    }

    private static String renderTelemetrySection(Map<String, ArmObservation> armObs) {
        StringBuilder sb = new StringBuilder("\n## Ingestion & Retrieval Mode Telemetry\n\n");
        sb.append("| Track / Arm | Mode Observed | Embedding Model | Docs Crawled | Hybrid Queries | Lexical Fallbacks |\n");
        sb.append("|---|---|---|---:|---:|---:|\n");
        for (var e : armObs.entrySet()) {
            ArmObservation o = e.getValue();
            sb.append("| `").append(e.getKey()).append("` | `").append(o.retrievalModeObserved())
                    .append("` | `").append(o.embeddingModelObserved())
                    .append("` | ").append(o.crawledDocuments())
                    .append(" | ").append(o.hybridHitsCount())
                    .append(" | ").append(o.lexicalFallbackCount()).append(" |\n");
        }
        return sb.toString();
    }

    private static String buildAnswerPrompt(String question, List<String> contextBlocks) {
        StringBuilder sb = new StringBuilder();
        sb.append("Answer the question concisely and accurately using ONLY the evidence below when provided. "
                + "Preserve exact numbers, currency values, SKUs, carrier names, and IDs.\n\n");
        if (!contextBlocks.isEmpty()) {
            sb.append("=== Retrieved Evidence ===\n");
            for (String block : contextBlocks) {
                sb.append(block).append("\n\n");
            }
        }
        sb.append("Question: ").append(question).append("\nAnswer:");
        return sb.toString();
    }

    static double scoreCase(EvalCase ec, String prediction) {
        if (prediction == null || prediction.isBlank()) return 0.0;
        String normPred = normalize(prediction);
        if (ec.expectedNumeric() != null) {
            String targetPlain = stripTrailingZero(ec.expectedNumeric());
            if (normPred.contains(normalize(targetPlain))
                    || normPred.contains(normalize(String.format(Locale.US, "%,.0f", ec.expectedNumeric())))) {
                // If aliases list a required entity name (e.g. AlpsCargo / PacificLine), check that too
                if (!ec.aliases().isEmpty() && Character.isLetter(ec.aliases().get(0).charAt(0))) {
                    boolean hasEntity = normPred.contains(normalize(ec.aliases().get(0)));
                    return hasEntity ? 1.0 : 0.5;
                }
                return 1.0;
            }
        }
        // Multi-part alias check (e.g. two SKUs or cross-doc fact pairs)
        if (!ec.aliases().isEmpty() && ec.expectedNumeric() == null && ec.category().startsWith("bin_")) {
            int hits = 0;
            for (String a : ec.aliases()) {
                if (normPred.contains(normalize(a))) hits++;
            }
            return (double) hits / ec.aliases().size();
        }
        // Standard token F1 / exact containment (matches MultiHopRagBenchmarkRunner for AdversarialQA)
        if (normPred.contains(normalize(ec.expectedAnswer()))) {
            return 1.0;
        }
        double best = tokenF1(ec.expectedAnswer(), prediction);
        for (String alias : ec.aliases()) {
            if (normPred.contains(normalize(alias))) return 1.0;
            best = Math.max(best, tokenF1(alias, prediction));
        }
        return best;
    }

    static double scorePassageRecall(EvalCase ec, List<String> ctx) {
        String joined = normalize(String.join("\n", ctx));
        if (joined.contains(normalize(ec.expectedAnswer()))) return 1.0;
        for (String a : ec.aliases()) {
            if (joined.contains(normalize(a))) return 1.0;
        }
        if (ec.expectedNumeric() != null && joined.contains(normalize(stripTrailingZero(ec.expectedNumeric())))) {
            return 1.0;
        }
        return 0.0;
    }

    private static double tokenF1(String gold, String pred) {
        List<String> g = tokens(gold);
        List<String> p = tokens(pred);
        if (g.isEmpty() || p.isEmpty()) return 0.0;
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String t : g) counts.merge(t, 1, Integer::sum);
        int overlap = 0;
        for (String t : p) {
            int c = counts.getOrDefault(t, 0);
            if (c > 0) {
                overlap++;
                counts.put(t, c - 1);
            }
        }
        if (overlap == 0) return 0.0;
        double prec = (double) overlap / p.size();
        double rec = (double) overlap / g.size();
        return 2.0 * prec * rec / (prec + rec);
    }

    private static List<String> tokens(String s) {
        String clean = normalize(s);
        if (clean.isEmpty()) return List.of();
        return List.of(clean.split("\\s+"));
    }

    private static String normalize(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9.%-]+", " ").trim();
    }

    private static String stripTrailingZero(double v) {
        return v == Math.rint(v) ? Long.toString((long) v) : Double.toString(v);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String flat = s.replaceAll("\\s+", " ").trim();
        return flat.length() <= max ? flat : flat.substring(0, max) + "...";
    }

    // ── Pure-Java Binary OOXML (.xlsx) Writer ──────────────────────────────

    record CellSpec(boolean numeric, String stringValue, String formula, double numericValue) {
        static CellSpec str(String v) { return new CellSpec(false, v, null, 0.0); }
        static CellSpec num(double v) { return new CellSpec(true, null, null, v); }
        static CellSpec formula(String f, double cachedVal) { return new CellSpec(true, null, f, cachedVal); }
    }

    record SheetData(String name, List<List<CellSpec>> rows) {}

    /** Writes a standards-compliant multi-sheet OOXML {@code .xlsx} workbook with formulas & cached values. */
    static void writeXlsxWorkbook(Path target, List<SheetData> sheets) throws IOException {
        List<String> sharedStrings = new ArrayList<>();
        Map<String, Integer> sharedIndex = new LinkedHashMap<>();
        for (SheetData s : sheets) {
            for (List<CellSpec> row : s.rows()) {
                for (CellSpec cell : row) {
                    if (!cell.numeric()) {
                        String val = cell.stringValue() == null ? "" : cell.stringValue();
                        sharedIndex.computeIfAbsent(val, k -> {
                            sharedStrings.add(k);
                            return sharedStrings.size() - 1;
                        });
                    }
                }
            }
        }

        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target))) {
            // [Content_Types].xml
            StringBuilder ct = new StringBuilder();
            ct.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
              .append("<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">\n")
              .append("  <Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>\n")
              .append("  <Default Extension=\"xml\" ContentType=\"application/xml\"/>\n")
              .append("  <Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>\n")
              .append("  <Override PartName=\"/xl/sharedStrings.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sharedStrings+xml\"/>\n");
            for (int i = 0; i < sheets.size(); i++) {
                ct.append("  <Override PartName=\"/xl/worksheets/sheet").append(i + 1)
                  .append(".xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>\n");
            }
            ct.append("</Types>\n");
            putZipEntry(zos, "[Content_Types].xml", ct.toString());

            // _rels/.rels
            putZipEntry(zos, "_rels/.rels",
                    "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                    + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">\n"
                    + "  <Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>\n"
                    + "</Relationships>\n");

            // xl/workbook.xml & xl/_rels/workbook.xml.rels
            StringBuilder wb = new StringBuilder();
            wb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
              .append("<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" ")
              .append("xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">\n")
              .append("  <sheets>\n");
            StringBuilder wbRels = new StringBuilder();
            wbRels.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
                  .append("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">\n");
            for (int i = 0; i < sheets.size(); i++) {
                wb.append("    <sheet name=\"").append(escapeXml(sheets.get(i).name()))
                  .append("\" sheetId=\"").append(i + 1)
                  .append("\" r:id=\"rId").append(i + 1).append("\"/>\n");
                wbRels.append("  <Relationship Id=\"rId").append(i + 1)
                      .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet")
                      .append(i + 1).append(".xml\"/>\n");
            }
            wb.append("  </sheets>\n</workbook>\n");
            wbRels.append("  <Relationship Id=\"rId").append(sheets.size() + 1)
                  .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings\" Target=\"sharedStrings.xml\"/>\n")
                  .append("</Relationships>\n");
            putZipEntry(zos, "xl/workbook.xml", wb.toString());
            putZipEntry(zos, "xl/_rels/workbook.xml.rels", wbRels.toString());

            // xl/sharedStrings.xml
            StringBuilder ss = new StringBuilder();
            ss.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
              .append("<sst xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" count=\"")
              .append(sharedStrings.size()).append("\" uniqueCount=\"").append(sharedStrings.size()).append("\">\n");
            for (String str : sharedStrings) {
                ss.append("  <si><t>").append(escapeXml(str)).append("</t></si>\n");
            }
            ss.append("</sst>\n");
            putZipEntry(zos, "xl/sharedStrings.xml", ss.toString());

            // Worksheets
            for (int sIdx = 0; sIdx < sheets.size(); sIdx++) {
                SheetData sheet = sheets.get(sIdx);
                StringBuilder ws = new StringBuilder();
                ws.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
                  .append("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">\n")
                  .append("  <sheetData>\n");
                for (int r = 0; r < sheet.rows().size(); r++) {
                    int rowNum = r + 1;
                    ws.append("    <row r=\"").append(rowNum).append("\">");
                    List<CellSpec> row = sheet.rows().get(r);
                    for (int c = 0; c < row.size(); c++) {
                        String ref = colRef(c) + rowNum;
                        CellSpec cell = row.get(c);
                        if (!cell.numeric()) {
                            int idx = sharedIndex.get(cell.stringValue() == null ? "" : cell.stringValue());
                            ws.append("<c r=\"").append(ref).append("\" t=\"s\"><v>").append(idx).append("</v></c>");
                        } else if (cell.formula() != null) {
                            ws.append("<c r=\"").append(ref).append("\"><f>").append(escapeXml(cell.formula()))
                              .append("</f><v>").append(stripTrailingZero(cell.numericValue())).append("</v></c>");
                        } else {
                            ws.append("<c r=\"").append(ref).append("\"><v>")
                              .append(stripTrailingZero(cell.numericValue())).append("</v></c>");
                        }
                    }
                    ws.append("</row>\n");
                }
                ws.append("  </sheetData>\n</worksheet>\n");
                putZipEntry(zos, "xl/worksheets/sheet" + (sIdx + 1) + ".xml", ws.toString());
            }
        }
    }

    private static void putZipEntry(ZipOutputStream zos, String name, String content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    private static String colRef(int zeroBasedCol) {
        StringBuilder sb = new StringBuilder();
        int n = zeroBasedCol;
        while (n >= 0) {
            sb.insert(0, (char) ('A' + (n % 26)));
            n = (n / 26) - 1;
        }
        return sb.toString();
    }

    private static String escapeXml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    // ── Pure-Java Binary PDF 1.4 Writer ────────────────────────────────────

    /** Writes a standards-compliant multi-page PDF 1.4 file with readable Helvetica text streams. */
    static void writePdfDocument(Path target, List<List<String>> pages) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Integer> offsets = new ArrayList<>();
        writeAscii(out, "%PDF-1.4\n");

        int pageCount = pages.size();
        // Object layout: 1=Catalog, 2=Pages, 3=Font(Helvetica), then per page: (4+2i)=Page, (5+2i)=Contents
        int totalObjs = 3 + pageCount * 2;
        offsets.add(0); // obj 0 free

        // Obj 1: Catalog
        offsets.add(out.size());
        writeAscii(out, "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");

        // Obj 2: Pages
        offsets.add(out.size());
        StringBuilder kids = new StringBuilder();
        for (int i = 0; i < pageCount; i++) {
            if (i > 0) kids.append(' ');
            kids.append(4 + i * 2).append(" 0 R");
        }
        writeAscii(out, "2 0 obj\n<< /Type /Pages /Kids [" + kids + "] /Count " + pageCount + " >>\nendobj\n");

        // Obj 3: Helvetica font
        offsets.add(out.size());
        writeAscii(out, "3 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\nendobj\n");

        // Page + Content stream objects
        for (int i = 0; i < pageCount; i++) {
            int pageObj = 4 + i * 2;
            int contentObj = 5 + i * 2;
            StringBuilder stream = new StringBuilder();
            stream.append("BT\n/F1 11 Tf\n48 750 Td\n15 TL\n");
            for (String line : pages.get(i)) {
                stream.append("(").append(escapePdf(line)).append(") Tj T*\n");
            }
            stream.append("ET\n");
            byte[] streamBytes = stream.toString().getBytes(StandardCharsets.ISO_8859_1);

            offsets.add(out.size());
            writeAscii(out, pageObj + " 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
                    + "/Resources << /Font << /F1 3 0 R >> >> /Contents " + contentObj + " 0 R >>\nendobj\n");

            offsets.add(out.size());
            writeAscii(out, contentObj + " 0 obj\n<< /Length " + streamBytes.length + " >>\nstream\n");
            out.write(streamBytes);
            writeAscii(out, "endstream\nendobj\n");
        }

        int xrefOffset = out.size();
        writeAscii(out, "xref\n0 " + (totalObjs + 1) + "\n");
        writeAscii(out, "0000000000 65535 f \n");
        for (int i = 1; i <= totalObjs; i++) {
            writeAscii(out, String.format(Locale.ROOT, "%010d 00000 n \n", offsets.get(i)));
        }
        writeAscii(out, "trailer\n<< /Size " + (totalObjs + 1) + " /Root 1 0 R >>\nstartxref\n"
                + xrefOffset + "\n%%EOF\n");
        Files.write(target, out.toByteArray());
    }

    private static void writeAscii(ByteArrayOutputStream out, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.ISO_8859_1);
        out.write(bytes, 0, bytes.length);
    }

    private static String escapePdf(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == '(' || c == ')') {
                sb.append('\\').append(c);
            } else if (c >= 32 && c <= 126) {
                sb.append(c);
            } else {
                sb.append(' ');
            }
        }
        return sb.toString();
    }
}
