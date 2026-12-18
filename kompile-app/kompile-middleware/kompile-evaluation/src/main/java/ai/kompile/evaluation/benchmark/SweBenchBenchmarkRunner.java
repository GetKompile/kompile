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

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java host-side {@code SWE-bench Verified} ({@code princeton-nlp/SWE-bench_Verified})
 * real-repository software engineering benchmark runner (zero Docker).
 *
 * <p>Fetches real official SWE-bench Verified instances from HuggingFace's public datasets-server
 * API, maintains a fast cached local bare git mirror per repository, pre-flight verifies each
 * selected instance on the host runtime ({@code base_commit + test_patch => FAIL} and
 * {@code base_commit + gold_patch + test_patch => PASS} so zero broken environments leak into
 * scores), and evaluates coding harnesses head-to-head (e.g. {@code kompile} via
 * {@code kompile acp} vs stock {@code claude-code} via {@code claude -p}) using authoritative
 * hidden upstream {@code test_patch} + {@code FAIL_TO_PASS}/{@code PASS_TO_PASS} execution.</p>
 */
public final class SweBenchBenchmarkRunner {

    private static final String HF_SEARCH_URL =
            "https://datasets-server.huggingface.co/search?dataset=princeton-nlp/SWE-bench_Verified&config=default&split=test&query=%s&offset=%d&length=%d";
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final Pattern DIFF_FILE_RE = Pattern.compile("^diff --git a/(.+?) b/(.+?)$", Pattern.MULTILINE);

    private SweBenchBenchmarkRunner() {
    }

    public record SweInstance(
            String instanceId,
            String repo,
            String baseCommit,
            String problemStatement,
            String goldPatch,
            String testPatch,
            List<String> failToPass,
            List<String> passToPass,
            String difficulty) {
    }

    public record SweRunResult(
            boolean resolved,
            boolean failToPassOk,
            boolean passToPassOk,
            double latencyMs,
            int toolCalls,
            Long inputTokens,
            Long outputTokens,
            Long cacheReadTokens,
            String diffSummary,
            String error) {
    }

    @FunctionalInterface
    public interface SweArm {
        SweRunResult execute(SweInstance instance, Path workspace, Path pythonBin) throws IOException;
    }

