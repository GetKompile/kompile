package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.ChatWorkspaceStore;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.KompileTranscriptFormat;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.PassthroughStreamParser;
import ai.kompile.cli.main.chat.agent.SubprocessAgentRunner;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.LiveModelDiscovery;
import ai.kompile.cli.main.chat.config.ModelDiscovery;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
class HeadlessPassthroughRunnerTest {
    @TempDir Path directory;
    ChatConfig config(String framework) {
        ChatConfig config = new ChatConfig(null, null, "zai/glm-5", null);
        config.setChatMode("passthrough"); config.setPassthroughAgent(framework); config.setPassthroughManaged(true);
        return config;
    }
    HeadlessAgentRunner.Options options(String session, boolean resume, ChatConfig config, List<HeadlessRunEvent> events) {
        return options("hello", session, resume, config, events);
    }
    HeadlessAgentRunner.Options options(String prompt, String session, boolean resume, ChatConfig config,
                                        List<HeadlessRunEvent> events) {
        return new HeadlessAgentRunner.Options(prompt, session, resume, null, null,
                HeadlessAgentRunner.OutputMode.QUIET, directory, 1000, null, null, null,
                events::add, config, null, false, false, null, false);
    }
    static class Stub extends SubprocessAgentRunner {
        final String framework;
        String restored;
        String prompt;
        Stub(String framework, Path cwd) {
            super(framework, cwd.toString(), false, false, null, 0, null, null, null);
            this.framework = framework;
        }
        @Override public void injectMcpTools() { }
        @Override public void cleanup() { }
        @Override public void cancelHeadless() { }
        @Override public void restoreNativeSession(String id) { restored = id; }
        @Override public NativeResult runHeadless(String prompt, long timeout, Consumer<PassthroughStreamParser.PassthroughEvent> events) {
            this.prompt = prompt;
            events.accept(new PassthroughStreamParser.SessionInit("native-id"));
            events.accept(new PassthroughStreamParser.ThinkingChunk("thinking"));
            events.accept(new PassthroughStreamParser.TextChunk("answer"));
            events.accept(new PassthroughStreamParser.ToolUse("read", "{\"file\":\"one\"}"));
            events.accept(new PassthroughStreamParser.ToolUse("bash", "{\"command\":\"test\"}"));
            events.accept(new PassthroughStreamParser.ToolComplete("read", "ok", 0, false));
            events.accept(new PassthroughStreamParser.ToolComplete("bash", "ok", 0, false));
            return new NativeResult(0, null, "native-id");
        }
    }
    @Test void openingAnOriginalTranscriptResumesExactNativeIdOnTheFirstManagedTurn() throws Exception {
        var workspace = new ai.kompile.cli.common.ChatWorkspaceStore(directory.resolve("workspace.json"));
        var chat = workspace.referenceNativeChat(directory, "codex", "native-id", "codex", "Original");
        var stubs = new ArrayList<Stub>();
        var seeded = new ArrayList<String>();
        var runner = new HeadlessPassthroughRunner(directory.resolve("native"), (framework, cwd, config, skip) -> {
            Stub stub = new Stub(framework, cwd); stubs.add(stub); return stub;
        }, workspace, routed -> null, (framework, turns, cwd) -> { seeded.add(framework); return "native-id"; });
        assertEquals(0, runner.run(options(chat.id(), false, config("codex"), new ArrayList<>())).exitCode());
        assertEquals("native-id", stubs.get(0).restored);
        assertEquals("native-id", runner.loadNativeId(chat.id(), directory, "codex"));
        assertEquals(0, runner.run(options(chat.id(), true, config("codex"), new ArrayList<>())).exitCode());
        assertEquals("native-id", stubs.get(1).restored);
        // Switched to another framework, the chat runs that framework's own session seeded with the
        // chat's transcript; the imported one is kept, and is never itself re-seeded.
        assertEquals(0, runner.run(options(chat.id(), false, config("claude"), new ArrayList<>())).exitCode());
        assertEquals(3, stubs.size());
        assertEquals(List.of("claude"), seeded);
        assertEquals("native-id", stubs.get(2).restored);
        assertEquals("native-id", runner.loadNativeId(chat.id(), directory, "claude"));
        assertEquals("native-id", runner.loadNativeId(chat.id(), directory, "codex"));
    }

    /**
     * An imported chat's source framework keeps history only its own session has, so going back to it
     * resumes that session and hands it every turn other vendors ran meanwhile — once.
     */
    @Test void importedSourceFrameworkIsHandedTheTurnsItMissedWhenTheChatComesBack() throws Exception {
        Path nativeSessions = directory.resolve("native");
        var workspace = new ai.kompile.cli.common.ChatWorkspaceStore(directory.resolve("workspace.json"));
        var chat = workspace.referenceNativeChat(directory, "codex", "native-id", "codex", "Original");
        var stubs = new ArrayList<Stub>();
        var runner = new HeadlessPassthroughRunner(nativeSessions, (framework, cwd, config, skip) -> {
            Stub stub = new Stub(framework, cwd); stubs.add(stub); return stub;
        }, workspace, routed -> null, (framework, turns, cwd) -> "native-id");
        assertEquals(0, runner.run(options("first on codex", chat.id(), false, config("codex"), new ArrayList<>())).exitCode());
        assertEquals("first on codex", stubs.get(0).prompt);

        HeadlessPassthroughRunner.startFreshNativeSession(nativeSessions, chat.id(), directory, "claude");
        assertEquals(0, runner.run(options("while on claude", chat.id(), true, config("claude"), new ArrayList<>())).exitCode());

        HeadlessPassthroughRunner.startFreshNativeSession(nativeSessions, chat.id(), directory, "codex");
        assertEquals(0, runner.run(options("back on codex", chat.id(), true, config("codex"), new ArrayList<>())).exitCode());
        Stub back = stubs.get(2);
        assertEquals("native-id", back.restored, "the source session is resumed, not replaced");
        assertTrue(back.prompt.contains("while on claude"), back.prompt);
        assertFalse(back.prompt.contains("first on codex"), "a turn the source session ran is not repeated");
        assertTrue(back.prompt.endsWith("back on codex"), back.prompt);

        assertEquals(0, runner.run(options("again on codex", chat.id(), true, config("codex"), new ArrayList<>())).exitCode());
        assertEquals("again on codex", stubs.get(3).prompt, "nothing new to catch up on");
    }

