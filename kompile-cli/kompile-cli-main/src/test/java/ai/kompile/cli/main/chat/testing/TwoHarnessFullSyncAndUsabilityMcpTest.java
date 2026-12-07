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
package ai.kompile.cli.main.chat.testing;

import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.ChatMemory;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.CustomAgentLoader;
import ai.kompile.cli.main.chat.config.SystemPromptManager;
import ai.kompile.cli.main.chat.format.ConversationReader;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TwoHarnessPeerMcpTestHarness.HarnessNode;
import ai.kompile.cli.main.chat.testing.TwoHarnessPeerMcpTestHarness.PeerLink;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.extensions.process.ProcessExtensionStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static ai.kompile.cli.main.chat.testing.TwoHarnessPeerMcpTestHarness.json;
import static ai.kompile.cli.main.chat.testing.TwoHarnessPeerMcpTestHarness.requireSuccess;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Full post-sync usability verification across ALL sync mechanisms ({@code peer action=sync},
 * {@code sources pull/push}, and {@code blob_store action=sync/restore}) and ALL harness
 * components (chats, memories, skills, provider-skills, roles, prompts, agents, config,
 * extensions, cli-settings, judge-records).
 *
 * <p>Zero LLM/model invocations: uses MCP tools directly and then verifies every synced item
 * is genuinely usable by its real local CLI chat consumer ({@link ChatMemory}, {@link ChatHistory},
 * {@link ConversationReader}, {@link SystemPromptManager}, {@link CustomAgentLoader},
 * {@link ProcessExtensionStore}, {@code skill_manager}, {@code role_manager}, {@code memory},
 * {@code transcript_search}, {@code project_config}).</p>
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class TwoHarnessFullSyncAndUsabilityMcpTest {

    private static final ObjectMapper OM = TwoHarnessPeerMcpTestHarness.mapper();

    private static final List<String> FULL_SYNC_COMPONENTS = List.of(
            "memories", "transcripts", "skills", "provider-skills", "roles",
            "prompts", "agents", "config", "extensions", "cli-settings", "judge-records");

    @TempDir
    Path tempDir;

    @Test
    void bidirectionalMemoryPeerSyncReconcilesIndexIsIdempotentAndUsableByChatMemory() throws Exception {
        try (TwoHarnessPeerMcpTestHarness harness = new TwoHarnessPeerMcpTestHarness(tempDir)) {
            HarnessNode alpha = harness.createNode("alpha");
            HarnessNode beta = harness.createNode("beta");
            harness.connect(alpha, beta, "beta", List.of("memories"), true);

            // Both harnesses independently save typed memories (creating separate MEMORY.md indexes,
            // .memory-index.db SQLite files, and .memory-changelog.jsonl logs).
            requireSuccess(alpha.call("memory", json()
                    .put("action", "save")
                    .put("scope", "global")
                    .put("memoryType", "project")
                    .put("name", "alpha-sync-rule")
                    .put("description", "Alpha rule for solstice-mesh-101")
                    .put("content", "Alpha verified solstice-mesh-101 checkpointing.")),
                    "alpha save typed memory");
            // Trigger local SQLite FTS index creation on both sides before syncing.
            requireSuccess(alpha.call("memory", json()
                    .put("action", "recall").put("scope", "global").put("query", "solstice-mesh-101")
                    .put("include_sources", false)), "alpha warm index");

            requireSuccess(beta.call("memory", json()
                    .put("action", "save")
                    .put("scope", "global")
                    .put("memoryType", "feedback")
                    .put("name", "beta-sync-rule")
                    .put("description", "Beta standing rule for solstice-mesh-101")
                    .put("content", "Beta requires solstice-mesh-101 validation on every release.")),
                    "beta save typed memory");
            requireSuccess(beta.call("memory", json()
                    .put("action", "recall").put("scope", "global").put("query", "solstice-mesh-101")
                    .put("include_sources", false)), "beta warm index");

            // 1. Bidirectional peer sync succeeds with ZERO MEMORY.md conflict and ZERO SQLite/changelog leakage.
            ObjectNode syncReq = json()
                    .put("action", "sync")
                    .put("peer", "beta")
                    .put("direction", "both")
                    .put("dryRun", false)
                    .put("confirmed", true);
            syncReq.putArray("components").add("memories");

            ToolResult firstSync = alpha.call("peer", syncReq);
            requireSuccess(firstSync, "alpha bidirectional peer sync memories");
            JsonNode firstJson = OM.readTree(firstSync.getOutput());
            assertFalse(firstJson.path("hasConflicts").asBoolean(true), firstSync.getOutput());
            for (JsonNode item : firstJson.path("plan")) {
                String path = item.path("path").asText("");
                assertFalse(path.contains(".memory-index.db"), "SQLite index must never sync: " + path);
                assertFalse(path.contains(".memory-changelog"), "Changelog dotfile must never sync: " + path);
            }

            // 2. Real local consumer usability on BOTH Alpha and Beta (include_sources=false, strictly local!).
            for (HarnessNode node : List.of(alpha, beta)) {
                ToolResult localRecall = node.call("memory", json()
                        .put("action", "recall")
                        .put("scope", "global")
                        .put("query", "solstice-mesh-101")
                        .put("include_sources", false));
                requireSuccess(localRecall, node.name() + " local recall after peer sync");
                assertTrue(localRecall.getOutput().contains("alpha-sync-rule")
                                || localRecall.getOutput().contains("alpha_sync_rule"),
                        node.name() + " missing alpha memory locally: " + localRecall.getOutput());
                assertTrue(localRecall.getOutput().contains("beta-sync-rule")
                                || localRecall.getOutput().contains("beta_sync_rule"),
                        node.name() + " missing beta memory locally: " + localRecall.getOutput());

                ToolResult localTypes = node.call("memory", json()
                        .put("action", "types")
                        .put("scope", "global"));
                requireSuccess(localTypes, node.name() + " memory types");
                assertTrue(localTypes.getOutput().contains("alpha-sync-rule"), localTypes.getOutput());
                assertTrue(localTypes.getOutput().contains("beta-sync-rule"), localTypes.getOutput());

                // ChatMemory prompt injection actually loads BOTH memories via reconciled MEMORY.md!
                String promptCtx = node.runAsNode(() -> {
                    ChatMemory cm = new ChatMemory(null, node.sessionId(), true, node.workDir());
                    return cm.buildMemoryContext("solstice-mesh-101");
                });
                assertNotNull(promptCtx, node.name() + " ChatMemory context should be non-null");
                assertTrue(promptCtx.contains("[Persistent memory]"), promptCtx);
                assertTrue(promptCtx.contains("alpha-sync-rule"), node.name() + " ChatMemory missing alpha-sync-rule:\n" + promptCtx);
                assertTrue(promptCtx.contains("beta-sync-rule"), node.name() + " ChatMemory missing beta-sync-rule:\n" + promptCtx);
            }

            // 3. Second immediate peer sync is a clean NOOP (deterministic MEMORY.md + updated baseline).
            ToolResult secondSync = alpha.call("peer", syncReq);
            requireSuccess(secondSync, "alpha second peer sync idempotence");
            JsonNode secondJson = OM.readTree(secondSync.getOutput());
            assertFalse(secondJson.path("hasConflicts").asBoolean(true), secondSync.getOutput());
            for (JsonNode item : secondJson.path("plan")) {
                assertEquals("NOOP", item.path("action").asText(),
                        "Expected NOOP on second sync: " + secondSync.getOutput());
            }

            // 4. Real conflict detection & resolution + authorized deletion propagation.
            requireSuccess(alpha.call("memory", json()
                    .put("action", "write").put("scope", "global")
                    .put("file", "shared_conflict.md").put("content", "Alpha version")), "alpha write conflict file");
            requireSuccess(beta.call("memory", json()
                    .put("action", "write").put("scope", "global")
                    .put("file", "shared_conflict.md").put("content", "Beta winning version")), "beta write conflict file");

            ToolResult conflictAbort = alpha.call("peer", syncReq);
            assertTrue(conflictAbort.isError(), "Expected conflict abort: " + conflictAbort.getOutput());
            assertEquals("Alpha version", Files.readString(alpha.kompileHome().resolve("memory/shared_conflict.md")));

            ObjectNode resolveRemote = syncReq.deepCopy().put("conflict", "remote");
            requireSuccess(alpha.call("peer", resolveRemote), "alpha resolve conflict remote");
            assertEquals("Beta winning version",
                    Files.readString(alpha.kompileHome().resolve("memory/shared_conflict.md")));

            // Delete beta-sync-rule on Beta -> peer sync with allowDelete=true deletes on Alpha and cleans MEMORY.md!
            requireSuccess(beta.call("memory", json()
                    .put("action", "forget").put("scope", "global").put("name", "beta-sync-rule")),
                    "beta forget beta-sync-rule");
            ObjectNode syncDelete = syncReq.deepCopy().put("allowDelete", true);
            requireSuccess(alpha.call("peer", syncDelete), "alpha peer sync deletion");
            assertFalse(Files.exists(alpha.kompileHome().resolve("memory/beta_sync_rule.md")));
            String alphaIndexAfterDelete = Files.readString(alpha.kompileHome().resolve("memory/MEMORY.md"));
            assertFalse(alphaIndexAfterDelete.contains("beta_sync_rule.md"), alphaIndexAfterDelete);
            assertTrue(alphaIndexAfterDelete.contains("alpha_sync_rule.md"), alphaIndexAfterDelete);
        }
    }

    @Test
    void chatTranscriptsSyncedViaPeerSyncSourcesPullPushAndBlobStoreRestoreAreUsableLocally() throws Exception {
        try (TwoHarnessPeerMcpTestHarness harness = new TwoHarnessPeerMcpTestHarness(tempDir)) {
            HarnessNode alpha = harness.createNode("alpha");
            HarnessNode beta = harness.createNode("beta");
            PeerLink link = harness.connect(alpha, beta, "beta", List.of("transcripts", "memories"), true);

            // Seed real formatted Kompile chat transcripts via ChatHistory on both Alpha and Beta.
            createRealChat(beta, "beta-chat-peer-sync", "claude",
                    "Explain zenith-chat-701 architecture",
                    "The zenith-chat-701 architecture uses pinned TLS peer sync.");
            createRealChat(alpha, "alpha-chat-peer-sync", "codex",
                    "Review zenith-chat-701 benchmarks",
                    "Benchmarks for zenith-chat-701 completed cleanly.");

            // --- Path A: Bidirectional peer action=sync for transcripts ---
            ObjectNode syncTx = json()
                    .put("action", "sync")
                    .put("peer", "beta")
                    .put("direction", "both")
                    .put("dryRun", false)
                    .put("confirmed", true);
            syncTx.putArray("components").add("transcripts");
            requireSuccess(alpha.call("peer", syncTx), "peer sync transcripts");

            // Verify synced chats are genuinely usable locally on BOTH Alpha and Beta!
            verifyChatUsableLocally(alpha, "beta-chat-peer-sync", "zenith-chat-701",
                    "Explain zenith-chat-701 architecture", "pinned TLS peer sync");
            verifyChatUsableLocally(beta, "alpha-chat-peer-sync", "zenith-chat-701",
                    "Review zenith-chat-701 benchmarks", "Benchmarks for zenith-chat-701");

            // ChatMemory on Alpha also surfaces Beta's synced chat in [Previous conversations]!
            String chatMemCtx = alpha.runAsNode(() -> {
                ChatMemory cm = new ChatMemory(null, alpha.sessionId(), true, alpha.workDir());
                return cm.buildMemoryContext("zenith-chat-701");
            });
            assertNotNull(chatMemCtx);
            assertTrue(chatMemCtx.contains("zenith-chat-701"), chatMemCtx);

            // --- Path B: sources pull & sources push for transcripts ---
            createRealChat(beta, "beta-chat-source-pull", "gemini",
                    "Check cascade-pull-702 status",
                    "Cascade-pull-702 passed all checks.");
            ObjectNode pullTx = json()
                    .put("action", "pull")
                    .put("source", link.sourceId())
                    .put("dryRun", false)
                    .put("confirmed", true);
            pullTx.putArray("components").add("transcripts");
            pullTx.putArray("paths").add("beta-chat-source-pull.txt");
            requireSuccess(alpha.call("sources", pullTx), "sources pull transcript");
            verifyChatUsableLocally(alpha, "beta-chat-source-pull", "cascade-pull-702",
                    "Check cascade-pull-702 status", "Cascade-pull-702 passed");

            createRealChat(alpha, "alpha-chat-source-push", "qwen",
                    "Check cascade-push-703 status",
                    "Cascade-push-703 deployed successfully.");
            ObjectNode pushTx = json()
                    .put("action", "push")
                    .put("source", link.sourceId())
                    .put("dryRun", false)
                    .put("confirmed", true);
            pushTx.putArray("components").add("transcripts");
            pushTx.putArray("paths").add("alpha-chat-source-push.txt");
            requireSuccess(alpha.call("sources", pushTx), "sources push transcript");
            verifyChatUsableLocally(beta, "alpha-chat-source-push", "cascade-push-703",
                    "Check cascade-push-703 status", "Cascade-push-703 deployed");

            // --- Path C: blob_store serve + sync (pull indexes) + search + read + restore ---
            createRealChat(beta, "beta-chat-archived-704", "claude",
                    "Archive meridian-restore-704 session",
                    "Meridian-restore-704 archive is verified and restorable.");
            // Backdate transcript so gc archives it into Beta's .trash/ for archived blob-store restore test.
            Path archivedSrc = beta.kompileHome().resolve("conversations/beta-chat-archived-704.txt");
            Files.setLastModifiedTime(archivedSrc, FileTime.from(Instant.now().minus(60, ChronoUnit.DAYS)));
            requireSuccess(beta.call("gc", json()
                    .put("action", "run")
                    .put("apply", true)
                    .put("max_age_days", 30)), "beta gc archive old chat");

            ToolResult serveStart = beta.call("blob_store", json()
                    .put("action", "serve")
                    .put("serve_action", "start")
                    .put("bind", "127.0.0.1")
                    .put("port", 0)
                    .put("read_only", true)
                    .put("confirmed", true));
            requireSuccess(serveStart, "beta blob_store serve start");
            beta.markBlobServeActive();

            requireSuccess(alpha.call("blob_store", json()
                    .put("action", "add")
                    .put("name", "beta-blobs")
                    .put("provider", "kompile-http")
                    .put("endpoint", String.valueOf(serveStart.getMetadata().get("endpoint")))
                    .put("fingerprint", String.valueOf(serveStart.getMetadata().get("fingerprint")))
                    .put("secret_file", String.valueOf(serveStart.getMetadata().get("tokenFile")))
                    .put("read_only", true)
                    .put("confirmed", true)), "alpha blob_store add");

            requireSuccess(alpha.call("blob_store", json()
                    .put("action", "sync")
                    .put("name", "beta-blobs")
                    .put("direction", "pull")
                    .put("apply", true)), "alpha blob_store sync pull");

            ToolResult blobSearch = alpha.call("blob_store", json()
                    .put("action", "search")
                    .put("query", "meridian-restore-704")
                    .put("name", "beta-blobs")
                    .put("scope", "archived"));
            requireSuccess(blobSearch, "alpha blob_store search archived");
            assertTrue(blobSearch.getOutput().contains("beta-chat-archived-704"), blobSearch.getOutput());

            ToolResult blobRead = alpha.call("blob_store", json()
                    .put("action", "read")
                    .put("name", "beta-blobs")
                    .put("session_id", "beta-chat-archived-704"));
            requireSuccess(blobRead, "alpha blob_store read archived");
            assertTrue(blobRead.getOutput().contains("Meridian-restore-704 archive"), blobRead.getOutput());

            requireSuccess(alpha.call("blob_store", json()
                    .put("action", "restore")
                    .put("name", "beta-blobs")
                    .put("session_id", "beta-chat-archived-704")
                    .put("apply", true)), "alpha blob_store restore archived chat");

            verifyChatUsableLocally(alpha, "beta-chat-archived-704", "meridian-restore-704",
                    "Archive meridian-restore-704 session", "Meridian-restore-704 archive is verified");
        }
    }

    @Test
    void allOtherComponentsSyncedViaPeerAndSourcesAreUsableByRealConsumers() throws Exception {
        try (TwoHarnessPeerMcpTestHarness harness = new TwoHarnessPeerMcpTestHarness(tempDir)) {
            HarnessNode alpha = harness.createNode("alpha");
            HarnessNode beta = harness.createNode("beta");
            harness.connect(alpha, beta, "beta", FULL_SYNC_COMPONENTS, true);

            // 1. Package skill (<name>/SKILL.md + supporting reference file)
            requireSuccess(beta.call("skill_manager", json()
                    .put("action", "create_skill")
                    .put("name", "beta-pkg-skill")
                    .put("layout", "package")
                    .put("description", "Packaged multi-file release skill")
                    .put("category", "devops")
                    .put("prompt_template", "Run package checklist for {{args}} using checklist.md")),
                    "beta create package skill");
            beta.writeHomeFile("skills/beta-pkg-skill/checklist.md", "# Checklist\nStep 1: verify artifacts.\n");

            // 2. Provider skills
            beta.writeHomeFile("provider-skills/claude-code/review-helper.md",
                    "# Provider Skill\nReview helper synced across harnesses.\n");

            // 3. Role
            requireSuccess(beta.call("role_manager", json()
                    .put("action", "create_role")
                    .put("name", "beta-release-eng")
                    .put("display_name", "Beta Release Engineer")
                    .put("description", "Manages release qualification")
                    .put("category", "devops")
                    .put("system_prompt", "You qualify every release with zero regressions.")),
                    "beta create role");

            // 4. Per-agent system prompt (via real project_config MCP tool!)
            requireSuccess(beta.call("project_config", json()
                    .put("action", "update")
                    .put("file", "system-prompts/claude.md")
                    .put("content", "# Claude Override\nAlways apply cobalt-prompt-505 discipline.\n")),
                    "beta project_config update system-prompts/claude.md");

            // 5. Real CustomAgentLoader Markdown agent definition
            beta.writeHomeFile("agents/mesh-researcher.md", """
                    ---
                    name: mesh-researcher
                    description: Researches distributed mesh invariants
                    model: fast
                    mode: subagent
                    tools: read, grep, glob
                    deny_tools: bash, write
                    ---
                    You are mesh-researcher specializing in peer-to-peer verification.
                    """);

            // 6. Portable config + machine-bound & secret configs (must NOT transfer!)
            beta.writeHomeFile("config/team-ui.json", "{\"density\":\"compact\",\"meshTag\":\"cobalt-505\"}\n");
            beta.writeHomeFile("config/auth.json", "{\"apiKey\":\"SECRET_SHOULD_NEVER_SYNC\"}\n");
            beta.writeHomeFile("config/gpu-limits.json", "{\"maxGpuMb\":99999}\n");

            // 7. Extension installed via real ProcessExtensionStore + opt-in cli-settings + judge-records
            Path demoExtSrc = tempDir.resolve("demo-ext-src");
            Files.createDirectories(demoExtSrc);
            Files.writeString(demoExtSrc.resolve("extension.json"),
                    "{\"schemaVersion\":1,\"id\":\"demo-ext\",\"version\":\"1.0.0\",\"apiVersion\":1,"
                            + "\"commands\":{\"demo-ext\":{\"kind\":\"jar\",\"path\":\"main.jar\",\"args\":[]}}}\n",
                    StandardCharsets.UTF_8);
            Files.writeString(demoExtSrc.resolve("main.jar"), "demo-ext-jar-bytes", StandardCharsets.UTF_8);
            beta.runAsNode(() -> new ProcessExtensionStore(beta.kompileHome().resolve("extensions"), OM)
                    .install(demoExtSrc, true));
            beta.writeHomeFile("harness-config.json", "{\"judgeGlobalEnabled\":false,\"meshSynced\":true}\n");
            beta.writeHomeFile("sessions/sess-j1/judgements.jsonl",
                    "{\"sessionId\":\"sess-j1\",\"score\":0.98,\"note\":\"cobalt-judge-505\"}\n");

            // Run ONE real peer action=sync transferring ALL component families!
            ObjectNode syncAll = json()
                    .put("action", "sync")
                    .put("peer", "beta")
                    .put("direction", "both")
                    .put("dryRun", false)
                    .put("confirmed", true);
            ArrayNode comps = syncAll.putArray("components");
            FULL_SYNC_COMPONENTS.forEach(comps::add);
            requireSuccess(alpha.call("peer", syncAll), "alpha peer sync all component families");

            // --- Verify REAL local consumer usability on Alpha (no remote fallback!) ---

            // A. Package skill: get_skill + expand_template + supporting file synced atomically!
            ToolResult gotSkill = alpha.call("skill_manager", json()
                    .put("action", "get_skill").put("name", "beta-pkg-skill").put("include_sources", false));
            requireSuccess(gotSkill, "alpha local get_skill package skill");
            assertTrue(gotSkill.getOutput().contains("Run package checklist"), gotSkill.getOutput());

            ToolResult expandedSkill = alpha.call("skill_manager", json()
                    .put("action", "expand_template")
                    .put("name", "beta-pkg-skill")
                    .put("args", "v2.0-rc1"));
            requireSuccess(expandedSkill, "alpha expand_template on synced package skill");
            assertTrue(expandedSkill.getOutput().contains("Run package checklist for v2.0-rc1"),
                    expandedSkill.getOutput());
            assertTrue(Files.isRegularFile(alpha.kompileHome().resolve("skills/beta-pkg-skill/checklist.md")));

            // B. Provider skills arrived intact
            assertTrue(Files.readString(alpha.kompileHome().resolve("provider-skills/claude-code/review-helper.md"))
                    .contains("Review helper synced across harnesses"));

            // C. Role: local get_role + assign_role + get_agent_role!
            ToolResult gotRole = alpha.call("role_manager", json()
                    .put("action", "get_role").put("name", "beta-release-eng").put("include_sources", false));
            requireSuccess(gotRole, "alpha local get_role");
            assertTrue(gotRole.getOutput().contains("qualify every release"), gotRole.getOutput());

            requireSuccess(alpha.call("role_manager", json()
                    .put("action", "assign_role").put("name", "beta-release-eng").put("agent", "codex")),
                    "alpha assign synced role to codex");
            ToolResult assignedRole = alpha.call("role_manager", json()
                    .put("action", "get_agent_role").put("agent", "codex"));
            requireSuccess(assignedRole, "alpha get_agent_role for codex");
            assertTrue(assignedRole.getOutput().contains("beta-release-eng"), assignedRole.getOutput());

            // D. Prompt: usable via BOTH project_config MCP tool AND SystemPromptManager.resolveForAgent!
            ToolResult viewPrompt = alpha.call("project_config", json()
                    .put("action", "view").put("file", "system-prompts/claude.md"));
            requireSuccess(viewPrompt, "alpha project_config view synced prompt");
            assertTrue(viewPrompt.getOutput().contains("cobalt-prompt-505"), viewPrompt.getOutput());

            String resolvedPrompt = alpha.runAsNode(() ->
                    SystemPromptManager.resolve(null, null, null).resolveForAgent("claude"));
            assertTrue(resolvedPrompt.contains("cobalt-prompt-505"),
                    "SystemPromptManager did not load synced per-agent prompt: " + resolvedPrompt);

            // E. Custom agent: actually parsed and loaded by CustomAgentLoader into an AgentConfig!
            Map<String, AgentConfig> loadedAgents = alpha.runAsNode(() ->
                    new CustomAgentLoader(alpha.workDir()).loadAll());
            AgentConfig researcher = loadedAgents.get("mesh-researcher");
            assertNotNull(researcher, "CustomAgentLoader did not load synced agent: " + loadedAgents.keySet());
            assertEquals("Researches distributed mesh invariants", researcher.getDescription());
            assertTrue(researcher.getEnabledTools().containsAll(Set.of("read", "grep", "glob")));
            assertEquals(PermissionService.PermissionLevel.DENY, researcher.getPermissionOverrides().get("bash"));
            assertEquals(PermissionService.PermissionLevel.DENY, researcher.getPermissionOverrides().get("write"));
            assertTrue(researcher.getSystemPrompt().contains("peer-to-peer verification"));

            // F. Portable config synced & valid JSON; secret auth.json and machine-bound gpu-limits.json NEVER transferred!
            JsonNode teamUi = OM.readTree(Files.readString(alpha.kompileHome().resolve("config/team-ui.json")));
            assertEquals("cobalt-505", teamUi.path("meshTag").asText());
            assertFalse(Files.exists(alpha.kompileHome().resolve("config/auth.json")));
            assertFalse(Files.exists(alpha.kompileHome().resolve("config/gpu-limits.json")));

            // G. Extensions + cli-settings + judge-records arrived intact and discoverable by real consumers!
            boolean demoExtUsable = alpha.runAsNode(() ->
                    new ProcessExtensionStore(alpha.kompileHome().resolve("extensions"), OM).find("demo-ext").isPresent());
            assertTrue(demoExtUsable, "ProcessExtensionStore did not discover peer-synced demo-ext");
            JsonNode cliCfg = OM.readTree(Files.readString(alpha.kompileHome().resolve("harness-config.json")));
            assertTrue(cliCfg.path("meshSynced").asBoolean(false));
            assertTrue(Files.readString(alpha.kompileHome().resolve("sessions/sess-j1/judgements.jsonl"))
                    .contains("cobalt-judge-505"));

            // H. Extension publish -> catalog -> install over live writable kompile-http blob store!
            ToolResult serveWritable = beta.call("blob_store", json()
                    .put("action", "serve")
                    .put("serve_action", "start")
                    .put("bind", "127.0.0.1")
                    .put("port", 0)
                    .put("read_only", false)
                    .put("confirmed", true));
            requireSuccess(serveWritable, "beta writable blob_store serve start");
            beta.markBlobServeActive();

            requireSuccess(alpha.call("blob_store", json()
                    .put("action", "add")
                    .put("name", "beta-ext-reg")
                    .put("provider", "kompile-http")
                    .put("endpoint", String.valueOf(serveWritable.getMetadata().get("endpoint")))
                    .put("fingerprint", String.valueOf(serveWritable.getMetadata().get("fingerprint")))
                    .put("secret_file", String.valueOf(serveWritable.getMetadata().get("tokenFile")))
                    .put("read_only", false)
                    .put("confirmed", true)), "alpha blob_store add beta-ext-reg");
            requireSuccess(alpha.call("sources", json()
                    .put("action", "auto_attach").put("dryRun", false).put("confirmed", true)),
                    "alpha auto_attach blob-beta-ext-reg");

            Path extZip = tempDir.resolve("mesh-ext.zip");
            writeProcessExtensionZip(extZip, "mesh-ext", "0.2.0");

            requireSuccess(alpha.call("sources", json()
                    .put("action", "publish")
                    .put("source", "blob-beta-ext-reg")
                    .put("localFile", extZip.toString())
                    .put("kind", "extension")
                    .put("artifactName", "mesh-ext")
                    .put("version", "0.2.0")
                    .put("dryRun", false)
                    .put("confirmed", true)), "alpha publish extension to beta blob store");

            ToolResult catRes = alpha.call("sources", json()
                    .put("action", "catalog")
                    .put("source", "blob-beta-ext-reg")
                    .put("kind", "extension"));
            requireSuccess(catRes, "alpha catalog extensions on beta blob store");
            assertTrue(OM.readTree(catRes.getOutput()).path("count").asInt() >= 1, catRes.getOutput());

            requireSuccess(alpha.call("sources", json()
                    .put("action", "install")
                    .put("source", "blob-beta-ext-reg")
                    .put("artifactId", "mesh-ext")
                    .put("kind", "extension")
                    .put("dryRun", false)
                    .put("confirmed", true)), "alpha install extension from beta blob store");

            boolean extInstalled = alpha.runAsNode(() ->
                    new ProcessExtensionStore(alpha.kompileHome().resolve("extensions"), OM).find("mesh-ext").isPresent());
            assertTrue(extInstalled, "ProcessExtensionStore did not discover installed mesh-ext");
        }
    }

    private static void createRealChat(HarnessNode node, String sessionId, String agent,
                                       String userMsg, String assistantMsg) throws Exception {
        node.runAsNode(() -> {
            ChatHistory history = new ChatHistory(sessionId);
            try {
                history.open("http://localhost:8080", agent, false, node.workDir());
                history.logUserMessage(userMsg);
                history.logAssistantMessage(assistantMsg, 0, 12);
            } finally {
                history.close();
            }
            return null;
        });
    }

    private static void verifyChatUsableLocally(HarnessNode node, String sessionId, String query,
                                                String expectedUserText, String expectedAssistantText) throws Exception {
        // 1. ChatHistory recognizes, lists, and marks the synced chat resumable!
        node.runAsNode(() -> {
            assertTrue(ChatHistory.exists(sessionId), node.name() + " ChatHistory.exists(" + sessionId + ")");
            List<ChatHistory.ConversationSummary> all = ChatHistory.listConversations();
            assertTrue(all.stream().anyMatch(c -> sessionId.equals(c.sessionId())),
                    node.name() + " ChatHistory.listConversations missing " + sessionId);
            List<ChatHistory.ConversationSummary> resumable = ChatHistory.listResumableConversations();
            assertTrue(resumable.stream().anyMatch(c -> sessionId.equals(c.sessionId())),
                    node.name() + " ChatHistory.listResumableConversations missing " + sessionId);

            // 2. ConversationReader (used by ResumeTool) parses all user & assistant turns cleanly!
            List<ChatHistory.Turn> turns = ConversationReader.readKompileSession(sessionId);
            assertTrue(turns.size() >= 2, "Expected >=2 parsed turns for " + sessionId + ", got " + turns.size());
            assertTrue(turns.stream().anyMatch(t -> "user".equals(t.role()) && t.content().contains(expectedUserText)),
                    "Missing user turn in " + sessionId + ": " + turns);
            assertTrue(turns.stream().anyMatch(t -> "assistant".equals(t.role()) && t.content().contains(expectedAssistantText)),
                    "Missing assistant turn in " + sessionId + ": " + turns);
            return null;
        });

        // 3. Local-only transcript_search (include_sources=false) finds and reads the synced chat!
        ToolResult search = node.call("transcript_search", json()
                .put("action", "search")
                .put("pattern", query)
                .put("include_sources", false));
        requireSuccess(search, node.name() + " local transcript_search search " + sessionId);
        assertTrue(search.getOutput().contains(sessionId), search.getOutput());

        ToolResult read = node.call("transcript_search", json()
                .put("action", "read")
                .put("session_id", sessionId)
                .put("include_sources", false));
        requireSuccess(read, node.name() + " local transcript_search read " + sessionId);
        assertTrue(read.getOutput().contains(expectedAssistantText), read.getOutput());
    }

    private static void writeProcessExtensionZip(Path zipPath, String id, String version) throws IOException {
        String manifest = """
                {
                  "schemaVersion": 1,
                  "id": "%s",
                  "version": "%s",
                  "apiVersion": 1,
                  "commands": {
                    "%s": {"kind": "jar", "path": "main.jar", "args": []}
                  }
                }
                """.formatted(id, version, id);
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry("extension.json"));
            zos.write(manifest.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("main.jar"));
            zos.write("trusted-extension-jar-bytes".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
    }
}
