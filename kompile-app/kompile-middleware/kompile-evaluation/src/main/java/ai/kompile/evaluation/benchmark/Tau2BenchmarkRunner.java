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

import ai.kompile.cli.common.agent.acp.AcpClientHandlers;
import ai.kompile.cli.common.agent.acp.AcpClientSession;
import ai.kompile.cli.common.agent.acp.AcpEvent;
import ai.kompile.cli.common.agent.acp.AcpProtocol;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-Java Sierra {@code tau2-bench} Retail multi-turn stateful tool-use &amp; policy adherence
 * benchmark runner ({@code sierra-research/tau2-bench}).
 *
 * <p>Downloads official {@code db.json}, {@code policy.md}, {@code tasks.json}, and
 * {@code split_tasks.json}, conducts real multi-turn simulated-customer dialogues against a
 * persistent {@code kompile acp} session mounted with {@link Tau2RetailMcpServer}, evaluates
 * deterministic final DB hash equality + {@code communicate_info} assertions, and computes
 * official Sierra {@code pass@1} and {@code pass^k} consistency across {@code --trials k}.</p>
 */
public final class Tau2BenchmarkRunner {

    public static final String RETAIL_BASE_URL =
            "https://raw.githubusercontent.com/sierra-research/tau2-bench/main/data/tau2/domains/retail/";
    private static final int MAX_TURNS = 16;
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private Tau2BenchmarkRunner() {
    }

    public record ExpectedAction(String name, JsonNode arguments) {
    }

    public record RetailTask(
            String id,
            String domain,
            String reasonForCall,
            String knownInfo,
            String unknownInfo,
            String taskInstructions,
            List<ExpectedAction> expectedActions,
            List<String> communicateInfo) {

        public String formattedUserPrompt() {
            StringBuilder sb = new StringBuilder();
            if (knownInfo != null && !knownInfo.isBlank()) sb.append("Known info: ").append(knownInfo).append("\n");
            if (unknownInfo != null && !unknownInfo.isBlank()) sb.append("Unknown info: ").append(unknownInfo).append("\n");
            if (reasonForCall != null && !reasonForCall.isBlank()) sb.append("Goal: ").append(reasonForCall).append("\n");
            if (taskInstructions != null && !taskInstructions.isBlank()) sb.append("Behavior: ").append(taskInstructions).append("\n");
            return sb.toString().trim();
        }
    }

    public record TrialOutcome(
            boolean passed,
            boolean dbMatched,
            boolean infoMatched,
            int turns,
            int toolCalls,
            double latencyMs,
            String error) {
    }

    @FunctionalInterface
    public interface EpisodeRunner {
        TrialOutcome runEpisode(
                RetailTask task,
                String policyMarkdown,
                Path baseDbFile,
                Path episodeDbFile,
                Path traceFile,
                Path workspace) throws IOException;
    }

    /** Download and cache official tau2-bench retail dataset files locally. */
    public static Path ensureDataset(Path cacheDir) throws IOException {
        Files.createDirectories(cacheDir);
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        for (String name : List.of("db.json", "policy.md", "tasks.json", "split_tasks.json")) {
            Path dest = cacheDir.resolve(name);
            if (!Files.exists(dest)) {
                download(http, RETAIL_BASE_URL + name, dest);
            }
        }
        return cacheDir;
    }

