package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.metrics.ModelUsageScope;
import ai.kompile.cli.common.metrics.ToolCallUsage;
import ai.kompile.cli.common.metrics.ToolUsageRecorder;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The in-chat and socket transports account each tool call the way the stdio server does. */
class ToolUsageAccountingTest {
    private final List<ToolCallUsage> recorded = new CopyOnWriteArrayList<>();
    private final ToolUsageAccounting accounting = new ToolUsageAccounting(new ToolUsageRecorder() {
        @Override
        public void record(ToolCallUsage usage) {
            recorded.add(usage);
        }

        @Override
        public ObjectNode toJsonNode(ObjectMapper mapper) {
            return null;
        }
    });

    @AfterEach
    void noScopeLeaks() {
        assertEquals(0, ModelUsageScope.depth(), "accounting must leave the thread's scope stack as it found it");
    }

    @Test
    void modelUsageOnTheToolsWorkerThreadIsChargedToTheCall() throws Exception {
        ToolUsageAccounting.Invocation call = accounting.begin("chat-1", "task", "agent", "local-chat",
                new ObjectMapper().readTree("{\"prompt\":\"audit\"}"), "call-7");
        assertNotNull(call);
        call.open();
        // The tool runs on a worker that inherits the call's scope, as the chat loop's worker does.
        Thread worker = new Thread(ModelUsageScope.bind(ModelUsageScope.current(),
                () -> ModelUsageScope.capture("openai", "child-model", 100, 7, 20, 0)));
        worker.start();
        worker.join();
        call.close();
        call.finish(ToolResult.success("done"), ToolResult.success("done"), ToolCallUsage.ExecutionOutcome.EXECUTED);
        call.finish(ToolResult.success("again"), null, ToolCallUsage.ExecutionOutcome.EXECUTED); // ignored

        assertEquals(1, recorded.size());
        ToolCallUsage usage = recorded.get(0);
        assertEquals(call.invocationId(), usage.invocationId());
        assertEquals("chat-1", usage.sessionId());
        assertEquals("task", usage.requestedToolName());
        assertEquals(ToolCallUsage.ExecutionOutcome.EXECUTED, usage.outcome());
        assertEquals(ToolCallUsage.ResponseDisposition.DELIVERED, usage.disposition());
        assertEquals(1, usage.modelExecutions().size());
        assertEquals(100L, usage.modelExecutions().get(0).inputTokens());
        assertEquals(7L, usage.modelExecutions().get(0).outputTokens());
        assertEquals("child-model", usage.modelExecutions().get(0).modelId());
    }

    @Test
    void closingPopsOnlyItsOwnScopeAndOutcomesMapToDispositions() {
        ModelUsageScope.open("outer-call");
        try {
            ToolUsageAccounting.Invocation cancelled = accounting.begin("chat-1", "bash", "a", "local-chat", null, null);
            cancelled.open();
            cancelled.finish(ToolResult.error("Cancelled by user"), null, ToolCallUsage.ExecutionOutcome.CANCELLED);
            assertEquals("outer-call", ModelUsageScope.current().invocationId(), "the enclosing call's scope survives");

            ToolUsageAccounting.Invocation detached = accounting.begin("chat-1", "task", "a", "local-chat", null, null);
            detached.open();
            detached.markDetached();
            detached.finish(ToolResult.success("still running"), null, ToolCallUsage.ExecutionOutcome.EXECUTED);
        } finally {
            ModelUsageScope.closeAndCollect();
        }
        assertEquals(ToolCallUsage.ResponseDisposition.SUPPRESSED, recorded.get(0).disposition());
        assertTrue(recorded.get(0).errorResponse());
        assertEquals(ToolCallUsage.ResponseDisposition.BACKGROUND_ACK, recorded.get(1).disposition());
    }

    @Test
    void aCallWithoutASessionIsNotAccounted() {
        assertNull(accounting.begin(null, "read", "a", "local-chat", null, null));
        assertNull(accounting.begin(" ", "read", "a", "local-chat", null, null));
        assertTrue(recorded.isEmpty());
    }
}
