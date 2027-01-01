/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.harness.eval.BuiltinEvalService;
import ai.kompile.cli.main.chat.harness.eval.EvalTrackerStore;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.sync.PeerEvalClient;
import ai.kompile.cli.main.sync.PeerTaskScheduler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * MCP and CLI chat tool for discovering, launching, monitoring, cancelling, and inspecting
 * Kompile's built-in pure-Java evaluation benchmarks ({@code evals/run.sh} /
 * {@code ai.kompile.evaluation.benchmark.BenchmarkCli} — 83+ suites across Core/Grounding,
 * Memory, OfficeQA/Financial/Tabular, Multi-Hop, RAGBench, Legal, Multilingual, and Reading QA).
 *
 * <p>Actions:
 * <ul>
 *   <li>{@code list_suites} — list available built-in suites, families, and quick presets</li>
 *   <li>{@code run} — launch a built-in eval suite (detached by default, or {@code wait=true}, or {@code dry_run=true})</li>
 *   <li>{@code list_jobs} — list active and recent launched eval jobs</li>
 *   <li>{@code status} / {@code logs} — check live/final status, log tail, and report summary for a job</li>
 *   <li>{@code cancel} — cancel a running eval job</li>
 *   <li>{@code list_reports} — browse saved comparison reports ({@code *-compare.json})</li>
 *   <li>{@code show_report} — view a saved comparison report (JSON metrics + Markdown table)</li>
 * </ul>
 */
public class BuiltinEvalTool implements CliTool {

    private static final ObjectMapper JSON_MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    @Override
    public String id() {
        return "builtin_eval";
    }

