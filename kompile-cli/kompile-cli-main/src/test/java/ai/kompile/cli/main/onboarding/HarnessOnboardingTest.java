/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.onboarding;

import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.SubagentToolPreload;
import ai.kompile.cli.main.chat.agent.WorkerAgentsMd;
import ai.kompile.cli.main.chat.agent.WorkerVendorPrompt;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.SubagentConfig;
import ai.kompile.cli.main.chat.config.SubagentHarnessConfig;
import ai.kompile.cli.main.chat.config.SubagentRoutes;
import ai.kompile.cli.main.chat.enforcer.EnforcerConfig;
import ai.kompile.cli.main.chat.harness.HarnessConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.ConversationImportTool;
import ai.kompile.cli.main.chat.tools.HarnessManagerTool;
import ai.kompile.cli.main.chat.tools.OnboardingTool;
import ai.kompile.cli.main.chat.tools.ProcessLimitsConfig;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.sync.PeerService;
import ai.kompile.cli.main.sync.PeerTls;
import ai.kompile.cli.main.sync.SyncProtocol;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import picocli.CommandLine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock("java.lang.System.properties")
class HarnessOnboardingTest {

    private static final ObjectMapper OM = JsonUtils.standardMapper();

    @TempDir
    Path temp;

    @Test
    void inspectAndAutoConfigureDryRunAndApplyFromMinimalInstall() throws Exception {
        String prevUserHome = System.getProperty("user.home");
        String prevKompileHome = System.getProperty("kompile.home");
        try {
            Path userHome = temp.resolve("fresh-user");
            Path kompileHome = userHome.resolve(".kompile");
            Path workDir = temp.resolve("project");
            Files.createDirectories(workDir);
            System.setProperty("user.home", userHome.toString());
            System.setProperty("kompile.home", kompileHome.toString());

            HarnessOnboardingService svc = new HarnessOnboardingService(kompileHome, workDir, null);
            ObjectNode snap = svc.inspect(false);
            assertTrue(snap.path("ok").asBoolean());
            assertFalse(snap.path("homeInitialized").asBoolean());
            assertFalse(snap.path("peerIdentityInitialized").asBoolean());
            assertTrue(snap.path("harnesses").size() >= 5, "Should enumerate catalog harnesses");
            assertTrue(snap.path("recommendations").size() >= 1);

            // Dry run previews without mutating disk.
            ObjectNode dryPlan = svc.autoConfigure(OM.createObjectNode().put("dryRun", true),
                    autoContext(workDir), null);
            assertTrue(dryPlan.path("ok").asBoolean());
            assertTrue(dryPlan.path("dryRun").asBoolean());
            assertFalse(Files.exists(kompileHome.resolve("peer/identity/identity.p12")));

            // Apply without confirmed=true fails closed.
            assertThrows(IllegalArgumentException.class, () -> svc.autoConfigure(
                    OM.createObjectNode().put("dryRun", false).put("confirmed", false),
                    autoContext(workDir), null));

            // Apply with confirmed=true initializes home + peer identity cleanly.
            ObjectNode applied = svc.autoConfigure(
                    OM.createObjectNode().put("dryRun", false).put("confirmed", true),
                    autoContext(workDir), null);
            assertTrue(applied.path("ok").asBoolean(), applied.toPrettyString());
            assertTrue(Files.isDirectory(kompileHome.resolve("config")));
            assertTrue(Files.isDirectory(kompileHome.resolve("conversations")));
            assertTrue(Files.isRegularFile(kompileHome.resolve("peer/identity/identity.p12")));
            assertTrue(applied.path("state").path("homeInitialized").asBoolean());
            assertTrue(applied.path("state").path("peerIdentityInitialized").asBoolean());
        } finally {
            restoreProperty("user.home", prevUserHome);
            restoreProperty("kompile.home", prevKompileHome);
        }
    }

