/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.mcp.stdio;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.harness.HarnessConfig;
import ai.kompile.cli.main.chat.harness.ModelPerformanceStore;
import ai.kompile.cli.main.chat.harness.ModelRouter;
import ai.kompile.cli.main.chat.harness.eval.EvalCategory;
import ai.kompile.cli.main.chat.harness.eval.EvalTrackerStore;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.TaskTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.chat.tools.grounding.CrawlDocumentsTool;
import ai.kompile.cli.main.chat.tools.grounding.CrawlSourceTool;
import ai.kompile.cli.main.project.NativeChatModels;
import ai.kompile.cli.main.sync.PeerResourceSnapshot;
import ai.kompile.cli.main.sync.PeerTaskRouteResolver;
import ai.kompile.cli.main.sync.PeerTaskScheduler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end wiring tests proving {@link PeerTaskScheduler} and {@link PeerTaskRouteResolver}
 * drive automatic peer+model selection across every MCP dispatch surface:
 * {@code resolve_model}, {@code task}, {@code multi_task}, {@code quorum_task}, in-chat
 * {@code TaskTool}, {@code crawl_source}, {@code crawl_documents}, {@code NativeChatModels},
 * and {@code ModelRouter}.
 */
class PeerTaskDispatchWiringTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @TempDir
    Path temp;

    private List<PeerResourceSnapshot.Snapshot> peers;
    private List<EvalTrackerStore.TrackedEvalRecord> evalRecords;

    @BeforeEach
    void installDeterministicCluster() {
        PeerResourceSnapshot.Snapshot gpuBox = new PeerResourceSnapshot.Snapshot(
                "gpu-box", "gpu-host", "h-gpu", "Linux", "arm64", "linux-arm64", "cuda-12.9",
                true, true, true, false, 20, 0.12, 0.4, 128_000, 104_000,
                List.of(new PeerResourceSnapshot.GpuInfo(0, "GB10", 65_536, 16_000, 49_536, 10)),
                65_536, 49_536, 0, 0,
                List.of("qwen3-coder-32b", "qwen-reason-32b"),
                List.of("qwen3-coder-32b", "qwen-reason-32b"),
                0.91, "idle", "2026-12-26T00:00:00Z", null);

        PeerResourceSnapshot.Snapshot ragBox = new PeerResourceSnapshot.Snapshot(
                "rag-box", "rag-host", "h-rag", "Linux", "amd64", "linux-x86_64", "cuda-12.9",
                true, true, true, false, 16, 0.18, 0.8, 64_000, 48_000,
                List.of(new PeerResourceSnapshot.GpuInfo(0, "RTX 4090", 24_576, 8_000, 16_576, 15)),
                24_576, 16_576, 0, 0,
                List.of("qwen-table-14b", "deepseek-coder-33b"),
                List.of("qwen-table-14b", "deepseek-coder-33b"),
                0.84, "idle", "2026-12-26T00:00:00Z", null);

        PeerResourceSnapshot.Snapshot localNode = new PeerResourceSnapshot.Snapshot(
                "local", "local-host", "h-local", "Linux", "amd64", "linux-x86_64", "cpu",
                true, true, true, true, 8, 0.25, 1.0, 32_000, 20_000,
                List.of(), 0, 0, 0, 0,
                List.of(), List.of(),
                0.70, "available", "2026-12-26T00:00:00Z", null);

        peers = List.of(gpuBox, ragBox, localNode);
        evalRecords = List.of(
                rec("gpu-box", "coding", "qwen3-coder-32b", "kompile-serving", true, 0.94, 90.0),
                rec("rag-box", "coding", "deepseek-coder-33b", "kompile-serving", true, 0.85, 65.0),
                rec("gpu-box", "reasoning", "qwen-reason-32b", "kompile-serving", true, 0.92, 75.0),
                rec("rag-box", "structured-data", "qwen-table-14b", "kompile-serving", true, 0.93, 110.0),
                rec("local", "coding", "claude-sonnet-4-6", "anthropic", false, 0.89, 80.0)
        );

        PeerTaskRouteResolver.setDelegateOverride((wd, req) ->
                PeerTaskScheduler.scheduleWithEvidence(req, evalRecords, peers, List.of()));
    }

    @AfterEach
    void clearOverride() {
        PeerTaskRouteResolver.setDelegateOverride(null);
    }

    @Test
    void resolveModelScheduleReturnsReadyToCopyTaskAndCrawlArguments() throws Exception {
        ResolveModelTool tool = new ResolveModelTool(MAPPER, temp);
        ToolResult res = tool.execute(Map.of(
                "action", "schedule",
                "task_type", "coding",
                "local_only", true));
        assertFalse(res.isError(), res.getOutput());
        JsonNode json = MAPPER.readTree(res.getOutput());
        assertTrue(json.path("hasRecommendation").asBoolean());
        assertEquals("gpu-box", json.path("recommended").path("peer").asText());
        assertEquals("kompile", json.path("taskArguments").path("agent").asText());
        assertEquals("kompile-peer", json.path("taskArguments").path("provider").asText());
        assertEquals("gpu-box/qwen3-coder-32b", json.path("taskArguments").path("model").asText());
        assertEquals("chat:kompile-peer", json.path("crawlArguments").path("provider").asText());
        assertEquals("gpu-box/qwen3-coder-32b", json.path("crawlArguments").path("model").asText());
    }

    @Test
    void stdioTaskToolAutoSchedulesBestPeerModelForTaskTypeAndRespectsExplicitPins() {
        List<AgentConfig> launched = new CopyOnWriteArrayList<>();
        DirectSubagentRunnerStdio runner = capturingRunner(temp, launched);
        StdioTaskTool tool = new StdioTaskTool(new AgentRegistry(), runner, MAPPER, null, temp);

        // 1. task_type="coding" without explicit model/provider auto-routes to kompile + gpu-box/qwen3-coder-32b
        ToolResult res = tool.execute(Map.of(
                "description", "Fix parser bug",
                "prompt", "Fix the tokenizer edge case",
                "task_type", "coding"));
        assertFalse(res.isError(), res.getOutput());
        assertEquals(1, launched.size());
        assertEquals("kompile", launched.get(0).getName());
        assertEquals("kompile-peer", launched.get(0).getProviderOverride());
        assertEquals("gpu-box/qwen3-coder-32b", launched.get(0).getModelOverride());
        assertEquals("gpu-box", res.getMetadata().get("scheduledPeer"));
        assertEquals("coding", res.getMetadata().get("scheduledCategory"));

        // 2. Explicit provider + model pin is NEVER overridden
        launched.clear();
        ToolResult pinned = tool.execute(Map.of(
                "description", "Pinned call",
                "prompt", "Do pinned work",
                "agent", "kompile",
                "provider", "openai",
                "model", "gpt-5",
                "task_type", "coding"));
        assertFalse(pinned.isError(), pinned.getOutput());
        assertEquals("openai", launched.get(0).getProviderOverride());
        assertEquals("gpt-5", launched.get(0).getModelOverride());
        assertNull(pinned.getMetadata().get("scheduledPeer"));
    }

    @Test
    void stdioMultiTaskToolRoutesEachSubtaskByItsOwnTaskType() {
        List<AgentConfig> launched = new CopyOnWriteArrayList<>();
        DirectSubagentRunnerStdio runner = capturingRunner(temp, launched);
        StdioMultiTaskTool tool = new StdioMultiTaskTool(new AgentRegistry(), runner, MAPPER, temp, null);

        ToolResult res = tool.execute(Map.of(
                "description", "Parallel specialized tasks",
                "subtasks", List.of(
                        Map.of("name", "code-fix", "prompt", "Refactor method", "task_type", "coding"),
                        Map.of("name", "table-extract", "prompt", "Extract 10-K tables", "task_type", "structured-data")
                )));
        assertFalse(res.isError(), res.getOutput());
        assertEquals(2, launched.size());
        List<String> routedModels = launched.stream().map(AgentConfig::getModelOverride).sorted().toList();
        assertEquals(List.of("gpu-box/qwen3-coder-32b", "rag-box/qwen-table-14b"), routedModels);
        assertTrue(launched.stream().allMatch(a -> "kompile-peer".equals(a.getProviderOverride())));
    }

    @Test
    void stdioQuorumTaskToolDistributesKompileVotersAcrossTopPeerCandidates() {
        List<AgentConfig> launched = new CopyOnWriteArrayList<>();
        DirectSubagentRunnerStdio runner = capturingRunner(temp, launched);
        StdioQuorumTaskTool tool = new StdioQuorumTaskTool(new AgentRegistry(), runner, MAPPER, temp);

        ToolResult res = tool.execute(Map.of(
                "description", "Review patch consensus",
                "prompt", "Review this diff for race conditions",
                "agents", List.of("kompile", "kompile"),
                "task_type", "coding",
                "local_only", true));
        assertFalse(res.isError(), res.getOutput());
        assertEquals(2, launched.size());
        List<String> voterModels = launched.stream().map(AgentConfig::getModelOverride).sorted().toList();
        assertEquals(List.of("gpu-box/qwen3-coder-32b", "rag-box/deepseek-coder-33b"), voterModels);
    }

    @Test
    void inChatTaskToolAutoSchedulesReasoningModelAcrossPeers() throws Exception {
        AgentRegistry registry = new AgentRegistry();
        List<AgentConfig> launched = new CopyOnWriteArrayList<>();
        TaskTool tool = new TaskTool(registry, (agent, prompt, ctx) -> {
            launched.add(agent);
            return "reasoning-ok";
        });
        ToolContext ctx = allowAllContext(temp);

        ObjectNode params = MAPPER.createObjectNode()
                .put("description", "Design architecture")
                .put("prompt", "Verify state machine invariants")
                .put("agent_type", "general")
                .put("task_type", "reasoning")
                .put("background", false);
        ToolResult res = tool.execute(params, ctx);
        assertFalse(res.isError(), res.getOutput());
        assertEquals(1, launched.size());
        assertEquals("kompile-peer", launched.get(0).getProviderOverride());
        assertEquals("gpu-box/qwen-reason-32b", launched.get(0).getModelOverride());
        assertEquals("reasoning", res.getMetadata().get("scheduledCategory"));
    }

    @Test
    void crawlSourceAndCrawlDocumentsToolsInjectPeerScheduledModelIntoExtractionRequest() throws Exception {
        ToolContext ctx = allowAllContext(temp);

        // 1. crawl_source with taskType="structured-data" on inline text (dryRun) routes to chat:kompile-peer + rag-box/qwen-table-14b
        CrawlSourceTool sourceTool = new CrawlSourceTool((String) null, MAPPER);
        ObjectNode srcParams = MAPPER.createObjectNode()
                .put("text", "Q4 revenue was $42M with 18% operating margin.")
                .put("title", "q4-filing.pdf")
                .put("dryRun", true)
                .put("taskType", "structured-data");
        ToolResult srcRes = sourceTool.execute(srcParams, ctx);
        assertFalse(srcRes.isError(), srcRes.getOutput());
        JsonNode effectiveSrc = MAPPER.valueToTree(srcRes.getMetadata().get("effectiveRequest"));
        assertEquals("chat:kompile-peer", effectiveSrc.path("graphExtraction").path("llmProvider").asText());
        assertEquals("rag-box/qwen-table-14b", effectiveSrc.path("graphExtraction").path("modelName").asText());

        // 2. crawl_documents with taskType="coding" (dryRun) injects chat:kompile-peer + gpu-box/qwen3-coder-32b
        java.nio.file.Path sampleJava = temp.resolve("Sample.java");
        java.nio.file.Files.writeString(sampleJava, "public class Sample { int x() { return 1; } }\n");
        CrawlDocumentsTool docsTool = new CrawlDocumentsTool((String) null, MAPPER);
        ObjectNode docParams = MAPPER.createObjectNode()
                .put("dryRun", true)
                .put("taskType", "coding");
        docParams.putArray("documents").addObject().put("path", sampleJava.toString());
        ToolResult docsRes = docsTool.execute(docParams, ctx);
        assertFalse(docsRes.isError(), docsRes.getOutput());
        JsonNode docsMeta = MAPPER.valueToTree(docsRes.getMetadata());
        JsonNode graphRes = docsMeta.path("preview").path("graphExtractionResolution");
        assertTrue(graphRes.isArray() && !graphRes.isEmpty(), "Expected preview.graphExtractionResolution in " + docsMeta);
        assertEquals("RESOLVED", graphRes.get(0).path("status").asText());
        assertEquals("KOMPILE_PEER", graphRes.get(0).path("protocol").asText());
        assertEquals("kompile-peer", graphRes.get(0).path("provider").asText());
        assertEquals("gpu-box/qwen3-coder-32b", graphRes.get(0).path("model").asText());
    }

    @Test
    void nativeChatModelsResolvesKompilePeerAndModelRouterConsultsPeerScheduler() throws Exception {
        // NativeChatModels resolves kompile-peer as a first-class in-host route for crawls
        assertTrue(NativeChatModels.isDirectRemoteProvider("kompile-peer"));
        NativeChatModels.Selection sel = NativeChatModels.resolve(temp, "kompile-peer", "gpu-box/qwen3-coder-32b");
        assertEquals("kompile-peer", sel.provider());
        assertEquals("gpu-box/qwen3-coder-32b", sel.model());
        assertEquals("KOMPILE_PEER", sel.protocol());

        // ModelRouter consults PeerTaskRouteResolver on quality degradation swap
        HarnessConfig hc = new HarnessConfig();
        hc.setAutoSwapEnabled(true);
        hc.setRollingWindowSize(2);
        hc.setSwapThresholdScore(3.0f);
        hc.setSwapCandidateModels(List.of());
        ModelPerformanceStore emptyStore = new ModelPerformanceStore();
        emptyStore.loadFromFile(temp.resolve("nonexistent-perf.json"));
        ChatConfig chatConfig = new ChatConfig("anthropic", null, "claude-haiku-3", null);
        ModelRouter router = new ModelRouter(hc, emptyStore, chatConfig);

        assertNull(router.onTurnComplete("code-reviewer", "claude-haiku-3", 2.0f, 500, false));
        String swapped = router.onTurnComplete("code-reviewer", "claude-haiku-3", 2.0f, 500, false);
        assertEquals("claude-sonnet-4-6", swapped);
    }

    private static ToolContext allowAllContext(Path workDir) {
        PermissionService perms = new PermissionService();
        perms.allowAll();
        return new ToolContext("test-session", null, perms, workDir, null);
    }

    private static DirectSubagentRunnerStdio capturingRunner(Path workDir, List<AgentConfig> captured) {
        return new DirectSubagentRunnerStdio(workDir) {
            @Override
            public DirectSubagentRunnerStdio forkForSubagent() {
                return this;
            }

            @Override
            public String runSubagent(AgentConfig agent, String prompt) {
                captured.add(agent);
                return "ok:" + agent.getName() + ":" + agent.getProviderOverride() + ":" + agent.getModelOverride();
            }
        };
    }

    private static EvalTrackerStore.TrackedEvalRecord rec(
            String peer, String cat, String model, String provider, boolean local, double score, double tokS) {
        EvalTrackerStore.TrackedEvalRecord r = new EvalTrackerStore.TrackedEvalRecord();
        r.recordId = peer + ":" + cat + ":" + model;
        r.source = "manual";
        r.peer = peer;
        r.category = EvalCategory.resolve(cat).id();
        r.model = model;
        r.provider = provider;
        r.localModel = local;
        r.score = score;
        r.tokensPerSec = tokS;
        r.passedCases = (int) Math.round(score * 100);
        r.totalCases = 100;
        r.recordedAt = "2026-12-26T00:00:00Z";
        return r;
    }
}
