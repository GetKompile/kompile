/*
 *   Copyright 2025 Kompile Inc.
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package ai.kompile.cli.main.mcp;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.SystemPromptManager;
import ai.kompile.cli.main.chat.config.WorkerToolSurface;
import ai.kompile.cli.main.chat.roles.BuiltInRoles;
import ai.kompile.cli.main.chat.tools.DynamicToolManager;
import ai.kompile.cli.main.chat.tools.McpToolAnnotations;
import ai.kompile.cli.main.chat.tools.ToolSchemaOptimizer;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.chat.tools.ToolResultReferenceCache;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.mcp.stdio.AsyncToolExecutor;
import ai.kompile.cli.mcp.stdio.McpStderrLogger;
import ai.kompile.cli.mcp.stdio.StdioTaskTool;
import ai.kompile.cli.mcp.stdio.StdioMultiTaskTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import picocli.CommandLine;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class McpStdioCommandTest {

    @Test
    void memberProgressResultCarriesEachFinishedMemberAndWhoIsStillRunning() {
        String longOutput = "x".repeat(McpStdioCommand.MEMBER_OUTPUT_INLINE_CHARS + 50);
        var update = new AsyncToolExecutor.MonitorUpdate(null, List.of(
                new AsyncToolExecutor.MemberCompletion("api", true, "/logs/bg-multi_task-1.api.log", "api findings"),
                new AsyncToolExecutor.MemberCompletion("ui", false, null, longOutput)),
                List.of("docs"));

        ToolResult result = McpStdioCommand.memberProgressResult("bg-multi_task-1", "multi_task", update);

        assertFalse(result.isError(), "a member report is progress, not a failure of the batch");
        String text = result.getOutput();
        assertTrue(text.contains("member 'api' completed"), text);
        assertTrue(text.contains("api findings"), text);
        assertTrue(text.contains("/logs/bg-multi_task-1.api.log"), text);
        assertTrue(text.contains("member 'ui' FAILED"), text);
        assertTrue(text.contains("[... 50 more chars in the output file]"), text);
        assertFalse(text.contains(longOutput), "oversized output stays in the member's file");
        assertTrue(text.contains("Still running (1): docs."), text);
        assertTrue(text.contains("poll action=monitor task_id=bg-multi_task-1 again"), text);
        assertEquals("api,ui", result.getMetadata().get("finishedMembers"));
        assertEquals("docs", result.getMetadata().get("runningMembers"));
        assertEquals("member_finished", result.getMetadata().get("status"));
    }

    @Test
    void backgroundDispatchForcesMonitorAndSendsOneTerminalNotification(@TempDir Path project) throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        McpStdioCommand command = new McpStdioCommand();
        AsyncToolExecutor executor = prepareToolDispatch(command);
        java.io.ByteArrayOutputStream notifications = new java.io.ByteArrayOutputStream();
        Field out = McpStdioCommand.class.getDeclaredField("outbound");
        out.setAccessible(true);
        McpStdioCommand.Outbound sink = message -> {
            notifications.write((mapper.writeValueAsString(message) + "\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        };
        out.set(command, sink);
        Field om = McpStdioCommand.class.getDeclaredField("om");
        om.setAccessible(true);
        om.set(command, mapper);
        Field logLevel = McpStdioCommand.class.getDeclaredField("logLevel");
        logLevel.setAccessible(true);
        logLevel.set(command, "emergency");
        var owner = new ai.kompile.cli.main.coordination.CoordinationStateManager(project, "mcp-task-owner", mapper);
        owner.registerAgent("MCP tasks", "parent-chat", "kompile", 1, ProcessHandle.current().pid());
        Field coordinator = McpStdioCommand.class.getDeclaredField("coordinator");
        coordinator.setAccessible(true);
        coordinator.set(command, owner);
        Field progress = McpStdioCommand.class.getDeclaredField("progressLogger");
        progress.setAccessible(true);
        progress.set(command, new ai.kompile.cli.mcp.stdio.McpToolProgressLogger(project.resolve("logs")));
        var processes = new ai.kompile.cli.main.chat.tools.BackgroundProcessManager("parent-chat", project);
        var mirror = new ai.kompile.cli.main.chat.SharedProcessMirror(processes, owner, "parent-chat");
        List<String> wakeups = new java.util.concurrent.CopyOnWriteArrayList<>();
        mirror.setMonitorListener((entry, monitor) -> wakeups.add(monitor.processId()));
        mirror.pollOnce();
        var release = new java.util.concurrent.CountDownLatch(1);
        var waiter = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            JsonNode ack = invokeToolCall(command, mapper, delegationTool("task", mapper, args -> {
                try { release.await(); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                return ToolResult.success("done", "private child result", Map.of());
            }), Map.of());
            String acknowledgement = ack.path("result").path("content").get(0).path("text").asText();
            assertTrue(acknowledgement.contains("Monitor"));
            assertFalse(acknowledgement.contains("tail -f"));
            String id = executor.getAllTasks().get(0).taskId();
            mirror.pollOnce();
            assertTrue(mirror.owesWake(), "the parent must stay alive for its monitored MCP task");
            Method poll = McpStdioCommand.class.getDeclaredMethod("executePoll", Map.class);
            poll.setAccessible(true);
            ToolResult denied = (ToolResult) poll.invoke(command, Map.of("task_id", id));
            assertTrue(denied.isError());
            assertTrue(denied.getOutput().contains("action=monitor"));
            assertTrue(((ToolResult) poll.invoke(command, Map.of())).isError(), "ID-free status polling must also be blocked");
            assertTrue(((ToolResult) poll.invoke(command, Map.of("action", "log"))).isError(), "logs are not a polling escape hatch");
            var held = waiter.submit(() -> (ToolResult) poll.invoke(command,
                    Map.of("action", "monitor", "task_id", id)));
            assertFalse(held.isDone());
            assertEquals(0, notifications.size());
            release.countDown();
            ToolResult finished = held.get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(finished.isError());
            assertTrue(finished.getOutput().contains("private child result"));
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
                while (notifications.size() == 0) Thread.sleep(5);
            });
            String wire = notifications.toString(java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(1, wire.lines().count());
            JsonNode notice = mapper.readTree(wire);
            assertEquals("notifications/message", notice.path("method").asText());
            assertEquals("task_completed", notice.path("params").path("data").path("event").asText());
            assertEquals("completed", notice.path("params").path("data").path("status").asText());
            assertFalse(wire.contains("private child result"), "completion must not dump the transcript inline");
            mirror.pollOnce();
            mirror.pollOnce();
            assertEquals(List.of(id), wakeups, "a real Kompile parent must wake exactly once across JVMs");
            assertFalse(mirror.owesWake());
            var published = owner.queryProcesses().stream().filter(entry -> entry.getProcessId().equals(id)).findFirst().orElseThrow();
            assertTrue(Files.readString(Path.of(published.getOutputFile())).contains("private child result"));
        } finally {
            release.countDown();
            waiter.shutdownNow();
            executor.shutdown();
            mirror.close();
            processes.close();
            owner.shutdown();
        }
    }

    @Test
    @ResourceLock("user.home")
    void stdioBoundsDiagnosticOutputOnlyWhenFetchIsAvailable(@TempDir Path home) throws Exception {
        String previousHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        try {
            ObjectMapper mapper = JsonUtils.standardMapper();
            McpStdioCommand command = new McpStdioCommand();
            AsyncToolExecutor executor = prepareToolDispatch(command);
            try {
                ToolResultReferenceCache cache = new ToolResultReferenceCache(16000, 60000);
                Field cacheField = McpStdioCommand.class.getDeclaredField("resultReferenceCache");
                cacheField.setAccessible(true);
                cacheField.set(command, cache);
                String output = "compile failed\n" + "stack frame\n".repeat(4000);
                var task = delegationTool("task", mapper, ignored -> ToolResult.error(output));
                Map<String, McpStdioCommand.ToolDef> tools = new LinkedHashMap<>();
                tools.put("task", task);
                ObjectNode request = mapper.createObjectNode();
                request.put("id", 1).put("method", "tools/call");
                request.putObject("params").put("name", "task").putObject("arguments")
                        .put("background", false);
                Method handle = McpStdioCommand.class.getDeclaredMethod(
                        "handleMessage", JsonNode.class, Map.class, ObjectMapper.class);
                handle.setAccessible(true);

                JsonNode inline = (JsonNode) handle.invoke(command, request, tools, mapper);
                assertTrue(inline.path("result").path("isError").asBoolean());
                assertTrue(inline.path("result").path("content").get(0).path("text").asText().contains(output));
                assertEquals(0, cache.size());

                tools.put("fetch_result", new McpStdioCommand.ToolDef("fetch_result", "fetch",
                        mapper.createObjectNode(), McpToolAnnotations.READ_ONLY,
                        ignored -> ToolResult.success("fetch")));
                JsonNode bounded = (JsonNode) handle.invoke(command, request, tools, mapper);
                assertTrue(bounded.path("result").path("isError").asBoolean());
                assertTrue(bounded.path("result").path("content").get(0).path("text").asText().contains("Tool failed"));
                String id = bounded.path("result").path("structuredContent")
                        .path("metadata").path("result_id").asText();
                assertEquals(output, cache.get(id).orElseThrow().output());

                Method executePoll = McpStdioCommand.class.getDeclaredMethod("executePoll", Map.class);
                executePoll.setAccessible(true);
                tools.put("poll", new McpStdioCommand.ToolDef("poll", "poll",
                        mapper.createObjectNode(), McpToolAnnotations.READ_ONLY, args -> {
                            try {
                                return (ToolResult) executePoll.invoke(command, args);
                            } catch (Exception failure) {
                                throw new AssertionError(failure);
                            }
                        }));
                ((ObjectNode) request.path("params")).put("name", "poll");
                for (boolean throwsException : List.of(false, true)) {
                    String taskId = executor.submit("failed-" + throwsException, () -> {
                        if (throwsException) throw new IllegalStateException(output);
                        return ToolResult.error(output);
                    });
                    assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                        while ("running".equals(executor.getStatus(taskId).status())) Thread.sleep(5);
                    });
                    ((ObjectNode) request.path("params").path("arguments")).put("task_id", taskId);
                    JsonNode polled = (JsonNode) handle.invoke(command, request, tools, mapper);
                    assertTrue(polled.path("result").path("isError").asBoolean());
                    assertTrue(polled.path("result").path("content").get(0).path("text")
                            .asText().contains("Tool failed"));
                    String pollId = polled.path("result").path("structuredContent")
                            .path("metadata").path("result_id").asText();
                    assertFalse(pollId.isBlank());
                    assertTrue(cache.get(pollId).orElseThrow().output().endsWith(output));
                }
            } finally {
                executor.shutdown();
            }
        } finally {
            if (previousHome == null) System.clearProperty("user.home");
            else System.setProperty("user.home", previousHome);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void incidentMixedActionToolIsInCoreButNotReadOnlyProfiles() throws Exception {
        Field field = McpStdioCommand.class.getDeclaredField("PROFILE_TOOLS");
        field.setAccessible(true);
        Map<String, Set<String>> profiles = (Map<String, Set<String>>) field.get(null);
        assertTrue(profiles.get("core").contains("incident"));
        assertFalse(profiles.get("minimal").contains("incident"));
        assertFalse(profiles.get("explore").contains("incident"));
    }

    @Test
    void daemonBridgeIsExplicitOptInAndNoDaemonNeverEnablesIt() throws Exception {
        McpStdioCommand defaults = new McpStdioCommand();
        new CommandLine(defaults).parseArgs();
        assertFalse(daemonEnabled(defaults));

        McpStdioCommand optedIn = new McpStdioCommand();
        new CommandLine(optedIn).parseArgs("--daemon");
        assertTrue(daemonEnabled(optedIn));

        McpStdioCommand explicitlyDisabled = new McpStdioCommand();
        new CommandLine(explicitlyDisabled).parseArgs("--no-daemon");
        assertFalse(daemonEnabled(explicitlyDisabled));
    }

    @Test
    @ResourceLock("user.home")
    void mcpDiagnosticsUseTheExplicitTranscriptDirectory(@TempDir Path tempDir)
            throws Exception {
        String previousHome = System.getProperty("user.home");
        String transcriptId = UUID.randomUUID().toString();
        try {
            System.setProperty("user.home", tempDir.toString());
            assertEquals(transcriptId,
                    McpStdioCommand.resolveTranscriptId(transcriptId));
            Path logDir = McpStdioCommand.transcriptMcpLogDirectory(transcriptId);
            assertEquals(tempDir.resolve(".kompile/logs/transcripts")
                    .resolve(transcriptId).resolve("mcp"), logDir);
            assertTrue(java.nio.file.Files.isDirectory(logDir));
        } finally {
            if (previousHome == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", previousHome);
            }
        }
    }

    @Test
    @ResourceLock("user.home")
    void rejectsPathTraversalAndUnwritableMcpSink(@TempDir Path tempDir)
            throws Exception {
        String previousHome = System.getProperty("user.home");
        try {
            System.setProperty("user.home", tempDir.toString());
            Path root = tempDir.resolve(".kompile/logs/transcripts")
                    .toAbsolutePath().normalize();
            Path dotDot = ai.kompile.cli.common.logs.LogPaths
                    .transcriptDirectory("..").toPath().toAbsolutePath().normalize();
            assertTrue(dotDot.startsWith(root));
            assertNotEquals(root, dotDot);
            assertNotEquals(
                    ai.kompile.cli.common.logs.LogPaths.transcriptDirectory("a/b"),
                    ai.kompile.cli.common.logs.LogPaths.transcriptDirectory("a_b"));

            Path logDir = McpStdioCommand.transcriptMcpLogDirectory(
                    UUID.randomUUID().toString());
            Path blockedSink = logDir.resolve("mcp-stderr.log");
            java.nio.file.Files.createDirectory(blockedSink);
            assertThrows(java.io.IOException.class,
                    () -> McpStdioCommand.requireWritableLogFile(blockedSink));
        } finally {
            if (previousHome == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", previousHome);
            }
        }
    }

    @Test
    @ResourceLock("user.home")
    void shutdownDeletesTheDelegatedAgentsPromptFile(@TempDir Path tempDir) {
        String previousHome = System.getProperty("user.home");
        try {
            System.setProperty("user.home", tempDir.toString());
            SystemPromptManager prompt =
                    SystemPromptManager.withSection(null, "Delegated agent instructions");
            List<String> args = prompt.getExtraArgs("claude");
            assertEquals("--append-system-prompt-file", args.get(0));
            Path promptFile = Path.of(args.get(1));
            assertTrue(promptFile.startsWith(tempDir.resolve(".kompile/tmp")));
            assertTrue(Files.isRegularFile(promptFile));

            McpStdioCommand command = new McpStdioCommand();
            command.subagentSystemPrompt = prompt;
            command.releaseOnShutdown();

            assertFalse(Files.exists(promptFile));
        } finally {
            if (previousHome == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", previousHome);
            }
        }
    }

    @Test
    void standaloneMcpStillGetsACanonicalUuidLogIdentity() {
        String generated = McpStdioCommand.resolveTranscriptId(null);
        assertEquals(generated, UUID.fromString(generated).toString());
    }

    @Test
    void adoptedTranscriptPropertyIsTheIdentityFallbackInsideMcpProcesses() {
        // The MCP stdio process adopts the spawning chat's transcript id through the
        // documented property (McpStdioCommand.call). Capture attribution reads
        // TranscriptLogScope.currentTranscriptId(), whose last fallback is that
        // property — this asserts the mechanism the adoption relies on.
        String previous = System.getProperty(
                ai.kompile.cli.main.chat.TranscriptLogScope.TRANSCRIPT_ID_PROPERTY);
        try {
            System.setProperty(
                    ai.kompile.cli.main.chat.TranscriptLogScope.TRANSCRIPT_ID_PROPERTY, "mcp-adopted-id");
            assertEquals("mcp-adopted-id",
                    ai.kompile.cli.main.chat.TranscriptLogScope.currentTranscriptId());
        } finally {
            if (previous == null) System.clearProperty(
                    ai.kompile.cli.main.chat.TranscriptLogScope.TRANSCRIPT_ID_PROPERTY);
            else System.setProperty(
                    ai.kompile.cli.main.chat.TranscriptLogScope.TRANSCRIPT_ID_PROPERTY, previous);
        }
    }

    @Test
    void sessionScopedToolsUseTheTranscriptIdentity() {
        assertEquals("transcript-123",
                McpStdioCommand.toolContextSessionId(" transcript-123 "));
        assertEquals("mcp-stdio", McpStdioCommand.toolContextSessionId(null));
    }

    @Test
    void stderrSinkFlushesBoundedChunksWithoutWaitingForANewline(@TempDir Path tempDir)
            throws Exception {
        Path log = tempDir.resolve("bounded-stderr.log");
        McpStderrLogger logger = new McpStderrLogger(log);
        byte[] payload = new byte[20_000];
        java.util.Arrays.fill(payload, (byte) 'x');

        logger.getPrintStream().write(payload);
        logger.getPrintStream().close();

        assertTrue(java.nio.file.Files.size(log) > payload.length);
    }

    private boolean daemonEnabled(McpStdioCommand command) throws Exception {
        Field field = McpStdioCommand.class.getDeclaredField("daemon");
        field.setAccessible(true);
        return field.getBoolean(command);
    }

    @Test
    @SuppressWarnings("unchecked")
    void readOnlyProfilesDoNotExposeBash() throws Exception {
        Field field = McpStdioCommand.class.getDeclaredField("PROFILE_TOOLS");
        field.setAccessible(true);
        Map<String, Set<String>> profiles = (Map<String, Set<String>>) field.get(null);

        assertFalse(profiles.get("minimal").contains("bash"));
        assertFalse(profiles.get("explore").contains("bash"));
        assertTrue(profiles.get("core").contains("bash"));
        assertTrue(profiles.get("minimal").contains("file_context"));
        assertTrue(profiles.get("core").contains("file_note"));
        assertTrue(profiles.get("explore").contains("graph_search"));
        assertTrue(profiles.get("explore").contains("graph_reasoning_query"));
    }

    @Test
    void daemonUsesTheResolvedProfileAllowlist() {
        McpStdioCommand command = new McpStdioCommand();
        new CommandLine(command).parseArgs("--profile", "explore", "--daemon");

        assertEquals("explore", command.resolvedProfileName());
        Set<String> allowed = command.resolvedProfileToolIds(command.resolvedProfileName());
        assertNotNull(allowed);
        assertTrue(allowed.contains("file_context"));
        assertFalse(allowed.contains("file_note"));
    }

    @Test
    void bookkeepingRunsOffCallerThreadAndFlushesCleanly() throws Exception {
        McpStdioCommand command = new McpStdioCommand();
        java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<String> workerThread = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicInteger completed = new java.util.concurrent.atomic.AtomicInteger();

        long startNanos = System.nanoTime();
        command.submitBookkeeping(() -> {
            workerThread.set(Thread.currentThread().getName());
            try { gate.await(5, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            completed.incrementAndGet();
        });
        long submitMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertTrue(submitMs < 500, "submitBookkeeping must not block the response thread: " + submitMs + "ms");

        gate.countDown();
        command.flushBookkeepingForTest(5_000);
        assertEquals(1, completed.get());
        assertEquals("mcp-bookkeeping", workerThread.get());
    }

    @Test
    void toolsListExposesParallelDelegationAndCallableSubtasksAtEverySchemaLevel(@TempDir Path workDir)
            throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        StdioTaskTool task = new StdioTaskTool(null, null, mapper, null);
        StdioMultiTaskTool multi = new StdioMultiTaskTool(null, null, mapper, workDir, null);
        Map<String, McpStdioCommand.ToolDef> tools = new LinkedHashMap<>();
        var resolver = new ai.kompile.cli.mcp.stdio.ResolveModelTool(mapper, workDir);
        McpStdioCommand.registerTaskTools(tools, task, multi, resolver, () -> null);
        for (JsonNode schema : List.of(task.parameterSchema(), multi.parameterSchema())) {
            JsonNode background = schema.path("properties").path("background");
            assertEquals("boolean", background.path("type").asText());
            assertTrue(background.path("default").asBoolean());
            assertTrue(background.path("description").asText().contains("Set false to wait"));
        }

        for (String level : List.of("default", "none", "moderate", "aggressive", "compact")) {
            McpStdioCommand command = new McpStdioCommand();
            new CommandLine(command).parseArgs("default".equals(level)
                    ? new String[0] : new String[]{"--schema-level", level});
            // Also exercise group activation: loading delegation must expose both choices.
            DynamicToolManager manager = new DynamicToolManager();
            tools.values().forEach(tool -> manager.register(tool.name(), tool.description(), tool.schema()));
            assertTrue(manager.activateGroup("delegation").containsAll(List.of("task", "multi_task", "resolve_model")));
            Field dynamic = McpStdioCommand.class.getDeclaredField("dynamicToolManager");
            dynamic.setAccessible(true);
            dynamic.set(command, manager);
            AsyncToolExecutor executor = prepareToolDispatch(command);
            try {
                ObjectNode message = mapper.createObjectNode();
                message.put("jsonrpc", "2.0").put("id", 1).put("method", "tools/list");
                Method handle = McpStdioCommand.class.getDeclaredMethod(
                        "handleMessage", JsonNode.class, Map.class, ObjectMapper.class);
                handle.setAccessible(true);
                JsonNode response = (JsonNode) handle.invoke(command, message, tools, mapper);
                Map<String, JsonNode> listed = new LinkedHashMap<>();
                response.path("result").path("tools").forEach(tool -> listed.put(tool.path("name").asText(), tool));
                assertEquals(Set.of("task", "multi_task", "resolve_model"), listed.keySet(), level);
                JsonNode resolveSchema = listed.get("resolve_model").path("inputSchema").path("properties");
                assertEquals("string", resolveSchema.path("authentication_method").path("type").asText());
                assertEquals("string", resolveSchema.path("provider").path("type").asText());
                String taskDescription = listed.get("task").path("description").asText();
                assertTrue(taskDescription.contains("multi_task"), taskDescription);
                assertTrue(taskDescription.contains("parallel batch"), taskDescription);
                String multiDescription = listed.get("multi_task").path("description").asText();
                assertTrue(multiDescription.contains("2+ independent subtasks"), multiDescription);
                assertTrue(multiDescription.contains("serial task calls"), multiDescription);
                for (String name : List.of("task", "multi_task")) {
                    JsonNode tool = listed.get(name);
                    String description = tool.path("description").asText();
                    assertTrue(description.contains("Background by default"), description);
                    assertTrue(description.contains("background=false"), description);
                    assertEquals("string", tool.path("inputSchema").path("properties").path("provider").path("type").asText());
                    assertEquals("string", tool.path("inputSchema").path("properties").path("authentication_method").path("type").asText());
                    assertEquals("boolean", tool.path("inputSchema").path("properties")
                            .path("background").path("type").asText(), level + ": " + name);
                }
                if (List.of("default", "compact", "aggressive").contains(level)) {
                    assertEquals(task.compactHint(), taskDescription);
                    assertEquals(multi.compactHint(), multiDescription);
                    assertTrue(taskDescription.length() <= 200);
                    assertTrue(multiDescription.length() <= 200);
                }
                assertEquals(McpToolAnnotations.DELEGATION.toJsonNode(), listed.get("multi_task").path("annotations"));
                JsonNode schema = listed.get("multi_task").path("inputSchema");
                assertEquals(mapper.valueToTree(List.of("description", "subtasks")), schema.path("required"));
                assertSubtaskContract(mapper, schema);
            } finally {
                executor.shutdown();
            }
        }
    }

    @Test
    void parallelDelegationExampleAndOpenAiCompactSchemaRemainUsable(@TempDir Path workDir)
            throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        StdioMultiTaskTool multi = new StdioMultiTaskTool(null, null, mapper, workDir, null);
        String example = multi.description().split("Example:\\n", 2)[1].split("\\n\\n", 2)[0];
        JsonNode request = mapper.readTree(example);
        assertFalse(request.path("description").asText().isBlank());
        assertEquals(2, request.path("subtasks").size());
        request.path("subtasks").forEach(subtask -> {
            assertFalse(subtask.path("name").asText().isBlank());
            assertFalse(subtask.path("prompt").asText().isBlank());
        });
        assertTrue(multi.description().contains("different roles do not require serial dispatch"));
        assertTrue(multi.description().contains("resource-conflicting builds/tests"));
        var definitions = mapper.createArrayNode();
        var function = definitions.addObject().put("type", "function").putObject("function");
        function.put("name", multi.id()).put("description", multi.description());
        function.set("parameters", multi.parameterSchema());
        var optimized = ToolSchemaOptimizer.optimize(definitions, ToolSchemaOptimizer.OptimizationLevel.COMPACT,
                Map.of(multi.id(), multi.compactHint()));
        JsonNode compactParameters = optimized.get(0).path("function").path("parameters");
        assertSubtaskContract(mapper, compactParameters);
        JsonNode compactAgent = compactParameters.path("properties").path("subtasks")
                .path("items").path("properties").path("agent");
        assertFalse(compactAgent.has("description"));
        assertFalse(compactAgent.has("default"));
        assertEquals(multi.parameterSchema(), definitions.get(0).path("function").path("parameters"),
                "compaction must not mutate the original schema");

        function.put("name", "other_tool");
        var other = ToolSchemaOptimizer.optimize(definitions, ToolSchemaOptimizer.OptimizationLevel.COMPACT);
        assertFalse(other.get(0).path("function").path("parameters").path("properties")
                .path("subtasks").path("items").has("properties"),
                "the nested schema exception must not expand other tools");
    }

    private static void assertSubtaskContract(ObjectMapper mapper, JsonNode schema) {
        JsonNode subtasks = schema.path("properties").path("subtasks");
        assertEquals("array", subtasks.path("type").asText());
        JsonNode items = subtasks.path("items");
        assertEquals(mapper.valueToTree(List.of("name", "prompt")), items.path("required"));
        JsonNode properties = items.path("properties");
        for (String field : List.of("name", "prompt", "agent", "role", "model", "thinking", "provider", "authentication_method")) {
            assertEquals("string", properties.path(field).path("type").asText(), field);
        }
        assertEquals(mapper.valueToTree(List.of("codex", "claude", "opencode", "gemini", "qwen", "pi", "agy", "kompile", "general")),
                properties.path("agent").path("enum"));
        assertEquals("array", properties.path("agents").path("type").asText());
        assertEquals("integer", properties.path("agent_count").path("type").asText());
    }

    @Test
    void buildCallResult_preservesToolMetadataAsStructuredContent() {
        McpStdioCommand command = new McpStdioCommand();
        ToolResult result = ToolResult.success(
                "reasoning layers",
                "Fetched reasoning overlays",
                Map.of(
                        "factSheetId", 42,
                        "layers", List.of("ontology", "psl", "mebn"),
                        "scores", Map.of("hybrid", 0.87)));

        ObjectNode callResult = command.buildCallResult(result);

        assertFalse(callResult.get("isError").asBoolean());
        assertEquals("text", callResult.get("content").get(0).get("type").asText());
        assertTrue(callResult.has("structuredContent"));
        assertEquals("reasoning layers", callResult.get("structuredContent").get("title").asText());
        assertEquals("Fetched reasoning overlays", callResult.get("structuredContent").get("output").asText());
        ObjectNode metadata = (ObjectNode) callResult.get("structuredContent").get("metadata");
        assertEquals(42, metadata.get("factSheetId").asInt());
        assertEquals("ontology", metadata.get("layers").get(0).asText());
        assertEquals(0.87, metadata.get("scores").get("hybrid").asDouble(), 1e-9);
    }

    @Test
    void buildCallResult_namedSearchUsesLeanWireShape() {
        McpStdioCommand command = new McpStdioCommand();
        ObjectNode wire = command.buildCallResult(
                ToolResult.success("grep", "match", Map.of("matches", 1)), null, "grep");
        assertFalse(wire.has("structuredContent"));
        assertEquals("grep\nmatch", wire.path("content").get(0).path("text").asText());
        assertEquals(1, wire.path("_meta").path("ai.kompile/toolResult").path("matches").asInt());
    }

    @Test
    void buildCallResult_omitsStructuredContentWhenMetadataIsEmpty() {
        McpStdioCommand command = new McpStdioCommand();

        ObjectNode callResult = command.buildCallResult(ToolResult.success("plain text"));

        assertFalse(callResult.has("structuredContent"));
    }

    @ParameterizedTest
    @CsvSource({"task,background", "task,_background", "multi_task,background", "multi_task,_background"})
    void delegationQuotaFailureIsReturnedToTheWaitingParentCall(String toolName, String flag) throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        McpStdioCommand command = new McpStdioCommand();
        AsyncToolExecutor backgroundExecutor = prepareToolDispatch(command);
        try {
            McpStdioCommand.ToolDef task = delegationTool(
                    toolName, mapper, ignored -> ToolResult.error("Subagent quota exhausted"));

            JsonNode response = invokeToolCall(command, mapper, task, Map.of(flag, false));
            JsonNode callResult = response.path("result");

            assertTrue(callResult.path("isError").asBoolean(),
                    "terminal quota failure must be returned on the original task call");
            assertTrue(callResult.path("content").path(0).path("text").asText()
                    .contains("quota exhausted"));
        } finally {
            backgroundExecutor.shutdown();
        }
    }

    @ParameterizedTest
    @CsvSource({"task,background", "task,_background", "multi_task,background", "multi_task,_background"})
    void delegationProcessExitReturnsItsResultToTheWaitingParentCall(String toolName, String flag) throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        McpStdioCommand command = new McpStdioCommand();
        AsyncToolExecutor backgroundExecutor = prepareToolDispatch(command);
        try {
            McpStdioCommand.ToolDef task = delegationTool(
                    toolName, mapper, ignored -> ToolResult.success("child finished normally"));

            JsonNode response = invokeToolCall(command, mapper, task, Map.of(flag, false));
            JsonNode callResult = response.path("result");

            assertFalse(callResult.path("isError").asBoolean());
            assertEquals("child finished normally",
                    callResult.path("content").path(0).path("text").asText());
        } finally {
            backgroundExecutor.shutdown();
        }
    }

    @ParameterizedTest
    @CsvSource({"task,default", "task,background", "task,_background",
            "multi_task,default", "multi_task,background", "multi_task,_background"})
    void delegationBackgroundsByDefaultAndAcceptsExplicitOptIn(String toolName, String flag) throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        McpStdioCommand command = new McpStdioCommand();
        AsyncToolExecutor backgroundExecutor = prepareToolDispatch(command);
        try {
            McpStdioCommand.ToolDef task = delegationTool(
                    toolName, mapper, ignored -> ToolResult.success("background child finished"));

            JsonNode response = invokeToolCall(command, mapper, task,
                    "default".equals(flag) ? Map.of() : Map.of(flag, true));
            JsonNode callResult = response.path("result");
            String text = callResult.path("content").path(0).path("text").asText();

            assertFalse(callResult.path("isError").asBoolean());
            assertTrue(text.contains("running in background"));
            assertTrue(text.contains("Task ID"));
            assertTrue(text.contains("Monitor"));
            assertFalse(text.contains("**Poll**"));
        } finally {
            backgroundExecutor.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"task", "multi_task"})
    void legacyBackgroundOverrideTakesPrecedenceAndControlFlagsAreNotForwarded(String toolName) throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        McpStdioCommand command = new McpStdioCommand();
        AsyncToolExecutor backgroundExecutor = prepareToolDispatch(command);
        try {
            McpStdioCommand.ToolDef task = delegationTool(toolName, mapper, arguments -> {
                assertFalse(arguments.containsKey("background"));
                assertFalse(arguments.containsKey("_background"));
                return ToolResult.success("child finished normally");
            });
            JsonNode response = invokeToolCall(command, mapper, task,
                    Map.of("background", true, "_background", false));
            assertEquals("child finished normally",
                    response.path("result").path("content").path(0).path("text").asText());
        } finally {
            backgroundExecutor.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"read", "quorum_task"})
    void nonDelegationToolsRemainSynchronousByDefault(String toolName) throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        McpStdioCommand command = new McpStdioCommand();
        AsyncToolExecutor backgroundExecutor = prepareToolDispatch(command);
        try {
            McpStdioCommand.ToolDef tool = delegationTool(toolName, mapper,
                    ignored -> ToolResult.success("synchronous result"));
            JsonNode response = invokeToolCall(command, mapper, tool, Map.of());
            assertEquals("synchronous result",
                    response.path("result").path("content").path(0).path("text").asText());
        } finally {
            backgroundExecutor.shutdown();
        }
    }

    @Test
    void startupNotificationNeverReportsAZeroCountDuringAsyncInitialization() {
        assertEquals(
                "Kompile MCP server initialized; tools are loading asynchronously",
                McpStdioCommand.startupToolMessage(false, 0));
        assertEquals(
                "Kompile MCP server started with 82 tools",
                McpStdioCommand.startupToolMessage(true, 82));
    }

    @Test
    void initializationHintsOnlyPublishAnAuthoritativeToolCount() {
        ObjectNode loading = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        McpStdioCommand.populateInitializationHints(loading, false, 0, "full");
        assertTrue(loading.get("eagerLoadTools").asBoolean());
        assertFalse(loading.get("toolsReady").asBoolean());
        assertFalse(loading.has("toolCount"));
        assertEquals("full", loading.get("profile").asText());

        ObjectNode ready = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        McpStdioCommand.populateInitializationHints(ready, true, 82, "core");
        assertTrue(ready.get("toolsReady").asBoolean());
        assertEquals(82, ready.get("toolCount").asInt());
        assertEquals("core", ready.get("profile").asText());
    }

    @Test
    void stdioSessionRegistersItselfWithProjectLocalCoordination(@TempDir Path workDir) {
        CoordinationStateManager manager = new CoordinationStateManager(
                workDir, "mcp-stdio-test", JsonUtils.standardMapper());
        try {
            McpStdioCommand.registerStdioCoordinationSession(manager, "transcript-test");

            var agents = manager.queryAgents();
            assertEquals(1, agents.size());
            assertEquals("mcp-stdio-test", agents.get(0).getSessionId());
            assertEquals("transcript-test", agents.get(0).getToolSessionId());
            assertEquals(ProcessHandle.current().pid(), agents.get(0).getPid());
            assertFalse(agents.get(0).getAgentName().isBlank());
            assertFalse(agents.get(0).getTask().isBlank());
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void detectOwningAgentRecognizesAgyAndAntigravityWithoutFalseMatches() {
        assertEquals("agy", McpStdioCommand.detectOwningAgent(null,
                "/home/user/.local/bin/agy acp --dangerously-skip-permissions --add-dir /tmp/agy-native-tools"));
        assertEquals("agy", McpStdioCommand.detectOwningAgent(null, "agy acp"));
        assertEquals("agy", McpStdioCommand.detectOwningAgent(null, "C:\\tools\\agy.exe acp"));
        assertEquals("agy", McpStdioCommand.detectOwningAgent(null, "/opt/antigravity/bin/antigravity acp"));
        assertEquals("gemini", McpStdioCommand.detectOwningAgent(null, "/home/user/strategy/gemini --headless"));
        assertEquals("claude", McpStdioCommand.detectOwningAgent(null, "/usr/local/bin/claude -p"));
        assertEquals("custom-agent", McpStdioCommand.detectOwningAgent("custom-agent", "/usr/local/bin/agy acp"));
        assertEquals("mcp-stdio", McpStdioCommand.detectOwningAgent(null, ""));
    }

    @Test
    void architectRoleLeavesModelAndThinkingToTheSelectedAgent() {
        assertNull(BuiltInRoles.ARCHITECT.getAgentDefaultsFor("codex"));
        assertTrue(BuiltInRoles.ARCHITECT.isCanSpawnSubagents());
        assertEquals(Set.of("*"), BuiltInRoles.ARCHITECT.getEnabledTools());
        assertTrue(BuiltInRoles.ARCHITECT.getPermissionOverrides().isEmpty());
    }

    @Test
    void registeredDelegationToolsReceiveTheInvocationContext(@TempDir Path workDir) {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ToolContext first = new ToolContext("first", null, null, workDir, null);
        ToolContext second = new ToolContext("second", null, null, workDir, null);
        var current = new java.util.concurrent.atomic.AtomicReference<>(first);
        var received = new java.util.ArrayList<ToolContext>();
        StdioTaskTool task = new StdioTaskTool(null, null, mapper, null) {
            @Override public ToolResult execute(Map<String, Object> args, ToolContext context) {
                received.add(context);
                return ToolResult.success("task");
            }
        };
        StdioMultiTaskTool multi = new StdioMultiTaskTool(null, null, mapper, workDir, null) {
            @Override public ToolResult execute(Map<String, Object> args, ToolContext context) {
                received.add(context);
                return ToolResult.success("multi");
            }
        };
        Map<String, McpStdioCommand.ToolDef> tools = new LinkedHashMap<>();
        McpStdioCommand.registerTaskTools(tools, task, multi, current::get);
        tools.get("task").executor().apply(Map.of());
        current.set(second);
        tools.get("multi_task").executor().apply(Map.of());
        assertEquals(List.of(first, second), received);
    }

    @Test
    @SuppressWarnings("unchecked")
    void cancellationBeforeOrAfterContextBindingStaysRequestLocal(@TempDir Path workDir)
            throws Exception {
        McpStdioCommand command = new McpStdioCommand();
        ObjectMapper mapper = JsonUtils.standardMapper();
        Field callsField = McpStdioCommand.class.getDeclaredField("inFlightCalls");
        callsField.setAccessible(true);
        Map<String, McpStdioCommand.InFlightCall> calls =
                (Map<String, McpStdioCommand.InFlightCall>) callsField.get(command);
        Field currentField = McpStdioCommand.class.getDeclaredField("CURRENT_CALL");
        currentField.setAccessible(true);
        ThreadLocal<McpStdioCommand.InFlightCall> current =
                (ThreadLocal<McpStdioCommand.InFlightCall>) currentField.get(null);
        Field contextField = McpStdioCommand.class.getDeclaredField("CTX");
        contextField.setAccessible(true);
        ThreadLocal<ToolContext> contexts = (ThreadLocal<ToolContext>) contextField.get(null);
        Method contextMethod = McpStdioCommand.class.getDeclaredMethod("ctx", Path.class);
        contextMethod.setAccessible(true);
        Method handle = McpStdioCommand.class.getDeclaredMethod(
                "handleMessage", JsonNode.class, Map.class, ObjectMapper.class);
        handle.setAccessible(true);
        try {
            for (boolean cancelBeforeBinding : List.of(true, false)) {
                var target = new McpStdioCommand.InFlightCall();
                var sibling = new McpStdioCommand.InFlightCall();
                calls.put("target", target);
                calls.put("sibling", sibling);
                current.set(sibling);
                ToolContext siblingContext = (ToolContext) contextMethod.invoke(command, workDir);
                contexts.remove();
                current.set(target);
                ToolContext targetContext = cancelBeforeBinding ? null
                        : (ToolContext) contextMethod.invoke(command, workDir);
                ObjectNode notification = mapper.createObjectNode();
                notification.put("jsonrpc", "2.0");
                notification.put("method", "notifications/cancelled");
                notification.putObject("params").put("requestId", "target");
                assertNull(handle.invoke(command, notification, Map.of(), mapper));
                if (targetContext == null) {
                    targetContext = (ToolContext) contextMethod.invoke(command, workDir);
                }
                assertTrue(targetContext.isAborted());
                assertSame(targetContext, target.context);
                assertFalse(siblingContext.isAborted());
                assertFalse(sibling.cancelled.get());
                contexts.remove();
                current.remove();
                calls.clear();
            }

            // The parent chat's Delete on a running call's row: the call aborts but is
            // not client-cancelled, so its aborted result still goes back to the client.
            var stopped = new McpStdioCommand.InFlightCall();
            var sibling = new McpStdioCommand.InFlightCall();
            current.set(stopped);
            ToolContext stoppedContext = (ToolContext) contextMethod.invoke(command, workDir);
            contexts.remove();
            current.set(sibling);
            ToolContext siblingContext = (ToolContext) contextMethod.invoke(command, workDir);
            assertFalse(stoppedContext.isAborted());
            stopped.stopRequested.set(true);
            assertTrue(stoppedContext.isAborted(), "a stop request must abort the running command");
            assertFalse(stopped.cancelled.get(), "a stopped call still owes the client its response");
            assertFalse(siblingContext.isAborted());
        } finally {
            contexts.remove();
            current.remove();
            calls.clear();
        }
    }

    @Test
    void parentChatStopReachesOnlyTheCallOwningThatLiveLog(@TempDir Path workDir) {
        var server = new ai.kompile.cli.main.coordination.CoordinationStateManager(
                workDir, "mcp-stop", JsonUtils.standardMapper());
        try {
            var target = new McpStdioCommand.InFlightCall();
            var sibling = new McpStdioCommand.InFlightCall();
            var silent = new McpStdioCommand.InFlightCall();
            target.liveLog = new McpToolCallLiveLog(server, workDir, "mvn install", "build: install", "claude");
            sibling.liveLog = new McpToolCallLiveLog(server, workDir, "sleep 5", "bash: wait", "claude");

            List<McpStdioCommand.InFlightCall> calls = List.of(sibling, silent, target);
            assertTrue(McpStdioCommand.stopToolCall(calls, target.liveLog.processId()));
            assertTrue(target.stopRequested.get());
            assertFalse(sibling.stopRequested.get());
            assertFalse(silent.stopRequested.get());
            assertFalse(McpStdioCommand.stopToolCall(calls, "toolcall-gone"),
                    "an id no running call owns is reported as not found");
            assertFalse(McpStdioCommand.stopToolCall(calls, ""));
        } finally {
            server.shutdown();
        }
    }

    private static Map<String, McpStdioCommand.ToolDef> workerCatalog(ObjectMapper mapper) {
        Map<String, McpStdioCommand.ToolDef> tools = new LinkedHashMap<>();
        for (String name : List.of("read", "grep", "progress", "activate_tools", "webfetch", "websearch", "browser", "build")) {
            tools.put(name, new McpStdioCommand.ToolDef(name, name + " tool", mapper.createObjectNode(),
                    McpToolAnnotations.READ_ONLY, args -> ToolResult.success(name, "ok")));
        }
        return tools;
    }

    private static Map<String, JsonNode> listTools(McpStdioCommand command, Map<String, McpStdioCommand.ToolDef> tools,
                                                   ObjectMapper mapper) {
        ObjectNode message = mapper.createObjectNode();
        message.put("jsonrpc", "2.0").put("id", 1).put("method", "tools/list");
        JsonNode response = command.handleMessage(message, tools, mapper);
        Map<String, JsonNode> listed = new LinkedHashMap<>();
        response.path("result").path("tools").forEach(tool -> listed.put(tool.path("name").asText(), tool));
        return listed;
    }

    @Test
    void aDeferringHostListsEveryToolAndMarksOnlyTheWorkersPreloadAlwaysLoad() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        McpStdioCommand command = new McpStdioCommand();
        Map<String, McpStdioCommand.ToolDef> tools = workerCatalog(mapper);
        prepareToolDispatch(command);
        command.serveWorker(new WorkerToolSurface.Spec(
                List.of("read", "progress"), WorkerToolSurface.Loader.DEFER), tools);

        Map<String, JsonNode> listed = listTools(command, tools, mapper);

        // Claude Code defers every MCP tool behind ToolSearch; the preload skips it.
        assertTrue(listed.keySet().containsAll(tools.keySet()), listed.keySet().toString());
        for (var entry : listed.entrySet()) {
            boolean alwaysLoad = entry.getValue().path("_meta").path("anthropic/alwaysLoad").asBoolean(false);
            assertEquals(Set.of("read", "progress").contains(entry.getKey()), alwaysLoad, entry.getKey());
        }
    }

    @Test
    void aHostWithoutDeferralListsOnlyThePreloadUntilTheWorkerActivatesAGroup() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        McpStdioCommand command = new McpStdioCommand();
        Map<String, McpStdioCommand.ToolDef> tools = workerCatalog(mapper);
        prepareToolDispatch(command);
        command.serveWorker(new WorkerToolSurface.Spec(
                List.of("read", "progress"), WorkerToolSurface.Loader.ACTIVATE), tools);

        assertEquals(Set.of("read", "progress", "activate_tools"), listTools(command, tools, mapper).keySet());
        assertFalse(listTools(command, tools, mapper).values().stream()
                .anyMatch(tool -> tool.has("_meta") && tool.path("_meta").has("anthropic/alwaysLoad")),
                "always-load is a deferring host's mark only");

        // Growth after activate_tools is DynamicToolManagerTest's; here, a non-worker server is unchanged.
        McpStdioCommand plain = new McpStdioCommand();
        prepareToolDispatch(plain);
        assertEquals(tools.keySet(), listTools(plain, tools, mapper).keySet(),
                "a server that serves no worker keeps listing its whole catalog");
    }

    private static AsyncToolExecutor prepareToolDispatch(McpStdioCommand command)
            throws Exception {
        Field ready = McpStdioCommand.class.getDeclaredField("toolsReady");
        ready.setAccessible(true);
        ((AtomicBoolean) ready.get(command)).set(true);

        AsyncToolExecutor executor = new AsyncToolExecutor(null);
        Field async = McpStdioCommand.class.getDeclaredField("asyncExecutor");
        async.setAccessible(true);
        async.set(command, executor);
        return executor;
    }

    private static McpStdioCommand.ToolDef delegationTool(
            String toolName, ObjectMapper mapper,
            java.util.function.Function<Map<String, Object>, ToolResult> executor) {
        return new McpStdioCommand.ToolDef(
                toolName, "delegation test", mapper.createObjectNode(),
                McpToolAnnotations.DELEGATION, executor);
    }

    private static JsonNode invokeToolCall(
            McpStdioCommand command,
            ObjectMapper mapper,
            McpStdioCommand.ToolDef task,
            Map<String, Object> arguments) throws Exception {
        ObjectNode message = mapper.createObjectNode();
        message.put("jsonrpc", "2.0");
        message.put("id", 1);
        message.put("method", "tools/call");
        ObjectNode params = message.putObject("params");
        params.put("name", task.name());
        params.set("arguments", mapper.valueToTree(arguments));

        Method handle = McpStdioCommand.class.getDeclaredMethod(
                "handleMessage", JsonNode.class, Map.class, ObjectMapper.class);
        handle.setAccessible(true);
        return (JsonNode) handle.invoke(command, message, Map.of(task.name(), task), mapper);
    }
}
