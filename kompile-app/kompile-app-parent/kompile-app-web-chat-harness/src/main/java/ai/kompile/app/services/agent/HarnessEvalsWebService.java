/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.agent;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Slim web-harness bridge to {@code kompile eval builtin ... --json}. Keeps all benchmark
 * catalog, argv validation, detached job tracking, log tailing, and report parsing inside
 * {@code kompile-cli-main} so the slim chat webapp carries zero evaluation/ML dependencies.
 */
@Service
public class HarnessEvalsWebService {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;
    private static final int MAX_OUTPUT_CHARS = 2 * 1024 * 1024;
    private static final Set<String> VALID_STATUSES = Set.of("all", "running", "completed", "failed", "cancelled");
    private static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");

    @FunctionalInterface
    public interface CommandRunner {
        CommandOutcome run(List<String> cliArgs, int timeoutSeconds) throws IOException;
    }

    public record CommandOutcome(int exitCode, String stdout, String stderr) { }

    public record StartRunRequest(
            String suite,
            List<String> arms,
            Integer limit,
            Integer topK,
            Integer concurrency,
            String provider,
            String runner,
            String auth,
            String credential,
            String model,
            String effort,
            String apiBase,
            String mode,
            String ragbenchDomain,
            Boolean crawlCorpus,
            String crawlProvider,
            String crawlAuth,
            String crawlCredential,
            String crawlModel,
            String projectDir,
            String reuseProject,
            String dataset,
            String datasetDir,
            String runsDir,
            String jobName,
            String baseline,
            String judgeModel,
            String observerModel,
            Integer observerConcurrency,
            Boolean inProcess,
            Boolean resume,
            Boolean dryRun,
            List<String> extraArgs,
            String workingDirectory,
            String evalsDir) { }

    private final CommandRunner runner;

    @Autowired
    public HarnessEvalsWebService() {
        this(HarnessEvalsWebService::executeLauncher);
    }

    public HarnessEvalsWebService(CommandRunner runner) {
        this.runner = runner;
    }

