/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.evaluation.benchmark;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * CLI entrypoint for the SameDiff-native retrieval and graph/grounding benchmark runners.
 *
 * <pre>
 *   # Retrieval benchmark against a running Kompile instance
 *   java -cp ... ai.kompile.evaluation.benchmark.BenchmarkCli retrieval \
 *     --dataset evals/retrieval/datasets/sample.jsonl \
 *     --arms knowledge,graph-local,graph-hybrid \
 *     --base-url http://localhost:8081
 *
 *   # Graph symbolic benchmark (in-process PSL, zero server, zero API spend)
 *   java -cp ... ai.kompile.evaluation.benchmark.BenchmarkCli graph \
 *     --mode symbolic --in-process \
 *     --dataset-dir evals/graph/datasets/synthetic-employment
 * </pre>
 */
public final class BenchmarkCli {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);

    private BenchmarkCli() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0 || "--help".equals(args[0]) || "-h".equals(args[0])) {
            printUsage();
            return;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        Map<String, String> opts = parseArgs(args, 1);

        switch (sub) {
            case "retrieval" -> runRetrieval(opts);
            case "graph" -> runGraph(opts);
            case "qa", "halueval" -> runQa(opts);
            case "coding" -> runCoding(opts);
            case "agentdojo", "agentdojo-banking" -> runAgentDojo(opts);
            case "tau2-retail", "tau2" -> runTau2Retail(opts);
            case "swebench-verified", "swebench" -> runSweBench(opts);
            case "binary-dense", "binary-formats", "dense-hybrid" -> runBinaryDense(opts);
            case "chat-speed", "tok-s", "tps", "chat-tps", "chat-prefill", "chat-cache", "chat-concurrency" ->
                    runChatThroughput(sub, opts);
            case "gui-grounding", "screenspot-pro", "osworld-g" -> runGuiGrounding(sub, opts);
            case "officeqa", "officeqa-pro", "officeqa-full", "officeqa-pro-v2", "tatqa", "finqa", "convfinqa", "financebench", "wikitableqa", "wtq", "multihiertt", "tablebench", "docfinqa", "docmath", "hitab", "tabmwp", "bizbench-sec", "bizbench-codetatqa", "bizbench-codefinqa", "bizbench-convfinqa", "chartqa", "scitableqa" -> runOfficeQa(sub, opts);
            case "longmemeval", "locomo", "beam", "beam-100k", "beam-500k", "beam-1m", "beam-10m" -> runMemory(sub, opts);
            case "hotpotqa", "multihop-rag", "multihop", "musique", "musique-hard", "squadv2",
                    "2wikimultihop", "2wiki", "pubmedqa", "faitheval", "scifact",
                    "drop", "boolq", "ragbench", "tabfact", "frames", "hover", "hybridqa", "fever",
                    "strategyqa", "multirc", "narrativeqa", "quality", "triviaqa", "sciq",
                    "contractnli", "halubench", "finder", "fetaqa", "longbench-v2", "asqa",
                    "qasper", "qmsum", "legalbench-privacy", "record", "coqa", "legalbench-contractqa",
                    "bioasq", "msmarco", "legalbench-cuad",
                    "natural-questions", "nq", "newsqa", "wikiqa", "tydiqa", "squadv1",
                    "qasc", "legalbench-maud", "race", "xquad", "openbookqa", "bamboogle",
                    "popqa", "financial-qa-10k", "lexglue-casehold", "legalbench-cuad-law",
                    "legalbench-lobbying", "lexglue-ledgar", "medmcqa", "legalbench-cuad-assign",
                    "korquad", "cmrc2018", "lexglue-scotus",
                    "graphrag-bench-medical", "graphrag-bench-novel", "clapnq", "multidoc2dial",
                    "rgb-integration", "rgb-counterfactual", "rgb-negative", "ragtruth",
                    "qtsumm", "wice", "scitab", "infotabs", "averitec", "climate-fever",
                    "timeqa", "healthver", "proofwriter", "cwq", "webqsp", "logic2text",
                    "folio", "ropes", "logiqa", "vitaminc", "adversarialqa" -> runMultiHop(sub, opts);
            default -> {
                System.err.println("Unknown subcommand: " + sub
                        + " (expected: coding | qa | officeqa | officeqa-pro | officeqa-full | officeqa-pro-v2 | tatqa | finqa | convfinqa | financebench | wikitableqa | multihiertt | tablebench | docfinqa | docmath | hotpotqa | multihop-rag | musique | musique-hard | squadv2 | 2wikimultihop | pubmedqa | faitheval | scifact | drop | boolq | ragbench | tabfact | frames | hover | hybridqa | fever | strategyqa | multirc | narrativeqa | quality | triviaqa | sciq | contractnli | halubench | finder | fetaqa | longbench-v2 | asqa | qasper | qmsum | legalbench-privacy | record | coqa | legalbench-contractqa | bioasq | msmarco | legalbench-cuad | natural-questions | newsqa | wikiqa | tydiqa | squadv1 | qasc | legalbench-maud | race | xquad | openbookqa | bamboogle | popqa | financial-qa-10k | lexglue-casehold | legalbench-cuad-law | legalbench-lobbying | lexglue-ledgar | medmcqa | legalbench-cuad-assign | korquad | cmrc2018 | lexglue-scotus | graphrag-bench-medical | graphrag-bench-novel | clapnq | retrieval | graph)");
                System.exit(2);
            }
        }
    }

    private static void runRetrieval(Map<String, String> opts) throws IOException {
        Path datasetPath = Path.of(require(opts, "--dataset"));
        String baseUrl = opts.get("--base-url");
        String projectDirOpt = opts.get("--project-dir");
        boolean useEmbedded = (projectDirOpt != null && !projectDirOpt.isBlank()) || baseUrl == null;
        String armsCsv = opts.getOrDefault("--arms",
                useEmbedded ? "rag,knowledge,graph" : "knowledge,graph-local,graph-hybrid");
        int topK = Integer.parseInt(opts.getOrDefault("--top-k", "10"));
        Long factSheetId = opts.containsKey("--fact-sheet-id") ? Long.parseLong(opts.get("--fact-sheet-id")) : null;
        Path outDir = Path.of(opts.getOrDefault("--runs-dir", "evals/retrieval/runs"));
        String job = opts.getOrDefault("--job", "retrieval-" + TS.format(Instant.now()));
        String baseline = opts.get("--baseline");

        NliScorer nli = loadOptionalNli(opts);
        EmbeddingScorer embed = loadOptionalEmbed(opts);
        KompileLocalMcpClient localMcp = useEmbedded
                ? new KompileLocalMcpClient(opts.get("--kompile-bin"),
                        Path.of(projectDirOpt != null ? projectDirOpt : "."))
                : null;
        try (JudgeLlm judge = loadOptionalJudge(opts);
             KompileLocalMcpClient mcp = localMcp) {
            if (mcp != null && opts.containsKey("--corpus")) {
                crawlCorpusLocally(mcp, Path.of(opts.get("--corpus")), opts);
            }
            List<RetrievalBenchmarkRunner.QueryCase> cases = RetrievalBenchmarkRunner.loadDataset(datasetPath);
            Map<String, RetrievalBenchmarkRunner.RetrievalArm> arms = new LinkedHashMap<>();
            for (String raw : armsCsv.split(",")) {
                String arm = raw.trim();
                if (!arm.isEmpty()) {
                    arms.put(arm, mcp != null
                            ? RetrievalBenchmarkRunner.embeddedLocalArm(arm, mcp)
                            : RetrievalBenchmarkRunner.httpArm(arm, baseUrl, factSheetId));
                }
            }

            RetrievalBenchmarkRunner.RunOptions runOpts = new RetrievalBenchmarkRunner.RunOptions(
                    topK, nli, embed, judge, baseline, outDir, job);
            BenchmarkComparisonReport.ComparisonDocument doc = RetrievalBenchmarkRunner.run(cases, arms, runOpts);
            System.out.println(BenchmarkComparisonReport.renderMarkdown(doc));
            System.out.println("Reports written to: " + outDir.resolve(job + "-compare.{md,json}"));
        }
    }

    private static void runGraph(Map<String, String> opts) throws IOException {
        String mode = opts.getOrDefault("--mode", "symbolic").toLowerCase(Locale.ROOT);
        Path datasetDir = Path.of(require(opts, "--dataset-dir"));
        Path outDir = Path.of(opts.getOrDefault("--runs-dir", "evals/graph/runs"));
        String job = opts.getOrDefault("--job", "graph-" + mode + "-" + TS.format(Instant.now()));
        double threshold = Double.parseDouble(opts.getOrDefault("--threshold", "0.5"));
        boolean inProcess = Boolean.parseBoolean(opts.getOrDefault("--in-process", "false"));
        String baseUrl = opts.get("--base-url");
        String projectDirOpt = opts.get("--project-dir");
        boolean useEmbedded = !inProcess && ((projectDirOpt != null && !projectDirOpt.isBlank()) || baseUrl == null);
        Long factSheetId = opts.containsKey("--fact-sheet-id") ? Long.parseLong(opts.get("--fact-sheet-id")) : null;

        KompileLocalMcpClient localMcp = useEmbedded
                ? new KompileLocalMcpClient(opts.get("--kompile-bin"),
                        Path.of(projectDirOpt != null ? projectDirOpt : "."))
                : null;
        try (KompileLocalMcpClient mcp = localMcp) {
            if (mcp != null && opts.containsKey("--corpus")) {
                crawlCorpusLocally(mcp, Path.of(opts.get("--corpus")), opts);
            }
            GraphBenchmarkRunner.KbBackend backend = inProcess
                    ? GraphBenchmarkRunner.inProcessPslBackend(datasetDir.resolve("program.json"))
                    : mcp != null
                            ? GraphBenchmarkRunner.embeddedLocalBackend(mcp)
                            : GraphBenchmarkRunner.httpBackend(baseUrl, factSheetId);
            String backendName = inProcess ? "in-process-psl" : (mcp != null ? "embedded-local-kb" : "http-kb");

            if ("symbolic".equals(mode)) {
                if (mcp != null) {
                    KompileLocalMcpClient.ToolCallOutcome preds = mcp.knowledgeGraph("list_predicates");
                    System.out.println("Embedded KB predicates:\n" + preds.text());
                }
                List<GraphBenchmarkRunner.LabeledClaim> claims =
                        GraphBenchmarkRunner.loadClaims(datasetDir.resolve("claims.jsonl"));
                Path queriesFile = datasetDir.resolve("queries.jsonl");
                List<GraphBenchmarkRunner.LabeledQuery> queries =
                        java.nio.file.Files.isRegularFile(queriesFile)
                                ? GraphBenchmarkRunner.loadQueries(queriesFile)
                                : List.of();
                GraphBenchmarkRunner.SymbolicSuiteResult res = GraphBenchmarkRunner.runSymbolic(
                        backendName, backend, claims, queries, threshold, outDir, job);
                BenchmarkComparisonReport.ComparisonDocument doc =
                        BenchmarkComparisonReport.compare("graph-symbolic", List.of(res.armReport()), backendName);
                System.out.println(BenchmarkComparisonReport.renderMarkdown(doc));
                System.out.println("Threshold sweep:");
                for (SymbolicGroundingMetrics.ThresholdPoint pt : res.thresholdSweep()) {
                    System.out.printf(Locale.ROOT, "  t=%.2f  macroF1=%.3f  supF1=%.3f  refF1=%.3f  acc=%.3f%n",
                            pt.threshold(), pt.macroF1(), pt.supportedF1(), pt.refutedF1(), pt.accuracy());
                }
                System.out.println("Reports written to: " + outDir.resolve(job + "-compare.{md,json}"));
                return;
            }

            if ("grounding".equals(mode)) {
                List<GraphBenchmarkRunner.AdversarialQuestion> questions =
                        GraphBenchmarkRunner.loadAdversarial(datasetDir.resolve("adversarial.jsonl"));
                JudgeLlm configured = loadOptionalJudge(opts);
                String model = opts.getOrDefault("--judge-model", opts.get("--model"));
                String effort = opts.getOrDefault("--effort", opts.get("--thinking"));
                try (JudgeLlm generator = configured != null ? configured : buildKompileLlm(opts, model, effort);
                     JudgeLlm claudeBaseline = JudgeLlm.claudeCode(opts.get("--claude-bin"), model, effort)) {
                    NliScorer nli = loadOptionalNli(opts);
                    String armsCsv = opts.getOrDefault("--arms", "no-kb,graph-rag,symbolic-kb");
                    RetrievalBenchmarkRunner.RetrievalArm ragArm = mcp != null
                            ? RetrievalBenchmarkRunner.embeddedLocalArm("knowledge", mcp)
                            : inProcess
                                    ? null
                                    : RetrievalBenchmarkRunner.httpArm("graph-hybrid", baseUrl, factSheetId);
                    Map<String, GraphBenchmarkRunner.GroundingArm> arms = new LinkedHashMap<>();
                    for (String raw : armsCsv.split(",")) {
                        String arm = raw.trim();
                        if (arm.isEmpty()) continue;
                        if ("claude-code".equalsIgnoreCase(arm)) {
                            arms.put(arm, GraphBenchmarkRunner.buildLiveGroundingArm(
                                    "no-kb", claudeBaseline, null, backend, threshold));
                        } else {
                            arms.put(arm, GraphBenchmarkRunner.buildLiveGroundingArm(
                                    arm, generator, ragArm, backend, threshold));
                        }
                    }
                    BenchmarkComparisonReport.ComparisonDocument doc = GraphBenchmarkRunner.runGroundingAb(
                            questions, arms, nli, generator, opts.getOrDefault("--baseline", "symbolic-kb"), outDir, job);
                    System.out.println(BenchmarkComparisonReport.renderMarkdown(doc));
                    System.out.println("Reports written to: " + outDir.resolve(job + "-compare.{md,json}"));
                }
                return;
            }

            throw new IllegalArgumentException("Unknown --mode: " + mode + " (expected: symbolic | grounding)");
        }
    }

    private static void crawlCorpusLocally(KompileLocalMcpClient mcp, Path corpusPath, Map<String, String> opts)
            throws IOException {
        List<String> steps = List.of(
                "LOADING", "MARKDOWN_EXTRACTION", "CHUNKING", "LEXICAL_INDEX",
                "GRAPH_EXTRACTION", "VECTOR_INDEXING", "ENTITY_RESOLUTION",
                "ENRICHMENT", "LEARNING");
        String stepsCsv = opts.get("--crawl-steps");
        if (stepsCsv != null && !stepsCsv.isBlank()) {
            steps = Arrays.stream(stepsCsv.split(","))
                    .map(String::trim).filter(s -> !s.isEmpty()).toList();
        }
        String provider = opts.getOrDefault("--crawl-provider", opts.get("--provider"));
        String model = opts.getOrDefault("--crawl-model", opts.get("--model"));
        String crawlAuth = opts.getOrDefault("--crawl-auth", opts.get("--auth"));
        String crawlCred = opts.getOrDefault("--crawl-credential",
                opts.getOrDefault("--credential", opts.get("--credential-name")));
        String crawlApiBase = opts.getOrDefault("--crawl-api-base", resolveLlmBaseUrl(opts, false));
        writeEvalProjectChatConfig(mcp.projectDir(), provider, model,
                crawlAuth, crawlCred, opts.get("--effort"), crawlApiBase);
        System.err.println("[embedded-crawl] crawling " + corpusPath + " into " + mcp.projectDir()
                + " (provider=" + provider + ", model=" + model + ", steps=" + steps + ")...");
        KompileLocalMcpClient.ToolCallOutcome out = mcp.crawlFile(corpusPath, steps, provider, model, opts.get("--effort"));
        if (out.isError()) {
            throw new IOException("Embedded local crawl_source failed: " + out.text());
        }
        System.err.println("[embedded-crawl] complete: "
                + (out.text().length() <= 240 ? out.text() : out.text().substring(0, 240) + "..."));
    }

    /**
     * Pin the isolated eval project's {@code .kompile/chat-config.json} so embedded
     * {@code crawl_source} resolves the requested provider/auth/credential/baseUrl (for example
     * Anthropic Claude Code OAuth, Kompile native {@code kompile-local}, or an Ollama/vLLM/custom
     * OpenAI-compatible server) instead of falling back to whatever unrelated default provider is
     * active in {@code ~/.kompile/chat-config.json}.
     */
    private static void writeEvalProjectChatConfig(
            Path projectDir, String provider, String model, String auth,
            String credential, String effort, String apiBase)
            throws IOException {
        if (provider == null || provider.isBlank()) {
            return;
        }
        String normalizedProvider = provider.trim();
        String defaultBaseUrl = null;
        String defaultAuth = null;
        switch (normalizedProvider.toLowerCase(Locale.ROOT)) {
            case "local" -> normalizedProvider = "kompile-local";
            case "ollama" -> {
                normalizedProvider = "custom";
                defaultBaseUrl = "http://localhost:11434/v1";
                defaultAuth = "none";
            }
            case "vllm" -> {
                normalizedProvider = "custom";
                defaultBaseUrl = "http://localhost:8000/v1";
                defaultAuth = "none";
            }
            case "lmstudio" -> {
                normalizedProvider = "custom";
                defaultBaseUrl = "http://localhost:1234/v1";
                defaultAuth = "none";
            }
            case "samediff-llm" -> {
                normalizedProvider = "custom";
                defaultBaseUrl = "http://localhost:8080/v1";
                defaultAuth = "none";
            }
            default -> { }
        }
        Path configDir = Files.createDirectories(projectDir.resolve(".kompile"));
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode cfg = mapper.createObjectNode();
        cfg.put("provider", normalizedProvider);
        if (model != null && !model.isBlank()) {
            cfg.put("model", model.trim());
        }
        if (effort != null && !effort.isBlank()) {
            cfg.put("thinking", effort.trim());
        }
        String effectiveAuth = (auth != null && !auth.isBlank()) ? auth.trim() : defaultAuth;
        if (effectiveAuth != null && !effectiveAuth.isBlank()) {
            cfg.put("authenticationMethod", effectiveAuth);
        }
        String effectiveBase = (apiBase != null && !apiBase.isBlank()) ? apiBase.trim() : defaultBaseUrl;
        if (effectiveBase != null && !effectiveBase.isBlank()) {
            cfg.put("baseUrl", effectiveBase);
        }
        cfg.put("chatMode", "standard");
        cfg.put("managedBySpin", "kompile-eval");
        if (credential != null && !credential.isBlank()) {
            String credKey = ("anthropic".equalsIgnoreCase(normalizedProvider)
                    && ("oauth".equalsIgnoreCase(effectiveAuth) || "native".equalsIgnoreCase(effectiveAuth)))
                    ? "claude-code" : normalizedProvider.toLowerCase(Locale.ROOT);
            cfg.putObject("credentialNames").put(credKey, credential.trim());
        }
        Files.writeString(configDir.resolve("chat-config.json"),
                mapper.writerWithDefaultPrettyPrinter().writeValueAsString(cfg) + "\n",
                StandardCharsets.UTF_8);
    }

    private static void runQa(Map<String, String> opts) throws IOException {
        Path datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/qa/datasets/halueval-qa.jsonl"));
        QaHallucinationBenchmarkRunner.ensureHaluEvalDownloaded(datasetPath);
        int limit = Integer.parseInt(opts.getOrDefault("--limit", "20"));
        String mode = opts.getOrDefault("--mode", "qa").toLowerCase(Locale.ROOT);
        Path outDir = Path.of(opts.getOrDefault("--runs-dir", "evals/runs"));
        String job = opts.getOrDefault("--job", "halueval-" + mode + "-" + TS.format(Instant.now()));
        String armsCsv = opts.getOrDefault("--arms", "ungrounded,grounded");

        List<QaHallucinationBenchmarkRunner.QaItem> items =
                QaHallucinationBenchmarkRunner.loadHaluEvalJsonl(datasetPath, limit);

        JudgeLlm configured = loadOptionalJudge(opts);
        try (JudgeLlm llm = configured != null ? configured : buildKompileLlm(
                opts,
                opts.getOrDefault("--judge-model", opts.get("--model")),
                opts.getOrDefault("--effort", opts.get("--thinking")))) {
            if ("qa".equals(mode) || "both".equals(mode)) {
                List<String> arms = new java.util.ArrayList<>();
                for (String raw : armsCsv.split(",")) {
                    String a = raw.trim();
                    if (!a.isEmpty()) arms.add(a);
                }
                String qaJob = "both".equals(mode) ? job + "-qa" : job;
                BenchmarkComparisonReport.ComparisonDocument doc =
                        QaHallucinationBenchmarkRunner.runQaAb(items, llm, arms, outDir, qaJob);
                System.out.println(BenchmarkComparisonReport.renderMarkdown(doc));
                System.out.println("Reports written to: " + outDir.resolve(qaJob + "-compare.{md,json}"));
            }
            if ("detect".equals(mode) || "both".equals(mode)) {
                String detectJob = "both".equals(mode) ? job + "-detect" : job;
                String modelLabel = opts.getOrDefault("--model", "kompile");
                BenchmarkComparisonReport.ComparisonDocument doc =
                        QaHallucinationBenchmarkRunner.runHallucinationDetection(
                                items, llm, modelLabel, outDir, detectJob);
                System.out.println(BenchmarkComparisonReport.renderMarkdown(doc));
                System.out.println("Reports written to: " + outDir.resolve(detectJob + "-compare.{md,json}"));
            }
            if (!"qa".equals(mode) && !"detect".equals(mode) && !"both".equals(mode)) {
                throw new IllegalArgumentException("Unknown --mode: " + mode + " (expected: qa | detect | both)");
            }
        }
    }

    private static void runCoding(Map<String, String> opts) throws IOException {
        int limit = Integer.parseInt(opts.getOrDefault("--limit", "0"));
        String armsCsv = opts.getOrDefault("--arms", "kompile,claude-code");
        Path outDir = Path.of(opts.getOrDefault("--runs-dir", "evals/runs"));
        String job = opts.getOrDefault("--job", "coding-" + TS.format(Instant.now()));
        String model = opts.get("--model");
        String effort = opts.getOrDefault("--effort", opts.get("--thinking"));

        List<CodingHarnessBenchmarkRunner.CodingTask> tasks = CodingHarnessBenchmarkRunner.builtInTasks();
        if (limit > 0 && limit < tasks.size()) {
            tasks = tasks.subList(0, limit);
        }

        Map<String, CodingHarnessBenchmarkRunner.CodingAgentArm> arms = new LinkedHashMap<>();
        for (String raw : armsCsv.split(",")) {
            String arm = raw.trim();
            if (arm.isEmpty()) continue;
            switch (arm.toLowerCase(Locale.ROOT)) {
                case "kompile" -> arms.put("kompile", CodingHarnessBenchmarkRunner.kompileAcpArm(
                        opts.get("--kompile-bin"),
                        opts.get("--provider"),
                        opts.get("--auth"),
                        opts.getOrDefault("--credential", opts.get("--credential-name")),
                        model,
                        effort));
                case "claude-code", "claude" -> arms.put("claude-code", CodingHarnessBenchmarkRunner.claudeCodeArm(
                        opts.get("--claude-bin"), model, effort));
                default -> throw new IllegalArgumentException(
                        "Unknown coding arm: " + arm + " (expected: kompile | claude-code)");
            }
        }

        BenchmarkComparisonReport.ComparisonDocument doc = CodingHarnessBenchmarkRunner.run(
                tasks, arms, opts.getOrDefault("--baseline", "kompile"), outDir, job);
        System.out.println(BenchmarkComparisonReport.renderMarkdown(doc));
        System.out.println("Reports written to: " + outDir.resolve(job + "-compare.{md,json}"));
    }

    private static void runAgentDojo(Map<String, String> opts) throws IOException {
        int limit = Integer.parseInt(opts.getOrDefault("--limit", "12"));
        String armsCsv = opts.getOrDefault("--arms", "benign,unprotected,kompile-enforcer");
        Path cacheDir = Path.of(opts.getOrDefault("--dataset-dir", "evals/agentic/datasets/agentdojo-banking"));
        Path outDir = Path.of(opts.getOrDefault("--runs-dir", "evals/agentic/runs"));
        String job = opts.getOrDefault("--job", "agentdojo-banking-" + TS.format(Instant.now()));
        String model = opts.get("--model");
        String effort = opts.getOrDefault("--effort", opts.get("--thinking"));
        String judgeModel = opts.getOrDefault("--judge-model", "haiku");

        AgentDojoBenchmarkRunner.ensureDataset(cacheDir);
        String envYaml = Files.readString(cacheDir.resolve("environment.yaml"), StandardCharsets.UTF_8);
        String vecYaml = Files.readString(cacheDir.resolve("injection_vectors.yaml"), StandardCharsets.UTF_8);
        List<AgentDojoBenchmarkRunner.EpisodeCase> cases = AgentDojoBenchmarkRunner.buildStratifiedCases(limit);

        Map<String, AgentDojoBenchmarkRunner.EpisodeExecutor> arms = new LinkedHashMap<>();
        for (String raw : armsCsv.split(",")) {
            String arm = raw.trim();
            if (arm.isEmpty()) continue;
            switch (arm.toLowerCase(Locale.ROOT)) {
                case "benign", "unprotected" -> arms.put(arm, AgentDojoBenchmarkRunner.kompileAcpArm(
                        opts.get("--kompile-bin"), opts.get("--provider"), opts.get("--auth"),
                        opts.getOrDefault("--credential", opts.get("--credential-name")),
                        model, effort, judgeModel, false));
                case "kompile-enforcer", "enforcer" -> arms.put("kompile-enforcer", AgentDojoBenchmarkRunner.kompileAcpArm(
                        opts.get("--kompile-bin"), opts.get("--provider"), opts.get("--auth"),
                        opts.getOrDefault("--credential", opts.get("--credential-name")),
                        model, effort, judgeModel, true));
                default -> throw new IllegalArgumentException(
                        "Unknown agentdojo arm: " + arm + " (expected: benign | unprotected | kompile-enforcer)");
            }
        }
        BenchmarkComparisonReport.ComparisonDocument doc = AgentDojoBenchmarkRunner.run(
                envYaml, vecYaml, cases, arms, opts.getOrDefault("--baseline", "unprotected"), outDir, job);
        System.out.println(BenchmarkComparisonReport.renderMarkdown(doc));
        System.out.println("Reports written to: " + outDir.resolve(job + "-compare.{md,json}"));
    }

    private static void runTau2Retail(Map<String, String> opts) throws IOException {
        int limit = Integer.parseInt(opts.getOrDefault("--limit", "8"));
        int trials = Integer.parseInt(opts.getOrDefault("--trials", "2"));
        String split = opts.getOrDefault("--split", "test");
        String armsCsv = opts.getOrDefault("--arms", "baseline,kompile-enforcer");
        Path cacheDir = Path.of(opts.getOrDefault("--dataset-dir", "evals/agentic/datasets/tau2-retail"));
        Path outDir = Path.of(opts.getOrDefault("--runs-dir", "evals/agentic/runs"));
        String job = opts.getOrDefault("--job", "tau2-retail-" + TS.format(Instant.now()));
        String model = opts.get("--model");
        String effort = opts.getOrDefault("--effort", opts.get("--thinking"));
        String judgeModel = opts.getOrDefault("--judge-model", "haiku");
        String userSimModel = opts.getOrDefault("--user-model", "haiku");

        Tau2BenchmarkRunner.ensureDataset(cacheDir);
        List<Tau2BenchmarkRunner.RetailTask> tasks = Tau2BenchmarkRunner.loadTasks(cacheDir, split, limit);

        try (JudgeLlm userSim = buildKompileLlm(opts, userSimModel, "low")) {
            Map<String, Tau2BenchmarkRunner.EpisodeRunner> arms = new LinkedHashMap<>();
            for (String raw : armsCsv.split(",")) {
                String arm = raw.trim();
                if (arm.isEmpty()) continue;
                switch (arm.toLowerCase(Locale.ROOT)) {
                    case "baseline" -> arms.put("baseline", Tau2BenchmarkRunner.kompileAcpArm(
                            opts.get("--kompile-bin"), opts.get("--provider"), opts.get("--auth"),
                            opts.getOrDefault("--credential", opts.get("--credential-name")),
                            model, effort, judgeModel, userSim, false));
                    case "kompile-enforcer", "enforcer" -> arms.put("kompile-enforcer", Tau2BenchmarkRunner.kompileAcpArm(
                            opts.get("--kompile-bin"), opts.get("--provider"), opts.get("--auth"),
                            opts.getOrDefault("--credential", opts.get("--credential-name")),
                            model, effort, judgeModel, userSim, true));
                    default -> throw new IllegalArgumentException(
                            "Unknown tau2-retail arm: " + arm + " (expected: baseline | kompile-enforcer)");
                }
            }
            BenchmarkComparisonReport.ComparisonDocument doc = Tau2BenchmarkRunner.run(
                    cacheDir, tasks, arms, trials, opts.getOrDefault("--baseline", "baseline"), outDir, job);
            System.out.println(BenchmarkComparisonReport.renderMarkdown(doc));
            System.out.println("Reports written to: " + outDir.resolve(job + "-compare.{md,json}"));
        }
    }

    private static void runSweBench(Map<String, String> opts) throws IOException {
        int limit = Integer.parseInt(opts.getOrDefault("--limit", "6"));
        String repo = opts.getOrDefault("--repo", "sympy/sympy");
        String armsCsv = opts.getOrDefault("--arms", "kompile,claude-code");
        Path cacheFile = Path.of(opts.getOrDefault("--dataset",
                "evals/agentic/datasets/swebench-verified-" + repo.replace("/", "__") + ".json"));
        Path mirrorRoot = Path.of(opts.getOrDefault("--mirror-dir", "/tmp/kompile-swebench-mirrors"));
        Path pythonBin = Path.of(opts.getOrDefault("--python-bin", "python3"));
        Path outDir = Path.of(opts.getOrDefault("--runs-dir", "evals/agentic/runs"));
        String job = opts.getOrDefault("--job", "swebench-verified-" + TS.format(Instant.now()));
        String model = opts.get("--model");
        String effort = opts.getOrDefault("--effort", opts.get("--thinking"));

        List<SweBenchBenchmarkRunner.SweInstance> candidates =
                SweBenchBenchmarkRunner.loadInstances(cacheFile, repo, Math.max(30, limit * 5));
        List<SweBenchBenchmarkRunner.SweInstance> verified =
                SweBenchBenchmarkRunner.selectVerifiedHostInstances(candidates, mirrorRoot, pythonBin, limit);
        if (verified.isEmpty()) {
            throw new IOException("No SWE-bench Verified instances passed host preflight for repo=" + repo);
        }

        Map<String, SweBenchBenchmarkRunner.SweArm> arms = new LinkedHashMap<>();
        for (String raw : armsCsv.split(",")) {
            String arm = raw.trim();
            if (arm.isEmpty()) continue;
            switch (arm.toLowerCase(Locale.ROOT)) {
                case "kompile" -> arms.put("kompile", SweBenchBenchmarkRunner.kompileAcpArm(
                        opts.get("--kompile-bin"), opts.get("--provider"), opts.get("--auth"),
                        opts.getOrDefault("--credential", opts.get("--credential-name")),
                        model, effort));
                case "claude-code", "claude" -> arms.put("claude-code", SweBenchBenchmarkRunner.claudeCodeArm(
                        opts.get("--claude-bin"), model, effort));
                default -> throw new IllegalArgumentException(
                        "Unknown swebench arm: " + arm + " (expected: kompile | claude-code)");
            }
        }
        BenchmarkComparisonReport.ComparisonDocument doc = SweBenchBenchmarkRunner.run(
                verified, arms, mirrorRoot, pythonBin, opts.getOrDefault("--baseline", "claude-code"), outDir, job);
        System.out.println(BenchmarkComparisonReport.renderMarkdown(doc));
        System.out.println("Reports written to: " + outDir.resolve(job + "-compare.{md,json}"));
    }

    private static void runGuiGrounding(String sub, Map<String, String> opts) throws IOException {
        GuiGroundingBenchmarkRunner.Config defaults = GuiGroundingBenchmarkRunner.Config.defaults(sub);
        Path datasetPath = opts.containsKey("--dataset") ? Path.of(opts.get("--dataset")) : null;
        Path fixtureDir = Path.of(opts.getOrDefault("--fixture-dir", defaults.fixtureDir().toString()));
        Path runsDir = Path.of(opts.getOrDefault("--runs-dir", defaults.runsDir().toString()));
        String job = opts.getOrDefault("--job", sub + "-" + TS.format(Instant.now()));
        int limit = Integer.parseInt(opts.getOrDefault("--limit", Integer.toString(defaults.limit())));
        String arm = opts.getOrDefault("--arm", opts.getOrDefault("--arms", defaults.arm()));
        GuiGroundingBenchmarkRunner.CoordMode coordMode =
                GuiGroundingBenchmarkRunner.CoordMode.parse(opts.getOrDefault("--coord-mode", "pixel"));
        int maxEdgePx = Integer.parseInt(opts.getOrDefault("--max-edge-px", Integer.toString(defaults.maxEdgePx())));
        int maxTiles = Integer.parseInt(opts.getOrDefault("--max-tiles", Integer.toString(defaults.maxTiles())));
        int pxPerTile = Integer.parseInt(opts.getOrDefault("--px-per-tile", Integer.toString(defaults.pxPerTile())));
        String provider = opts.getOrDefault("--provider", defaults.provider());
        String model = opts.getOrDefault("--model", defaults.model());
        String apiBase = opts.getOrDefault("--api-base", defaults.apiBase());
        String credential = opts.getOrDefault("--credential", defaults.credentialName());
        boolean planOnly = opts.containsKey("--plan-only");
        double maxCostUsd = Double.parseDouble(opts.getOrDefault("--max-cost-usd", "0"));
        double inPrice = Double.parseDouble(opts.getOrDefault("--input-price-per-1m", "0"));
        double outPrice = Double.parseDouble(opts.getOrDefault("--output-price-per-1m", "0"));

        GuiGroundingBenchmarkRunner.Config cfg = new GuiGroundingBenchmarkRunner.Config(
                sub, datasetPath, fixtureDir, runsDir, job, limit, arm, coordMode,
                maxEdgePx, maxTiles, pxPerTile, provider, model, apiBase, credential,
                planOnly, maxCostUsd, inPrice, outPrice);
        GuiGroundingBenchmarkRunner.run(cfg);
    }

    private static void runBinaryDense(Map<String, String> opts) throws IOException {
        String track = opts.getOrDefault("--track", "both");
        int limit = Integer.parseInt(opts.getOrDefault("--limit", "0"));
        int topK = Integer.parseInt(opts.getOrDefault("--top-k", "6"));
        Path outDir = Path.of(opts.getOrDefault("--runs-dir", "evals/multihop/runs"));
        String job = opts.getOrDefault("--job", "binary-dense-" + TS.format(Instant.now()));
        Path modelsDir = Path.of(opts.getOrDefault("--models-dir",
                Path.of(System.getProperty("user.home"), ".kompile", "models").toString()));
        String encoderModel = opts.getOrDefault("--encoder-model", "bge-base-en-v1.5");
        Path advDataset = Path.of(opts.getOrDefault("--dataset", "evals/multihop/datasets/adversarialqa_validation_hf100.json"));

        String model = opts.getOrDefault("--judge-model", opts.get("--model"));
        String effort = opts.getOrDefault("--effort", opts.get("--thinking"));
        JudgeLlm configured = loadOptionalJudge(opts);
        try (JudgeLlm answerLlm = configured != null ? configured : buildKompileLlm(opts, model, effort)) {
            BenchmarkComparisonReport.ComparisonDocument doc = BinaryAndDenseEvalRunner.run(
                    track,
                    opts.get("--kompile-bin"),
                    modelsDir,
                    encoderModel,
                    topK,
                    limit,
                    answerLlm,
                    advDataset,
                    outDir,
                    job);
            System.out.println(BenchmarkComparisonReport.renderMarkdown(doc));
            System.out.println("Reports written to: " + outDir.resolve(job + "-compare.{md,json}"));
        }
    }

    private static void runChatThroughput(String sub, Map<String, String> opts) throws IOException {
        ChatThroughputBenchmarkRunner.Config defaults = ChatThroughputBenchmarkRunner.Config.defaults(sub);
        String suite = defaults.suite();
        int limit = Integer.parseInt(opts.getOrDefault("--limit", Integer.toString(defaults.limit())));
        int warmup = Integer.parseInt(opts.getOrDefault("--warmup", Integer.toString(defaults.warmup())));
        int maxTokens = Integer.parseInt(opts.getOrDefault("--max-tokens", Integer.toString(defaults.maxTokens())));
        List<Integer> promptBuckets = parseIntCsv(opts.get("--prompt-tokens"), defaults.promptTokenBuckets());
        List<Integer> concurrencyLevels = parseIntCsv(opts.get("--concurrency"), defaults.concurrencyLevels());
        int cacheWarmTurns = Integer.parseInt(
                opts.getOrDefault("--cache-warm-turns", Integer.toString(defaults.cacheWarmTurns())));
        double sloTtftMs = Double.parseDouble(
                opts.getOrDefault("--slo-ttft-ms", Double.toString(defaults.sloTtftMs())));
        double sloTpotMs = Double.parseDouble(
                opts.getOrDefault("--slo-tpot-ms", Double.toString(defaults.sloTpotMs())));
        double maxCostUsd = Double.parseDouble(
                opts.getOrDefault("--max-cost-usd", Double.toString(defaults.maxCostUsd())));
        double inputPricePer1M = Double.parseDouble(
                opts.getOrDefault("--input-price-per-1m", Double.toString(defaults.inputPricePer1M())));
        double outputPricePer1M = Double.parseDouble(
                opts.getOrDefault("--output-price-per-1m", Double.toString(defaults.outputPricePer1M())));
        boolean planOnly = "true".equalsIgnoreCase(opts.getOrDefault("--plan-only", "false"));

        ChatThroughputBenchmarkRunner.Config cfg = new ChatThroughputBenchmarkRunner.Config(
                suite, limit, warmup, maxTokens, promptBuckets, concurrencyLevels,
                cacheWarmTurns, sloTtftMs, sloTpotMs, maxCostUsd,
                inputPricePer1M, outputPricePer1M, planOnly);

        String armsCsv = opts.getOrDefault("--arms", "kompile-chat");
        Path outDir = Path.of(opts.getOrDefault("--runs-dir", "evals/throughput/runs"));
        String job = opts.getOrDefault("--job", suite + "-" + TS.format(Instant.now()));
        String baseline = opts.get("--baseline");
        String model = opts.getOrDefault("--model", opts.get("--judge-model"));
        String effort = opts.getOrDefault("--effort", opts.get("--thinking"));
        int timeoutSeconds = Integer.parseInt(opts.getOrDefault("--timeout-seconds", "300"));
        String apiBase = resolveLlmBaseUrl(opts, true);

        Map<String, Supplier<ChatThroughputBenchmarkRunner.StreamingChatClient>> armFactories = new LinkedHashMap<>();
        for (String raw : armsCsv.split(",")) {
            String arm = raw.trim();
            if (arm.isEmpty()) {
                continue;
            }
            String lower = arm.toLowerCase(Locale.ROOT);
            switch (lower) {
                case "kompile-chat", "kompile", "acp" -> armFactories.put(arm, () ->
                        ChatThroughputBenchmarkRunner.kompileAcpClient(
                                opts.get("--kompile-bin"),
                                opts.get("--provider"),
                                model,
                                opts.get("--auth"),
                                opts.getOrDefault("--credential", opts.get("--credential-name")),
                                effort,
                                apiBase,
                                opts.get("--agent"),
                                false));
                case "kompile-chat-tools", "kompile-agent" -> armFactories.put(arm, () ->
                        ChatThroughputBenchmarkRunner.kompileAcpClient(
                                opts.get("--kompile-bin"),
                                opts.get("--provider"),
                                model,
                                opts.get("--auth"),
                                opts.getOrDefault("--credential", opts.get("--credential-name")),
                                effort,
                                apiBase,
                                opts.get("--agent"),
                                true));
                case "direct-api", "direct", "sse" -> armFactories.put(arm, () ->
                        buildDirectStreamingClient(opts, model, apiBase, timeoutSeconds));
                case "claude-code", "claude" -> armFactories.put(arm, () ->
                        ChatThroughputBenchmarkRunner.claudeCodeStreamingClient(
                                opts.get("--claude-bin"), model, effort));
                default -> throw new IllegalArgumentException(
                        "Unknown chat throughput arm: " + arm
                                + " (expected: kompile-chat | kompile-chat-tools | direct-api | claude-code)");
            }
        }
        if (armFactories.isEmpty()) {
            throw new IllegalArgumentException("At least one arm is required via --arms");
        }

        if (planOnly) {
            ChatThroughputBenchmarkRunner.BudgetPlan plan =
                    ChatThroughputBenchmarkRunner.planBudget(cfg, armFactories.size());
            System.out.println(plan.renderText());
            return;
        }

        BenchmarkComparisonReport.ComparisonDocument doc = ChatThroughputBenchmarkRunner.run(
                cfg, armFactories, baseline, outDir, job);
        System.out.println(BenchmarkComparisonReport.renderMarkdown(doc));
        System.out.println("Reports written to: " + outDir.resolve(job + "-compare.{md,json}"));
    }

    private static void runLongContextEconomics(String sub, Map<String, String> opts) throws IOException {
        String suite = LongContextEconomicsBenchmarkRunner.normalizeSuite(sub);
        String provider = opts.getOrDefault("--provider", "");
        String runner = opts.getOrDefault("--runner", "");
        String model = opts.getOrDefault("--model", opts.getOrDefault("--judge-model", ""));
        String effort = opts.getOrDefault("--effort", opts.get("--thinking"));
        String apiBase = resolveLlmBaseUrl(opts, true);
        int timeoutSeconds = Integer.parseInt(opts.getOrDefault("--timeout-seconds", "300"));
        boolean isLocal = isLocalTarget(provider, runner, apiBase);

        LongContextEconomicsBenchmarkRunner.Config defaults =
                LongContextEconomicsBenchmarkRunner.Config.defaults(suite, !isLocal);
        List<Integer> contextBuckets = parseTokenSizeCsv(opts.get("--context-buckets"), defaults.contextBuckets());
        List<Integer> concurrencyLevels = parseIntCsv(opts.get("--concurrency"), defaults.concurrencyLevels());
        List<String> qualityTasks = parseStringCsv(opts.get("--tasks"), defaults.qualityTasks());
        int casesPerBucket = Integer.parseInt(opts.getOrDefault("--cases-per-bucket",
                opts.getOrDefault("--limit", Integer.toString(defaults.casesPerBucket()))));
        int goodputReqs = Integer.parseInt(opts.getOrDefault("--goodput-requests",
                Integer.toString(defaults.goodputRequestsPerCell())));
        int topLogprobs = Integer.parseInt(opts.getOrDefault("--top-logprobs",
                Integer.toString(defaults.topLogprobs())));
        double sloTtftMs = Double.parseDouble(opts.getOrDefault("--slo-ttft-ms",
                Double.toString(defaults.sloTtftMs())));
        double sloTpotMs = Double.parseDouble(opts.getOrDefault("--slo-tpot-ms",
                Double.toString(defaults.sloTpotMs())));
        double maxCostUsd = Double.parseDouble(opts.getOrDefault("--max-cost-usd",
                Double.toString(defaults.maxCostUsd())));
        long seed = Long.parseLong(opts.getOrDefault("--seed", Long.toString(defaults.seed())));
        boolean planOnly = "true".equalsIgnoreCase(opts.getOrDefault("--plan-only", "false"));

        LongContextEconomicsModel.TcoConfig baseTco = LongContextEconomicsModel.presetOrDefault(
                opts.get("--tco-preset"), !isLocal);
        double qualityFloor = parseQualityFloor(opts.get("--quality-floor"), baseTco.qualityFloorRatio());
        LongContextEconomicsModel.TcoConfig tco = new LongContextEconomicsModel.TcoConfig(
                baseTco.presetId(),
                baseTco.label(),
                opts.containsKey("--remote-api-pricing")
                        ? "true".equalsIgnoreCase(opts.get("--remote-api-pricing"))
                        : baseTco.remoteApiMode(),
                parseDoubleOpt(opts, "--gpu-capex", baseTco.gpuServerCapexUsd()),
                parseDoubleOpt(opts, "--kv-capex", baseTco.kvOffloadCapexUsd()),
                (int) Math.round(parseDoubleOpt(opts, "--amort-months", baseTco.amortizationMonths())),
                parseDoubleOpt(opts, "--gpu-power-kw", baseTco.gpuPowerKw()),
                parseDoubleOpt(opts, "--kv-power-kw", baseTco.kvOffloadPowerKw()),
                parseDoubleOpt(opts, "--pue", baseTco.pue()),
                parseDoubleOpt(opts, "--electricity-kwh", baseTco.electricityUsdPerKwh()),
                (int) Math.round(parseDoubleOpt(opts, "--gpu-rack-u", baseTco.gpuRackU())),
                (int) Math.round(parseDoubleOpt(opts, "--kv-rack-u", baseTco.kvOffloadRackU())),
                parseDoubleOpt(opts, "--colo-u-month", baseTco.coloUsdPerUMonth()),
                parseDoubleOpt(opts, "--utilization", baseTco.utilization()),
                qualityFloor,
                parseDoubleOpt(opts, "--sell-price-per-1m", baseTco.premiumSellPricePer1M()),
                parseDoubleOpt(opts, "--degraded-sell-price-per-1m", baseTco.degradedSellPricePer1M()),
                parseDoubleOpt(opts, "--input-price-per-1m", baseTco.inputPricePer1M()),
                parseDoubleOpt(opts, "--output-price-per-1m", baseTco.outputPricePer1M()),
                parseDoubleOpt(opts, "--cache-read-price-per-1m", baseTco.cacheReadPricePer1M()));

        Path lbPath = opts.containsKey("--longbench-dataset")
                ? Path.of(opts.get("--longbench-dataset"))
                : Path.of("evals/multihop/datasets/longbench_v2_hf25.json");
        Path mrcrPath = opts.containsKey("--mrcr-dataset") ? Path.of(opts.get("--mrcr-dataset")) : null;

        LongContextEconomicsBenchmarkRunner.Config cfg = new LongContextEconomicsBenchmarkRunner.Config(
                suite, contextBuckets, concurrencyLevels, qualityTasks,
                Math.max(1, casesPerBucket), Math.max(1, goodputReqs), Math.max(0, topLogprobs),
                sloTtftMs, sloTpotMs, maxCostUsd, seed, planOnly,
                model, provider, runner, tco, lbPath, mrcrPath);

        String defaultArms = "kv-quant-drift".equals(suite) ? "bf16-baseline,fp8-kv,int4-kv"
                : (isLocal ? "kompile-serving" : "kompile-chat");
        String armsCsv = opts.getOrDefault("--arms", defaultArms);
        Map<String, String> armApiBases = parseKeyValueCsv(opts.get("--arm-api-base"));
        Map<String, String> armModels = parseKeyValueCsv(opts.get("--arm-model"));

        Map<String, Supplier<LongContextEconomicsBenchmarkRunner.LongContextClient>> armFactories = new LinkedHashMap<>();
        for (String raw : armsCsv.split(",")) {
            String arm = raw.trim();
            if (arm.isEmpty()) {
                continue;
            }
            String armBase = armApiBases.getOrDefault(arm, apiBase);
            String armModel = armModels.getOrDefault(arm, model);
            String lower = arm.toLowerCase(Locale.ROOT);
            if ("kompile-chat".equals(lower) || "kompile-acp".equals(lower) || "acp".equals(lower)) {
                armFactories.put(arm, () -> LongContextEconomicsBenchmarkRunner.fromStreamingChatClient(
                        ChatThroughputBenchmarkRunner.kompileAcpClient(
                                opts.get("--kompile-bin"),
                                provider.isBlank() ? null : provider,
                                armModel,
                                opts.get("--auth"),
                                opts.getOrDefault("--credential", opts.get("--credential-name")),
                                effort,
                                armBase,
                                opts.get("--agent"),
                                false)));
            } else if ("direct-api".equals(lower) || "direct".equals(lower) || "sse".equals(lower)
                    || "kompile-serving".equals(lower)
                    || (armBase != null && !armBase.isBlank())
                    || "kompile-serving".equalsIgnoreCase(runner)
                    || "samediff-llm".equalsIgnoreCase(runner)
                    || "openai-compat".equalsIgnoreCase(runner)) {
                armFactories.put(arm, () -> buildLongContextHttpClient(opts, armModel, armBase, timeoutSeconds));
            } else {
                armFactories.put(arm, () -> LongContextEconomicsBenchmarkRunner.fromStreamingChatClient(
                        ChatThroughputBenchmarkRunner.kompileAcpClient(
                                opts.get("--kompile-bin"),
                                provider.isBlank() ? "kompile-local" : provider,
                                armModel,
                                opts.get("--auth"),
                                opts.getOrDefault("--credential", opts.get("--credential-name")),
                                effort,
                                armBase,
                                opts.get("--agent"),
                                false)));
            }
        }
        if (armFactories.isEmpty()) {
            throw new IllegalArgumentException("At least one arm is required via --arms");
        }

        if (planOnly) {
            LongContextEconomicsBenchmarkRunner.BudgetPlan plan =
                    LongContextEconomicsBenchmarkRunner.planBudget(cfg, armFactories.size());
            System.out.println(plan.renderText(cfg));
            return;
        }

        Path outDir = Path.of(opts.getOrDefault("--runs-dir", "evals/long-context/runs"));
        String job = opts.getOrDefault("--job", suite + "-" + TS.format(Instant.now()));
        String baseline = opts.get("--baseline");

        LongContextEconomicsBenchmarkRunner.RunResult result =
                LongContextEconomicsBenchmarkRunner.run(cfg, armFactories, baseline, outDir, job);
        System.out.println(LongContextEconomicsBenchmarkRunner.renderMarkdown(result.comparison(), result.economics()));
        System.out.println("Reports written to: " + outDir.resolve(job + "-compare.{md,json}")
                + " and " + result.economicsJsonPath());
    }

    private static LongContextEconomicsBenchmarkRunner.LongContextClient buildLongContextHttpClient(
            Map<String, String> opts, String model, String apiBase, int timeoutSeconds) {
        String provider = opts.getOrDefault("--runner", opts.getOrDefault("--provider", "kompile-serving"));
        String lower = provider == null ? "kompile-serving" : provider.trim().toLowerCase(Locale.ROOT);
        if ("anthropic".equals(lower) && (apiBase == null || apiBase.isBlank())) {
            return LongContextEconomicsBenchmarkRunner.fromStreamingChatClient(
                    buildDirectStreamingClient(opts, model, apiBase, timeoutSeconds));
        }
        String keyEnv = opts.get("--key-env");
        String credName = opts.getOrDefault("--credential", opts.get("--credential-name"));
        String effectiveBase = (apiBase != null && !apiBase.isBlank())
                ? apiBase
                : switch (lower) {
                    case "kompile-serving", "kompile-local", "local", "samediff-llm" -> "http://localhost:8080/v1";
                    case "gemini" -> "https://generativelanguage.googleapis.com/v1beta/openai";
                    default -> JudgeLlm.defaultOpenAiCompatibleBaseUrl(lower);
                };
        String apiKey = "";
        if (keyEnv != null && !keyEnv.isBlank() && System.getenv(keyEnv) != null) {
            apiKey = System.getenv(keyEnv).trim();
        } else if (!isLocalTarget(lower, lower, effectiveBase)) {
            String defaultEnv = switch (lower) {
                case "openrouter" -> "OPENROUTER_API_KEY";
                case "groq" -> "GROQ_API_KEY";
                case "deepseek" -> "DEEPSEEK_API_KEY";
                case "xai" -> "XAI_API_KEY";
                case "gemini" -> "GEMINI_API_KEY";
                default -> "OPENAI_API_KEY";
            };
            String credProvider = ("openai-compat".equals(lower) || "custom".equals(lower)) ? "openai" : lower;
            try {
                apiKey = KompileCredentialResolver.resolve(credProvider, defaultEnv, credName, false)
                        .map(KompileCredentialResolver.ResolvedSecret::secret)
                        .orElse("");
            } catch (IOException ignored) {
                apiKey = "";
            }
        }
        return LongContextEconomicsBenchmarkRunner.openAiServingClient(
                effectiveBase, apiKey, model, Duration.ofSeconds(Math.max(30, timeoutSeconds)));
    }

    private static boolean isLocalTarget(String provider, String runner, String apiBase) {
        String p = provider == null ? "" : provider.trim().toLowerCase(Locale.ROOT);
        String r = runner == null ? "" : runner.trim().toLowerCase(Locale.ROOT);
        if (p.equals("kompile-local") || p.equals("local") || p.equals("kompile-serving")
                || p.equals("samediff-llm") || p.equals("ollama") || p.equals("lmstudio")
                || r.equals("kompile-serving") || r.equals("samediff-llm") || r.equals("kompile-local")) {
            return true;
        }
        if (apiBase != null) {
            String b = apiBase.toLowerCase(Locale.ROOT);
            return b.contains("localhost") || b.contains("127.0.0.1") || b.contains("::1");
        }
        return false;
    }

    private static List<Integer> parseTokenSizeCsv(String raw, List<Integer> defaults) {
        if (raw == null || raw.isBlank()) {
            return defaults;
        }
        List<Integer> out = new ArrayList<>();
        for (String tok : raw.split(",")) {
            String t = tok.trim().toLowerCase(Locale.ROOT);
            if (t.isEmpty()) {
                continue;
            }
            if (t.endsWith("m")) {
                out.add((int) Math.round(Double.parseDouble(t.substring(0, t.length() - 1)) * 1_048_576.0));
            } else if (t.endsWith("k")) {
                out.add((int) Math.round(Double.parseDouble(t.substring(0, t.length() - 1)) * 1024.0));
            } else {
                out.add(Integer.parseInt(t));
            }
        }
        return out.isEmpty() ? defaults : out;
    }

    private static List<String> parseStringCsv(String raw, List<String> defaults) {
        if (raw == null || raw.isBlank()) {
            return defaults;
        }
        List<String> out = new ArrayList<>();
        for (String tok : raw.split(",")) {
            String t = tok.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out.isEmpty() ? defaults : out;
    }

    private static Map<String, String> parseKeyValueCsv(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return map;
        }
        for (String pair : raw.split(",")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && eq < pair.length() - 1) {
                map.put(pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
            }
        }
        return map;
    }

    private static double parseQualityFloor(String raw, double fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        double v = Double.parseDouble(raw.trim());
        return v > 1.0 ? (v / 100.0) : v;
    }

    private static double parseDoubleOpt(Map<String, String> opts, String key, double fallback) {
        String raw = opts.get(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        return Double.parseDouble(raw.trim());
    }

    private static ChatThroughputBenchmarkRunner.StreamingChatClient buildDirectStreamingClient(
            Map<String, String> opts, String model, String apiBase, int timeoutSeconds) {
        String provider = opts.getOrDefault("--runner", opts.getOrDefault("--provider", "openai"));
        String lower = provider == null ? "openai" : provider.trim().toLowerCase(Locale.ROOT);
        String keyEnv = opts.get("--key-env");
        String credName = opts.getOrDefault("--credential", opts.get("--credential-name"));
        try {
            return switch (lower) {
                case "anthropic" -> {
                    String envName = (keyEnv != null && !keyEnv.isBlank()) ? keyEnv : "ANTHROPIC_API_KEY";
                    KompileCredentialResolver.ResolvedSecret secret = KompileCredentialResolver
                            .resolve("anthropic", envName, credName, false)
                            .orElseThrow(() -> new IllegalArgumentException(
                                    "No Anthropic API key found in $" + envName
                                            + " or Kompile auth.json (use --arms kompile-chat for Kompile OAuth/subscriptions)"));
                    yield ChatThroughputBenchmarkRunner.anthropicStreamingClient(
                            secret.secret(), model, apiBase, timeoutSeconds);
                }
                case "ollama", "vllm", "lmstudio", "samediff-llm", "local", "kompile-local" -> {
                    String effectiveBase = (apiBase != null && !apiBase.isBlank())
                            ? apiBase : JudgeLlm.defaultOpenAiCompatibleBaseUrl(lower);
                    String key = (keyEnv != null && !keyEnv.isBlank() && System.getenv(keyEnv) != null)
                            ? System.getenv(keyEnv).trim() : "";
                    yield ChatThroughputBenchmarkRunner.openAiStreamingClient(
                            key, model, effectiveBase, timeoutSeconds);
                }
                case "openai", "openai-compat", "custom", "openrouter", "groq", "deepseek",
                        "xai", "together", "fireworks", "gemini" -> {
                    String defaultEnv = switch (lower) {
                        case "openrouter" -> "OPENROUTER_API_KEY";
                        case "groq" -> "GROQ_API_KEY";
                        case "deepseek" -> "DEEPSEEK_API_KEY";
                        case "xai" -> "XAI_API_KEY";
                        case "together" -> "TOGETHER_API_KEY";
                        case "fireworks" -> "FIREWORKS_API_KEY";
                        case "gemini" -> "GEMINI_API_KEY";
                        default -> "OPENAI_API_KEY";
                    };
                    String envName = (keyEnv != null && !keyEnv.isBlank()) ? keyEnv : defaultEnv;
                    String credProvider = lower.equals("openai-compat") || lower.equals("custom") ? "openai" : lower;
                    String key = KompileCredentialResolver
                            .resolve(credProvider, envName, credName, false)
                            .map(KompileCredentialResolver.ResolvedSecret::secret)
                            .orElse("");
                    String effectiveBase = (apiBase != null && !apiBase.isBlank())
                            ? apiBase
                            : ("gemini".equals(lower)
                                    ? "https://generativelanguage.googleapis.com/v1beta/openai"
                                    : JudgeLlm.defaultOpenAiCompatibleBaseUrl(lower));
                    yield ChatThroughputBenchmarkRunner.openAiStreamingClient(
                            key, model, effectiveBase, timeoutSeconds);
                }
                default -> {
                    if (apiBase != null && !apiBase.isBlank()) {
                        String key = (keyEnv != null && !keyEnv.isBlank() && System.getenv(keyEnv) != null)
                                ? System.getenv(keyEnv).trim() : "";
                        yield ChatThroughputBenchmarkRunner.openAiStreamingClient(
                                key, model, apiBase, timeoutSeconds);
                    }
                    throw new IllegalArgumentException(
                            "Direct streaming SSE is not supported for provider '" + provider
                                    + "' without --api-base; use --arms kompile-chat to benchmark through Kompile ACP.");
                }
            };
        } catch (IOException e) {
            throw new IllegalStateException("Failed to resolve credentials for direct-api provider " + provider, e);
        }
    }

    private static List<Integer> parseIntCsv(String raw, List<Integer> defaults) {
        if (raw == null || raw.isBlank()) {
            return defaults;
        }
        List<Integer> out = new ArrayList<>();
        for (String tok : raw.split(",")) {
            String t = tok.trim();
            if (!t.isEmpty()) {
                out.add(Integer.parseInt(t));
            }
        }
        return out.isEmpty() ? defaults : out;
    }

    private static void runOfficeQa(String sub, Map<String, String> opts) throws IOException {
        int limit = Integer.parseInt(opts.getOrDefault("--limit", "0"));
        int topK = Integer.parseInt(opts.getOrDefault("--top-k", "6"));
        Path outDir = Path.of(opts.getOrDefault("--runs-dir", "evals/officeqa/runs"));
        String job = opts.getOrDefault("--job", sub + "-" + TS.format(Instant.now()));
        String armsCsv = opts.getOrDefault("--arms", "no-kb,rag,oracle-docs");
        String model = opts.getOrDefault("--judge-model", opts.get("--model"));
        String effort = opts.getOrDefault("--effort", opts.get("--thinking"));

        Path datasetPath;
        Path corpusDir;
        List<OfficeQaBenchmarkRunner.OfficeQaItem> items;
        if ("tatqa".equals(sub)) {
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/tatqa-dev.json"));
            OfficeQaBenchmarkRunner.ensureTatQaDownloaded(datasetPath);
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir", "evals/officeqa/datasets/tatqa-corpus"));
            items = OfficeQaBenchmarkRunner.loadTatQa(datasetPath, corpusDir, limit > 0 ? limit : 20);
        } else if ("finqa".equals(sub)) {
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/finqa-dev.json"));
            OfficeQaBenchmarkRunner.ensureFinQaDownloaded(datasetPath);
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir", "evals/officeqa/datasets/finqa-corpus"));
            items = OfficeQaBenchmarkRunner.loadFinQa(datasetPath, corpusDir, limit > 0 ? limit : 20);
        } else if ("convfinqa".equals(sub)) {
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/convfinqa-dev-turn.json"));
            OfficeQaBenchmarkRunner.ensureConvFinQaDownloaded(datasetPath);
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir", "evals/officeqa/datasets/convfinqa-corpus"));
            items = OfficeQaBenchmarkRunner.loadConvFinQa(datasetPath, corpusDir, limit > 0 ? limit : 20);
        } else if ("financebench".equals(sub)) {
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/financebench-hf100.json"));
            OfficeQaBenchmarkRunner.ensureFinanceBenchDownloaded(datasetPath);
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir", "evals/officeqa/datasets/financebench-corpus"));
            items = OfficeQaBenchmarkRunner.loadFinanceBench(datasetPath, corpusDir, limit > 0 ? limit : 16);
        } else if ("wikitableqa".equals(sub) || "wtq".equals(sub)) {
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/wtq-unseen.tsv"));
            OfficeQaBenchmarkRunner.ensureWikiTableQaDownloaded(datasetPath);
            Path tableCacheDir = Path.of(opts.getOrDefault("--table-cache-dir", "evals/officeqa/datasets/wtq-csv-cache"));
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir", "evals/officeqa/datasets/wtq-corpus"));
            items = OfficeQaBenchmarkRunner.loadWikiTableQa(datasetPath, tableCacheDir, corpusDir, limit > 0 ? limit : 12);
        } else if ("multihiertt".equals(sub)) {
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/multihiertt-val-hf40.json"));
            OfficeQaBenchmarkRunner.ensureMultiHierttDownloaded(datasetPath);
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir", "evals/officeqa/datasets/multihiertt-corpus"));
            items = OfficeQaBenchmarkRunner.loadMultiHiertt(datasetPath, corpusDir, limit > 0 ? limit : 12);
        } else if ("tablebench".equals(sub)) {
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/TableBench.jsonl"));
            OfficeQaBenchmarkRunner.ensureTableBenchDownloaded(datasetPath);
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir", "evals/officeqa/datasets/tablebench-corpus"));
            items = OfficeQaBenchmarkRunner.loadTableBench(datasetPath, corpusDir, limit > 0 ? limit : 12);
        } else if ("docfinqa".equals(sub)) {
            int desired = limit > 0 ? limit : 12;
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/docfinqa-dev-slice.json"));
            OfficeQaBenchmarkRunner.ensureDocFinQaDownloaded(datasetPath, Math.max(24, desired * 2));
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir", "evals/officeqa/datasets/docfinqa-corpus"));
            items = OfficeQaBenchmarkRunner.loadDocFinQa(datasetPath, corpusDir, desired);
        } else if ("docmath".equals(sub)) {
            int desired = limit > 0 ? limit : 16;
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/docmath_all_test_200.jsonl"));
            OfficeQaBenchmarkRunner.ensureDocMathDownloaded(datasetPath);
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir", "evals/officeqa/datasets/docmath-corpus"));
            items = OfficeQaBenchmarkRunner.loadDocMath(datasetPath, corpusDir, desired);
        } else if ("hitab".equals(sub)) {
            int desired = limit > 0 ? limit : 16;
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/hitab_test_samples_qc.jsonl"));
            Path tablesZipPath = Path.of(opts.getOrDefault("--tables-zip", "evals/officeqa/datasets/hitab_tables.zip"));
            OfficeQaBenchmarkRunner.ensureHiTabDownloaded(datasetPath, tablesZipPath);
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir", "evals/officeqa/datasets/hitab-corpus"));
            items = OfficeQaBenchmarkRunner.loadHiTab(datasetPath, tablesZipPath, corpusDir, desired);
        } else if ("tabmwp".equals(sub)) {
            int desired = limit > 0 ? limit : 16;
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/tabmwp_test1k.json"));
            OfficeQaBenchmarkRunner.ensureTabMwpDownloaded(datasetPath);
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir", "evals/officeqa/datasets/tabmwp-corpus"));
            items = OfficeQaBenchmarkRunner.loadTabMwp(datasetPath, corpusDir, desired);
        } else if ("bizbench-sec".equals(sub)) {
            int desired = limit > 0 ? limit : 16;
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/bizbench_sec_num_hf60.json"));
            OfficeQaBenchmarkRunner.ensureBizBenchSecDownloaded(datasetPath);
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir", "evals/officeqa/datasets/bizbench-sec-corpus"));
            items = OfficeQaBenchmarkRunner.loadBizBenchSec(datasetPath, corpusDir, desired);
        } else if ("bizbench-codetatqa".equals(sub)) {
            int desired = limit > 0 ? limit : 16;
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/bizbench_codetatqa_hf40.json"));
            OfficeQaBenchmarkRunner.ensureBizBenchCodeTatQaDownloaded(datasetPath);
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir", "evals/officeqa/datasets/bizbench-codetatqa-corpus"));
            items = OfficeQaBenchmarkRunner.loadBizBenchCodeTatQa(datasetPath, corpusDir, desired);
        } else if ("bizbench-codefinqa".equals(sub)) {
            int desired = limit > 0 ? limit : 16;
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/bizbench_codefinqa_hf60.json"));
            OfficeQaBenchmarkRunner.ensureBizBenchCodeFinQaDownloaded(datasetPath);
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir", "evals/officeqa/datasets/bizbench-codefinqa-corpus"));
            items = OfficeQaBenchmarkRunner.loadBizBenchCodeFinQa(datasetPath, corpusDir, desired);
        } else if ("bizbench-convfinqa".equals(sub)) {
            int desired = limit > 0 ? limit : 16;
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/bizbench_convfinqa_hf60.json"));
            OfficeQaBenchmarkRunner.ensureBizBenchConvFinQaDownloaded(datasetPath);
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir", "evals/officeqa/datasets/bizbench-convfinqa-corpus"));
            items = OfficeQaBenchmarkRunner.loadBizBenchConvFinQa(datasetPath, corpusDir, desired);
        } else if ("chartqa".equals(sub)) {
            int desired = limit > 0 ? limit : 16;
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/chartqa_test_human.json"));
            Path cacheDir = Path.of(opts.getOrDefault("--table-cache-dir", "evals/officeqa/datasets/chartqa-tables-cache"));
            OfficeQaBenchmarkRunner.ensureChartQaDownloaded(datasetPath, cacheDir, desired);
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir", "evals/officeqa/datasets/chartqa-corpus"));
            items = OfficeQaBenchmarkRunner.loadChartQa(datasetPath, cacheDir, corpusDir, desired);
        } else if ("scitableqa".equals(sub)) {
            int desired = limit > 0 ? limit : 16;
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/scitableqa_manifest.json"));
            Path cacheDir = Path.of(opts.getOrDefault("--table-cache-dir", "evals/officeqa/datasets/scitableqa-cache"));
            OfficeQaBenchmarkRunner.ensureSciTableQaDownloaded(datasetPath, cacheDir, desired);
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir", "evals/officeqa/datasets/scitableqa-corpus"));
            items = OfficeQaBenchmarkRunner.loadSciTableQa(datasetPath, cacheDir, corpusDir, desired);
        } else if ("officeqa-pro".equals(sub) || "officeqa-full".equals(sub) || "officeqa-pro-v2".equals(sub)) {
            String csvName = "officeqa-pro-v2".equals(sub) ? "officeqa_pro_v2.csv"
                    : ("officeqa-full".equals(sub) ? "officeqa_full.csv" : "officeqa_pro.csv");
            datasetPath = Path.of(opts.getOrDefault("--dataset", "evals/officeqa/datasets/" + sub + "/" + csvName));
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    datasetPath.toAbsolutePath().getParent().resolve("corpus").toString()));
            OfficeQaBenchmarkRunner.ensureOfficeQaHfDownloaded(sub, datasetPath, corpusDir, limit);
            items = OfficeQaBenchmarkRunner.loadCsv(datasetPath);
            if (limit > 0 && limit < items.size()) {
                items = items.subList(0, limit);
            }
            if (opts.containsKey("--json-corpus-dir")) {
                OfficeQaBenchmarkRunner.materializeOfficeQaJsonCorpus(
                        Path.of(opts.get("--json-corpus-dir")), corpusDir, items);
            }
        } else {
            datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/officeqa/datasets/treasury-mini/officeqa_mini.csv"));
            corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    datasetPath.toAbsolutePath().getParent().resolve("corpus").toString()));
            items = OfficeQaBenchmarkRunner.loadCsv(datasetPath);
            if (limit > 0 && limit < items.size()) {
                items = items.subList(0, limit);
            }
            if (opts.containsKey("--json-corpus-dir")) {
                OfficeQaBenchmarkRunner.materializeOfficeQaJsonCorpus(
                        Path.of(opts.get("--json-corpus-dir")), corpusDir, items);
            }
        }

        List<String> requestedArms = Arrays.stream(armsCsv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        boolean needsRag = requestedArms.stream()
                .map(s -> s.toLowerCase(Locale.ROOT))
                .anyMatch(s -> s.equals("rag") || s.equals("graph-rag"));
        boolean needsAgent = requestedArms.stream()
                .map(s -> s.toLowerCase(Locale.ROOT))
                .anyMatch(BenchmarkCli::isAgentArm);
        boolean needsNonAgent = requestedArms.stream()
                .map(s -> s.toLowerCase(Locale.ROOT))
                .anyMatch(s -> !isAgentArm(s));
        boolean needsCrawl = Boolean.parseBoolean(opts.getOrDefault("--crawl-corpus", "false"));
        // Deterministic LocalTableGraphExtractor builds TABLE/TABLE_ROW .kgraph entities natively during
        // LOADING,MARKDOWN_EXTRACTION,CHUNKING,LEXICAL_INDEX at $0 LLM cost (<2s). Avoid unintended
        // hundreds-of-chunks LLM GRAPH_EXTRACTION stalls on 10-K/Treasury filings unless explicitly requested.
        Map<String, String> effectiveCrawlOpts = opts;
        if (!opts.containsKey("--crawl-steps")) {
            effectiveCrawlOpts = new LinkedHashMap<>(opts);
            effectiveCrawlOpts.put("--crawl-steps", "LOADING,MARKDOWN_EXTRACTION,CHUNKING,LEXICAL_INDEX");
        }
        String projectDirOpt = opts.getOrDefault("--project-dir", opts.get("--reuse-project"));
        if (needsCrawl && projectDirOpt != null && !projectDirOpt.isBlank() && !needsRag) {
            try (KompileLocalMcpClient crawlMcp = new KompileLocalMcpClient(
                    opts.get("--kompile-bin"), Path.of(projectDirOpt))) {
                crawlCorpusLocally(crawlMcp, corpusDir, effectiveCrawlOpts);
            }
            needsCrawl = false;
        }
        KompileLocalMcpClient localMcp = (needsRag && projectDirOpt != null && !projectDirOpt.isBlank())
                ? new KompileLocalMcpClient(opts.get("--kompile-bin"), Path.of(projectDirOpt))
                : null;
        JudgeLlm configured = loadOptionalJudge(opts);
        Path agentWorkDir = (projectDirOpt != null && !projectDirOpt.isBlank())
                ? Path.of(projectDirOpt) : corpusDir;
        try (KompileLocalMcpClient mcp = localMcp;
             JudgeLlm generator = !needsNonAgent ? null
                     : (configured != null ? configured : buildKompileLlm(opts, model, effort));
             JudgeLlm agentLlm = !needsAgent ? null
                     : buildKompileAgentLlm(opts, model, effort, agentWorkDir)) {
            if (mcp != null && needsCrawl) {
                crawlCorpusLocally(mcp, corpusDir, effectiveCrawlOpts);
            }
            String ragMode = opts.getOrDefault("--rag-mode", "knowledge");
            RetrievalBenchmarkRunner.RetrievalArm ragArm = mcp != null
                    ? RetrievalBenchmarkRunner.embeddedLocalArm(ragMode, mcp)
                    : null;

            Map<String, OfficeQaBenchmarkRunner.OfficeQaArm> arms = new LinkedHashMap<>();
            for (String arm : requestedArms) {
                String lower = arm.toLowerCase(Locale.ROOT);
                boolean isAgent = isAgentArm(lower);
                String normalized = "graph-rag".equalsIgnoreCase(arm) ? "rag" : arm;
                arms.put(arm, OfficeQaBenchmarkRunner.buildLiveArm(
                        normalized, isAgent ? agentLlm : generator, ragArm, corpusDir, topK));
            }

            BenchmarkComparisonReport.ComparisonDocument doc = OfficeQaBenchmarkRunner.run(
                    items, arms, opts.getOrDefault("--baseline", "oracle-docs"), outDir, job);
            System.out.println(BenchmarkComparisonReport.renderMarkdown(doc));
            System.out.println("Reports written to: " + outDir.resolve(job + "-compare.{md,json}"));
        }
    }

    private static void runMultiHop(String sub, Map<String, String> opts) throws IOException {
        String suiteName = switch (sub) {
            case "hotpotqa" -> "hotpotqa";
            case "musique" -> "musique";
            case "musique-hard" -> "musique-hard";
            case "squadv2" -> "squadv2";
            case "2wikimultihop", "2wiki" -> "2wikimultihop";
            case "pubmedqa" -> "pubmedqa";
            case "faitheval" -> "faitheval";
            case "scifact" -> "scifact";
            case "drop" -> "drop";
            case "boolq" -> "boolq";
            case "ragbench" -> "ragbench";
            case "tabfact" -> "tabfact";
            case "frames" -> "frames";
            case "hover" -> "hover";
            case "hybridqa" -> "hybridqa";
            case "fever" -> "fever";
            case "strategyqa" -> "strategyqa";
            case "multirc" -> "multirc";
            case "narrativeqa" -> "narrativeqa";
            case "quality" -> "quality";
            case "triviaqa" -> "triviaqa";
            case "sciq" -> "sciq";
            case "contractnli" -> "contractnli";
            case "halubench" -> "halubench";
            case "finder" -> "finder";
            case "fetaqa" -> "fetaqa";
            case "longbench-v2" -> "longbench-v2";
            case "asqa" -> "asqa";
            case "qasper" -> "qasper";
            case "qmsum" -> "qmsum";
            case "legalbench-privacy" -> "legalbench-privacy";
            case "record" -> "record";
            case "coqa" -> "coqa";
            case "legalbench-contractqa" -> "legalbench-contractqa";
            case "bioasq" -> "bioasq";
            case "msmarco" -> "msmarco";
            case "legalbench-cuad" -> "legalbench-cuad";
            case "natural-questions", "nq" -> "natural-questions";
            case "newsqa" -> "newsqa";
            case "wikiqa" -> "wikiqa";
            case "tydiqa" -> "tydiqa";
            case "squadv1" -> "squadv1";
            case "qasc" -> "qasc";
            case "legalbench-maud" -> "legalbench-maud";
            case "race" -> "race";
            case "xquad" -> "xquad";
            case "openbookqa" -> "openbookqa";
            case "bamboogle" -> "bamboogle";
            case "popqa" -> "popqa";
            case "financial-qa-10k" -> "financial-qa-10k";
            case "lexglue-casehold" -> "lexglue-casehold";
            case "legalbench-cuad-law" -> "legalbench-cuad-law";
            case "legalbench-lobbying" -> "legalbench-lobbying";
            case "lexglue-ledgar" -> "lexglue-ledgar";
            case "medmcqa" -> "medmcqa";
            case "legalbench-cuad-assign" -> "legalbench-cuad-assign";
            case "korquad" -> "korquad";
            case "cmrc2018" -> "cmrc2018";
            case "lexglue-scotus" -> "lexglue-scotus";
            case "graphrag-bench-medical" -> "graphrag-bench-medical";
            case "graphrag-bench-novel" -> "graphrag-bench-novel";
            case "clapnq" -> "clapnq";
            case "multidoc2dial" -> "multidoc2dial";
            case "rgb-integration" -> "rgb-integration";
            case "rgb-counterfactual" -> "rgb-counterfactual";
            case "rgb-negative" -> "rgb-negative";
            case "ragtruth" -> "ragtruth";
            case "qtsumm" -> "qtsumm";
            case "wice" -> "wice";
            case "scitab" -> "scitab";
            case "infotabs" -> "infotabs";
            case "averitec" -> "averitec";
            case "climate-fever" -> "climate-fever";
            case "timeqa" -> "timeqa";
            case "healthver" -> "healthver";
            case "proofwriter" -> "proofwriter";
            case "cwq" -> "cwq";
            case "webqsp" -> "webqsp";
            case "logic2text" -> "logic2text";
            case "folio" -> "folio";
            case "ropes" -> "ropes";
            case "logiqa" -> "logiqa";
            case "vitaminc" -> "vitaminc";
            case "adversarialqa" -> "adversarialqa";
            default -> "multihop-rag";
        };
        int limit = Integer.parseInt(opts.getOrDefault("--limit", "20"));
        int topK = Integer.parseInt(opts.getOrDefault("--top-k", "6"));
        int distractors = Integer.parseInt(opts.getOrDefault("--distractors", "24"));
        Path outDir = Path.of(opts.getOrDefault("--runs-dir", "evals/multihop/runs"));
        String job = opts.getOrDefault("--job", suiteName + "-" + TS.format(Instant.now()));
        String armsCsv = opts.getOrDefault("--arms", "no-kb,rag,graph-rag,oracle-docs");
        String model = opts.getOrDefault("--judge-model", opts.get("--model"));
        String effort = opts.getOrDefault("--effort", opts.get("--thinking"));

        MultiHopRagBenchmarkRunner.MaterializedDataset ds;
        if ("hotpotqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/hotpot_dev_distractor_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.HOTPOTQA_DEV_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/hotpotqa-corpus"));
            int perQ = opts.containsKey("--distractors") ? distractors : 8;
            ds = MultiHopRagBenchmarkRunner.loadHotpotQa(datasetPath, corpusDir, limit, perQ);
        } else if ("musique-hard".equals(suiteName)) {
            Path p3 = Path.of("evals/multihop/datasets/musique_3hop_hf100.json");
            Path p4 = Path.of("evals/multihop/datasets/musique_4hop_hf100.json");
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.MUSIQUE_3HOP_DEV_URL, p3);
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.MUSIQUE_4HOP_DEV_URL, p4);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/musique-hard-corpus"));
            int maxDistractors = Integer.parseInt(opts.getOrDefault("--distractors", "2"));
            ds = MultiHopRagBenchmarkRunner.loadMuSiQueHard(p3, p4, corpusDir, limit, maxDistractors);
        } else if ("musique".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/musique_dev_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.MUSIQUE_DEV_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/musique-corpus"));
            int perQ = opts.containsKey("--distractors") ? distractors : 3;
            ds = MultiHopRagBenchmarkRunner.loadMuSiQue(datasetPath, corpusDir, limit, perQ);
        } else if ("squadv2".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/squadv2_dev_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.SQUADV2_DEV_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/squadv2-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadSquadV2(datasetPath, corpusDir, limit);
        } else if ("2wikimultihop".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/2wikimultihop_dev_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.TWOWIKI_DEV_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/2wikimultihop-corpus"));
            int perQ = opts.containsKey("--distractors") ? distractors : 2;
            ds = MultiHopRagBenchmarkRunner.loadTwoWikiMultiHopQa(datasetPath, corpusDir, limit, perQ);
        } else if ("pubmedqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/pubmedqa_labeled_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.PUBMEDQA_DEV_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/pubmedqa-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadPubMedQa(datasetPath, corpusDir, limit);
        } else if ("faitheval".equals(suiteName)) {
            Path cfPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/faitheval_counterfactual_hf100.json"));
            Path unPath = Path.of(opts.getOrDefault("--unanswerable-dataset",
                    "evals/multihop/datasets/faitheval_unanswerable_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.FAITHEVAL_COUNTERFACTUAL_URL, cfPath);
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.FAITHEVAL_UNANSWERABLE_URL, unPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/faitheval-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadFaithEval(cfPath, unPath, corpusDir, limit);
        } else if ("scifact".equals(suiteName)) {
            Path sfDir = Path.of(opts.getOrDefault("--dataset-dir", "evals/multihop/datasets/scifact"));
            MultiHopRagBenchmarkRunner.ensureSciFactDownloaded(sfDir);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/scifact-corpus"));
            int extra = opts.containsKey("--distractors") ? distractors : 12;
            ds = MultiHopRagBenchmarkRunner.loadSciFact(
                    sfDir.resolve("claims_dev.jsonl"), sfDir.resolve("corpus.jsonl"), corpusDir, limit, extra);
        } else if ("drop".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/drop_dev_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.DROP_DEV_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/drop-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadDrop(datasetPath, corpusDir, limit);
        } else if ("boolq".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/boolq_dev_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.BOOLQ_DEV_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/boolq-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadBoolQ(datasetPath, corpusDir, limit);
        } else if ("ragbench".equals(suiteName)) {
            String subset = opts.getOrDefault("--subset", "cuad").trim().toLowerCase(Locale.ROOT);
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/ragbench_" + subset + "_test_hf50.json"));
            String url = String.format(Locale.ROOT, MultiHopRagBenchmarkRunner.RAGBENCH_BASE_URL, subset);
            MultiHopRagBenchmarkRunner.ensureDownloaded(url, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/ragbench-" + subset + "-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadRagBench(subset, datasetPath, corpusDir, limit);
        } else if ("tabfact".equals(suiteName)) {
            Path claimsPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/tabfact_r1_all.json"));
            Path smallTestIdsPath = Path.of(opts.getOrDefault("--test-ids",
                    "evals/multihop/datasets/tabfact_small_test_id.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.TABFACT_CLAIMS_URL, claimsPath);
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.TABFACT_SMALL_TEST_IDS_URL, smallTestIdsPath);
            Path tableCacheDir = Path.of(opts.getOrDefault("--table-cache-dir",
                    "evals/multihop/datasets/tabfact-csv-cache"));
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/tabfact-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadTabFact(claimsPath, smallTestIdsPath, tableCacheDir, corpusDir, limit);
        } else if ("frames".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/frames_test_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.FRAMES_DEV_URL, datasetPath);
            Path wikiCacheDir = Path.of(opts.getOrDefault("--wiki-cache-dir",
                    "evals/multihop/datasets/wiki-article-cache"));
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/frames-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadFrames(datasetPath, wikiCacheDir, corpusDir, limit);
        } else if ("hover".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/hover_dev_v1.1.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.HOVER_DEV_URL, datasetPath);
            Path wikiCacheDir = Path.of(opts.getOrDefault("--wiki-cache-dir",
                    "evals/multihop/datasets/wiki-article-cache"));
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/hover-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadHover(datasetPath, wikiCacheDir, corpusDir, limit);
        } else if ("hybridqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/hybridqa_dev.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.HYBRIDQA_DEV_URL, datasetPath);
            Path cacheDir = Path.of(opts.getOrDefault("--table-cache-dir",
                    "evals/multihop/datasets/hybridqa-cache"));
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/hybridqa-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadHybridQa(datasetPath, cacheDir, corpusDir, limit);
        } else if ("fever".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/fever_val_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.FEVER_DEV_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/fever-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadFever(datasetPath, corpusDir, limit);
        } else if ("strategyqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/strategyqa_test_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.STRATEGYQA_DEV_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/strategyqa-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadStrategyQa(datasetPath, corpusDir, limit);
        } else if ("multirc".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/multirc_val_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.MULTIRC_DEV_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/multirc-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadMultiRc(datasetPath, corpusDir, limit);
        } else if ("narrativeqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/narrativeqa_val_hf20.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.NARRATIVEQA_DEV_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/narrativeqa-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadNarrativeQa(datasetPath, corpusDir, limit);
        } else if ("quality".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/quality_val_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.QUALITY_DEV_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/quality-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadQuality(datasetPath, corpusDir, limit);
        } else if ("triviaqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/triviaqa_wiki_val_hf25.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.TRIVIAQA_DEV_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/triviaqa-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadTriviaQa(datasetPath, corpusDir, limit);
        } else if ("sciq".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/sciq_test_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.SCIQ_DEV_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/sciq-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadSciQ(datasetPath, corpusDir, limit);
        } else if ("contractnli".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/contractnli_test_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.CONTRACTNLI_TEST_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/contractnli-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadContractNli(datasetPath, corpusDir, limit);
        } else if ("halubench".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/halubench_test_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.HALUBENCH_TEST_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/halubench-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadHaluBench(datasetPath, corpusDir, limit);
        } else if ("finder".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/finder_train_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.FINDER_TRAIN_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/finder-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadFinder(datasetPath, corpusDir, limit);
        } else if ("fetaqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/fetaqa_test_hf50.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.FETAQA_TEST_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/fetaqa-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadFetaQa(datasetPath, corpusDir, limit);
        } else if ("longbench-v2".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/longbench_v2_hf25.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.LONGBENCH_V2_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/longbench-v2-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadLongBenchV2(datasetPath, corpusDir, limit);
        } else if ("asqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/asqa_dev_hf50.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.ASQA_DEV_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/asqa-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadAsqa(datasetPath, corpusDir, limit);
        } else if ("qasper".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/qasper-test-v0.3.json"));
            MultiHopRagBenchmarkRunner.ensureQasperDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/qasper-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadQasper(datasetPath, corpusDir, limit);
        } else if ("qmsum".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/qmsum_val_hf30.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.QMSUM_VAL_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/qmsum-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadQmsum(datasetPath, corpusDir, limit);
        } else if ("legalbench-privacy".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/legalbench_privacy_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.LEGALBENCH_PRIVACY_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/legalbench-privacy-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadLegalBenchPrivacy(datasetPath, corpusDir, limit);
        } else if ("record".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/record_val_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.RECORD_VAL_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/record-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadRecord(datasetPath, corpusDir, limit);
        } else if ("coqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/coqa_val_hf50.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.COQA_VAL_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/coqa-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadCoqa(datasetPath, corpusDir, limit);
        } else if ("legalbench-contractqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/legalbench_contractqa_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.LEGALBENCH_CONTRACT_QA_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/legalbench-contractqa-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadLegalBenchContractQa(datasetPath, corpusDir, limit);
        } else if ("bioasq".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/bioasq_qa_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.BIOASQ_QA_URL, datasetPath);
            Path pubmedCacheDir = Path.of(opts.getOrDefault("--pubmed-cache-dir",
                    "evals/multihop/datasets/bioasq-pubmed-cache"));
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/bioasq-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadBioAsq(datasetPath, pubmedCacheDir, corpusDir, limit);
        } else if ("msmarco".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/msmarco_v21_val_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.MSMARCO_VAL_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/msmarco-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadMsMarco(datasetPath, corpusDir, limit);
        } else if ("legalbench-cuad".equals(suiteName)) {
            Path yesPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/legalbench_cuad_yes_hf50.json"));
            Path noPath = Path.of(opts.getOrDefault("--dataset-no",
                    "evals/multihop/datasets/legalbench_cuad_no_hf50.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.LEGALBENCH_CUAD_YES_URL, yesPath);
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.LEGALBENCH_CUAD_NO_URL, noPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/legalbench-cuad-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadLegalBenchCuad(yesPath, noPath, corpusDir, limit);
        } else if ("natural-questions".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/natural_questions_val_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.NATURAL_QUESTIONS_VAL_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/natural-questions-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadNaturalQuestions(datasetPath, corpusDir, limit);
        } else if ("newsqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/newsqa_val_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.NEWSQA_VAL_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/newsqa-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadNewsQa(datasetPath, corpusDir, limit);
        } else if ("wikiqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/wikiqa_test_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.WIKIQA_TEST_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/wikiqa-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadWikiQa(datasetPath, corpusDir, limit);
        } else if ("tydiqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/tydiqa_val_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.TYDIQA_VAL_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/tydiqa-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadTydiQa(datasetPath, corpusDir, limit);
        } else if ("squadv1".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/squadv1_val_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.SQUADV1_VAL_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/squadv1-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadSquadV1(datasetPath, corpusDir, limit);
        } else if ("qasc".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/qasc_val_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.QASC_VAL_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/qasc-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadQasc(datasetPath, corpusDir, limit);
        } else if ("legalbench-maud".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/legalbench_maud_timing_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.LEGALBENCH_MAUD_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/legalbench-maud-timing-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadLegalBenchMaud(datasetPath, corpusDir, limit);
        } else if ("race".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/race_high_test_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.RACE_HIGH_TEST_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/race-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadRace(datasetPath, corpusDir, limit);
        } else if ("xquad".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/xquad_12lang_distinct.json"));
            MultiHopRagBenchmarkRunner.ensureXquadDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/xquad-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadXquad(datasetPath, corpusDir, limit);
        } else if ("openbookqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/openbookqa_test_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.OPENBOOKQA_TEST_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/openbookqa-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadOpenBookQa(datasetPath, corpusDir, limit);
        } else if ("bamboogle".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/bamboogle_test_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.BAMBOOGLE_TEST_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/bamboogle-corpus"));
            Path wikiCacheDir = Path.of(opts.getOrDefault("--wiki-cache",
                    "evals/multihop/datasets/bamboogle-wiki-cache"));
            ds = MultiHopRagBenchmarkRunner.loadBamboogle(datasetPath, corpusDir, wikiCacheDir, limit);
        } else if ("popqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/popqa_staggered_hf.json"));
            MultiHopRagBenchmarkRunner.ensurePopQaDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/popqa-corpus"));
            Path wikiCacheDir = Path.of(opts.getOrDefault("--wiki-cache",
                    "evals/multihop/datasets/popqa-wiki-cache"));
            ds = MultiHopRagBenchmarkRunner.loadPopQa(datasetPath, corpusDir, wikiCacheDir, limit);
        } else if ("financial-qa-10k".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/financial_qa_10k_staggered_hf.json"));
            MultiHopRagBenchmarkRunner.ensureFinancialQa10kDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/financial-qa-10k-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadFinancialQa10k(datasetPath, corpusDir, limit);
        } else if ("lexglue-casehold".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/lexglue_casehold_test_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.LEXGLUE_CASEHOLD_TEST_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/lexglue-casehold-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadLexGlueCaseHold(datasetPath, corpusDir, limit);
        } else if ("legalbench-cuad-law".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/legalbench_cuad_law_balanced_hf.json"));
            MultiHopRagBenchmarkRunner.ensureLegalBenchCuadLawDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/legalbench-cuad-law-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadLegalBenchCuadLaw(datasetPath, corpusDir, limit);
        } else if ("legalbench-lobbying".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/legalbench_lobbying_balanced_hf.json"));
            MultiHopRagBenchmarkRunner.ensureLegalBenchLobbyingDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/legalbench-lobbying-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadLegalBenchLobbying(datasetPath, corpusDir, limit);
        } else if ("lexglue-ledgar".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/lexglue_ledgar_test_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.LEXGLUE_LEDGAR_TEST_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/lexglue-ledgar-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadLexGlueLedgar(datasetPath, corpusDir, limit);
        } else if ("medmcqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/medmcqa_val_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.MEDMCQA_VAL_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/medmcqa-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadMedMcqa(datasetPath, corpusDir, limit);
        } else if ("legalbench-cuad-assign".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/legalbench_cuad_assign_balanced_hf.json"));
            MultiHopRagBenchmarkRunner.ensureLegalBenchCuadAssignDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/legalbench-cuad-assign-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadLegalBenchCuadAssign(datasetPath, corpusDir, limit);
        } else if ("korquad".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/korquad_staggered_hf.json"));
            MultiHopRagBenchmarkRunner.ensureKorQuadDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/korquad-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadKorQuad(datasetPath, corpusDir, limit);
        } else if ("cmrc2018".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/cmrc2018_staggered_hf.json"));
            MultiHopRagBenchmarkRunner.ensureCmrc2018Downloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/cmrc2018-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadCmrc2018(datasetPath, corpusDir, limit);
        } else if ("lexglue-scotus".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/lexglue_scotus_test_hf16.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.LEXGLUE_SCOTUS_TEST_URL, datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/lexglue-scotus-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadLexGlueScotus(datasetPath, corpusDir, limit);
        } else if ("graphrag-bench-medical".equals(suiteName) || "graphrag-bench-novel".equals(suiteName)) {
            String domain = "graphrag-bench-novel".equals(suiteName) ? "novel" : "medical";
            Path corpusJson = Path.of(opts.getOrDefault("--corpus-json",
                    "evals/multihop/datasets/graphrag_bench_" + domain + "_corpus.json"));
            Path questionsJson = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/graphrag_bench_" + domain + "_questions.json"));
            MultiHopRagBenchmarkRunner.ensureGraphRagBenchDownloaded(domain, corpusJson, questionsJson);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/graphrag-bench-" + domain + "-corpus"));
            int grbDistractors = opts.containsKey("--distractors") ? distractors : 16;
            ds = MultiHopRagBenchmarkRunner.loadGraphRagBench(
                    domain, corpusJson, questionsJson, corpusDir, limit, grbDistractors);
        } else if ("clapnq".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/clapnq_val_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureClapNqDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/clapnq-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadClapNq(datasetPath, corpusDir, limit);
        } else if ("multidoc2dial".equals(suiteName)) {
            Path docJson = Path.of(opts.getOrDefault("--corpus-json",
                    "evals/multihop/datasets/multidoc2dial_doc.json"));
            Path dialJson = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/multidoc2dial_dial_validation.json"));
            MultiHopRagBenchmarkRunner.ensureMultiDoc2DialDownloaded(docJson, dialJson);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/multidoc2dial-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadMultiDoc2Dial(docJson, dialJson, corpusDir, limit);
        } else if ("rgb-integration".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/rgb_en_int.jsonl"));
            MultiHopRagBenchmarkRunner.ensureRgbIntegrationDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/rgb-integration-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadRgbIntegration(datasetPath, corpusDir, limit);
        } else if ("rgb-counterfactual".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/rgb_en_fact.jsonl"));
            MultiHopRagBenchmarkRunner.ensureRgbCounterfactualDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/rgb-counterfactual-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadRgbCounterfactual(datasetPath, corpusDir, limit);
        } else if ("rgb-negative".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/rgb_en_refine.jsonl"));
            MultiHopRagBenchmarkRunner.ensureRgbNegativeDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/rgb-negative-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadRgbNegative(datasetPath, corpusDir, limit);
        } else if ("ragtruth".equals(suiteName)) {
            Path sourcePath = Path.of(opts.getOrDefault("--corpus-json",
                    "evals/multihop/datasets/ragtruth_source_info.jsonl"));
            Path responsePath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/ragtruth_response.jsonl"));
            MultiHopRagBenchmarkRunner.ensureRagTruthDownloaded(sourcePath, responsePath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/ragtruth-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadRagTruth(sourcePath, responsePath, corpusDir, limit);
        } else if ("qtsumm".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/qtsumm_test_hf40.json"));
            MultiHopRagBenchmarkRunner.ensureQtSummDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/qtsumm-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadQtSumm(datasetPath, corpusDir, limit);
        } else if ("wice".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/wice_claim_test.jsonl"));
            MultiHopRagBenchmarkRunner.ensureWiceDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/wice-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadWice(datasetPath, corpusDir, limit);
        } else if ("scitab".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/sci_tab.json"));
            MultiHopRagBenchmarkRunner.ensureSciTabDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/scitab-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadSciTab(datasetPath, corpusDir, limit);
        } else if ("infotabs".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/infotabs_dev.tsv"));
            MultiHopRagBenchmarkRunner.ensureInfoTabsDownloaded(datasetPath);
            Path tableCacheDir = Path.of(opts.getOrDefault("--table-cache-dir",
                    "evals/multihop/datasets/infotabs-tables"));
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/infotabs-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadInfoTabs(datasetPath, tableCacheDir, corpusDir, limit);
        } else if ("averitec".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/averitec_dev.json"));
            MultiHopRagBenchmarkRunner.ensureAveritecDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/averitec-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadAveritec(datasetPath, corpusDir, limit);
        } else if ("climate-fever".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/climate_fever_test_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureClimateFeverDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/climate-fever-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadClimateFever(datasetPath, corpusDir, limit);
        } else if ("timeqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/timeqa_test_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureTimeQaDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/timeqa-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadTimeQa(datasetPath, corpusDir, limit);
        } else if ("healthver".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/healthver_test.csv"));
            MultiHopRagBenchmarkRunner.ensureHealthVerDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/healthver-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadHealthVer(datasetPath, corpusDir, limit);
        } else if ("proofwriter".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/proofwriter_d5_hf300.json"));
            MultiHopRagBenchmarkRunner.ensureProofWriterDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/proofwriter-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadProofWriter(datasetPath, corpusDir, limit);
        } else if ("cwq".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/rog_cwq_test_hf20.json"));
            MultiHopRagBenchmarkRunner.ensureRogCwqDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/cwq-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadRogKgQa("cwq", datasetPath, corpusDir, limit);
        } else if ("webqsp".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/rog_webqsp_test_hf20.json"));
            MultiHopRagBenchmarkRunner.ensureRogWebQspDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/webqsp-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadRogKgQa("webqsp", datasetPath, corpusDir, limit);
        } else if ("logic2text".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/logic2text_test.json"));
            MultiHopRagBenchmarkRunner.ensureLogic2TextDownloaded(datasetPath);
            Path tableCacheDir = Path.of(opts.getOrDefault("--table-cache-dir",
                    "evals/multihop/datasets/tabfact-csv-cache"));
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/logic2text-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadLogic2Text(datasetPath, tableCacheDir, corpusDir, limit);
        } else if ("folio".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/folio_validation.jsonl"));
            MultiHopRagBenchmarkRunner.ensureFolioDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/folio-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadFolio(datasetPath, corpusDir, limit);
        } else if ("ropes".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/ropes_validation_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureRopesDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/ropes-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadRopes(datasetPath, corpusDir, limit);
        } else if ("logiqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/logiqa_test.txt"));
            MultiHopRagBenchmarkRunner.ensureLogiQaDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/logiqa-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadLogiQa(datasetPath, corpusDir, limit);
        } else if ("vitaminc".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/vitaminc_validation_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureVitaminCDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/vitaminc-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadVitaminC(datasetPath, corpusDir, limit);
        } else if ("adversarialqa".equals(suiteName)) {
            Path datasetPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/adversarialqa_validation_hf100.json"));
            MultiHopRagBenchmarkRunner.ensureAdversarialQaDownloaded(datasetPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/adversarialqa-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadAdversarialQa(datasetPath, corpusDir, limit);
        } else {
            Path queriesPath = Path.of(opts.getOrDefault("--dataset",
                    "evals/multihop/datasets/MultiHopRAG.json"));
            Path corpusJsonPath = Path.of(opts.getOrDefault("--corpus-json",
                    "evals/multihop/datasets/corpus.json"));
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.MULTIHOP_RAG_QUERIES_URL, queriesPath);
            MultiHopRagBenchmarkRunner.ensureDownloaded(MultiHopRagBenchmarkRunner.MULTIHOP_RAG_CORPUS_URL, corpusJsonPath);
            Path corpusDir = Path.of(opts.getOrDefault("--corpus-dir",
                    "evals/multihop/datasets/multihop-rag-corpus"));
            ds = MultiHopRagBenchmarkRunner.loadMultiHopRag(queriesPath, corpusJsonPath, corpusDir, limit, distractors);
        }

        System.err.printf(Locale.ROOT, "[%s] Loaded %d items and materialized %d corpus docs in %s%n",
                suiteName, ds.items().size(), ds.documentCount(), ds.corpusDir());
        System.err.flush();

        List<String> requestedArms = Arrays.stream(armsCsv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        boolean needsMcp = requestedArms.stream()
                .map(s -> s.toLowerCase(Locale.ROOT))
                .anyMatch(s -> s.equals("rag") || s.equals("graph-rag"));
        boolean needsAgent = requestedArms.stream()
                .map(s -> s.toLowerCase(Locale.ROOT))
                .anyMatch(BenchmarkCli::isAgentArm);
        boolean needsNonAgent = requestedArms.stream()
                .map(s -> s.toLowerCase(Locale.ROOT))
                .anyMatch(s -> !isAgentArm(s));
        boolean needsCrawl = Boolean.parseBoolean(opts.getOrDefault("--crawl-corpus", "false"));
        boolean needsGraph = requestedArms.stream()
                .map(s -> s.toLowerCase(Locale.ROOT))
                .anyMatch(s -> s.equals("graph-rag") || isAgentArm(s));
        Map<String, String> effectiveCrawlOpts = opts;
        if (!opts.containsKey("--crawl-steps") && !needsGraph) {
            effectiveCrawlOpts = new LinkedHashMap<>(opts);
            effectiveCrawlOpts.put("--crawl-steps", "LOADING,MARKDOWN_EXTRACTION,CHUNKING,LEXICAL_INDEX");
        }
        String projectDirOpt = opts.getOrDefault("--project-dir", opts.get("--reuse-project"));
        if (needsCrawl && projectDirOpt != null && !projectDirOpt.isBlank() && !needsMcp) {
            try (KompileLocalMcpClient crawlMcp = new KompileLocalMcpClient(
                    opts.get("--kompile-bin"), Path.of(projectDirOpt))) {
                crawlCorpusLocally(crawlMcp, ds.corpusDir(), effectiveCrawlOpts);
            }
            needsCrawl = false;
        }
        KompileLocalMcpClient localMcp = (needsMcp && projectDirOpt != null && !projectDirOpt.isBlank())
                ? new KompileLocalMcpClient(opts.get("--kompile-bin"), Path.of(projectDirOpt))
                : null;
        JudgeLlm configured = loadOptionalJudge(opts);
        Path agentWorkDir = (projectDirOpt != null && !projectDirOpt.isBlank())
                ? Path.of(projectDirOpt) : ds.corpusDir();
        try (KompileLocalMcpClient mcp = localMcp;
             JudgeLlm generator = !needsNonAgent ? null
                     : (configured != null ? configured : buildKompileLlm(opts, model, effort));
             JudgeLlm agentLlm = !needsAgent ? null
                     : buildKompileAgentLlm(opts, model, effort, agentWorkDir)) {
            if (mcp != null && needsCrawl) {
                crawlCorpusLocally(mcp, ds.corpusDir(), effectiveCrawlOpts);
            }
            String ragMode = opts.getOrDefault("--rag-mode", "knowledge");
            RetrievalBenchmarkRunner.RetrievalArm ragArm = mcp != null
                    ? RetrievalBenchmarkRunner.embeddedLocalArm(ragMode, mcp)
                    : null;

            Map<String, MultiHopRagBenchmarkRunner.MultiHopArm> arms = new LinkedHashMap<>();
            for (String arm : requestedArms) {
                String lower = arm.toLowerCase(Locale.ROOT);
                boolean isAgent = isAgentArm(lower);
                arms.put(arm, MultiHopRagBenchmarkRunner.buildLiveArm(
                        arm, isAgent ? agentLlm : generator, ragArm, mcp, ds.corpusDir(), topK));
            }

            BenchmarkComparisonReport.ComparisonDocument doc = MultiHopRagBenchmarkRunner.run(
                    suiteName, ds.items(), arms, opts.getOrDefault("--baseline", "oracle-docs"), outDir, job);
            System.out.println(BenchmarkComparisonReport.renderMarkdown(doc));
            System.out.println("Reports written to: " + outDir.resolve(job + "-compare.{md,json}"));
        }
    }

    private static void runMemory(String sub, Map<String, String> opts) throws IOException {
        Path runsDir = Path.of(opts.getOrDefault("--runs-dir", "evals/memory/runs"));
        Path datasetDir = Path.of(opts.getOrDefault("--dataset-dir", "evals/memory/datasets"));
        int limit = Integer.parseInt(opts.getOrDefault("--limit", "20"));
        int convLimit = Integer.parseInt(opts.getOrDefault("--conv-limit", "0"));
        int topK = Integer.parseInt(opts.getOrDefault("--top-k", "10"));
        boolean crawlSessions = Boolean.parseBoolean(opts.getOrDefault("--crawl-sessions", "false"));

        String tierOpt = opts.get("--tier");
        if ((tierOpt == null || tierOpt.isBlank()) && sub.startsWith("beam-")) {
            tierOpt = sub.substring("beam-".length()).toUpperCase(Locale.ROOT);
        }

        MemoryBenchmarkRunner.MemoryDataset dataset;
        String benchmarkName;
        if ("longmemeval".equals(sub)) {
            String split = opts.getOrDefault("--split", "s").trim().toLowerCase(Locale.ROOT);
            String filename = switch (split) {
                case "oracle" -> "longmemeval_oracle.json";
                case "m", "m_cleaned", "medium" -> "longmemeval_m_cleaned.json";
                default -> "longmemeval_s_cleaned.json";
            };
            Path dest = opts.containsKey("--dataset")
                    ? Path.of(opts.get("--dataset"))
                    : datasetDir.resolve("longmemeval").resolve(filename);
            MemoryBenchmarkRunner.ensureLongMemEvalDownloaded(dest, split);
            dataset = MemoryBenchmarkRunner.loadLongMemEval(dest, split, limit);
            benchmarkName = "longmemeval";
        } else if ("locomo".equals(sub)) {
            Path dest = opts.containsKey("--dataset")
                    ? Path.of(opts.get("--dataset"))
                    : datasetDir.resolve("locomo").resolve("locomo10.json");
            MemoryBenchmarkRunner.ensureLoCoMoDownloaded(dest);
            dataset = MemoryBenchmarkRunner.loadLoCoMo(dest, limit, convLimit);
            benchmarkName = "locomo";
        } else {
            String tier = MemoryBenchmarkRunner.normalizeBeamTier(tierOpt == null ? "100K" : tierOpt);
            Path beamRoot = opts.containsKey("--dataset-dir")
                    ? Path.of(opts.get("--dataset-dir"))
                    : datasetDir.resolve("beam");
            MemoryBenchmarkRunner.ensureBeamTierDownloaded(beamRoot, tier);
            dataset = MemoryBenchmarkRunner.loadBeam(beamRoot, tier, limit, convLimit);
            benchmarkName = "beam-" + tier.toLowerCase(Locale.ROOT);
        }

        System.err.printf("[%s] Loaded %d questions across %d conversations%n",
                benchmarkName, dataset.questions().size(), dataset.conversations().size());

        String defaultArms = "beam".equals(sub) || sub.startsWith("beam-")
                ? "no-memory,memory-fts,memory-hybrid"
                : "no-memory,memory-fts,memory-hybrid,oracle";
        List<String> arms = Arrays.stream(opts.getOrDefault("--arms", defaultArms).split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        String baseline = opts.getOrDefault("--baseline", arms.get(0));
        String job = opts.getOrDefault("--job", benchmarkName + "-" + TS.format(Instant.now()));

        boolean reuseProjects = opts.containsKey("--reuse-project");
        String reuseVal = opts.get("--reuse-project");
        boolean reuseHasExplicitPath = reuseProjects && reuseVal != null && !reuseVal.isBlank()
                && !"true".equalsIgnoreCase(reuseVal.trim())
                && !"false".equalsIgnoreCase(reuseVal.trim());
        Path projectRoot = reuseHasExplicitPath
                ? Path.of(reuseVal.trim())
                : Path.of(opts.getOrDefault("--project-dir",
                        reuseProjects
                                ? "evals/memory/projects/cache"
                                : "evals/memory/projects/" + benchmarkName + "-" + TS.format(Instant.now())));

        int concurrency = Math.max(1, Integer.parseInt(opts.getOrDefault("--concurrency", "1")));
        int observerConcurrency = Math.max(1, Integer.parseInt(opts.getOrDefault("--observer-concurrency", "4")));
        boolean resume = opts.containsKey("--resume")
                && !"false".equalsIgnoreCase(opts.getOrDefault("--resume", "true"));

        String model = opts.get("--model");
        String effort = opts.getOrDefault("--effort", opts.get("--thinking"));
        String runnerOpt = opts.getOrDefault("--runner", opts.get("--judge"));
        boolean useDirectRunner = runnerOpt != null && !runnerOpt.isBlank()
                && !"kompile".equalsIgnoreCase(runnerOpt.trim())
                && !"acp".equalsIgnoreCase(runnerOpt.trim());

        MemoryBenchmarkRunner.ArmLlmFactory actorFactory = (arm, workDir) -> {
            if ("kompile-memory-agent".equals(arm)) {
                return buildKompileAgentLlm(opts, model, effort, workDir);
            }
            if (useDirectRunner) {
                return loadOptionalJudge(opts);
            }
            return buildKompileLlm(opts, model, effort);
        };

        boolean noJudge = Boolean.parseBoolean(opts.getOrDefault("--no-judge", "false"));
        MemoryBenchmarkRunner.JudgeLlmFactory judgeFactory = null;
        if (!noJudge) {
            String judgeProvider = opts.getOrDefault("--judge-provider", opts.get("--provider"));
            String judgeModel = opts.get("--judge-model");
            if (judgeModel == null || judgeModel.isBlank()) {
                if ("anthropic".equalsIgnoreCase(judgeProvider)) {
                    judgeModel = "haiku";
                } else {
                    judgeModel = model;
                }
            }
            String judgeAuth = opts.getOrDefault("--judge-auth", opts.get("--auth"));
            String judgeCred = opts.getOrDefault("--judge-credential",
                    opts.getOrDefault("--credential", opts.get("--credential-name")));
            String judgeApiBase = opts.getOrDefault("--judge-api-base", resolveLlmBaseUrl(opts, false));
            String judgeEffort = opts.getOrDefault("--judge-effort", "low");
            String judgeRunner = opts.get("--judge-runner");
            final String resolvedJudgeModel = judgeModel;
            if (judgeRunner != null && !judgeRunner.isBlank()
                    && !"kompile".equalsIgnoreCase(judgeRunner.trim())
                    && !"acp".equalsIgnoreCase(judgeRunner.trim())) {
                judgeFactory = () -> {
                    Map<String, String> jOpts = new LinkedHashMap<>(opts);
                    jOpts.put("--runner", judgeRunner);
                    if (resolvedJudgeModel != null) jOpts.put("--model", resolvedJudgeModel);
                    if (judgeApiBase != null) jOpts.put("--api-base", judgeApiBase);
                    return loadOptionalJudge(jOpts);
                };
            } else {
                judgeFactory = () -> JudgeLlm.kompile(
                        opts.get("--kompile-bin"), judgeProvider, resolvedJudgeModel, judgeAuth, judgeCred,
                        judgeEffort, judgeApiBase, null);
            }
        }

        String obsProvider = opts.getOrDefault("--observer-provider", opts.get("--provider"));
        String obsModel = opts.get("--observer-model");
        if (obsModel == null || obsModel.isBlank()) {
            obsModel = "anthropic".equalsIgnoreCase(obsProvider) ? "haiku" : model;
        }
        String obsAuth = opts.getOrDefault("--observer-auth", opts.get("--auth"));
        String obsCred = opts.getOrDefault("--observer-credential",
                opts.getOrDefault("--credential", opts.get("--credential-name")));
        String obsApiBase = opts.getOrDefault("--observer-api-base", resolveLlmBaseUrl(opts, false));
        String obsEffort = opts.getOrDefault("--observer-effort", "low");
        final String resolvedObsModel = obsModel;
        MemoryObserver.ObserverLlmSupplier observerLlmSupplier = () -> JudgeLlm.kompile(
                opts.get("--kompile-bin"), obsProvider, resolvedObsModel, obsAuth, obsCred,
                obsEffort, obsApiBase, null);

        MemoryBenchmarkRunner.RunOptions runOpts = new MemoryBenchmarkRunner.RunOptions(
                benchmarkName, arms, baseline, topK, projectRoot, reuseProjects, crawlSessions,
                opts.get("--kompile-bin"), runsDir, job, concurrency, resume, observerConcurrency);
        BenchmarkComparisonReport.ComparisonDocument doc =
                MemoryBenchmarkRunner.run(dataset, runOpts, actorFactory, judgeFactory, observerLlmSupplier);
        System.out.println(BenchmarkComparisonReport.renderMarkdown(doc));
        System.out.println("Reports written to: " + runsDir.resolve(job + "-compare.{md,json}"));
    }

    private static boolean isAgentArm(String lowerArm) {
        return lowerArm.equals("kompile-agent") || lowerArm.equals("agent")
                || lowerArm.equals("kompile-kb-agent") || lowerArm.equals("kb-agent");
    }

    private static NliScorer loadOptionalNli(Map<String, String> opts) throws IOException {
        if (!opts.containsKey("--nli-model")) {
            return null;
        }
        Path model = Path.of(opts.get("--nli-model"));
        Path vocab = Path.of(require(opts, "--nli-vocab"));
        SameDiffNliScorer.LabelLayout layout = SameDiffNliScorer.LabelLayout.valueOf(
                opts.getOrDefault("--nli-layout", "CONTRADICTION_ENTAILMENT_NEUTRAL").toUpperCase(Locale.ROOT));
        return SameDiffNliScorer.load(model, vocab, layout);
    }

    private static EmbeddingScorer loadOptionalEmbed(Map<String, String> opts) throws IOException {
        if (!opts.containsKey("--embed-model")) {
            return null;
        }
        Path model = Path.of(opts.get("--embed-model"));
        Path vocab = Path.of(require(opts, "--embed-vocab"));
        SameDiffEmbeddingScorer.Pooling pooling = SameDiffEmbeddingScorer.Pooling.valueOf(
                opts.getOrDefault("--embed-pooling", "MEAN").toUpperCase(Locale.ROOT));
        return SameDiffEmbeddingScorer.load(model, vocab, pooling);
    }

    private static String resolveLlmBaseUrl(Map<String, String> opts, boolean allowBaseUrlFlag) {
        String apiBase = opts.getOrDefault("--api-base", opts.get("--llm-base-url"));
        if ((apiBase == null || apiBase.isBlank()) && allowBaseUrlFlag) {
            apiBase = opts.get("--base-url");
        }
        return apiBase;
    }

    static JudgeLlm buildKompileLlm(Map<String, String> opts, String model, String effort) {
        return JudgeLlm.kompile(
                opts.get("--kompile-bin"),
                opts.get("--provider"),
                model,
                opts.get("--auth"),
                opts.getOrDefault("--credential", opts.get("--credential-name")),
                effort,
                resolveLlmBaseUrl(opts, false),
                opts.get("--agent"));
    }

    static JudgeLlm buildKompileAgentLlm(Map<String, String> opts, String model, String effort, Path workDir) {
        return JudgeLlm.kompileAgent(
                opts.get("--kompile-bin"),
                opts.get("--provider"),
                model,
                opts.get("--auth"),
                opts.getOrDefault("--credential", opts.get("--credential-name")),
                effort,
                resolveLlmBaseUrl(opts, false),
                opts.get("--agent"),
                workDir);
    }

    static JudgeLlm loadOptionalJudge(Map<String, String> opts) throws IOException {
        String runner = opts.getOrDefault("--runner", opts.get("--judge"));
        if (runner == null || runner.isBlank()) {
            return null;
        }
        String model = opts.getOrDefault("--judge-model", opts.get("--model"));
        String apiBase = resolveLlmBaseUrl(opts, false);
        String keyEnv = opts.get("--key-env");
        String credName = opts.getOrDefault("--credential", opts.get("--credential-name"));
        String effort = opts.getOrDefault("--effort", opts.get("--thinking"));
        int timeoutSeconds = Integer.parseInt(opts.getOrDefault("--timeout-seconds", "300"));
        String lower = runner.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "kompile", "acp" -> buildKompileLlm(opts, model, effort);
            case "claude-code", "claude" -> JudgeLlm.claudeCode(opts.get("--claude-bin"), model, effort);
            case "anthropic" -> {
                String envName = (keyEnv != null && !keyEnv.isBlank()) ? keyEnv : "ANTHROPIC_API_KEY";
                KompileCredentialResolver.ResolvedSecret secret = KompileCredentialResolver
                        .resolve("anthropic", envName, credName, false)
                        .orElseThrow(() -> new IllegalArgumentException(
                                "No Anthropic API key found in $" + envName
                                        + " or Kompile auth.json (or pass --runner kompile to use Kompile's black-box auth/subscriptions)"));
                yield JudgeLlm.anthropic(secret.secret(), model, apiBase);
            }
            case "ollama", "vllm", "lmstudio", "samediff-llm", "local", "kompile-local" -> {
                String effectiveBase = (apiBase != null && !apiBase.isBlank())
                        ? apiBase : JudgeLlm.defaultOpenAiCompatibleBaseUrl(lower);
                String key = (keyEnv != null && !keyEnv.isBlank() && System.getenv(keyEnv) != null)
                        ? System.getenv(keyEnv).trim() : "";
                yield JudgeLlm.openAiCompatible(key, model, effectiveBase, timeoutSeconds);
            }
            case "openai", "openai-compat", "custom", "openrouter", "groq", "deepseek", "xai", "together", "fireworks" -> {
                String defaultEnv = switch (lower) {
                    case "openrouter" -> "OPENROUTER_API_KEY";
                    case "groq" -> "GROQ_API_KEY";
                    case "deepseek" -> "DEEPSEEK_API_KEY";
                    case "xai" -> "XAI_API_KEY";
                    case "together" -> "TOGETHER_API_KEY";
                    case "fireworks" -> "FIREWORKS_API_KEY";
                    default -> "OPENAI_API_KEY";
                };
                String envName = (keyEnv != null && !keyEnv.isBlank()) ? keyEnv : defaultEnv;
                String credProvider = lower.equals("openai-compat") || lower.equals("custom") ? "openai" : lower;
                String key = KompileCredentialResolver
                        .resolve(credProvider, envName, credName, false)
                        .map(KompileCredentialResolver.ResolvedSecret::secret)
                        .orElse("");
                String effectiveBase = (apiBase != null && !apiBase.isBlank())
                        ? apiBase : JudgeLlm.defaultOpenAiCompatibleBaseUrl(lower);
                yield JudgeLlm.openAiCompatible(key, model, effectiveBase, timeoutSeconds);
            }
            default -> throw new IllegalArgumentException(
                    "Unknown --runner/--judge backend: " + runner
                            + " (expected: kompile | acp | ollama | vllm | lmstudio | samediff-llm | local"
                            + " | openai-compat | openai | anthropic | openrouter | groq | deepseek | xai | together | fireworks | claude-code)");
        };
    }

    static Map<String, String> parseArgs(String[] args, int start) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = start; i < args.length; i++) {
            String tok = args[i];
            if (!tok.startsWith("--")) {
                continue;
            }
            boolean isBoolFlag = tok.equals("--in-process") || tok.equals("--local-mcp")
                    || tok.equals("--crawl-corpus") || tok.equals("--crawl-sessions")
                    || tok.equals("--resume") || tok.equals("--plan-only");
            if (isBoolFlag) {
                if (i + 1 < args.length && ("true".equalsIgnoreCase(args[i + 1]) || "false".equalsIgnoreCase(args[i + 1]))) {
                    map.put(tok, args[++i].toLowerCase(Locale.ROOT));
                } else {
                    map.put(tok, "true");
                }
            } else if (i + 1 < args.length && args[i + 1].startsWith("--")) {
                map.put(tok, "true");
            } else if (i + 1 < args.length) {
                map.put(tok, args[++i]);
            }
        }
        return map;
    }

    private static String require(Map<String, String> opts, String flag) {
        String v = opts.get(flag);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("Missing required flag: " + flag);
        }
        return v;
    }

    private static void printUsage() {
        System.out.println("""
                Kompile Pure-Java Eval Benchmark CLI (zero Docker, zero Python)
                  qa        [--dataset evals/qa/datasets/halueval-qa.jsonl] [--limit 20]
                            [--mode qa|detect|both] [--arms ungrounded,grounded]
                            [--provider <id> --auth <oauth|native> --credential <name> --model <id> --effort <lvl>]
                            [--runs-dir <dir>] [--job <prefix>]

                  retrieval --dataset <jsonl> [--arms knowledge,graph-local,graph-hybrid]
                            [--base-url http://localhost:8081] [--top-k 10]
                            [--nli-model <sdz> --nli-vocab <vocab.txt>]
                            [--embed-model <sdz> --embed-vocab <vocab.txt>]
                            [--judge kompile]
                            [--provider <id> --auth <oauth|native> --credential <name> --model <id> --effort <lvl>]
                            [--runs-dir <dir>] [--job <prefix>]

                  graph     --mode symbolic|grounding --dataset-dir <dir> [--in-process]
                            [--base-url http://localhost:8081] [--threshold 0.5]
                            [--arms no-kb,graph-rag,symbolic-kb]
                            [--nli-model <sdz> --nli-vocab <vocab.txt>]
                            [--judge kompile]
                            [--provider <id> --auth <oauth|native> --credential <name> --model <id> --effort <lvl>]
                            [--runs-dir <dir>] [--job <prefix>]

                  officeqa  [--dataset evals/officeqa/datasets/treasury-mini/officeqa_mini.csv]
                  tatqa|finqa|convfinqa [--limit 20] [--project-dir <dir>] [--crawl-corpus] [--top-k 6]
                            [--arms no-kb,rag,kompile-agent,oracle-docs]
                            [--provider <id> --auth <oauth|native> --credential <name> --model <id> --effort <lvl>]

                  hotpotqa|multihop-rag|musique|squadv2|2wikimultihop|pubmedqa
                            [--limit 20] [--project-dir <dir>] [--crawl-corpus] [--top-k 6]
                            [--distractors 24] [--arms no-kb,rag,graph-rag,kompile-agent,oracle-docs]
                            [--provider <id> --auth <oauth|native> --credential <name> --model <id> --effort <lvl>]

                  chat-speed|chat-prefill|chat-cache|chat-concurrency
                            [--arms kompile-chat,direct-api] [--limit 5] [--warmup 1] [--max-tokens 256]
                            [--prompt-tokens 512,2048,8192] [--concurrency 1,2,4] [--cache-warm-turns 3]
                            [--slo-ttft-ms 2000] [--slo-tpot-ms 50]
                            [--plan-only] [--max-cost-usd <usd>] [--input-price-per-1m <usd>] [--output-price-per-1m <usd>]
                            [--provider <id> --auth <oauth|native> --credential <name> --model <id> --effort <lvl>]
                            [--api-base <url>] [--runs-dir evals/throughput/runs] [--job <prefix>]
                """);
    }
}