    @Override
    public String description() {
        return "Run and inspect Kompile's built-in pure-Java evaluation benchmarks (83+ suites) plus "
                + "peer-accessible eval categories, tracker browser, per-category leaderboards, live peer resource "
                + "availability, and peer-based task scheduling by task type. "
                + "Actions: list_suites, run, list_jobs, status, logs, cancel, list_reports, show_report, "
                + "categories, tracker, record_eval, leaderboard, peer_resources, schedule_task.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = JSON_MAPPER.createObjectNode();
        schema.put("type", "object");

        ObjectNode props = schema.putObject("properties");
        addStringProp(props, "action",
                "Action: list_suites, run, list_jobs, status, logs, cancel, list_reports, show_report, categories, tracker, record_eval, leaderboard, peer_resources, schedule_task");
        addStringProp(props, "category",
                "Canonical eval category / task type (coding, reasoning, grounding, long-context, memory, computer-use, structured-data, multilingual, throughput, general)");
        addStringProp(props, "task_type",
                "Task type or eval category for schedule_task (alias of category)");
        addStringProp(props, "peer",
                "Peer scope for categories/tracker/leaderboard/peer_resources/show_report (all, local, or a paired peer name)");
        addStringProp(props, "sort_by",
                "Sort order for tracker (recent, score, latency, throughput)");
        addBoolProp(props, "local_only",
                "For schedule_task: restrict to locally hosted models on local or paired peers");
        addBoolProp(props, "local_model",
                "For record_eval: mark evaluated model as locally hosted");
        addNumProp(props, "score", "For record_eval: normalized score [0.0..1.0] or percentage [0..100]");
        addNumProp(props, "min_score", "Minimum quality score [0.0..1.0] for tracker/schedule_task");
        addIntProp(props, "min_free_vram_mb", "Minimum free GPU VRAM (MB) for schedule_task");
        addIntProp(props, "min_free_ram_mb", "Minimum free host RAM (MB) for schedule_task");
        addNumProp(props, "max_cpu_load", "Maximum peer CPU load [0.0..1.0] for schedule_task");
        addNumProp(props, "latency_ms", "Median latency in ms for record_eval");
        addNumProp(props, "tokens_per_sec", "Throughput tok/s for record_eval");
        addIntProp(props, "passed_cases", "Passed cases for record_eval");
        addIntProp(props, "total_cases", "Total cases for record_eval");
        addIntProp(props, "error_count", "Error count for record_eval");
        addIntProp(props, "offset", "Pagination offset for tracker");
        addStringProp(props, "suite",
                "Built-in suite ID or alias for run (e.g. parser-differential-audit, two-parsers, json-desync, polysemy-graphrag, polysemyqa, denom, rasc-tool-cascade, rasc, fh-audit, cryptoarena-silent-failures, cryptoarena, slmesh-tool-fp, execsafe-sanitizer-audit, execsafe, d2d, persona-bench, personagym, persona-eval, personaclr, persona-simulator, persona-safety, timechara, incharacter, goose-test, swaybench, mcp-guardrail-safety, agentdojo, stepshield, computer-use-safety, gui-grounding, long-context, graph, qa, hotpotqa, officeqa, longmemeval, locomo, beam-100k, ragbench, squadv1)");
        addStringProp(props, "family",
                "Optional family filter for list_suites / list_reports (core, throughput, long-context, computer-use, security, persona, memory, officeqa, multihop, ragbench, legal, multilingual, reading)");
        addStringProp(props, "query",
                "Optional search filter for list_suites / list_reports");
        addStringProp(props, "status",
                "Optional job status filter for list_jobs (all, running, completed, failed, cancelled)");
        addStringProp(props, "job_id",
                "Job ID for status, logs, cancel, or custom job name for run");
        addStringProp(props, "report_id",
                "Report ID (or job ID) for show_report");

        ObjectNode armsProp = props.putObject("arms");
        armsProp.put("type", "array");
        armsProp.putObject("items").put("type", "string");
        armsProp.put("description", "Evaluation arms to run (e.g. ['no-kb','rag','oracle-docs'] or ['memory-timeline'])");

        addIntProp(props, "limit", "Number of cases to evaluate (run) or max items returned (list_reports)");
        addIntProp(props, "top_k", "Retrieval top-k passages/sessions (--top-k)");
        addIntProp(props, "concurrency", "Parallel worker concurrency (--concurrency)");
        addStringProp(props, "provider", "Kompile provider for ACP runs (anthropic, openai, gemini, kompile-local, ollama, openrouter, ...)");
        addStringProp(props, "runner", "Direct runner override (kompile, acp, ollama, vllm, lmstudio, samediff-llm, openai-compat)");
        addStringProp(props, "auth", "Auth mode (--auth, e.g. oauth, api-key)");
        addStringProp(props, "credential", "Kompile credential alias (--credential, e.g. default)");
        addStringProp(props, "model", "Model name/ID (--model, e.g. opus, gpt-5.4, Qwen2.5-7B-Instruct)");
        addStringProp(props, "effort", "Reasoning effort (--effort: low, medium, high)");
        addStringProp(props, "api_base", "OpenAI-compatible base URL (--api-base, e.g. http://localhost:8000/v1)");
        addStringProp(props, "mode", "Suite mode (--mode: qa|detect|both for qa; symbolic|grounding for graph)");
        addStringProp(props, "ragbench_domain", "RAGBench domain (--ragbench-domain: delucionqa, techqa, covidqa, expertqa, hagrid, msmarco, emanual, cuad)");
        addBoolProp(props, "crawl_corpus", "Whether to crawl the suite corpus into a local Kompile project (--crawl-corpus)");
        addStringProp(props, "crawl_provider", "Optional provider for semantic graph extraction (--crawl-provider)");
        addStringProp(props, "crawl_auth", "Optional auth mode for crawl extractor (--crawl-auth)");
        addStringProp(props, "crawl_credential", "Optional credential for crawl extractor (--crawl-credential)");
        addStringProp(props, "crawl_model", "Optional model for semantic graph extraction (--crawl-model, e.g. haiku)");
        addStringProp(props, "project_dir", "Project directory for corpus crawling (--project-dir)");
        addStringProp(props, "reuse_project", "Existing crawled project directory to reuse (--reuse-project)");
        addStringProp(props, "dataset", "Explicit dataset file path (--dataset)");
        addStringProp(props, "dataset_dir", "Explicit dataset directory (--dataset-dir)");
        addStringProp(props, "runs_dir", "Output directory for run artifacts (--runs-dir)");
        addStringProp(props, "baseline", "Baseline arm name for paired comparison (--baseline)");
        addStringProp(props, "judge_model", "Judge model for memory suites (--judge-model)");
        addStringProp(props, "observer_model", "Observer model for memory-observer arm (--observer-model)");
        addIntProp(props, "observer_concurrency", "Observer concurrency (--observer-concurrency)");
        addBoolProp(props, "in_process", "Run graph symbolic/grounding in-process (--in-process)");
        addBoolProp(props, "resume", "Resume from checkpoint if supported (--resume)");
        addBoolProp(props, "dry_run", "Preview resolved command without launching (--dry-run)");
        addBoolProp(props, "wait", "Wait synchronously for completion (useful for quick runs like graph --mode symbolic --in-process); default false (detached background job)");
        addIntProp(props, "wait_timeout_seconds", "Max seconds to wait when wait=true (default 600)");
        addIntProp(props, "tail_lines", "Number of log tail lines to return for status/logs (default 120)");
        addStringProp(props, "evals_dir", "Optional explicit path to the evals/ directory containing run.sh");

        ObjectNode extraProp = props.putObject("extra_args");
        extraProp.put("type", "array");
        extraProp.putObject("items").put("type", "string");
        extraProp.put("description", "Additional raw CLI flags passed to evals/run.sh");

        ArrayNode required = schema.putArray("required");
        required.add("action");
        return schema;
    }