    public ObjectNode catalog(String workingDirectory, String family, String query, String evalsDir) throws IOException {
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        List<String> args = new ArrayList<>(List.of("eval", "builtin", "suites", "--working-dir", dir.toString(), "--json"));
        addOpt(args, "--family", family, 64);
        addOpt(args, "--query", query, 200);
        addOpt(args, "--evals-dir", evalsDir, 512);
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode listJobs(String workingDirectory, String status, String evalsDir) throws IOException {
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        String validStatus = normalizeStatus(status);
        List<String> args = new ArrayList<>(List.of(
                "eval", "builtin", "jobs",
                "--status", validStatus,
                "--working-dir", dir.toString(),
                "--json"));
        addOpt(args, "--evals-dir", evalsDir, 512);
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode getJob(String jobId, String workingDirectory, Integer tailLines, String evalsDir) throws IOException {
        String validId = validateId(jobId, "jobId");
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        int boundedTail = tailLines == null ? 150 : Math.max(10, Math.min(tailLines, 2000));
        List<String> args = new ArrayList<>(List.of(
                "eval", "builtin", "status", validId,
                "--tail", Integer.toString(boundedTail),
                "--working-dir", dir.toString(),
                "--json"));
        addOpt(args, "--evals-dir", evalsDir, 512);
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode startRun(StartRunRequest req) throws IOException {
        if (req == null || req.suite() == null || req.suite().isBlank()) {
            throw new IllegalArgumentException("suite is required");
        }
        String suite = validateId(req.suite().trim(), "suite");
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(req.workingDirectory());

        List<String> args = new ArrayList<>(List.of(
                "eval", "builtin", "run", suite,
                "--working-dir", dir.toString(),
                "--json"));

        if (req.arms() != null && !req.arms().isEmpty()) {
            List<String> cleaned = new ArrayList<>();
            for (String arm : req.arms()) {
                if (arm != null && !arm.isBlank()) {
                    cleaned.add(cleanText(arm, "arm", 64));
                }
            }
            if (!cleaned.isEmpty()) {
                args.add("--arms");
                args.add(String.join(",", cleaned));
            }
        }
        if (req.limit() != null) {
            args.add("--limit");
            args.add(Integer.toString(req.limit()));
        }
        if (req.topK() != null) {
            args.add("--top-k");
            args.add(Integer.toString(req.topK()));
        }
        if (req.concurrency() != null) {
            args.add("--concurrency");
            args.add(Integer.toString(req.concurrency()));
        }
        addOpt(args, "--provider", req.provider(), 64);
        addOpt(args, "--runner", req.runner(), 64);
        addOpt(args, "--auth", req.auth(), 64);
        addOpt(args, "--credential", req.credential(), 128);
        addOpt(args, "--model", req.model(), 200);
        addOpt(args, "--effort", req.effort(), 32);
        addOpt(args, "--api-base", req.apiBase(), 512);
        addOpt(args, "--mode", req.mode(), 32);
        addOpt(args, "--ragbench-domain", req.ragbenchDomain(), 64);
        if (req.crawlCorpus() != null) {
            args.add("--crawl-corpus");
            args.add(Boolean.toString(req.crawlCorpus()));
        }
        addOpt(args, "--crawl-provider", req.crawlProvider(), 64);
        addOpt(args, "--crawl-auth", req.crawlAuth(), 64);
        addOpt(args, "--crawl-credential", req.crawlCredential(), 128);
        addOpt(args, "--crawl-model", req.crawlModel(), 200);
        addOpt(args, "--project-dir", req.projectDir(), 512);
        addOpt(args, "--reuse-project", req.reuseProject(), 512);
        addOpt(args, "--dataset", req.dataset(), 512);
        addOpt(args, "--dataset-dir", req.datasetDir(), 512);
        addOpt(args, "--runs-dir", req.runsDir(), 512);
        if (req.jobName() != null && !req.jobName().isBlank()) {
            args.add("--job");
            args.add(validateId(req.jobName().trim(), "jobName"));
        }
        addOpt(args, "--baseline", req.baseline(), 64);
        addOpt(args, "--judge-model", req.judgeModel(), 200);
        addOpt(args, "--observer-model", req.observerModel(), 200);
        if (req.observerConcurrency() != null) {
            args.add("--observer-concurrency");
            args.add(Integer.toString(req.observerConcurrency()));
        }
        if (Boolean.TRUE.equals(req.inProcess())) {
            args.add("--in-process");
        }
        if (Boolean.TRUE.equals(req.resume())) {
            args.add("--resume");
        }
        if (Boolean.TRUE.equals(req.dryRun())) {
            args.add("--dry-run");
        }
        if (req.extraArgs() != null) {
            for (String extra : req.extraArgs()) {
                if (extra != null && !extra.isBlank()) {
                    args.add("--extra-arg");
                    args.add(cleanText(extra, "extraArg", 256));
                }
            }
        }
        addOpt(args, "--evals-dir", req.evalsDir(), 512);

        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode cancelJob(String jobId, String workingDirectory, String evalsDir) throws IOException {
        String validId = validateId(jobId, "jobId");
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        List<String> args = new ArrayList<>(List.of(
                "eval", "builtin", "cancel", validId,
                "--working-dir", dir.toString(),
                "--json"));
        addOpt(args, "--evals-dir", evalsDir, 512);
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode listReports(String workingDirectory, String family, String query,
                                  Integer limit, String evalsDir) throws IOException {
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        int boundedLimit = limit == null ? 100 : Math.max(1, Math.min(limit, 500));
        List<String> args = new ArrayList<>(List.of(
                "eval", "builtin", "reports",
                "--limit", Integer.toString(boundedLimit),
                "--working-dir", dir.toString(),
                "--json"));
        addOpt(args, "--family", family, 64);
        addOpt(args, "--query", query, 200);
        addOpt(args, "--evals-dir", evalsDir, 512);
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode getReport(String reportId, String workingDirectory, String evalsDir) throws IOException {
        String validId = validateId(reportId, "reportId");
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        List<String> args = new ArrayList<>(List.of(
                "eval", "builtin", "show", validId,
                "--working-dir", dir.toString(),
                "--json"));
        addOpt(args, "--evals-dir", evalsDir, 512);
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public record RecordEvalRequest(
            String category,
            String model,
            Double score,
            String provider,
            String suite,
            String family,
            String arm,
            String metric,
            Integer passedCases,
            Integer totalCases,
            Integer errorCount,
            Double latencyP50Ms,
            Double tokensPerSec,
            Double costPer1MTokensUsd,
            Boolean localModel,
            String reportId,
            List<String> tags,
            String workingDirectory
    ) { }

    public record ScheduleTaskRequest(
            String taskType,
            Boolean localOnly,
            String preferredModel,
            String requiredProvider,
            List<String> allowedPeers,
            List<String> excludedPeers,
            Double minQualityScore,
            Long minFreeVramMb,
            Long minFreeRamMb,
            Double maxCpuLoad,
            Double weightQuality,
            Double weightAvailability,
            Double weightPerformance,
            Integer limit,
            String workingDirectory
    ) { }

    public ObjectNode categories(String workingDirectory, String peer) throws IOException {
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        List<String> args = new ArrayList<>(List.of(
                "eval", "categories",
                "--working-dir", dir.toString(),
                "--json"));
        addOpt(args, "--peer", peer, 128);
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode tracker(
            String workingDirectory,
            String peer,
            String category,
            String family,
            String suite,
            String model,
            String provider,
            String source,
            String query,
            Double minScore,
            String sortBy,
            Integer limit,
            Integer offset) throws IOException {
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        List<String> args = new ArrayList<>(List.of(
                "eval", "tracker",
                "--working-dir", dir.toString(),
                "--json"));
        addOpt(args, "--peer", peer, 128);
        addOpt(args, "--category", category, 64);
        addOpt(args, "--family", family, 64);
        addOpt(args, "--suite", suite, 128);
        addOpt(args, "--model", model, 160);
        addOpt(args, "--provider", provider, 64);
        addOpt(args, "--source", source, 64);
        addOpt(args, "--query", query, 200);
        addOpt(args, "--sort", sortBy, 32);
        if (minScore != null) {
            args.add("--min-score");
            args.add(String.valueOf(minScore));
        }
        if (limit != null && limit > 0) {
            args.add("--limit");
            args.add(String.valueOf(Math.min(limit, 500)));
        }
        if (offset != null && offset > 0) {
            args.add("--offset");
            args.add(String.valueOf(offset));
        }
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode recordEval(RecordEvalRequest req) throws IOException {
        if (req == null) {
            throw new IllegalArgumentException("Request body is required");
        }
        if (req.category() == null || req.category().isBlank()) {
            throw new IllegalArgumentException("category is required");
        }
        if (req.model() == null || req.model().isBlank()) {
            throw new IllegalArgumentException("model is required");
        }
        if (req.score() == null) {
            throw new IllegalArgumentException("score is required");
        }
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(req.workingDirectory());
        List<String> args = new ArrayList<>(List.of(
                "eval", "tracker", "record",
                "--category", cleanText(req.category(), "category", 64),
                "--model", cleanText(req.model(), "model", 200),
                "--score", String.valueOf(req.score()),
                "--working-dir", dir.toString(),
                "--json"));
        addOpt(args, "--provider", req.provider(), 64);
        addOpt(args, "--suite", req.suite(), 128);
        addOpt(args, "--family", req.family(), 64);
        addOpt(args, "--arm", req.arm(), 64);
        addOpt(args, "--metric", req.metric(), 64);
        if (req.passedCases() != null) {
            args.add("--passed");
            args.add(String.valueOf(Math.max(0, req.passedCases())));
        }
        if (req.totalCases() != null) {
            args.add("--total");
            args.add(String.valueOf(Math.max(0, req.totalCases())));
        }
        if (req.errorCount() != null) {
            args.add("--errors");
            args.add(String.valueOf(Math.max(0, req.errorCount())));
        }
        if (req.latencyP50Ms() != null && req.latencyP50Ms() > 0) {
            args.add("--latency-ms");
            args.add(String.valueOf(req.latencyP50Ms()));
        }
        if (req.tokensPerSec() != null && req.tokensPerSec() > 0) {
            args.add("--tok-per-sec");
            args.add(String.valueOf(req.tokensPerSec()));
        }
        if (req.costPer1MTokensUsd() != null && req.costPer1MTokensUsd() >= 0) {
            args.add("--cost-per-1m");
            args.add(String.valueOf(req.costPer1MTokensUsd()));
        }
        if (Boolean.TRUE.equals(req.localModel())) {
            args.add("--local");
        }
        addOpt(args, "--report-id", req.reportId(), 160);
        if (req.tags() != null && !req.tags().isEmpty()) {
            List<String> cleaned = new ArrayList<>();
            for (String t : req.tags()) {
                if (t != null && !t.isBlank()) cleaned.add(cleanText(t, "tag", 64));
            }
            if (!cleaned.isEmpty()) {
                args.add("--tag");
                args.add(String.join(",", cleaned));
            }
        }
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode leaderboard(String workingDirectory, String category, String peer, Integer limit) throws IOException {
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        List<String> args = new ArrayList<>(List.of(
                "eval", "leaderboard",
                "--working-dir", dir.toString(),
                "--json"));
        addOpt(args, "--category", category, 64);
        addOpt(args, "--peer", peer, 128);
        if (limit != null && limit > 0) {
            args.add("--limit");
            args.add(String.valueOf(Math.min(limit, 200)));
        }
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode peerResources(String workingDirectory, String peer) throws IOException {
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        List<String> args = new ArrayList<>(List.of(
                "eval", "peers-resources",
                "--working-dir", dir.toString(),
                "--json"));
        addOpt(args, "--peer", peer, 128);
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode getPeerReport(String peer, String reportId, String workingDirectory, String evalsDir) throws IOException {
        String validPeer = validateId(peer, "peer");
        if ("local".equalsIgnoreCase(validPeer)) {
            return getReport(reportId, workingDirectory, evalsDir);
        }
        String validReportId = validateId(reportId, "reportId");
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        List<String> args = new ArrayList<>(List.of(
                "peer", "eval-report", validPeer,
                "--report-id", validReportId,
                "--project", dir.toString()));
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode scheduleTask(ScheduleTaskRequest req) throws IOException {
        if (req == null || req.taskType() == null || req.taskType().isBlank()) {
            throw new IllegalArgumentException("taskType is required");
        }
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(req.workingDirectory());
        List<String> args = new ArrayList<>(List.of(
                "eval", "schedule",
                "--task-type", cleanText(req.taskType(), "taskType", 64),
                "--working-dir", dir.toString(),
                "--json"));
        if (Boolean.TRUE.equals(req.localOnly())) {
            args.add("--local-only");
        }
        addOpt(args, "--model", req.preferredModel(), 160);
        addOpt(args, "--provider", req.requiredProvider(), 64);
        if (req.allowedPeers() != null && !req.allowedPeers().isEmpty()) {
            List<String> cleaned = new ArrayList<>();
            for (String p : req.allowedPeers()) {
                if (p != null && !p.isBlank()) cleaned.add(validateId(p, "allowedPeer"));
            }
            if (!cleaned.isEmpty()) {
                args.add("--peer");
                args.add(String.join(",", cleaned));
            }
        }
        if (req.excludedPeers() != null && !req.excludedPeers().isEmpty()) {
            List<String> cleaned = new ArrayList<>();
            for (String p : req.excludedPeers()) {
                if (p != null && !p.isBlank()) cleaned.add(validateId(p, "excludedPeer"));
            }
            if (!cleaned.isEmpty()) {
                args.add("--exclude-peer");
                args.add(String.join(",", cleaned));
            }
        }
        if (req.minQualityScore() != null) {
            args.add("--min-score");
            args.add(String.valueOf(req.minQualityScore()));
        }
        if (req.minFreeVramMb() != null && req.minFreeVramMb() > 0) {
            args.add("--min-vram-mb");
            args.add(String.valueOf(req.minFreeVramMb()));
        }
        if (req.minFreeRamMb() != null && req.minFreeRamMb() > 0) {
            args.add("--min-ram-mb");
            args.add(String.valueOf(req.minFreeRamMb()));
        }
        if (req.maxCpuLoad() != null && req.maxCpuLoad() > 0) {
            args.add("--max-cpu-load");
            args.add(String.valueOf(req.maxCpuLoad()));
        }
        if (req.weightQuality() != null) {
            args.add("--weight-quality");
            args.add(String.valueOf(req.weightQuality()));
        }
        if (req.weightAvailability() != null) {
            args.add("--weight-availability");
            args.add(String.valueOf(req.weightAvailability()));
        }
        if (req.weightPerformance() != null) {
            args.add("--weight-performance");
            args.add(String.valueOf(req.weightPerformance()));
        }
        if (req.limit() != null && req.limit() > 0) {
            args.add("--limit");
            args.add(String.valueOf(Math.min(req.limit(), 100)));
        }
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    /**
     * Discovers selectable models for both local Kompile serving ({@code local-models list/status})
     * and remote providers (configured accounts + live/day-one custom ID support), along with
     * editable hardware TCO presets for the Long-Context Quality &amp; Cost/Token eval.
     */
    public ObjectNode listSelectableModels() {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        ArrayNode localModels = out.putArray("localModels");
        Map<String, ObjectNode> runningByModel = new LinkedHashMap<>();

        try {
            ObjectNode status = tryRunJson(List.of("local-models", "status", "--json"), 10);
            if (status != null) {
                JsonNode servers = status.path("servers");
                if (servers.isArray()) {
                    for (JsonNode srv : servers) {
                        String modelId = srv.path("modelId").asText(srv.path("model").asText("")).trim();
                        if (modelId.isEmpty()) {
                            continue;
                        }
                        ObjectNode entry = MAPPER.createObjectNode();
                        entry.put("id", modelId);
                        entry.put("label", modelId + " (running local)");
                        entry.put("kind", "local");
                        entry.put("provider", "kompile-serving");
                        entry.put("runner", "kompile-serving");
                        entry.put("running", srv.path("running").asBoolean(true));
                        String endpoint = srv.path("endpoint").asText(srv.path("baseUrl").asText(""));
                        if (endpoint.isBlank() && srv.has("port") && srv.path("port").asInt(0) > 0) {
                            endpoint = "http://127.0.0.1:" + srv.path("port").asInt() + "/v1";
                        }
                        entry.put("apiBase", endpoint);
                        entry.put("kvCacheQuantFormat", srv.path("kvCacheQuantFormat").asText("NONE"));
                        entry.put("maxKvCacheLength", srv.path("maxKvCacheLength").asInt(0));
                        runningByModel.put(modelId, entry);
                    }
                }
            }
        } catch (Exception ignored) {
            // Local runtime optional
        }

        Set<String> seenLocal = new LinkedHashSet<>();
        for (Map.Entry<String, ObjectNode> e : runningByModel.entrySet()) {
            localModels.add(e.getValue());
            seenLocal.add(e.getKey());
        }

        try {
            ObjectNode list = tryRunJson(List.of("local-models", "list", "--json"), 10);
            if (list != null) {
                JsonNode models = list.has("models") ? list.path("models") : list.path("installed");
                if (models.isArray()) {
                    for (JsonNode m : models) {
                        String modelId = m.path("id").asText(m.path("modelId").asText(m.path("name").asText(""))).trim();
                        if (modelId.isEmpty() || seenLocal.contains(modelId)) {
                            continue;
                        }
                        seenLocal.add(modelId);
                        ObjectNode entry = MAPPER.createObjectNode();
                        entry.put("id", modelId);
                        entry.put("label", modelId + " (installed local)");
                        entry.put("kind", "local");
                        entry.put("provider", "kompile-local");
                        entry.put("runner", "");
                        entry.put("running", false);
                        entry.put("apiBase", "");
                        entry.put("kvCacheQuantFormat", m.path("kvCacheQuantFormat").asText("NONE"));
                        entry.put("maxKvCacheLength", m.path("maxKvCacheLength").asInt(0));
                        localModels.add(entry);
                    }
                }
            }
        } catch (Exception ignored) {
            // Local runtime optional
        }

        ArrayNode remoteModels = out.putArray("remoteModels");
        addRemoteModel(remoteModels, "anthropic", "opus", "Claude Opus (Anthropic)", "oauth", 15.0, 75.0, 1.50);
        addRemoteModel(remoteModels, "anthropic", "sonnet", "Claude Sonnet (Anthropic)", "oauth", 3.0, 15.0, 0.30);
        addRemoteModel(remoteModels, "openai", "gpt-5.4", "GPT-5.4 (OpenAI)", "oauth", 2.50, 10.0, 0.625);
        addRemoteModel(remoteModels, "openai", "gpt-4o-mini", "GPT-4o mini (OpenAI)", "api-key", 0.15, 0.60, 0.075);
        addRemoteModel(remoteModels, "gemini", "gemini-2.5-pro", "Gemini 2.5 Pro (Google)", "oauth", 1.25, 10.0, 0.31);
        addRemoteModel(remoteModels, "gemini", "gemini-2.5-flash", "Gemini 2.5 Flash (Google)", "oauth", 0.15, 0.60, 0.0375);
        addRemoteModel(remoteModels, "openrouter", "moonshotai/kimi-k2", "Kimi K2 / K3 (OpenRouter)", "api-key", 0.60, 2.50, 0.15);
        addRemoteModel(remoteModels, "openrouter", "minimax/minimax-m1", "MiniMax M1 / M4 (OpenRouter)", "api-key", 0.40, 2.20, 0.10);
        addRemoteModel(remoteModels, "deepseek", "deepseek-chat", "DeepSeek Chat (DeepSeek)", "api-key", 0.27, 1.10, 0.07);
        addRemoteModel(remoteModels, "groq", "llama-3.3-70b-versatile", "Llama 3.3 70B (Groq)", "api-key", 0.59, 0.79, 0.0);

        ArrayNode tcoPresets = out.putArray("tcoPresets");
        addTcoPreset(tcoPresets, "workstation-1x-gpu", "Workstation 1x GPU (Local)", false,
                4000, 0, 36, 0.45, 0.0, 1.15, 0.14, 0, 0, 0, 0.70, 2.50);
        addTcoPreset(tcoPresets, "b300-8x-hbm", "8x B300 (HBM-Only, Standard Colo)", false,
                320000, 0, 36, 12.0, 0.0, 1.30, 0.12, 8, 0, 120, 0.70, 3.00);
        addTcoPreset(tcoPresets, "b300-8x-kv100-lowpower", "8x B300 + 4x KV100 (4.8TB Offload, Low-Power Hub)", false,
                320000, 96000, 36, 12.0, 2.4, 1.25, 0.08, 8, 8, 90, 0.70, 3.00);
        addTcoPreset(tcoPresets, "b300-8x-kv100-highcolo", "8x B300 + 4x KV100 (4.8TB Offload, High-Cost Colo)", false,
                320000, 96000, 36, 12.0, 2.4, 1.45, 0.24, 8, 8, 250, 0.70, 3.00);
        addTcoPreset(tcoPresets, "6000d-kv10", "6000D + KV10 Offload (Edge / Mid-Tier Colo)", false,
                48000, 14000, 36, 3.2, 0.6, 1.30, 0.14, 4, 2, 120, 0.70, 2.50);
        addTcoPreset(tcoPresets, "remote-api", "Remote API Token Pricing", true,
                0, 0, 36, 0, 0, 1.0, 0, 0, 0, 0, 1.0, 3.00);

        return out;
    }

    private ObjectNode tryRunJson(List<String> args, int timeoutSeconds) {
        try {
            CommandOutcome outcome = runner.run(args, timeoutSeconds);
            if (outcome.exitCode() == 0) {
                return extractJsonObject(outcome.stdout());
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static void addRemoteModel(
            ArrayNode arr, String provider, String id, String label, String defaultAuth,
            double inPrice, double outPrice, double cacheReadPrice) {
        ObjectNode o = arr.addObject();
        o.put("id", id);
        o.put("label", label);
        o.put("kind", "remote");
        o.put("provider", provider);
        o.put("auth", defaultAuth);
        o.put("inputPricePer1M", inPrice);
        o.put("outputPricePer1M", outPrice);
        o.put("cacheReadPricePer1M", cacheReadPrice);
    }

    private static void addTcoPreset(
            ArrayNode arr, String id, String label, boolean remoteApiMode,
            double gpuCapex, double kvCapex, int amortMonths,
            double gpuPowerKw, double kvPowerKw, double pue, double electricityKwh,
            int gpuRackU, int kvRackU, double coloUMonth, double utilization, double sellPrice) {
        ObjectNode o = arr.addObject();
        o.put("id", id);
        o.put("label", label);
        o.put("remoteApiMode", remoteApiMode);
        o.put("gpuServerCapexUsd", gpuCapex);
        o.put("kvOffloadCapexUsd", kvCapex);
        o.put("amortizationMonths", amortMonths);
        o.put("gpuPowerKw", gpuPowerKw);
        o.put("kvOffloadPowerKw", kvPowerKw);
        o.put("pue", pue);
        o.put("electricityUsdPerKwh", electricityKwh);
        o.put("gpuRackU", gpuRackU);
        o.put("kvOffloadRackU", kvRackU);
        o.put("coloUsdPerUMonth", coloUMonth);
        o.put("utilization", utilization);
        o.put("premiumSellPricePer1M", sellPrice);
    }

    private ObjectNode runJson(List<String> args, int timeoutSeconds) throws IOException {
        CommandOutcome outcome = runner.run(args, timeoutSeconds);
        ObjectNode parsed = extractJsonObject(outcome.stdout());
        if (parsed != null) {
            if (!parsed.has("ok")) {
                parsed.put("ok", outcome.exitCode() == 0);
            }
            if (outcome.exitCode() != 0 && !parsed.path("ok").asBoolean(false)) {
                String msg = parsed.path("error").asText("");
                if (!msg.isEmpty()) {
                    throw new IllegalArgumentException(msg);
                }
            }
            return parsed;
        }
        String detail = !outcome.stderr().isBlank() ? outcome.stderr().trim() : outcome.stdout().trim();
        throw new IOException("Built-in eval command failed (exit " + outcome.exitCode() + ")"
                + (detail.isEmpty() ? "" : ": " + detail));
    }

    private static ObjectNode extractJsonObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            JsonNode tree = MAPPER.readTree(trimmed);
            if (tree instanceof ObjectNode obj) {
                return obj;
            }
        } catch (IOException ignored) {
            int start = trimmed.indexOf('{');
            int end = trimmed.lastIndexOf('}');
            if (start >= 0 && end > start) {
                try {
                    JsonNode tree = MAPPER.readTree(trimmed.substring(start, end + 1));
                    if (tree instanceof ObjectNode obj) {
                        return obj;
                    }
                } catch (IOException ignoredInner) {
                }
            }
        }
        return null;
    }

    private static CommandOutcome executeLauncher(List<String> cliArgs, int timeoutSeconds) throws IOException {
        List<String> command = new ArrayList<>(KompileCliHarnessClient.resolveLauncher());
        command.addAll(cliArgs);
        Process process = new ProcessBuilder(command).start();
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        Thread outThread = drain(process.getInputStream(), stdout, "harness-eval-out");
        Thread errThread = drain(process.getErrorStream(), stderr, "harness-eval-err");
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("Kompile CLI eval command timed out after " + timeoutSeconds + "s");
            }
            outThread.join(2_000L);
            errThread.join(2_000L);
            return new CommandOutcome(process.exitValue(), stdout.toString(), stderr.toString());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("Interrupted waiting for Kompile CLI eval command", interrupted);
        }
    }

    private static Thread drain(InputStream stream, StringBuilder dest, String name) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (dest.length() < MAX_OUTPUT_CHARS) {
                        if (!dest.isEmpty()) dest.append('\n');
                        dest.append(line);
                    }
                }
            } catch (IOException ignored) {
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void addOpt(List<String> args, String flag, String value, int maxLen) {
        if (value != null && !value.isBlank()) {
            args.add(flag);
            args.add(cleanText(value, flag, maxLen));
        }
    }

    private static String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return "all";
        }
        String norm = status.trim().toLowerCase(Locale.ROOT);
        if (!VALID_STATUSES.contains(norm)) {
            throw new IllegalArgumentException("Invalid status filter: " + status);
        }
        return norm;
    }

    private static String validateId(String value, String field) {
        if (value == null || value.isBlank() || !SAFE_ID.matcher(value.trim()).matches()) {
            throw new IllegalArgumentException(field + " must match [A-Za-z0-9][A-Za-z0-9._-]{0,127}");
        }
        return value.trim();
    }

    private static String cleanText(String value, String field, int maxLen) {
        String trimmed = value.trim();
        if (trimmed.length() > maxLen || trimmed.indexOf('\0') >= 0 || trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("Invalid value for " + field);
        }
        return trimmed;
    }
}
