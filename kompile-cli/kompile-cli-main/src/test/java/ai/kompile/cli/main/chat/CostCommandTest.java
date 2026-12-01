package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@TemporaryUserHome
class CostCommandTest {
    @TempDir Path directory;

    /** The report arrives from /cost's background thread; wait for it rather than for the command. */
    private static String awaitOutput(ByteArrayOutputStream bytes, String needle) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
        String seen = bytes.toString(StandardCharsets.UTF_8);
        while (!seen.contains(needle) && Instant.now().isBefore(deadline)) {
            Thread.sleep(20);
            seen = bytes.toString(StandardCharsets.UTF_8);
        }
        return seen;
    }

    @Test
    void costPrintsTheUsageReportWithoutAModelTurnOrHistory() throws Exception {
        ChatRepl repl = mock(ChatRepl.class);
        when(repl.getWorkingDirectory()).thenReturn(directory);
        ChatMessageHandler handler = mock(ChatMessageHandler.class);
        ChatHistory history = mock(ChatHistory.class);
        var router = new ChatCommandRouter(repl, handler, null, null, null,
                JsonUtils.standardMapper(), "cost-test", true, history, null,
                new TerminalRenderer(false), null, null, null, null, null, null, null, null, null, null, List.of(), null);
        var previous = System.out;
        var bytes = new ByteArrayOutputStream();
        try (var output = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            System.setOut(output);
            assertTrue(router.handleSlashCommand("/cost 7d"));
            // No request charged per token in this project: usage, no dollar wording.
            String expected = "Model usage · " + directory.toAbsolutePath().normalize();
            String report = awaitOutput(bytes, expected);
            assertTrue(report.contains("computing in the background"), "the prompt is told the report is on its way");
            assertTrue(report.contains(expected), report);
            bytes.reset();
            assertTrue(router.handleSlashCommand("/cost --bogus"));
            assertTrue(awaitOutput(bytes, "Usage: /cost").contains("Usage: /cost"));
        } finally {
            System.setOut(previous);
        }
        verifyNoInteractions(handler, history);
        assertTrue(ChatCommandCatalog.isBuiltin("cost"));
        assertEquals(ChatCommandCatalog.WebSupport.SUPPORTED, ChatCommandCatalog.webSupport("cost"));
        assertTrue(ChatCommandCatalog.webHelp().contains("/cost"));
    }
}