    @Override
    public String permissionKey() {
        return "eval";
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String action = text(params, "action");
        if (action == null || action.isBlank()) {
            return ToolResult.error("Missing required parameter: action");
        }
        String normalized = action.trim().toLowerCase();
        if ("run".equals(normalized) || "cancel".equals(normalized)) {
            context.checkPermission(permissionKey(), "builtin_eval " + normalized);
        }

        Path wd = context != null && context.getWorkingDirectory() != null
                ? context.getWorkingDirectory()
                : Path.of(".");
        String evalsDirParam = text(params, "evals_dir");
        Path explicitEvalsDir = evalsDirParam != null && !evalsDirParam.isBlank()
                ? Path.of(evalsDirParam)
                : null;
        BuiltinEvalService service = new BuiltinEvalService(wd, BuiltinEvalService.defaultJobsDirectory(), explicitEvalsDir);

        try {
            ObjectNode result = switch (normalized) {
                case "list_suites", "catalog", "suites" ->
                        service.catalog(text(params, "family"), text(params, "query"));
                case "run", "start" ->
                        service.startRun(parseRunRequest(params));
                case "list_jobs", "jobs" ->
                        service.listJobs(text(params, "status"));
                case "status", "logs", "show_job" -> {
                    String jobId = text(params, "job_id");
                    if (jobId == null || jobId.isBlank()) {
                        throw new IllegalArgumentException("job_id is required for " + normalized);
                    }
                    int tail = params.has("tail_lines") && params.get("tail_lines").isNumber()
                            ? params.get("tail_lines").asInt(120)
                            : 120;
                    yield service.jobStatus(jobId, tail);
                }
                case "cancel", "kill", "stop" -> {
                    String jobId = text(params, "job_id");
                    if (jobId == null || jobId.isBlank()) {
                        throw new IllegalArgumentException("job_id is required for cancel");
                    }
                    yield service.cancelJob(jobId);
                }
                case "list_reports", "reports" -> {
                    int limit = params.has("limit") && params.get("limit").isNumber()
                            ? params.get("limit").asInt(50)
                            : 50;
                    yield service.listReports(text(params, "family"), text(params, "query"), limit);
                }
                case "show_report", "report" -> {
                    String reportId = text(params, "report_id");
                    if (reportId == null || reportId.isBlank()) {
                        reportId = text(params, "job_id");
                    }
                    if (reportId == null || reportId.isBlank()) {
                        throw new IllegalArgumentException("report_id is required for show_report");
                    }
                    String peer = text(params, "peer");
                    if (peer != null && !peer.isBlank() && !"local".equalsIgnoreCase(peer.trim())) {
                        yield PeerEvalClient.fetchReport(KompileHome.homeDirectory().toPath(), wd, peer.trim(), reportId);
                    }
                    yield service.getReport(reportId);
                }
                case "categories" -> PeerEvalClient.listCategories(
                        KompileHome.homeDirectory().toPath(), wd, text(params, "peer"));
                case "tracker", "browse" -> {
                    int limit = params.has("limit") && params.get("limit").isNumber() ? params.get("limit").asInt(100) : 100;
                    int offset = params.has("offset") && params.get("offset").isNumber() ? params.get("offset").asInt(0) : 0;
                    Double minScore = numOrNull(params, "min_score");
                    EvalTrackerStore.QueryFilter filter = new EvalTrackerStore.QueryFilter(
                            text(params, "category"),
                            text(params, "family"),
                            text(params, "suite"),
                            text(params, "model"),
                            text(params, "provider"),
                            null,
                            null,
                            text(params, "query"),
                            minScore,
                            text(params, "sort_by"),
                            limit,
                            offset);
                    yield PeerEvalClient.browseTracker(
                            KompileHome.homeDirectory().toPath(), wd, text(params, "peer"), filter);
                }
                case "record_eval" -> {
                    String cat = text(params, "category");
                    if (cat == null || cat.isBlank()) cat = text(params, "task_type");
                    String mdl = text(params, "model");
                    Double score = numOrNull(params, "score");
                    if (mdl == null || mdl.isBlank() || score == null) {
                        throw new IllegalArgumentException("model and score are required for record_eval");
                    }
                    EvalTrackerStore store = new EvalTrackerStore(KompileHome.homeDirectory().toPath(), wd);
                    EvalTrackerStore.TrackedEvalRecord rec = new EvalTrackerStore.TrackedEvalRecord();
                    rec.source = "manual";
                    rec.category = cat != null ? cat : "general";
                    rec.family = text(params, "family") != null ? text(params, "family") : "custom";
                    rec.suiteId = text(params, "suite") != null ? text(params, "suite") : "custom";
                    rec.arm = "default";
                    rec.model = mdl;
                    rec.provider = text(params, "provider") != null ? text(params, "provider") : "";
                    rec.localModel = Boolean.TRUE.equals(boolOrNull(params, "local_model"));
                    rec.score = score;
                    rec.primaryMetricName = "score";
                    rec.primaryMetricRaw = score;
                    Integer passed = intOrNull(params, "passed_cases");
                    Integer total = intOrNull(params, "total_cases");
                    Integer errs = intOrNull(params, "error_count");
                    if (passed != null) rec.passedCases = passed;
                    if (total != null) rec.totalCases = total;
                    if (errs != null) rec.errorCount = errs;
                    Double lat = numOrNull(params, "latency_ms");
                    Double tokS = numOrNull(params, "tokens_per_sec");
                    if (lat != null) rec.latencyP50Ms = lat;
                    if (tokS != null) rec.tokensPerSec = tokS;
                    rec.reportId = text(params, "report_id");
                    EvalTrackerStore.TrackedEvalRecord saved = store.record(rec);
                    ObjectNode res = JSON_MAPPER.createObjectNode();
                    res.put("ok", true);
                    res.set("record", EvalTrackerStore.recordToJson(saved, JSON_MAPPER));
                    yield res;
                }
                case "leaderboard" -> {
                    int limit = params.has("limit") && params.get("limit").isNumber() ? params.get("limit").asInt(50) : 50;
                    yield PeerEvalClient.leaderboard(
                            KompileHome.homeDirectory().toPath(), wd,
                            text(params, "category"), text(params, "peer"), limit);
                }
                case "peer_resources", "resources" -> {
                    CoordinationStateManager coord = CoordinationStateManager.forCli(wd, "builtin-eval-tool", JSON_MAPPER);
                    try {
                        var res = PeerEvalClient.probeAllResources(
                                KompileHome.homeDirectory().toPath(), wd, coord, text(params, "peer"));
                        yield PeerEvalClient.resourcesToJson(res);
                    } finally {
                        coord.closeLocalResources();
                    }
                }
                case "schedule_task", "schedule" -> {
                    String taskType = text(params, "task_type");
                    if (taskType == null || taskType.isBlank()) taskType = text(params, "category");
                    if (taskType == null || taskType.isBlank()) {
                        throw new IllegalArgumentException("task_type (or category) is required for schedule_task");
                    }
                    CoordinationStateManager coord = CoordinationStateManager.forCli(wd, "builtin-eval-schedule", JSON_MAPPER);
                    try {
                        String peer = text(params, "peer");
                        List<String> allowed = (peer != null && !peer.isBlank() && !"all".equalsIgnoreCase(peer.trim()))
                                ? List.of(peer.trim()) : List.of();
                        Integer minVram = intOrNull(params, "min_free_vram_mb");
                        Integer minRam = intOrNull(params, "min_free_ram_mb");
                        Integer limit = intOrNull(params, "limit");
                        PeerTaskScheduler.ScheduleRequest req = new PeerTaskScheduler.ScheduleRequest(
                                taskType,
                                Boolean.TRUE.equals(boolOrNull(params, "local_only")),
                                text(params, "model"),
                                text(params, "provider"),
                                allowed,
                                List.of(),
                                numOrNull(params, "min_score"),
                                minVram == null ? null : minVram.longValue(),
                                minRam == null ? null : minRam.longValue(),
                                numOrNull(params, "max_cpu_load"),
                                null, null, null,
                                limit == null ? 10 : limit);
                        yield PeerTaskScheduler.toJson(PeerTaskScheduler.schedule(
                                KompileHome.homeDirectory().toPath(), wd, coord, req));
                    } finally {
                        coord.closeLocalResources();
                    }
                }
                default -> throw new IllegalArgumentException(
                        "Unknown builtin_eval action: " + action
                                + ". Valid actions: list_suites, run, list_jobs, status, logs, cancel, list_reports, show_report, categories, tracker, record_eval, leaderboard, peer_resources, schedule_task");
            };
            return ToolResult.success(id(), JSON_MAPPER.writeValueAsString(result));
        } catch (IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        } catch (Exception e) {
            return ToolResult.error("builtin_eval failed: " + e.getMessage());
        }
    }

