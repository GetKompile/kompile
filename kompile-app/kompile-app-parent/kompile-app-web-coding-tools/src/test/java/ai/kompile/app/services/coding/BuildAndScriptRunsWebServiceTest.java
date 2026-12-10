/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.coding;

import ai.kompile.app.services.coding.BuildProvenanceWebService.BuildDetailView;
import ai.kompile.app.services.coding.BuildProvenanceWebService.BuildListResponse;
import ai.kompile.app.services.coding.ConversationDiffsService.ConversationReviewDetail;
import ai.kompile.app.services.coding.ConversationDiffsService.ConversationReviewSummary;
import ai.kompile.app.services.coding.ScriptRunsWebService.RegisteredScriptView;
import ai.kompile.app.services.coding.ScriptRunsWebService.ScriptRunDetailView;
import ai.kompile.app.services.coding.ScriptRunsWebService.ScriptRunListResponse;
import ai.kompile.app.services.diffindex.ConversationTitleResolver;
import ai.kompile.app.services.diffindex.DiffIndexEntry;
import ai.kompile.app.services.diffindex.DiffIndexService;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import ai.kompile.cli.common.metrics.ToolInvocationContext;
import ai.kompile.cli.common.metrics.ToolInvocationDetails;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BuildAndScriptRunsWebServiceTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @TempDir
    Path tempDir;

    @Test
    void buildBrowserListsFiltersResolvesConversationsAndOutputs() throws Exception {
        Path project = tempDir.resolve("demo-repo");
        Path bpDir = project.resolve(".kompile/build-provenance");
        Files.createDirectories(bpDir);

        Map<String, Object> bp1 = Map.ofEntries(
                Map.entry("id", "bp-20261209100000-aaaaa"),
                Map.entry("timestamp", "2026-12-09T01:00:00Z"),
                Map.entry("description", "Compile web coding tools"),
                Map.entry("sessionId", "sess-build-1"),
                Map.entry("command", "mvn -pl :kompile-app-web-coding-tools test"),
                Map.entry("buildTool", "mvn"),
                Map.entry("source", "build-tool"),
                Map.entry("commit", "abcdef1234567890"),
                Map.entry("commitShort", "abcdef1"),
                Map.entry("branch", "main"),
                Map.entry("exitCode", 0),
                Map.entry("durationMs", 12500L),
                Map.entry("status", "success"),
                Map.entry("outputChars", 42),
                Map.entry("outputTruncated", false),
                Map.entry("outputPreview", "[INFO] BUILD SUCCESS\n")
        );
        Map<String, Object> bp2 = Map.ofEntries(
                Map.entry("id", "bp-20261209101000-bbbbb"),
                Map.entry("timestamp", "2026-12-09T01:10:00Z"),
                Map.entry("description", "Build Angular coding tools SPA"),
                Map.entry("sessionId", "sess-build-2"),
                Map.entry("command", "npm run build:coding-tools"),
                Map.entry("buildTool", "npm"),
                Map.entry("source", "build-tool"),
                Map.entry("commit", "1122334455667788"),
                Map.entry("commitShort", "1122334"),
                Map.entry("branch", "feat/ui"),
                Map.entry("exitCode", 1),
                Map.entry("durationMs", 4200L),
                Map.entry("status", "failed"),
                Map.entry("outputChars", 128),
                Map.entry("outputTruncated", false)
        );
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(bpDir.resolve("bp-20261209100000-aaaaa.json").toFile(), bp1);
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(bpDir.resolve("bp-20261209101000-bbbbb.json").toFile(), bp2);

        // Provide fallback tool-invocation-details for bp2 (which has no outputPreview)
        Path tcRoot = tempDir.resolve("tool-calls");
        Files.createDirectories(tcRoot);
        String journalLine = MAPPER.writeValueAsString(Map.of(
                "id", "inv-npm-1",
                "sessionId", "sess-build-2",
                "toolName", "build",
                "toolInput", "{\"command\":\"npm run build:coding-tools\"}",
                "timestamp", "2026-12-09T01:10:01Z",
                "isError", true,
                "durationMs", 4200
        ));
        Files.writeString(tcRoot.resolve("sess-build-2.jsonl"), journalLine + "\n");
        new ToolInvocationDetails(tcRoot).result(
                new ToolInvocationContext(
                        "inv-npm-1", "sess-build-2", ToolInvocationContext.PROVENANCE_CLIENT_DECLARED,
                        null, null, null, null, "build", "build", "agy", "mcp", System.currentTimeMillis()),
                "TS2304: Cannot find name 'Foo'",
                "TS2304: Cannot find name 'Foo'",
                null
        );

        ConversationTitleResolver titleResolver = stubTitleResolver(Map.of(
                "sess-build-1", "Backend Build Browser API",
                "sess-build-2", "Frontend Angular Build Browser"
        ));

        BuildProvenanceWebService svc = new BuildProvenanceWebService(
                null, titleResolver, tcRoot, List.of(project));

        BuildListResponse all = svc.listBuilds(null, null, null, null, null, null, null, "timestamp", "desc", 50);
        assertEquals(2, all.total());
        assertEquals(1, all.summary().passed());
        assertEquals(1, all.summary().failed());
        assertEquals(2, all.summary().uniqueConversations());
        assertEquals("Frontend Angular Build Browser", all.builds().get(0).conversationTitle());

        // Filter by conversation title (same UX as diffs)
        BuildListResponse byTitle = svc.listBuilds(null, "Angular Build", null, null, null, null, null, null, null, 50);
        assertEquals(1, byTitle.total());
        assertEquals("bp-20261209101000-bbbbb", byTitle.builds().get(0).id());

        // Detail for bp1 reads outputPreview directly
        BuildDetailView d1 = svc.getBuildDetail("bp-20261209100000-aaaaa", project.toString());
        assertNotNull(d1);
        assertEquals("provenance", d1.outputSource());
        assertTrue(d1.output().contains("BUILD SUCCESS"));

        // Detail for bp2 falls back cleanly to ToolInvocationDetails
        BuildDetailView d2 = svc.getBuildDetail("bp-20261209101000-bbbbb", project.toString());
        assertNotNull(d2);
        assertEquals("tool-invocation-details", d2.outputSource());
        assertTrue(d2.output().contains("Cannot find name 'Foo'"));
    }

    @Test
    void scriptRunsBrowserAggregatesDurableLedgerAndJournalRunsWithRegistry() throws Exception {
        Path project = tempDir.resolve("script-repo");
        Path srDir = project.resolve(".kompile/script-runs");
        Path scriptDir = project.resolve(".kompile/scripts/check-contracts");
        Path userScripts = tempDir.resolve("user-scripts");
        Path userScriptDir = userScripts.resolve("quick-lint");
        Path coordDir = project.resolve(".kompile/coordination");
        Files.createDirectories(srDir);
        Files.createDirectories(scriptDir);
        Files.createDirectories(userScriptDir);
        Files.createDirectories(coordDir);

        MAPPER.writerWithDefaultPrettyPrinter().writeValue(scriptDir.resolve("manifest.json").toFile(), Map.of(
                "name", "check-contracts",
                "description", "Verifies REST contracts",
                "interpreter", "bash",
                "timeoutSeconds", 60,
                "cacheResults", true
        ));
        Files.writeString(scriptDir.resolve("script.sh"), "#!/usr/bin/env bash\necho ok\n");

        MAPPER.writerWithDefaultPrettyPrinter().writeValue(userScriptDir.resolve("manifest.json").toFile(), Map.of(
                "name", "quick-lint",
                "description", "User-level linter",
                "interpreter", "python3",
                "timeoutSeconds", 30,
                "cacheResults", false
        ));
        Files.writeString(userScriptDir.resolve("script.py"), "print('lint clean')\n");

        // Durable run
        Map<String, Object> sr1 = Map.ofEntries(
                Map.entry("id", "sr-20261209100500-11111"),
                Map.entry("timestamp", "2026-12-09T01:05:00Z"),
                Map.entry("scriptName", "check-contracts"),
                Map.entry("interpreter", "bash"),
                Map.entry("scope", "project"),
                Map.entry("args", List.of("--strict")),
                Map.entry("description", "Verify API contracts"),
                Map.entry("sessionId", "sess-script-1"),
                Map.entry("source", "script-tool"),
                Map.entry("exitCode", 0),
                Map.entry("durationMs", 840L),
                Map.entry("status", "success"),
                Map.entry("cached", false),
                Map.entry("outputChars", 14),
                Map.entry("outputTruncated", false),
                Map.entry("outputPreview", "contracts: OK\n")
        );
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(srDir.resolve("sr-20261209100500-11111.json").toFile(), sr1);

        // Verification ledger entry (memoized green run)
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(coordDir.resolve("verification-ledger.json").toFile(), Map.of(
                "deadbeef12345678", Map.of(
                        "script", "check-contracts",
                        "args", List.of("--fast"),
                        "exitCode", 0,
                        "runs", 4,
                        "recordedAt", "2026-12-08T20:00:00Z",
                        "output", "fast check passed\n"
                )
        ));

        // Historical tool-call journal entry (plus a duplicate of sr1 that should be deduplicated!)
        Path tcRoot = tempDir.resolve("tc-scripts");
        Files.createDirectories(tcRoot);
        String dupLine = MAPPER.writeValueAsString(Map.of(
                "id", "inv-dup-1",
                "sessionId", "sess-script-1",
                "toolName", "script",
                "toolInput", "{\"name\":\"check-contracts\",\"args\":[\"--strict\"]}",
                "timestamp", "2026-12-09T01:05:01Z",
                "isError", false,
                "durationMs", 840,
                "projectDirectory", project.toString()
        ));
        String histLine = MAPPER.writeValueAsString(Map.of(
                "id", "inv-hist-2",
                "sessionId", "sess-script-2",
                "toolName", "script",
                "toolInput", "{\"name\":\"quick-lint\",\"args\":[\"src/\"],\"description\":\"Run linter\"}",
                "timestamp", "2026-12-08T18:00:00Z",
                "isError", true,
                "durationMs", 310,
                "projectDirectory", project.toString()
        ));
        Files.writeString(tcRoot.resolve("sess-script-1.jsonl"), dupLine + "\n");
        Files.writeString(tcRoot.resolve("sess-script-2.jsonl"), histLine + "\n");
        new ToolInvocationDetails(tcRoot).result(
                new ToolInvocationContext(
                        "inv-hist-2", "sess-script-2", ToolInvocationContext.PROVENANCE_CLIENT_DECLARED,
                        null, null, null, null, "script", "script", "agy", "mcp", System.currentTimeMillis()),
                "Lint failed: unused import",
                "Lint failed: unused import",
                null
        );

        ConversationTitleResolver titleResolver = stubTitleResolver(Map.of(
                "sess-script-1", "Contract Check Session",
                "sess-script-2", "Lint Investigation"
        ));

        ScriptRunsWebService svc = new ScriptRunsWebService(
                null, titleResolver, tcRoot, userScripts, List.of(project));

        ScriptRunListResponse all = svc.listRuns(null, null, null, null, null, null, null, null, "timestamp", "desc", 50);
        // 3 runs: sr1 (durable), vl-deadbeef1234 (ledger), tc-inv-hist-2 (journal); inv-dup-1 deduplicated!
        assertEquals(3, all.total());
        assertEquals(1, all.summary().passed());
        assertEquals(1, all.summary().cached());
        assertEquals(1, all.summary().failed());
        assertEquals(2, all.summary().registeredScriptsCount());

        // Detail for durable run includes registered script source
        ScriptRunDetailView d1 = svc.getRunDetail("sr-20261209100500-11111", project.toString());
        assertNotNull(d1);
        assertTrue(d1.output().contains("contracts: OK"));
        assertNotNull(d1.registeredScript());
        assertTrue(d1.registeredScript().sourceCode().contains("echo ok"));

        // Detail for journal run resolves ToolInvocationDetails output
        ScriptRunDetailView d2 = svc.getRunDetail("tc-inv-hist-2", project.toString());
        assertNotNull(d2);
        assertEquals("tool-invocation-details", d2.outputSource());
        assertTrue(d2.output().contains("unused import"));

        // Registry lists both project and user scripts with run stats
        List<RegisteredScriptView> registry = svc.listRegisteredScripts(null);
        assertEquals(2, registry.size());
        RegisteredScriptView contracts = registry.stream().filter(s -> "check-contracts".equals(s.name())).findFirst().orElseThrow();
        assertEquals("project", contracts.scope());
        assertEquals(2, contracts.runCount());
        assertEquals(1, contracts.passedCount());
        assertEquals(1, contracts.cachedCount());
    }

    @Test
    void conversationDiffsServiceExposesLinkedBuildsAndScriptRuns() throws Exception {
        Path project = tempDir.resolve("linked-repo");
        Path bpDir = project.resolve(".kompile/build-provenance");
        Path srDir = project.resolve(".kompile/script-runs");
        Files.createDirectories(bpDir);
        Files.createDirectories(srDir);

        MAPPER.writeValue(bpDir.resolve("bp-20261209120000-abcde.json").toFile(), Map.of(
                "id", "bp-20261209120000-abcde",
                "timestamp", "2026-12-09T03:00:00Z",
                "description", "Run unit tests",
                "sessionId", "conv-linked",
                "command", "mvn test",
                "buildTool", "mvn",
                "exitCode", 1,
                "durationMs", 2000L,
                "status", "failed"
        ));
        MAPPER.writeValue(srDir.resolve("sr-20261209120100-edcba.json").toFile(), Map.of(
                "id", "sr-20261209120100-edcba",
                "timestamp", "2026-12-09T03:01:00Z",
                "scriptName", "smoke",
                "interpreter", "bash",
                "sessionId", "conv-linked",
                "exitCode", 0,
                "durationMs", 500L,
                "status", "success",
                "cached", false
        ));

        DiffIndexService diffIndex = new DiffIndexService(tempDir.resolve("diff-idx"));
        diffIndex.init();
        diffIndex.upsertEntries(List.of(DiffIndexEntry.builder()
                .id("diff-1")
                .sessionId("conv-linked")
                .agent("claude")
                .source("kompile")
                .projectDirectory(project.toString())
                .filePath(project.resolve("App.java").toString())
                .diffType("edit")
                .linesAdded(3)
                .linesRemoved(1)
                .timestamp("2026-12-09T02:59:00Z")
                .build()));

        ConversationTitleResolver resolver = stubTitleResolver(Map.of("conv-linked", "Linked PR Session"));
        BuildProvenanceWebService buildSvc = new BuildProvenanceWebService(diffIndex, resolver, tempDir.resolve("no-tc"), List.of(project));
        ScriptRunsWebService scriptSvc = new ScriptRunsWebService(diffIndex, resolver, tempDir.resolve("no-tc"), tempDir.resolve("no-us"), List.of(project));
        CodeReviewStore reviewStore = new CodeReviewStore(tempDir.resolve("reviews"));
        DraftsWebService draftsSvc = new DraftsWebService(diffIndex, reviewStore);

        ConversationDiffsService convSvc = new ConversationDiffsService(
                diffIndex, draftsSvc, reviewStore, buildSvc, scriptSvc,
                () -> ChatSourceRegistry.of(List.of()));

        List<ConversationReviewSummary> list = convSvc.listConversations(
                project.toString(), null, null, null, null, null, null, null, null, 20);
        assertEquals(1, list.size());
        assertEquals(1, list.get(0).buildCount());
        assertEquals(1, list.get(0).failedBuildCount());
        assertEquals(1, list.get(0).scriptRunCount());
        assertEquals(0, list.get(0).failedScriptRunCount());

        ConversationReviewDetail detail = convSvc.getConversation("conv-linked");
        assertNotNull(detail);
        assertEquals(1, detail.builds().size());
        assertEquals(1, detail.scriptRuns().size());
    }

    private static ConversationTitleResolver stubTitleResolver(Map<String, String> titles) {
        long nowMs = Instant.now().toEpochMilli();
        List<ChatSessionSummary> sessions = titles.entrySet().stream()
                .map(e -> new ChatSessionSummary(e.getKey(), "stub", e.getValue(), null, 2, nowMs))
                .toList();
        ChatSourceAdapter adapter = new ChatSourceAdapter() {
            @Override public String id() { return "stub"; }
            @Override public String displayName() { return "Stub"; }
            @Override public SourceInfo discover() { return null; }
            @Override public List<ChatSessionSummary> list() { return sessions; }
            @Override public List<ChatSessionSummary> list(int limit) { return sessions; }
            @Override public List<ChatTurn> readTurns(String sessionId) { return List.of(); }
        };
        ChatSourceRegistry registry = ChatSourceRegistry.of(List.of(adapter));
        return new ConversationTitleResolver(() -> registry);
    }
}