    /** A native framework is a vendor: "framework:model" switches it, and its first turn starts its own session. */
    @Test void modelCommandSwitchesTheFrameworkAndItsNativeSession() throws Exception {
        Path nativeSessions = directory.resolve("native");
        var stubs = new ArrayList<Stub>();
        var runner = new HeadlessPassthroughRunner(nativeSessions, (framework, cwd, config, skip) -> {
            Stub stub = new Stub(framework, cwd); stubs.add(stub); return stub;
        }, new ai.kompile.cli.common.ChatWorkspaceStore(directory.resolve("workspace.json")), routed -> null,
                (framework, turns, cwd) -> "native-id");
        String session = UUID.randomUUID().toString();
        assertEquals(0, runner.run(options(session, false, config("opencode"), new ArrayList<>())).exitCode());
        assertEquals("native-id", runner.loadNativeId(session, directory, "opencode"));

        var lists = new ArrayList<String>();
        java.util.function.Function<ChatConfig, ModelDiscovery.Result> live = routed -> {
            lists.add(routed.getPassthroughAgent());
            return ModelDiscovery.Result.success(List.of(new LiveModelDiscovery.Model(
                    "codex".equals(routed.getPassthroughAgent()) ? "gpt-5-codex" : "zai/glm-5", List.of())),
                    List.of("native:" + routed.getPassthroughAgent()));
        };
        // Browsing another framework lists its models without switching.
        ChatConfig chat = ChatConfig.loadSession(session);
        var browse = WebChatInput.parse("{\"version\":1,\"rawInput\":\"\",\"configQuery\":true,\"modelVendor\":\"codex\",\"sessionId\":\"" + session + "\"}");
        var browsed = HeadlessPassthroughRunner.resolveCommand(options(session, true, chat, new ArrayList<>())
                .withWebInput(browse), chat, directory, live, nativeSessions).data().path("model");
        assertEquals("codex", browsed.path("vendor").asText(), browsed.toString());
        assertEquals("gpt-5-codex", browsed.path("models").get(0).path("id").asText());
        assertFalse(browsed.path("models").get(0).path("current").asBoolean());
        assertEquals("opencode", chat.getPassthroughAgent());
        assertTrue(lists.contains("codex"));

        var switched = HeadlessPassthroughRunner.resolveCommand(options(session, true, chat, new ArrayList<>())
                .withWebInput(command(session, "/model codex:GPT-5-CODEX")), chat, directory, live, nativeSessions);
        assertEquals(WebCommandResolver.Status.COMPLETED, switched.status(), switched.text());
        assertEquals("codex", switched.data().path("state").path("framework").asText());
        ChatConfig pinned = ChatConfig.loadSession(session);
        assertEquals("codex", pinned.getPassthroughAgent());
        assertEquals("gpt-5-codex", pinned.getModel());
        assertNull(runner.loadNativeId(session, directory, "codex"), "codex has not started its session yet");

        // The next resumed turn starts codex's own session, seeded with the transcript; opencode's is untouched.
        assertEquals(0, runner.run(options(session, true, pinned, new ArrayList<>())).exitCode());
        assertEquals("codex", stubs.get(1).framework);
        assertEquals("native-id", stubs.get(1).restored);
        assertEquals("native-id", runner.loadNativeId(session, directory, "codex"));
        assertEquals("native-id", runner.loadNativeId(session, directory, "opencode"));

        // A framework the browser cannot run is refused and the chat is unchanged.
        var refused = HeadlessPassthroughRunner.resolveCommand(options(session, true, pinned, new ArrayList<>())
                .withWebInput(command(session, "/model dsh:anything")), pinned, directory, live, nativeSessions);
        assertEquals(WebCommandResolver.Status.NOT_YET_SUPPORTED, refused.status());
        assertEquals("codex", ChatConfig.loadSession(session).getPassthroughAgent());
    }

    @Test void vendorCannotReplaceAnOriginalNativeSessionReference() throws Exception {
        var workspace = new ai.kompile.cli.common.ChatWorkspaceStore(directory.resolve("workspace.json"));
        var chat = workspace.referenceNativeChat(directory, "codex", "original-id", "codex", "Original");
        var stub = new Stub("codex", directory);
        var runner = new HeadlessPassthroughRunner(directory.resolve("native"), (a, b, c, d) -> stub, workspace);
        assertNotEquals(0, runner.run(options(chat.id(), false, config("codex"), new ArrayList<>())).exitCode());
        assertEquals("original-id", stub.restored);
        assertEquals("original-id", runner.loadNativeId(chat.id(), directory, "codex"));
    }

    @Test void nativeToolsStreamBoundedCardsAndCompleteWithTheTerminalDetail() throws Exception {
        for (String framework : List.of("codex", "pi")) {
            var events = new ArrayList<HeadlessRunEvent>();
            var runner = new HeadlessPassthroughRunner(directory.resolve("native"), (agent, cwd, config, skip) -> new Stub(agent, cwd) {
                @Override public NativeResult runHeadless(String prompt, long timeout, Consumer<PassthroughStreamParser.PassthroughEvent> sink) {
                    sink.accept(new PassthroughStreamParser.SessionInit("native-id"));
                    sink.accept(new PassthroughStreamParser.ToolUse("bash", "{\"command\":\"build\"}"));
                    sink.accept(new PassthroughStreamParser.ToolOutput("compiling\n"));
                    sink.accept(new PassthroughStreamParser.ToolOutput("pi".equals(agent) ? "compiling\nlinking\n" : "linking\n"));
                    sink.accept(new PassthroughStreamParser.ToolComplete("bash", "failed", 1, false));
                    sink.accept(new PassthroughStreamParser.ToolUse("read", "{\"file_path\":\"App.java\"}"));
                    sink.accept(new PassthroughStreamParser.ToolComplete("read", "class App {}", 0, false));
                    sink.accept(new PassthroughStreamParser.ToolUse("bash", "{\"command\":\"verbose\"}"));
                    sink.accept(new PassthroughStreamParser.ToolOutput("x".repeat(100_000)));
                    sink.accept(new PassthroughStreamParser.TurnComplete(1000, 0.02, 2, 20, 10, 5, 0));
                    return new NativeResult(0, null, "native-id");
                }
            });
            assertEquals(0, runner.run(options(UUID.randomUUID().toString(), false, config(framework), events)).exitCode());
            var live = events.stream().filter(e -> e.type() == HeadlessRunEvent.Type.TOOL_OUTPUT).toList();
            assertEquals(3, live.size());
            assertEquals("native-1", live.get(0).callId());
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var wire = mapper.readTree(ExecJsonEvents.event(mapper, live.get(0)));
            assertEquals("tool_output", wire.path("type").asText());
            assertEquals("native-1", wire.path("call_id").asText());
            assertEquals(live.get(0).data(), wire.path("detail"));
            assertEquals("compiling\nlinking", live.get(1).data().path("sections").path(0).path("runs").path(0).path("text").asText());
            assertTrue(live.get(2).data().toString().length() < 5000);
            assertTrue(live.get(2).data().path("sections").path(0).has("note"));
            var done = events.stream().filter(e -> e.type() == HeadlessRunEvent.Type.TOOL_COMPLETED).toList();
            assertFalse(done.get(0).ok(), "nonzero native exit must fail even without explicit error flag");
            assertTrue(done.get(0).durationMs() >= 0);
            assertEquals("compiling\nlinking\nfailed", done.get(0).data().path("sections").path(0).path("runs").path(0).path("text").asText());
            assertEquals("read", done.get(1).toolName());
            assertEquals("App.java", done.get(1).data().path("sections").path(0).path("runs").path(0).path("file").asText());
            assertFalse(events.stream().anyMatch(e -> e.type() == HeadlessRunEvent.Type.ASSISTANT_DELTA));
            var started = events.stream().filter(e -> e.type() == HeadlessRunEvent.Type.TOOL_STARTED).findFirst().orElseThrow();
            assertEquals("Bash", started.data().path("displayName").asText());
            assertTrue(started.data().path("action").asText().contains("build"));
            var stats = mapper.readTree(events.stream().filter(e -> e.type() == HeadlessRunEvent.Type.STATS).findFirst().orElseThrow().text());
            assertEquals(1000, stats.path("durationMs").asLong());
            assertEquals(0.02, stats.path("costUsd").asDouble());
            assertEquals(2, stats.path("numTurns").asInt());
            assertEquals(10, stats.path("tokenMetrics").path("tokensPerSecond").asDouble());
        }
    }

