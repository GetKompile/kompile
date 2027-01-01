/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.harness.eval;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.CliProcessLauncher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Orchestrates Kompile's built-in pure-Java evaluation benchmarks ({@code evals/run.sh} /
 * {@code ai.kompile.evaluation.benchmark.BenchmarkCli}): suite discovery, safe argv construction,
 * detached or synchronous execution with persistent job records, live log tailing, cancellation,
 * and saved comparison report browsing.
 *
 * <p>Shared by {@link ai.kompile.cli.main.chat.tools.BuiltinEvalTool} (MCP &amp; CLI chat tool),
 * {@link EvalCommand} ({@code kompile eval builtin ...}), CLI chat {@code /eval}, and the
 * slim web harness ({@code HarnessEvalsWebService}).</p>
 */
public final class BuiltinEvalService {

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);
    private static final Pattern SAFE_ID_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");
    private static final Pattern SAFE_TOKEN_PATTERN = Pattern.compile("^[A-Za-z0-9._:/@+,-]{1,200}$");
    private static final List<String> STANDARD_RUN_SUBDIRS = List.of(
            "runs", "throughput/runs", "long-context/runs", "computer-use/runs", "security/runs", "persona/runs", "memory/runs", "officeqa/runs",
            "multihop/runs", "retrieval/runs", "graph/runs");

    public record RunRequest(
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
            Boolean waitForCompletion,
            Integer waitTimeoutSeconds,
            List<String> extraArgs) { }

    public static final class JobRecord {
        public String jobId;
        public String suite;
        public String family;
        public String status; // running | completed | failed | cancelled
        public long pid;
        public String startedAt;
        public String finishedAt;
        public Integer exitCode;
        public String evalsDir;
        public String runsDir;
        public String logFile;
        public String exitCodeFile;
        public String compareJsonPath;
        public String compareMdPath;
        public String provider;
        public String runner;
        public String model;
        public String effort;
        public List<String> arms;
        public Integer limit;
        public List<String> command;
        public String error;
    }

    private final Path workingDirectory;
    private final Path jobsDirectory;
    private final Path explicitEvalsDir;

    public BuiltinEvalService(Path workingDirectory) {
        this(workingDirectory, defaultJobsDirectory(), null);
    }

    public BuiltinEvalService(Path workingDirectory, Path jobsDirectory, Path explicitEvalsDir) {
        this.workingDirectory = workingDirectory == null
                ? Path.of(".").toAbsolutePath().normalize()
                : workingDirectory.toAbsolutePath().normalize();
        this.jobsDirectory = jobsDirectory == null
                ? defaultJobsDirectory()
                : jobsDirectory.toAbsolutePath().normalize();
        this.explicitEvalsDir = explicitEvalsDir == null
                ? null
                : explicitEvalsDir.toAbsolutePath().normalize();
    }

    public static Path defaultJobsDirectory() {
        return KompileHome.homeDirectory().toPath().resolve("evals").resolve("jobs");
    }

    public Optional<Path> resolveEvalsDir() {
        if (explicitEvalsDir != null && isValidEvalsDir(explicitEvalsDir)) {
            return Optional.of(explicitEvalsDir);
        }
        String envEvals = System.getenv("KOMPILE_EVALS_DIR");
        if (envEvals != null && !envEvals.isBlank()) {
            Path p = Path.of(envEvals.trim()).toAbsolutePath().normalize();
            if (isValidEvalsDir(p)) {
                return Optional.of(p);
            }
        }
        String envRepo = System.getenv("KOMPILE_REPO_ROOT");
        if (envRepo != null && !envRepo.isBlank()) {
            Path p = Path.of(envRepo.trim()).resolve("evals").toAbsolutePath().normalize();
            if (isValidEvalsDir(p)) {
                return Optional.of(p);
            }
        }
        Optional<Path> fromWd = walkUpForEvalsDir(workingDirectory);
        if (fromWd.isPresent()) {
            return fromWd;
        }
        Path userDir = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        Optional<Path> fromUserDir = walkUpForEvalsDir(userDir);
        if (fromUserDir.isPresent()) {
            return fromUserDir;
        }
        try {
            var codeSource = BuiltinEvalService.class.getProtectionDomain().getCodeSource();
            if (codeSource != null && codeSource.getLocation() != null) {
                Path jarPath = Path.of(codeSource.getLocation().toURI()).toAbsolutePath().normalize();
                Optional<Path> fromJar = walkUpForEvalsDir(Files.isDirectory(jarPath) ? jarPath : jarPath.getParent());
                if (fromJar.isPresent()) {
                    return fromJar;
                }
            }
        } catch (Exception ignored) {
        }
        return Optional.empty();
    }

    private static Optional<Path> walkUpForEvalsDir(Path start) {
        Path cur = start;
        for (int depth = 0; cur != null && depth < 10; depth++) {
            if (isValidEvalsDir(cur)) {
                return Optional.of(cur);
            }
            Path child = cur.resolve("evals");
            if (isValidEvalsDir(child)) {
                return Optional.of(child);
            }
            cur = cur.getParent();
        }
        return Optional.empty();
    }

    private static boolean isValidEvalsDir(Path dir) {
        return dir != null && Files.isRegularFile(dir.resolve("run.sh"));
    }

    public ObjectNode catalog(String family, String query) {
        ObjectNode node = BuiltinEvalCatalog.toJson(MAPPER, family, query);
        Optional<Path> evalsDir = resolveEvalsDir();
        node.put("ok", true);
        // Native built-in evals (e.g. long-context-economics, kv-quant-drift) run directly inside
        // kompile with zero external shell scripts.
        node.put("evalsAvailable", true);
        node.put("scriptEvalsAvailable", evalsDir.isPresent());
        if (evalsDir.isPresent()) {
            node.put("evalsDir", evalsDir.get().toString());
            node.put("runScript", evalsDir.get().resolve("run.sh").toString());
        } else {
            node.putNull("evalsDir");
            node.put("hint", "Native built-in evals (long-context) are always available; legacy repo suites require a Kompile checkout with evals/run.sh.");
        }
        node.put("workingDirectory", workingDirectory.toString());
        return node;
    }

    public List<String> buildCommand(Path evalsDir, BuiltinEvalCatalog.SuiteSpec spec,
                                     RunRequest req, String jobId, Path resolvedRunsDir) {
        Path runSh = evalsDir.resolve("run.sh").toAbsolutePath().normalize();
        List<String> cmd = new ArrayList<>();
        cmd.add(runSh.toString());
        cmd.add(spec.id());

        if (req.mode() != null && !req.mode().isBlank()) {
            String m = validateToken(req.mode(), "mode");
            cmd.add("--mode");
            cmd.add(m);
        }
        if (req.inProcess() != null && req.inProcess()) {
            cmd.add("--in-process");
        }
        if (req.arms() != null && !req.arms().isEmpty()) {
            List<String> cleanedArms = new ArrayList<>();
            for (String arm : req.arms()) {
                if (arm != null && !arm.isBlank()) {
                    cleanedArms.add(validateToken(arm, "arm"));
                }
            }
            if (!cleanedArms.isEmpty()) {
                cmd.add("--arms");
                cmd.add(String.join(",", cleanedArms));
            }
        }
        if (req.limit() != null) {
            if (req.limit() <= 0 || req.limit() > 100_000) {
                throw new IllegalArgumentException("limit must be between 1 and 100000");
            }
            cmd.add("--limit");
            cmd.add(Integer.toString(req.limit()));
        }
        if (req.topK() != null) {
            if (req.topK() <= 0 || req.topK() > 1000) {
                throw new IllegalArgumentException("topK must be between 1 and 1000");
            }
            cmd.add("--top-k");
            cmd.add(Integer.toString(req.topK()));
        }
        if (req.concurrency() != null) {
            if (req.concurrency() <= 0 || req.concurrency() > 64) {
                throw new IllegalArgumentException("concurrency must be between 1 and 64");
            }
            cmd.add("--concurrency");
            cmd.add(Integer.toString(req.concurrency()));
        }
        if (req.ragbenchDomain() != null && !req.ragbenchDomain().isBlank()) {
            cmd.add("--ragbench-domain");
            cmd.add(validateToken(req.ragbenchDomain(), "ragbenchDomain"));
        }
        if (req.provider() != null && !req.provider().isBlank()) {
            cmd.add("--provider");
            cmd.add(validateToken(req.provider(), "provider"));
        }
        if (req.runner() != null && !req.runner().isBlank()) {
            cmd.add("--runner");
            cmd.add(validateToken(req.runner(), "runner"));
        }
        if (req.auth() != null && !req.auth().isBlank()) {
            cmd.add("--auth");
            cmd.add(validateToken(req.auth(), "auth"));
        }
        if (req.credential() != null && !req.credential().isBlank()) {
            cmd.add("--credential");
            cmd.add(validateToken(req.credential(), "credential"));
        }
        if (req.model() != null && !req.model().isBlank()) {
            cmd.add("--model");
            cmd.add(validateToken(req.model(), "model"));
        }
        if (req.effort() != null && !req.effort().isBlank()) {
            cmd.add("--effort");
            cmd.add(validateToken(req.effort(), "effort"));
        }
        if (req.apiBase() != null && !req.apiBase().isBlank()) {
            String base = req.apiBase().trim();
            if (!base.startsWith("http://") && !base.startsWith("https://")) {
                throw new IllegalArgumentException("apiBase must start with http:// or https://");
            }
            cmd.add("--api-base");
            cmd.add(base);
        }
        if (req.crawlCorpus() != null) {
            cmd.add("--crawl-corpus");
            cmd.add(Boolean.toString(req.crawlCorpus()));
        }
        if (req.crawlProvider() != null && !req.crawlProvider().isBlank()) {
            cmd.add("--crawl-provider");
            cmd.add(validateToken(req.crawlProvider(), "crawlProvider"));
        }
        if (req.crawlAuth() != null && !req.crawlAuth().isBlank()) {
            cmd.add("--crawl-auth");
            cmd.add(validateToken(req.crawlAuth(), "crawlAuth"));
        }
        if (req.crawlCredential() != null && !req.crawlCredential().isBlank()) {
            cmd.add("--crawl-credential");
            cmd.add(validateToken(req.crawlCredential(), "crawlCredential"));
        }
        if (req.crawlModel() != null && !req.crawlModel().isBlank()) {
            cmd.add("--crawl-model");
            cmd.add(validateToken(req.crawlModel(), "crawlModel"));
        }
        if (req.projectDir() != null && !req.projectDir().isBlank()) {
            cmd.add("--project-dir");
            cmd.add(cleanPathArg(req.projectDir(), "projectDir"));
        }
        if (req.reuseProject() != null && !req.reuseProject().isBlank()) {
            cmd.add("--reuse-project");
            cmd.add(cleanPathArg(req.reuseProject(), "reuseProject"));
        }
        if (req.dataset() != null && !req.dataset().isBlank()) {
            cmd.add("--dataset");
            cmd.add(cleanPathArg(req.dataset(), "dataset"));
        }
        if (req.datasetDir() != null && !req.datasetDir().isBlank()) {
            cmd.add("--dataset-dir");
            cmd.add(cleanPathArg(req.datasetDir(), "datasetDir"));
        }
        if (resolvedRunsDir != null) {
            cmd.add("--runs-dir");
            cmd.add(resolvedRunsDir.toString());
        }
        if (jobId != null && !jobId.isBlank()) {
            cmd.add("--job");
            cmd.add(jobId);
        }
        if (req.baseline() != null && !req.baseline().isBlank()) {
            cmd.add("--baseline");
            cmd.add(validateToken(req.baseline(), "baseline"));
        }
        if (req.judgeModel() != null && !req.judgeModel().isBlank()) {
            cmd.add("--judge-model");
            cmd.add(validateToken(req.judgeModel(), "judgeModel"));
        }
        if (req.observerModel() != null && !req.observerModel().isBlank()) {
            cmd.add("--observer-model");
            cmd.add(validateToken(req.observerModel(), "observerModel"));
        }
        if (req.observerConcurrency() != null) {
            if (req.observerConcurrency() <= 0 || req.observerConcurrency() > 32) {
                throw new IllegalArgumentException("observerConcurrency must be between 1 and 32");
            }
            cmd.add("--observer-concurrency");
            cmd.add(Integer.toString(req.observerConcurrency()));
        }
        if (req.resume() != null && req.resume()) {
            cmd.add("--resume");
        }
        if (req.extraArgs() != null) {
            for (String extra : req.extraArgs()) {
                if (extra == null || extra.isBlank()) {
                    continue;
                }
                String trimmed = extra.trim();
                if (trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\r') >= 0 || trimmed.indexOf('\0') >= 0) {
                    throw new IllegalArgumentException("Invalid control character in extraArgs");
                }
                cmd.add(trimmed);
            }
        }
        if (req.dryRun() != null && req.dryRun()) {
            cmd.add("--dry-run");
        }
        return cmd;
    }

    public ObjectNode startRun(RunRequest req) throws IOException {
        if (req == null || req.suite() == null || req.suite().isBlank()) {
            throw new IllegalArgumentException("suite is required");
        }
        BuiltinEvalCatalog.SuiteSpec spec = BuiltinEvalCatalog.find(req.suite())
                .orElseThrow(() -> new IllegalArgumentException(
                        "Unknown built-in eval suite '" + req.suite() + "'. Use list_suites to see all "
                                + BuiltinEvalCatalog.suites().size() + " suites."));

        if (BuiltinEvalCatalog.isNativeBuiltin(spec)) {
            if ("persona".equalsIgnoreCase(spec.family())) {
                if ("persona-invariance-audit".equalsIgnoreCase(spec.id())) {
                    return startNativeCommandRun(spec, req, "persona-invariance-audit",
                            PersonaInvarianceAuditRunner.defaultRunsDirectory(),
                            PersonaInvarianceAuditEvalCommand::new, false);
                }
                if ("social-sim-identifiability".equalsIgnoreCase(spec.id())) {
                    return startNativeCommandRun(spec, req, "social-sim-identifiability",
                            SocialSimIdentifiabilityRunner.defaultRunsDirectory(),
                            SocialSimIdentifiabilityEvalCommand::new, false);
                }
                if ("user-sim-clarification-audit".equalsIgnoreCase(spec.id())) {
                    return startNativeCommandRun(spec, req, "user-sim-clarification-audit",
                            UserSimClarificationAuditRunner.defaultRunsDirectory(),
                            UserSimClarificationAuditEvalCommand::new, false);
                }
                if ("persona-memory-consent-audit".equalsIgnoreCase(spec.id())) {
                    return startNativeCommandRun(spec, req, "persona-memory-consent-audit",
                            PersonaMemoryConsentAuditRunner.defaultRunsDirectory(),
                            PersonaMemoryConsentAuditEvalCommand::new, false);
                }
                return startNativeCommandRun(spec, req, "persona",
                        PersonaEvalRunner.defaultRunsDirectory(),
                        PersonaEvalCommand::new, false);
            }
            if ("security".equalsIgnoreCase(spec.family()) || "mcp-guardrail-safety".equalsIgnoreCase(spec.id())) {
                if ("tool-state-effects".equalsIgnoreCase(spec.id())) {
                    return startNativeCommandRun(spec, req, "tool-state-effects",
                            ToolStateEffectsRunner.defaultRunsDirectory(),
                            ToolStateEffectsEvalCommand::new, false);
                }
                if ("crawlcheck-web-safety".equalsIgnoreCase(spec.id())) {
                    return startNativeCommandRun(spec, req, "crawlcheck-web-safety",
                            CrawlCheckWebSafetyRunner.defaultRunsDirectory(),
                            CrawlCheckWebSafetyEvalCommand::new, false);
                }
                if ("execsafe-sanitizer-audit".equalsIgnoreCase(spec.id())) {
                    return startNativeCommandRun(spec, req, "execsafe-sanitizer-audit",
                            ExecSafeSanitizerRunner.defaultRunsDirectory(),
                            ExecSafeSanitizerEvalCommand::new, false);
                }
                if ("rasc-tool-cascade".equalsIgnoreCase(spec.id())) {
                    return startNativeCommandRun(spec, req, "rasc-tool-cascade",
                            RascToolCascadeRunner.defaultRunsDirectory(),
                            RascToolCascadeEvalCommand::new, false);
                }
                if ("cryptoarena-silent-failures".equalsIgnoreCase(spec.id())) {
                    return startNativeCommandRun(spec, req, "cryptoarena-silent-failures",
                            CryptoArenaSilentFailureRunner.defaultRunsDirectory(),
                            CryptoArenaSilentFailureEvalCommand::new, false);
                }
                if ("parser-differential-audit".equalsIgnoreCase(spec.id())) {
                    return startNativeCommandRun(spec, req, "parser-differential-audit",
                            ParserDifferentialAuditRunner.defaultRunsDirectory(),
                            ParserDifferentialAuditEvalCommand::new, false);
                }
                return startNativeCommandRun(spec, req, "mcp-guardrail-safety",
                        McpGuardrailSafetyRunner.defaultRunsDirectory(),
                        McpGuardrailSafetyEvalCommand::new, false);
            }
            if ("evidence-revision-audit".equalsIgnoreCase(spec.id())) {
                return startNativeCommandRun(spec, req, "evidence-revision-audit",
                        EvidenceRevisionAuditRunner.defaultRunsDirectory(),
                        EvidenceRevisionAuditEvalCommand::new, false);
            }
            if ("polysemy-graphrag".equalsIgnoreCase(spec.id())) {
                return startNativeCommandRun(spec, req, "polysemy-graphrag",
                        PolysemyGraphRagRunner.defaultRunsDirectory(),
                        PolysemyGraphRagEvalCommand::new, false);
            }
            if ("computer-use".equalsIgnoreCase(spec.family())) {
                if ("computer-use-safety".equalsIgnoreCase(spec.id())) {
                    return startNativeCommandRun(spec, req, "computer-use-safety",
                            GuiGroundingRunner.defaultRunsDirectory(),
                            ComputerUseSafetyEvalCommand::new, false);
                }
                return startNativeCommandRun(spec, req, "gui-grounding",
                        GuiGroundingRunner.defaultRunsDirectory(),
                        GuiGroundingEvalCommand::new, true);
            }
            return startNativeLongContextRun(spec, req);
        }

        Path evalsDir = resolveEvalsDir().orElseThrow(() -> new IOException(
                "Built-in evals directory (evals/run.sh) not found from " + workingDirectory
                        + ". Set KOMPILE_EVALS_DIR or KOMPILE_REPO_ROOT."));
        Path repoRoot = evalsDir.getParent() != null ? evalsDir.getParent() : evalsDir;

        String jobId = (req.jobName() != null && !req.jobName().isBlank())
                ? validateSafeId(req.jobName().trim(), "jobName")
                : spec.id() + "-" + TS.format(Instant.now());

        Path resolvedRunsDir = (req.runsDir() != null && !req.runsDir().isBlank())
                ? Path.of(cleanPathArg(req.runsDir(), "runsDir")).toAbsolutePath().normalize()
                : evalsDir.resolve(spec.defaultRunsSubdir()).toAbsolutePath().normalize();

        List<String> cmd = buildCommand(evalsDir, spec, req, jobId, resolvedRunsDir);

        if (Boolean.TRUE.equals(req.dryRun())) {
            ObjectNode dry = MAPPER.createObjectNode();
            dry.put("ok", true);
            dry.put("dryRun", true);
            dry.put("jobId", jobId);
            dry.put("suite", spec.id());
            dry.put("family", spec.family());
            dry.put("evalsDir", evalsDir.toString());
            dry.put("runsDir", resolvedRunsDir.toString());
            ArrayNode cmdArr = dry.putArray("command");
            cmd.forEach(cmdArr::add);
            dry.put("commandLine", formatShellPreview(cmd));
            return dry;
        }

        Files.createDirectories(jobsDirectory);
        Files.createDirectories(resolvedRunsDir);
        Path logFile = jobsDirectory.resolve(jobId + ".log");
        Path exitFile = jobsDirectory.resolve(jobId + ".exit");
        Files.deleteIfExists(exitFile);

        // Pass all arguments as positional parameters to bash -c (zero shell interpolation / injection).
        List<String> wrapperCmd = new ArrayList<>();
        wrapperCmd.add("bash");
        wrapperCmd.add("-c");
        wrapperCmd.add("exit_file=\"$1\"; shift; \"$@\"; rc=$?; printf '%d\\n' \"$rc\" > \"$exit_file\"; exit \"$rc\"");
        wrapperCmd.add("--");
        wrapperCmd.add(exitFile.toString());
        wrapperCmd.addAll(cmd);

        ProcessBuilder pb = new ProcessBuilder(wrapperCmd);
        pb.directory(repoRoot.toFile());
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.to(logFile.toFile()));

        Process proc = pb.start();
        JobRecord rec = new JobRecord();
        rec.jobId = jobId;
        rec.suite = spec.id();
        rec.family = spec.family();
        rec.status = "running";
        rec.pid = proc.pid();
        rec.startedAt = Instant.now().toString();
        rec.evalsDir = evalsDir.toString();
        rec.runsDir = resolvedRunsDir.toString();
        rec.logFile = logFile.toString();
        rec.exitCodeFile = exitFile.toString();
        rec.provider = req.provider();
        rec.runner = req.runner();
        rec.model = req.model();
        rec.effort = req.effort();
        rec.arms = req.arms() == null ? List.of() : List.copyOf(req.arms());
        rec.limit = req.limit();
        rec.command = List.copyOf(cmd);
        saveJob(rec);

        if (Boolean.TRUE.equals(req.waitForCompletion())) {
            int timeoutSec = req.waitTimeoutSeconds() == null
                    ? 600
                    : Math.max(5, Math.min(req.waitTimeoutSeconds(), 7200));
            try {
                boolean finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS);
                if (finished) {
                    rec.exitCode = proc.exitValue();
                    rec.status = rec.exitCode == 0 ? "completed" : "failed";
                    rec.finishedAt = Instant.now().toString();
                    attachGeneratedReports(rec);
                    saveJob(rec);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return jobStatus(jobId, 200);
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.set("job", jobToJson(rec, false, 0));
        out.put("commandLine", formatShellPreview(cmd));
        return out;
    }

    /**
     * Executes native built-in long-context eval suites directly inside Kompile
     * ({@code kompile eval long-context ...}) without any external {@code evals/run.sh} script,
     * bash wrapper, or Maven invocation.
     */
    private ObjectNode startNativeLongContextRun(BuiltinEvalCatalog.SuiteSpec spec, RunRequest req) throws IOException {
        String jobId = (req.jobName() != null && !req.jobName().isBlank())
                ? validateSafeId(req.jobName().trim(), "jobName")
                : spec.id() + "-" + TS.format(Instant.now());

        Path resolvedRunsDir = (req.runsDir() != null && !req.runsDir().isBlank())
                ? Path.of(cleanPathArg(req.runsDir(), "runsDir")).toAbsolutePath().normalize()
                : LongContextEconomicsRunner.defaultRunsDirectory();

        List<String> subArgs = buildNativeLongContextArgs(spec, req, jobId, resolvedRunsDir);
        List<String> displayCmd = new ArrayList<>();
        displayCmd.add("kompile");
        displayCmd.add("eval");
        displayCmd.add("long-context");
        displayCmd.addAll(subArgs);

        if (Boolean.TRUE.equals(req.dryRun())) {
            ObjectNode dry = MAPPER.createObjectNode();
            dry.put("ok", true);
            dry.put("dryRun", true);
            dry.put("nativeBuiltin", true);
            dry.put("jobId", jobId);
            dry.put("suite", spec.id());
            dry.put("family", spec.family());
            dry.put("runsDir", resolvedRunsDir.toString());
            ArrayNode cmdArr = dry.putArray("command");
            displayCmd.forEach(cmdArr::add);
            dry.put("commandLine", formatShellPreview(displayCmd));
            return dry;
        }

        Files.createDirectories(jobsDirectory);
        Files.createDirectories(resolvedRunsDir);
        Path logFile = jobsDirectory.resolve(jobId + ".log");
        Path exitFile = jobsDirectory.resolve(jobId + ".exit");
        Files.deleteIfExists(exitFile);

        JobRecord rec = new JobRecord();
        rec.jobId = jobId;
        rec.suite = spec.id();
        rec.family = spec.family();
        rec.status = "running";
        rec.startedAt = Instant.now().toString();
        rec.runsDir = resolvedRunsDir.toString();
        rec.logFile = logFile.toString();
        rec.exitCodeFile = exitFile.toString();
        rec.provider = req.provider();
        rec.runner = req.runner();
        rec.model = req.model();
        rec.effort = req.effort();
        rec.arms = req.arms() == null ? List.of() : List.copyOf(req.arms());
        rec.limit = req.limit();
        rec.command = List.copyOf(displayCmd);

        CliProcessLauncher.Launcher launcher = Boolean.TRUE.equals(req.waitForCompletion())
                ? null
                : CliProcessLauncher.find();

        if (launcher != null) {
            List<String> appArgs = new ArrayList<>();
            appArgs.add("eval");
            appArgs.add("long-context");
            appArgs.addAll(subArgs);
            List<String> launchCmd = launcher.withArgs(appArgs);
            ProcessBuilder pb = new ProcessBuilder(launchCmd);
            pb.directory(workingDirectory.toFile());
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.to(logFile.toFile()));
            Process proc = pb.start();
            rec.pid = proc.pid();
            saveJob(rec);

            Thread reaper = new Thread(() -> {
                try {
                    int rc = proc.waitFor();
                    Files.writeString(exitFile, rc + "\n", StandardCharsets.UTF_8);
                } catch (Exception ignored) {
                }
            }, "kompile-eval-reaper-" + jobId);
            reaper.setDaemon(true);
            reaper.start();

            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", true);
            out.put("nativeBuiltin", true);
            out.set("job", jobToJson(rec, false, 0));
            out.put("commandLine", formatShellPreview(displayCmd));
            return out;
        }

        // Synchronous or in-process native execution (zero external script or launcher required)
        rec.pid = ProcessHandle.current().pid();
        saveJob(rec);
        String[] argv = subArgs.toArray(new String[0]);
        Runnable runInProcess = () -> {
            int rc;
            try (PrintWriter logWriter = new PrintWriter(Files.newBufferedWriter(logFile, StandardCharsets.UTF_8))) {
                CommandLine cli = new CommandLine(new LongContextEvalCommand());
                cli.setOut(logWriter);
                cli.setErr(logWriter);
                rc = cli.execute(argv);
                logWriter.flush();
            } catch (Exception e) {
                rc = 1;
                try {
                    Files.writeString(logFile, "Error: " + e.getMessage() + "\n", StandardCharsets.UTF_8);
                } catch (IOException ignored) {
                }
            }
            try {
                Files.writeString(exitFile, rc + "\n", StandardCharsets.UTF_8);
            } catch (IOException ignored) {
            }
            rec.exitCode = rc;
            rec.status = rc == 0 ? "completed" : "failed";
            rec.finishedAt = Instant.now().toString();
            attachGeneratedReports(rec);
            try {
                saveJob(rec);
            } catch (IOException ignored) {
            }
        };

        if (Boolean.TRUE.equals(req.waitForCompletion())) {
            runInProcess.run();
            ObjectNode waited = jobStatus(jobId, 200);
            waited.put("nativeBuiltin", true);
            return waited;
        }

        Thread worker = new Thread(runInProcess, "kompile-eval-native-" + jobId);
        worker.setDaemon(true);
        worker.start();

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("nativeBuiltin", true);
        out.set("job", jobToJson(rec, false, 0));
        out.put("commandLine", formatShellPreview(displayCmd));
        return out;
    }

    private List<String> buildNativeLongContextArgs(
            BuiltinEvalCatalog.SuiteSpec spec, RunRequest req, String jobId, Path resolvedRunsDir) {
        List<String> args = new ArrayList<>();
        args.add("--suite");
        args.add(spec.id());
        if (req.arms() != null && !req.arms().isEmpty()) {
            List<String> cleaned = new ArrayList<>();
            for (String arm : req.arms()) {
                if (arm != null && !arm.isBlank()) {
                    cleaned.add(validateToken(arm, "arm"));
                }
            }
            if (!cleaned.isEmpty()) {
                args.add("--arms");
                args.add(String.join(",", cleaned));
            }
        }
        if (req.limit() != null && req.limit() > 0) {
            args.add("--cases-per-bucket");
            args.add(Integer.toString(req.limit()));
        }
        if (req.provider() != null && !req.provider().isBlank()) {
            args.add("--provider");
            args.add(validateToken(req.provider(), "provider"));
        }
        if (req.runner() != null && !req.runner().isBlank()) {
            args.add("--runner");
            args.add(validateToken(req.runner(), "runner"));
        }
        if (req.auth() != null && !req.auth().isBlank()) {
            args.add("--auth");
            args.add(validateToken(req.auth(), "auth"));
        }
        if (req.credential() != null && !req.credential().isBlank()) {
            args.add("--credential");
            args.add(validateToken(req.credential(), "credential"));
        }
        if (req.model() != null && !req.model().isBlank()) {
            args.add("--model");
            args.add(validateToken(req.model(), "model"));
        }
        if (req.effort() != null && !req.effort().isBlank()) {
            args.add("--effort");
            args.add(validateToken(req.effort(), "effort"));
        }
        if (req.apiBase() != null && !req.apiBase().isBlank()) {
            String base = req.apiBase().trim();
            if (!base.startsWith("http://") && !base.startsWith("https://")) {
                throw new IllegalArgumentException("apiBase must start with http:// or https://");
            }
            args.add("--api-base");
            args.add(base);
        }
        if (req.baseline() != null && !req.baseline().isBlank()) {
            args.add("--baseline");
            args.add(validateToken(req.baseline(), "baseline"));
        }
        if (req.concurrency() != null && req.concurrency() > 0) {
            args.add("--concurrency");
            args.add(Integer.toString(req.concurrency()));
        }
        args.add("--runs-dir");
        args.add(resolvedRunsDir.toString());
        args.add("--job");
        args.add(jobId);
        if (req.extraArgs() != null) {
            for (String extra : req.extraArgs()) {
                if (extra == null || extra.isBlank()) {
                    continue;
                }
                String trimmed = extra.trim();
                if (trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\r') >= 0 || trimmed.indexOf('\0') >= 0) {
                    throw new IllegalArgumentException("extraArgs cannot contain control characters");
                }
                args.add(trimmed);
            }
        }
        return args;
    }

    /**
     * Executes native built-in eval subcommands directly inside Kompile
     * ({@code kompile eval <subcommand> ...}) without any external {@code evals/run.sh} script,
     * bash wrapper, or Maven invocation.
     */
    private ObjectNode startNativeCommandRun(
            BuiltinEvalCatalog.SuiteSpec spec,
            RunRequest req,
            String subcommandName,
            Path defaultRunsDir,
            Supplier<Object> commandFactory,
            boolean includeCoordMode) throws IOException {
        String jobId = (req.jobName() != null && !req.jobName().isBlank())
                ? validateSafeId(req.jobName().trim(), "jobName")
                : spec.id() + "-" + TS.format(Instant.now());

        Path resolvedRunsDir = (req.runsDir() != null && !req.runsDir().isBlank())
                ? Path.of(cleanPathArg(req.runsDir(), "runsDir")).toAbsolutePath().normalize()
                : defaultRunsDir;

        List<String> subArgs = buildNativeSubcommandArgs(spec, req, jobId, resolvedRunsDir, includeCoordMode);
        List<String> displayCmd = new ArrayList<>();
        displayCmd.add("kompile");
        displayCmd.add("eval");
        displayCmd.add(subcommandName);
        displayCmd.addAll(subArgs);

        if (Boolean.TRUE.equals(req.dryRun())) {
            ObjectNode dry = MAPPER.createObjectNode();
            dry.put("ok", true);
            dry.put("dryRun", true);
            dry.put("nativeBuiltin", true);
            dry.put("jobId", jobId);
            dry.put("suite", spec.id());
            dry.put("family", spec.family());
            dry.put("runsDir", resolvedRunsDir.toString());
            ArrayNode cmdArr = dry.putArray("command");
            displayCmd.forEach(cmdArr::add);
            dry.put("commandLine", formatShellPreview(displayCmd));
            return dry;
        }

        Files.createDirectories(jobsDirectory);
        Files.createDirectories(resolvedRunsDir);
        Path logFile = jobsDirectory.resolve(jobId + ".log");
        Path exitFile = jobsDirectory.resolve(jobId + ".exit");
        Files.deleteIfExists(exitFile);

        JobRecord rec = new JobRecord();
        rec.jobId = jobId;
        rec.suite = spec.id();
        rec.family = spec.family();
        rec.status = "running";
        rec.startedAt = Instant.now().toString();
        rec.runsDir = resolvedRunsDir.toString();
        rec.logFile = logFile.toString();
        rec.exitCodeFile = exitFile.toString();
        rec.provider = req.provider();
        rec.runner = req.runner();
        rec.model = req.model();
        rec.effort = req.effort();
        rec.arms = req.arms() == null ? List.of() : List.copyOf(req.arms());
        rec.limit = req.limit();
        rec.command = List.copyOf(displayCmd);

        CliProcessLauncher.Launcher launcher = (Boolean.TRUE.equals(req.waitForCompletion()) || Boolean.TRUE.equals(req.inProcess()))
                ? null
                : CliProcessLauncher.find();

        if (launcher != null) {
            List<String> appArgs = new ArrayList<>();
            appArgs.add("eval");
            appArgs.add(subcommandName);
            appArgs.addAll(subArgs);
            List<String> launchCmd = launcher.withArgs(appArgs);
            ProcessBuilder pb = new ProcessBuilder(launchCmd);
            pb.directory(workingDirectory.toFile());
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.to(logFile.toFile()));
            Process proc = pb.start();
            rec.pid = proc.pid();
            saveJob(rec);

            Thread reaper = new Thread(() -> {
                try {
                    int rc = proc.waitFor();
                    Files.writeString(exitFile, rc + "\n", StandardCharsets.UTF_8);
                } catch (Exception ignored) {
                }
            }, "kompile-eval-reaper-" + jobId);
            reaper.setDaemon(true);
            reaper.start();

            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", true);
            out.put("nativeBuiltin", true);
            out.set("job", jobToJson(rec, false, 0));
            out.put("commandLine", formatShellPreview(displayCmd));
            return out;
        }

        rec.pid = ProcessHandle.current().pid();
        saveJob(rec);
        String[] argv = subArgs.toArray(new String[0]);
        Runnable runInProcess = () -> {
            int rc;
            try (PrintWriter logWriter = new PrintWriter(Files.newBufferedWriter(logFile, StandardCharsets.UTF_8))) {
                CommandLine cli = new CommandLine(commandFactory.get());
                cli.setOut(logWriter);
                cli.setErr(logWriter);
                rc = cli.execute(argv);
                logWriter.flush();
            } catch (Exception e) {
                rc = 1;
                try {
                    Files.writeString(logFile, "Error: " + e.getMessage() + "\n", StandardCharsets.UTF_8);
                } catch (IOException ignored) {
                }
            }
            try {
                Files.writeString(exitFile, rc + "\n", StandardCharsets.UTF_8);
            } catch (IOException ignored) {
            }
            rec.exitCode = rc;
            rec.status = rc == 0 ? "completed" : "failed";
            rec.finishedAt = Instant.now().toString();
            attachGeneratedReports(rec);
            try {
                saveJob(rec);
            } catch (IOException ignored) {
            }
        };

        if (Boolean.TRUE.equals(req.waitForCompletion())) {
            runInProcess.run();
            ObjectNode waited = jobStatus(jobId, 200);
            waited.put("nativeBuiltin", true);
            return waited;
        }

        Thread worker = new Thread(runInProcess, "kompile-eval-native-" + jobId);
        worker.setDaemon(true);
        worker.start();

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("nativeBuiltin", true);
        out.set("job", jobToJson(rec, false, 0));
        out.put("commandLine", formatShellPreview(displayCmd));
        return out;
    }

    private List<String> buildNativeSubcommandArgs(
            BuiltinEvalCatalog.SuiteSpec spec, RunRequest req, String jobId, Path resolvedRunsDir,
            boolean includeCoordMode) {
        List<String> args = new ArrayList<>();
        args.add("--suite");
        args.add(spec.id());
        if (req.arms() != null && !req.arms().isEmpty()) {
            List<String> cleaned = new ArrayList<>();
            for (String arm : req.arms()) {
                if (arm != null && !arm.isBlank()) {
                    cleaned.add(validateToken(arm, "arm"));
                }
            }
            if (!cleaned.isEmpty()) {
                args.add("--arms");
                args.add(String.join(",", cleaned));
            }
        }
        if (req.limit() != null && req.limit() > 0) {
            args.add("--limit");
            args.add(Integer.toString(req.limit()));
        }
        if (includeCoordMode && req.mode() != null && !req.mode().isBlank()) {
            args.add("--coord-mode");
            args.add(validateToken(req.mode(), "mode"));
        }
        if (req.dataset() != null && !req.dataset().isBlank()) {
            args.add("--dataset");
            args.add(cleanPathArg(req.dataset(), "dataset"));
        }
        if (req.provider() != null && !req.provider().isBlank()) {
            args.add("--provider");
            args.add(validateToken(req.provider(), "provider"));
        }
        if (req.auth() != null && !req.auth().isBlank()) {
            args.add("--auth");
            args.add(validateToken(req.auth(), "auth"));
        }
        if (req.credential() != null && !req.credential().isBlank()) {
            args.add("--credential");
            args.add(validateToken(req.credential(), "credential"));
        }
        if (req.model() != null && !req.model().isBlank()) {
            args.add("--model");
            args.add(validateToken(req.model(), "model"));
        }
        if (req.effort() != null && !req.effort().isBlank()) {
            args.add("--effort");
            args.add(validateToken(req.effort(), "effort"));
        }
        if (req.apiBase() != null && !req.apiBase().isBlank()) {
            String base = req.apiBase().trim();
            if (!base.startsWith("http://") && !base.startsWith("https://")) {
                throw new IllegalArgumentException("apiBase must start with http:// or https://");
            }
            args.add("--api-base");
            args.add(base);
        }
        if (spec.supportsJudgeModel() && req.judgeModel() != null && !req.judgeModel().isBlank()) {
            args.add("--judge-model");
            args.add(validateToken(req.judgeModel(), "judgeModel"));
        }
        args.add("--runs-dir");
        args.add(resolvedRunsDir.toString());
        args.add("--job");
        args.add(jobId);
        if (req.extraArgs() != null) {
            for (String extra : req.extraArgs()) {
                if (extra == null || extra.isBlank()) {
                    continue;
                }
                String trimmed = extra.trim();
                if (trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\r') >= 0 || trimmed.indexOf('\0') >= 0) {
                    throw new IllegalArgumentException("extraArgs cannot contain control characters");
                }
                args.add(trimmed);
            }
        }
        return args;
    }

    public ObjectNode listJobs(String statusFilter) throws IOException {
        String filter = statusFilter == null ? "all" : statusFilter.trim().toLowerCase(Locale.ROOT);
        List<JobRecord> records = loadAllJobs();
        int running = 0;
        int completed = 0;
        int failed = 0;
        int cancelled = 0;

        List<JobRecord> filtered = new ArrayList<>();
        for (JobRecord rec : records) {
            reconcileJob(rec);
            switch (rec.status == null ? "" : rec.status) {
                case "running" -> running++;
                case "completed" -> completed++;
                case "failed" -> failed++;
                case "cancelled" -> cancelled++;
                default -> { }
            }
            if ("all".equals(filter) || filter.isEmpty() || filter.equalsIgnoreCase(rec.status)) {
                filtered.add(rec);
            }
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("total", records.size());
        out.put("running", running);
        out.put("completed", completed);
        out.put("failed", failed);
        out.put("cancelled", cancelled);
        ArrayNode arr = out.putArray("jobs");
        for (JobRecord rec : filtered) {
            arr.add(jobToJson(rec, false, 0));
        }
        return out;
    }

    public ObjectNode jobStatus(String jobId, int tailLines) throws IOException {
        String safeId = validateSafeId(jobId, "jobId");
        JobRecord rec = loadJob(safeId).orElseThrow(() -> new IllegalArgumentException("Eval job not found: " + safeId));
        reconcileJob(rec);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.set("job", jobToJson(rec, true, Math.max(0, Math.min(tailLines, 2000))));
        return out;
    }

    public ObjectNode cancelJob(String jobId) throws IOException {
        String safeId = validateSafeId(jobId, "jobId");
        JobRecord rec = loadJob(safeId).orElseThrow(() -> new IllegalArgumentException("Eval job not found: " + safeId));
        reconcileJob(rec);
        boolean killed = false;
        if ("running".equals(rec.status) && rec.pid > 0) {
            Optional<ProcessHandle> handleOpt = ProcessHandle.of(rec.pid);
            if (handleOpt.isPresent() && handleOpt.get().isAlive()) {
                ProcessHandle handle = handleOpt.get();
                handle.descendants().forEach(ProcessHandle::destroy);
                killed = handle.destroy();
                try {
                    handle.onExit().get(2, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    handle.descendants().forEach(ProcessHandle::destroyForcibly);
                    handle.destroyForcibly();
                }
            }
            rec.status = "cancelled";
            rec.finishedAt = Instant.now().toString();
            saveJob(rec);
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("killed", killed);
        out.set("job", jobToJson(rec, false, 0));
        return out;
    }

    public ObjectNode listReports(String familyFilter, String query, int limit) throws IOException {
        int boundedLimit = limit <= 0 ? 100 : Math.min(limit, 500);
        String fam = familyFilter == null ? "" : familyFilter.trim().toLowerCase(Locale.ROOT);
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);

        List<Path> reportFiles = discoverReportFiles();
        List<ObjectNode> summaries = new ArrayList<>();
        for (Path jsonFile : reportFiles) {
            ObjectNode summary = parseReportSummary(jsonFile);
            if (summary == null) {
                continue;
            }
            String track = summary.path("track").asText("");
            String reportId = summary.path("reportId").asText("");
            String inferredFamily = summary.path("family").asText("");
            if (!fam.isEmpty() && !"all".equals(fam) && !inferredFamily.equalsIgnoreCase(fam)) {
                continue;
            }
            if (!q.isEmpty()) {
                boolean match = reportId.toLowerCase(Locale.ROOT).contains(q)
                        || track.toLowerCase(Locale.ROOT).contains(q)
                        || inferredFamily.toLowerCase(Locale.ROOT).contains(q);
                if (!match) {
                    continue;
                }
            }
            summaries.add(summary);
            if (summaries.size() >= boundedLimit) {
                break;
            }
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("total", summaries.size());
        ArrayNode arr = out.putArray("reports");
        summaries.forEach(arr::add);
        return out;
    }

    public ObjectNode getReport(String reportId) throws IOException {
        if (reportId == null || reportId.isBlank()) {
            throw new IllegalArgumentException("reportId is required");
        }
        String target = reportId.trim();
        Path match = null;
        for (Path p : discoverReportFiles()) {
            String fileName = p.getFileName().toString();
            String id = stripCompareSuffix(fileName);
            if (id.equals(target) || fileName.equals(target) || p.toString().equals(target)) {
                match = p;
                break;
            }
        }
        if (match == null) {
            // Also check if a jobId links directly to a compare JSON
            if (SAFE_ID_PATTERN.matcher(target).matches()) {
                Optional<JobRecord> job = loadJob(target);
                if (job.isPresent()) {
                    reconcileJob(job.get());
                    if (job.get().compareJsonPath != null) {
                        Path linked = Path.of(job.get().compareJsonPath);
                        if (Files.isRegularFile(linked)) {
                            match = linked;
                        }
                    }
                }
            }
        }
        if (match == null) {
            throw new IllegalArgumentException("Eval report not found: " + target);
        }

        JsonNode parsed = MAPPER.readTree(match.toFile());
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("reportId", stripCompareSuffix(match.getFileName().toString()));
        out.put("jsonPath", match.toString());
        out.put("modifiedAt", Files.getLastModifiedTime(match).toInstant().toString());

        Path mdPath = match.resolveSibling(stripCompareSuffix(match.getFileName().toString()) + "-compare.md");
        if (Files.isRegularFile(mdPath)) {
            out.put("mdPath", mdPath.toString());
            out.put("markdown", Files.readString(mdPath, StandardCharsets.UTF_8));
        } else {
            out.putNull("mdPath");
        }
        Path econPath = match.resolveSibling(stripCompareSuffix(match.getFileName().toString()) + "-economics.json");
        if (Files.isRegularFile(econPath)) {
            out.put("economicsPath", econPath.toString());
            out.set("economics", MAPPER.readTree(econPath.toFile()));
        }
        out.set("report", parsed);
        return out;
    }

    private List<Path> discoverReportFiles() throws IOException {
        Set<Path> roots = new LinkedHashSet<>();
        Optional<Path> evalsDirOpt = resolveEvalsDir();
        if (evalsDirOpt.isPresent()) {
            Path evalsDir = evalsDirOpt.get();
            for (String sub : STANDARD_RUN_SUBDIRS) {
                Path candidate = evalsDir.resolve(sub);
                if (Files.isDirectory(candidate)) {
                    roots.add(candidate.toAbsolutePath().normalize());
                }
            }
        }
        // Include any custom runsDirs from tracked jobs
        for (JobRecord rec : loadAllJobs()) {
            if (rec.runsDir != null && !rec.runsDir.isBlank()) {
                Path p = Path.of(rec.runsDir).toAbsolutePath().normalize();
                if (Files.isDirectory(p)) {
                    roots.add(p);
                }
            }
        }
        Path homeRuns = KompileHome.homeDirectory().toPath().resolve("evals").resolve("runs");
        if (Files.isDirectory(homeRuns)) {
            roots.add(homeRuns.toAbsolutePath().normalize());
        }
        Path homeLongContextRuns = LongContextEconomicsRunner.defaultRunsDirectory();
        if (Files.isDirectory(homeLongContextRuns)) {
            roots.add(homeLongContextRuns.toAbsolutePath().normalize());
        }
        Path homeComputerUseRuns = GuiGroundingRunner.defaultRunsDirectory();
        if (Files.isDirectory(homeComputerUseRuns)) {
            roots.add(homeComputerUseRuns.toAbsolutePath().normalize());
        }
        Path homeSecurityRuns = McpGuardrailSafetyRunner.defaultRunsDirectory();
        if (Files.isDirectory(homeSecurityRuns)) {
            roots.add(homeSecurityRuns.toAbsolutePath().normalize());
        }
        Path homePersonaRuns = PersonaEvalRunner.defaultRunsDirectory();
        if (Files.isDirectory(homePersonaRuns)) {
            roots.add(homePersonaRuns.toAbsolutePath().normalize());
        }
        Path homeMultihopRuns = PolysemyGraphRagRunner.defaultRunsDirectory();
        if (Files.isDirectory(homeMultihopRuns)) {
            roots.add(homeMultihopRuns.toAbsolutePath().normalize());
        }
        Path homeMemoryRuns = EvidenceRevisionAuditRunner.defaultRunsDirectory();
        if (Files.isDirectory(homeMemoryRuns)) {
            roots.add(homeMemoryRuns.toAbsolutePath().normalize());
        }

        List<Path> found = new ArrayList<>();
        for (Path dir : roots) {
            try (Stream<Path> stream = Files.list(dir)) {
                stream.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith("-compare.json"))
                        .forEach(found::add);
            } catch (IOException ignored) {
            }
        }
        found.sort(Comparator.comparingLong(BuiltinEvalService::lastModifiedSafe).reversed());
        return found;
    }

    private ObjectNode parseReportSummary(Path jsonFile) {
        try {
            JsonNode root = MAPPER.readTree(jsonFile.toFile());
            if (!root.isObject()) {
                return null;
            }
            String fileName = jsonFile.getFileName().toString();
            String reportId = stripCompareSuffix(fileName);
            String track = root.path("track").asText("");
            String baseline = root.path("baseline").asText("");
            String family = inferFamily(track, jsonFile);
            EvalCategory category = EvalCategory.forSuiteAndFamily(track, family);

            ObjectNode node = MAPPER.createObjectNode();
            node.put("reportId", reportId);
            node.put("track", track);
            node.put("family", family);
            node.put("category", category.id());
            node.put("categoryLabel", category.label());
            node.put("baseline", baseline);
            node.put("jsonPath", jsonFile.toString());
            Path mdFile = jsonFile.resolveSibling(reportId + "-compare.md");
            node.put("hasMarkdown", Files.isRegularFile(mdFile));
            if (Files.isRegularFile(mdFile)) {
                node.put("mdPath", mdFile.toString());
            }
            Path econFile = jsonFile.resolveSibling(reportId + "-economics.json");
            boolean hasEcon = Files.isRegularFile(econFile);
            node.put("hasEconomics", hasEcon);
            if (hasEcon) {
                try {
                    JsonNode econRoot = MAPPER.readTree(econFile.toFile());
                    node.put("targetModel", econRoot.path("targetModel").asText(""));
                    node.put("targetProvider", econRoot.path("targetProvider").asText(""));
                    JsonNode armEcons = econRoot.path("armEconomics");
                    if (armEcons.isArray() && !armEcons.isEmpty()) {
                        JsonNode best = armEcons.get(0);
                        for (JsonNode ae : armEcons) {
                            double curCost = ae.path("bestCostPer1MValidSlaTokensUsd").asDouble(Double.POSITIVE_INFINITY);
                            double bestCost = best.path("bestCostPer1MValidSlaTokensUsd").asDouble(Double.POSITIVE_INFINITY);
                            if (ae.path("meetsQualityFloorAtMaxContext").asBoolean(false)
                                    && (!best.path("meetsQualityFloorAtMaxContext").asBoolean(false) || curCost < bestCost)) {
                                best = ae;
                            }
                        }
                        if (best.path("bestCostPer1MValidSlaTokensUsd").isNumber()) {
                            node.put("costPer1MValidSlaTokensUsd", best.path("bestCostPer1MValidSlaTokensUsd").asDouble());
                        }
                        if (best.path("grossMarginPct").isNumber()) {
                            node.put("grossMarginPct", best.path("grossMarginPct").asDouble());
                        }
                        node.put("qualityAtMaxContext", best.path("qualityAtMaxContext").asDouble(0.0));
                        node.put("qualityFloorPassed", best.path("meetsQualityFloorAtMaxContext").asBoolean(false));
                        node.put("peakValidGoodputTokPerSec", best.path("peakValidGoodputTokPerSec").asDouble(0.0));
                        node.put("maxContextTokens", best.path("maxContextTokens").asInt(0));
                    }
                } catch (Exception ignored) {
                    // Best-effort summary enrichment
                }
            }
            node.put("modifiedAt", Instant.ofEpochMilli(lastModifiedSafe(jsonFile)).toString());

            ArrayNode armsSummary = node.putArray("arms");
            JsonNode arms = root.path("arms");
            int maxCases = 0;
            int totalErrors = 0;
            String primaryMetric = "";
            double bestScore = -1.0;
            String bestArm = "";
            if (arms.isArray()) {
                for (JsonNode arm : arms) {
                    ObjectNode a = armsSummary.addObject();
                    String armName = arm.path("arm").asText("");
                    int cases = arm.path("totalCases").asInt(0);
                    int errs = arm.path("errors").asInt(0);
                    double score = arm.path("primaryScore").asDouble(0.0);
                    String metricName = arm.path("primaryMetricName").asText("");
                    a.put("arm", armName);
                    a.put("totalCases", cases);
                    a.put("errors", errs);
                    a.put("primaryScore", score);
                    a.put("primaryMetricName", metricName);
                    if (arm.path("metrics").has("p50_ms")) {
                        a.put("p50Ms", arm.path("metrics").path("p50_ms").asDouble());
                    }
                    maxCases = Math.max(maxCases, cases);
                    totalErrors += errs;
                    if (primaryMetric.isEmpty() && !metricName.isEmpty()) {
                        primaryMetric = metricName;
                    }
                    if (score > bestScore) {
                        bestScore = score;
                        bestArm = armName;
                    }
                }
            }
            node.put("totalCases", maxCases);
            node.put("totalErrors", totalErrors);
            node.put("primaryMetricName", primaryMetric);
            if (bestScore >= 0.0) {
                node.put("bestArm", bestArm);
                node.put("bestScore", bestScore);
            }
            JsonNode paired = root.path("paired");
            if (paired.isArray() && !paired.isEmpty()) {
                ArrayNode pairedOut = node.putArray("paired");
                for (JsonNode p : paired) {
                    ObjectNode po = pairedOut.addObject();
                    po.put("baseline", p.path("baseline").asText(""));
                    po.put("other", p.path("other").asText(""));
                    po.put("primaryDeltaPp", p.path("primaryDeltaPp").asDouble(0.0));
                    po.put("baselineWins", p.path("baselineWins").asInt(0));
                    po.put("ties", p.path("ties").asInt(0));
                    po.put("baselineLosses", p.path("baselineLosses").asInt(0));
                }
            }
            return node;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String inferFamily(String track, Path jsonFile) {
        if (track != null && !track.isBlank()) {
            String norm = track.trim().toLowerCase(Locale.ROOT);
            Optional<BuiltinEvalCatalog.SuiteSpec> exact = BuiltinEvalCatalog.find(norm);
            if (exact.isPresent()) {
                return exact.get().family();
            }
            if (norm.startsWith("halueval") || norm.startsWith("coding") || norm.startsWith("graph")
                    || norm.startsWith("retrieval")) {
                return "core";
            }
            if (norm.startsWith("ragbench")) {
                return "ragbench";
            }
            if (norm.startsWith("beam") || norm.startsWith("longmemeval") || norm.startsWith("locomo")) {
                return "memory";
            }
            if (norm.startsWith("long-context") || norm.startsWith("kv-quant") || norm.startsWith("ruler")
                    || norm.startsWith("mrcr")) {
                return "long-context";
            }
            if (norm.startsWith("gui-grounding") || norm.startsWith("screenspot") || norm.startsWith("osworld")
                    || norm.startsWith("computer-use") || norm.startsWith("os-harm") || norm.startsWith("cua-safety")) {
                return "computer-use";
            }
            if (norm.startsWith("mcp-guardrail") || norm.startsWith("agentdojo") || norm.startsWith("stepshield")
                    || norm.startsWith("mcp-poisoning") || norm.startsWith("tool-state-effects")
                    || norm.startsWith("winnilab") || norm.startsWith("side-effect-audit")
                    || norm.startsWith("cost-guardrail") || norm.startsWith("crawlcheck")
                    || norm.startsWith("lookalike-domain") || norm.startsWith("robots-compliance")
                    || norm.startsWith("execsafe") || norm.startsWith("d2d")
                    || norm.startsWith("removal-hijacking") || norm.startsWith("path-compliance")
                    || norm.startsWith("parser-diff") || norm.startsWith("two-parsers")
                    || norm.startsWith("json-desync") || norm.startsWith("tool-arg-parity")) {
                return "security";
            }
            if (norm.startsWith("evidence-revision") || norm.startsWith("embedding-flips")
                    || norm.startsWith("small-vectors")) {
                return "memory";
            }
            if (norm.startsWith("polysemy") || norm.startsWith("denom") || norm.startsWith("entity-disambiguation")) {
                return "multihop";
            }
            if (norm.startsWith("persona") || norm.startsWith("deepeval-persona")
                    || norm.startsWith("sycophancy") || norm.startsWith("roleplay")
                    || norm.startsWith("timechara") || norm.startsWith("incharacter")
                    || norm.startsWith("goose") || norm.startsWith("swaybench")
                    || norm.startsWith("quant-sycophancy")) {
                return "persona";
            }
            if (norm.startsWith("chat-")) {
                return "throughput";
            }
        }
        String pathStr = jsonFile.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        if (pathStr.contains("/computer-use/") || pathStr.contains("/gui-grounding/")) return "computer-use";
        if (pathStr.contains("/security/") || pathStr.contains("/mcp-guardrail")) return "security";
        if (pathStr.contains("/persona/")) return "persona";
        if (pathStr.contains("/long-context/runs/")) return "long-context";
        if (pathStr.contains("/throughput/runs/")) return "throughput";
        if (pathStr.contains("/memory/runs/")) return "memory";
        if (pathStr.contains("/officeqa/runs/")) return "officeqa";
        if (pathStr.contains("/multihop/runs/")) return "multihop";
        if (pathStr.contains("/graph/runs/") || pathStr.contains("/retrieval/runs/")) return "core";
        return "core";
    }

    private void reconcileJob(JobRecord rec) {
        boolean dirty = false;
        if ("running".equals(rec.status)) {
            Integer exitFromFile = readExitCode(rec.exitCodeFile);
            if (exitFromFile != null) {
                rec.exitCode = exitFromFile;
                rec.status = exitFromFile == 0 ? "completed" : "failed";
                if (rec.finishedAt == null) {
                    rec.finishedAt = Instant.now().toString();
                }
                dirty = true;
            } else {
                boolean alive = rec.pid > 0 && ProcessHandle.of(rec.pid).map(ProcessHandle::isAlive).orElse(false);
                if (!alive) {
                    // Process died without writing exit code; check again in case of race
                    Integer retryExit = readExitCode(rec.exitCodeFile);
                    if (retryExit != null) {
                        rec.exitCode = retryExit;
                        rec.status = retryExit == 0 ? "completed" : "failed";
                    } else {
                        rec.status = "failed";
                        if (rec.error == null) {
                            rec.error = "Process exited without writing an exit status";
                        }
                    }
                    if (rec.finishedAt == null) {
                        rec.finishedAt = Instant.now().toString();
                    }
                    dirty = true;
                }
            }
        }
        if (attachGeneratedReports(rec)) {
            dirty = true;
        }
        if (dirty) {
            try {
                saveJob(rec);
            } catch (IOException ignored) {
            }
        }
    }

    private boolean attachGeneratedReports(JobRecord rec) {
        if (rec.runsDir == null || rec.jobId == null) {
            return false;
        }
        boolean changed = false;
        Path runsPath = Path.of(rec.runsDir);
        Path compareJson = runsPath.resolve(rec.jobId + "-compare.json");
        if (Files.isRegularFile(compareJson) && !compareJson.toString().equals(rec.compareJsonPath)) {
            rec.compareJsonPath = compareJson.toString();
            changed = true;
        }
        Path compareMd = runsPath.resolve(rec.jobId + "-compare.md");
        if (Files.isRegularFile(compareMd) && !compareMd.toString().equals(rec.compareMdPath)) {
            rec.compareMdPath = compareMd.toString();
            changed = true;
        }
        return changed;
    }

    private ObjectNode jobToJson(JobRecord rec, boolean includeLogTail, int tailLines) {
        ObjectNode n = MAPPER.valueToTree(rec);
        if (rec.startedAt != null) {
            try {
                Instant start = Instant.parse(rec.startedAt);
                Instant end = rec.finishedAt != null ? Instant.parse(rec.finishedAt) : Instant.now();
                n.put("elapsedMs", Math.max(0L, end.toEpochMilli() - start.toEpochMilli()));
            } catch (Exception ignored) {
            }
        }
        if (rec.command != null) {
            n.put("commandLine", formatShellPreview(rec.command));
        }
        if (rec.compareJsonPath != null) {
            Path p = Path.of(rec.compareJsonPath);
            if (Files.isRegularFile(p)) {
                ObjectNode summary = parseReportSummary(p);
                if (summary != null) {
                    n.set("reportSummary", summary);
                }
            }
        }
        if (includeLogTail && rec.logFile != null) {
            Path logPath = Path.of(rec.logFile);
            if (Files.isRegularFile(logPath)) {
                n.put("logTail", readTail(logPath, tailLines <= 0 ? 120 : tailLines));
            } else {
                n.put("logTail", "");
            }
        }
        return n;
    }

    private void saveJob(JobRecord rec) throws IOException {
        Files.createDirectories(jobsDirectory);
        Path file = jobsDirectory.resolve(rec.jobId + ".json");
        MAPPER.writeValue(file.toFile(), rec);
    }

    private Optional<JobRecord> loadJob(String jobId) {
        Path file = jobsDirectory.resolve(jobId + ".json");
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(MAPPER.readValue(file.toFile(), JobRecord.class));
        } catch (IOException ignored) {
            return Optional.empty();
        }
    }

    private List<JobRecord> loadAllJobs() {
        if (!Files.isDirectory(jobsDirectory)) {
            return List.of();
        }
        List<JobRecord> list = new ArrayList<>();
        try (Stream<Path> stream = Files.list(jobsDirectory)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .forEach(p -> {
                        try {
                            list.add(MAPPER.readValue(p.toFile(), JobRecord.class));
                        } catch (IOException ignored) {
                        }
                    });
        } catch (IOException ignored) {
        }
        list.sort(Comparator.comparing((JobRecord r) -> r.startedAt == null ? "" : r.startedAt).reversed());
        return list;
    }

    private static Integer readExitCode(String exitCodeFile) {
        if (exitCodeFile == null || exitCodeFile.isBlank()) {
            return null;
        }
        Path p = Path.of(exitCodeFile);
        if (!Files.isRegularFile(p)) {
            return null;
        }
        try {
            String text = Files.readString(p, StandardCharsets.UTF_8).trim();
            if (text.isEmpty()) {
                return null;
            }
            return Integer.parseInt(text);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String readTail(Path file, int maxLines) {
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            if (lines.size() <= maxLines) {
                return String.join("\n", lines);
            }
            return String.join("\n", lines.subList(lines.size() - maxLines, lines.size()));
        } catch (IOException e) {
            return "";
        }
    }

    private static long lastModifiedSafe(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static String stripCompareSuffix(String fileName) {
        return fileName.endsWith("-compare.json")
                ? fileName.substring(0, fileName.length() - "-compare.json".length())
                : fileName;
    }

    private static String validateSafeId(String value, String field) {
        if (value == null || !SAFE_ID_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException(field + " must match [A-Za-z0-9][A-Za-z0-9._-]{0,127}");
        }
        return value;
    }

    private static String validateToken(String value, String field) {
        String trimmed = value.trim();
        if (!SAFE_TOKEN_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid characters in " + field + ": " + trimmed);
        }
        return trimmed;
    }

    private static String cleanPathArg(String value, String field) {
        String trimmed = value.trim();
        if (trimmed.isEmpty() || trimmed.indexOf('\0') >= 0 || trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("Invalid path for " + field);
        }
        return trimmed;
    }

    public static String formatShellPreview(List<String> cmd) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cmd.size(); i++) {
            if (i > 0) sb.append(' ');
            String arg = cmd.get(i);
            if (arg.matches("^[A-Za-z0-9._:/@+,=-]+$")) {
                sb.append(arg);
            } else {
                sb.append('\'').append(arg.replace("'", "'\"'\"'")).append('\'');
            }
        }
        return sb.toString();
    }
}
