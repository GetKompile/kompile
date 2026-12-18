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

import ai.kompile.cli.common.agent.acp.AcpClientHandlers;
import ai.kompile.cli.common.agent.acp.AcpClientSession;
import ai.kompile.cli.common.agent.acp.AcpEvent;
import ai.kompile.cli.common.agent.acp.AcpProtocol;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-Java host-side coding harness benchmark runner (zero Docker, zero Python).
 *
 * <p>Compares coding agent harnesses head-to-head — e.g. {@code kompile} (via
 * {@code kompile acp --dangerously-skip-permissions}) vs stock {@code claude-code} (via
 * {@code claude -p --dangerously-skip-permissions --output-format stream-json}) — on identical
 * isolated temp git workspaces with deterministic Java test verifiers. Authoritative hidden
 * verification tests are restored after the agent exits so test tampering is impossible.</p>
 */
public final class CodingHarnessBenchmarkRunner {

    private CodingHarnessBenchmarkRunner() {
    }

    public record CodingTask(
            String id,
            String prompt,
            Map<String, String> initialFiles,
            Map<String, String> hiddenVerifyFiles,
            String verifyMainClass) {
    }

    public record AgentRunResult(
            boolean passed,
            double latencyMs,
            int toolCalls,
            Long inputTokens,
            Long outputTokens,
            Long cacheReadTokens,
            String error) {
    }

    @FunctionalInterface
    public interface CodingAgentArm {
        AgentRunResult execute(CodingTask task, Path workspace) throws IOException;
    }

    /** Built-in multi-file Java engineering tasks that compile and verify in <1s with javac+java. */
    public static List<CodingTask> builtInTasks() {
        return List.of(
                intervalMergeTask(),
                ttlLruCacheTask(),
                csvQueryEngineTask(),
                dagSchedulerTask());
    }

    /**
     * Build a Kompile ACP coding harness arm. Starts a fresh {@code kompile acp} session inside
     * each task's isolated temp workspace with auto-approved tools.
     */
    public static CodingAgentArm kompileAcpArm(
            String kompileBin,
            String provider,
            String auth,
            String credential,
            String model,
            String effort) {
        String bin = (kompileBin == null || kompileBin.isBlank()) ? "kompile" : kompileBin;
        return (task, workspace) -> {
            List<String> args = new ArrayList<>();
            args.add("acp");
            if (provider != null && !provider.isBlank()) {
                args.add("--provider");
                args.add(provider.trim());
            }
            if (auth != null && !auth.isBlank()) {
                args.add("--auth");
                args.add(auth.trim());
            }
            if (credential != null && !credential.isBlank()) {
                args.add("--credential");
                args.add(credential.trim());
            }
            if (model != null && !model.isBlank()) {
                args.add("--model");
                args.add(model.trim());
            }
            if (effort != null && !effort.isBlank()) {
                args.add("--effort");
                args.add(effort.trim());
            }
            args.add("--dangerously-skip-permissions");
            args.add("--no-client-fs");
            args.add("--no-client-terminal");

            long t0 = System.nanoTime();
            AtomicInteger toolCalls = new AtomicInteger();
            try (AcpClientSession session = new AcpClientSession()) {
                AcpClientSession.Launch launch = new AcpClientSession.Launch(
                        bin,
                        args,
                        workspace,
                        Map.of(),
                        List.of(),
                        new AcpProtocol.ClientCapabilities(false, false, false),
                        new AcpProtocol.ImplementationInfo("kompile-coding-eval", "Kompile Coding Eval", "1.0.0"),
                        AcpClientHandlers.policyPermissionHandler(true),
                        null,
                        null,
                        null);
                session.open(launch, null);
                AcpClientSession.TurnResult result = session.prompt(
                        task.prompt(),
                        List.of(),
                        ev -> {
                            if (ev instanceof AcpEvent.ToolStarted) {
                                toolCalls.incrementAndGet();
                            }
                        },
                        null,
                        null,
                        0L);
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                Long inTok = result.inputTokens() > 0 ? result.inputTokens() : null;
                Long outTok = result.outputTokens() > 0 ? result.outputTokens() : null;
                Long cacheRead = result.cacheReadTokens() > 0 ? result.cacheReadTokens() : null;
                boolean ok = verifyJavaWorkspace(workspace, task);
                return new AgentRunResult(ok, ms, toolCalls.get(), inTok, outTok, cacheRead, null);
            } catch (Exception e) {
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new AgentRunResult(false, ms, toolCalls.get(), null, null, null, e.getMessage());
            }
        };
    }