    @Test
    void conversationImportAllImportsAcrossAllDetectedSyntheticHarnesses() throws Exception {
        String prevUserHome = System.getProperty("user.home");
        String prevKompileHome = System.getProperty("kompile.home");
        ChatSourceRegistry prevRegistry = ChatSourceRegistry.getInstance();
        try {
            Path userHome = temp.resolve("import-user");
            Path kompileHome = userHome.resolve(".kompile");
            Path workDir = temp.resolve("import-work");
            Files.createDirectories(workDir);
            System.setProperty("user.home", userHome.toString());
            System.setProperty("kompile.home", kompileHome.toString());

            ChatSourceAdapter fakeClaude = fakeAdapter("claude-code", "Claude Code",
                    "claude-sess-1", "Check CUDA graph", "Graph cache valid");
            ChatSourceAdapter fakeCodex = fakeAdapter("codex", "Codex",
                    "codex-sess-2", "Fix Vulkan lowering", "Lowering patched");
            ChatSourceRegistry.setInstance(ChatSourceRegistry.of(List.of(fakeClaude, fakeCodex)));

            ConversationImportTool tool = new ConversationImportTool();
            ToolResult res = tool.execute(
                    OM.createObjectNode().put("action", "import-all").put("source", "all"),
                    autoContext(workDir));
            assertFalse(res.isError(), res.getOutput());
            assertEquals(2, res.getMetadata().get("imported"));
            assertEquals(2, res.getMetadata().get("sources"));
            assertTrue(Files.isRegularFile(kompileHome.resolve("conversations/claude-sess-1.txt")));
            assertTrue(Files.isRegularFile(kompileHome.resolve("conversations/codex-sess-2.txt")));
            assertTrue(Files.readString(kompileHome.resolve("conversations/claude-sess-1.txt")).contains("Check CUDA graph"));
            assertTrue(Files.readString(kompileHome.resolve("conversations/codex-sess-2.txt")).contains("Lowering patched"));
        } finally {
            ChatSourceRegistry.setInstance(prevRegistry);
            restoreProperty("user.home", prevUserHome);
            restoreProperty("kompile.home", prevKompileHome);
        }
    }

