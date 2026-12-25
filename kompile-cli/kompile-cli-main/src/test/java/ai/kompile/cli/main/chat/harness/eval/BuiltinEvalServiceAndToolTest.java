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

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.HarnessEvalGatewaySlashCommands;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.BuiltinEvalTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BuiltinEvalServiceAndToolTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void catalogCoversCoreMemoryOfficeQaAndMultiHopSuites() {
        assertTrue(BuiltinEvalCatalog.suites().size() >= 75);
        for (String expected : List.of(
                "graph", "qa", "halueval", "retrieval", "coding",
                "chat-speed", "tok-s", "tps", "chat-tps", "chat-prefill", "chat-cache", "chat-concurrency",
                "long-context-economics", "long-context", "long-context-quality", "long-context-goodput", "kv-quant-drift",
                "longmemeval", "locomo", "beam", "beam-100k", "beam-500k", "beam-1m", "beam-10m",
                "officeqa", "officeqa-pro", "tatqa", "finqa", "wikitableqa", "wtq", "docmath",
                "hotpotqa", "musique", "musique-hard", "2wikimultihop", "2wiki", "ragbench",
                "legalbench-cuad", "tydiqa", "squadv1", "squadv2", "natural-questions", "nq",
                "graphrag-bench-medical", "graphrag-bench-novel", "clapnq")) {
            assertTrue(BuiltinEvalCatalog.find(expected).isPresent(),
                    "Catalog missing built-in suite or alias: " + expected);
        }
        assertFalse(BuiltinEvalCatalog.presets().isEmpty());
    }

    @Test
    void dryRunBuildsSafeCommandAndRejectsInvalidInputs(@TempDir Path tmp) throws Exception {
        Path evalsDir = createStubEvalsDir(tmp, "exit 0");
        BuiltinEvalService svc = new BuiltinEvalService(tmp, tmp.resolve("jobs"), evalsDir);

        BuiltinEvalService.RunRequest req = new BuiltinEvalService.RunRequest(
                "hotpotqa", List.of("no-kb", "rag", "oracle-docs"),
                12, 6, 2, "anthropic", null, "oauth", "default", "opus", "low", null,
                null, null, true, null, null, null, null,
                tmp.resolve("proj").toString(), null, null, null, null,
                "hotpot-smoke", null, null, null, null,
                null, true, true, null, null, List.of());

        ObjectNode res = svc.startRun(req);
        assertTrue(res.path("ok").asBoolean());
        assertTrue(res.path("dryRun").asBoolean());
        assertEquals("hotpot-smoke", res.path("jobId").asText());
        String cmdLine = res.path("commandLine").asText();
        assertTrue(cmdLine.contains("hotpotqa"));
        assertTrue(cmdLine.contains("--arms no-kb,rag,oracle-docs"));
        assertTrue(cmdLine.contains("--limit 12"));
        assertTrue(cmdLine.contains("--provider anthropic"));
        assertTrue(cmdLine.contains("--crawl-corpus true"));
        assertTrue(cmdLine.contains("--resume"));
        assertTrue(cmdLine.contains("--dry-run"));

        assertThrows(IllegalArgumentException.class, () -> svc.startRun(new BuiltinEvalService.RunRequest(
                "not-a-real-suite", List.of(), null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, true, null, null, List.of())));

        assertThrows(IllegalArgumentException.class, () -> svc.startRun(new BuiltinEvalService.RunRequest(
                "qa", List.of(), null, null, null, null, null, null, null, null, null, "file:///etc/passwd",
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, true, null, null, List.of())));
    }

    @Test
    void runsStubEvalTracksJobStatusAndDiscoversCompareReport(@TempDir Path tmp) throws Exception {
        String script = """
                #!/usr/bin/env bash
                set -euo pipefail
                suite="$1"; shift
                runs_dir=""
                job=""
                while [ $# -gt 0 ]; do
                  case "$1" in
                    --runs-dir) runs_dir="$2"; shift 2 ;;
                    --job) job="$2"; shift 2 ;;
                    *) shift ;;
                  esac
                done
                echo "Running stub suite=$suite job=$job"
                mkdir -p "$runs_dir"
                cat > "$runs_dir/${job}-compare.json" <<'EOF'
                {
                  "schema": "kompile-samediff-eval-compare/1",
                  "track": "graph-symbolic",
                  "baseline": "symbolic-kb",
                  "arms": [
                    {
                      "arm": "symbolic-kb",
                      "totalCases": 5,
                      "errors": 0,
                      "primaryScore": 1.0,
                      "primaryMetricName": "Accuracy",
                      "metrics": { "Accuracy": 1.0, "p50_ms": 12.0 }
                    }
                  ],
                  "paired": []
                }
                EOF
                printf '# Stub Compare Report\\n' > "$runs_dir/${job}-compare.md"
                echo "Done!"
                """;
        Path evalsDir = createStubEvalsDir(tmp, script);
        BuiltinEvalService svc = new BuiltinEvalService(tmp, tmp.resolve("jobs"), evalsDir);

        BuiltinEvalService.RunRequest req = new BuiltinEvalService.RunRequest(
                "graph", List.of("symbolic-kb"), 5, null, null,
                null, null, null, null, null, null, null,
                "symbolic", null, null, null, null, null, null,
                null, null, null, null, null, "graph-stub-1", null,
                null, null, null, true, null, false, true, 30, List.of());

        ObjectNode runRes = svc.startRun(req);
        assertTrue(runRes.path("ok").asBoolean());
        JsonNode job = runRes.path("job");
        assertEquals("completed", job.path("status").asText());
        assertEquals(0, job.path("exitCode").asInt());
        assertTrue(job.path("logTail").asText().contains("Running stub suite=graph job=graph-stub-1"));
        assertTrue(job.path("compareJsonPath").asText().endsWith("graph-stub-1-compare.json"));

        ObjectNode jobs = svc.listJobs("all");
        assertEquals(1, jobs.path("total").asInt());
        assertEquals(1, jobs.path("completed").asInt());

        ObjectNode reports = svc.listReports("all", "graph-stub-1", 20);
        assertEquals(1, reports.path("total").asInt());
        assertEquals("graph-stub-1", reports.path("reports").get(0).path("reportId").asText());
        assertEquals(1.0, reports.path("reports").get(0).path("bestScore").asDouble(), 1e-6);

        ObjectNode detail = svc.getReport("graph-stub-1");
        assertTrue(detail.path("markdown").asText().contains("Stub Compare Report"));
        assertEquals("graph-symbolic", detail.path("report").path("track").asText());
    }

    @Test
    void mcpToolAndSlashCommandSupportBuiltinEvals(@TempDir Path tmp) throws Exception {
        Path evalsDir = createStubEvalsDir(tmp, "#!/usr/bin/env bash\nexit 0\n");

        BuiltinEvalTool tool = new BuiltinEvalTool();
        assertEquals("builtin_eval", tool.id());
        ToolContext ctx = new ToolContext("test-builtin-eval", null, new PermissionService(), tmp, null);

        ObjectNode listParams = MAPPER.createObjectNode();
        listParams.put("action", "list_suites");
        listParams.put("family", "memory");
        listParams.put("evals_dir", evalsDir.toString());
        ToolResult listRes = tool.execute(listParams, ctx);
        assertFalse(listRes.isError());
        JsonNode listJson = MAPPER.readTree(listRes.getOutput());
        assertTrue(listJson.path("ok").asBoolean());
        assertTrue(listJson.path("matchedSuites").asInt() >= 6);

        ObjectNode dryParams = MAPPER.createObjectNode();
        dryParams.put("action", "run");
        dryParams.put("suite", "graph");
        dryParams.put("mode", "symbolic");
        dryParams.put("in_process", true);
        dryParams.put("dry_run", true);
        dryParams.put("evals_dir", evalsDir.toString());
        ToolResult dryRes = tool.execute(dryParams, ctx);
        assertFalse(dryRes.isError());
        JsonNode dryJson = MAPPER.readTree(dryRes.getOutput());
        assertTrue(dryJson.path("dryRun").asBoolean());
        assertTrue(dryJson.path("commandLine").asText().contains("--in-process"));

        // Slash command /eval builtin run ... --dry-run
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (PrintStream ps = new PrintStream(baos, true, StandardCharsets.UTF_8)) {
            HarnessEvalGatewaySlashCommands.handleEval(
                    "builtin run graph --mode symbolic --in-process --dry-run", tmp, ps);
        }
        String slashOut = baos.toString(StandardCharsets.UTF_8);
        assertTrue(slashOut.contains("\"dryRun\" : true"), "Expected dryRun JSON output, got: " + slashOut);

        // Picocli subcommand kompile eval builtin suites --json
        int rc = new CommandLine(new BuiltinEvalCommand()).execute(
                "suites", "--family", "core", "--evals-dir", evalsDir.toString(), "--json");
        assertEquals(0, rc);
    }

    private static Path createStubEvalsDir(Path root, String scriptBody) throws Exception {
        Path evalsDir = root.resolve("evals");
        Files.createDirectories(evalsDir);
        Path runSh = evalsDir.resolve("run.sh");
        Files.writeString(runSh, scriptBody.startsWith("#!") ? scriptBody : "#!/usr/bin/env bash\n" + scriptBody + "\n",
                StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(runSh, PosixFilePermissions.fromString("rwxr-xr-x"));
        return evalsDir;
    }
}