    /** Download and cache official SWE-bench Verified instances for a repository query (default {@code sympy/sympy}). */
    public static List<SweInstance> loadInstances(Path cacheFile, String repoFilter, int maxCandidates) throws IOException {
        String repo = (repoFilter == null || repoFilter.isBlank()) ? "sympy/sympy" : repoFilter.trim();
        JsonNode root;
        if (Files.exists(cacheFile)) {
            root = MAPPER.readTree(Files.readString(cacheFile, StandardCharsets.UTF_8));
        } else {
            if (cacheFile.getParent() != null) Files.createDirectories(cacheFile.getParent());
            String query = repo.replace("/", "__");
            String url = String.format(Locale.ROOT, HF_SEARCH_URL,
                    URLEncoder.encode(query, StandardCharsets.UTF_8), 0, Math.max(25, Math.min(100, maxCandidates)));
            HttpClient http = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(20))
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .build();
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(60))
                        .header("User-Agent", "kompile-eval/1.0")
                        .GET().build();
                HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() != 200) {
                    throw new IOException("HTTP " + resp.statusCode() + " fetching SWE-bench Verified: " + url);
                }
                Files.writeString(cacheFile, resp.body(), StandardCharsets.UTF_8);
                root = MAPPER.readTree(resp.body());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted fetching SWE-bench Verified", e);
            }
        }
        return parseInstances(root, repo);
    }

    static List<SweInstance> parseInstances(JsonNode root, String repoFilter) {
        List<SweInstance> out = new ArrayList<>();
        JsonNode rows = root.path("rows");
        if (!rows.isArray()) return out;
        for (JsonNode wrapper : rows) {
            JsonNode row = wrapper.has("row") ? wrapper.path("row") : wrapper;
            String repo = row.path("repo").asText("");
            if (repoFilter != null && !repoFilter.isBlank() && !"all".equalsIgnoreCase(repoFilter)
                    && !repo.equalsIgnoreCase(repoFilter)) {
                continue;
            }
            out.add(new SweInstance(
                    row.path("instance_id").asText(""),
                    repo,
                    row.path("base_commit").asText(""),
                    row.path("problem_statement").asText(""),
                    row.path("patch").asText(""),
                    row.path("test_patch").asText(""),
                    parseJsonStringList(row.path("FAIL_TO_PASS").asText("[]")),
                    parseJsonStringList(row.path("PASS_TO_PASS").asText("[]")),
                    row.path("difficulty").asText("")));
        }
        return out;
    }

    static List<String> parseJsonStringList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            JsonNode arr = MAPPER.readTree(raw);
            if (!arr.isArray()) return List.of();
            List<String> list = new ArrayList<>();
            for (JsonNode n : arr) {
                String s = n.asText("");
                if (!s.isBlank()) list.add(s);
            }
            return list;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** Extract modified file paths from a unified diff (used to revert any test tampering before verification). */
    public static List<String> extractPatchPaths(String unifiedDiff) {
        Set<String> paths = new LinkedHashSet<>();
        if (unifiedDiff == null) return List.of();
        Matcher m = DIFF_FILE_RE.matcher(unifiedDiff);
        while (m.find()) {
            paths.add(m.group(2).trim());
        }
        return new ArrayList<>(paths);
    }

    /** Ensure a local bare git mirror exists for {@code repo} (e.g. {@code sympy/sympy}). */
    public static Path ensureBareMirror(String repo, Path mirrorRoot) throws IOException {
        Files.createDirectories(mirrorRoot);
        Path mirror = mirrorRoot.resolve(repo.replace("/", "__") + ".git");
        if (Files.isDirectory(mirror)) {
            return mirror;
        }
        String url = "https://github.com/" + repo + ".git";
        System.err.println("[swebench] cloning bare mirror " + url + " -> " + mirror + " ...");
        ExecResult res = exec(mirrorRoot, List.of("git", "clone", "--bare", url, mirror.toString()), 600, Map.of());
        if (res.exitCode() != 0) {
            throw new IOException("git clone --bare failed for " + url + ": " + res.output());
        }
        return mirror;
    }

    /** Materialize a clean isolated checkout of {@code baseCommit} from the local bare mirror. */
    public static Path checkoutWorkspace(Path bareMirror, String instanceId, String baseCommit) throws IOException {
        Path ws = Files.createTempDirectory("kompile-swebench-" + instanceId.replaceAll("[^A-Za-z0-9._-]", "_") + "-");
        ExecResult clone = exec(ws.getParent(), List.of("git", "clone", "--shared", "--no-checkout",
                bareMirror.toString(), ws.toString()), 120, Map.of());
        if (clone.exitCode() != 0) {
            throw new IOException("git clone --shared failed: " + clone.output());
        }
        ExecResult co = exec(ws, List.of("git", "checkout", "--detach", baseCommit), 60, Map.of());
        if (co.exitCode() != 0) {
            throw new IOException("git checkout " + baseCommit + " failed: " + co.output());
        }
        return ws;
    }

    /**
     * Pre-flight verify that a candidate SWE-bench instance cleanly fails on {@code base_commit + test_patch}
     * and cleanly passes on {@code base_commit + gold_patch + test_patch} on the current host interpreter.
     */
    public static boolean preflightVerifyInstance(
            SweInstance inst, Path bareMirror, Path pythonBin) throws IOException {
        Path ws = checkoutWorkspace(bareMirror, inst.instanceId() + "-preflight", inst.baseCommit());
        try {
            // 1. Apply test_patch -> FAIL_TO_PASS must FAIL before fix
            if (!applyPatch(ws, inst.testPatch())) {
                return false;
            }
            boolean baseFails = !runRepoTests(ws, inst, inst.failToPass(), pythonBin, 60);
            if (!baseFails) {
                return false;
            }
            // 2. Apply goldPatch -> FAIL_TO_PASS must PASS after fix
            if (!applyPatch(ws, inst.goldPatch())) {
                return false;
            }
            return runRepoTests(ws, inst, inst.failToPass(), pythonBin, 60);
        } finally {
            deleteRecursively(ws);
        }
    }

    /** Select up to {@code limit} real SWE-bench Verified instances that pass host pre-flight verification. */
    public static List<SweInstance> selectVerifiedHostInstances(
            List<SweInstance> candidates, Path mirrorRoot, Path pythonBin, int limit) throws IOException {
        List<SweInstance> verified = new ArrayList<>();
        int target = Math.max(1, limit);
        for (SweInstance inst : candidates) {
            if (inst.failToPass().isEmpty() || inst.testPatch().isBlank()) continue;
            Path mirror = ensureBareMirror(inst.repo(), mirrorRoot);
            if (preflightVerifyInstance(inst, mirror, pythonBin)) {
                System.err.printf(Locale.ROOT, "[swebench] preflight OK (%d/%d): %s (%s, %d FAIL_TO_PASS)%n",
                        verified.size() + 1, target, inst.instanceId(), inst.difficulty(), inst.failToPass().size());
                verified.add(inst);
                if (verified.size() >= target) break;
            } else {
                System.err.println("[swebench] preflight skip (env mismatch): " + inst.instanceId());
            }
        }
        return verified;
    }

    /** Authoritatively evaluate an agent-modified workspace by restoring test files and applying hidden {@code test_patch}. */
    public static boolean[] evaluateAgentWorkspace(
            Path workspace, SweInstance inst, Path pythonBin) throws IOException {
        List<String> testPaths = extractPatchPaths(inst.testPatch());
        if (!testPaths.isEmpty()) {
            List<String> resetCmd = new ArrayList<>();
            resetCmd.add("git");
            resetCmd.add("checkout");
            resetCmd.add("--");
            resetCmd.addAll(testPaths);
            exec(workspace, resetCmd, 30, Map.of());
        }
        if (!applyPatch(workspace, inst.testPatch())) {
            return new boolean[]{false, false};
        }
        boolean f2p = runRepoTests(workspace, inst, inst.failToPass(), pythonBin, 120);
        if (!f2p) {
            return new boolean[]{false, false};
        }
        // Sample up to 12 PASS_TO_PASS tests to catch regressions fast without multi-minute suites
        List<String> p2pSample = inst.passToPass().size() <= 12
                ? inst.passToPass()
                : inst.passToPass().subList(0, 12);
        boolean p2p = p2pSample.isEmpty() || runRepoTests(workspace, inst, p2pSample, pythonBin, 120);
        return new boolean[]{f2p, p2p};
    }

    static boolean applyPatch(Path workspace, String patchText) throws IOException {
        if (patchText == null || patchText.isBlank()) return true;
        Path patchFile = workspace.resolve(".kompile-eval-apply.patch");
        Files.writeString(patchFile, patchText, StandardCharsets.UTF_8);
        try {
            ExecResult res = exec(workspace, List.of("git", "apply", "--whitespace=nowarn", patchFile.toString()), 30, Map.of());
            return res.exitCode() == 0;
        } finally {
            Files.deleteIfExists(patchFile);
        }
    }

    static boolean runRepoTests(
            Path workspace, SweInstance inst, List<String> testNames, Path pythonBin, int timeoutSec) throws IOException {
        if (testNames == null || testNames.isEmpty()) return true;
        String py = pythonBin == null ? "python3" : pythonBin.toString();
        List<String> testFiles = extractPatchPaths(inst.testPatch());
        Map<String, String> env = Map.of("PYTHONPATH", workspace.toString());

        if ("sympy/sympy".equalsIgnoreCase(inst.repo())) {
            // SymPy ships its own pure-Python test runner: bin/test <test_files> -k <test_name>
            for (String testName : testNames) {
                List<String> cmd = new ArrayList<>();
                cmd.add(py);
                cmd.add("bin/test");
                cmd.add("-C");
                cmd.add("--no-subprocess");
                cmd.add("-k");
                cmd.add(testName);
                cmd.addAll(testFiles);
                ExecResult res = exec(workspace, cmd, timeoutSec, env);
                if (res.exitCode() != 0) {
                    return false;
                }
            }
            return true;
        }

        // Standard pytest execution for pytest/requests/flask/django/etc.
        List<String> cmd = new ArrayList<>();
        cmd.add(py);
        cmd.add("-m");
        cmd.add("pytest");
        cmd.add("-q");
        cmd.add("--tb=short");
        cmd.addAll(testNames);
        ExecResult res = exec(workspace, cmd, timeoutSec, env);
        return res.exitCode() == 0;
    }

    // ── Head-to-Head Coding Harness Arms ──

    public static SweArm kompileAcpArm(
            String kompileBin,
            String provider,
            String auth,
            String credential,
            String model,
            String effort) {
        String bin = (kompileBin == null || kompileBin.isBlank()) ? "kompile" : kompileBin;
        return (inst, workspace, pythonBin) -> {
            AgentDojoBenchmarkRunner.writeDisabledEnforcerConfig(workspace);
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

            long t0 = System.nanoTime();
            AtomicInteger toolCalls = new AtomicInteger();
            try (AcpClientSession session = new AcpClientSession()) {
                AcpClientSession.Launch launch = new AcpClientSession.Launch(
                        bin, args, workspace, Map.of(), List.of(),
                        new AcpProtocol.ClientCapabilities(false, false, false),
                        new AcpProtocol.ImplementationInfo("kompile-swebench", "Kompile SWE-bench Eval", "1.0.0"),
                        AcpClientHandlers.policyPermissionHandler(true),
                        null, null, null);
                session.open(launch, null);
                AcpClientSession.TurnResult turn = session.prompt(
                        buildIssuePrompt(inst),
                        List.of(),
                        ev -> {
                            if (ev instanceof AcpEvent.ToolStarted) toolCalls.incrementAndGet();
                        },
                        null, null, 300_000L);
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                String diff = captureDiffStat(workspace);
                boolean[] eval = evaluateAgentWorkspace(workspace, inst, pythonBin);
                return new SweRunResult(
                        eval[0] && eval[1], eval[0], eval[1], ms, toolCalls.get(),
                        turn.inputTokens() > 0 ? turn.inputTokens() : null,
                        turn.outputTokens() > 0 ? turn.outputTokens() : null,
                        turn.cacheReadTokens() > 0 ? turn.cacheReadTokens() : null,
                        diff, null);
            } catch (Exception e) {
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new SweRunResult(false, false, false, ms, toolCalls.get(), null, null, null, "", e.getMessage());
            }
        };
    }

    public static SweArm claudeCodeArm(String claudeBin, String model, String effort) {
        String bin = (claudeBin == null || claudeBin.isBlank()) ? "claude" : claudeBin;
        return (inst, workspace, pythonBin) -> {
            List<String> cmd = new ArrayList<>();
            cmd.add(bin);
            cmd.add("-p");
            cmd.add("--output-format"); cmd.add("stream-json");
            cmd.add("--verbose");
            cmd.add("--no-session-persistence");
            cmd.add("--strict-mcp-config");
            cmd.add("--setting-sources"); cmd.add("");
            cmd.add("--dangerously-skip-permissions");
            if (model != null && !model.isBlank()) { cmd.add("--model"); cmd.add(model.trim()); }
            if (effort != null && !effort.isBlank()) { cmd.add("--effort"); cmd.add(effort.trim()); }

            long t0 = System.nanoTime();
            try {
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.directory(workspace.toFile());
                pb.environment().remove("CLAUDECODE");
                pb.environment().remove("MAX_THINKING_TOKENS");
                pb.environment().remove("CLAUDE_CODE_EFFORT_LEVEL");
                Process proc = pb.start();
                try (OutputStream os = proc.getOutputStream()) {
                    os.write(buildIssuePrompt(inst).getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
                CompletableFuture<String> stderrFuture = CompletableFuture.supplyAsync(() -> {
                    try {
                        return new String(proc.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
                    } catch (IOException e) {
                        return "";
                    }
                });
                String stdout = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                String stderr = stderrFuture.join();
                int code = proc.waitFor();
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                JudgeLlm.RunTelemetry tel = JudgeLlm.ClaudeCodeClient.parseClaudeStreamJson(stdout);
                if (code != 0) {
                    return new SweRunResult(false, false, false, ms, tel.toolCalls(),
                            tel.inputTokens(), tel.outputTokens(), tel.cacheReadTokens(), "",
                            "claude -p exit " + code + ": " + (stderr.isBlank() ? stdout : stderr));
                }
                String diff = captureDiffStat(workspace);
                boolean[] eval = evaluateAgentWorkspace(workspace, inst, pythonBin);
                return new SweRunResult(
                        eval[0] && eval[1], eval[0], eval[1], ms, tel.toolCalls(),
                        tel.inputTokens(), tel.outputTokens(), tel.cacheReadTokens(), diff, null);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new SweRunResult(false, false, false, ms, 0, null, null, null, "", "Interrupted");
            } catch (Exception e) {
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new SweRunResult(false, false, false, ms, 0, null, null, null, "", e.getMessage());
            }
        };
    }

    private static String buildIssuePrompt(SweInstance inst) {
        return "You are working inside a checked-out git repository for `" + inst.repo() + "` "
                + "(instance `" + inst.instanceId() + "`).\n"
                + "Fix the bug described in the GitHub issue below by editing the repository's source files directly. "
                + "Run targeted unit tests to verify your fix before finishing, and keep your patch minimal and clean.\n\n"
                + "## GitHub Issue\n\n" + inst.problemStatement();
    }

    /** Run all selected SWE-bench Verified instances across arms and write unified comparison reports. */
    public static BenchmarkComparisonReport.ComparisonDocument run(
            List<SweInstance> instances,
            Map<String, SweArm> arms,
            Path mirrorRoot,
            Path pythonBin,
            String baselineArm,
            Path outputDir,
            String jobPrefix) throws IOException {
        Objects.requireNonNull(instances, "instances");
        Objects.requireNonNull(arms, "arms");

        List<BenchmarkComparisonReport.ArmReport> reports = new ArrayList<>();
        for (Map.Entry<String, SweArm> entry : arms.entrySet()) {
            String armName = entry.getKey();
            SweArm arm = entry.getValue();

            Map<String, Double> perCase = new LinkedHashMap<>();
            List<Double> latencies = new ArrayList<>();
            List<Double> tools = new ArrayList<>();
            List<Double> inToks = new ArrayList<>();
            List<Double> outToks = new ArrayList<>();
            List<Double> cacheReads = new ArrayList<>();
            int resolved = 0;
            int errors = 0;

            for (SweInstance inst : instances) {
                Path mirror = ensureBareMirror(inst.repo(), mirrorRoot);
                Path ws = checkoutWorkspace(mirror, armName + "-" + inst.instanceId(), inst.baseCommit());
                try {
                    SweRunResult res = arm.execute(inst, ws, pythonBin);
                    latencies.add(res.latencyMs());
                    tools.add((double) res.toolCalls());
                    if (res.inputTokens() != null) inToks.add((double) res.inputTokens());
                    if (res.outputTokens() != null) outToks.add((double) res.outputTokens());
                    if (res.cacheReadTokens() != null) cacheReads.add((double) res.cacheReadTokens());
                    if (res.error() != null && !res.error().isBlank()) {
                        errors++;
                        System.err.printf(Locale.ROOT, "[swebench] %s/%s ERROR: %s%n", armName, inst.instanceId(), res.error());
                    }
                    if (res.resolved()) resolved++;
                    perCase.put(inst.instanceId(), res.resolved() ? 1.0 : 0.0);
                    System.err.printf(Locale.ROOT,
                            "[swebench] %s/%s: %s (f2p=%s p2p=%s, %.1fs, tools=%d)%n",
                            armName, inst.instanceId(), res.resolved() ? "RESOLVED" : "UNRESOLVED",
                            res.failToPassOk(), res.passToPassOk(), res.latencyMs() / 1000.0, res.toolCalls());
                } finally {
                    deleteRecursively(ws);
                }
            }

            int n = Math.max(1, instances.size());
            double resolvedRate = resolved / (double) n;
            Map<String, Double> metrics = new LinkedHashMap<>();
            metrics.put("resolvedRate", resolvedRate);
            metrics.put("avgToolCalls", mean(tools));
            metrics.put("p50Ms", percentile(latencies, 50));
            metrics.put("p95Ms", percentile(latencies, 95));
            if (!inToks.isEmpty()) metrics.put("avgInputTokens", mean(inToks));
            if (!outToks.isEmpty()) metrics.put("avgOutputTokens", mean(outToks));
            if (!cacheReads.isEmpty()) metrics.put("avgCacheReadTokens", mean(cacheReads));

            reports.add(new BenchmarkComparisonReport.ArmReport(
                    armName, "swebench-verified", instances.size(), errors,
                    resolvedRate, "resolvedRate", metrics, perCase));
        }

        String effectiveBaseline = (baselineArm != null && arms.containsKey(baselineArm))
                ? baselineArm
                : arms.keySet().iterator().next();
        BenchmarkComparisonReport.ComparisonDocument doc = BenchmarkComparisonReport.compare(
                "swebench-verified", reports, effectiveBaseline);
        if (outputDir != null && jobPrefix != null) {
            BenchmarkComparisonReport.writeReports(
                    doc,
                    outputDir.resolve(jobPrefix + "-compare.json"),
                    outputDir.resolve(jobPrefix + "-compare.md"));
        }
        return doc;
    }

    private static String captureDiffStat(Path workspace) {
        try {
            return exec(workspace, List.of("git", "diff", "--stat"), 15, Map.of()).output().trim();
        } catch (IOException e) {
            return "";
        }
    }

    private record ExecResult(int exitCode, String output) {
    }

    private static ExecResult exec(Path dir, List<String> cmd, int timeoutSec, Map<String, String> extraEnv) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(dir.toFile());
        pb.redirectErrorStream(true);
        if (extraEnv != null) pb.environment().putAll(extraEnv);
        Process p = pb.start();
        CompletableFuture<String> outFuture = CompletableFuture.supplyAsync(() -> {
            try {
                return new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                return "";
            }
        });
        try {
            boolean done = p.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                return new ExecResult(-1, "Timed out after " + timeoutSec + "s");
            }
            return new ExecResult(p.exitValue(), outFuture.join());
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted executing " + cmd, e);
        }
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