    private static BuiltinEvalService.RunRequest parseRunRequest(JsonNode p) {
        return new BuiltinEvalService.RunRequest(
                text(p, "suite"),
                stringList(p, "arms"),
                intOrNull(p, "limit"),
                intOrNull(p, "top_k"),
                intOrNull(p, "concurrency"),
                text(p, "provider"),
                text(p, "runner"),
                text(p, "auth"),
                text(p, "credential"),
                text(p, "model"),
                text(p, "effort"),
                text(p, "api_base"),
                text(p, "mode"),
                text(p, "ragbench_domain"),
                boolOrNull(p, "crawl_corpus"),
                text(p, "crawl_provider"),
                text(p, "crawl_auth"),
                text(p, "crawl_credential"),
                text(p, "crawl_model"),
                text(p, "project_dir"),
                text(p, "reuse_project"),
                text(p, "dataset"),
                text(p, "dataset_dir"),
                text(p, "runs_dir"),
                text(p, "job_id"),
                text(p, "baseline"),
                text(p, "judge_model"),
                text(p, "observer_model"),
                intOrNull(p, "observer_concurrency"),
                boolOrNull(p, "in_process"),
                boolOrNull(p, "resume"),
                boolOrNull(p, "dry_run"),
                boolOrNull(p, "wait"),
                intOrNull(p, "wait_timeout_seconds"),
                stringList(p, "extra_args")
        );
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) {
            return null;
        }
        return node.get(field).asText();
    }

    private static Integer intOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) {
            return null;
        }
        return node.get(field).asInt();
    }

    private static Double numOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull() || !node.get(field).isNumber()) {
            return null;
        }
        return node.get(field).asDouble();
    }

    private static Boolean boolOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) {
            return null;
        }
        return node.get(field).asBoolean();
    }

    private static List<String> stringList(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) {
            return List.of();
        }
        JsonNode val = node.get(field);
        List<String> out = new ArrayList<>();
        if (val.isArray()) {
            for (JsonNode item : val) {
                if (item != null && !item.isNull()) {
                    String s = item.asText().trim();
                    if (!s.isEmpty()) out.add(s);
                }
            }
        } else if (val.isTextual()) {
            for (String part : val.asText().split(",")) {
                String s = part.trim();
                if (!s.isEmpty()) out.add(s);
            }
        }
        return out;
    }

    private static void addStringProp(ObjectNode props, String name, String desc) {
        ObjectNode prop = props.putObject(name);
        prop.put("type", "string");
        prop.put("description", desc);
    }

    private static void addIntProp(ObjectNode props, String name, String desc) {
        ObjectNode prop = props.putObject(name);
        prop.put("type", "integer");
        prop.put("description", desc);
    }

    private static void addNumProp(ObjectNode props, String name, String desc) {
        ObjectNode prop = props.putObject(name);
        prop.put("type", "number");
        prop.put("description", desc);
    }

    private static void addBoolProp(ObjectNode props, String name, String desc) {
        ObjectNode prop = props.putObject(name);
        prop.put("type", "boolean");
        prop.put("description", desc);
    }
}
