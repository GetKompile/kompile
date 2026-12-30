package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.ChatConfig;

import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ConnectivityEvent;
import ai.kompile.cli.main.chat.config.FailureKind;
import ai.kompile.cli.main.chat.config.ProviderActivityListener;
import ai.kompile.cli.main.chat.config.ReplayedToolCallInput;
import ai.kompile.cli.main.chat.config.TokenCountResult;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.enforcer.deflection.*;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
@Timeout(20)
class AgenticChatLoopDeflectionReceiptTest {
    @TempDir Path directory;
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private enum Mode { EXECUTED, PROPOSED, NATIVE, DETACHED }

    @Test
    void completedDiagnosticCountsOnFinalResponseButNeverOnTheNextTurn() {
        try (Fixture fixture = fixture(Mode.EXECUTED)) {
            String id = "receipts-" + UUID.randomUUID();
            fixture.loop.chat("Fix the failing test", id, "coder", "default", false);
            assertEquals(1, fixture.executions.get());
            assertEquals(0, fixture.monitor.getCorrectionsThisTurn(), "completed diagnostics are receipts");
            fixture.loop.chat("Fix a different failure", id, "coder", "default", false);
            assertEquals(1, fixture.monitor.getCorrectionsThisTurn(), "old-turn receipts must not authorize a new claim");
        }
    }

    @Test
    void proposedDiagnosticsDoNotExcuseDeflectionBeforeExecution() {
        try (Fixture fixture = fixture(Mode.PROPOSED)) {
            fixture.loop.chat("Fix the failing test", "proposed-" + UUID.randomUUID(), "coder", "default", false);
            assertEquals(0, fixture.executions.get(), "the rejected proposal was never executed");
            assertEquals(1, fixture.monitor.getCorrectionsThisTurn());
        }
    }

    @Test
    void nativeProviderCompletionCountsAsExecutedEvidence() {
        try (Fixture fixture = fixture(Mode.NATIVE)) {
            String id = "native-receipts-" + UUID.randomUUID();
            fixture.loop.chat("Fix the failing test", id, "coder", "default", false);
            assertEquals(0, fixture.monitor.getCorrectionsThisTurn());
            fixture.loop.chat("Fix a different failure", id, "coder", "default", false);
            assertEquals(1, fixture.monitor.getCorrectionsThisTurn());
        }
    }

    @Test
    void detachedAcknowledgementAndLateCompletionNeverCountAsCurrentDiagnostics() {
        try (Fixture fixture = fixture(Mode.DETACHED)) {
            String id = "detached-receipts-" + UUID.randomUUID();
            fixture.loop.chat("Fix the failing test", id, "coder", "default", false);
            assertEquals(1, fixture.executions.get());
            assertEquals(1L, fixture.client.completed.getCount(), "tool remains blocked after its acknowledgement");
            assertEquals(1, fixture.monitor.getCorrectionsThisTurn(), "still-running is not investigation evidence");
            // The next request releases the old tool and waits for its real
            // completion before returning the new claim: evidence must not leak.
            fixture.loop.chat("Fix a different failure", id, "coder", "default", false);
            assertEquals(0L, fixture.client.completed.getCount());
            assertEquals(1, fixture.monitor.getCorrectionsThisTurn(), "old completion cannot excuse a new-turn claim");
        }
    }

    @Test
    void completionClaimGateHoldsUnverifiedClaimAfterEditAndAllowsAfterVerification() {
        AtomicInteger editCalls = new AtomicInteger();
        AtomicInteger buildCalls = new AtomicInteger();
        DirectLlmClient scripted = new DirectLlmClient(
                new ChatConfig("custom", null, "completion-claim-test", "http://unused.invalid"), MAPPER) {
            private int calls;
            @Override
            public StreamResult streamChat(String user, String system, ArrayNode tools,
                    List<ToolCallResultInput> results, String model, List<AttachmentInput> attachments) {
                calls++;
                StreamResult r = new StreamResult();
                if (calls == 1) {
                    r.text = "Applying the fix.";
                    ToolCallOutput edit = new ToolCallOutput();
                    edit.id = "c1";
                    edit.name = "edit";
                    edit.arguments = MAPPER.createObjectNode().put("file_path", "src/Foo.java");
                    r.toolCalls.add(edit);
                } else if (calls == 2) {
                    r.text = "Done! All tests pass and the build is green.";
                } else if (calls == 3) {
                    r.text = "Running unit tests now.";
                    ToolCallOutput verify = new ToolCallOutput();
                    verify.id = "c2";
                    verify.name = "build";
                    verify.arguments = MAPPER.createObjectNode()
                            .put("command", "mvn test -pl :kompile-cli-main")
                            .put("description", "verify Foo.java fix");
                    r.toolCalls.add(verify);
                } else {
                    r.text = "Verified: all tests pass.";
                }
                if (getOutputConsumer() != null) getOutputConsumer().accept(r.text);
                return r;
            }
        };
        try {
            ToolRegistry tools = new ToolRegistry(MAPPER);
            tools.register(new CliTool() {
                @Override public String id() { return "edit"; }
                @Override public String description() { return "test edit"; }
                @Override public com.fasterxml.jackson.databind.JsonNode parameterSchema() { return MAPPER.createObjectNode(); }
                @Override public String permissionKey() { return "edit"; }
                @Override public ToolResult execute(com.fasterxml.jackson.databind.JsonNode args, ToolContext context) {
                    editCalls.incrementAndGet();
                    return ToolResult.success("edited src/Foo.java");
                }
            });
            tools.register(new CliTool() {
                @Override public String id() { return "build"; }
                @Override public String description() { return "test build"; }
                @Override public com.fasterxml.jackson.databind.JsonNode parameterSchema() { return MAPPER.createObjectNode(); }
                @Override public String permissionKey() { return "build"; }
                @Override public ToolResult execute(com.fasterxml.jackson.databind.JsonNode args, ToolContext context) {
                    buildCalls.incrementAndGet();
                    return ToolResult.success("BUILD SUCCESS: 12 tests run, 0 failures");
                }
            });
            PermissionService permissions = new PermissionService();
            permissions.allowAll();
            AgenticChatLoop loop = new AgenticChatLoop(null, MAPPER, tools, permissions,
                    new AgentRegistry(), directory, scripted, null);
            loop.setMemoryMandateAllowed(false);
            loop.setCompletionClaimGateEnabled(true, 2);

            String response = loop.chat("Fix Foo.java", "claim-gate-" + UUID.randomUUID(), "coder", "default", false);
            assertEquals(1, editCalls.get());
            assertEquals(1, buildCalls.get(), "gate must force a post-edit verification run before accepting the claim");
            assertEquals(1, loop.getCompletionClaimCorrectionsThisTurn());
            assertTrue(loop.getCompletionClaimTracker().hasPostEditPassingVerification());
            assertTrue(response.contains("Verified: all tests pass."));
        } finally {
            scripted.close();
        }
    }

