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
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.permission.PermissionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies third-party harness memory discovery, secret exclusion, read, search,
 * recall, and import across Hermes, Claude Code, Codex, and Antigravity (agy).
 */
class ExternalHarnessMemoryDiscoveryTest {

    @TempDir Path tempRoot;

    private final ObjectMapper om = JsonUtils.standardMapper();

    @Test
    void discoversHermesClaudeCodexAndAgyWhileExcludingSecretsAndSystemGenerated() throws Exception {
        Path fakeHome = Files.createDirectories(tempRoot.resolve("home"));
        Path project = Files.createDirectories(tempRoot.resolve("repo"));

        // ── Hermes Agent: default memories + named profile + .env secret (must be ignored)
        Path hermesMem = Files.createDirectories(fakeHome.resolve(".hermes/memories"));
        Files.writeString(hermesMem.resolve("MEMORY.md"), "Hermes prefers Rust axum services\n");
        Files.writeString(hermesMem.resolve("USER.md"), "User prefers concise terminal answers\n");
        Path hermesWork = Files.createDirectories(fakeHome.resolve(".hermes/profiles/work/memories"));
        Files.writeString(hermesWork.resolve("MEMORY.md"), "Work profile uses staging cluster eu-west-1\n");
        Files.writeString(fakeHome.resolve(".hermes/.env"), "SUPER_SECRET_KEY=do-not-expose\n");
        Files.writeString(fakeHome.resolve(".hermes/auth.json"), "{\"token\":\"secret\"}\n");

        // ── Claude Code: project auto-memory + global CLAUDE.md + credentials (must be ignored)
        ExternalHarnessMemoryDiscovery discovery = new ExternalHarnessMemoryDiscovery(fakeHome, null, Map.of());
        Path claudeProjectMem = Files.createDirectories(discovery.resolveClaudeProjectMemoryDir(project));
        Files.writeString(claudeProjectMem.resolve("MEMORY.md"), "Claude project rule: run integration tests\n");
        Files.writeString(fakeHome.resolve(".claude/CLAUDE.md"), "Global Claude preference: avoid mocks\n");
        Files.writeString(fakeHome.resolve(".claude/.credentials.json"), "{\"accessToken\":\"secret\"}\n");

        // ── Codex: ~/.codex/memories + ~/.codex/AGENTS.md + project .codex/memory + auth.json (ignored)
        Path codexMemories = Files.createDirectories(fakeHome.resolve(".codex/memories"));
        Files.writeString(codexMemories.resolve("memory_summary.md"), "Codex learned CUDA 13.1 compile flag\n");
        Files.writeString(fakeHome.resolve(".codex/AGENTS.md"), "Codex global instructions\n");
        Files.writeString(fakeHome.resolve(".codex/auth.json"), "{\"api_key\":\"secret\"}\n");
        Path projectCodex = Files.createDirectories(project.resolve(".codex/memory"));
        Files.writeString(projectCodex.resolve("notes.md"), "Project Codex note on build cache\n");

        // ── Antigravity (agy): CLI knowledge + Desktop knowledge + brain artifact + excluded system_generated/scratch
        Path agyKnowledge = Files.createDirectories(fakeHome.resolve(".gemini/antigravity-cli/knowledge"));
        Files.writeString(agyKnowledge.resolve("architecture.md"), "Antigravity KI: graph-matrix runs on 8096\n");
        Files.writeString(agyKnowledge.resolve("knowledge.lock"), "lock");
        Path agyDesktopKnowledge = Files.createDirectories(fakeHome.resolve(".gemini/antigravity/knowledge"));
        Files.writeString(agyDesktopKnowledge.resolve("desktop.md"), "Desktop Antigravity note\n");
        Path agyConv = Files.createDirectories(fakeHome.resolve(".gemini/antigravity-cli/brain/conv-123"));
        Files.writeString(agyConv.resolve("plan.md"), "Antigravity brain plan for MCP HTTP\n");
        Path agySysGen = Files.createDirectories(agyConv.resolve(".system_generated"));
        Files.writeString(agySysGen.resolve("transcript.md"), "INTERNAL_SYSTEM_GENERATED_SHOULD_BE_SKIPPED\n");
        Path agyScratch = Files.createDirectories(agyConv.resolve("scratch"));
        Files.writeString(agyScratch.resolve("tmp.md"), "SCRATCH_SHOULD_BE_SKIPPED\n");
        Files.writeString(fakeHome.resolve(".gemini/oauth_creds.json"), "{\"refresh_token\":\"secret\"}\n");

        MemoryTool tool = new MemoryTool(discovery);
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        ToolContext ctx = new ToolContext("test-session", null, permissions, project, null);

        // 1. discover_harnesses detects all 4 target harnesses
        ToolResult discovered = tool.execute(om.createObjectNode().put("action", "discover_harnesses"), ctx);
        assertFalse(discovered.isError(), discovered.getOutput());
        String discOut = discovered.getOutput();
        assertTrue(discOut.contains("Hermes Agent (`hermes`)"), discOut);
        assertTrue(discOut.contains("memories/MEMORY.md"), discOut);
        assertTrue(discOut.contains("profiles/work/memories/MEMORY.md"), discOut);
        assertTrue(discOut.contains("Claude Code (`claude-code`)"), discOut);
        assertTrue(discOut.contains("Codex (`codex`)"), discOut);
        assertTrue(discOut.contains("memories/memory_summary.md"), discOut);
        assertTrue(discOut.contains("Antigravity (agy) (`agy`)"), discOut);
        assertTrue(discOut.contains("antigravity-cli/knowledge/architecture.md"), discOut);
        assertTrue(discOut.contains("antigravity/knowledge/desktop.md"), discOut);
        assertTrue(discOut.contains("antigravity-cli/brain/conv-123/plan.md"), discOut);

        // Secrets, locks, .system_generated, and scratch must NEVER appear
        assertFalse(discOut.contains(".env"), discOut);
        assertFalse(discOut.contains("auth.json"), discOut);
        assertFalse(discOut.contains(".credentials.json"), discOut);
        assertFalse(discOut.contains("oauth_creds.json"), discOut);
        assertFalse(discOut.contains("knowledge.lock"), discOut);
        assertFalse(discOut.contains(".system_generated"), discOut);
        assertFalse(discOut.contains("scratch"), discOut);

        // 2. read_harness works with canonical IDs AND aliases (claude, antigravity)
        ToolResult hermesRead = tool.execute(om.createObjectNode()
                .put("action", "read_harness")
                .put("harness", "hermes")
                .put("file", "profiles/work/memories/MEMORY.md"), ctx);
        assertFalse(hermesRead.isError(), hermesRead.getOutput());
        assertTrue(hermesRead.getOutput().contains("staging cluster eu-west-1"));

        ToolResult claudeAliasRead = tool.execute(om.createObjectNode()
                .put("action", "read_harness")
                .put("harness", "claude")
                .put("file", "MEMORY.md"), ctx);
        assertFalse(claudeAliasRead.isError(), claudeAliasRead.getOutput());
        assertTrue(claudeAliasRead.getOutput().contains("run integration tests"));

        ToolResult agyAliasRead = tool.execute(om.createObjectNode()
                .put("action", "read_harness")
                .put("harness", "antigravity")
                .put("file", "architecture.md"), ctx);
        assertFalse(agyAliasRead.isError(), agyAliasRead.getOutput());
        assertTrue(agyAliasRead.getOutput().contains("graph-matrix runs on 8096"));

        ToolResult codexRead = tool.execute(om.createObjectNode()
                .put("action", "read_harness")
                .put("source", "codex")
                .put("file", "memory_summary.md"), ctx);
        assertFalse(codexRead.isError(), codexRead.getOutput());
        assertTrue(codexRead.getOutput().contains("CUDA 13.1 compile flag"));

        // Path traversal / non-discovered secret files are rejected
        ToolResult traversal = tool.execute(om.createObjectNode()
                .put("action", "read_harness")
                .put("harness", "codex")
                .put("file", "../auth.json"), ctx);
        assertTrue(traversal.isError(), "Expected traversal/non-discovered file to error");

        // 3. search finds memories across Hermes, Claude, Codex, and Antigravity
        ToolResult searchHermes = tool.execute(om.createObjectNode()
                .put("action", "search")
                .put("query", "axum"), ctx);
        assertTrue(searchHermes.getOutput().contains("hermes/"), searchHermes.getOutput());

        ToolResult searchAgy = tool.execute(om.createObjectNode()
                .put("action", "search")
                .put("query", "graph-matrix runs on 8096"), ctx);
        assertTrue(searchAgy.getOutput().contains("agy/"), searchAgy.getOutput());

        // 4. recall with include_harnesses=true fuses external harness matches
        ToolResult recall = tool.execute(om.createObjectNode()
                .put("action", "recall")
                .put("query", "CUDA 13.1 compile")
                .put("include_harnesses", true), ctx);
        assertFalse(recall.isError(), recall.getOutput());
        assertTrue(recall.getOutput().contains("codex/"), recall.getOutput());

        // 5. import_harness pulls a Hermes memory into Kompile's project typed memory
        ObjectNode importReq = om.createObjectNode()
                .put("action", "import_harness")
                .put("harness", "hermes")
                .put("file", "memories/USER.md")
                .put("memoryType", "user")
                .put("scope", "project");
        ToolResult imported = tool.execute(importReq, ctx);
        assertFalse(imported.isError(), imported.getOutput());
        Path kompileIndex = project.resolve(".kompile/memory/MEMORY.md");
        assertTrue(Files.exists(kompileIndex), "import_harness should create Kompile project MEMORY.md");
        assertTrue(Files.readString(kompileIndex).contains("hermes-memories-USER"));

        // 6. semanticWatchDirs includes lightweight Hermes, Claude, Codex, and Agy knowledge dirs (not brain)
        List<Path> watchDirs = discovery.semanticWatchDirs(project);
        assertTrue(watchDirs.contains(hermesMem));
        assertTrue(watchDirs.contains(claudeProjectMem));
        assertTrue(watchDirs.contains(codexMemories));
        assertTrue(watchDirs.contains(agyKnowledge));
        assertFalse(watchDirs.stream().anyMatch(p -> p.toString().contains("brain")),
                "semanticWatchDirs must not scan unbounded brain conversation trees");
    }

