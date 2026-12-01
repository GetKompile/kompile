package ai.kompile.cli.mcp.stdio;

import ai.kompile.cli.main.chat.tools.ToolContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** An MCP task's worker cost rolls up under the chat that asked for the task, not the task session. */
class KompileNativeTaskUsageParentTest {

    @Test
    void theLaunchingChatOwnsTheWorkersCostUnlessTheDispatcherNamedOne() {
        assertEquals("chat-1", KompileNativeTaskRunner.usageParent(null, "chat-1"),
                "the chat that started this MCP server");

        ToolContext dispatcher = new ToolContext("mcp-session", null, null, null, null);
        assertEquals("chat-1", KompileNativeTaskRunner.usageParent(dispatcher, "chat-1"),
                "the launching chat wins over the MCP server's own session");
        assertEquals("mcp-session", KompileNativeTaskRunner.usageParent(dispatcher, " "),
                "without a launching chat, the dispatching session");

        dispatcher.setUsageParentSessionId("chat-0");
        assertEquals("chat-0", KompileNativeTaskRunner.usageParent(dispatcher, "chat-1"),
                "a dispatcher that already rolls up under a chat passes it on");

        assertNull(KompileNativeTaskRunner.usageParent(null, null), "unknown: the task session keeps it");
        dispatcher.setUsageParentSessionId("");
        assertNull(dispatcher.getUsageParentSessionId(), "blank clears it");
    }
}