    private Fixture fixture(Mode mode) {
        ScriptedClient client = new ScriptedClient(mode);
        var executions = new AtomicInteger();
        ToolRegistry tools = new ToolRegistry(MAPPER);
        tools.register(new CliTool() {
            public String id() { return "bash"; }
            public String description() { return "fake diagnostic; never runs a shell"; }
            public com.fasterxml.jackson.databind.JsonNode parameterSchema() {
                return MAPPER.createObjectNode().put("type", "object");
            }
            public String permissionKey() { return "read"; }
            public boolean isBackgroundable() { return mode == Mode.DETACHED; }
            public ToolResult execute(com.fasterxml.jackson.databind.JsonNode args, ToolContext context) {
                executions.incrementAndGet();
                if (mode == Mode.DETACHED) {
                    assertTrue(context.requestSelfBackground());
                    try {
                        assertTrue(client.releaseTool.await(10, java.util.concurrent.TimeUnit.SECONDS));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return ToolResult.error("interrupted");
                    }
                }
                return ToolResult.success("diagnostic completed with a failing test");
            }
        });
        PermissionService permissions = new PermissionService();
        permissions.allowAll();
        AgenticChatLoop loop = new AgenticChatLoop(null, MAPPER, tools, permissions,
                new AgentRegistry(), directory, client, null);
        DeflectionMonitor monitor = new DeflectionMonitor(
                new DeflectionDetector(DeflectionPatternLibrary.defaults(), DeflectionDetector.Options.defaults()),
                new DeflectionMonitor.Options("pattern", false, 0.7, 2, 0, true), null);
        loop.setDeflectionMonitor(monitor, 2);
        if (mode == Mode.DETACHED) {
            loop.setSelfBackgroundRequest(() -> loop.requestBackgroundActiveTurn(ignored -> { },
                    () -> { }, result -> client.completed.countDown(), () -> { }));
        }
        return new Fixture(loop, monitor, client, executions);
    }

    private record Fixture(AgenticChatLoop loop, DeflectionMonitor monitor,
                           ScriptedClient client, AtomicInteger executions) implements AutoCloseable {
        public void close() {
            client.releaseTool.countDown();
            loop.cancelDetachedInvocations();
            client.close();
        }
    }

    private static final class ScriptedClient extends DirectLlmClient {
        private final Mode mode;
        private int calls;
        private final java.util.concurrent.CountDownLatch releaseTool = new java.util.concurrent.CountDownLatch(1);
        private final java.util.concurrent.CountDownLatch completed = new java.util.concurrent.CountDownLatch(1);
        ScriptedClient(Mode mode) {
            super(new ChatConfig("custom", null, "receipt-test", "http://unused.invalid"), MAPPER);
            this.mode = mode;
        }
        @Override public StreamResult streamChat(String user, String system, ArrayNode tools,
                List<ToolCallResultInput> results, String model, List<AttachmentInput> attachments) {
            calls++;
            StreamResult result = new StreamResult();
            result.text = "Not my error.";
            if (calls == 1 && mode != Mode.NATIVE) {
                if (mode != Mode.PROPOSED) result.text = "Investigating now.";
                ToolCallOutput call = new ToolCallOutput();
                call.id = "diagnostic";
                call.name = "bash";
                call.arguments = MAPPER.createObjectNode().put("command", "git status --porcelain");
                result.toolCalls.add(call);
            } else if (calls == 1) {
                var activity = getProviderActivityListener();
                assertNotNull(activity);
                activity.onToolStart("native-diagnostic", "bash", "{\"command\":\"git status\"}");
                activity.onToolComplete("native-diagnostic", "bash", "a test failed", 1, true);
            }
            if (mode == Mode.DETACHED && calls == 4) {
                releaseTool.countDown();
                try {
                    assertTrue(completed.await(5, java.util.concurrent.TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }
            int lastDeflecting = mode == Mode.EXECUTED ? 3 : mode == Mode.NATIVE ? 2 : mode == Mode.DETACHED ? 4 : 1;
            if (calls > lastDeflecting || (mode == Mode.DETACHED && calls == 3)) {
                result.text = "I will investigate and fix the failure.";
            }
            if (getOutputConsumer() != null) getOutputConsumer().accept(result.text);
            return result;
        }
    }
}