    @Test
    void respectsEnvHomeOverridesForHermesClaudeCodexAndAgy() throws Exception {
        Path fakeHome = Files.createDirectories(tempRoot.resolve("empty-home"));
        Path customHermes = Files.createDirectories(tempRoot.resolve("custom-hermes/memories"));
        Path customCodex = Files.createDirectories(tempRoot.resolve("custom-codex/memories"));
        Path customClaude = Files.createDirectories(tempRoot.resolve("custom-claude"));
        Path customAgy = Files.createDirectories(tempRoot.resolve("custom-agy/knowledge"));
        Path project = Files.createDirectories(tempRoot.resolve("proj"));

        Files.writeString(customHermes.resolve("MEMORY.md"), "Custom HERMES_HOME note\n");
        Files.writeString(customCodex.resolve("MEMORY.md"), "Custom CODEX_HOME note\n");
        Files.writeString(customClaude.resolve("CLAUDE.md"), "Custom CLAUDE_CONFIG_DIR note\n");
        Files.writeString(customAgy.resolve("ki.md"), "Custom AGY_HOME note\n");

        ExternalHarnessMemoryDiscovery discovery = new ExternalHarnessMemoryDiscovery(
                fakeHome,
                null,
                Map.of(
                        "HERMES_HOME", tempRoot.resolve("custom-hermes").toString(),
                        "CODEX_HOME", tempRoot.resolve("custom-codex").toString(),
                        "CLAUDE_CONFIG_DIR", customClaude.toString(),
                        "AGY_HOME", tempRoot.resolve("custom-agy").toString()
                ));

        assertEquals(1, discovery.discoverHarness(project, "hermes").files().size());
        assertEquals(1, discovery.discoverHarness(project, "codex").files().size());
        assertEquals(1, discovery.discoverHarness(project, "claude").files().size());
        assertEquals(1, discovery.discoverHarness(project, "antigravity").files().size());
    }
}