    @Test
    void onboardingAndHarnessManagerToolsConnectPeerPullStarterAndEnforceChildGuards() throws Exception {
        String prevUserHome = System.getProperty("user.home");
        String prevKompileHome = System.getProperty("kompile.home");
        try {
            Path userA = temp.resolve("agent-a-user");
            Path homeA = userA.resolve(".kompile");
            Path workA = temp.resolve("agent-a-work");
            Path homeB = temp.resolve("agent-b-home");
            Path workB = temp.resolve("agent-b-work");
            Files.createDirectories(workA);
            Files.createDirectories(workB);

            write(homeB.resolve("skills/team-skill/SKILL.md"), "# Team Skill\nShared rules.\n");
            write(homeB.resolve("memory/shared_tip.md"), "# Shared Tip\nUse federated search.\n");

            Path idB = temp.resolve("id-b");
            PeerTls.init(idB);
            String pinB = PeerTls.fingerprint(idB.resolve("identity.p12"), idB.resolve("password"));
            String tokenB = PeerTls.readSecret(idB.resolve("token"));

            System.setProperty("user.home", userA.toString());
            System.setProperty("kompile.home", homeA.toString());

            CoordinationStateManager coordB = new CoordinationStateManager(workB, "b", SyncProtocol.mapper());
            PeerService peerSvcB = new PeerService(homeB, workB, coordB);
            ObjectNode listenReq = OM.createObjectNode()
                    .put("action", "listen")
                    .put("bind", "127.0.0.1")
                    .put("port", 0)
                    .put("identity", idB.toString())
                    .put("confirmed", true);
            listenReq.putArray("components").add("skills").add("memories");
            listenReq.putArray("searchComponents").add("transcripts");
            ObjectNode listening = peerSvcB.execute(listenReq);
            assertTrue(listening.path("ok").asBoolean(), listening.toPrettyString());
            int portB = listening.path("port").asInt();
            try {
                ToolContext ctx = autoContext(workA);
                OnboardingTool onboardTool = new OnboardingTool(
                        new CoordinationStateManager(workA, "a", SyncProtocol.mapper()));
                HarnessManagerTool harnessTool = new HarnessManagerTool(
                        new CoordinationStateManager(workA, "a", SyncProtocol.mapper()));

                // 1. HarnessManagerTool: detect succeeds; install without confirmed=true fails closed.
                ToolResult detected = harnessTool.execute(OM.createObjectNode().put("action", "detect"), ctx);
                assertFalse(detected.isError(), detected.getOutput());
                assertTrue(detected.getOutput().contains("\"claude\""));

                ToolResult unconfirmedInstall = harnessTool.execute(
                        OM.createObjectNode().put("action", "install").put("harness", "claude"), ctx);
                assertTrue(unconfirmedInstall.isError());

                // 2. OnboardingTool: connect_peer pairs, verifies capabilities, and pulls starter state.
                ObjectNode connectReq = OM.createObjectNode()
                        .put("action", "connect_peer")
                        .put("peerName", "main-box")
                        .put("address", "tls://127.0.0.1:" + portB)
                        .put("fingerprint", pinB)
                        .put("tokenFile", idB.resolve("token").toString())
                        .put("syncStarterState", true)
                        .put("confirmed", true);
                ToolResult connected = onboardTool.execute(connectReq, ctx);
                assertFalse(connected.isError(), connected.getOutput());
                assertTrue(connected.getOutput().contains("\"paired\" : \"added\""), connected.getOutput());
                assertTrue(Files.isRegularFile(homeA.resolve("skills/team-skill/SKILL.md")));
                assertTrue(Files.isRegularFile(homeA.resolve("memory/shared_tip.md")));

                // 3. Re-inspecting with probePeers=true reports the peer as reachable + searchableComponents.
                ToolResult inspectRes = onboardTool.execute(
                        OM.createObjectNode().put("action", "inspect").put("probePeers", true), ctx);
                assertFalse(inspectRes.isError(), inspectRes.getOutput());
                assertTrue(inspectRes.getOutput().contains("\"reachable\" : true"), inspectRes.getOutput());
                assertTrue(inspectRes.getOutput().contains("\"transcripts\""), inspectRes.getOutput());

                // 4. OnboardCommand --status --json CLI entry point exits 0 cleanly.
                int exit = new CommandLine(new OnboardCommand()).execute(
                        "--status", "--json", "--home", homeA.toString());
                assertEquals(0, exit);

                // 5. Supervised child can inspect/detect, but cannot install or mutate onboarding state.
                ctx.markSupervisedChild();
                assertFalse(onboardTool.execute(OM.createObjectNode().put("action", "inspect"), ctx).isError());
                assertFalse(harnessTool.execute(OM.createObjectNode().put("action", "detect"), ctx).isError());
                assertTrue(harnessTool.execute(OM.createObjectNode()
                        .put("action", "install").put("harness", "claude").put("confirmed", true), ctx).isError());
                assertTrue(onboardTool.execute(OM.createObjectNode()
                        .put("action", "auto_configure").put("dryRun", false).put("confirmed", true), ctx).isError());
            } finally {
                peerSvcB.execute(OM.createObjectNode().put("action", "stop").put("confirmed", true));
            }
        } finally {
            restoreProperty("user.home", prevUserHome);
            restoreProperty("kompile.home", prevKompileHome);
        }
    }

