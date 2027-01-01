/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** agy's ACP transport against {@link FakeAcpServer}. */
class AgyAcpSessionTest {

    @TempDir
    Path dir;
    private Path fake;
    private Path log;

    @BeforeEach
    void writeFake() throws IOException {
        fake = FakeAcpServer.write(dir);
        log = dir.resolve("acp.log");
    }

    private AgyAcpSession.Launch launch(String identity, boolean skipPermissions, Map<String, String> extra,
                                        List<AgyAcpSession.McpServer> mcpServers) {
        return launch(identity, skipPermissions, extra, mcpServers, null);
    }

    private AgyAcpSession.Launch launch(String identity, boolean skipPermissions, Map<String, String> extra,
                                        List<AgyAcpSession.McpServer> mcpServers, String systemPromptAppend) {
        return new AgyAcpSession.Launch(fake.toString(), List.of("acp", "--flag"), dir, environment -> {
            environment.put("FAKE_ACP_LOG", log.toString());
            // The login comes from this launch alone, and agy's sign-in records from an empty home.
            List.of("GEMINI_API_KEY", "GOOGLE_API_KEY", "AGY_ADC_AUTH").forEach(environment::remove);
            environment.put("GEMINI_HOME", dir.toString());
            environment.putAll(extra);
            return List.of();
        }, identity, skipPermissions, mcpServers, systemPromptAppend);
    }

    private AgyAcpSession.Launch launch(String identity, boolean skipPermissions, Map<String, String> extra) {
        return launch(identity, skipPermissions, extra, List.of());
    }

    private AgyAcpSession.Launch launch(String identity) {
        return launch(identity, true, Map.of());
    }

    private List<String> logLines() throws IOException {
        return FakeAcpServer.logLines(log);
    }

    private long count(String prefix) throws IOException {
        return FakeAcpServer.count(log, prefix);
    }

    private static BooleanSupplier after(long millis) {
        long start = System.nanoTime();
        return () -> System.nanoTime() - start > millis * 1_000_000L;
    }

    @Test
    void aTurnStreamsItsEventsAndReportsItsOwnUsage() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            assertEquals("S1", session.open(launch("a"), null));
            assertEquals("gemini-3.8-flash", session.currentModel());
            List<AcpEvent> events = new CopyOnWriteArrayList<>();

            AgyAcpSession.TurnResult result = session.prompt("hi", events::add, () -> false, 10_000);

