/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.enforcer.EnforcerConfig;
import ai.kompile.cli.main.chat.enforcer.MemoryResponseMandate;
import ai.kompile.cli.main.chat.incidents.IncidentStore;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end tests for CLI chat memory improvements:
 * retrieval precision, recency/type/usage ranking, action-time scoped delivery,
 * supersede/prune/sync_index lifecycle, changelog wiring, and smart mandate mode.
 */
@TemporaryUserHome
class MemoryLifecycleAndScopedDeliveryTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @TempDir
    Path project;

    private ToolContext newContext(ToolRegistry registry) {
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        return new ToolContext("test-session", null, permissions, project, registry);
    }

    @Test
    void retrieveTaskMemoryRejectsSingleProseWordNoiseAndSurfacesRelevantMatch() throws Exception {
        Path memDir = MemoryTool.memoryDirectory("project", project);
        Files.createDirectories(memDir);

        // Unrelated dialog memory that happens to mention "loading..."
        Files.writeString(memDir.resolve("quiet_dialog.md"),
                """
                ---
                name: quiet-session-config-dialog
                description: Quiet dialog fix for loading spinner in session config UI
                type: project
                ---

                Display a loading indicator while fetching settings in the dialog.
                """, StandardCharsets.UTF_8);

        // Actually relevant memory
        Files.writeString(memDir.resolve("cli_memory_audit.md"),
                """
                ---
                name: cli-memory-stack-audit
                description: Audit of CLI chat memory stack and recall pipeline
                type: project
                ---

                The CLI chat memory stack injects MEMORY.md and task-relevant memories.
                """, StandardCharsets.UTF_8);

        var result = MemoryTool.retrieveTaskMemory(project,
                "Go through the kompile cli chat and audit how we currently use memory while loading.");
        assertEquals(MemoryTool.TaskMemoryStatus.MATCHES, result.status());
        assertTrue(result.context().contains("cli-memory-stack-audit"), result.context());
        assertFalse(result.context().contains("quiet-session-config-dialog"),
                "single-word stop/prose hit must not pollute task memory:\n" + result.context());
    }

    @Test
    void incidentStoreRequiresMultiTokenMatchOnMultiWordQueries() throws Exception {
        ObjectNode draft = MAPPER.createObjectNode()
                .put("title", "Ledger interrupt bug")
                .put("symptom", "ClosedByInterruptException during journal append")
                .put("invariant", "Clear interrupt state before FileChannel write");
        new IncidentStore(project).mutate("add", null, 0, draft, null, "seed");

        // Multi-word prompt mentioning only one unrelated overlapping word ("write" is a stop word, "append" is 1 token)
        String weak = new IncidentStore(project).context("audit memory pipeline append strategy", null, 1800);
        assertTrue(weak.isEmpty(), "single-token weak match on multi-word prompt must be suppressed: " + weak);

        // Strong 2-token match still surfaces
        String strong = new IncidentStore(project).context("journal ledger append failure", null, 1800);
        assertTrue(strong.contains("Ledger interrupt bug"), strong);
    }

    @Test
    void scopedMemoriesAutoSurfaceOncePerSessionOnMatchingReadAndBuild() throws Exception {
        ToolRegistry registry = new ToolRegistry(MAPPER);
        MemoryTool memoryTool = new MemoryTool();
        registry.register(memoryTool);
        registry.register(new ReadTool());
        ToolContext ctx = newContext(registry);

        // Save a path-scoped memory and a command-scoped memory
        ObjectNode savePath = MAPPER.createObjectNode()
                .put("action", "save")
                .put("memoryType", "feedback")
                .put("name", "direct-llm-wire-rule")
                .put("description", "Preserve prompt cache prefix on wire projection")
                .put("content", "Never split live assistant text and tool_use blocks across separate messages.");
        savePath.putArray("paths").add("src/chat/config/**");
        ToolResult savedPath = memoryTool.execute(savePath, ctx);
        assertFalse(savedPath.isError(), savedPath.getOutput());
        assertTrue(savedPath.getOutput().contains("Action-time triggers: paths=[src/chat/config/**]"));

        ObjectNode saveCmd = MAPPER.createObjectNode()
                .put("action", "save")
                .put("memoryType", "feedback")
                .put("name", "mvn-offline-rule")
                .put("description", "Use local DL4J reactor artifacts for mvn builds")
                .put("content", "Always pass -o when building against locally installed DL4J snapshots.");
        saveCmd.putArray("commands").add("mvn");
        assertFalse(memoryTool.execute(saveCmd, ctx).isError());

        // Create target source file
        Path srcFile = project.resolve("src/chat/config/DirectLlmClient.java");
        Files.createDirectories(srcFile.getParent());
        Files.writeString(srcFile, "class DirectLlmClient {}\n", StandardCharsets.UTF_8);

        // First read via ToolRegistry surfaces the path-scoped memory
        ToolResult firstRead = registry.execute("read",
                MAPPER.createObjectNode().put("file_path", "src/chat/config/DirectLlmClient.java"), ctx);
        assertFalse(firstRead.isError());
        assertTrue(firstRead.getOutput().contains(ScopedMemoryDelivery.SECTION_HEADER), firstRead.getOutput());
        assertTrue(firstRead.getOutput().contains("direct-llm-wire-rule"), firstRead.getOutput());
        assertFalse(firstRead.getOutput().contains("mvn-offline-rule"), firstRead.getOutput());

        // Second read in the same session does NOT repeat the already-delivered memory
        ToolResult secondRead = registry.execute("read",
                MAPPER.createObjectNode().put("file_path", "src/chat/config/DirectLlmClient.java"), ctx);
        assertFalse(secondRead.isError());
        assertFalse(secondRead.getOutput().contains("direct-llm-wire-rule"),
                "scoped memory must be delivered at most once per session:\n" + secondRead.getOutput());

        // Command-scoped delivery triggers on matching build command and dedups on repeat
        ToolResult buildRes = ScopedMemoryDelivery.enrich("build",
                MAPPER.createObjectNode().put("command", "/usr/bin/mvn -pl :kompile-cli-main test"),
                ctx, ToolResult.success("build", "BUILD SUCCESS"));
        assertTrue(buildRes.getOutput().contains("mvn-offline-rule"), buildRes.getOutput());

        ToolResult repeatBuild = ScopedMemoryDelivery.enrich("build",
                MAPPER.createObjectNode().put("command", "mvn test"),
                ctx, ToolResult.success("build", "BUILD SUCCESS"));
        assertFalse(repeatBuild.getOutput().contains("mvn-offline-rule"));
    }

    @Test
    void scopedDeliveryCachesTriggerSnapshotAcrossRepeatedCallsAndInvalidatesOnSave() throws Exception {
        ScopedMemoryDelivery.clearCacheForTest();
        ToolRegistry registry = new ToolRegistry(MAPPER);
        MemoryTool memoryTool = new MemoryTool();
        registry.register(memoryTool);
        ToolContext ctx = newContext(registry);

        // Create project memory dir with a regular (non-scoped) memory
        ObjectNode plain = MAPPER.createObjectNode()
                .put("action", "save")
                .put("memoryType", "project")
                .put("name", "plain-note")
                .put("description", "Unscoped memory")
                .put("content", "General note without path or command triggers.");
        assertFalse(memoryTool.execute(plain, ctx).isError());

        // Repeated reads on unrelated files load the SQLite snapshot once, then hit the cache
        for (int i = 0; i < 5; i++) {
            ToolResult r = ScopedMemoryDelivery.enrich("read",
                    MAPPER.createObjectNode().put("file_path", "src/other/File" + i + ".java"),
                    ctx, ToolResult.success("read", "body"));
            assertEquals("body", r.getOutput());
        }
        int loadsAfterSteadyState = ScopedMemoryDelivery.cacheLoadCountForTest();
        assertTrue(loadsAfterSteadyState <= 2,
                "Expected at most one load per existing scope (project/global), got " + loadsAfterSteadyState);

        // Saving a new path-scoped memory invalidates the project scope cache immediately
        ObjectNode scoped = MAPPER.createObjectNode()
                .put("action", "save")
                .put("memoryType", "feedback")
                .put("name", "mcp-hot-path-rule")
                .put("description", "Keep MCP tool calls non-blocking")
                .put("content", "Do not open SQLite per read call.");
        scoped.putArray("paths").add("src/mcp/**");
        assertFalse(memoryTool.execute(scoped, ctx).isError());

        ToolResult matched = ScopedMemoryDelivery.enrich("read",
                MAPPER.createObjectNode().put("file_path", "src/mcp/Server.java"),
                ctx, ToolResult.success("read", "class Server {}"));
        assertTrue(matched.getOutput().contains("mcp-hot-path-rule"), matched.getOutput());
        assertEquals(loadsAfterSteadyState + 1, ScopedMemoryDelivery.cacheLoadCountForTest());
    }

    @Test
    void supersedesDeactivatesOlderMemoryAndWriteHygieneWarnsOnEphemeralFeedback() throws Exception {
        MemoryTool tool = new MemoryTool();
        ToolContext ctx = newContext(new ToolRegistry(MAPPER));

        ObjectNode v1 = MAPPER.createObjectNode()
                .put("action", "save")
                .put("memoryType", "project")
                .put("name", "cache-policy-v1")
                .put("description", "Old cache policy for DSP plans")
                .put("content", "DSP plans are kept only in memory.");
        assertFalse(tool.execute(v1, ctx).isError());

        ObjectNode v2 = MAPPER.createObjectNode()
                .put("action", "save")
                .put("memoryType", "project")
                .put("name", "cache-policy-v2")
                .put("description", "Current cache policy for DSP plans")
                .put("supersedes", "cache_policy_v1.md")
                .put("content", "DSP plans are persisted on disk in DspPlanDiskCache.");
        ToolResult v2Res = tool.execute(v2, ctx);
        assertFalse(v2Res.isError(), v2Res.getOutput());
        assertTrue(v2Res.getOutput().contains("status=superseded"), v2Res.getOutput());

        // Active recall only returns v2, not superseded v1
        ToolResult recalled = tool.execute(MAPPER.createObjectNode()
                .put("action", "recall").put("query", "DSP plans cache policy"), ctx);
        assertTrue(recalled.getOutput().contains("cache-policy-v2"), recalled.getOutput());
        assertFalse(recalled.getOutput().contains("cache-policy-v1"), recalled.getOutput());

        // Ephemeral test run saved as feedback emits hygiene warning
        ObjectNode badFeedback = MAPPER.createObjectNode()
                .put("action", "save")
                .put("memoryType", "feedback")
                .put("name", "test_2026_07_19_qwen_run")
                .put("description", "One-off test run")
                .put("content", "Test failed on step 2.");
        ToolResult warnRes = tool.execute(badFeedback, ctx);
        assertFalse(warnRes.isError());
        assertTrue(warnRes.getOutput().contains("dated test/run log"), warnRes.getOutput());
    }

    @Test
    void statsPruneSyncIndexAndChangelogManageMemoryLifecycle() throws Exception {
        MemoryTool tool = new MemoryTool();
        ToolContext ctx = newContext(new ToolRegistry(MAPPER));
        Path memDir = MemoryTool.memoryDirectory("project", project);
        Files.createDirectories(memDir);

        // Create an orphan active file not listed in MEMORY.md, aged 90 days (never recalled)
        Path staleProject = memDir.resolve("stale_debug_note.md");
        Files.writeString(staleProject,
                """
                ---
                name: stale-debug-note
                description: Old July debug snapshot
                type: project
                ---

                Temporary debug trace from three months ago.
                """, StandardCharsets.UTF_8);
        long ninetyDaysAgo = Instant.now().minus(90, ChronoUnit.DAYS).toEpochMilli();
        Files.setLastModifiedTime(staleProject, FileTime.fromMillis(ninetyDaysAgo));

        // Create an old feedback rule (must NEVER be pruned even if 90 days old and 0 recalls)
        Path oldFeedback = memDir.resolve("standing_rule.md");
        Files.writeString(oldFeedback,
                """
                ---
                name: standing-rule
                description: Never reset git history
                type: feedback
                ---

                Never run git reset --hard.
                """, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(oldFeedback, FileTime.fromMillis(ninetyDaysAgo));

        // sync_index pulls both active orphans into MEMORY.md
        ToolResult synced = tool.execute(MAPPER.createObjectNode().put("action", "sync_index"), ctx);
        assertFalse(synced.isError(), synced.getOutput());
        assertEquals(2, synced.getMetadata().get("added"));

        // stats reports 2 active, 1 stale unused project memory
        ToolResult stats = tool.execute(MAPPER.createObjectNode().put("action", "stats"), ctx);
        assertFalse(stats.isError(), stats.getOutput());
        assertEquals(2, stats.getMetadata().get("active"));
        assertEquals(1, stats.getMetadata().get("staleUnused"));

        // prune dry-run does not modify stale_debug_note.md
        ToolResult dryPrune = tool.execute(MAPPER.createObjectNode()
                .put("action", "prune").put("stale_days", 60).put("apply", false), ctx);
        assertFalse(dryPrune.isError());
        assertEquals(1, dryPrune.getMetadata().get("candidates"));
        assertEquals(0, dryPrune.getMetadata().get("archived"));

        // prune apply=true archives stale_debug_note.md but preserves file on disk & keeps standing_rule.md active
        ToolResult appliedPrune = tool.execute(MAPPER.createObjectNode()
                .put("action", "prune").put("stale_days", 60).put("apply", true), ctx);
        assertFalse(appliedPrune.isError());
        assertEquals(1, appliedPrune.getMetadata().get("archived"));
        assertTrue(Files.exists(staleProject), "prune must archive, not delete");
        assertTrue(Files.readString(staleProject).contains("status: archived"));
        assertFalse(Files.readString(oldFeedback).contains("status: archived"));

        // changelog recorded sync_index and prune mutations
        ToolResult log = tool.execute(MAPPER.createObjectNode().put("action", "changelog"), ctx);
        assertFalse(log.isError());
        assertTrue(log.getOutput().contains("prune"), log.getOutput());
        assertTrue(log.getOutput().contains("sync_index"), log.getOutput());
    }

    @Test
    void recallStaysInlineByDefaultAndCoreToolsExposeMemory() throws Exception {
        MemoryTool tool = new MemoryTool();
        ToolContext ctx = newContext(new ToolRegistry(MAPPER));
        Path memDir = MemoryTool.memoryDirectory("project", project);
        Files.createDirectories(memDir);

        Files.writeString(memDir.resolve("long_note.md"),
                "---\nname: long-note\ndescription: Long note about nebula\ntype: project\n---\n\n"
                        + "nebula ".repeat(600), StandardCharsets.UTF_8);

        ToolResult concise = tool.execute(MAPPER.createObjectNode()
                .put("action", "recall").put("query", "nebula"), ctx);
        assertTrue(concise.getOutput().contains("use memory action=read file=long_note.md"), concise.getOutput());
        assertTrue(concise.getOutput().length() < 2_500, "default recall should stay compact inline");

        ToolResult full = tool.execute(MAPPER.createObjectNode()
                .put("action", "recall").put("query", "nebula").put("full", true), ctx);
        assertTrue(full.getOutput().length() > concise.getOutput().length());

        // DynamicToolManager includes memory in CORE tools so mandated recall never needs activate_tools
        DynamicToolManager dtm = new DynamicToolManager();
        dtm.register("memory", tool.description(), tool.parameterSchema());
        assertTrue(dtm.isActive("memory"), "memory must be an eager core tool");
    }

    @Test
    void smartMandateModeSatisfiesOnHostTaskMemoryOrShortContinuation() throws Exception {
        String hostMatchedPrompt = "<memory_context>\n"
                + MemoryTool.TASK_MEMORY_HEADER
                + "Historical context; verify before relying on it.\n"
                + "  ## cli-memory-audit (project, project/cli_memory_audit.md)\n"
                + "</memory_context>\n\nAudit memory handling";
        assertTrue(MemoryResponseMandate.isSmartSatisfied(hostMatchedPrompt, false));

        String hostNoMatchPrompt = "<memory_context>\n"
                + MemoryTool.TASK_MEMORY_HEADER
                + "No task-relevant typed memories matched this request.\n"
                + "</memory_context>\n\nAudit memory handling";
        assertFalse(MemoryResponseMandate.isSmartSatisfied(hostNoMatchPrompt, false));

        // Short continuation passes ONLY after an earlier recall in the session
        assertFalse(MemoryResponseMandate.isSmartSatisfied("Proceed on all", false));
        assertTrue(MemoryResponseMandate.isSmartSatisfied("Proceed on all", true));
        assertTrue(MemoryResponseMandate.isSmartSatisfied("\"Proceed\"", true));
        assertFalse(MemoryResponseMandate.isSmartSatisfied("Refactor the CUDA kernel allocator", true));

        // Mode parses smart vs every_turn cleanly from EnforcerConfig
        EnforcerConfig cfg = new EnforcerConfig();
        assertEquals(MemoryResponseMandate.Mode.SMART, MemoryResponseMandate.Settings.from(cfg).mode());
        cfg.setMemoryBeforeResponseMode("every_turn");
        assertEquals(MemoryResponseMandate.Mode.EVERY_TURN, MemoryResponseMandate.Settings.from(cfg).mode());
    }
}