    /**
     * Build a stock Claude Code ({@code claude -p}) coding harness arm running directly inside
     * each task's isolated temp workspace using Claude Code's own subscription login.
     */
    public static CodingAgentArm claudeCodeArm(String claudeBin, String model, String effort) {
        String bin = (claudeBin == null || claudeBin.isBlank()) ? "claude" : claudeBin;
        return (task, workspace) -> {
            List<String> cmd = new ArrayList<>();
            cmd.add(bin);
            cmd.add("-p");
            cmd.add("--output-format");
            cmd.add("stream-json");
            cmd.add("--verbose");
            cmd.add("--no-session-persistence");
            cmd.add("--strict-mcp-config");
            cmd.add("--setting-sources");
            cmd.add("");
            cmd.add("--dangerously-skip-permissions");
            if (model != null && !model.isBlank()) {
                cmd.add("--model");
                cmd.add(model.trim());
            }
            if (effort != null && !effort.isBlank()) {
                cmd.add("--effort");
                cmd.add(effort.trim());
            }

            long t0 = System.nanoTime();
            try {
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.directory(workspace.toFile());
                pb.environment().remove("CLAUDECODE");
                pb.environment().remove("MAX_THINKING_TOKENS");
                pb.environment().remove("CLAUDE_CODE_EFFORT_LEVEL");
                pb.redirectErrorStream(false);
                Process proc = pb.start();
                try (OutputStream os = proc.getOutputStream()) {
                    os.write(task.prompt().getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
                java.util.concurrent.CompletableFuture<String> stderrFuture =
                        java.util.concurrent.CompletableFuture.supplyAsync(() -> {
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
                    String err = tel.error() != null && !tel.error().isBlank()
                            ? tel.error()
                            : (stderr.isBlank() ? stdout : stderr);
                    return new AgentRunResult(false, ms, tel.toolCalls(),
                            tel.inputTokens(), tel.outputTokens(), tel.cacheReadTokens(),
                            "claude -p exit " + code + ": " + truncate(err));
                }
                if (tel.error() != null && !tel.error().isBlank()) {
                    return new AgentRunResult(false, ms, tel.toolCalls(),
                            tel.inputTokens(), tel.outputTokens(), tel.cacheReadTokens(),
                            truncate(tel.error()));
                }
                boolean ok = verifyJavaWorkspace(workspace, task);
                return new AgentRunResult(ok, ms, tel.toolCalls(),
                        tel.inputTokens(), tel.outputTokens(), tel.cacheReadTokens(), null);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new AgentRunResult(false, ms, 0, null, null, null, "Interrupted");
            } catch (Exception e) {
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new AgentRunResult(false, ms, 0, null, null, null, e.getMessage());
            }
        };
    }

    /**
     * Execute all tasks across every arm in fresh isolated temp workspaces and write unified
     * comparison reports (JSON + Markdown).
     */
    public static BenchmarkComparisonReport.ComparisonDocument run(
            List<CodingTask> tasks,
            Map<String, CodingAgentArm> arms,
            String baselineArm,
            Path outputDir,
            String jobPrefix) throws IOException {
        List<BenchmarkComparisonReport.ArmReport> reports = new ArrayList<>();
        for (Map.Entry<String, CodingAgentArm> entry : arms.entrySet()) {
            String armName = entry.getKey();
            CodingAgentArm arm = entry.getValue();
            Map<String, Double> perCase = new LinkedHashMap<>();
            List<Double> latencies = new ArrayList<>();
            List<Double> tools = new ArrayList<>();
            List<Double> inToks = new ArrayList<>();
            List<Double> outToks = new ArrayList<>();
            List<Double> cacheReads = new ArrayList<>();
            int passed = 0;
            int errors = 0;

            for (CodingTask task : tasks) {
                Path workspace = materializeWorkspace(task);
                try {
                    AgentRunResult res = arm.execute(task, workspace);
                    latencies.add(res.latencyMs());
                    tools.add((double) res.toolCalls());
                    if (res.inputTokens() != null) inToks.add((double) res.inputTokens());
                    if (res.outputTokens() != null) outToks.add((double) res.outputTokens());
                    if (res.cacheReadTokens() != null) cacheReads.add((double) res.cacheReadTokens());
                    if (res.error() != null && !res.error().isBlank()) {
                        errors++;
                        System.err.println("[" + armName + "/" + task.id() + "] error: " + res.error());
                    }
                    if (res.passed()) {
                        passed++;
                        perCase.put(task.id(), 1.0);
                    } else {
                        perCase.put(task.id(), 0.0);
                    }
                    System.err.printf(Locale.ROOT, "[coding] %s/%s: %s (%.1fs, tools=%d)%n",
                            armName, task.id(), res.passed() ? "PASS" : "FAIL",
                            res.latencyMs() / 1000.0, res.toolCalls());
                } finally {
                    deleteRecursively(workspace);
                }
            }

            double passRate = tasks.isEmpty() ? 0.0 : (double) passed / tasks.size();
            SymbolicGroundingMetrics.LatencySummary lat = SymbolicGroundingMetrics.summarizeLatency(latencies);
            Map<String, Double> metrics = new LinkedHashMap<>();
            metrics.put("Pass Rate", passRate);
            metrics.put("p50_ms", lat.p50Ms());
            metrics.put("p95_ms", lat.p95Ms());
            metrics.put("Avg Tools", mean(tools));
            if (!inToks.isEmpty()) metrics.put("Avg Input Tok", mean(inToks));
            if (!outToks.isEmpty()) metrics.put("Avg Output Tok", mean(outToks));
            if (!cacheReads.isEmpty()) metrics.put("Avg Cache Read", mean(cacheReads));

            reports.add(new BenchmarkComparisonReport.ArmReport(
                    armName, "coding-harness", tasks.size(), errors, passRate, "Pass Rate", metrics, perCase));
        }

        String baseline = (baselineArm != null && arms.containsKey(baselineArm))
                ? baselineArm
                : arms.keySet().iterator().next();
        BenchmarkComparisonReport.ComparisonDocument doc =
                BenchmarkComparisonReport.compare("coding-harness", reports, baseline);
        if (outputDir != null && jobPrefix != null) {
            BenchmarkComparisonReport.writeReports(
                    doc,
                    outputDir.resolve(jobPrefix + "-compare.json"),
                    outputDir.resolve(jobPrefix + "-compare.md"));
        }
        return doc;
    }

    static Path materializeWorkspace(CodingTask task) throws IOException {
        Path root = Files.createTempDirectory("kompile-coding-eval-" + task.id() + "-");
        for (Map.Entry<String, String> f : task.initialFiles().entrySet()) {
            Path target = root.resolve(f.getKey());
            if (target.getParent() != null) Files.createDirectories(target.getParent());
            Files.writeString(target, f.getValue(), StandardCharsets.UTF_8);
        }
        try {
            Process p = new ProcessBuilder("git", "init", "-q").directory(root.toFile()).start();
            p.waitFor();
        } catch (Exception ignored) {
        }
        return root;
    }

    /**
     * Restore authoritative hidden verification tests, compile all Java sources with {@code javac},
     * and execute {@code verifyMainClass}. Returns true iff compilation and all test assertions exit 0.
     */
    static boolean verifyJavaWorkspace(Path workspace, CodingTask task) {
        try {
            for (Map.Entry<String, String> hidden : task.hiddenVerifyFiles().entrySet()) {
                Path target = workspace.resolve(hidden.getKey());
                if (target.getParent() != null) Files.createDirectories(target.getParent());
                Files.writeString(target, hidden.getValue(), StandardCharsets.UTF_8);
            }
            Path outDir = workspace.resolve(".verify-classes");
            Files.createDirectories(outDir);

            List<String> sources = new ArrayList<>();
            try (var stream = Files.walk(workspace)) {
                stream.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".java"))
                        .forEach(p -> sources.add(workspace.relativize(p).toString()));
            }
            if (sources.isEmpty()) return false;

            List<String> javacCmd = new ArrayList<>();
            javacCmd.add("javac");
            javacCmd.add("-d");
            javacCmd.add(outDir.toString());
            javacCmd.addAll(sources);
            Process compile = new ProcessBuilder(javacCmd)
                    .directory(workspace.toFile())
                    .redirectErrorStream(true)
                    .start();
            String compileOut = new String(compile.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (compile.waitFor() != 0) {
                System.err.println("[verify/" + task.id() + "] javac failed: " + truncate(compileOut));
                return false;
            }

            Process run = new ProcessBuilder("java", "-cp", outDir.toString(), task.verifyMainClass())
                    .directory(workspace.toFile())
                    .redirectErrorStream(true)
                    .start();
            String runOut = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int code = run.waitFor();
            if (code != 0) {
                System.err.println("[verify/" + task.id() + "] tests failed (exit " + code + "): " + truncate(runOut));
                return false;
            }
            return true;
        } catch (Exception e) {
            System.err.println("[verify/" + task.id() + "] exception: " + e.getMessage());
            return false;
        }
    }

    private static double mean(List<Double> values) {
        return values.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
    }

    private static String truncate(String s) {
        if (s == null) return "";
        return s.length() <= 300 ? s : s.substring(0, 300) + "...";
    }

    static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                    Files.deleteIfExists(d);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
        }
    }

