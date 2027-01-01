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

package ai.kompile.cli.common.chat.sources.adapters;

import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.RichTurn;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.SessionLiveState;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class ClaudeCodeAdapterTest {

    @TempDir
    Path tempDir;

    @Test
    void honorsClaudeConfigDirectoryWithoutChangingTheDefault() {
        Path home = tempDir.resolve("home");
        assertEquals(home.resolve(".claude"), ClaudeCodeAdapter.configDirectory(Map.of(), home));
        assertEquals(home.resolve(".claude"),
                ClaudeCodeAdapter.configDirectory(Map.of("CLAUDE_CONFIG_DIR", " "), home));
        Path custom = tempDir.resolve("claude-account");
        assertEquals(custom, ClaudeCodeAdapter.configDirectory(
                Map.of("CLAUDE_CONFIG_DIR", custom.toString()), home));
    }

    @Test
    void nativeLookupDoesNotParseTranscriptsOrChooseAnAmbiguousCopy() throws Exception {
        Path projects = tempDir.resolve("projects");
        Path nativeFile = Files.createDirectories(projects.resolve("long-hashed-project"))
                .resolve("native-id.jsonl");
        Files.writeString(nativeFile, "not JSON: live file may have an unfinished record");
        ClaudeCodeAdapter adapter = new TestClaudeCodeAdapter(projects);
        assertEquals(nativeFile, adapter.nativeTranscriptFile("native-id").orElseThrow());
        assertTrue(adapter.nativeTranscriptFile("missing").isEmpty());
        assertTrue(adapter.nativeTranscriptFile("../native-id").isEmpty());
        Path duplicate = Files.createDirectories(projects.resolve("other-project"));
        Files.copy(nativeFile, duplicate.resolve(nativeFile.getFileName()));
        assertTrue(adapter.nativeTranscriptFile("native-id").isEmpty());
    }

    @Test
    void resolvesHumanReadableSlugToCanonicalSessionId() throws Exception {
        Path projects = tempDir.resolve("projects");
        Path project = projects.resolve("-tmp-project");
        Files.createDirectories(project);
        Files.writeString(project.resolve("consolidate-dsp-dispatch-state-machine.jsonl"), """
                {"type":"permission-mode","permissionMode":"bypassPermissions","sessionId":"8367e592-9ed2-4c55-ae22-9418bb72532c"}
                {"type":"user","message":{"role":"user","content":"Investigate DSP dispatch state machine"},"cwd":"/work/project","sessionId":"8367e592-9ed2-4c55-ae22-9418bb72532c"}
                {"type":"assistant","message":{"role":"assistant","content":"I found the state transition issue."},"cwd":"/work/project","sessionId":"8367e592-9ed2-4c55-ae22-9418bb72532c","slug":"consolidate-dsp-dispatch-state-machine"}
                """, StandardCharsets.UTF_8);

        ClaudeCodeAdapter adapter = new TestClaudeCodeAdapter(projects);

        List<ChatSessionSummary> summaries = adapter.list();
        assertEquals(1, summaries.size());
        assertEquals("8367e592-9ed2-4c55-ae22-9418bb72532c", summaries.get(0).sessionId());
        assertEquals("consolidate-dsp-dispatch-state-machine", summaries.get(0).title());
        assertEquals("/work/project", summaries.get(0).workingDirectory());

        List<ChatTurn> turns = adapter.readTurns("consolidate-dsp-dispatch-state-machine");
        assertEquals(2, turns.size());
        assertEquals("Investigate DSP dispatch state machine", turns.get(0).content());

        assertTrue(adapter.resolveWorkingDirectory("8367e592-9ed2-4c55-ae22-9418bb72532c").isPresent());
        assertEquals(Path.of("/work/project"),
                adapter.resolveWorkingDirectory("consolidate-dsp-dispatch-state-machine").orElseThrow());
    }

    @Test
    void resolvesCustomTitleToCanonicalSessionId() throws Exception {
        Path projects = tempDir.resolve("projects");
        Path project = projects.resolve("-tmp-project");
        Files.createDirectories(project);
        Files.writeString(project.resolve("9d0cbc43-189a-485c-b630-c5221f6d49d5.jsonl"), """
                {"type":"permission-mode","permissionMode":"bypassPermissions","sessionId":"9d0cbc43-189a-485c-b630-c5221f6d49d5"}
                {"type":"user","message":{"role":"user","content":"Consolidate the DSP dispatch state machine"},"cwd":"/work/project","sessionId":"9d0cbc43-189a-485c-b630-c5221f6d49d5"}
                {"type":"assistant","message":{"role":"assistant","content":"I mapped the dispatch states."},"cwd":"/work/project","sessionId":"9d0cbc43-189a-485c-b630-c5221f6d49d5"}
                {"type":"custom-title","customTitle":"consolidate-dsp-dispatch-state-machine","sessionId":"9d0cbc43-189a-485c-b630-c5221f6d49d5"}
                {"type":"agent-name","agentName":"consolidate-dsp-dispatch-state-machine","sessionId":"9d0cbc43-189a-485c-b630-c5221f6d49d5"}
                """, StandardCharsets.UTF_8);

        ClaudeCodeAdapter adapter = new TestClaudeCodeAdapter(projects);

        List<ChatSessionSummary> summaries = adapter.list();
        assertEquals(1, summaries.size());
        assertEquals("9d0cbc43-189a-485c-b630-c5221f6d49d5", summaries.get(0).sessionId());
        assertEquals("consolidate-dsp-dispatch-state-machine", summaries.get(0).title());

        List<ChatTurn> turns = adapter.readTurns("consolidate-dsp-dispatch-state-machine");
        assertEquals(2, turns.size());
        assertEquals("Consolidate the DSP dispatch state machine", turns.get(0).content());

        assertEquals(Path.of("/work/project"),
                adapter.resolveWorkingDirectory("consolidate-dsp-dispatch-state-machine").orElseThrow());
    }

    @Test
    void preservesRawContentBlocksForToolUseAndToolResult() throws Exception {
        Path projects = tempDir.resolve("projects");
        Path project = projects.resolve("-tmp-project");
        Files.createDirectories(project);

        // Simulate a real Claude Code session with tool_use and tool_result blocks
        String assistantWithToolUse = """
                {"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"Let me check that file."},{"type":"tool_use","id":"toolu_abc123","name":"Read","input":{"file_path":"/tmp/test.txt"}}]},"sessionId":"test-session","cwd":"/tmp"}""";
        String toolResultUser = """
                {"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_abc123","content":[{"type":"text","text":"file contents here"}]}]},"sessionId":"test-session","cwd":"/tmp"}""";
        String plainUser = """
                {"type":"user","message":{"role":"user","content":"Check the file"},"sessionId":"test-session","cwd":"/tmp"}""";
        String plainAssistant = """
                {"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"Done."}]},"sessionId":"test-session","cwd":"/tmp"}""";

        Files.writeString(project.resolve("test-session.jsonl"),
                plainUser + "\n" + assistantWithToolUse + "\n" + toolResultUser + "\n" + plainAssistant + "\n",
                StandardCharsets.UTF_8);

        ClaudeCodeAdapter adapter = new TestClaudeCodeAdapter(projects);
        List<ChatTurn> turns = adapter.readTurns("test-session");

        assertEquals(4, turns.size());

        // Plain user message: no raw blocks
        assertNull(turns.get(0).rawContentBlocks(), "plain user should have null rawContentBlocks");

        // Assistant with tool_use: raw blocks preserved
        ArrayNode assistantBlocks = turns.get(1).rawContentBlocks();
        assertNotNull(assistantBlocks, "assistant with tool_use should have rawContentBlocks");
        assertEquals(2, assistantBlocks.size());
        assertEquals("text", assistantBlocks.get(0).get("type").asText());
        assertEquals("tool_use", assistantBlocks.get(1).get("type").asText());
        assertEquals("Read", assistantBlocks.get(1).get("name").asText());
        assertEquals("toolu_abc123", assistantBlocks.get(1).get("id").asText());

        // Tool result user message: raw blocks preserved
        ArrayNode toolResultBlocks = turns.get(2).rawContentBlocks();
        assertNotNull(toolResultBlocks, "tool_result user should have rawContentBlocks");
        assertEquals(1, toolResultBlocks.size());
        assertEquals("tool_result", toolResultBlocks.get(0).get("type").asText());
        assertEquals("toolu_abc123", toolResultBlocks.get(0).get("tool_use_id").asText());

        // Plain assistant: no raw blocks (no structured content)
        assertNull(turns.get(3).rawContentBlocks(), "plain assistant should have null rawContentBlocks");

        // Verify flattened content is still available for all turns
        assertTrue(turns.get(1).content().contains("[tool:Read]"));
        assertTrue(turns.get(2).content().contains("[tool-result]"));
    }

    @Test
    void derivesTitleAndTimestampFromRealMessageFields() throws Exception {
        Path projects = tempDir.resolve("projects");
        Path project = projects.resolve("-tmp-project");
        Files.createDirectories(project);
        Files.writeString(project.resolve("timestamped-session.jsonl"), """
                {"type":"user","message":{"role":"user","content":"Add Claude Code transcript imports"},"timestamp":"2026-07-10T10:15:30Z","cwd":"/work/project","sessionId":"timestamped-session"}
                {"type":"assistant","message":{"role":"assistant","content":"I will inspect the adapter."},"timestamp":"2026-07-10T10:15:31Z","cwd":"/work/project","sessionId":"timestamped-session"}
                """, StandardCharsets.UTF_8);

        ClaudeCodeAdapter adapter = new TestClaudeCodeAdapter(projects);

        ChatSessionSummary summary = adapter.list().get(0);
        assertEquals("Add Claude Code transcript imports", summary.title());
        assertEquals("Add Claude Code transcript imports", adapter.resolveTitle("timestamped-session"));

        List<ChatTurn> turns = adapter.readTurns("timestamped-session");
        assertEquals(Instant.parse("2026-07-10T10:15:30Z"), turns.get(0).timestamp());
        assertEquals(Instant.parse("2026-07-10T10:15:31Z"), turns.get(1).timestamp());
    }

    @Test
    void listHonorsLimitBeforeParsingSessionSummaries() throws Exception {
        Path projects = tempDir.resolve("projects");
        Path project = projects.resolve("-tmp-project");
        Files.createDirectories(project);

        for (int i = 1; i <= 3; i++) {
            Path file = project.resolve("session-" + i + ".jsonl");
            Files.writeString(file, """
                    {"type":"user","message":{"role":"user","content":"Session %d"},"sessionId":"session-%d"}
                    """.formatted(i, i), StandardCharsets.UTF_8);
            Files.setLastModifiedTime(file, FileTime.fromMillis(1_000L * i));
        }

        ClaudeCodeAdapter adapter = new TestClaudeCodeAdapter(projects);
        List<ChatSessionSummary> summaries = adapter.list(2);

        assertEquals(2, summaries.size());
        assertEquals("session-3", summaries.get(0).sessionId());
        assertEquals("session-2", summaries.get(1).sessionId());
        assertTrue(adapter.list(0).isEmpty());
    }

    @Test
    void deduplicatesRootTranscriptsWithTheSameCanonicalSessionId() throws Exception {
        Path projects = tempDir.resolve("projects");
        Path firstProject = projects.resolve("-work-first");
        Path secondProject = projects.resolve("-work-second");
        Files.createDirectories(firstProject);
        Files.createDirectories(secondProject);

        String sessionId = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
        Path first = firstProject.resolve("first-copy.jsonl");
        Path second = secondProject.resolve("second-copy.jsonl");
        Files.writeString(first, """
                {"type":"user","message":{"role":"user","content":"First copy"},"sessionId":"%s"}
                """.formatted(sessionId), StandardCharsets.UTF_8);
        Files.writeString(second, """
                {"type":"user","message":{"role":"user","content":"Second copy"},"sessionId":"%s"}
                """.formatted(sessionId), StandardCharsets.UTF_8);
        Files.setLastModifiedTime(first, FileTime.fromMillis(1_000L));
        Files.setLastModifiedTime(second, FileTime.fromMillis(2_000L));

        ClaudeCodeAdapter adapter = new TestClaudeCodeAdapter(projects);
        List<ChatSessionSummary> summaries = adapter.list();

        assertEquals(1, summaries.size());
        assertEquals(sessionId, summaries.get(0).sessionId());
        assertEquals(1, adapter.discover().sessionCount());
    }

    @Test
    void usesNativeIndexTitleAndExcludesSidechainsAndNestedSubagents() throws Exception {
        Path projects = tempDir.resolve("projects");
        Path project = projects.resolve("-tmp-project");
        Path subagents = project.resolve("subagents");
        Files.createDirectories(subagents);

        String rootId = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
        String sidechainId = "11111111-2222-3333-4444-555555555555";
        String unindexedSidechainId = "66666666-7777-8888-9999-000000000000";
        Path rootFile = project.resolve(rootId + ".jsonl");
        Path sidechainFile = project.resolve(sidechainId + ".jsonl");
        Path unindexedSidechainFile = project.resolve(unindexedSidechainId + ".jsonl");

        Files.writeString(rootFile, """
                {"type":"user","message":{"role":"user","content":"Raw JSONL prompt"},"cwd":"/work/project","sessionId":"%s"}
                """.formatted(rootId), StandardCharsets.UTF_8);
        Files.writeString(sidechainFile, """
                {"type":"user","message":{"role":"user","content":"Sidechain prompt"},"cwd":"/work/project","sessionId":"%s"}
                """.formatted(sidechainId), StandardCharsets.UTF_8);
        Files.writeString(unindexedSidechainFile, """
                {"type":"user","message":{"role":"user","content":"Unindexed sidechain prompt"},"cwd":"/work/project","sessionId":"%s","isSidechain":true}
                """.formatted(unindexedSidechainId), StandardCharsets.UTF_8);
        Files.writeString(subagents.resolve("agent-child.jsonl"), """
                {"type":"user","message":{"role":"user","content":"Nested subagent prompt"},"sessionId":"agent-child"}
                """, StandardCharsets.UTF_8);

        Files.writeString(project.resolve("sessions-index.json"), """
                {
                  "version": 1,
                  "entries": [
                    {
                      "sessionId": "%s",
                      "fullPath": "%s",
                      "firstPrompt": "Native Claude picker title",
                      "summary": "Generated summary",
                      "messageCount": 9,
                      "modified": "2026-07-14T01:02:03Z",
                      "projectPath": "/work/project",
                      "isSidechain": false
                    },
                    {
                      "sessionId": "%s",
                      "fullPath": "%s",
                      "firstPrompt": "Sidechain picker title",
                      "messageCount": 2,
                      "projectPath": "/work/project",
                      "isSidechain": true
                    }
                  ]
                }
                """.formatted(
                        rootId,
                        rootFile.toAbsolutePath(),
                        sidechainId,
                        sidechainFile.toAbsolutePath()),
                StandardCharsets.UTF_8);

        ClaudeCodeAdapter adapter = new TestClaudeCodeAdapter(projects);

        List<ChatSessionSummary> summaries = adapter.list();
        assertEquals(1, summaries.size());
        assertEquals(rootId, summaries.get(0).sessionId());
        assertEquals("Generated summary", summaries.get(0).title());
        assertEquals(9, summaries.get(0).messageCount());
        assertEquals("/work/project", summaries.get(0).workingDirectory());
        assertEquals(1, adapter.discover().sessionCount());
        assertTrue(adapter.readTurns("agent-child").isEmpty());
        assertTrue(adapter.readTurns(unindexedSidechainId).isEmpty());
    }

    @Test
    void matchesNativePickerTitlesAndExcludesPrintModeTaskSessions() throws Exception {
        Path projects = tempDir.resolve("projects");
        Path project = projects.resolve("-work-project");
        Files.createDirectories(project);

        String aiTitleId = "aaaaaaaa-1111-2222-3333-444444444444";
        String lastPromptId = "bbbbbbbb-1111-2222-3333-444444444444";
        String taskId = "cccccccc-1111-2222-3333-444444444444";
        String standaloneId = "dddddddd-1111-2222-3333-444444444444";

        StringBuilder aiTitleTranscript = new StringBuilder()
                .append("{\"type\":\"user\",\"message\":{\"role\":\"user\",\"content\":\"Raw injected prompt\"},")
                .append("\"cwd\":\"/work/project\",\"sessionId\":\"").append(aiTitleId).append("\"}\n");
        for (int i = 0; i < 40; i++) {
            aiTitleTranscript.append("{\"type\":\"assistant\",\"message\":{\"role\":\"assistant\",")
                    .append("\"content\":\"progress ").append(i).append("\"},\"sessionId\":\"")
                    .append(aiTitleId).append("\"}\n");
        }
        aiTitleTranscript.append("{\"type\":\"ai-title\",\"aiTitle\":\"Native generated title\",")
                .append("\"sessionId\":\"").append(aiTitleId).append("\"}\n");
        Files.writeString(project.resolve(aiTitleId + ".jsonl"),
                aiTitleTranscript, StandardCharsets.UTF_8);

        StringBuilder lastPromptTranscript = new StringBuilder()
                .append("{\"type\":\"user\",\"message\":{\"role\":\"user\",\"content\":\"# AGENTS.md injected prompt\"},")
                .append("\"cwd\":\"/work/project\",\"sessionId\":\"").append(lastPromptId).append("\"}\n");
        for (int i = 0; i < 40; i++) {
            lastPromptTranscript.append("{\"type\":\"assistant\",\"message\":{\"role\":\"assistant\",")
                    .append("\"content\":\"progress ").append(i).append("\"},\"sessionId\":\"")
                    .append(lastPromptId).append("\"}\n");
        }
        lastPromptTranscript.append("{\"type\":\"last-prompt\",\"lastPrompt\":\"Continue\",")
                .append("\"sessionId\":\"").append(lastPromptId).append("\"}\n");
        Files.writeString(project.resolve(lastPromptId + ".jsonl"),
                lastPromptTranscript, StandardCharsets.UTF_8);

        Files.writeString(project.resolve(taskId + ".jsonl"), """
                {"type":"ai-title","aiTitle":"Delegated task title","sessionId":"%s"}
                {"type":"queue-operation","operation":"enqueue","sessionId":"%s","content":"READ-ONLY investigation"}
                {"type":"user","message":{"role":"user","content":"READ-ONLY investigation"},"cwd":"/work/project","sessionId":"%s"}
                """.formatted(taskId, taskId, taskId), StandardCharsets.UTF_8);
        Files.writeString(project.resolve(standaloneId + ".jsonl"), """
                {"type":"user","message":{"role":"user","content":"Standalone visual smoke"},"cwd":"/work/project","sessionId":"%s"}
                {"type":"assistant","message":{"role":"assistant","content":"VISUAL-OK"},"cwd":"/work/project","sessionId":"%s"}
                """.formatted(standaloneId, standaloneId), StandardCharsets.UTF_8);

        Files.writeString(project.resolve("sessions-index.json"), """
                {
                  "version": 1,
                  "entries": [{
                    "sessionId": "%s",
                    "fullPath": "%s",
                    "firstPrompt": "Raw injected prompt",
                    "summary": "Stale indexed summary",
                    "projectPath": "/work/project",
                    "isSidechain": false
                  }],
                  "%s": {
                    "id": "%s",
                    "summary": "# AGENTS.md injected prompt",
                    "projectPath": "/work/project"
                  }
                }
                """.formatted(
                        aiTitleId,
                        project.resolve(aiTitleId + ".jsonl").toAbsolutePath(),
                        lastPromptId,
                        lastPromptId),
                StandardCharsets.UTF_8);

        Files.writeString(tempDir.resolve("history.jsonl"), """
                {"display":"Later interactive prompt","project":"/work/project","sessionId":"%s"}
                {"display":"Continue","project":"/work/project","sessionId":"%s"}
                """.formatted(aiTitleId, lastPromptId), StandardCharsets.UTF_8);

        ClaudeCodeAdapter adapter = new TestClaudeCodeAdapter(projects);
        List<ChatSessionSummary> summaries = adapter.list(Path.of("/work/project"));

        assertEquals(3, summaries.size());
        assertEquals("Native generated title", summaries.stream()
                .filter(summary -> aiTitleId.equals(summary.sessionId()))
                .findFirst().orElseThrow().title());
        assertEquals("Continue", summaries.stream()
                .filter(summary -> lastPromptId.equals(summary.sessionId()))
                .findFirst().orElseThrow().title());
        assertEquals("Standalone visual smoke", summaries.stream()
                .filter(summary -> standaloneId.equals(summary.sessionId()))
                .findFirst().orElseThrow().title());
        assertTrue(summaries.stream().noneMatch(summary -> taskId.equals(summary.sessionId())));
    }

    @Test
    void keepsModernQueuedSessionsWithKompileEntrypointOrAssistantReplyWhenAbsentFromHistory() throws Exception {
        Path projects = tempDir.resolve("projects");
        Path project = projects.resolve("-work-project");
        Files.createDirectories(project);

        String kompileChatId = "11111111-2222-3333-4444-555555555555";
        String sdkChatId = "22222222-2222-3333-4444-555555555555";
        String abandonedTaskId = "33333333-2222-3333-4444-555555555555";

        Files.writeString(project.resolve(kompileChatId + ".jsonl"), """
                {"type":"ai-title","aiTitle":"Kompile Claude Chat","sessionId":"%s"}
                {"type":"queue-operation","operation":"enqueue","sessionId":"%s","content":"Fix resume"}
                {"type":"queue-operation","operation":"dequeue","sessionId":"%s"}
                {"type":"user","message":{"role":"user","content":"Fix resume"},"entrypoint":"kompile","cwd":"/work/project","sessionId":"%s"}
                {"type":"assistant","message":{"role":"assistant","content":"Done."},"cwd":"/work/project","sessionId":"%s"}
                """.formatted(kompileChatId, kompileChatId, kompileChatId, kompileChatId, kompileChatId),
                StandardCharsets.UTF_8);

        Files.writeString(project.resolve(sdkChatId + ".jsonl"), """
                {"type":"queue-operation","operation":"enqueue","sessionId":"%s","content":"SDK prompt"}
                {"type":"user","message":{"role":"user","content":"SDK prompt"},"entrypoint":"sdk-cli","cwd":"/work/project","sessionId":"%s"}
                """.formatted(sdkChatId, sdkChatId), StandardCharsets.UTF_8);

        Files.writeString(project.resolve(abandonedTaskId + ".jsonl"), """
                {"type":"queue-operation","operation":"enqueue","sessionId":"%s","content":"One-shot task stub"}
                {"type":"user","message":{"role":"user","content":"One-shot task stub"},"cwd":"/work/project","sessionId":"%s"}
                """.formatted(abandonedTaskId, abandonedTaskId), StandardCharsets.UTF_8);

        // Simulate real-world ~/.claude/history.jsonl that exists (e.g. from /login) without listing these sessions.
        Files.writeString(tempDir.resolve("history.jsonl"),
                "{\"display\":\"/login\",\"project\":\"/work/project\",\"sessionId\":\"other-login\"}\n",
                StandardCharsets.UTF_8);

        ClaudeCodeAdapter adapter = new TestClaudeCodeAdapter(projects);
        List<ChatSessionSummary> summaries = adapter.list(Path.of("/work/project"));
        List<String> ids = summaries.stream().map(ChatSessionSummary::sessionId).toList();

        assertTrue(ids.contains(kompileChatId), "Kompile-entrypoint Claude chat must not be dropped");
        assertTrue(ids.contains(sdkChatId), "SDK Claude chat must not be dropped");
        assertFalse(ids.contains(abandonedTaskId), "Unattended queued task without assistant reply stays excluded");
    }

    @Test
    void projectScopedListEnumeratesOnlyMatchingClaudeProjectDirectories() throws Exception {
        Path projects = tempDir.resolve("projects");
        Path matching = projects.resolve("-work-project");
        Path nestedProject = projects.resolve("-work-project-child");
        Path unrelated = projects.resolve("-other-project");
        Files.createDirectories(matching);
        Files.createDirectories(nestedProject);
        Files.createDirectories(unrelated);

        Files.writeString(matching.resolve("matching.jsonl"), """
                {"type":"user","message":{"role":"user","content":"Matching project"},"cwd":"/work/project","sessionId":"matching"}
                """, StandardCharsets.UTF_8);
        Files.writeString(nestedProject.resolve("nested.jsonl"), """
                {"type":"user","message":{"role":"user","content":"Nested project"},"cwd":"/work/project/child","sessionId":"nested"}
                """, StandardCharsets.UTF_8);
        Files.writeString(unrelated.resolve("unrelated.jsonl"), """
                {"type":"user","message":{"role":"user","content":"Unrelated project"},"cwd":"/other/project","sessionId":"unrelated"}
                """, StandardCharsets.UTF_8);

        ClaudeCodeAdapter adapter = new TestClaudeCodeAdapter(projects);

        List<ChatSessionSummary> summaries = adapter.list(Path.of("/work/project"));
        assertEquals(1, summaries.size());
        assertEquals("matching", summaries.get(0).sessionId());
        assertEquals("Matching project", summaries.get(0).title());
        assertEquals(-1, summaries.get(0).messageCount());
    }

    @Test
    void encodesWindowsDriveSeparatorLikeClaudeProjectDirectories() {
        assertEquals("C--work-project",
                ClaudeCodeAdapter.encodeProjectDirectory("C:\\work\\project"));
    }

    @Test
    void directUuidLookupDoesNotEnumerateOrParseUnrelatedTranscripts() throws Exception {
        Path projects = tempDir.resolve("projects");
        Path project = projects.resolve("-work-project");
        Files.createDirectories(project);
        String sessionId = "aaaaaaaa-1111-2222-3333-bbbbbbbbbbbb";
        Files.writeString(project.resolve(sessionId + ".jsonl"), """
                {"type":"user","message":{"role":"user","content":"Direct session"},"cwd":"/work/project","sessionId":"%s"}
                """.formatted(sessionId), StandardCharsets.UTF_8);

        ClaudeCodeAdapter adapter = new TestClaudeCodeAdapter(projects) {
            @Override
            protected List<Path> listRootSessionFiles(Path root) {
                throw new AssertionError("direct UUID lookup must not enumerate every transcript");
            }
        };

        assertEquals("Direct session", adapter.readTurns(sessionId).get(0).content());
    }

    @Test
    void indexWithoutSidechainFieldStillChecksBoundedTranscriptHeader() throws Exception {
        Path projects = tempDir.resolve("projects");
        Path project = projects.resolve("-work-project");
        Files.createDirectories(project);

        String sessionId = "aaaaaaaa-1111-2222-3333-bbbbbbbbbbbb";
        Path session = project.resolve(sessionId + ".jsonl");
        Files.writeString(session, """
                {"type":"user","message":{"role":"user","content":"Sidechain"},"cwd":"/work/project","sessionId":"%s","isSidechain":true}
                """.formatted(sessionId), StandardCharsets.UTF_8);
        Files.writeString(project.resolve("sessions-index.json"), """
                {"version":1,"entries":[{
                  "sessionId":"%s",
                  "fullPath":"%s",
                  "firstPrompt":"Indexed title",
                  "messageCount":1,
                  "projectPath":"/work/project"
                }]}
                """.formatted(sessionId, session.toAbsolutePath()), StandardCharsets.UTF_8);

        ClaudeCodeAdapter adapter = new TestClaudeCodeAdapter(projects);

        assertTrue(adapter.list().isEmpty());
    }

    @Test
    void fusesClaudeDesktopLocalSessionsWithCliProjectsAndReadsTurns() throws Exception {
        Path projectDir = Files.createDirectories(tempDir.resolve("repo-alpha"));
        Path cliProjects = tempDir.resolve("projects");
        Path encodedProject = Files.createDirectories(
                cliProjects.resolve(ClaudeCodeAdapter.encodeProjectDirectory(projectDir.toString())));
        Files.writeString(encodedProject.resolve("cli-session-1.jsonl"), """
                {"type":"user","message":{"role":"user","content":"CLI question"},"cwd":"%s","sessionId":"cli-session-1"}
                """.formatted(projectDir.toString().replace("\\", "\\\\")), StandardCharsets.UTF_8);

        Path desktopRoot = Files.createDirectories(tempDir.resolve("claude-desktop/local-agent-mode-sessions/acct/org"));
        Files.writeString(desktopRoot.resolve("local_desk-2.json"), """
                {
                  "sessionId": "desk-session-2",
                  "title": "Desktop Cowork Refactor",
                  "userSelectedFolders": ["%s"],
                  "lastActivityAt": 1780000000000
                }
                """.formatted(projectDir.toString().replace("\\", "\\\\")), StandardCharsets.UTF_8);
        Path auditDir = Files.createDirectories(desktopRoot.resolve("local_desk-2"));
        Files.writeString(auditDir.resolve("audit.jsonl"), """
                {"type":"user","message":{"role":"user","content":"Refactor auth flow"}}
                {"type":"assistant","message":{"role":"assistant","content":"Done refactoring"}}
                """, StandardCharsets.UTF_8);
        // Duplicate referencing cli-session-1 must deduplicate cleanly
        Files.writeString(desktopRoot.resolve("local_dup.json"), """
                {
                  "cliSessionId": "cli-session-1",
                  "title": "Duplicate Desktop Mirror",
                  "cwd": "%s",
                  "lastActivityAt": 1770000000000
                }
                """.formatted(projectDir.toString().replace("\\", "\\\\")), StandardCharsets.UTF_8);

        ClaudeCodeAdapter adapter = new TestClaudeCodeAdapter(cliProjects) {
            @Override
            protected List<Path> desktopSessionRoots() {
                return List.of(tempDir.resolve("claude-desktop/local-agent-mode-sessions"));
            }
        };

        assertEquals("Claude", adapter.displayName());
        List<ChatSessionSummary> matched = adapter.list(projectDir);
        assertEquals(2, matched.size(), "Expected CLI + Desktop sessions deduplicated: " + matched);
        assertTrue(matched.stream().anyMatch(s -> "cli-session-1".equals(s.sessionId())));
        assertTrue(matched.stream().anyMatch(s -> "desk-session-2".equals(s.sessionId())
                && "Desktop Cowork Refactor".equals(s.title())));

        assertEquals(Optional.of(projectDir.toAbsolutePath().normalize()),
                adapter.resolveWorkingDirectory("desk-session-2").map(p -> p.toAbsolutePath().normalize()));
        List<ChatTurn> turns = adapter.readTurns("desk-session-2");
        assertEquals(2, turns.size());
        assertEquals("Refactor auth flow", turns.get(0).content());
        assertEquals("Done refactoring", turns.get(1).content());
    }

    @Test
    void readRichTurnsPreservesThinkingAndToolUseAndDetectsLivePidSession() throws Exception {
        Path claudeHome = Files.createDirectories(tempDir.resolve("claude-home"));
        Path projects = Files.createDirectories(claudeHome.resolve("projects"));
        Path project = Files.createDirectories(projects.resolve("-work-project"));
        Path sessionsDir = Files.createDirectories(claudeHome.resolve("sessions"));

        String sessionId = "99999999-1111-2222-3333-444444444444";
        Path jsonl = project.resolve(sessionId + ".jsonl");
        Files.writeString(jsonl, """
                {"type":"user","message":{"role":"user","content":"Check pom.xml"},"cwd":"/work/project","sessionId":"%s"}
                {"type":"assistant","message":{"role":"assistant","content":[{"type":"thinking","thinking":"Reading the maven file first"},{"type":"tool_use","id":"tu-1","name":"Read","input":{"file_path":"pom.xml"}}]},"sessionId":"%s"}
                {"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"tu-1","content":"<project>ok</project>","is_error":false}]},"sessionId":"%s"}
                {"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"The pom looks clean."}]},"sessionId":"%s"}
                """.formatted(sessionId, sessionId, sessionId, sessionId), StandardCharsets.UTF_8);
        // Backdate JSONL mtime so active detection proves live PID matching.
        Files.setLastModifiedTime(jsonl, FileTime.from(Instant.now().minusSeconds(120)));

        long currentPid = ProcessHandle.current().pid();
        Files.writeString(sessionsDir.resolve(currentPid + ".json"),
                "{\"pid\":" + currentPid + ",\"sessionId\":\"" + sessionId + "\"}",
                StandardCharsets.UTF_8);

        ClaudeCodeAdapter adapter = new TestClaudeCodeAdapter(projects);
        SessionLiveState live = adapter.sessionLiveState(sessionId).orElseThrow();
        assertTrue(live.active(), "live PID file in sessions/<pid>.json must mark Claude session active");
        assertEquals("Claude session active", live.activeReason());

        List<RichTurn> turns = adapter.readRichTurns(sessionId);
        assertEquals(2, turns.size());
        assertEquals("user", turns.get(0).role());
        assertEquals("Check pom.xml", turns.get(0).content());

        RichTurn assistant = turns.get(1);
        assertEquals("assistant", assistant.role());
        assertEquals("The pom looks clean.", assistant.content());
        assertEquals("Reading the maven file first", assistant.thinking());
        assertEquals(1, assistant.toolUses().size());
        assertEquals("tu-1", assistant.toolUses().get(0).callId());
        assertEquals("Read", assistant.toolUses().get(0).toolName());
        assertEquals("completed", assistant.toolUses().get(0).status());
        assertEquals(Boolean.TRUE, assistant.toolUses().get(0).ok());
        assertEquals("<project>ok</project>", assistant.toolUses().get(0).detail().preview());
    }

    @Test
    void readRichTurnsPreservesFullMultilineEditInputAndOutputBeyondLegacy400CharCap() throws Exception {
        Path projects = Files.createDirectories(tempDir.resolve("projects-full-edit"));
        Path project = Files.createDirectories(projects.resolve("-work-edit"));
        String sessionId = "aaaaaaaa-1111-2222-3333-444444444444";
        String longDiff = "line1\n" + "a".repeat(600) + "\ntail_sentinel_text";
        String escaped = longDiff.replace("\n", "\\n");
        Files.writeString(project.resolve(sessionId + ".jsonl"), """
                {"type":"user","message":{"role":"user","content":"Update file"},"cwd":"/work/edit","sessionId":"%s"}
                {"type":"assistant","message":{"role":"assistant","content":[{"type":"tool_use","id":"tu-edit","name":"Edit","input":{"file_path":"src/Main.java","old_string":"old","new_string":"%s"}}]},"sessionId":"%s"}
                {"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"tu-edit","content":"%s","is_error":false}]},"sessionId":"%s"}
                {"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"Done."}]},"sessionId":"%s"}
                """.formatted(sessionId, escaped, sessionId, escaped, sessionId, sessionId), StandardCharsets.UTF_8);

        ClaudeCodeAdapter adapter = new TestClaudeCodeAdapter(projects);
        List<RichTurn> turns = adapter.readRichTurns(sessionId);
        assertEquals(2, turns.size());
        var edit = turns.get(1).toolUses().get(0);
        assertTrue(edit.input().contains("tail_sentinel_text"), "edit input should not be truncated at 220 chars");
        assertTrue(edit.detail().preview().contains("tail_sentinel_text"), "edit output should not be truncated at 360 chars");
        assertTrue(edit.detail().preview().contains("\n"), "multiline tool output should preserve newlines");
    }

    @Test
    void discoversClaudeDesktopCodeUuidDescriptorMultiFolderAndNestedSandboxTranscript() throws Exception {
        Path repoOne = Files.createDirectories(tempDir.resolve("repo-one"));
        Path repoTwo = Files.createDirectories(tempDir.resolve("repo-two"));
        Path worktree = Files.createDirectories(tempDir.resolve("worktrees/wt-1"));
        Path cliProjects = Files.createDirectories(tempDir.resolve("projects"));

        String uuidSession = "11111111-2222-3333-4444-555555555555";
        Path codeSessions = Files.createDirectories(
                tempDir.resolve("claude-desktop/claude-code-sessions/acct/org"));
        Files.writeString(codeSessions.resolve(uuidSession + ".json"), """
                {
                  "sessionId": "%s",
                  "title": "Desktop Code Worktree Fix",
                  "originCwd": "%s",
                  "worktreePath": "%s",
                  "userSelectedFolders": ["%s", "%s"],
                  "lastActivityAt": 1785000000000
                }
                """.formatted(
                uuidSession,
                repoOne.toString().replace("\\", "\\\\"),
                worktree.toString().replace("\\", "\\\\"),
                repoOne.toString().replace("\\", "\\\\"),
                repoTwo.toString().replace("\\", "\\\\")), StandardCharsets.UTF_8);

        Path nestedProjects = Files.createDirectories(
                codeSessions.resolve(uuidSession).resolve(".claude").resolve("projects").resolve("-wt-1"));
        Path nestedTranscript = nestedProjects.resolve(uuidSession + ".jsonl");
        Files.writeString(nestedTranscript, """
                {"type":"user","message":{"role":"user","content":"Check worktree build"},"sessionId":"%s"}
                {"type":"assistant","message":{"role":"assistant","content":"Worktree build looks clean."},"sessionId":"%s"}
                """.formatted(uuidSession, uuidSession), StandardCharsets.UTF_8);

        ClaudeCodeAdapter adapter = new TestClaudeCodeAdapter(cliProjects) {
            @Override
            protected List<Path> desktopSessionRoots() {
                return List.of(tempDir.resolve("claude-desktop/claude-code-sessions"));
            }
        };

        List<ChatSessionSummary> repoOneMatches = adapter.list(repoOne);
        assertEquals(1, repoOneMatches.size());
        assertEquals(uuidSession, repoOneMatches.get(0).sessionId());

        List<ChatSessionSummary> repoTwoMatches = adapter.list(repoTwo);
        assertEquals(1, repoTwoMatches.size(), "Multi-folder Desktop session must match second userSelectedFolder too");
        assertEquals(uuidSession, repoTwoMatches.get(0).sessionId());

        assertEquals("Desktop Code Worktree Fix", adapter.resolveTitle(uuidSession));
        assertEquals(Optional.of(nestedTranscript.toAbsolutePath().normalize()),
                adapter.nativeTranscriptFile(uuidSession));
        List<ChatTurn> turns = adapter.readTurns(uuidSession);
        assertEquals(2, turns.size());
        assertEquals("Check worktree build", turns.get(0).content());
        assertEquals("Worktree build looks clean.", turns.get(1).content());
    }

    private static class TestClaudeCodeAdapter extends ClaudeCodeAdapter {
        private final Path root;

        private TestClaudeCodeAdapter(Path root) {
            this.root = root;
        }

        @Override
        protected Path rootDir() {
            return root;
        }
    }
}
