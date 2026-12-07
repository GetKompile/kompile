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

import ai.kompile.cli.main.chat.testing.TwoHarnessPeerMcpTestHarness.HarnessNode;
import ai.kompile.cli.main.chat.testing.TwoHarnessPeerMcpTestHarness.PeerLink;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static ai.kompile.cli.main.chat.testing.TwoHarnessPeerMcpTestHarness.json;
import static ai.kompile.cli.main.chat.testing.TwoHarnessPeerMcpTestHarness.requireSuccess;
import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end two-harness peer-to-peer and multi-source MCP tool tests.
 *
 * <p>Zero LLM/model invocations: drives two real isolated Kompile CLI chat harness instances
 * purely through their registered MCP tools ({@code peer}, {@code sources}, {@code memory},
 * {@code transcript_search}, {@code skill_manager}, {@code role_manager}, {@code blob_store})
 * over live encrypted TLS connections.</p>
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class TwoHarnessPeerAndSourcesMcpTest {

    private static final ObjectMapper OM = TwoHarnessPeerMcpTestHarness.mapper();
    private static final List<String> ALL_PORTABLE_COMPONENTS = List.of(
            "memories", "transcripts", "skills", "roles", "prompts", "agents", "config");

    @TempDir
    Path tempDir;

    @Test
    void pairAndAutoAttachTwoHarnessesViaMcpTools() throws Exception {
        try (TwoHarnessPeerMcpTestHarness harness = new TwoHarnessPeerMcpTestHarness(tempDir)) {
            HarnessNode alpha = harness.createNode("alpha");
            HarnessNode beta = harness.createNode("beta");

            PeerLink link = harness.connect(alpha, beta, "beta", ALL_PORTABLE_COMPONENTS, true);

            // Peer list and status report live identity + remote exposed components.
            ToolResult listRes = alpha.call("peer", json().put("action", "list"));
            requireSuccess(listRes, "alpha peer list");
            JsonNode listJson = OM.readTree(listRes.getOutput());
            assertEquals(1, listJson.path("peers").size());
            JsonNode peerEntry = listJson.path("peers").get(0);
            assertEquals("beta", peerEntry.path("name").asText());
            assertTrue(peerEntry.path("validSyncPeer").asBoolean(false));
            assertTrue(peerEntry.path("remoteComponents").isArray(), peerEntry.toPrettyString());

            ToolResult statusRes = alpha.call("peer", json().put("action", "status").put("peer", "beta"));
            requireSuccess(statusRes, "alpha peer status");
            JsonNode statusJson = OM.readTree(statusRes.getOutput());
            assertTrue(statusJson.path("allowSearch").asBoolean(false));
            assertTrue(statusJson.path("allowDelete").asBoolean(false));

            // Sources status and live health probe succeed cleanly.
            ToolResult srcStatus = alpha.call("sources", json().put("action", "status"));
            requireSuccess(srcStatus, "alpha sources status");
            JsonNode srcStatusJson = OM.readTree(srcStatus.getOutput());
            assertEquals(1, srcStatusJson.path("configuredCount").asInt());
            assertEquals(link.sourceId(), srcStatusJson.path("sources").get(0).path("name").asText());

            ToolResult srcTest = alpha.call("sources", json().put("action", "test").put("name", link.sourceId()));
            requireSuccess(srcTest, "alpha sources test");
            JsonNode testJson = OM.readTree(srcTest.getOutput());
            assertTrue(testJson.path("ok").asBoolean(false), srcTest.getOutput());
            assertTrue(testJson.path("results").get(0).path("ok").asBoolean(false), srcTest.getOutput());
        }
    }

    @Test
    void memoryIsFullyUsableAcrossConnectedHarnessesViaMcpTools() throws Exception {
        try (TwoHarnessPeerMcpTestHarness harness = new TwoHarnessPeerMcpTestHarness(tempDir)) {
            HarnessNode alpha = harness.createNode("alpha");
            HarnessNode beta = harness.createNode("beta");
            PeerLink link = harness.connect(alpha, beta, "beta", ALL_PORTABLE_COMPONENTS, true);

            // Beta saves global typed memory, flat global memory, and project-scoped memory via MCP memory tool.
            requireSuccess(beta.call("memory", json()
                    .put("action", "save")
                    .put("scope", "global")
                    .put("memoryType", "project")
                    .put("name", "beta-release-rule")
                    .put("description", "Release checklist for nebula-cobalt-42")
                    .put("content", "Always verify nebula-cobalt-42 checksums on host beta before shipping.")),
                    "beta memory save global");

            requireSuccess(beta.call("memory", json()
                    .put("action", "write")
                    .put("scope", "global")
                    .put("file", "beta_flat_notes.md")
                    .put("content", "# Beta Flat Notes\nObserved nebula-cobalt-42 flat note on beta.\n")),
                    "beta memory write global");

            requireSuccess(beta.call("memory", json()
                    .put("action", "save")
                    .put("scope", "project")
                    .put("memoryType", "reference")
                    .put("name", "beta-project-endpoint")
                    .put("description", "Project endpoint note for nebula-cobalt-42")
                    .put("content", "Beta project telemetry endpoint handles nebula-cobalt-42.")),
                    "beta memory save project");

            // 1. Seamless recall and search on Alpha WITHOUT passing include_sources=true!
            ToolResult seamlessRecall = alpha.call("memory", json()
                    .put("action", "recall")
                    .put("query", "nebula-cobalt-42"));
            requireSuccess(seamlessRecall, "alpha seamless memory recall");
            assertTrue(seamlessRecall.getOutput().contains("source:" + link.sourceId()),
                    "Expected seamless auto-included source hits: " + seamlessRecall.getOutput());
            assertTrue(seamlessRecall.getOutput().contains("beta_release_rule.md")
                            || seamlessRecall.getOutput().contains("beta-release-rule"),
                    seamlessRecall.getOutput());

            ToolResult seamlessSearch = alpha.call("memory", json()
                    .put("action", "search")
                    .put("query", "nebula-cobalt-42"));
            requireSuccess(seamlessSearch, "alpha seamless memory search");
            assertTrue(seamlessSearch.getOutput().contains("nebula-cobalt-42"), seamlessSearch.getOutput());

            // 2. Opt-out via include_sources=false stays strictly local.
            ToolResult localOnlyRecall = alpha.call("memory", json()
                    .put("action", "recall")
                    .put("query", "nebula-cobalt-42")
                    .put("include_sources", false));
            requireSuccess(localOnlyRecall, "alpha local-only memory recall");
            assertFalse(localOnlyRecall.getOutput().contains("source:" + link.sourceId()),
                    localOnlyRecall.getOutput());

            // 3. Direct peer recall finds BOTH global AND project-scoped memories on Beta.
            ToolResult peerRecall = alpha.call("memory", json()
                    .put("action", "recall")
                    .put("query", "nebula-cobalt-42")
                    .put("peer", "beta"));
            requireSuccess(peerRecall, "alpha peer memory recall");
            assertTrue(peerRecall.getOutput().contains("peer:beta"), peerRecall.getOutput());
            assertTrue(peerRecall.getOutput().contains("beta_project_endpoint.md")
                            || peerRecall.getOutput().contains("beta-project-endpoint"),
                    "Expected project-scoped memory on peer beta: " + peerRecall.getOutput());

            // 4. Memory list works seamlessly, by explicit source, and by explicit peer.
            ToolResult listSeamless = alpha.call("memory", json().put("action", "list"));
            requireSuccess(listSeamless, "alpha seamless memory list");
            assertTrue(listSeamless.getOutput().contains("beta_flat_notes.md"), listSeamless.getOutput());
            assertTrue(listSeamless.getOutput().contains("beta_release_rule.md"), listSeamless.getOutput());

            ToolResult listByPeer = alpha.call("memory", json().put("action", "list").put("peer", "beta"));
            requireSuccess(listByPeer, "alpha peer memory list");
            assertTrue(listByPeer.getOutput().contains("beta_flat_notes.md"), listByPeer.getOutput());

            ToolResult listBySource = alpha.call("memory", json().put("action", "list").put("source", link.sourceId()));
            requireSuccess(listBySource, "alpha source memory list");
            assertTrue(listBySource.getOutput().contains("beta_release_rule.md"), listBySource.getOutput());

            // 5. Memory read works via explicit peer, explicit source, and seamless fallback!
            ToolResult readByPeer = alpha.call("memory", json()
                    .put("action", "read")
                    .put("peer", "beta")
                    .put("scope", "global")
                    .put("file", "beta_flat_notes.md"));
            requireSuccess(readByPeer, "alpha peer memory read");
            assertTrue(readByPeer.getOutput().contains("nebula-cobalt-42 flat note"), readByPeer.getOutput());

            ToolResult readBySource = alpha.call("memory", json()
                    .put("action", "read")
                    .put("source", link.sourceId())
                    .put("file", "beta_release_rule.md"));
            requireSuccess(readBySource, "alpha source memory read");
            assertTrue(readBySource.getOutput().contains("checksums on host beta"), readBySource.getOutput());

            ToolResult readSeamlessFallback = alpha.call("memory", json()
                    .put("action", "read")
                    .put("file", "beta_flat_notes.md"));
            requireSuccess(readSeamlessFallback, "alpha seamless fallback memory read");
            assertTrue(readSeamlessFallback.getOutput().contains("nebula-cobalt-42 flat note"),
                    readSeamlessFallback.getOutput());

            // 6. Alpha writes flat memory AND saves typed memory directly to Beta (via peer and via source).
            requireSuccess(alpha.call("memory", json()
                    .put("action", "write")
                    .put("peer", "beta")
                    .put("file", "from_alpha_peer.md")
                    .put("content", "# From Alpha Peer\nDirect peer write quartz-beacon-77.\n")),
                    "alpha memory write peer");

            requireSuccess(alpha.call("memory", json()
                    .put("action", "save")
                    .put("source", link.sourceId())
                    .put("memoryType", "feedback")
                    .put("name", "alpha-remote-feedback")
                    .put("description", "Shared feedback quartz-beacon-77")
                    .put("content", "Never skip integration checks for quartz-beacon-77.")),
                    "alpha memory save source");

            // Beta immediately recalls and reads what Alpha wrote via Beta's own memory MCP tool!
            ToolResult betaRecall = beta.call("memory", json()
                    .put("action", "recall")
                    .put("scope", "global")
                    .put("query", "quartz-beacon-77"));
            requireSuccess(betaRecall, "beta recall alpha's remote typed memory");
            assertTrue(betaRecall.getOutput().contains("quartz-beacon-77"), betaRecall.getOutput());

            ToolResult betaReadFlat = beta.call("memory", json()
                    .put("action", "read")
                    .put("scope", "global")
                    .put("file", "from_alpha_peer.md"));
            requireSuccess(betaReadFlat, "beta read alpha's remote flat memory");
            assertTrue(betaReadFlat.getOutput().contains("Direct peer write quartz-beacon-77"),
                    betaReadFlat.getOutput());

            // 7. Supervised child cannot write, save, or forget on remote peer/source.
            assertTrue(alpha.call("memory", json()
                    .put("action", "write")
                    .put("peer", "beta")
                    .put("file", "blocked.md")
                    .put("content", "nope"), true).isError());
            assertTrue(alpha.call("memory", json()
                    .put("action", "save")
                    .put("source", link.sourceId())
                    .put("memoryType", "project")
                    .put("name", "blocked-save")
                    .put("content", "nope"), true).isError());
            assertTrue(alpha.call("memory", json()
                    .put("action", "forget")
                    .put("source", link.sourceId())
                    .put("file", "from_alpha_peer.md"), true).isError());

            // 8. Alpha forgets remote memories via peer and source -> gone on Beta!
            requireSuccess(alpha.call("memory", json()
                    .put("action", "forget")
                    .put("peer", "beta")
                    .put("file", "from_alpha_peer.md")),
                    "alpha forget memory on peer");
            requireSuccess(alpha.call("memory", json()
                    .put("action", "forget")
                    .put("source", link.sourceId())
                    .put("name", "alpha-remote-feedback")),
                    "alpha forget typed memory on source");

            assertFalse(Files.exists(beta.kompileHome().resolve("memory/from_alpha_peer.md")));
            assertFalse(Files.exists(beta.kompileHome().resolve("memory/alpha_remote_feedback.md")));
        }
    }

    @Test
    void skillsRolesTranscriptsPromptsAgentsAndConfigAreUsableAcrossConnectedHarnesses() throws Exception {
        try (TwoHarnessPeerMcpTestHarness harness = new TwoHarnessPeerMcpTestHarness(tempDir)) {
            HarnessNode alpha = harness.createNode("alpha");
            HarnessNode beta = harness.createNode("beta");
            PeerLink link = harness.connect(alpha, beta, "beta", ALL_PORTABLE_COMPONENTS, true);

            // Seed Beta's components through real MCP tools + home component files.
            requireSuccess(beta.call("skill_manager", json()
                    .put("action", "create_skill")
                    .put("name", "beta-deploy-check")
                    .put("description", "Verify aurora-mesh-91 deployment readiness")
                    .put("category", "devops")
                    .put("prompt_template", "Check aurora-mesh-91 cluster health for {{args}}")),
                    "beta create_skill");

            requireSuccess(beta.call("role_manager", json()
                    .put("action", "create_role")
                    .put("name", "beta-auditor")
                    .put("display_name", "Beta Auditor")
                    .put("description", "Audits aurora-mesh-91 changes")
                    .put("category", "review")
                    .put("system_prompt", "You audit aurora-mesh-91 changes rigorously.")),
                    "beta create_role");

            beta.writeHomeFile("conversations/beta-sess-91.txt",
                    "# Agent: beta-agent\n[user]\nInvestigating aurora-mesh-91 latency spike.\n[assistant]\nConfirmed aurora-mesh-91 fix.\n");
            beta.writeHomeFile("system-prompts/audit-checklist.md",
                    "# Audit Checklist\nVerify aurora-mesh-91 invariants.\n");
            beta.writeHomeFile("agents/remote-worker.json",
                    "{\"name\":\"remote-worker\",\"note\":\"aurora-mesh-91\"}\n");
            beta.writeHomeFile("config/ui-preferences.json",
                    "{\"theme\":\"aurora-mesh-91-dark\"}\n");
            // Secret file must NEVER be exposed across sources or peers!
            beta.writeHomeFile("config/auth.json",
                    "{\"token\":\"SUPER_SECRET_NEVER_LEAK_91\"}\n");

            // 1. Skills usable directly on Alpha via skill_manager MCP tool (seamless, source, peer).
            ToolResult alphaSkillsList = alpha.call("skill_manager", json().put("action", "list_skills"));
            requireSuccess(alphaSkillsList, "alpha seamless list_skills");
            assertTrue(alphaSkillsList.getOutput().contains("beta-deploy-check"), alphaSkillsList.getOutput());

            ToolResult alphaGetSkillSeamless = alpha.call("skill_manager", json()
                    .put("action", "get_skill")
                    .put("name", "beta-deploy-check"));
            requireSuccess(alphaGetSkillSeamless, "alpha seamless get_skill");
            assertTrue(alphaGetSkillSeamless.getOutput().contains("aurora-mesh-91 cluster health"),
                    alphaGetSkillSeamless.getOutput());

            ToolResult alphaGetSkillPeer = alpha.call("skill_manager", json()
                    .put("action", "get_skill")
                    .put("peer", "beta")
                    .put("name", "beta-deploy-check"));
            requireSuccess(alphaGetSkillPeer, "alpha peer get_skill");
            assertTrue(alphaGetSkillPeer.getOutput().contains("aurora-mesh-91 cluster health"),
                    alphaGetSkillPeer.getOutput());

            // 2. Roles usable directly on Alpha via role_manager MCP tool (seamless, source, peer).
            ToolResult alphaRolesList = alpha.call("role_manager", json().put("action", "list_roles"));
            requireSuccess(alphaRolesList, "alpha seamless list_roles");
            assertTrue(alphaRolesList.getOutput().contains("beta-auditor"), alphaRolesList.getOutput());

            ToolResult alphaGetRoleSeamless = alpha.call("role_manager", json()
                    .put("action", "get_role")
                    .put("name", "beta-auditor"));
            requireSuccess(alphaGetRoleSeamless, "alpha seamless get_role");
            assertTrue(alphaGetRoleSeamless.getOutput().contains("audit aurora-mesh-91 changes"),
                    alphaGetRoleSeamless.getOutput());

            ToolResult alphaGetRolePeer = alpha.call("role_manager", json()
                    .put("action", "get_role")
                    .put("peer", "beta")
                    .put("name", "beta-auditor"));
            requireSuccess(alphaGetRolePeer, "alpha peer get_role");
            assertTrue(alphaGetRolePeer.getOutput().contains("audit aurora-mesh-91 changes"),
                    alphaGetRolePeer.getOutput());

            // 3. Transcripts usable seamlessly on Alpha via transcript_search MCP tool!
            ToolResult txSearch = alpha.call("transcript_search", json()
                    .put("action", "search")
                    .put("pattern", "aurora-mesh-91"));
            requireSuccess(txSearch, "alpha seamless transcript_search");
            assertTrue(txSearch.getOutput().contains("beta-sess-91"), txSearch.getOutput());

            ToolResult txRead = alpha.call("transcript_search", json()
                    .put("action", "read")
                    .put("session_id", "beta-sess-91"));
            requireSuccess(txRead, "alpha seamless transcript_search read");
            assertTrue(txRead.getOutput().contains("Confirmed aurora-mesh-91 fix"), txRead.getOutput());

            // 4. Unified sources search finds ALL exposed components and NEVER leaks auth.json!
            ToolResult searchAll = alpha.call("sources", json()
                    .put("action", "search")
                    .put("query", "aurora-mesh-91"));
            requireSuccess(searchAll, "alpha sources search all components");
            JsonNode hits = OM.readTree(searchAll.getOutput()).path("hits");
            Set<String> matchedComponents = new HashSet<>();
            for (JsonNode hit : hits) {
                matchedComponents.add(hit.path("component").asText());
            }
            assertTrue(matchedComponents.contains("skills"), "Missing skills hit: " + searchAll.getOutput());
            assertTrue(matchedComponents.contains("roles"), "Missing roles hit: " + searchAll.getOutput());
            assertTrue(matchedComponents.contains("transcripts"), "Missing transcripts hit: " + searchAll.getOutput());
            assertTrue(matchedComponents.contains("prompts"), "Missing prompts hit: " + searchAll.getOutput());
            assertTrue(matchedComponents.contains("agents"), "Missing agents hit: " + searchAll.getOutput());
            assertTrue(matchedComponents.contains("config"), "Missing config hit: " + searchAll.getOutput());

            // Secret isolation check.
            ToolResult secretSearch = alpha.call("sources", json()
                    .put("action", "search")
                    .put("query", "SUPER_SECRET_NEVER_LEAK_91"));
            requireSuccess(secretSearch, "secret search completes");
            assertEquals(0, OM.readTree(secretSearch.getOutput()).path("hitCount").asInt(),
                    "Secret auth.json leaked in search: " + secretSearch.getOutput());
            assertTrue(alpha.call("sources", json()
                    .put("action", "read")
                    .put("source", link.sourceId())
                    .put("component", "config")
                    .put("path", "auth.json")).isError());

            // 5. Pull roles & skills from Beta into Alpha -> role_manager & skill_manager immediately see them LOCALLY (hot-reload)!
            ObjectNode pullReq = json()
                    .put("action", "pull")
                    .put("source", link.sourceId())
                    .put("dryRun", false)
                    .put("confirmed", true);
            pullReq.putArray("components").add("roles").add("skills").add("prompts");
            ToolResult pullRes = alpha.call("sources", pullReq);
            requireSuccess(pullRes, "alpha sources pull roles/skills/prompts");
            assertTrue(Files.isRegularFile(alpha.kompileHome().resolve("system-prompts/audit-checklist.md")),
                    "Pulled prompt should land in ~/.kompile/system-prompts/");

            ToolResult alphaLocalRole = alpha.call("role_manager", json()
                    .put("action", "get_role")
                    .put("name", "beta-auditor")
                    .put("include_sources", false));
            requireSuccess(alphaLocalRole, "alpha local role_manager hot-reload after pull");
            assertTrue(alphaLocalRole.getOutput().contains("audit aurora-mesh-91 changes"),
                    alphaLocalRole.getOutput());

            ToolResult alphaLocalSkill = alpha.call("skill_manager", json()
                    .put("action", "get_skill")
                    .put("name", "beta-deploy-check")
                    .put("include_sources", false));
            requireSuccess(alphaLocalSkill, "alpha local skill_manager after pull");
            assertTrue(alphaLocalSkill.getOutput().contains("aurora-mesh-91 cluster health"),
                    alphaLocalSkill.getOutput());

            // 6. Bidirectional push: Alpha creates a local skill & role and pushes them to Beta -> Beta immediately uses them!
            requireSuccess(alpha.call("skill_manager", json()
                    .put("action", "create_skill")
                    .put("name", "alpha-triage")
                    .put("description", "Triage helper pushed from alpha")
                    .put("prompt_template", "Triage issue {{args}} with alpha-triage")),
                    "alpha create_skill");
            requireSuccess(alpha.call("role_manager", json()
                    .put("action", "create_role")
                    .put("name", "alpha-architect")
                    .put("description", "Architect role pushed from alpha")
                    .put("system_prompt", "Design resilient distributed systems for alpha-beta mesh.")),
                    "alpha create_role");

            ObjectNode pushReq = json()
                    .put("action", "push")
                    .put("source", link.sourceId())
                    .put("dryRun", false)
                    .put("confirmed", true);
            pushReq.putArray("components").add("skills").add("roles");
            requireSuccess(alpha.call("sources", pushReq), "alpha sources push skills/roles");

            ToolResult betaSkill = beta.call("skill_manager", json()
                    .put("action", "get_skill")
                    .put("name", "alpha-triage"));
            requireSuccess(betaSkill, "beta sees pushed skill from alpha");
            assertTrue(betaSkill.getOutput().contains("Triage issue"), betaSkill.getOutput());

            ToolResult betaRole = beta.call("role_manager", json()
                    .put("action", "get_role")
                    .put("name", "alpha-architect"));
            requireSuccess(betaRole, "beta sees pushed role from alpha (hot-reload)");
            assertTrue(betaRole.getOutput().contains("resilient distributed systems"), betaRole.getOutput());
        }
    }

    @Test
    void partialComponentExposurePullsGracefullyAndSupportsPeerMessaging() throws Exception {
        try (TwoHarnessPeerMcpTestHarness harness = new TwoHarnessPeerMcpTestHarness(tempDir)) {
            HarnessNode alpha = harness.createNode("alpha");
            HarnessNode beta = harness.createNode("beta");

            // Beta listens with DEFAULT components only (skills, memories, roles — no transcripts/prompts).
            PeerLink link = harness.connect(alpha, beta, "beta", null, false);

            requireSuccess(beta.call("memory", json()
                    .put("action", "write")
                    .put("scope", "global")
                    .put("file", "partial_note.md")
                    .put("content", "# Partial Exposure\nMemory available even when transcripts are disabled.\n")),
                    "beta write memory");

            // Auto-attached peer source discovers Beta's actual exposed components!
            ToolResult status = alpha.call("sources", json().put("action", "status"));
            requireSuccess(status, "alpha sources status");
            JsonNode compsNode = OM.readTree(status.getOutput()).path("sources").get(0).path("components");
            Set<String> discoveredComps = new HashSet<>();
            compsNode.forEach(n -> discoveredComps.add(n.asText()));
            assertEquals(Set.of("memories", "skills", "roles"), discoveredComps);

            // Even if an operator manually adds an unexposed component (transcripts) to the source config,
            // a wildcard pull skips unexposed peer components gracefully instead of crashing.
            ObjectNode cfgUpdate = json()
                    .put("action", "configure")
                    .put("name", link.sourceId())
                    .put("confirmed", true);
            cfgUpdate.putArray("components").add("memories").add("transcripts");
            requireSuccess(alpha.call("sources", cfgUpdate), "alpha add transcripts to peer source");

            ToolResult pullAll = alpha.call("sources", json()
                    .put("action", "pull")
                    .put("source", link.sourceId())
                    .put("dryRun", false)
                    .put("confirmed", true));
            requireSuccess(pullAll, "alpha wildcard pull with partial exposure");
            JsonNode pullJson = OM.readTree(pullAll.getOutput());
            assertTrue(pullJson.path("itemCount").asInt() >= 1, pullAll.getOutput());
            assertTrue(pullJson.path("skippedComponents").toString().contains("transcripts"), pullAll.getOutput());
            assertTrue(Files.isRegularFile(alpha.kompileHome().resolve("memory/partial_note.md")));

            // Agent discovery & durable peer messaging via MCP peer tool (agents -> send -> inbox -> ack).
            ToolResult agentsRes = alpha.call("peer", json().put("action", "agents").put("peer", "beta"));
            requireSuccess(agentsRes, "alpha peer agents");
            JsonNode agents = OM.readTree(agentsRes.getOutput()).path("agents");
            assertEquals(1, agents.size());
            String betaSessionId = agents.get(0).path("sessionId").asText();
            assertEquals(beta.sessionId(), betaSessionId);

            ToolResult sendRes = alpha.call("peer", json()
                    .put("action", "send")
                    .put("peer", "beta")
                    .put("targetSessionId", betaSessionId)
                    .put("message", "Hello Beta from Alpha MCP harness"));
            requireSuccess(sendRes, "alpha peer send");
            String msgId = OM.readTree(sendRes.getOutput()).path("messageId").asText();
            assertFalse(msgId.isBlank());

            ToolResult inboxRes = beta.call("peer", json().put("action", "inbox").put("limit", 10));
            requireSuccess(inboxRes, "beta peer inbox");
            assertTrue(inboxRes.getOutput().contains("Hello Beta from Alpha MCP harness"), inboxRes.getOutput());

            ToolResult ackRes = beta.call("peer", json()
                    .put("action", "ack")
                    .put("messageId", msgId));
            requireSuccess(ackRes, "beta peer ack");
            assertTrue(OM.readTree(ackRes.getOutput()).path("acknowledged").asBoolean(false));
        }
    }

    @Test
    void mixedSourcesPeerBlobStoreHttpAndLocalDirWorkTogetherViaMcpTools() throws Exception {
        try (TwoHarnessPeerMcpTestHarness harness = new TwoHarnessPeerMcpTestHarness(tempDir)) {
            HarnessNode alpha = harness.createNode("alpha");
            HarnessNode beta = harness.createNode("beta");

            // 1. Connect Alpha -> Beta as TLS peer (memories + transcripts).
            harness.connect(alpha, beta, "beta", List.of("memories", "transcripts", "skills"), true);
            requireSuccess(beta.call("memory", json()
                    .put("action", "write")
                    .put("scope", "global")
                    .put("file", "peer_mix.md")
                    .put("content", "# Peer Mix\nSignal prism-delta-55 from TLS peer beta.\n")),
                    "beta memory write");

            // 2. Also start Beta's kompile-http blob store server over pinned TLS via MCP blob_store tool.
            ToolResult serveStart = beta.call("blob_store", json()
                    .put("action", "serve")
                    .put("serve_action", "start")
                    .put("bind", "127.0.0.1")
                    .put("port", 0)
                    .put("read_only", false)
                    .put("confirmed", true));
            requireSuccess(serveStart, "beta blob_store serve start");
            beta.markBlobServeActive();

            String endpoint = String.valueOf(serveStart.getMetadata().get("endpoint"));
            String fp = String.valueOf(serveStart.getMetadata().get("fingerprint"));
            String tokenFile = String.valueOf(serveStart.getMetadata().get("tokenFile"));

            // Alpha attaches Beta's HTTP blob store, auto-attaches it as a source, and adds a shared local-dir source.
            requireSuccess(alpha.call("blob_store", json()
                    .put("action", "add")
                    .put("name", "beta-http")
                    .put("provider", "kompile-http")
                    .put("endpoint", endpoint)
                    .put("fingerprint", fp)
                    .put("secret_file", tokenFile)
                    .put("read_only", false)
                    .put("confirmed", true)),
                    "alpha blob_store add beta-http");

            requireSuccess(alpha.call("sources", json()
                    .put("action", "auto_attach")
                    .put("dryRun", false)
                    .put("confirmed", true)),
                    "alpha auto_attach blob-beta-http");

            Path sharedDir = tempDir.resolve("shared-team-dir");
            Files.createDirectories(sharedDir.resolve("memory"));
            Files.writeString(sharedDir.resolve("memory/shared_mix.md"),
                    "# Shared Team Dir\nSignal prism-delta-55 from shared local directory.\n",
                    StandardCharsets.UTF_8);

            requireSuccess(alpha.call("sources", json()
                    .put("action", "add")
                    .put("name", "team-dir")
                    .put("type", "local-dir")
                    .put("ref", sharedDir.toString())
                    .put("mode", "read-write")
                    .put("confirmed", true)),
                    "alpha add local-dir source");

            // Write a memory into the remote kompile-http blob store via MCP sources tool.
            requireSuccess(alpha.call("sources", json()
                    .put("action", "write")
                    .put("source", "blob-beta-http")
                    .put("component", "memories")
                    .put("path", "http_blob_mix.md")
                    .put("content", "# HTTP Blob Mix\nSignal prism-delta-55 stored in kompile-http blob store.\n")
                    .put("confirmed", true)),
                    "alpha write to blob-beta-http");

            // Seed a local memory on Alpha as well.
            requireSuccess(alpha.call("memory", json()
                    .put("action", "write")
                    .put("scope", "global")
                    .put("file", "alpha_local_mix.md")
                    .put("content", "# Alpha Local\nSignal prism-delta-55 stored locally on alpha.\n")),
                    "alpha write local memory");

            // Unified federated search mixes ALL 4 sources simultaneously!
            ToolResult searchRes = alpha.call("sources", json()
                    .put("action", "search")
                    .put("query", "prism-delta-55"));
            requireSuccess(searchRes, "alpha unified sources search across 4 sources");
            Set<String> hitSources = new HashSet<>();
            for (JsonNode h : OM.readTree(searchRes.getOutput()).path("hits")) {
                hitSources.add(h.path("source").asText());
            }
            assertTrue(hitSources.contains("local"), "Missing local hit: " + searchRes.getOutput());
            assertTrue(hitSources.contains("peer-beta"), "Missing peer-beta hit: " + searchRes.getOutput());
            assertTrue(hitSources.contains("blob-beta-http"), "Missing blob-beta-http hit: " + searchRes.getOutput());
            assertTrue(hitSources.contains("team-dir"), "Missing team-dir hit: " + searchRes.getOutput());

            // Seamless memory recall on Alpha also surfaces all external sources automatically!
            ToolResult memRecall = alpha.call("memory", json()
                    .put("action", "recall")
                    .put("query", "prism-delta-55"));
            requireSuccess(memRecall, "alpha seamless memory recall across mixed sources");
            assertTrue(memRecall.getOutput().contains("peer-beta"), memRecall.getOutput());
            assertTrue(memRecall.getOutput().contains("blob-beta-http"), memRecall.getOutput());
            assertTrue(memRecall.getOutput().contains("team-dir"), memRecall.getOutput());
        }
    }

    @Test
    void mcpSurfaceContractAndJsonRpcWireSerializationCoversAllConnectivityTools() throws Exception {
        try (TwoHarnessPeerMcpTestHarness harness = new TwoHarnessPeerMcpTestHarness(tempDir)) {
            HarnessNode alpha = harness.createNode("alpha");
            HarnessNode beta = harness.createNode("beta");

            // Every peer/sources/component MCP tool is registered in CLI chat's ToolRegistry with a valid object schema.
            for (String toolId : List.of("peer", "sources", "memory", "transcript_search",
                    "skill_manager", "role_manager", "blob_store")) {
                CliTool tool = alpha.registry().get(toolId);
                assertNotNull(tool, "Missing MCP tool in ToolRegistry: " + toolId);
                JsonNode schema = tool.parameterSchema();
                assertEquals("object", schema.path("type").asText(), "Invalid schema for " + toolId);
                assertTrue(schema.path("properties").isObject(), "Missing properties for " + toolId);
            }

            // Connect Alpha <-> Beta and execute via MCP JSON-RPC wire envelope (tools/call serialization).
            PeerLink link = harness.connect(alpha, beta, "beta", ALL_PORTABLE_COMPONENTS, true);
            requireSuccess(beta.call("memory", json()
                    .put("action", "write")
                    .put("scope", "global")
                    .put("file", "wire_check.md")
                    .put("content", "# Wire Check\nVerified wire-token-88 over MCP JSON-RPC.\n")),
                    "beta write wire_check");

            ObjectNode peerWire = alpha.callMcpWire("peer", json().put("action", "status").put("peer", "beta"));
            assertFalse(peerWire.path("isError").asBoolean(true), peerWire.toPrettyString());
            assertTrue(peerWire.path("content").get(0).path("text").asText().contains("kompile-peer"));

            ObjectNode sourcesWire = alpha.callMcpWire("sources", json()
                    .put("action", "read")
                    .put("source", link.sourceId())
                    .put("component", "memories")
                    .put("path", "wire_check.md"));
            assertFalse(sourcesWire.path("isError").asBoolean(true), sourcesWire.toPrettyString());
            assertTrue(sourcesWire.path("content").get(0).path("text").asText().contains("wire-token-88"));

            ObjectNode memoryWire = alpha.callMcpWire("memory", json()
                    .put("action", "recall")
                    .put("query", "wire-token-88"));
            assertFalse(memoryWire.path("isError").asBoolean(true), memoryWire.toPrettyString());
            assertTrue(memoryWire.path("content").get(0).path("text").asText().contains("wire-token-88"));
        }
    }
}