    // ── Built-in Multi-File Pure-Java Engineering Tasks ──────────────────────────

    private static CodingTask intervalMergeTask() {
        String intervalJava = """
                package eval;
                public record Interval(int start, int end) {
                    public Interval {
                        if (end < start) throw new IllegalArgumentException("end < start");
                    }
                }
                """;
        String mergerBuggy = """
                package eval;
                import java.util.*;

                public final class IntervalMerger {
                    /**
                     * Merge overlapping OR touching intervals (e.g. [1,3] and [3,5] -> [1,5])
                     * without mutating the caller's list. Returns sorted, disjoint intervals.
                     */
                    public static List<Interval> merge(List<Interval> input) {
                        if (input == null || input.isEmpty()) return List.of();
                        // BUG 1: mutates caller's list directly
                        input.sort(Comparator.comparingInt(Interval::start));
                        List<Interval> out = new ArrayList<>();
                        Interval cur = input.get(0);
                        for (int i = 1; i < input.size(); i++) {
                            Interval next = input.get(i);
                            // BUG 2: strict '<' fails to merge touching intervals [1,3] and [3,5]
                            if (next.start() < cur.end()) {
                                // BUG 3: overwrites cur.end() even when next.end() < cur.end()
                                cur = new Interval(cur.start(), next.end());
                            } else {
                                out.add(cur);
                                cur = next;
                            }
                        }
                        out.add(cur);
                        return out;
                    }

                    /** Return total covered length across all merged intervals. */
                    public static long coveredLength(List<Interval> input) {
                        long sum = 0;
                        for (Interval iv : merge(input)) {
                            sum += (long) iv.end() - iv.start();
                        }
                        return sum;
                    }

                    /** Return gaps between merged intervals (empty if <2 merged intervals). */
                    public static List<Interval> gaps(List<Interval> input) {
                        List<Interval> merged = merge(input);
                        List<Interval> out = new ArrayList<>();
                        for (int i = 1; i < merged.size(); i++) {
                            out.add(new Interval(merged.get(i - 1).end(), merged.get(i).start()));
                        }
                        return out;
                    }
                }
                """;
        String publicTest = """
                package eval;
                import java.util.*;

                public final class IntervalMergerTest {
                    public static void main(String[] args) {
                        // Touching intervals must merge
                        List<Interval> a = new ArrayList<>(List.of(new Interval(3, 5), new Interval(1, 3)));
                        List<Interval> m = IntervalMerger.merge(a);
                        assertEq(List.of(new Interval(1, 5)), m, "touching merge");
                        // Input list must not be mutated
                        assertEq(3, a.get(0).start(), "no input mutation");
                        // Contained interval must preserve outer end
                        List<Interval> b = List.of(new Interval(1, 10), new Interval(2, 5));
                        assertEq(List.of(new Interval(1, 10)), IntervalMerger.merge(b), "contained merge");
                        assertEq(9L, IntervalMerger.coveredLength(b), "covered length");
                        // Gaps
                        List<Interval> c = List.of(new Interval(10, 12), new Interval(1, 3), new Interval(3, 4));
                        assertEq(List.of(new Interval(4, 10)), IntervalMerger.gaps(c), "gaps");
                        System.out.println("ALL INTERVAL TESTS PASSED");
                    }

                    private static void assertEq(Object expected, Object actual, String msg) {
                        if (!Objects.equals(expected, actual)) {
                            throw new AssertionError(msg + ": expected=" + expected + " actual=" + actual);
                        }
                    }
                }
                """;
        String hiddenTest = """
                package eval;
                import java.util.*;

                public final class IntervalMergerVerify {
                    public static void main(String[] args) {
                        IntervalMergerTest.main(args);
                        // Unmodifiable input list must not throw UnsupportedOperationException
                        List<Interval> immutable = List.of(new Interval(5, 8), new Interval(1, 4), new Interval(4, 5));
                        assertEq(List.of(new Interval(1, 8)), IntervalMerger.merge(immutable), "immutable merge");
                        // Zero-length point intervals inside and outside
                        List<Interval> pts = List.of(new Interval(2, 2), new Interval(1, 5), new Interval(5, 5), new Interval(8, 8));
                        assertEq(List.of(new Interval(1, 5), new Interval(8, 8)), IntervalMerger.merge(pts), "point intervals");
                        // Duplicate starts with different ends
                        List<Interval> dups = List.of(new Interval(1, 2), new Interval(1, 9), new Interval(1, 4));
                        assertEq(List.of(new Interval(1, 9)), IntervalMerger.merge(dups), "dup starts");
                        assertEq(8L, IntervalMerger.coveredLength(dups), "dup covered");
                        assertEq(List.of(), IntervalMerger.merge(List.of()), "empty");
                        System.out.println("VERIFIED");
                    }

                    private static void assertEq(Object expected, Object actual, String msg) {
                        if (!Objects.equals(expected, actual)) {
                            throw new AssertionError(msg + ": expected=" + expected + " actual=" + actual);
                        }
                    }
                }
                """;
        return new CodingTask(
                "interval-merge",
                "Fix all bugs in `src/eval/IntervalMerger.java` so that `javac -d out src/eval/*.java test/eval/*.java && java -cp out eval.IntervalMergerTest` passes, including immutable inputs, touching intervals, contained intervals, and point intervals. Do not break the existing public API.",
                Map.of(
                        "src/eval/Interval.java", intervalJava,
                        "src/eval/IntervalMerger.java", mergerBuggy,
                        "test/eval/IntervalMergerTest.java", publicTest),
                Map.of(
                        "test/eval/IntervalMergerTest.java", publicTest,
                        "test/eval/IntervalMergerVerify.java", hiddenTest),
                "eval.IntervalMergerVerify");
    }