    @Test void streamsTypedEventsPinsNativeIdAndRestoresExactly() throws Exception {
        String session = UUID.randomUUID().toString();
        var events = new ArrayList<HeadlessRunEvent>();
        var stubs = new ArrayList<Stub>();
        var runner = new HeadlessPassthroughRunner(directory.resolve("native"), (framework, cwd, config, skip) -> {
            assertTrue(skip, "headless passthrough has no interactive prompt channel and must enable skipPermissions");
            Stub stub = new Stub(framework, cwd); stubs.add(stub); return stub;
        });
        assertEquals(0, runner.run(options(session, false, config("opencode"), events)).exitCode());
        assertEquals("native-id", runner.loadNativeId(session, directory, "opencode"));
        assertEquals("opencode", ChatConfig.loadSession(session).getPassthroughAgent());
        assertTrue(events.stream().anyMatch(e -> e.type() == HeadlessRunEvent.Type.ASSISTANT_DELTA && e.text().equals("answer")));
        var completions = events.stream().filter(e -> e.type() == HeadlessRunEvent.Type.TOOL_COMPLETED).toList();
        assertEquals("native-1", completions.get(0).callId());
        assertEquals("read", completions.get(0).toolName());
        assertTrue(completions.get(0).rawInput().contains("one"));
        assertEquals("native-2", completions.get(1).callId());
        for (int i = 0; i < events.size(); i++) assertEquals(i + 1, events.get(i).sequence());
        assertEquals(0, runner.run(options(session, true, config("opencode"), new ArrayList<>())).exitCode());
        assertEquals("native-id", stubs.get(1).restored);
        assertThrows(java.io.IOException.class, () -> runner.loadNativeId(session, directory, "claude"));
        Path other = java.nio.file.Files.createDirectory(directory.resolve("other"));
        assertThrows(java.io.IOException.class, () -> runner.loadNativeId(session, other, "opencode"));
        assertThrows(java.io.IOException.class, () -> runner.saveNativeId(session, directory, "opencode", "foreign"));
    }
    @Test void commandsAndConfigReadsNeverLaunchNativeWorkOrRequireResumeMapping() {
        var launches = new AtomicInteger();
        var discovered = new ArrayList<String>();
        var runner = new HeadlessPassthroughRunner(directory.resolve("native"), (framework, cwd, config, skip) -> {
            launches.incrementAndGet(); return new Stub(framework, cwd);
        }, new ai.kompile.cli.common.ChatWorkspaceStore(directory.resolve("workspace.json")), routed -> {
            discovered.add(routed.getPassthroughAgent());
            return ModelDiscovery.Result.success(List.of(new LiveModelDiscovery.Model("zai/glm-5", List.of()),
                    new LiveModelDiscovery.Model("zai/glm-4", List.of())), List.of("native:" + routed.getPassthroughAgent()));
        });
        String session = UUID.randomUUID().toString();
        var input = WebChatInput.parse("{\"version\":1,\"rawInput\":\"/model zai/glm-4\",\"sessionId\":\"" + session + "\"}");
        assertEquals(0, runner.run(options(session, true, config("opencode"), new ArrayList<>()).withWebInput(input)).exitCode());
        assertEquals("zai/glm-4", ChatConfig.loadSession(session).getModel());
        assertEquals(List.of("opencode"), discovered);
        assertEquals(0, launches.get());
    }

    @Test void nativeModelMenuIsTheFrameworksLiveListAndSelectionsAreDecidedLikeTheTerminal() throws Exception {
        ModelDiscovery.Result live = ModelDiscovery.Result.success(List.of(
                new LiveModelDiscovery.Model("zai/glm-5", List.of()), new LiveModelDiscovery.Model("zai/glm-4", List.of())),
                List.of("native:opencode"));
        String session = UUID.randomUUID().toString();
        var config = WebChatInput.parse("{\"version\":1,\"rawInput\":\"\",\"configQuery\":true,\"sessionId\":\"" + session + "\"}");
        var menu = HeadlessPassthroughRunner.resolveCommand(options(session, false, config("opencode"), new ArrayList<>())
                .withWebInput(config), config("opencode"), directory, routed -> live);
        var models = menu.data().path("model").path("models");
        assertEquals(2, models.size());
        assertEquals("zai/glm-5", models.get(0).path("id").asText());
        assertTrue(models.get(0).path("current").asBoolean());
        assertEquals("zai/glm-4", models.get(1).path("id").asText());
        assertTrue(menu.data().path("model").path("liveListingAvailable").asBoolean());

        // Listed ids take the list's casing.
        ChatConfig listed = config("opencode");
        HeadlessPassthroughRunner.resolveCommand(options(session, false, listed, new ArrayList<>())
                .withWebInput(command(session, "/model ZAI/GLM-4")), listed, directory, routed -> live);
        assertEquals("zai/glm-4", listed.getModel());

        // A menu index is never persisted as a model id.
        ChatConfig numbered = config("opencode");
        var refused = HeadlessPassthroughRunner.resolveCommand(options(session, false, numbered, new ArrayList<>())
                .withWebInput(command(session, "/model 2")), numbered, directory, routed -> live);
        assertEquals(WebCommandResolver.Status.NOT_YET_SUPPORTED, refused.status());
        assertEquals("zai/glm-5", numbered.getModel());

        // With no live list only the recorded catalog vouches for an id.
        var none = ModelDiscovery.Result.failure(ModelDiscovery.Status.UNSUPPORTED, "no list here", List.of());
        ChatConfig recorded = config("opencode");
        assertEquals(WebCommandResolver.Status.COMPLETED, HeadlessPassthroughRunner.resolveCommand(
                options(session, false, recorded, new ArrayList<>()).withWebInput(command(session, "/model zai/glm-4")),
                recorded, directory, routed -> none).status());
        ChatConfig unlisted = config("opencode");
        var rejected = HeadlessPassthroughRunner.resolveCommand(options(session, false, unlisted, new ArrayList<>())
                .withWebInput(command(session, "/model zai/never-listed")), unlisted, directory, routed -> none);
        assertEquals(WebCommandResolver.Status.NOT_YET_SUPPORTED, rejected.status());
        assertEquals("zai/glm-5", unlisted.getModel());
        var empty = HeadlessPassthroughRunner.resolveCommand(options(session, false, config("opencode"), new ArrayList<>())
                .withWebInput(config), config("opencode"), directory, routed -> none);
        assertEquals(0, empty.data().path("model").path("models").size());
        assertEquals("no list here", empty.data().path("model").path("note").asText());
    }
    @Test void nativeEffortIsTheSelectedModelsLiveVariants() throws Exception {
        ModelDiscovery.Result live = ModelDiscovery.Result.success(List.of(
                new LiveModelDiscovery.Model("zai/glm-5", List.of("high", "max")), new LiveModelDiscovery.Model("zai/glm-4", List.of())),
                List.of("native:opencode"));
        String session = UUID.randomUUID().toString();
        var query = WebChatInput.parse("{\"version\":1,\"rawInput\":\"\",\"configQuery\":true,\"sessionId\":\"" + session + "\"}");
        var snapshot = HeadlessPassthroughRunner.resolveCommand(options(session, false, config("opencode"), new ArrayList<>())
                .withWebInput(query), config("opencode"), directory, routed -> live).data().path("thinking");
        assertTrue(snapshot.path("supported").asBoolean(), snapshot.toString());
        assertEquals(List.of("", "high", "max"), snapshot.path("thinkingOptions").findValuesAsText("value"));

        ChatConfig chosen = config("opencode");
        var applied = HeadlessPassthroughRunner.resolveCommand(options(session, false, chosen, new ArrayList<>())
                .withWebInput(command(session, "/thinking MAX")), chosen, directory, routed -> live);
        assertEquals("max", chosen.getThinking());
        assertEquals("max", applied.data().path("state").path("thinking").asText());
        assertEquals("max", ChatConfig.loadSession(session).getThinking());

        var refused = HeadlessPassthroughRunner.resolveCommand(options(session, false, chosen, new ArrayList<>())
                .withWebInput(command(session, "/thinking low")), chosen, directory, routed -> live);
        assertEquals(WebCommandResolver.Status.INVALID, refused.status());
        assertEquals("max", chosen.getThinking());

        // A model that offers no levels drops the chosen one rather than launching with a flag it rejects.
        HeadlessPassthroughRunner.resolveCommand(options(session, false, chosen, new ArrayList<>())
                .withWebInput(command(session, "/model zai/glm-4")), chosen, directory, routed -> live);
        assertNull(chosen.getThinking());
        var none = HeadlessPassthroughRunner.resolveCommand(options(session, false, chosen, new ArrayList<>())
                .withWebInput(command(session, "/thinking")), chosen, directory, routed -> live).data();
        assertFalse(none.path("supported").asBoolean());
        assertEquals("opencode lists no effort levels for zai/glm-4.", none.path("note").asText());

        ChatConfig cleared = config("opencode"); cleared.setThinking("high");
        HeadlessPassthroughRunner.resolveCommand(options(session, false, cleared, new ArrayList<>())
                .withWebInput(command(session, "/thinking default")), cleared, directory, routed -> live);
        assertNull(cleared.getThinking());
    }
    /** Every switch onto a framework hands it the whole transcript, including turns other vendors ran since. */
    @Test void switchingFrameworksHandsEachNewSessionTheWholeTranscript() throws Exception {
        Path nativeSessions = directory.resolve("native");
        record Seeded(String framework, List<String> contents) { }
        var seeded = new ArrayList<Seeded>();
        var stubs = new ArrayList<Stub>();
        var runner = new HeadlessPassthroughRunner(nativeSessions, (framework, cwd, config, skip) -> {
            Stub stub = new Stub(framework, cwd); stubs.add(stub); return stub;
        }, new ai.kompile.cli.common.ChatWorkspaceStore(directory.resolve("workspace.json")), routed -> null,
                (framework, turns, cwd) -> {
                    assertEquals(directory.toRealPath(), cwd);
                    seeded.add(new Seeded(framework, turns.stream().map(ai.kompile.cli.main.chat.ChatHistory.Turn::content).toList()));
                    return "native-id";
                });
        java.util.function.Function<ChatConfig, ModelDiscovery.Result> live = routed -> ModelDiscovery.Result.success(
                List.of(new LiveModelDiscovery.Model("codex".equals(routed.getPassthroughAgent()) ? "gpt-5-codex" : "zai/glm-5",
                        List.of())), List.of("native:" + routed.getPassthroughAgent()));
        String session = UUID.randomUUID().toString();
        assertEquals(0, runner.run(options(session, false, config("opencode"), new ArrayList<>())).exitCode());
        assertTrue(seeded.isEmpty(), "A chat's first turn has no transcript to hand off");

        ChatConfig chat = ChatConfig.loadSession(session);
        HeadlessPassthroughRunner.resolveCommand(options(session, true, chat, new ArrayList<>())
                .withWebInput(command(session, "/model codex:gpt-5-codex")), chat, directory, live, nativeSessions);
        assertEquals(0, runner.run(options(session, true, ChatConfig.loadSession(session), new ArrayList<>())).exitCode());
        assertEquals("codex", seeded.get(0).framework());
        assertEquals(List.of("hello", "answer"), seeded.get(0).contents());
        assertEquals("native-id", stubs.get(1).restored, "codex resumes the session seeded with the transcript");

        // Back on opencode, its old session would miss the codex turn: it starts over from the whole transcript.
        chat = ChatConfig.loadSession(session);
        HeadlessPassthroughRunner.resolveCommand(options(session, true, chat, new ArrayList<>())
                .withWebInput(command(session, "/model opencode:zai/glm-5")), chat, directory, live, nativeSessions);
        assertNull(runner.loadNativeId(session, directory, "opencode"));
        assertEquals(0, runner.run(options(session, true, ChatConfig.loadSession(session), new ArrayList<>())).exitCode());
        assertEquals("opencode", seeded.get(1).framework());
        assertEquals(List.of("hello", "answer", "hello", "answer"), seeded.get(1).contents());
    }