    @Test
    void configureSubagentsHarnessAutoCompactProcessLimitsAndEnforcerRoundTrip() throws Exception {
        String prevUserHome = System.getProperty("user.home");
        String prevKompileHome = System.getProperty("kompile.home");
        try {
            Path userHome = temp.resolve("cfg-user");
            Path kompileHome = userHome.resolve(".kompile");
            Path workDir = temp.resolve("cfg-project");
            Files.createDirectories(workDir);
            System.setProperty("user.home", userHome.toString());
            System.setProperty("kompile.home", kompileHome.toString());

            OnboardingTool tool = new OnboardingTool(null);
            ToolContext ctx = autoContext(workDir);

            // 1. Subagents dry-run previews changes without writing subagent-config.json.
            ObjectNode subSettings = OM.createObjectNode()
                    .put("maxConcurrent", 6)
                    .put("maxConcurrentPerSession", 2)
                    .put("defaultWallClockMinutes", 20)
                    .put("defaultCostBudgetUsd", 2.5)
                    .put("workerAutoResume", true)
                    .put("workerResumeGraceSeconds", 45);
            subSettings.putObject("defaultRoute")
                    .put("provider", "anthropic")
                    .put("authenticationMethod", "native");
            subSettings.putObject("roleRoutes").putObject("reviewer")
                    .put("provider", "opencode")
                    .put("authenticationMethod", "native");
            subSettings.putArray("preloadTools").add("read").add("grep");
            subSettings.putObject("agentsMd").put("claude", "skip");
            subSettings.putObject("vendorPrompt").put("claude", "replace");

            ToolResult dryRes = tool.execute(OM.createObjectNode()
                    .put("action", "configure")
                    .put("section", "subagents")
                    .put("dryRun", true)
                    .set("settings", subSettings), ctx);
            assertFalse(dryRes.isError(), dryRes.getOutput());
            Path subCfgPath = kompileHome.resolve("config").resolve("subagent-config.json");
            assertFalse(Files.exists(subCfgPath), "dryRun must not write subagent-config.json");

            // 2. Apply without confirmed=true must fail.
            ToolResult unconfirmed = tool.execute(OM.createObjectNode()
                    .put("action", "configure")
                    .put("section", "subagents")
                    .put("dryRun", false)
                    .set("settings", subSettings), ctx);
            assertTrue(unconfirmed.isError(), "apply without confirmed=true must fail");

            // 3. Apply with confirmed=true persists all 6 subagent config facets cleanly.
            ToolResult applySub = tool.execute(OM.createObjectNode()
                    .put("action", "configure")
                    .put("section", "subagents")
                    .put("dryRun", false)
                    .put("confirmed", true)
                    .set("settings", subSettings), ctx);
            assertFalse(applySub.isError(), applySub.getOutput());
            assertTrue(Files.isRegularFile(subCfgPath));

            SubagentConfig policy = SubagentConfig.load(subCfgPath);
            assertEquals(6, policy.maxConcurrent());
            assertEquals(2, policy.maxConcurrentPerSession());
            SubagentHarnessConfig shc = SubagentHarnessConfig.load(subCfgPath);
            assertEquals(20L, shc.defaultWallClockMinutes());
            assertEquals(2.5, shc.defaultCostBudgetUsd(), 0.001);
            assertTrue(shc.workerAutoResume());
            assertEquals(45, shc.workerResumeGraceSeconds());
            SubagentRoutes routes = SubagentRoutes.load(subCfgPath);
            assertNotNull(routes.defaultRoute());
            assertEquals("anthropic", routes.defaultRoute().provider());
            assertEquals("native", routes.defaultRoute().authenticationMethod());
            assertEquals("opencode", routes.roleRoutes().get("reviewer").provider());
            assertEquals(List.of("read", "grep"), SubagentToolPreload.configuredDefault(subCfgPath));
            assertEquals("skip", WorkerAgentsMd.configuredMode(subCfgPath, WorkerAgentsMd.CLAUDE_CODE));
            assertEquals("replace", WorkerVendorPrompt.configuredMode(subCfgPath, WorkerAgentsMd.CLAUDE_CODE));

            // 4. Configure harness (judge + multi-agent edit locks).
            ObjectNode harnessSettings = OM.createObjectNode()
                    .put("judgeGlobalEnabled", true)
                    .put("editCoordinationMode", "enforce")
                    .put("editLockLeaseSeconds", 300)
                    .put("autoSwapEnabled", true);
            ToolResult applyHarness = tool.execute(OM.createObjectNode()
                    .put("action", "configure")
                    .put("section", "harness")
                    .put("dryRun", false)
                    .put("confirmed", true)
                    .set("settings", harnessSettings), ctx);
            assertFalse(applyHarness.isError(), applyHarness.getOutput());
            HarnessConfig hc = HarnessConfig.load(OM);
            assertTrue(hc.isJudgeGlobalEnabled());
            assertEquals("enforce", hc.getEditCoordinationMode());
            assertEquals(300, hc.getEditLockLeaseSeconds());

            // 5. Configure auto-compact.
            ObjectNode acSettings = OM.createObjectNode()
                    .put("enabled", true)
                    .put("threshold", "75%")
                    .put("reserveTokens", "16000");
            ToolResult applyAc = tool.execute(OM.createObjectNode()
                    .put("action", "configure")
                    .put("section", "auto_compact")
                    .put("dryRun", false)
                    .put("confirmed", true)
                    .set("settings", acSettings), ctx);
            assertFalse(applyAc.isError(), applyAc.getOutput());
            ChatConfig cc = ChatConfig.loadGlobal();
            assertNotNull(cc);
            assertTrue(cc.isAutoCompactEnabled());
            assertEquals(0.75, cc.getAutoCompactThreshold(), 0.001);
            assertEquals(16000, cc.getCompactionReserveTokens());

            // 6. Configure process limits.
            ObjectNode plSettings = OM.createObjectNode()
                    .put("enabled", true)
                    .put("maxRuntimeMinutes", 25)
                    .put("testTimeoutMinutes", 12)
                    .put("idleTimeoutMinutes", 5);
            ToolResult applyPl = tool.execute(OM.createObjectNode()
                    .put("action", "configure")
                    .put("section", "process_limits")
                    .put("dryRun", false)
                    .put("confirmed", true)
                    .set("settings", plSettings), ctx);
            assertFalse(applyPl.isError(), applyPl.getOutput());
            ProcessLimitsConfig.Limits pl = ProcessLimitsConfig.loadForHome(kompileHome);
            assertTrue(pl.enabled());
            assertEquals(25, pl.maxRuntimeMinutes());
            assertEquals(12, pl.testTimeoutMinutes());
            assertEquals(5, pl.idleTimeoutMinutes());

            // 7. Configure project enforcer.
            ObjectNode enfSettings = OM.createObjectNode()
                    .put("agent", "claude")
                    .put("maxCorrections", 4)
                    .put("autoRollbackOnViolation", false);
            ToolResult applyEnf = tool.execute(OM.createObjectNode()
                    .put("action", "configure")
                    .put("section", "enforcer")
                    .put("dryRun", false)
                    .put("confirmed", true)
                    .set("settings", enfSettings), ctx);
            assertFalse(applyEnf.isError(), applyEnf.getOutput());
            EnforcerConfig ec = EnforcerConfig.load(workDir);
            assertEquals("claude", ec.getAgent());
            assertEquals(4, ec.getMaxCorrections());
            assertFalse(ec.isAutoRollbackOnViolation());
        } finally {
            restoreProperty("user.home", prevUserHome);
            restoreProperty("kompile.home", prevKompileHome);
        }
    }