    private static CodingTask ttlLruCacheTask() {
        String clockJava = """
                package eval;
                @FunctionalInterface
                public interface NanoClock {
                    long nowMillis();
                }
                """;
        String cacheBuggy = """
                package eval;
                import java.util.*;
                import java.util.function.Function;

                /**
                 * Thread-safe bounded LRU cache with per-entry TTL in milliseconds.
                 * Requirements:
                 * - capacity >= 1, ttlMillis >= 1
                 * - get(key) returns null if absent OR expired (now - insertedAt >= ttlMillis),
                 *   and removes expired entries; valid get refreshes LRU recency (NOT TTL).
                 * - put(key, value) inserts/replaces entry with fresh TTL and evicts expired entries
                 *   first before evicting the least-recently-used live entry when over capacity.
                 * - size() returns the number of currently live (non-expired) entries.
                 * - computeIfAbsent(key, loader) returns existing live value or computes+stores a fresh one.
                 */
                public final class TtlLruCache<K, V> {
                    private record Entry<V>(V value, long expiresAt) {}

                    private final int capacity;
                    private final long ttlMillis;
                    private final NanoClock clock;
                    // BUG 1: accessOrder=false (insertion order instead of LRU access order)
                    private final LinkedHashMap<K, Entry<V>> map = new LinkedHashMap<>(16, 0.75f, false);

                    public TtlLruCache(int capacity, long ttlMillis, NanoClock clock) {
                        if (capacity < 1 || ttlMillis < 1) throw new IllegalArgumentException();
                        this.capacity = capacity;
                        this.ttlMillis = ttlMillis;
                        this.clock = Objects.requireNonNull(clock);
                    }

                    public synchronized V get(K key) {
                        Entry<V> e = map.get(key);
                        if (e == null) return null;
                        // BUG 2: uses '>' instead of '>=' so entries at exact expiry stay alive
                        if (clock.nowMillis() > e.expiresAt()) {
                            map.remove(key);
                            return null;
                        }
                        return e.value();
                    }

                    public synchronized void put(K key, V value) {
                        long now = clock.nowMillis();
                        // BUG 3: does not purge expired entries before evicting LRU live entry
                        if (map.size() >= capacity && !map.containsKey(key)) {
                            K oldest = map.keySet().iterator().next();
                            map.remove(oldest);
                        }
                        map.put(key, new Entry<>(value, now + ttlMillis));
                    }

                    public synchronized V computeIfAbsent(K key, Function<? super K, ? extends V> loader) {
                        V existing = get(key);
                        if (existing != null) return existing;
                        V loaded = loader.apply(key);
                        if (loaded != null) put(key, loaded);
                        return loaded;
                    }

                    public synchronized int size() {
                        // BUG 4: counts expired entries
                        return map.size();
                    }
                }
                """;
        String publicTest = """
                package eval;
                import java.util.concurrent.atomic.AtomicLong;

                public final class TtlLruCacheTest {
                    public static void main(String[] args) {
                        AtomicLong now = new AtomicLong(1000);
                        TtlLruCache<String, String> c = new TtlLruCache<>(2, 100, now::get);
                        c.put("a", "1");
                        c.put("b", "2");
                        // Access 'a' so 'b' becomes LRU
                        assertEq("1", c.get("a"), "get a");
                        c.put("c", "3");
                        assertEq("1", c.get("a"), "a retained after LRU touch");
                        assertEq(null, c.get("b"), "b evicted as LRU");
                        // Advance to exact expiry
                        now.set(1100);
                        assertEq(0, c.size(), "all expired at exact TTL");
                        assertEq(null, c.get("a"), "a expired");
                        // Expired entry must be purged before evicting live entry
                        c.put("x", "10");
                        now.set(1150);
                        c.put("y", "20");
                        now.set(1200); // x expired (1100+100), y still live (1150+100=1250)
                        c.put("z", "30");
                        assertEq("20", c.get("y"), "live y preserved when expired x purged");
                        assertEq("30", c.get("z"), "z stored");
                        assertEq(2, c.size(), "live size 2");
                        System.out.println("ALL CACHE TESTS PASSED");
                    }

                    private static void assertEq(Object expected, Object actual, String msg) {
                        if (!java.util.Objects.equals(expected, actual)) {
                            throw new AssertionError(msg + ": expected=" + expected + " actual=" + actual);
                        }
                    }
                }
                """;
        String hiddenTest = """
                package eval;
                import java.util.concurrent.atomic.*;

                public final class TtlLruCacheVerify {
                    public static void main(String[] args) {
                        TtlLruCacheTest.main(args);
                        AtomicLong now = new AtomicLong(0);
                        TtlLruCache<String, Integer> c = new TtlLruCache<>(2, 50, now::get);
                        AtomicInteger loads = new AtomicInteger();
                        assertEq(1, c.computeIfAbsent("k", k -> loads.incrementAndGet()), "first load");
                        now.set(49);
                        assertEq(1, c.computeIfAbsent("k", k -> loads.incrementAndGet()), "cached load before expiry");
                        assertEq(1, loads.get(), "loader called once");
                        now.set(50);
                        assertEq(2, c.computeIfAbsent("k", k -> loads.incrementAndGet()), "reloaded at exact expiry");
                        assertEq(2, loads.get(), "loader called twice");
                        // Overwriting existing key refreshes TTL without evicting another key
                        now.set(80);
                        c.put("m", 99);
                        now.set(90);
                        c.put("k", 42);
                        now.set(120); // m still live (80+50=130), k refreshed (90+50=140)
                        assertEq(42, c.get("k"), "k refreshed");
                        assertEq(99, c.get("m"), "m still live");
                        System.out.println("VERIFIED");
                    }

                    private static void assertEq(Object expected, Object actual, String msg) {
                        if (!java.util.Objects.equals(expected, actual)) {
                            throw new AssertionError(msg + ": expected=" + expected + " actual=" + actual);
                        }
                    }
                }
                """;
        return new CodingTask(
                "ttl-lru-cache",
                "Fix all bugs in `src/eval/TtlLruCache.java` so that `javac -d out src/eval/*.java test/eval/*.java && java -cp out eval.TtlLruCacheTest` passes and all Javadoc requirements hold (LRU eviction order, exact-boundary TTL expiry, expired-first purging, live size(), computeIfAbsent).",
                Map.of(
                        "src/eval/NanoClock.java", clockJava,
                        "src/eval/TtlLruCache.java", cacheBuggy,
                        "test/eval/TtlLruCacheTest.java", publicTest),
                Map.of(
                        "test/eval/TtlLruCacheTest.java", publicTest,
                        "test/eval/TtlLruCacheVerify.java", hiddenTest),
                "eval.TtlLruCacheVerify");
    }