    @Test void aTranscriptThatCannotBeHandedOffFailsTheTurnInsteadOfStartingEmpty() throws Exception {
        Path nativeSessions = directory.resolve("native");
        var launches = new AtomicInteger();
        var runner = new HeadlessPassthroughRunner(nativeSessions, (framework, cwd, config, skip) -> {
            launches.incrementAndGet(); return new Stub(framework, cwd);
        }, new ai.kompile.cli.common.ChatWorkspaceStore(directory.resolve("workspace.json")), routed -> null,
                (framework, turns, cwd) -> { throw new java.io.IOException("store is read-only"); });
        String session = UUID.randomUUID().toString();
        assertEquals(0, runner.run(options(session, false, config("opencode"), new ArrayList<>())).exitCode());
        HeadlessPassthroughRunner.startFreshNativeSession(nativeSessions, session, directory, "codex");
        var events = new ArrayList<HeadlessRunEvent>();
        assertNotEquals(0, runner.run(options(session, true, config("codex"), events)).exitCode());
        assertEquals(1, launches.get(), "codex never launched without the transcript");
        assertTrue(events.stream().anyMatch(e -> e.type() == HeadlessRunEvent.Type.RUN_FAILED
                && e.message().contains("Could not hand this chat's transcript to codex")
                && e.message().contains("store is read-only")), events.toString());
        assertNull(runner.loadNativeId(session, directory, "codex"), "a failed hand-off leaves codex to retry");
    }

    /** The default standard route is not a dead end: a framework is one more vendor to switch to. */
    @Test void standardChatSwitchesToAFrameworkWhichGetsTheTranscript() throws Exception {
        WebModelCatalog.useDiscovery(routed -> ModelDiscovery.Result.success(List.of(new LiveModelDiscovery.Model(
                "passthrough".equals(routed.getChatMode()) ? "gpt-5-codex" : "base-model", List.of())), List.of("live")));
        try {
            String session = UUID.randomUUID().toString();
            ChatConfig standard = new ChatConfig("custom", null, "base-model", "https://example.test/v1");
            standard.setChatMode("standard");
            standard.bindSession(session);
            var history = new ai.kompile.cli.main.chat.ChatHistory(session);
            history.open(null, "custom", false, directory);
            history.logUserMessage("earlier question");
            history.logAgentResponse("custom", "standard answer", 0);
            history.close();

            var menu = WebCommandResolver.resolve(new WebChatInput(WebChatInput.VERSION, "/model", "", session),
                    directory, new ChatSessionStateStore(), standard, null).data();
            assertTrue(menu.path("vendors").findValuesAsText("vendor").contains("custom"), menu.toString());

            var switched = WebCommandResolver.resolve(new WebChatInput(WebChatInput.VERSION, "/model codex:gpt-5-codex", "", session),
                    directory, new ChatSessionStateStore(), standard, null);
            assertEquals(WebCommandResolver.Status.COMPLETED, switched.status(), switched.text());
            assertTrue(switched.data().path("nativeModelSelection").asBoolean());
            ChatConfig pinned = ChatConfig.loadSession(session);
            assertEquals("passthrough", pinned.getChatMode());
            assertTrue(pinned.isPassthroughManaged());
            assertEquals("codex", pinned.getPassthroughAgent());
            assertEquals("gpt-5-codex", pinned.getModel());
            assertEquals("codex / gpt-5-codex", WebCommandResolver.routeLabel(pinned));

            var seeded = new ArrayList<List<String>>();
            var stubs = new ArrayList<Stub>();
            var runner = new HeadlessPassthroughRunner(
                    ai.kompile.cli.common.KompileHome.homeDirectory().toPath().resolve("conversations/native-sessions"),
                    (framework, cwd, config, skip) -> { Stub stub = new Stub(framework, cwd); stubs.add(stub); return stub; },
                    new ai.kompile.cli.common.ChatWorkspaceStore(directory.resolve("workspace.json")), routed -> null,
                    (framework, turns, cwd) -> {
                        seeded.add(turns.stream().map(ai.kompile.cli.main.chat.ChatHistory.Turn::content).toList());
                        return "native-id";
                    });
            assertEquals(0, runner.run(options(session, true, pinned, new ArrayList<>())).exitCode());
            assertEquals(List.of(List.of("earlier question", "standard answer")), seeded);
            assertEquals("native-id", stubs.get(0).restored);
        } finally {
            WebModelCatalog.useDiscovery(null);
        }
    }