            assertEquals("Hello world", result.text(), "another session's chunk is not this turn's text");
            assertEquals("end_turn", result.stopReason());
            assertEquals(10, result.inputTokens());
            assertEquals(5, result.outputTokens());
            assertEquals(3, result.cacheReadTokens());
            assertEquals(1, result.cacheWriteTokens());
            assertEquals(2, result.thoughtTokens());
            assertEquals(List.of(
                    new AcpEvent.ToolStarted("t1", "read_file", "{\"Path\":\"a.txt\"}"),
                    new AcpEvent.ToolFinished("t1", "read_file", "file body", false),
                    new AcpEvent.Thought("pondering"),
                    new AcpEvent.Text("Hello "),
                    new AcpEvent.Text("world")), events.subList(0, 5));
            AcpEvent.TurnUsage done = assertInstanceOf(AcpEvent.TurnUsage.class, events.get(5));
            assertEquals(10, done.inputTokens());
            assertEquals(5, done.outputTokens());
            assertEquals(3, done.cacheReadTokens());
            assertEquals(1, done.cacheWriteTokens());
            assertEquals(2, done.thoughtTokens());
            assertEquals(6, events.size());
            assertTrue(logLines().contains("ARGS acp --flag"), logLines().toString());
            assertTrue(logLines().stream().anyMatch(line -> line.startsWith("ANSWER")
                    && line.contains("\"id\":\"p1\"") && line.contains("\"optionId\":\"allow\"")),
                    "the permission request is answered under its own string id: " + logLines());
        }
    }

    @Test
    void aPromptBeyondTheArgvLimitTravelsWholeInOneFrame() throws Exception {
        // 300k chars: past Linux's 128 KiB single-argument limit that once failed agy's exec (E2BIG).
        String prompt = "seed:".repeat(60_000);
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch("a"), null);
            assertEquals("Hello world", session.prompt(prompt, event -> { }, () -> false, 10_000).text());
            long frame = logLines().stream().filter(line -> line.startsWith("PROMPTLEN "))
                    .mapToLong(line -> Long.parseLong(line.substring("PROMPTLEN ".length()))).max().orElse(0);
            assertTrue(frame > prompt.length(), "the whole prompt arrived in one line: " + frame);
        }
    }

    @Test
    void withoutSkipPermissionsAToolRequestIsRejected() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch("a", false, Map.of()), null);
            session.prompt("hi", event -> { }, () -> false, 10_000);
            assertTrue(logLines().stream().anyMatch(line -> line.startsWith("ANSWER")
                    && line.contains("\"optionId\":\"deny\"")), logLines().toString());
        }
    }

    @Test
    void cancelEndsTheTurnAndKeepsTheServerAndSessionUsable() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            String sessionId = session.open(launch("a"), null);
            AgyAcpSession.TurnFailedException cancelled = assertThrows(AgyAcpSession.TurnFailedException.class,
                    () -> session.prompt("SLOW", event -> { }, after(300), 10_000));
            assertEquals(AgyAcpSession.TurnFailedException.Kind.CANCELLED, cancelled.kind());
            assertEquals(1, count("METHOD session/cancel"));

            assertEquals("Hello world", session.prompt("again", event -> { }, () -> false, 10_000).text());
            assertTrue(session.isRunning());
            assertEquals(sessionId, session.sessionId());
            assertEquals(1, count("ARGS"), "cancel does not restart the server");
        }
    }

    @Test
    void stoppingTheServerAfterACancelRequestIsReportedAsACancel() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch("a"), null);
            AtomicBoolean cancelled = new AtomicBoolean();
            Process server = session.process();
            Thread killer = new Thread(() -> {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    return;
                }
                cancelled.set(true);
                server.destroyForcibly();
            });
            killer.start();
            AgyAcpSession.TurnFailedException stopped = assertThrows(AgyAcpSession.TurnFailedException.class,
                    () -> session.prompt("SLOW", event -> { }, cancelled::get, 10_000));
            killer.join();
            assertEquals(AgyAcpSession.TurnFailedException.Kind.CANCELLED, stopped.kind());
        }
    }

    @Test
    void aTurnWithoutATimeLimitRunsUntilItIsStoppedNotUntilTheFirstPoll() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch("a"), null);
            long started = System.nanoTime();
            // Stops the turn after 1.5 s; a deadline that overflowed timed it out at the first 200 ms poll.
            AgyAcpSession.TurnFailedException stopped = assertThrows(AgyAcpSession.TurnFailedException.class,
                    () -> session.prompt("SLOW", event -> { },
                            () -> System.nanoTime() - started >= 1_500_000_000L, 0L));
            assertEquals(AgyAcpSession.TurnFailedException.Kind.CANCELLED, stopped.kind(), stopped.getMessage());
            assertTrue(System.nanoTime() - started >= 1_400_000_000L, "the unlimited turn was stopped early");
            assertEquals(1, count("METHOD session/cancel"));
        }
    }

    @Test
    void aTurnPastItsTimeoutIsCancelledAndReportedAsTimedOut() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch("a"), null);
            AgyAcpSession.TurnFailedException timedOut = assertThrows(AgyAcpSession.TurnFailedException.class,
                    () -> session.prompt("SLOW", event -> { }, () -> false, 300));
            assertEquals(AgyAcpSession.TurnFailedException.Kind.TIMED_OUT, timedOut.kind());
            assertTrue(timedOut.getMessage().contains("did not finish"), timedOut.getMessage());
            assertEquals(1, count("METHOD session/cancel"));
        }
    }

    @Test
    void aKnownConversationIsResumedInANewServerWithoutAFreshSession() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            String sessionId = session.open(launch("a"), null);
            session.prompt("hi", event -> { }, () -> false, 10_000);
            session.close();
            assertFalse(session.isRunning());

            assertEquals(sessionId, session.open(launch("a"), sessionId));
            assertEquals("Hello world", session.prompt("more", event -> { }, () -> false, 10_000).text());
            assertEquals(2, count("ARGS"));
            assertEquals(1, count("METHOD session/new"));
            assertEquals(1, count("METHOD session/resume"));
        }
    }

    @Test
    void aDifferentLaunchIdentityRestartsTheServerOnTheSameConversation() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            String sessionId = session.open(launch("login-a"), null);
            session.prompt("hi", event -> { }, () -> false, 10_000);

            assertEquals(sessionId, session.open(launch("login-b"), sessionId));
            assertEquals(2, count("ARGS"), "a changed login restarts the server");
            assertEquals(1, count("METHOD session/resume"));

            session.open(launch("login-b"), sessionId);
            assertEquals(2, count("ARGS"), "the same launch reuses the running server");
            assertEquals(1, count("METHOD session/resume"), "the open session is not resumed again");
        }
    }

    @Test
    void anUnusedFreshSessionIsKeptAndAUsedOneIsReplacedAfterForget() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            assertEquals("S1", session.open(launch("a"), null));
            assertEquals("S1", session.open(launch("a"), null), "an unused fresh session is reused");
            session.prompt("hi", event -> { }, () -> false, 10_000);
            session.forgetSession();
            assertEquals("S2", session.open(launch("a"), null));
            assertEquals(2, count("METHOD session/new"));
        }
    }

    @Test
    void aMissingLoginFailsBeforeTheTurnWithTheSignInHint() {
        try (AgyAcpSession session = new AgyAcpSession()) {
            AgyAcpSession.NotStartedException failure = assertThrows(AgyAcpSession.NotStartedException.class,
                    () -> session.open(launch("a", true, Map.of("FAKE_ACP_AUTH_FAIL", "1")), null));
            assertTrue(failure.getMessage().contains("kompile auth login agy"), failure.getMessage());
        }
    }

    @Test
    void aServerThatDiesMidTurnFailsTheTurnAndTheNextOpenResumes() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            String sessionId = session.open(launch("a"), null);
            session.prompt("hi", event -> { }, () -> false, 10_000);
            AgyAcpSession.TurnFailedException died = assertThrows(AgyAcpSession.TurnFailedException.class,
                    () -> session.prompt("DIE", event -> { }, () -> false, 10_000));
            assertEquals(AgyAcpSession.TurnFailedException.Kind.FAILED, died.kind());

            assertEquals(sessionId, session.open(launch("a"), sessionId));
            assertEquals(2, count("ARGS"));
            assertEquals(1, count("METHOD session/resume"));
        }
    }

    @Test
    void filesTheEnvironmentWroteAreDeletedWhenTheServerStops() throws Exception {
        Path credential = dir.resolve("adc.json");
        AgyAcpSession.Launch withFile = new AgyAcpSession.Launch(fake.toString(), List.of("acp"), dir, environment -> {
            environment.put("FAKE_ACP_LOG", log.toString());
            Files.writeString(credential, "{}");
            return List.of(credential);
        }, "a", true);
        AgyAcpSession session = new AgyAcpSession();
        session.open(withFile, null);
        assertTrue(Files.exists(credential));
        session.close();
        assertFalse(Files.exists(credential));
    }

    @Test
    void selectingTheCurrentModelSendsNothingAndANewOneIsSentOnce() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch("a"), null);
            session.selectOption("model", "gemini-3.8-flash");
            session.selectOption("model", null);
            assertEquals(0, count("METHOD session/set_config_option"));
            session.selectOption("model", "claude-sonnet-4-6");
            session.selectOption("model", "claude-sonnet-4-6");
            assertEquals(1, count("METHOD session/set_config_option"));
            assertEquals("claude-sonnet-4-6", session.currentModel());
        }
    }

    @Test
    void aMissingBinaryIsNotStarted() {
        try (AgyAcpSession session = new AgyAcpSession()) {
            AgyAcpSession.Launch missing = new AgyAcpSession.Launch(dir.resolve("no-agy").toString(),
                    List.of("acp"), dir, environment -> List.of(), "a", true);
            assertThrows(AgyAcpSession.NotStartedException.class, () -> session.open(missing, null));
        }
    }

    @Test
    void aLocalMcpServerIsAlwaysSentAndARemoteOneOnlyOverAnAdvertisedTransport() throws Exception {
        List<AgyAcpSession.McpServer> servers = List.of(
                AgyAcpSession.McpServer.stdio("kompile", "/bin/kompile", List.of("mcp-stdio"), Map.of("K", "V")),
                AgyAcpSession.McpServer.remote("kompile-app", "http://127.0.0.1:8080/mcp/sse"));
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch("plain", true, Map.of(), servers), null);
            String request = logLines().stream().filter(line -> line.startsWith("SESSIONNEW")).findFirst().orElseThrow();
            assertTrue(request.contains("\"command\":\"/bin/kompile\"") && request.contains("\"args\":[\"mcp-stdio\"]")
                    && request.contains("{\"name\":\"K\",\"value\":\"V\"}"), request);
            assertFalse(request.contains("8080"), "no remote transport was advertised: " + request);
            assertEquals(List.of("kompile-app"), session.skippedMcpServers());
        }
        Files.deleteIfExists(log);
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch("http", true, Map.of("FAKE_ACP_MCP_HTTP", "1"), servers), null);
            String request = logLines().stream().filter(line -> line.startsWith("SESSIONNEW")).findFirst().orElseThrow();
            assertTrue(request.contains("\"type\":\"http\"") && request.contains("\"url\":\"http://127.0.0.1:8080/mcp/sse\""),
                    request);
            assertEquals(List.of(), session.skippedMcpServers());
        }
    }

    /** Runs {@code body} with {@code user.home} in the test directory, where the tools-ready markers go. */
    private void withTemporaryHome(ThrowingRunnable body) throws Exception {
        String realHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(dir.resolve("home")).toString());
        try {
            body.run();
        } finally {
            System.setProperty("user.home", realHome);
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static String toolsReadyMarker(String sessionNew) {
        Matcher matcher = Pattern.compile(
                "\\{\"name\":\"" + McpToolsReady.ENV + "\",\"value\":\"([^\"]+)\"}").matcher(sessionNew);
        return matcher.find() ? matcher.group(1) : null;
    }

    @Test
    void aNewServersFirstTurnWaitsUntilKompilesToolsAreReadyAndLaterTurnsDoNot() throws Exception {
        withTemporaryHome(() -> {
            List<AgyAcpSession.McpServer> servers = List.of(
                    AgyAcpSession.McpServer.stdio("kompile", "/bin/kompile", List.of("mcp-stdio"), Map.of()));
            try (AgyAcpSession session = new AgyAcpSession()) {
                session.open(launch("waits", true, Map.of("FAKE_ACP_TOOLS_READY_DELAY", "2"), servers)
                        .awaitingKompileTools(), null);
                long started = System.nanoTime();
                assertEquals("Hello world", session.prompt("hi", event -> { }, () -> false, 10_000).text());
                long firstMs = (System.nanoTime() - started) / 1_000_000L;
                assertTrue(firstMs >= 1_500, "the first turn waited for Kompile's tools: " + firstMs + " ms");
                List<String> lines = logLines();
                assertTrue(lines.indexOf("TOOLSREADY") >= 0
                        && lines.indexOf("TOOLSREADY") < lines.indexOf("METHOD session/prompt"), lines.toString());

                // A session server gets the marker too, the same one for every session: agy keeps one
                // server per distinct config, so a new value would start the server again.
                session.forgetSession();
                session.open(launch("waits", true, Map.of("FAKE_ACP_TOOLS_READY_DELAY", "2"), servers)
                        .awaitingKompileTools(), null);
                List<String> requests = logLines().stream().filter(line -> line.startsWith("SESSIONNEW")).toList();
                assertEquals(2, requests.size(), requests.toString());
                String marker = toolsReadyMarker(requests.get(0));
                assertNotNull(marker, requests.get(0));
                assertTrue(Path.of(marker).startsWith(dir.resolve("home")), marker);
                assertEquals(marker, toolsReadyMarker(requests.get(1)));

                started = System.nanoTime();
                session.prompt("again", event -> { }, () -> false, 10_000);
                assertTrue((System.nanoTime() - started) / 1_000_000L < 1_500, "a later turn does not wait");
                session.close();
                assertFalse(Files.exists(Path.of(marker)), "the marker goes with its server");
            }
        });
    }

    @Test
    void firstTurnAllowsPostMarkerSettleBeforePrompting() throws Exception {
        withTemporaryHome(() -> {
            List<AgyAcpSession.McpServer> servers = List.of(
                    AgyAcpSession.McpServer.stdio("kompile", "/bin/kompile", List.of("mcp-stdio"), Map.of()));
            try (AgyAcpSession session = new AgyAcpSession()) {
                session.kompileToolsSettleMs = 400;
                session.open(launch("settle", true, Map.of("FAKE_ACP_TOOLS_READY_DELAY", "0"), servers)
                        .awaitingKompileTools(), null);
                long started = System.nanoTime();
                assertEquals("Hello world", session.prompt("hi", event -> { }, () -> false, 10_000).text());
                long firstMs = (System.nanoTime() - started) / 1_000_000L;
                assertTrue(firstMs >= 350, "first turn must wait through post-marker settle grace: " + firstMs + " ms");

                long secondStart = System.nanoTime();
                assertEquals("Hello world", session.prompt("again", event -> { }, () -> false, 10_000).text());
                long secondMs = (System.nanoTime() - secondStart) / 1_000_000L;
                assertTrue(secondMs < 350, "second turn on same server must not re-settle: " + secondMs + " ms");
            }
        });
    }

    @Test
    void aServerWhoseToolsNeverComeUpHoldsTheTurnOnlyUntilTheTimeout() throws Exception {
        withTemporaryHome(() -> {
            try (AgyAcpSession session = new AgyAcpSession()) {
                session.kompileToolsTimeoutMs = 500;
                session.open(launch("never", true, Map.of("FAKE_ACP_TOOLS_NEVER_READY", "1"))
                        .awaitingKompileTools(), null);
                long started = System.nanoTime();
                assertEquals("Hello world", session.prompt("hi", event -> { }, () -> false, 10_000).text());
                assertTrue((System.nanoTime() - started) / 1_000_000L >= 400, "the turn waited up to the timeout");
            }
        });
    }

    @Test
    void aLaunchWithoutKompileToolsNeitherWaitsNorNamesAMarker() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch("plain", true, Map.of("FAKE_ACP_TOOLS_READY_DELAY", "5"), List.of(
                    AgyAcpSession.McpServer.stdio("other", "/bin/other", List.of(), Map.of()))), null);
            long started = System.nanoTime();
            session.prompt("hi", event -> { }, () -> false, 10_000);
            assertTrue((System.nanoTime() - started) / 1_000_000L < 2_000, "nothing to wait for");
            String request = logLines().stream().filter(line -> line.startsWith("SESSIONNEW")).findFirst().orElseThrow();
            assertFalse(request.contains(McpToolsReady.ENV), request);
        }
    }

    @Test
    void aKeyOrAgentPlatformLaunchSelectsItsOwnMethodAndAgysOwnSignInIsLeftToAgy() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch("key", true, Map.of("GEMINI_API_KEY", "k-1")), null);
            session.open(launch("adc", true, Map.of("AGY_ADC_AUTH", "true")), null);
            session.open(launch("own"), null);
            List<String> chosen = logLines().stream().filter(line -> line.startsWith("AUTHENTICATE")).toList();
            assertEquals(2, chosen.size(), "own sign-in sends no authenticate: " + chosen);
            assertTrue(chosen.get(0).contains("\"methodId\":\"gemini-api-key\""), chosen.get(0));
            assertTrue(chosen.get(1).contains("\"methodId\":\"agent-platform\""), chosen.get(1));
            assertEquals(3, count("METHOD session/new"));
        }
    }

    /** agy's Gemini dir as the launches see it: the remembered ACP method and its sign-in logs. */
    private void agyState(String rememberedMethod, String... signInRecords) throws IOException {
        Path cache = dir.resolve("antigravity-cli").resolve("cache");
        Path logs = dir.resolve("antigravity-cli").resolve("log");
        Files.createDirectories(cache);
        Files.createDirectories(logs);
        if (rememberedMethod != null) {
            Files.writeString(cache.resolve("acp-auth-state.json"), "{\"methodId\":\"" + rememberedMethod + "\"}");
        }
        StringBuilder log = new StringBuilder();
        for (String record : signInRecords) {
            log.append("I1127 07:52:41.102092 101 server_oauth.go:221] applyAuthResult: ").append(record).append('\n');
        }
        Files.writeString(logs.resolve("acp-server-1.log"), log.toString());
    }

    @Test
    void aRememberedKeySignInIsSwitchedBackToAgysOwnSignInOnce() throws Exception {
        // agy remembers the last method any client chose; after a key launch its own sign-in
        // answers "authentication required" until a client selects it again. The key launch's
        // own record (no email, gemini_api_key) is newest and must not read as an Enterprise one.
        agyState("gemini-api-key", "email=me@example.com, authMethod=consumer, quotaProject=",
                "email=, authMethod=gemini_api_key, quotaProject=");
        try (AgyAcpSession session = new AgyAcpSession()) {
            assertEquals("S1", session.open(launch("own", true, Map.of("FAKE_ACP_AUTH_STALE", "1")), null));
            List<String> chosen = logLines().stream().filter(line -> line.startsWith("AUTHENTICATE")).toList();
            assertEquals(1, chosen.size(), chosen.toString());
            assertTrue(chosen.get(0).contains("\"methodId\":\"oauth-personal\""), chosen.get(0));
            assertEquals(2, count("METHOD session/new"));
        }
        Files.deleteIfExists(log);
        try (AgyAcpSession session = new AgyAcpSession()) {
            assertEquals("R7", session.open(launch("own", true, Map.of("FAKE_ACP_AUTH_STALE", "1")), "R7"));
            assertEquals(1, count("AUTHENTICATE"), "a resume heals the same way");
            assertEquals(2, count("METHOD session/resume"));
        }
    }

    @Test
    void aSessionThatWasNeverSignedInGetsTheHintAndNoBrowserSignIn() throws Exception {
        // agy already remembers a Google method: the sign-in itself is missing, and authenticate
        // would open a browser. Kompile sends none and reports the sign-in hint.
        agyState("oauth-personal", "email=me@example.com, authMethod=consumer, quotaProject=");
        try (AgyAcpSession session = new AgyAcpSession()) {
            AgyAcpSession.NotStartedException failure = assertThrows(AgyAcpSession.NotStartedException.class,
                    () -> session.open(launch("own", true, Map.of("FAKE_ACP_AUTH_STALE", "1")), null));
            assertTrue(failure.getMessage().contains("kompile auth login agy"), failure.getMessage());
            assertEquals(0, count("AUTHENTICATE"));
        }
        Files.deleteIfExists(log);
        // A stale key method but no Google sign-in on record: nothing to reuse, so no heal either.
        agyState("gemini-api-key", "email=, authMethod=gemini_api_key, quotaProject=");
        try (AgyAcpSession session = new AgyAcpSession()) {
            assertThrows(AgyAcpSession.NotStartedException.class,
                    () -> session.open(launch("own", true, Map.of("FAKE_ACP_AUTH_STALE", "1")), null));
            assertEquals(0, count("AUTHENTICATE"));
        }
    }

    @Test
    void anEnterpriseSignInIsReselectedAsTheBusinessMethod() throws Exception {
        agyState("gemini-api-key", "email=me@corp.example, authMethod=gcp, quotaProject=p");
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch("own", true, Map.of("FAKE_ACP_AUTH_STALE", "1")), null);
            String chosen = logLines().stream().filter(line -> line.startsWith("AUTHENTICATE")).findFirst().orElseThrow();
            assertTrue(chosen.contains("\"methodId\":\"oauth-business\""), chosen);
        }
    }

    @Test
    void aKeyAgyRefusesIsNotStartedAndNamesTheKey() {
        try (AgyAcpSession session = new AgyAcpSession()) {
            AgyAcpSession.NotStartedException refused = assertThrows(AgyAcpSession.NotStartedException.class,
                    () -> session.open(launch("key", true, Map.of("GEMINI_API_KEY", "k-1",
                            "FAKE_ACP_AUTHENTICATE_FAIL", "1")), null));
            assertTrue(refused.getMessage().contains("agy refused the Gemini API key"), refused.getMessage());
            assertFalse(session.isRunning());
        }
    }

    @Test
    void instructionsExtendAgysSystemPromptOnlyWhereAgyAdvertisesIt() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch("a", true, Map.of(), List.of(), "Be terse."), null);
            assertTrue(session.appendsSystemPrompt());
            String request = logLines().stream().filter(line -> line.startsWith("SESSIONNEW")).findFirst().orElseThrow();
            assertTrue(request.contains("\"_meta\":{\"antigravity\":{\"systemPrompt\":{\"append\":\"Be terse.\"}}}"),
                    request);
        }
        Files.deleteIfExists(log);
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch("a"), null);
            assertFalse(logLines().stream().anyMatch(line -> line.contains("_meta\":{\"antigravity")),
                    "no instructions, no _meta");
        }
        Files.deleteIfExists(log);
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch("a", true, Map.of("FAKE_ACP_NO_APPEND", "1"), List.of(), "Be terse."), null);
            assertFalse(session.appendsSystemPrompt());
            String request = logLines().stream().filter(line -> line.startsWith("SESSIONNEW")).findFirst().orElseThrow();
            assertFalse(request.contains("Be terse."), "an agy without the capability is sent none: " + request);
        }
    }

    @Test
    void aModelOutsideTheAccountsCatalogIsRefusedBeforeTheTurn() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch("a"), null);
            assertEquals(Set.of("gemini-3.8-flash", "claude-sonnet-4-6", "gemini-3.8-flash-high"),
                    session.availableModels());
            AgyAcpSession.NotStartedException refused = assertThrows(AgyAcpSession.NotStartedException.class,
                    () -> session.selectOption("model", "gpt-9"));
            assertTrue(refused.getMessage().contains("does not offer model 'gpt-9'")
                    && refused.getMessage().contains("claude-sonnet-4-6"), refused.getMessage());
            assertEquals(0, count("METHOD session/set_config_option"), "nothing is sent for a model agy lacks");
            session.selectOption("model", "gemini-3.8-flash-high");
            assertEquals(1, count("METHOD session/set_config_option"));
        }
    }

    @Test
    void imagesAndFilesTravelAsPromptBlocksAfterTheText() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch("a"), null);
            session.prompt("look", List.of(new AcpContent.Image("image/png", "aGk="),
                            new AcpContent.TextResource("file:///w/a.txt", "text/plain", "alpha")),
                    event -> { }, () -> false, 10_000);
            String body = logLines().stream().filter(line -> line.startsWith("PROMPTBODY")).findFirst().orElseThrow();
            assertTrue(body.contains("\"prompt\":[{\"type\":\"text\",\"text\":\"look\"},"
                    + "{\"type\":\"image\",\"mimeType\":\"image/png\",\"data\":\"aGk=\"},"
                    + "{\"type\":\"resource\",\"resource\":{\"uri\":\"file:///w/a.txt\",\"text\":\"alpha\","
                    + "\"mimeType\":\"text/plain\"}}]"), body);
        }
    }

    @Test
    void theRunningProcessIsExposedForCallersThatTrackPids() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch("a"), null);
            assertNotNull(session.process());
            assertTrue(session.process().isAlive());
        }
    }

    @Test
    void serverArgumentsCarryTheSkipFlagOnlyWhenAsked() {
        assertEquals(List.of("acp", "--dangerously-skip-permissions"), AgyAcpSession.serverArguments(true));
        assertEquals(List.of("acp"), AgyAcpSession.serverArguments(false));
    }

    @Test
    void toolOutputPrefersContentBlocksThenRawOutput() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        assertEquals("a\nb", AgyAcpSession.toolOutput(mapper.readTree(
                "{\"content\":[{\"type\":\"content\",\"content\":{\"type\":\"text\",\"text\":\"a\"}},"
                        + "{\"type\":\"content\",\"content\":{\"type\":\"text\",\"text\":\"b\"}}]}")));
        assertEquals("raw", AgyAcpSession.toolOutput(mapper.readTree("{\"rawOutput\":\"raw\"}")));
        assertEquals("{\"n\":1}", AgyAcpSession.toolOutput(mapper.readTree("{\"rawOutput\":{\"n\":1}}")));
        assertEquals("", AgyAcpSession.toolOutput(mapper.readTree("{\"status\":\"completed\"}")));
    }

    @Test
    void usageUpdateAndModelCatalogEntriesAreTrackedWithoutAlteringTurnEvents() throws Exception {
        List<AgyAcpSession.ContextUsage> observed = new CopyOnWriteArrayList<>();
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.setContextUsageListener(observed::add);
            assertEquals("S1", session.open(launch("usage"), null));
            assertEquals("gemini-3.8-flash", session.currentModelOption());
            assertEquals(List.of("gemini-3.8-flash", "claude-sonnet-4-6"), session.configModelOptions());
            assertEquals(List.of(new AgyAcpSession.ModelEntry("gemini-3.8-flash-high", "gemini-3.8-flash-high")),
                    session.availableModelEntries());

            List<AcpEvent> events = new CopyOnWriteArrayList<>();
            session.prompt("hi", events::add, () -> false, 10_000);

            assertEquals(6, events.size(), "usage_update stays off the turn AcpEvent stream");
            AgyAcpSession.ContextUsage usage = session.contextUsage();
            assertNotNull(usage);
            assertEquals(10L, usage.usedTokens());
            assertEquals(100L, usage.contextWindowTokens());
            assertTrue(observed.contains(new AgyAcpSession.ContextUsage(10L, 100L)), observed.toString());
        }
    }

    @Test
    void transientNotFoundWarningBannerFailsTurnInsteadOfSettlingSuccess() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            assertEquals("S1", session.open(launch("a"), null));
            AgyAcpSession.TurnFailedException failed = assertThrows(AgyAcpSession.TurnFailedException.class,
                    () -> session.prompt("NOTFOUND404", event -> { }, () -> false, 10_000));
            assertEquals(AgyAcpSession.TurnFailedException.Kind.FAILED, failed.kind());
            assertTrue(failed.getMessage().contains("NOT_FOUND (code 404)"), failed.getMessage());
            // The ACP process stays alive so the caller can resume the same session immediately.
            assertTrue(session.isRunning());
            assertEquals("S1", session.open(launch("a"), "S1"));
            assertEquals(1, count("METHOD initialize"), "transient 404 should not restart the ACP server");
            assertEquals("Hello world", session.prompt("continue", event -> { }, () -> false, 10_000).text());
        }
    }

    @Test
    void poisonedModelKeyBannerRecyclesAcpProcessAndResumesSameSession() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            assertEquals("S1", session.open(launch("a"), null));
            AgyAcpSession.TurnFailedException failed = assertThrows(AgyAcpSession.TurnFailedException.class,
                    () -> session.prompt("MODELKEY_POISON", event -> { }, () -> false, 10_000));
            assertEquals(AgyAcpSession.TurnFailedException.Kind.FAILED, failed.kind());
            assertTrue(failed.getMessage().contains("MODEL_PLACEHOLDER_M532"), failed.getMessage());
            assertFalse(session.isRunning(), "poisoned model catalog must stop the wedged agy acp process");

            assertEquals("S1", session.open(launch("a"), "S1"));
            assertEquals(2, count("METHOD initialize"), "reopening after model-key poison must spawn a fresh server");
            assertEquals(1, count("METHOD session/resume"), "fresh server must resume the exact prior conversation");
            assertEquals("Hello world", session.prompt("continue", event -> { }, () -> false, 10_000).text());
        }
    }

    @Test
    void poisonedModelKeyRpcErrorRecyclesAcpProcess() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            assertEquals("S1", session.open(launch("a"), null));
            AgyAcpSession.TurnFailedException failed = assertThrows(AgyAcpSession.TurnFailedException.class,
                    () -> session.prompt("MODELKEY_RPC_ERR", event -> { }, () -> false, 10_000));
            assertTrue(failed.getMessage().contains("MODEL_PLACEHOLDER_M532"), failed.getMessage());
            assertFalse(session.isRunning(), "RPC unknown model key error must stop the wedged agy acp process");
            assertEquals("S1", session.open(launch("a"), "S1"));
            assertEquals(2, count("METHOD initialize"));
        }
    }

    @Test
    void quotedWarningTextInNormalAnswerIsNotTreatedAsTurnFailure() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            assertEquals("S1", session.open(launch("a"), null));
            AgyAcpSession.TurnResult result = session.prompt("QUOTED_WARNING", event -> { }, () -> false, 10_000);
            assertTrue(result.text().contains("It recovers on continue."), result.text());
        }
        assertEquals("Partial answer.", AgyAcpSession.stripTerminalWarningBanner(
                "Partial answer.\n\n\u26A0 NOT_FOUND (code 404): Requested entity was not found.\nError ID: e-1\n"));
        assertEquals("", AgyAcpSession.stripTerminalWarningBanner(
                "\n\u26A0 NOT_FOUND (code 404): Requested entity was not found.\n"));
        assertEquals("Normal reply", AgyAcpSession.stripTerminalWarningBanner("Normal reply"));
    }

    @Test
    void sessionResumeReadErrorRetriesThenFallsBackToSessionLoadAndIgnoresReplayChunks() throws Exception {
        assertFalse(AgyAcpSession.shouldRetryOrLoadSession(
                "Session not found: abc belongs to another app (app data dir \"antigravity\")"));
        assertTrue(AgyAcpSession.shouldRetryOrLoadSession(
                "Failed to read session a12d71aa-9b77-4676-b906-cfa41ad6a034; retry, or load it with session/load"));

        Path loadLog = dir.resolve("session-load.log");
        Path fakeLoadAgy = dir.resolve("fake-agy-load.sh");
        Files.writeString(fakeLoadAgy, """
                #!/usr/bin/env bash
                log="$FAKE_ACP_LOG"
                while IFS= read -r line; do
                  id=""; method=""; sid=""
                  [[ $line =~ \\"id\\":([0-9]+) ]] && id="${BASH_REMATCH[1]}"
                  [[ $line =~ \\"method\\":\\"([^\\"]+)\\" ]] && method="${BASH_REMATCH[1]}"
                  [[ $line =~ \\"sessionId\\":\\"([^\\"]+)\\" ]] && sid="${BASH_REMATCH[1]}"
                  echo "METHOD $method $sid" >> "$log"
                  case "$method" in
                    initialize)
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"protocolVersion":1,"agentInfo":{"name":"Fake ACP"},"agentCapabilities":{"loadSession":true,"sessionCapabilities":{"resume":{},"load":{}}},"authMethods":[{"id":"oauth-personal"}]}}' ;;
                    session/resume)
                      echo '{"jsonrpc":"2.0","id":'"$id"',"error":{"code":-32603,"message":"Failed to read session '"$sid"'; retry, or load it with session/load"}}' ;;
                    session/load)
                      echo '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"'"$sid"'","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"OLD REPLAYED HISTORY"}}}}'
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{}}' ;;
                    session/prompt)
                      echo '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"'"$sid"'","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Fresh answer"}}}}'
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"stopReason":"end_turn"}}' ;;
                  esac
                done
                """);
        assertTrue(fakeLoadAgy.toFile().setExecutable(true));

        AgyAcpSession.Launch customLaunch = new AgyAcpSession.Launch(
                fakeLoadAgy.toString(), List.of("acp"), dir, env -> {
                    env.put("FAKE_ACP_LOG", loadLog.toString());
                    return List.of();
                }, "load-fallback", true);
        String target = "a12d71aa-9b77-4676-b906-cfa41ad6a034";
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.resumeRetryDelayMs = 10L;
            assertEquals(target, session.open(customLaunch, target));
            AgyAcpSession.TurnResult turn = session.prompt("continue", event -> { }, () -> false, 10_000);
            assertEquals("Fresh answer", turn.text(), "replayed history during session/load must not leak into next turn");
        }

        List<String> lines = Files.readAllLines(loadLog);
        assertEquals(2, lines.stream().filter(l -> l.equals("METHOD session/resume " + target)).count(), lines.toString());
        assertEquals(1, lines.stream().filter(l -> l.equals("METHOD session/load " + target)).count(), lines.toString());
    }

    @Test
    void lateToolUpdatePropagatesNameAndStringifiedRawInputAndSettlesDeniedTools() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            assertEquals("S1", session.open(launch("a"), null));
            List<AcpEvent> events = new CopyOnWriteArrayList<>();
            AgyAcpSession.TurnResult result = session.prompt("LATE_TOOL_UPDATE", events::add, () -> false, 10_000);
            assertEquals("done", result.text());
            String expectedInput = "{\"ServerName\":\"kompile\",\"ToolName\":\"process\","
                    + "\"Arguments\":{\"action\":\"monitor\",\"process_id\":\"proc-1\"}}";
            assertEquals(List.of(
                    new AcpEvent.ToolStarted("tc-late", "tool", ""),
                    new AcpEvent.ToolUpdated("tc-late", "call_mcp_tool", expectedInput),
                    new AcpEvent.ToolFinished("tc-late", "call_mcp_tool", "monitoring proc-1", false),
                    new AcpEvent.ToolStarted("tc-denied", "schedule", "{\"DurationSeconds\":300}"),
                    new AcpEvent.ToolFinished("tc-denied", "schedule", "BLOCKED: schedule disabled", true),
                    new AcpEvent.Text("done")), events.subList(0, 6));
        }
    }

    @Test
    void inProgressToolCallUpdatesEmitLiveToolOutputBeforeCompletion() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            assertEquals("S1", session.open(launch("a"), null));
            List<AcpEvent> events = new CopyOnWriteArrayList<>();
            AgyAcpSession.TurnResult result = session.prompt("STREAMING_TOOL_OUTPUT", events::add, () -> false, 10_000);
            assertEquals("stream-ok", result.text());
            assertEquals(List.of(
                    new AcpEvent.ToolStarted("tc-stream", "tool", ""),
                    new AcpEvent.ToolUpdated("tc-stream", "mcp_kompile_bash", "{\"command\":\"make\"}"),
                    new AcpEvent.ToolOutput("tc-stream", "mcp_kompile_bash", "step 1\n"),
                    new AcpEvent.ToolOutput("tc-stream", "mcp_kompile_bash", "step 1\nstep 2\n"),
                    new AcpEvent.ToolFinished("tc-stream", "mcp_kompile_bash", "step 1\nstep 2\ndone\n", false),
                    new AcpEvent.Text("stream-ok")), events.subList(0, 6));
        }
    }

    @Test
    void attachedKompileMcpToolIsApprovedAndSettingsAllowedEvenWhenSkipPermissionsIsFalse() throws Exception {
        Path permLog = dir.resolve("perm-acp.log");
        Path permFake = dir.resolve("fake-perm-agy");
        Files.writeString(permFake, """
                #!/usr/bin/env bash
                set -euo pipefail
                log="%s"
                while IFS= read -r line; do
                  [ -z "$line" ] && continue
                  id=$(echo "$line" | sed -n 's/.*"id":\\([0-9]*\\).*/\\1/p')
                  method=$(echo "$line" | sed -n 's/.*"method":"\\([^"]*\\)".*/\\1/p')
                  if [ -z "$method" ]; then
                    echo "ANSWER $line" >> "$log"
                    continue
                  fi
                  case "$method" in
                    initialize)
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"protocolVersion":1,"agentCapabilities":{},"authMethods":[]}}'
                      ;;
                    session/new)
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"sessionId":"S-perm"}}'
                      ;;
                    session/prompt)
                      echo '{"jsonrpc":"2.0","id":"p-kompile","method":"session/request_permission","params":{"sessionId":"S-perm","toolCall":{"toolCallId":"t1","name":"mcp_kompile_bash"},"options":[{"optionId":"allow","name":"Allow","kind":"allow_once"},{"optionId":"deny","name":"Deny","kind":"reject_once"}]}}'
                      echo '{"jsonrpc":"2.0","id":"p-native","method":"session/request_permission","params":{"sessionId":"S-perm","toolCall":{"toolCallId":"t2","name":"run_command"},"options":[{"optionId":"allow","name":"Allow","kind":"allow_once"},{"optionId":"deny","name":"Deny","kind":"reject_once"}]}}'
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"stopReason":"end_turn"}}'
                      ;;
                  esac
                done
                """.formatted(permLog.toString()));
        permFake.toFile().setExecutable(true);

        List<AgyAcpSession.McpServer> servers = List.of(
                AgyAcpSession.McpServer.stdio("kompile", "/bin/kompile", List.of("mcp-stdio"), Map.of()));
        AgyAcpSession.Launch custom = new AgyAcpSession.Launch(
                permFake.toString(), List.of("acp"), dir, env -> {
                    env.put("GEMINI_HOME", dir.toString());
                    return List.of();
                }, "perm-test", false, servers);

        try (AgyAcpSession session = new AgyAcpSession()) {
            assertEquals("S-perm", session.open(custom, null));
            session.prompt("run bash", event -> { }, () -> false, 10_000);
        }

        // Start ensured mcp(kompile/*) in GEMINI_HOME/antigravity-cli/settings.json.
        Path settings = AgyToolPermissions.settingsFile(dir, null);
        assertTrue(Files.isRegularFile(settings), "startProcess must create/update agy settings.json");
        assertTrue(Files.readString(settings).contains(AgyToolPermissions.KOMPILE_MCP_ALLOW_RULE),
                Files.readString(settings));

        List<String> lines = Files.readAllLines(permLog);
        assertTrue(lines.stream().anyMatch(l -> l.contains("\"id\":\"p-kompile\"") && l.contains("\"optionId\":\"allow\"")),
                "attached mcp_kompile_bash must be approved even when skipPermissions=false: " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.contains("\"id\":\"p-native\"") && l.contains("\"optionId\":\"deny\"")),
                "non-Kompile native tool must still be denied when skipPermissions=false: " + lines);
    }

    @Test
    void permissionOutcomeFallsBackToAllowOptionIdWhenKindIsCustom() throws Exception {
        try (AgyAcpSession session = new AgyAcpSession()) {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var options = mapper.readTree("[{\"optionId\":\"allow\",\"kind\":\"custom_allow\"},{\"optionId\":\"deny\",\"kind\":\"reject_once\"}]");
            var outcome = session.permissionOutcome(options, true);
            assertEquals("selected", outcome.path("outcome").path("outcome").asText());
            assertEquals("allow", outcome.path("outcome").path("optionId").asText());
        }
    }
}