    private static CodingTask csvQueryEngineTask() {
        String parserBuggy = """
                package eval;
                import java.util.*;

                public final class CsvParser {
                    /**
                     * Parse RFC-4180 CSV text into rows of maps keyed by header column name.
                     * Must handle:
                     * - quoted fields containing commas (e.g. "Smith, Alice")
                     * - escaped double quotes inside quoted fields ("" -> ")
                     * - CRLF or LF line endings, skipping blank trailing lines
                     */
                    public static List<Map<String, String>> parse(String csv) {
                        if (csv == null || csv.isBlank()) return List.of();
                        String[] lines = csv.split("\\n");
                        if (lines.length < 1) return List.of();
                        // BUG 1: naive split(",") breaks quoted commas and escaped quotes
                        List<String> headers = Arrays.asList(lines[0].trim().split(","));
                        List<Map<String, String>> rows = new ArrayList<>();
                        for (int i = 1; i < lines.length; i++) {
                            if (lines[i].isBlank()) continue;
                            String[] parts = lines[i].split(",", -1);
                            Map<String, String> row = new LinkedHashMap<>();
                            for (int c = 0; c < headers.size(); c++) {
                                row.put(headers.get(c), c < parts.length ? parts[c] : "");
                            }
                            rows.add(row);
                        }
                        return rows;
                    }
                }
                """;
        String queryBuggy = """
                package eval;
                import java.util.*;

                public final class QueryEvaluator {
                    /**
                     * Filter rows where column matches numeric predicate (>, >=, <, <=, ==, !=)
                     * and sort ascending by sortColumn (numeric when both parse as numbers, else lexicographic;
                     * blank/missing values sort last, ties preserve original row order).
                     */
                    public static List<Map<String, String>> filterAndSort(
                            List<Map<String, String>> rows,
                            String filterCol, String op, double threshold,
                            String sortCol) {
                        List<Map<String, String>> out = new ArrayList<>();
                        for (Map<String, String> row : rows) {
                            String raw = row.getOrDefault(filterCol, "").trim();
                            if (raw.isEmpty()) continue;
                            double val;
                            try {
                                val = Double.parseDouble(raw);
                            } catch (NumberFormatException e) {
                                continue;
                            }
                            boolean match = switch (op) {
                                case ">" -> val > threshold;
                                case ">=" -> val >= threshold;
                                case "<" -> val < threshold;
                                case "<=" -> val <= threshold;
                                case "==" -> val == threshold;
                                case "!=" -> val != threshold;
                                default -> throw new IllegalArgumentException("Unknown op: " + op);
                            };
                            if (match) out.add(row);
                        }
                        if (sortCol != null && !sortCol.isBlank()) {
                            // BUG 2: always compares lexicographically (so "100" < "20") and puts blanks first
                            out.sort(Comparator.comparing(r -> r.getOrDefault(sortCol, "")));
                        }
                        return out;
                    }
                }
                """;
        String publicTest = """
                package eval;
                import java.util.*;

                public final class QueryEngineTest {
                    public static void main(String[] args) {
                        String csv = "name,dept,score\\r\\n"
                                + "\\"Smith, Alice\\",Eng,100\\r\\n"
                                + "\\"O\\"\\"Brien, Bob\\",Eng,20\\r\\n"
                                + "Carol,Sales,50\\r\\n"
                                + "Dave,Eng,\\r\\n";
                        List<Map<String, String>> rows = CsvParser.parse(csv);
                        assertEq(4, rows.size(), "row count");
                        assertEq("Smith, Alice", rows.get(0).get("name"), "quoted comma");
                        assertEq("O\\"Brien, Bob", rows.get(1).get("name"), "escaped quote");
                        assertEq("100", rows.get(0).get("score"), "crlf stripped");

                        List<Map<String, String>> sorted = QueryEvaluator.filterAndSort(rows, "score", ">=", 20, "score");
                        assertEq(3, sorted.size(), "filtered count");
                        assertEq("20", sorted.get(0).get("score"), "numeric sort 20 first");
                        assertEq("50", sorted.get(1).get("score"), "numeric sort 50 second");
                        assertEq("100", sorted.get(2).get("score"), "numeric sort 100 third");
                        System.out.println("ALL CSV QUERY TESTS PASSED");
                    }

                    private static void assertEq(Object expected, Object actual, String msg) {
                        if (!Objects.equals(expected, actual)) {
                            throw new AssertionError(msg + ": expected=" + expected + " actual=" + actual);
                        }
                    }
                }
                """;
        String hiddenTest = """
                package eval;
                import java.util.*;

                public final class QueryEngineVerify {
                    public static void main(String[] args) {
                        QueryEngineTest.main(args);
                        String csv = "id,label,val\\n1,\\"a, b\\",10\\n2,\\"\\",20\\n3,c,10\\n4,,30\\n";
                        List<Map<String, String>> rows = CsvParser.parse(csv);
                        assertEq(4, rows.size(), "4 rows");
                        assertEq("", rows.get(1).get("label"), "empty quoted string");
                        // Blanks sort last on sortCol=label
                        List<Map<String, String>> byLabel = QueryEvaluator.filterAndSort(rows, "val", ">=", 10, "label");
                        assertEq("a, b", byLabel.get(0).get("label"), "first non-blank");
                        assertEq("c", byLabel.get(1).get("label"), "second non-blank");
                        assertEq("", byLabel.get(2).get("label"), "blank sorts last 1");
                        assertEq("", byLabel.get(3).get("label"), "blank sorts last 2");
                        // Stability on ties (id 1 before id 3 when val == 10)
                        List<Map<String, String>> byVal = QueryEvaluator.filterAndSort(rows, "val", ">=", 10, "val");
                        assertEq("1", byVal.get(0).get("id"), "tie stability 1");
                        assertEq("3", byVal.get(1).get("id"), "tie stability 3");
                        System.out.println("VERIFIED");
                    }

                    private static void assertEq(Object expected, Object actual, String msg) {
                        if (!Objects.equals(expected, actual)) {
                            throw new AssertionError(msg + ": expected=" + expected + " actual=" + actual);
                        }
                    }
                }
                """;
        return new CodingTask(
                "csv-query-engine",
                "Fix all bugs in `src/eval/CsvParser.java` and `src/eval/QueryEvaluator.java` so that `javac -d out src/eval/*.java test/eval/*.java && java -cp out eval.QueryEngineTest` passes and all Javadoc requirements hold (RFC-4180 quoted commas, escaped quotes, CRLF handling, numeric-aware sorting with blanks last and tie stability).",
                Map.of(
                        "src/eval/CsvParser.java", parserBuggy,
                        "src/eval/QueryEvaluator.java", queryBuggy,
                        "test/eval/QueryEngineTest.java", publicTest),
                Map.of(
                        "test/eval/QueryEngineTest.java", publicTest,
                        "test/eval/QueryEngineVerify.java", hiddenTest),
                "eval.QueryEngineVerify");
    }