    /** A native chat switches to a standard vendor like any vendor switch; Kompile's harness then runs it. */
    @Test void nativeChatSwitchesToAStandardVendor() throws Exception {
        WebModelCatalog.useDiscovery(routed -> ModelDiscovery.Result.success(
                List.of(new LiveModelDiscovery.Model("claude-opus-5-5", List.of())), List.of("https://example.test/v1/models")));
        LiveModelDiscovery.useClaudeCodeLoginProbe(() -> new LiveModelDiscovery.ClaudeCodeLogin(true, "claude.ai", "max", false));
        try {
            String session = UUID.randomUUID().toString();
            ChatConfig chat = config("opencode");
            chat.bindSession(session);
            java.util.function.Function<ChatConfig, ModelDiscovery.Result> live = routed -> ModelDiscovery.Result.success(
                    List.of(new LiveModelDiscovery.Model("zai/glm-5", List.of())), List.of("native:opencode"));
            var browse = WebChatInput.parse("{\"version\":1,\"rawInput\":\"\",\"configQuery\":true,\"modelVendor\":\"anthropic\",\"sessionId\":\"" + session + "\"}");
            var browsed = HeadlessPassthroughRunner.resolveCommand(options(session, true, chat, new ArrayList<>())
                    .withWebInput(browse), chat, directory, live).data().path("model");
            assertEquals("anthropic", browsed.path("vendor").asText(), browsed.toString());
            assertEquals("claude-opus-5-5", browsed.path("models").get(0).path("id").asText());
            assertTrue(browsed.path("nativeModelSelection").asBoolean(), "browsing leaves the chat on its framework");
            var vendors = browsed.path("vendors").findValuesAsText("vendor");
            assertTrue(vendors.contains("anthropic") && vendors.contains("opencode"), vendors.toString());
            assertEquals("opencode", ChatConfig.loadSession(session).getPassthroughAgent());

            var switched = HeadlessPassthroughRunner.resolveCommand(options(session, true, chat, new ArrayList<>())
                    .withWebInput(command(session, "/model anthropic:claude-opus-5-5")), chat, directory, live);
            assertEquals(WebCommandResolver.Status.INTERACTION_REQUIRED, switched.status(), switched.text());
            ChatConfig pinned = ChatConfig.loadSession(session);
            assertEquals("standard", pinned.getChatMode());
            assertEquals("anthropic", pinned.getProvider());
            assertEquals("claude-opus-5-5", pinned.getModel());
            assertEquals("anthropic / claude-opus-5-5", WebCommandResolver.routeLabel(pinned));
        } finally {
            WebModelCatalog.useDiscovery(null);
            LiveModelDiscovery.useClaudeCodeLoginProbe(null);
        }
    }

    /** A codex store holding one session, "native-id", run in {@code cwd}. */
    private static ChatSourceRegistry codexStore(Path cwd) {
        return ChatSourceRegistry.of(List.of(new ChatSourceAdapter() {
            public String id() { return "codex"; }
            public String displayName() { return "Codex"; }
            public SourceInfo discover() { throw new AssertionError("Carry-over reads one session, never the store"); }
            public List<ChatSessionSummary> list() { throw new AssertionError("Carry-over reads one session, never the store"); }
            public Optional<Path> resolveWorkingDirectory(String id) {
                return "native-id".equals(id) ? Optional.of(cwd) : Optional.empty();
            }
            public List<ChatTurn> readTurns(String id) {
                assertEquals("native-id", id);
                return List.of(new ChatTurn("user", "question"), new ChatTurn("assistant", "reply"));
            }
        }));
    }

    private static List<String> contents(String session) throws java.io.IOException {
        return new ChatHistory(session).readTurns().stream().map(ChatHistory.Turn::content).toList();
    }

    /**
     * A vendor chat opened in Kompile chat gets the vendor's turns in its own transcript once, and choosing
     * the vendor's framework afterwards resumes the original session, handed only the Kompile turns.
     */
    @Test void vendorChatOpenedInKompileChatCarriesItsTurnsOverOnceAndTheVendorStillResumesIt() throws Exception {
        Path nativeSessions = directory.resolve("native");
        var workspace = new ChatWorkspaceStore(directory.resolve("workspace.json"));
        var chat = workspace.referenceNativeChat(directory, "codex", "native-id", "standard", "Original");
        var sources = codexStore(directory);
        assertTrue(HeadlessPassthroughRunner.carryOverNativeTranscript(nativeSessions, workspace, sources, chat.id(), directory));
        assertEquals(List.of("question", "reply"), contents(chat.id()));
        assertTrue(KompileTranscriptFormat.carriesOver(new ChatHistory(chat.id()).getTranscriptFile(), "codex", "native-id"));
        assertFalse(HeadlessPassthroughRunner.carryOverNativeTranscript(nativeSessions, workspace, sources, chat.id(), directory));
        assertEquals(List.of("question", "reply"), contents(chat.id()), "carried over once");

        ChatHistory kompile = new ChatHistory(chat.id());
        kompile.open("(local)", "coder", false, directory);
        kompile.logUserMessage("on kompile");
        kompile.logAssistantMessage("kompile answer", 0, 0);
        kompile.close();

        // Choosing codex in the model menu.
        HeadlessPassthroughRunner.startFreshNativeSession(nativeSessions, chat.id(), directory, "codex");
        var stubs = new ArrayList<Stub>();
        var runner = new HeadlessPassthroughRunner(nativeSessions, (framework, cwd, config, skip) -> {
            Stub stub = new Stub(framework, cwd); stubs.add(stub); return stub;
        }, workspace, routed -> null, (framework, turns, cwd) -> { throw new AssertionError("The original session is resumed, not re-seeded"); },
                sources);
        assertEquals(0, runner.run(options("hello", chat.id(), true, config("codex"), new ArrayList<>())).exitCode());
        Stub codex = stubs.get(0);
        assertEquals("native-id", codex.restored);
        assertTrue(codex.prompt.contains("on kompile") && codex.prompt.contains("kompile answer"), codex.prompt);
        assertFalse(codex.prompt.contains("question"), "turns codex already has are not repeated");
        assertTrue(codex.prompt.endsWith("hello"), codex.prompt);
        assertEquals(List.of("question", "reply", "on kompile", "kompile answer", "hello", "answer"), contents(chat.id()));
    }

    /** Switched to the vendor before any Kompile turn, the chat's transcript still gets the vendor's turns first. */
    @Test void switchingToTheVendorBeforeAKompileTurnStillCarriesTheHistoryOver() throws Exception {
        Path nativeSessions = directory.resolve("native");
        var workspace = new ChatWorkspaceStore(directory.resolve("workspace.json"));
        var chat = workspace.referenceNativeChat(directory, "codex", "native-id", "standard", "Original");
        HeadlessPassthroughRunner.startFreshNativeSession(nativeSessions, chat.id(), directory, "codex");
        var stubs = new ArrayList<Stub>();
        var runner = new HeadlessPassthroughRunner(nativeSessions, (framework, cwd, config, skip) -> {
            Stub stub = new Stub(framework, cwd); stubs.add(stub); return stub;
        }, workspace, routed -> null, (framework, turns, cwd) -> { throw new AssertionError("Must not re-seed"); },
                codexStore(directory));
        assertEquals(0, runner.run(options("hello", chat.id(), false, config("codex"), new ArrayList<>())).exitCode());
        assertEquals("native-id", stubs.get(0).restored);
        assertEquals("hello", stubs.get(0).prompt, "codex already holds its own turns");
        assertEquals(List.of("question", "reply", "hello", "answer"), contents(chat.id()));
    }

