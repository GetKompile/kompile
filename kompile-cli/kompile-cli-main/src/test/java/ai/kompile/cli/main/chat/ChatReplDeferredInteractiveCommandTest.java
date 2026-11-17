package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.agent.AgenticChatLoop;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.FakeClaudeCode;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A slash reconfiguration command (/auth, /provider, /model, /thinking,
 * /setup) typed while a turn streams must not run on the reader thread: the
 * picker nests readLine under JLine's reader lock, login/discovery block on
 * the network, and the provider commit holds the REPL monitor across a
 * synchronous round-trip before rebuilding the live session history — the
 * mid-response wedge that previously needed a harness restart. The command is
 * deferred and opened by the main thread once the owner releases.
 */
@TemporaryUserHome
class ChatReplDeferredInteractiveCommandTest {

    @Test
    void midResponseAuthIsDeferredAndReleasedWithTheTurn(@TempDir Path temp) throws Exception {
        FakeClaudeCode fake = new FakeClaudeCode(temp, """
                turn() {
                  say_init
                  say_text "long streamed response"
                  emit '{"type":"system","subtype":"task_started","task_id":"native-task","task_type":"tool","is_backgrounded":false}'
                  (
                    while [ ! -f "$DIR/release-parent" ]; do sleep 0.01; done
                    emit '{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"none","content":"done"}]}}'
                    say_text "turn tail"
                    say_result
                  ) &
                }
                control() {
                  emit '{"type":"control_response","response":{"subtype":"success","request_id":"'"$1"'","response":{}}}'
                }
                """);
        ChatConfig config = new ChatConfig("anthropic", null, "claude-sonnet-4-6", null);
        config.setAuthenticationMethod("oauth");
        config.setDefaultMemory(false);
        ChatRepl repl = new ChatRepl(null, null,
                "deferred-interactive-" + System.nanoTime(), false, "default", false, config);
        ChatMessageHandler handler = field(repl, "messageHandler", ChatMessageHandler.class);
        AgenticChatLoop loop = field(repl, "agenticLoop", AgenticChatLoop.class);
        BackgroundProcessManager processes = field(repl, "processManager", BackgroundProcessManager.class);
        CopyOnWriteArrayList<String> notices = new CopyOnWriteArrayList<>();
        try {
            fake.installBinary(repl.getDirectClient());
            loop.setPerformanceHarness(null);
            ChatCompleter.setAlertOutput(notices::add);

            handler.handleChatMessage("start streaming work");
            assertTrue(awaitCondition(handler::isTurnOwnerActive, 5, TimeUnit.SECONDS),
                    "the dispatch owner must be registered while the turn runs");

            // The user types /auth mid-response. It must be deferred, not run.
            assertTrue(handler.isTurnOwnerActive(), "precondition: the turn still owns the model");
            assertTrue(repl.submitInteractiveLine("/auth"));
            assertTrue(handler.hasDeferredInteractiveCommands(),
                    "the /auth typed mid-response must be queued");
            assertFalse(notices.stream().anyMatch(n -> n.contains("Authentication:")),
                    "no auth listing may run while the turn owns the model");

            // Ordinary commands still run immediately.
            assertTrue(repl.submitInteractiveLine("/help"));

            // Release the owner: the queued /auth must now be openable on the
            // main thread (Enter), and the turn's own messages must have been
            // consumed without a restart.
            openParentRelease(fake);
            assertTrue(awaitCondition(() -> !handler.isTurnOwnerActive(), 10, TimeUnit.SECONDS),
                    "the turn owner must release when the provider turn ends");
            assertFalse(handler.isTurnOwnerActive());
            assertTrue(handler.hasDeferredInteractiveCommands(),
                    "the queued /auth survives the release until the main thread opens it");

            String command = handler.pollDeferredInteractiveCommand();
            assertEquals("/auth", command, "the main thread must poll the queued command in arrival order");
            assertFalse(handler.hasDeferredInteractiveCommands(),
                    "the queue is empty after the poll");
        } finally {
            openParentRelease(fake);
            handler.shutdown();
            repl.close();
            processes.close();
            ChatCompleter.setAlertOutput(null);
            ChatCompleter.setActivity(null);
        }
    }

    @Test
    void idleEnterLaunchesNothingAndDoesNotConsumeOrdinaryCommands(@TempDir Path temp) throws Exception {
        ChatConfig config = new ChatConfig("anthropic", null, "claude-sonnet-4-6", null);
        config.setAuthenticationMethod("oauth");
        config.setDefaultMemory(false);
        ChatRepl repl = new ChatRepl(null, null,
                "deferred-idle-" + System.nanoTime(), false, "default", false, config);
        ChatMessageHandler handler = field(repl, "messageHandler", ChatMessageHandler.class);
        try {
            assertFalse(handler.hasDeferredInteractiveCommands());
            assertFalse(handler.isTurnOwnerActive());
            // Blank input with nothing queued falls through to the ordinary path.
            assertTrue(repl.submitInteractiveLine(""));
            assertFalse(handler.hasDeferredInteractiveCommands());
            // Deferral only triggers while a turn actually owns the model.
            assertFalse(handler.isTurnOwnerActive(),
                    "an idle session must accept /auth inline, never defer it");
            assertTrue(repl.submitInteractiveLine("/auth list"),
                    "an idle session runs the auth listing inline");
        } finally {
            handler.shutdown();
            repl.close();
        }
    }

    private static void openParentRelease(FakeClaudeCode fake) {
        try {
            java.nio.file.Files.writeString(fake.path("release-parent"), "release");
        } catch (Exception ignored) {
            // The fake writes into its own temp dir; a missing dir is fine at shutdown.
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T field(Object target, String name, Class<T> type) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(target));
    }

    private static boolean awaitCondition(
            java.util.function.BooleanSupplier condition,
            long timeout,
            TimeUnit unit) throws InterruptedException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }
}