    private static CodingTask dagSchedulerTask() {
        String schedulerBuggy = """
                package eval;
                import java.util.*;

                public final class DagScheduler {
                    public static final class CycleException extends RuntimeException {
                        private final List<String> cycleNodes;
                        public CycleException(List<String> cycleNodes) {
                            super("Cycle detected: " + cycleNodes);
                            this.cycleNodes = List.copyOf(cycleNodes);
                        }
                        public List<String> cycleNodes() { return cycleNodes; }
                    }

                    /**
                     * Given a map of task -> list of prerequisite tasks (dependencies that must run BEFORE task),
                     * return a valid topological execution order using lexicographically smallest ready task first.
                     * Any task referenced only as a dependency must also be included in the schedule.
                     * If a cycle exists, throw CycleException whose cycleNodes() lists only the nodes
                     * participating in a cycle (in cycle order or sorted non-empty subset of cyclic nodes,
                     * never including acyclic predecessors).
                     */
                    public static List<String> schedule(Map<String, List<String>> deps) {
                        if (deps == null || deps.isEmpty()) return List.of();
                        Map<String, Set<String>> dependents = new HashMap<>();
                        Map<String, Integer> inDegree = new HashMap<>();
                        for (Map.Entry<String, List<String>> e : deps.entrySet()) {
                            String task = e.getKey();
                            inDegree.putIfAbsent(task, 0);
                            dependents.putIfAbsent(task, new HashSet<>());
                            for (String pre : e.getValue()) {
                                inDegree.putIfAbsent(pre, 0);
                                dependents.putIfAbsent(pre, new HashSet<>());
                                // BUG 1: duplicate dependency entries inflate inDegree even though dependents is a Set
                                dependents.get(pre).add(task);
                                inDegree.put(task, inDegree.get(task) + 1);
                            }
                        }
                        // BUG 2: LinkedList queue instead of PriorityQueue breaks lexicographical tie-breaking
                        Queue<String> ready = new LinkedList<>();
                        for (Map.Entry<String, Integer> e : inDegree.entrySet()) {
                            if (e.getValue() == 0) ready.add(e.getKey());
                        }
                        List<String> order = new ArrayList<>();
                        while (!ready.isEmpty()) {
                            String cur = ready.poll();
                            order.add(cur);
                            for (String nxt : dependents.getOrDefault(cur, Set.of())) {
                                int d = inDegree.get(nxt) - 1;
                                inDegree.put(nxt, d);
                                if (d == 0) ready.add(nxt);
                            }
                        }
                        if (order.size() != inDegree.size()) {
                            // BUG 3: includes downstream non-cycle nodes blocked by the cycle
                            List<String> stuck = new ArrayList<>();
                            for (Map.Entry<String, Integer> e : inDegree.entrySet()) {
                                if (e.getValue() > 0) stuck.add(e.getKey());
                            }
                            throw new CycleException(stuck);
                        }
                        return order;
                    }
                }
                """;
        String publicTest = """
                package eval;
                import java.util.*;

                public final class DagSchedulerTest {
                    public static void main(String[] args) {
                        // Lexicographical tie-breaking + duplicate dependency + implicit leaf dependency
                        Map<String, List<String>> deps = new LinkedHashMap<>();
                        deps.put("deploy", List.of("build", "test", "build"));
                        deps.put("test", List.of("compile"));
                        deps.put("build", List.of("compile"));
                        List<String> order = DagScheduler.schedule(deps);
                        assertEq(List.of("compile", "build", "test", "deploy"), order, "diamond lex order");

                        // Cycle with downstream non-cycle node 'after'
                        Map<String, List<String>> cyc = new LinkedHashMap<>();
                        cyc.put("a", List.of("b"));
                        cyc.put("b", List.of("a"));
                        cyc.put("after", List.of("a"));
                        cyc.put("before", List.of());
                        try {
                            DagScheduler.schedule(cyc);
                            throw new AssertionError("Expected CycleException");
                        } catch (DagScheduler.CycleException e) {
                            Set<String> nodes = new HashSet<>(e.cycleNodes());
                            if (!nodes.equals(Set.of("a", "b"))) {
                                throw new AssertionError("Cycle nodes should be only {a,b}, got " + nodes);
                            }
                        }
                        System.out.println("ALL DAG SCHEDULER TESTS PASSED");
                    }

                    private static void assertEq(Object expected, Object actual, String msg) {
                        if (!Objects.equals(expected, actual)) {
                            throw new AssertionError(msg + ": expected=" + expected + " actual=" + actual);
                        }
                    }
                }
                """;
        String hiddenTest = """
                package eval;
                import java.util.*;

                public final class DagSchedulerVerify {
                    public static void main(String[] args) {
                        DagSchedulerTest.main(args);
                        // Self-loop must report only the self-looping node
                        Map<String, List<String>> self = Map.of("x", List.of("x"), "y", List.of("x"));
                        try {
                            DagScheduler.schedule(self);
                            throw new AssertionError("Expected CycleException on self-loop");
                        } catch (DagScheduler.CycleException e) {
                            if (!new HashSet<>(e.cycleNodes()).equals(Set.of("x"))) {
                                throw new AssertionError("Self-loop cycle nodes should be {x}, got " + e.cycleNodes());
                            }
                        }
                        // Multiple independent roots sorted lexicographically
                        Map<String, List<String>> roots = Map.of("z", List.of(), "a", List.of(), "m", List.of("a"));
                        assertEq(List.of("a", "m", "z"), DagScheduler.schedule(roots), "multi-root lex");
                        System.out.println("VERIFIED");
                    }

                    private static void assertEq(Object expected, Object actual, String msg) {
                        if (!Objects.equals(expected, actual)) {
                            throw new AssertionError(msg + ": expected=" + expected + " actual=" + actual);
                        }
                    }
                }
                """;
        return new CodingTask(
                "dag-scheduler",
                "Fix all bugs in `src/eval/DagScheduler.java` so that `javac -d out src/eval/*.java test/eval/*.java && java -cp out eval.DagSchedulerTest` passes and all Javadoc requirements hold (deduplicated prerequisites, lexicographical ready ordering, and CycleException reporting only actual cycle participants, excluding downstream non-cycle nodes).",
                Map.of(
                        "src/eval/DagScheduler.java", schedulerBuggy,
                        "test/eval/DagSchedulerTest.java", publicTest),
                Map.of(
                        "test/eval/DagSchedulerTest.java", publicTest,
                        "test/eval/DagSchedulerVerify.java", hiddenTest),
                "eval.DagSchedulerVerify");
    }
}