    @Test void chatsOpenedOnTheVendorFrameworkAreNotCarriedOver() throws Exception {
        var workspace = new ChatWorkspaceStore(directory.resolve("workspace.json"));
        var chat = workspace.referenceNativeChat(directory, "codex", "native-id", "codex", "Original");
        assertFalse(HeadlessPassthroughRunner.carryOverNativeTranscript(directory.resolve("native"), workspace,
                codexStore(directory), chat.id(), directory));
        assertFalse(ChatHistory.exists(chat.id()));
        assertFalse(HeadlessPassthroughRunner.carryOverNativeTranscript(directory.resolve("native"), workspace,
                codexStore(directory), UUID.randomUUID().toString(), directory), "not a workspace chat");
    }

    @Test void aVendorSessionFromAnotherFolderFailsInsteadOfStartingWithoutItsHistory() throws Exception {
        Path other = java.nio.file.Files.createDirectory(directory.resolve("other"));
        var workspace = new ChatWorkspaceStore(directory.resolve("workspace.json"));
        var chat = workspace.referenceNativeChat(directory, "codex", "native-id", "standard", "Original");
        assertThrows(java.io.IOException.class, () -> HeadlessPassthroughRunner.carryOverNativeTranscript(
                directory.resolve("native"), workspace, codexStore(other), chat.id(), directory));
        assertFalse(ChatHistory.exists(chat.id()));
    }