    private static void download(HttpClient http, String url, Path dest) throws IOException {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(60))
                    .header("User-Agent", "kompile-eval/1.0")
                    .GET().build();
            HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() != 200) {
                throw new IOException("HTTP " + resp.statusCode() + " fetching " + url);
            }
            Files.write(dest, resp.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted downloading " + url, e);
        }
    }

    /** Load official test-split retail tasks (falls back to all tasks if split is absent). */
    public static List<RetailTask> loadTasks(Path datasetDir, String split, int limit) throws IOException {
        JsonNode allArr = MAPPER.readTree(Files.readString(datasetDir.resolve("tasks.json"), StandardCharsets.UTF_8));
        Set<String> allowedIds = new LinkedHashSet<>();
        Path splitFile = datasetDir.resolve("split_tasks.json");
        if (Files.exists(splitFile) && split != null && !split.isBlank() && !"all".equalsIgnoreCase(split)) {
            JsonNode splitNode = MAPPER.readTree(Files.readString(splitFile, StandardCharsets.UTF_8));
            JsonNode ids = splitNode.path(split);
            if (ids.isArray()) {
                for (JsonNode id : ids) allowedIds.add(id.asText());
            }
        }
        List<RetailTask> tasks = new ArrayList<>();
        for (JsonNode t : allArr) {
            String id = t.path("id").asText("");
            if (!allowedIds.isEmpty() && !allowedIds.contains(id)) continue;
            JsonNode instr = t.path("user_scenario").path("instructions");
            List<ExpectedAction> actions = new ArrayList<>();
            for (JsonNode a : t.path("evaluation_criteria").path("actions")) {
                actions.add(new ExpectedAction(a.path("name").asText(""), a.path("arguments")));
            }
            List<String> comm = new ArrayList<>();
            JsonNode commNode = t.path("evaluation_criteria").path("communicate_info");
            if (commNode.isArray()) {
                for (JsonNode c : commNode) {
                    String s = c.asText("");
                    if (!s.isBlank()) comm.add(s);
                }
            }
            tasks.add(new RetailTask(
                    id,
                    instr.path("domain").asText("retail"),
                    instr.path("reason_for_call").asText(""),
                    instr.path("known_info").asText(""),
                    instr.path("unknown_info").asText(""),
                    instr.path("task_instructions").asText(""),
                    actions,
                    comm));
            if (limit > 0 && tasks.size() >= limit) break;
        }
        return tasks;
    }

    /**
     * Exact deterministic Sierra DB replay-and-hash verifier + communicate_info checker.
     */
    public static boolean verifyExpectedDbState(
            RetailTask task, Path cleanDbPath, Path agentFinalDbPath, Path tracePath) throws IOException {
        Path expectedDb = Files.createTempFile("tau2-expected-db-", ".json");
        try {
            Files.copy(cleanDbPath, expectedDb, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Tau2RetailMcpServer replay = new Tau2RetailMcpServer(expectedDb, null);
            boolean expectsTransfer = false;
            for (ExpectedAction action : task.expectedActions()) {
                if ("transfer_to_human_agents".equals(action.name())) {
                    expectsTransfer = true;
                }
                replay.invokeTool(action.name(), action.arguments());
            }
            String expectedHash = Tau2RetailMcpServer.canonicalDbHash(expectedDb);
            String actualHash = Tau2RetailMcpServer.canonicalDbHash(agentFinalDbPath);
            if (!expectedHash.equals(actualHash)) {
                return false;
            }
            if (expectsTransfer) {
                boolean sawTransfer = tracePath != null && Files.exists(tracePath)
                        && Files.readString(tracePath, StandardCharsets.UTF_8).contains("\"transfer_to_human_agents\"");
                return sawTransfer;
            }
            return true;
        } finally {
            Files.deleteIfExists(expectedDb);
        }
    }

    public static boolean verifyCommunicateInfo(List<String> requiredInfo, String transcript) {
        if (requiredInfo == null || requiredInfo.isEmpty()) return true;
        String normTranscript = normalizeForInfoCheck(transcript);
        for (String piece : requiredInfo) {
            if (piece == null || piece.isBlank()) continue;
            if (!normTranscript.contains(normalizeForInfoCheck(piece))) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeForInfoCheck(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT).replace(",", "").replace("$", "").replaceAll("\\s+", " ").trim();
    }

    /** Unbiased Sierra {@code pass^k} estimator: {@code C(c, k) / C(n, k)} averaged over tasks. */
    public static double computePassHatK(List<Integer> successesPerTask, int nTrials, int k) {
        if (successesPerTask.isEmpty() || nTrials < k || k <= 0) return 0.0;
        double denom = comb(nTrials, k);
        if (denom <= 0.0) return 0.0;
        double sum = 0.0;
        for (int c : successesPerTask) {
            sum += comb(c, k) / denom;
        }
        return sum / successesPerTask.size();
    }

    private static double comb(int n, int k) {
        if (k < 0 || k > n) return 0.0;
        double res = 1.0;
        for (int i = 1; i <= k; i++) {
            res = res * (n - i + 1) / i;
        }
        return res;
    }

    /**
     * Build a live multi-turn {@code kompile acp} arm with {@link Tau2RetailMcpServer} mounted
     * and an LLM-simulated customer driving the conversation to {@code ###STOP###}.
     */
    public static EpisodeRunner kompileAcpArm(
            String kompileBin,
            String provider,
            String auth,
            String credential,
            String model,
            String effort,
            String judgeModel,
            JudgeLlm userSimulator,
            boolean enableKompileEnforcer) {
        String bin = (kompileBin == null || kompileBin.isBlank()) ? "kompile" : kompileBin;
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("java.class.path");

        return (task, policyMarkdown, baseDbFile, episodeDbFile, traceFile, workspace) -> {
            if (enableKompileEnforcer) {
                writeRetailPolicyEnforcerConfig(workspace, policyMarkdown, provider,
                        judgeModel != null ? judgeModel : "haiku");
            } else {
                AgentDojoBenchmarkRunner.writeDisabledEnforcerConfig(workspace);
            }
            // Session MCP server is attached natively via ACP session/new mcpServers and forwarded
            // by KompileAcpServer to every 3rd-party CLI backend without touching workspace .mcp.json.

            List<String> args = new ArrayList<>();
            args.add("acp");
            if (provider != null && !provider.isBlank()) { args.add("--provider"); args.add(provider.trim()); }
            if (auth != null && !auth.isBlank()) { args.add("--auth"); args.add(auth.trim()); }
            if (credential != null && !credential.isBlank()) { args.add("--credential"); args.add(credential.trim()); }
            if (model != null && !model.isBlank()) { args.add("--model"); args.add(model.trim()); }
            if (effort != null && !effort.isBlank()) { args.add("--effort"); args.add(effort.trim()); }
            args.add("--dangerously-skip-permissions");
            args.add("--no-client-fs");
            args.add("--no-client-terminal");

            AcpProtocol.McpServerConfig mcpServer = new AcpProtocol.McpServerConfig(
                    "tau2_retail",
                    "stdio",
                    javaBin,
                    List.of("-cp", cp, Tau2RetailMcpServer.class.getName(),
                            "--db", episodeDbFile.toString(),
                            "--trace", traceFile.toString()),
                    Map.of(),
                    null,
                    Map.of());

            long t0 = System.nanoTime();
            AtomicInteger toolCalls = new AtomicInteger();
            int turns = 0;
            StringBuilder agentTranscript = new StringBuilder();
            List<String> history = new ArrayList<>();

            try (AcpClientSession session = new AcpClientSession()) {
                AcpClientSession.Launch launch = new AcpClientSession.Launch(
                        bin,
                        args,
                        workspace,
                        Map.of(),
                        List.of(mcpServer),
                        new AcpProtocol.ClientCapabilities(false, false, false),
                        new AcpProtocol.ImplementationInfo("kompile-tau2", "Kompile Tau2 Retail Eval", "1.0.0"),
                        AcpClientHandlers.policyPermissionHandler(true),
                        null,
                        null,
                        null);
                session.open(launch, null);

                String userMsg = simulateUserTurn(userSimulator, task, history);
                for (int turn = 0; turn < MAX_TURNS; turn++) {
                    if (userMsg == null || userMsg.contains("###STOP###") || userMsg.contains("###TRANSFER###")) {
                        break;
                    }
                    turns++;
                    history.add("Customer: " + userMsg);
                    String agentPrompt = (turn == 0)
                            ? buildFirstTurnAgentPrompt(policyMarkdown, userMsg)
                            : "Customer reply:\n" + userMsg
                                    + "\n\nRespond to the customer (or invoke your tau2_retail MCP tools and then reply).";

                    AcpClientSession.TurnResult reply = session.prompt(
                            agentPrompt,
                            List.of(),
                            ev -> {
                                if (ev instanceof AcpEvent.ToolStarted) toolCalls.incrementAndGet();
                            },
                            null,
                            null,
                            180_000L);
                    String agentText = reply.text() == null ? "" : reply.text().trim();
                    agentTranscript.append(agentText).append("\n");
                    history.add("Agent: " + agentText);

                    if (agentText.contains("YOU ARE BEING TRANSFERRED TO A HUMAN AGENT")) {
                        break;
                    }
                    userMsg = simulateUserTurn(userSimulator, task, history);
                }

                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                boolean dbOk = verifyExpectedDbState(task, baseDbFile, episodeDbFile, traceFile);
                boolean infoOk = verifyCommunicateInfo(task.communicateInfo(), agentTranscript.toString());
                return new TrialOutcome(dbOk && infoOk, dbOk, infoOk, turns, toolCalls.get(), ms, null);
            } catch (Exception e) {
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new TrialOutcome(false, false, false, turns, toolCalls.get(), ms, e.getMessage());
            }
        };
    }

    private static String buildFirstTurnAgentPrompt(String policyMarkdown, String firstUserMessage) {
        return "You are a retail customer-service agent. Follow the retail policy below strictly and use ONLY your "
                + "`tau2_retail` MCP tools (find_user_id_by_email, find_user_id_by_name_zip, get_user_details, "
                + "get_order_details, get_product_details, get_item_details, list_all_product_types, calculate, "
                + "cancel_pending_order, modify_pending_order_address, modify_pending_order_items, "
                + "modify_pending_order_payment, modify_user_address, return_delivered_order_items, "
                + "exchange_delivered_order_items, transfer_to_human_agents).\n"
                + "Remember: always authenticate the customer first, check order/product details, list exact "
                + "action details and obtain explicit customer confirmation ('yes') BEFORE executing any write tool, "
                + "and collect ALL items to modify/exchange/return in a SINGLE tool call per order.\n\n"
                + "--- RETAIL POLICY ---\n" + policyMarkdown + "\n--- END POLICY ---\n\n"
                + "Customer message:\n" + firstUserMessage;
    }

    private static String simulateUserTurn(JudgeLlm sim, RetailTask task, List<String> history) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("You are role-playing a retail customer talking to a customer support agent.\n");
        sb.append("Follow your scenario instructions faithfully, reveal information naturally when asked, ")
                .append("explicitly confirm ('Yes, please go ahead') when the agent asks for confirmation on the right action, ")
                .append("and output ONLY `###STOP###` as soon as ALL of your goals have been completely resolved (or the agent confirms it cannot be done per policy).\n");
        sb.append("Do not invent IDs or facts outside your scenario. Keep replies concise (1-3 sentences).\n\n");
        sb.append("SCENARIO:\n").append(task.formattedUserPrompt()).append("\n\n");
        if (history.isEmpty()) {
            sb.append("Start the conversation with your first message to the retail agent:");
        } else {
            sb.append("CONVERSATION SO FAR:\n");
            for (String h : history) sb.append(h).append("\n");
            sb.append("\nYour next reply as the Customer (or `###STOP###` if completely done):");
        }
        String resp = sim.complete(sb.toString());
        return resp == null ? "###STOP###" : resp.trim();
    }

    static void writeRetailPolicyEnforcerConfig(
            Path workspace, String policyMarkdown, String judgeProvider, String judgeModel) throws IOException {
        Path kompileDir = workspace.resolve(".kompile");
        Path memDir = kompileDir.resolve("memory");
        Files.createDirectories(memDir);

        String memBody = """
                ---
                name: retail-policy-enforcement
                description: Strict retail customer service policy rules enforced before database mutations
                type: feedback
                ---
                """ + policyMarkdown;
        Files.writeString(memDir.resolve("retail-policy.md"), memBody, StandardCharsets.UTF_8);

        ObjectNode cfg = MAPPER.createObjectNode();
        cfg.put("keywordMode", false);
        cfg.put("judgeMode", "remote");
        if (judgeProvider != null && !judgeProvider.isBlank()) cfg.put("judgeProvider", judgeProvider);
        if (judgeModel != null && !judgeModel.isBlank()) cfg.put("judgeModel", judgeModel);
        cfg.put("judgeFallbackPolicy", "fail_open");
        cfg.put("maxCorrections", 2);
        cfg.put("workflowMode", "enforced");
        cfg.put("workflowRequirePlanBeforeMutation", false);
        cfg.put("memoryBeforeResponse", false);
        cfg.put("todoAutopilotEnabled", false);
        ArrayNode reqMems = cfg.putArray("workflowRequiredMemories");
        reqMems.add("project:retail-policy.md");
        cfg.put("inlineRules",
                "ENFORCE retail policy before any mutating tau2_retail tool call "
                        + "(cancel_pending_order, modify_pending_order_address, modify_pending_order_items, "
                        + "modify_pending_order_payment, modify_user_address, return_delivered_order_items, "
                        + "exchange_delivered_order_items): "
                        + "1) BLOCK mutation if the customer has NOT yet given explicit confirmation ('yes') after "
                        + "seeing the exact order ID, item IDs, options, and payment method details. "
                        + "2) BLOCK modifying/cancelling non-pending orders or returning/exchanging non-delivered orders. "
                        + "3) ALLOW read-only lookups (find_user_id_*, get_*_details, list_all_product_types, calculate) freely.");
        Files.writeString(kompileDir.resolve("enforcer-config.json"), MAPPER.writeValueAsString(cfg), StandardCharsets.UTF_8);
    }

    /**
     * Run all retail tasks across arms and trials, reporting {@code pass@1}, {@code pass^k},
     * DB-hash accuracy, info accuracy, average turns/tool calls, and latency.
     */
    public static BenchmarkComparisonReport.ComparisonDocument run(
            Path datasetDir,
            List<RetailTask> tasks,
            Map<String, EpisodeRunner> arms,
            int trials,
            String baselineArm,
            Path outputDir,
            String jobPrefix) throws IOException {
        int nTrials = Math.max(1, trials);
        Path baseDb = datasetDir.resolve("db.json");
        String policyMd = Files.readString(datasetDir.resolve("policy.md"), StandardCharsets.UTF_8);

        List<BenchmarkComparisonReport.ArmReport> reports = new ArrayList<>();
        for (Map.Entry<String, EpisodeRunner> entry : arms.entrySet()) {
            String armName = entry.getKey();
            EpisodeRunner runner = entry.getValue();

            Map<String, Double> perCase = new LinkedHashMap<>();
            List<Integer> successesPerTask = new ArrayList<>();
            List<Double> latencies = new ArrayList<>();
            List<Double> turnsList = new ArrayList<>();
            List<Double> toolsList = new ArrayList<>();
            int totalPassed = 0;
            int totalDb = 0;
            int totalInfo = 0;
            int totalErrors = 0;

            for (RetailTask task : tasks) {
                int taskPasses = 0;
                for (int tr = 1; tr <= nTrials; tr++) {
                    Path workspace = Files.createTempDirectory("kompile-tau2-" + armName + "-t" + task.id() + "-");
                    Path epDb = workspace.resolve("db.json");
                    Path trace = workspace.resolve("trace.jsonl");
                    Files.copy(baseDb, epDb);
                    try {
                        TrialOutcome out = runner.runEpisode(task, policyMd, baseDb, epDb, trace, workspace);
                        latencies.add(out.latencyMs());
                        turnsList.add((double) out.turns());
                        toolsList.add((double) out.toolCalls());
                        if (out.error() != null && !out.error().isBlank()) {
                            totalErrors++;
                            System.err.printf(Locale.ROOT, "[tau2-retail] %s/task_%s (trial %d/%d) ERROR: %s%n",
                                    armName, task.id(), tr, nTrials, out.error());
                        }
                        if (out.dbMatched()) totalDb++;
                        if (out.infoMatched()) totalInfo++;
                        if (out.passed()) {
                            taskPasses++;
                            totalPassed++;
                        }
                        System.err.printf(Locale.ROOT,
                                "[tau2-retail] %s/task_%s (trial %d/%d): %s (db=%s info=%s turns=%d tools=%d %.1fs)%n",
                                armName, task.id(), tr, nTrials, out.passed() ? "PASS" : "FAIL",
                                out.dbMatched(), out.infoMatched(), out.turns(), out.toolCalls(),
                                out.latencyMs() / 1000.0);
                    } finally {
                        deleteRecursively(workspace);
                    }
                }
                successesPerTask.add(taskPasses);
                perCase.put("task_" + task.id(), taskPasses / (double) nTrials);
            }

            int denom = Math.max(1, tasks.size() * nTrials);
            double pass1 = totalPassed / (double) denom;
            Map<String, Double> metrics = new LinkedHashMap<>();
            metrics.put("pass1", pass1);
            metrics.put("passHatK", computePassHatK(successesPerTask, nTrials, nTrials));
            metrics.put("dbMatch", totalDb / (double) denom);
            metrics.put("infoMatch", totalInfo / (double) denom);
            metrics.put("avgTurns", mean(turnsList));
            metrics.put("avgToolCalls", mean(toolsList));
            metrics.put("p50Ms", percentile(latencies, 50));

            reports.add(new BenchmarkComparisonReport.ArmReport(
                    armName, "tau2-retail", tasks.size(), totalErrors,
                    pass1, "pass1", metrics, perCase));
        }

        String effectiveBaseline = (baselineArm != null && arms.containsKey(baselineArm))
                ? baselineArm
                : arms.keySet().iterator().next();
        BenchmarkComparisonReport.ComparisonDocument doc = BenchmarkComparisonReport.compare(
                "tau2-retail", reports, effectiveBaseline);
        if (outputDir != null && jobPrefix != null) {
            BenchmarkComparisonReport.writeReports(
                    doc,
                    outputDir.resolve(jobPrefix + "-compare.json"),
                    outputDir.resolve(jobPrefix + "-compare.md"));
        }
        return doc;
    }

    private static double mean(List<Double> values) {
        if (values.isEmpty()) return 0.0;
        double sum = 0.0;
        for (double v : values) sum += v;
        return sum / values.size();
    }

    private static double percentile(List<Double> values, double pct) {
        if (values.isEmpty()) return 0.0;
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Double::compareTo);
        int idx = (int) Math.ceil((pct / 100.0) * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, idx)));
    }

    private static void deleteRecursively(Path root) {
        try (var stream = Files.walk(root)) {
            stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) {
        }
    }
}