    @Test
    void explainCommandAndToolCoverAllSectionsWithoutLeakingSecrets() throws Exception {
        String prevUserHome = System.getProperty("user.home");
        String prevKompileHome = System.getProperty("kompile.home");
        try {
            Path userHome = temp.resolve("explain-user");
            Path kompileHome = userHome.resolve(".kompile");
            Path workDir = temp.resolve("explain-project");
            Files.createDirectories(workDir);
            System.setProperty("user.home", userHome.toString());
            System.setProperty("kompile.home", kompileHome.toString());

            // Seed a fake credential secret to prove explain never prints secret material.
            String fakeSecret = "sk-ant-DO-NOT-LEAK-9876543210";
            write(kompileHome.resolve("auth.json"), """
                    {
                      "credentials": {
                        "anthropic:default": {
                          "providerId": "anthropic",
                          "credentialName": "default",
                          "type": "api_key",
                          "apiKey": "%s",
                          "active": true
                        }
                      }
                    }
                    """.formatted(fakeSecret));

            OnboardingTool tool = new OnboardingTool(null);
            ToolContext ctx = autoContext(workDir);

            // 1. One-shot auto_configure with configureSubagents=true sets recommended subagent defaults.
            ToolResult autoRes = tool.execute(OM.createObjectNode()
                    .put("action", "auto_configure")
                    .put("dryRun", false)
                    .put("confirmed", true)
                    .put("initPeerIdentity", false)
                    .put("configureSubagents", true), ctx);
            assertFalse(autoRes.isError(), autoRes.getOutput());
            SubagentConfig autoSub = SubagentConfig.load(kompileHome.resolve("config").resolve("subagent-config.json"));
            assertEquals(4, autoSub.maxConcurrent());
            assertEquals(3, autoSub.maxConcurrentPerSession());

            // 2. Full explain returns every section and never contains secret values.
            ToolResult explainAll = tool.execute(OM.createObjectNode().put("action", "explain"), ctx);
            assertFalse(explainAll.isError(), explainAll.getOutput());
            assertFalse(explainAll.getOutput().contains(fakeSecret), "explain must never leak secrets");
            JsonNode report = OM.readTree(explainAll.getOutput());
            for (String key : List.of("install", "harnesses", "auth", "subagents", "chat",
                    "harness", "processes", "enforcer", "mcp", "lsp", "federation",
                    "recommendations", "quickCommands")) {
                assertTrue(report.has(key), "Missing explain section: " + key);
            }
            String formatted = KompileExplainService.formatText((ObjectNode) report);
            assertTrue(formatted.contains("Kompile Environment & Configuration Overview"));
            assertTrue(formatted.contains("Subagents"));
            assertFalse(formatted.contains(fakeSecret));

            // 3. Single-section explain + root CLI ExplainCommand exit 0 cleanly.
            ToolResult explainSub = tool.execute(OM.createObjectNode()
                    .put("action", "explain").put("section", "subagents"), ctx);
            assertFalse(explainSub.isError(), explainSub.getOutput());
            JsonNode subOnly = OM.readTree(explainSub.getOutput());
            assertTrue(subOnly.has("subagents"));
            assertFalse(subOnly.has("federation"));

            assertEquals(0, new CommandLine(new ExplainCommand()).execute("--json", "--home", kompileHome.toString()));
            assertEquals(0, new CommandLine(new ExplainCommand()).execute("subagents", "--home", kompileHome.toString()));

            // 4. Supervised child can explain and dry-run configure, but cannot apply mutations.
            ctx.markSupervisedChild();
            assertFalse(tool.execute(OM.createObjectNode().put("action", "explain"), ctx).isError());
            assertFalse(tool.execute(OM.createObjectNode()
                    .put("action", "configure")
                    .put("section", "subagents")
                    .put("dryRun", true)
                    .set("settings", OM.createObjectNode().put("maxConcurrent", 2)), ctx).isError());
            assertTrue(tool.execute(OM.createObjectNode()
                    .put("action", "configure")
                    .put("section", "subagents")
                    .put("dryRun", false)
                    .put("confirmed", true)
                    .set("settings", OM.createObjectNode().put("maxConcurrent", 2)), ctx).isError());
        } finally {
            restoreProperty("user.home", prevUserHome);
            restoreProperty("kompile.home", prevKompileHome);
        }
    }

    private static ChatSourceAdapter fakeAdapter(String id, String displayName,
                                                 String sessionId, String userText, String assistantText) {
        return new ChatSourceAdapter() {
            @Override public String id() { return id; }
            @Override public String displayName() { return displayName; }
            @Override public SourceInfo discover() { return SourceInfo.available(id, displayName, "/synthetic/" + id, 1); }
            @Override public List<ChatSessionSummary> list() {
                return List.of(new ChatSessionSummary(
                        sessionId, id, displayName + " chat", id, 2, System.currentTimeMillis(), "/work"));
            }
            @Override public List<ChatTurn> readTurns(String sid) {
                if (!sessionId.equals(sid)) return List.of();
                return List.of(
                        new ChatTurn("user", userText, Instant.now()),
                        new ChatTurn("assistant", assistantText, Instant.now()));
            }
        };
    }

    private static ToolContext autoContext(Path workDir) {
        PermissionService perms = new PermissionService();
        perms.setAutoApproveAll(true);
        return new ToolContext("onboard-test", null, perms, workDir, null);
    }

    private static void write(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }
}
