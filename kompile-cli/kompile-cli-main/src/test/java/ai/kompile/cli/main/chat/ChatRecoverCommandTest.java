package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.agent.AgenticChatLoop;
import ai.kompile.cli.main.chat.context.ConversationLedger;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class ChatRecoverCommandTest {

    @Test
    @ResourceLock(Resources.SYSTEM_OUT)
    void recoverCommandSupportsReloadForkStatusAndCatalogMetadata() {
        assertTrue(ChatCommandCatalog.isBuiltin("recover"));
        assertEquals(ChatCommandCatalog.WebSupport.LIVE_SESSION_REQUIRED,
                ChatCommandCatalog.webSupport("recover"));

        ChatRepl repl = mock(ChatRepl.class);
        AgenticChatLoop loop = mock(AgenticChatLoop.class);
        TerminalRenderer renderer = new TerminalRenderer(false);

        when(loop.conversationLedgerStatus()).thenReturn(new ConversationLedger.DiagnosticStatus(
                "sess-1", Path.of("/tmp/sess-1.context/journal.jsonl"),
                4L, 4, true, true, false, 1024L * 1024L, null));
        when(loop.recoverConversationFromDisk()).thenReturn(new ConversationLedger.RecoveryResult(
                "reload", "sess-1", 3L, 4L, 4, false,
                "Reloaded session sess-1 from disk (version 3 -> 4, 4 events)."));
        when(loop.forkConversationToSession(anyString())).thenAnswer(inv -> {
            String newId = inv.getArgument(0);
            return new ConversationLedger.RecoveryResult(
                    "fork", newId, 4L, 4L, 4, true,
                    "Forked conversation into new session " + newId + " (4 events, version 4).");
        });

        ChatCommandRouter router = new ChatCommandRouter(
                repl, null, null, null, null, null, "sess-1", true,
                null, null, renderer, null, null, null, null, null, null,
                loop, null, null, null, List.of(), null);

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream previous = System.out;
        try (PrintStream capture = new PrintStream(output, true, StandardCharsets.UTF_8)) {
            System.setOut(capture);
            assertTrue(router.handleSlashCommand("/recover status"));
            assertTrue(router.handleSlashCommand("/recover"));
            assertFalse(router.handleSlashCommand("/recover fork"),
                    "/recover fork must end the current REPL loop so ChatCommand switches to the forked session");
        } finally {
            System.setOut(previous);
        }

        String text = output.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("Health:  OK"), text);
        assertTrue(text.contains("Reloaded session sess-1 from disk"), text);
        assertTrue(text.contains("Forked conversation into new session"), text);
        verify(repl).requestForkedConversation(anyString());
    }

    @Test
    void standardSessionLoopTransitionsDirectlyToForkedSessionAsResume() throws Exception {
        List<String> seen = new ArrayList<>();
        String finalId = ChatCommand.runStandardSessionLoopWithTransitions("orig-session", false, (uuid, resume) -> {
            seen.add(uuid + ":" + resume);
            if ("orig-session".equals(uuid)) {
                return ChatCommand.SessionTransition.resume("forked-session");
            }
            return ChatCommand.SessionTransition.stop();
        });
        assertEquals("forked-session", finalId);
        assertEquals(List.of("orig-session:false", "forked-session:true"), seen);
    }
}