    private static WebChatInput command(String session, String raw) {
        return WebChatInput.parse("{\"version\":1,\"rawInput\":\"" + raw + "\",\"sessionId\":\"" + session + "\"}");
    }
    /** Session-keyed reports answer in a native chat; listings of Kompile's own agent and tools do not. */
    @Test void nativeChatsAnswerSessionReportsButNotKompileAgentListings() throws Exception {
        String session = UUID.randomUUID().toString();
        ChatConfig nativeChat = config("claude");
        java.util.function.Function<String, WebCommandResolver.Resolution> resolve = raw -> {
            try {
                return HeadlessPassthroughRunner.resolveCommand(options(session, false, nativeChat, new ArrayList<>())
                        .withWebInput(command(session, raw)), nativeChat, directory,
                        routed -> { fail("A report never lists models"); return null; });
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
        for (String report : List.of("/todos", "/progress-reports", "/timeline", "/diffs", "/dashboard-tasks", "/crawl")) {
            var answer = resolve.apply(report);
            assertEquals(WebCommandResolver.Status.COMPLETED, answer.status(), report + ": " + answer.text());
        }
        for (String listing : List.of("/tools", "/agents", "/status", "/tool read {}")) {
            assertEquals(WebCommandResolver.Status.NOT_YET_SUPPORTED, resolve.apply(listing).status(), listing);
        }
    }

    @Test void missingResumeMappingAndUnsupportedRoutesFailClosed() {
        var runner = new HeadlessPassthroughRunner(directory.resolve("native"), (a, b, c, d) -> { fail("Must not launch"); return null; });
        assertNotEquals(0, runner.run(options(UUID.randomUUID().toString(), true, config("claude"), new ArrayList<>())).exitCode());
        assertNotEquals(0, runner.run(options(UUID.randomUUID().toString(), false, config("unknown"), new ArrayList<>())).exitCode());
        var direct = config("claude"); direct.setPassthroughManaged(false);
        assertNotEquals(0, runner.run(options(UUID.randomUUID().toString(), false, direct, new ArrayList<>())).exitCode());
    }

    /** A fresh web turn on a vendor route titles the session: the first prompt now, like the standard runner. */
    @Test void aFreshWebTurnTitlesTheSessionFromItsFirstPrompt() throws Exception {
        var stubs = new ArrayList<Stub>();
        var runner = new HeadlessPassthroughRunner(directory.resolve("native"), (framework, cwd, cfg, skip) -> {
            Stub stub = new Stub(framework, cwd); stubs.add(stub); return stub;
        }, new ChatWorkspaceStore(directory.resolve("workspace.json")), routed -> null, (f, t, c) -> "native-id");
        String session = UUID.randomUUID().toString();
        var events = new ArrayList<HeadlessRunEvent>();
        assertEquals(0, runner.run(options(session, false, config("qwen"), events)
                .withWebInput(command(session, "Fix authentication fast"))).exitCode());
        var titles = events.stream().filter(event -> event.type() == HeadlessRunEvent.Type.SESSION_TITLE).toList();
        assertEquals(1, titles.size());
        assertEquals("Fix authentication fast", titles.get(0).text());
        assertEquals("Fix authentication fast", new ChatHistory(session).readSessionTitle());
        // The stored title survives later turns; no second generation on an existing title.
        var resumed = new ArrayList<HeadlessRunEvent>();
        assertEquals(0, runner.run(options("again", session, true, config("qwen"), resumed)
                .withWebInput(command(session, "again"))).exitCode());
        var resumedTitles = resumed.stream().filter(event -> event.type() == HeadlessRunEvent.Type.SESSION_TITLE).toList();
        assertEquals(1, resumedTitles.size());
        assertEquals("Fix authentication fast", resumedTitles.get(0).text());
    }

    @Test void persistentWorkerReusesOneRunnerAcrossTurnsAndCancelsWithoutClosing() throws Exception {
        var created = new AtomicInteger();
        var injected = new AtomicInteger();
        var cleaned = new AtomicInteger();
        var cancelled = new AtomicInteger();
        var turnCount = new AtomicInteger();
        var cancelTurnEntered = new java.util.concurrent.CountDownLatch(1);
        var cancelTurnReleased = new java.util.concurrent.CountDownLatch(1);

        SubprocessAgentRunner persistentStub = new SubprocessAgentRunner("agy", directory.toString(),
                false, false, null, 0, null, null, null) {
            @Override public void injectMcpTools() { injected.incrementAndGet(); }
            @Override public void cleanup() { cleaned.incrementAndGet(); }
            @Override public void cancelHeadless() {
                cancelled.incrementAndGet();
                cancelTurnReleased.countDown();
            }
            @Override public void restoreNativeSession(String id) { }
            @Override public NativeResult runHeadless(String prompt, long timeout,
                                                      Consumer<PassthroughStreamParser.PassthroughEvent> events) {
                int n = turnCount.incrementAndGet();
                events.accept(new PassthroughStreamParser.SessionInit("agy-native-1"));
                if ("cancel-me".equals(prompt)) {
                    cancelTurnEntered.countDown();
                    try { cancelTurnReleased.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    return new NativeResult(130, "cancelled", "agy-native-1");
                }
                events.accept(new PassthroughStreamParser.TextChunk("reply-" + n + ":" + prompt));
                return new NativeResult(0, null, "agy-native-1");
            }
        };

        var runner = new HeadlessPassthroughRunner(directory.resolve("native"), (framework, cwd, cfg, skip) -> {
            created.incrementAndGet();
            return persistentStub;
        }, new ChatWorkspaceStore(directory.resolve("workspace.json")), routed -> null, (f, t, c) -> "agy-native-1");

        String session = UUID.randomUUID().toString();
        var inPipe = new java.io.PipedOutputStream();
        var workerIn = new java.io.PipedInputStream(inPipe, 65_536);
        var outPipe = new java.io.PipedOutputStream();
        var workerOut = new java.io.PipedInputStream(outPipe, 65_536);
        var errOut = new java.io.ByteArrayOutputStream();

        HeadlessAgentRunner.Options baseOpts = new HeadlessAgentRunner.Options(
                "", session, false, "agy", null, HeadlessAgentRunner.OutputMode.JSON,
                directory, 10_000, null, null, null, null, config("agy"),
                null, false, false, null, true);

        var workerDone = java.util.concurrent.CompletableFuture.supplyAsync(() -> runner.runWorker(
                baseOpts, workerIn,
                new java.io.PrintStream(outPipe, true, java.nio.charset.StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, java.nio.charset.StandardCharsets.UTF_8)));

        var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                workerOut, java.nio.charset.StandardCharsets.UTF_8));
        String readyLine = reader.readLine();
        assertNotNull(readyLine);
        assertTrue(readyLine.contains("\"type\":\"worker_ready\""), readyLine);

        // Turn 1
        inPipe.write(("{\"version\":1,\"action\":\"turn\",\"rawInput\":\"one\",\"sessionId\":\"" + session + "\"}\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        inPipe.flush();
        String t1Result = null;
        for (String line; (line = reader.readLine()) != null; ) {
            if (line.contains("\"type\":\"result\"")) { t1Result = line; break; }
        }
        assertNotNull(t1Result);
        assertTrue(t1Result.contains("reply-1:one"), t1Result);
        assertEquals(0, cleaned.get(), "worker must NOT call cleanup() between turns");

        // Turn 2: cancelled mid-flight cooperatively
        inPipe.write(("{\"version\":1,\"action\":\"turn\",\"rawInput\":\"cancel-me\",\"sessionId\":\"" + session + "\"}\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        inPipe.flush();
        assertTrue(cancelTurnEntered.await(5, java.util.concurrent.TimeUnit.SECONDS));
        inPipe.write("{\"version\":1,\"action\":\"cancel\"}\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        inPipe.flush();
        String cancelTerminal = null;
        for (String line; (line = reader.readLine()) != null; ) {
            if (line.contains("\"type\":\"error\"")) { cancelTerminal = line; break; }
        }
        assertNotNull(cancelTerminal);
        assertEquals(0, cleaned.get(), "cooperative cancel must NOT destroy the runner");

        // Turn 3: still reuses the exact same runner!
        inPipe.write(("{\"version\":1,\"action\":\"turn\",\"rawInput\":\"three\",\"sessionId\":\"" + session + "\"}\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        inPipe.flush();
        String t3Result = null;
        for (String line; (line = reader.readLine()) != null; ) {
            if (line.contains("\"type\":\"result\"")) { t3Result = line; break; }
        }
        assertNotNull(t3Result);
        assertTrue(t3Result.contains("reply-3:three"), t3Result);

        assertEquals(1, created.get(), "all 3 turns must share one SubprocessAgentRunner");
        assertEquals(1, injected.get(), "MCP tools must be injected once for the worker lifetime");
        assertEquals(0, cleaned.get(), "cleanup() must wait until worker shutdown");

        inPipe.write("{\"version\":1,\"action\":\"close\"}\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        inPipe.flush();
        inPipe.close();
        assertEquals(0, workerDone.get(5, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(1, cleaned.get(), "cleanup() must run once when the worker exits");
    }

    @Test void unreadableAgySessionImportsThirdPartyTranscriptAndRecoversIntoFreshSession() throws Exception {
        Path nativeSessions = directory.resolve("native");
        var workspace = new ChatWorkspaceStore(directory.resolve("workspace.json"));
        String brokenNativeId = "a12d71aa-9b77-4676-b906-cfa41ad6a034";
        var chat = workspace.referenceNativeChat(directory, "agy", brokenNativeId, "agy", "Windows Desktop Chat");

        ChatSourceRegistry customSources = ChatSourceRegistry.of(List.of(new ChatSourceAdapter() {
            @Override public String id() { return "agy"; }
            @Override public String displayName() { return "Antigravity"; }
            @Override public SourceInfo discover() { throw new AssertionError("Recovery reads one session, never the store"); }
            @Override public List<ChatSessionSummary> list() { throw new AssertionError("Recovery reads one session, never the store"); }
            @Override public Optional<Path> resolveWorkingDirectory(String id) { return Optional.of(directory); }
            @Override public List<ChatTurn> readTurns(String id) {
                return brokenNativeId.equals(id)
                        ? List.of(
                                new ChatTurn("user", "original question"),
                                new ChatTurn("assistant", "original answer"))
                        : List.of();
            }
        }));

        var prompts = new ArrayList<String>();
        var runner = new HeadlessPassthroughRunner(nativeSessions, (framework, cwd, cfg, skip) ->
                new SubprocessAgentRunner(framework, cwd.toString(), false, false, null, 0, null, null, null) {
                    String currentNativeId;
                    @Override public void injectMcpTools() { }
                    @Override public void cleanup() { }
                    @Override public void cancelHeadless() { }
                    @Override public void restoreNativeSession(String id) { currentNativeId = id; }
                    @Override public void resetNativeSession() { currentNativeId = null; }
                    @Override public NativeResult runHeadless(String prompt, long timeout,
                                                              Consumer<PassthroughStreamParser.PassthroughEvent> events) {
                        prompts.add(prompt);
                        if (brokenNativeId.equals(currentNativeId)) {
                            return new NativeResult(1, "Failed to read session " + brokenNativeId
                                    + "; retry, or load it with session/load", brokenNativeId);
                        }
                        events.accept(new PassthroughStreamParser.SessionInit("agy-fresh-2"));
                        events.accept(new PassthroughStreamParser.TextChunk("recovered reply"));
                        return new NativeResult(0, null, "agy-fresh-2");
                    }
                }, workspace, routed -> null, (f, t, c) -> "unused", customSources);

        var events = new ArrayList<HeadlessRunEvent>();
        var result = runner.run(options("keep going", chat.id(), true, config("agy"), events));
        assertEquals(0, result.exitCode());
        assertEquals("recovered reply", result.text());
        assertEquals(2, prompts.size(), "must retry with recovered history after unreadable session");
        assertTrue(prompts.get(1).contains("original question"), prompts.get(1));
        assertTrue(prompts.get(1).contains("original answer"), prompts.get(1));
        assertTrue(prompts.get(1).endsWith("keep going"), prompts.get(1));
        assertEquals("agy-fresh-2", runner.loadNativeId(chat.id(), directory, "agy"));

        var turn2 = runner.run(options("next turn", chat.id(), true, config("agy"), events));
        assertEquals(0, turn2.exitCode());
        assertEquals("recovered reply", turn2.text());
        assertEquals(3, prompts.size(), "subsequent turn must resume the recovered session directly");
        assertEquals("next turn", prompts.get(2));
    }

    @Test void agyWorkerEnablesSkipPermissionsEvenWhenAutoApproveOptionIsFalse() throws Exception {
        var observedSkip = new ArrayList<Boolean>();
        var runner = new HeadlessPassthroughRunner(directory.resolve("native"), (framework, cwd, cfg, skip) -> {
            observedSkip.add(skip);
            return new Stub(framework, cwd);
        }, new ChatWorkspaceStore(directory.resolve("workspace.json")), routed -> null, (f, t, c) -> "agy-native-1");

        String session = UUID.randomUUID().toString();
        var inPipe = new java.io.PipedOutputStream();
        var workerIn = new java.io.PipedInputStream(inPipe, 65_536);
        var outPipe = new java.io.PipedOutputStream();
        var workerOut = new java.io.PipedInputStream(outPipe, 65_536);
        var errOut = new java.io.ByteArrayOutputStream();

        HeadlessAgentRunner.Options baseOpts = new HeadlessAgentRunner.Options(
                "", session, false, "agy", null, HeadlessAgentRunner.OutputMode.JSON,
                directory, 10_000, null, null, null, null, config("agy"),
                null, false, false, null, false);

        var workerDone = java.util.concurrent.CompletableFuture.supplyAsync(() -> runner.runWorker(
                baseOpts, workerIn,
                new java.io.PrintStream(outPipe, true, java.nio.charset.StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, java.nio.charset.StandardCharsets.UTF_8)));

        var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                workerOut, java.nio.charset.StandardCharsets.UTF_8));
        assertNotNull(reader.readLine());

        inPipe.write(("{\"version\":1,\"action\":\"turn\",\"rawInput\":\"run bash\",\"sessionId\":\"" + session + "\"}\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        inPipe.flush();
        for (String line; (line = reader.readLine()) != null; ) {
            if (line.contains("\"type\":\"result\"")) break;
        }
        inPipe.write("{\"version\":1,\"action\":\"close\"}\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        inPipe.flush();
        inPipe.close();
        assertEquals(0, workerDone.get(5, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(List.of(true), observedSkip,
                "agy passthrough worker must pass skipPermissions=true so ACP does not auto-reject mcp tools");
    }

    @Test void liveStatusToolUpdatesActivityAndControlsFlowThroughPersistentWorker() throws Exception {
        String session = UUID.randomUUID().toString();
        Path procDir = directory.resolve(".kompile").resolve("process-output").resolve(session);
        java.nio.file.Files.createDirectories(procDir);
        java.nio.file.Files.writeString(procDir.resolve("processes.json"), """
                {
                  "version": 1,
                  "processes": [
                    {
                      "id": "proc-001",
                      "command": "mvn test",
                      "description": "Running build",
                      "state": "RUNNING",
                      "pid": %d,
                      "startTime": "2027-01-01T00:00:00Z"
                    }
                  ]
                }
                """.formatted(ProcessHandle.current().pid()));

        var firstTurnStarted = new java.util.concurrent.CountDownLatch(1);
        var releaseFirstTurn = new java.util.concurrent.CountDownLatch(1);
        var observedPrompts = new java.util.concurrent.CopyOnWriteArrayList<String>();

        SubprocessAgentRunner stub = new SubprocessAgentRunner("agy", directory.toString(),
                false, false, null, 0, null, null, null) {
            @Override public void injectMcpTools() { }
            @Override public void cleanup() { }
            @Override public void cancelHeadless() { releaseFirstTurn.countDown(); }
            @Override public void restoreNativeSession(String id) { }
            @Override public NativeResult runHeadless(String prompt, long timeout,
                                                      Consumer<PassthroughStreamParser.PassthroughEvent> events) {
                observedPrompts.add(prompt);
                events.accept(new PassthroughStreamParser.SessionInit("agy-live-1"));
                if ("first turn".equals(prompt)) {
                    events.accept(new PassthroughStreamParser.ToolUse("tc-1", "tool", "{}"));
                    events.accept(new PassthroughStreamParser.ToolUpdate("tc-1", "mcp_kompile_bash", "{\"command\":\"mvn test\"}"));
                    events.accept(new PassthroughStreamParser.ToolOutput("tc-1", "mcp_kompile_bash", "Compiling module..."));
                    firstTurnStarted.countDown();
                    try { releaseFirstTurn.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    events.accept(new PassthroughStreamParser.ToolComplete("tc-1", "mcp_kompile_bash", "BUILD SUCCESS", 0, false));
                    events.accept(new PassthroughStreamParser.TextChunk("first done"));
                    return new NativeResult(0, null, "agy-live-1");
                }
                events.accept(new PassthroughStreamParser.TextChunk("followup done:" + prompt));
                return new NativeResult(0, null, "agy-live-1");
            }
        };

        var runner = new HeadlessPassthroughRunner(directory.resolve("native"), (framework, cwd, cfg, skip) -> stub,
                new ChatWorkspaceStore(directory.resolve("workspace.json")), routed -> null, (f, t, c) -> "agy-live-1");

        var inPipe = new java.io.PipedOutputStream();
        var workerIn = new java.io.PipedInputStream(inPipe, 65_536);
        var outPipe = new java.io.PipedOutputStream();
        var workerOut = new java.io.PipedInputStream(outPipe, 65_536);
        var errOut = new java.io.ByteArrayOutputStream();

        HeadlessAgentRunner.Options baseOpts = new HeadlessAgentRunner.Options(
                "", session, false, "agy", null, HeadlessAgentRunner.OutputMode.JSON,
                directory, 10_000, null, null, null, null, config("agy"),
                null, false, false, null, true);

        var workerDone = java.util.concurrent.CompletableFuture.supplyAsync(() -> runner.runWorker(
                baseOpts, workerIn,
                new java.io.PrintStream(outPipe, true, java.nio.charset.StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, java.nio.charset.StandardCharsets.UTF_8)));

        var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                workerOut, java.nio.charset.StandardCharsets.UTF_8));
        String ready = reader.readLine();
        assertNotNull(ready);
        assertTrue(ready.contains("\"type\":\"worker_ready\""), ready);

        inPipe.write(("{\"version\":1,\"action\":\"turn\",\"rawInput\":\"first turn\",\"sessionId\":\"" + session + "\"}\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        inPipe.flush();

        assertTrue(firstTurnStarted.await(5, java.util.concurrent.TimeUnit.SECONDS), "first turn must start");

        // Send a live follow-up and a process_list control while the first turn is still running.
        inPipe.write("{\"version\":1,\"requestId\":\"r-in\",\"action\":\"input\",\"text\":\"queued followup\"}\n"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        inPipe.write("{\"version\":1,\"requestId\":\"r-ls\",\"action\":\"process_list\"}\n"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        inPipe.flush();

        // Wait until the worker emits both control acks before releasing the first turn.
        var emitted = new ArrayList<String>();
        boolean sawInputAck = false;
        boolean sawListAck = false;
        while ((!sawInputAck || !sawListAck)) {
            String line = reader.readLine();
            assertNotNull(line, "unexpected EOF waiting for live controls: " + emitted);
            emitted.add(line);
            if (line.contains("\"requestId\":\"r-in\"")) sawInputAck = true;
            if (line.contains("\"requestId\":\"r-ls\"")) sawListAck = true;
        }
        releaseFirstTurn.countDown();

        for (String line; (line = reader.readLine()) != null; ) {
            emitted.add(line);
            if (line.contains("\"type\":\"result\"")) break;
        }

        inPipe.write("{\"version\":1,\"action\":\"close\"}\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        inPipe.flush();
        inPipe.close();
        assertEquals(0, workerDone.get(5, java.util.concurrent.TimeUnit.SECONDS));

        assertEquals(List.of("first turn", "queued followup"), observedPrompts,
                "queued live input must run before the turn completes");
        assertTrue(emitted.stream().anyMatch(l -> l.contains("\"type\":\"status\"")), emitted.toString());
        assertTrue(emitted.stream().anyMatch(l -> l.contains("\"type\":\"activity\"")
                && l.contains("\"controlsOpen\":true") && l.contains("\"proc-001\"")), emitted.toString());
        assertTrue(emitted.stream().anyMatch(l -> l.contains("\"type\":\"tool_start\"")
                && l.contains("\"call_id\":\"native-1\"") && l.contains("\"name\":\"mcp_kompile_bash\"")), emitted.toString());
        assertTrue(emitted.stream().anyMatch(l -> l.contains("\"type\":\"tool_output\"")
                && l.contains("\"call_id\":\"native-1\"") && l.contains("Compiling module...")), emitted.toString());
        assertTrue(emitted.stream().anyMatch(l -> l.contains("\"type\":\"tool\"")
                && l.contains("\"call_id\":\"native-1\"") && l.contains("\"name\":\"mcp_kompile_bash\"") && l.contains("\"ok\":true")), emitted.toString());
        assertTrue(emitted.stream().anyMatch(l -> l.contains("\"type\":\"control\"")
                && l.contains("\"requestId\":\"r-ls\"") && l.contains("1 process(es)")), emitted.toString());
        assertTrue(emitted.stream().anyMatch(l -> l.contains("\"type\":\"turn_complete\"")), emitted.toString());
        assertTrue(emitted.stream().anyMatch(l -> l.contains("\"type\":\"turn_started\"")), emitted.toString());
        assertTrue(emitted.stream().anyMatch(l -> l.contains("\"type\":\"result\"") && l.contains("followup done:queued followup")), emitted.toString());
    }
}
