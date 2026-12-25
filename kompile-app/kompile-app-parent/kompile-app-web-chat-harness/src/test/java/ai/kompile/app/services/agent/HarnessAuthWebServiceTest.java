package ai.kompile.app.services.agent;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarnessAuthWebServiceTest {

    private HarnessAuthWebService service;

    @AfterEach
    void tearDown() {
        if (service != null) service.close();
    }

    @Test
    void statusAndApiKeyActionsDelegateToCliLauncher() throws Exception {
        AtomicReference<List<String>> lastCmd = new AtomicReference<>();
        AtomicReference<String> lastStdin = new AtomicReference<>();
        service = new HarnessAuthWebService(
                () -> List.of("/opt/kompile/bin/kompile"),
                cmd -> {
                    lastCmd.set(cmd);
                    boolean statusCmd = cmd.contains("--web-status");
                    String response = statusCmd
                            ? "{\"ok\":true,\"providers\":[{\"id\":\"agy\",\"connected\":false}]}\n"
                            : "{\"ok\":true,\"provider\":\"openai\",\"credentialName\":\"work\"}\n";
                    return new FakeOneShotProcess(response, lastStdin);
                });

        ObjectNode status = service.status();
        assertEquals(List.of("/opt/kompile/bin/kompile", "auth", "--web-status"), lastCmd.get());
        assertTrue(status.path("ok").asBoolean());
        assertEquals("agy", status.path("providers").get(0).path("id").asText());

        ObjectNode saved = service.saveApiKey("openai", "work", "sk-test-key", true);
        assertEquals(List.of("/opt/kompile/bin/kompile", "auth", "--web-action"), lastCmd.get());
        assertTrue(saved.path("ok").asBoolean());
        assertTrue(lastStdin.get().contains("\"action\":\"api-key\""));
        assertTrue(lastStdin.get().contains("\"apiKey\":\"sk-test-key\""));

        assertThrows(IllegalArgumentException.class, () -> service.saveApiKey("bad;id", null, "sk", true));
    }

    @Test
    void interactiveLoginStreamsUrlPromptReplyAndCompletion() throws Exception {
        PipedOutputStream cliStdoutWriter = new PipedOutputStream();
        PipedInputStream cliStdout = new PipedInputStream(cliStdoutWriter);
        PipedOutputStream hostStdinWriter = new PipedOutputStream();
        PipedInputStream cliStdin = new PipedInputStream(hostStdinWriter);

        FakeInteractiveProcess proc = new FakeInteractiveProcess(cliStdout, hostStdinWriter);
        Thread fakeCli = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(cliStdin, StandardCharsets.UTF_8));
                 PrintWriter out = new PrintWriter(cliStdoutWriter, true, StandardCharsets.UTF_8)) {
                String start = in.readLine();
                if (start == null || !start.contains("\"provider\":\"agy\"")) {
                    out.println("{\"type\":\"done\",\"ok\":false,\"exitCode\":2,\"message\":\"bad start\"}");
                    return;
                }
                out.println("{\"type\":\"info\",\"message\":\"Starting agy sign-in\"}");
                out.println("{\"type\":\"url\",\"url\":\"https://accounts.google.com/o/oauth2/auth\",\"instructions\":\"Complete sign-in\"}");
                out.println("{\"type\":\"prompt\",\"promptId\":\"1\",\"message\":\"Paste code:\",\"secret\":false}");
                String reply = in.readLine();
                if (reply != null && reply.contains("4/0code")) {
                    out.println("{\"type\":\"done\",\"ok\":true,\"exitCode\":0,\"account\":\"bob@example.com\",\"message\":\"Signed in as bob@example.com\"}");
                    proc.finish(0);
                } else {
                    out.println("{\"type\":\"done\",\"ok\":false,\"exitCode\":130,\"message\":\"Cancelled\"}");
                    proc.finish(130);
                }
            } catch (IOException ignored) {
                proc.finish(1);
            }
        }, "fake-web-login-cli");
        fakeCli.setDaemon(true);
        fakeCli.start();

        service = new HarnessAuthWebService(() -> List.of("kompile"), cmd -> proc);

        ObjectNode started = service.startLogin("agy", "native", null, true, null, null);
        assertFalse(started.path("done").asBoolean());
        assertEquals("https://accounts.google.com/o/oauth2/auth", started.path("authorizationUrl").asText());
        assertEquals("1", started.path("prompt").path("promptId").asText());
        assertEquals("Paste code:", started.path("prompt").path("message").asText());

        String flowId = started.path("flowId").asText();
        ObjectNode completed = service.replyLogin(flowId, "1", "4/0code");
        assertTrue(completed.path("done").asBoolean());
        assertTrue(completed.path("ok").asBoolean());
        assertEquals("bob@example.com", completed.path("account").asText());
    }

    @Test
    void integrationClientErpAndObsidianActionsDelegateToCliLauncher() throws Exception {
        AtomicReference<List<String>> lastCmd = new AtomicReference<>();
        AtomicReference<String> lastStdin = new AtomicReference<>();
        service = new HarnessAuthWebService(
                () -> List.of("/opt/kompile/bin/kompile"),
                cmd -> {
                    lastCmd.set(cmd);
                    return new FakeOneShotProcess("{\"ok\":true}\n", lastStdin);
                });

        assertTrue(service.saveClientRegistration("reddit", "cid-1", "csec-2", null).path("ok").asBoolean());
        assertEquals(List.of("/opt/kompile/bin/kompile", "auth", "--web-action"), lastCmd.get());
        assertTrue(lastStdin.get().contains("\"action\":\"client-set\""));
        assertTrue(lastStdin.get().contains("\"provider\":\"reddit\""));

        assertTrue(service.removeClientRegistration("reddit").path("ok").asBoolean());
        assertTrue(lastStdin.get().contains("\"action\":\"client-remove\""));

        assertTrue(service.saveErpConnection("ODATA", "prod", "https://erp.example.com/odata", null, "svc", "pw", null).path("ok").asBoolean());
        assertTrue(lastStdin.get().contains("\"action\":\"erp-save\""));
        assertTrue(lastStdin.get().contains("\"sourceType\":\"ODATA\""));

        assertTrue(service.removeErpConnection("ODATA", "prod").path("ok").asBoolean());
        assertTrue(lastStdin.get().contains("\"action\":\"erp-remove\""));

        assertTrue(service.saveObsidianVault("notes", "/tmp/vault", null, null, true, true, 15).path("ok").asBoolean());
        assertTrue(lastStdin.get().contains("\"action\":\"obsidian-save\""));
        assertTrue(lastStdin.get().contains("\"vaultPath\":\"/tmp/vault\""));

        assertTrue(service.removeObsidianVault("notes").path("ok").asBoolean());
        assertTrue(lastStdin.get().contains("\"action\":\"obsidian-remove\""));
    }

    @Test
    void statusExtractsFinalJsonLineWhenEarlierStdoutContainsBraces() throws Exception {
        AtomicReference<String> lastStdin = new AtomicReference<>();
        service = new HarnessAuthWebService(
                () -> List.of("/opt/kompile/bin/kompile"),
                cmd -> new FakeOneShotProcess(
                        "INFO probe config={timeout:5s}\n"
                                + "WARN optional module {erp} skipped\n"
                                + "{\"ok\":true,\"providers\":[{\"id\":\"openai\",\"connected\":true}]}\n",
                        lastStdin));

        ObjectNode status = service.status();
        assertTrue(status.path("ok").asBoolean());
        assertEquals("openai", status.path("providers").get(0).path("id").asText());
        assertTrue(status.path("providers").get(0).path("connected").asBoolean());
    }

    @Test
    void harnessActionsSendInstallUpdateUninstallAndValidateTokens() throws Exception {
        AtomicReference<String> lastStdin = new AtomicReference<>();
        service = new HarnessAuthWebService(
                () -> List.of("/opt/kompile/bin/kompile"),
                cmd -> new FakeOneShotProcess("{\"ok\":true,\"harness\":\"gemini\"}\n", lastStdin));

        assertTrue(service.installHarness("gemini", true).path("ok").asBoolean());
        assertTrue(lastStdin.get().contains("\"action\":\"harness-install\""));
        assertTrue(lastStdin.get().contains("\"harness\":\"gemini\""));
        assertTrue(lastStdin.get().contains("\"force\":true"));

        assertTrue(service.updateHarness("claude").path("ok").asBoolean());
        assertTrue(lastStdin.get().contains("\"action\":\"harness-update\""));
        assertTrue(lastStdin.get().contains("\"harness\":\"claude\""));

        assertTrue(service.uninstallHarness("codex").path("ok").asBoolean());
        assertTrue(lastStdin.get().contains("\"action\":\"harness-uninstall\""));
        assertTrue(lastStdin.get().contains("\"harness\":\"codex\""));

        assertTrue(service.saveVendorPaths("claude-code", "C:\\Users\\me\\.claude", "C:\\tools\\claude.exe", false).path("ok").asBoolean());
        assertTrue(lastStdin.get().contains("\"action\":\"vendor-paths-save\""));
        assertTrue(lastStdin.get().contains("\"vendor\":\"claude-code\""));

        assertThrows(IllegalArgumentException.class, () -> service.installHarness("bad harness!", false));
        assertThrows(IllegalArgumentException.class, () -> service.updateHarness(""));
        assertThrows(IllegalArgumentException.class, () -> service.uninstallHarness("../etc"));
        assertThrows(IllegalArgumentException.class, () -> service.saveVendorPaths("../bad", "/x", null, false));
    }

    @Test
    void persistentWorkerCachesStatusReusesSingleProcessAndInvalidatesOnMutation() throws Exception {
        PipedOutputStream cliStdoutWriter = new PipedOutputStream();
        PipedInputStream cliStdout = new PipedInputStream(cliStdoutWriter);
        PipedOutputStream hostStdinWriter = new PipedOutputStream();
        PipedInputStream cliStdin = new PipedInputStream(hostStdinWriter);

        AtomicInteger spawns = new AtomicInteger();
        AtomicInteger statusCalls = new AtomicInteger();
        AtomicInteger actionCalls = new AtomicInteger();
        FakeInteractiveProcess proc = new FakeInteractiveProcess(cliStdout, hostStdinWriter);
        Thread fakeWorker = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(cliStdin, StandardCharsets.UTF_8));
                 PrintWriter out = new PrintWriter(cliStdoutWriter, true, StandardCharsets.UTF_8)) {
                out.println("{\"type\":\"ready\"}");
                String line;
                while ((line = in.readLine()) != null) {
                    var mapper = JsonUtils.standardMapper();
                    var frame = mapper.readTree(line);
                    String id = frame.path("id").asText("");
                    String op = frame.path("op").asText("");
                    if ("shutdown".equals(op)) {
                        out.println("{\"type\":\"bye\",\"ok\":true}");
                        proc.finish(0);
                        return;
                    }
                    if ("status".equals(op)) {
                        int n = statusCalls.incrementAndGet();
                        out.println("{\"id\":\"" + id + "\",\"ok\":true,\"response\":{\"ok\":true,\"seq\":" + n + ",\"providers\":[]}}");
                    } else if ("action".equals(op)) {
                        actionCalls.incrementAndGet();
                        out.println("{\"id\":\"" + id + "\",\"ok\":true,\"response\":{\"ok\":true,\"provider\":\"openai\"}}");
                    }
                }
            } catch (IOException ignored) {
                proc.finish(1);
            }
        }, "fake-auth-worker");
        fakeWorker.setDaemon(true);
        fakeWorker.start();

        service = new HarnessAuthWebService(
                () -> List.of("/opt/kompile/bin/kompile"),
                cmd -> {
                    spawns.incrementAndGet();
                    assertEquals(List.of("/opt/kompile/bin/kompile", "auth", "--web-worker"), cmd);
                    return proc;
                },
                true,
                true);

        // First status call populates cache via the persistent worker
        ObjectNode first = service.status();
        assertTrue(first.path("ok").asBoolean());
        assertEquals(1, first.path("seq").asInt());
        assertEquals(1, spawns.get());
        assertEquals(1, statusCalls.get());

        // Second status call hits cache with zero extra worker RPCs or process spawns
        ObjectNode cached = service.status();
        assertEquals(1, cached.path("seq").asInt());
        assertEquals(1, spawns.get());
        assertEquals(1, statusCalls.get());

        // Forced refresh hits the ALREADY WARM worker (still only 1 process spawned!)
        ObjectNode forced = service.status(true);
        assertEquals(2, forced.path("seq").asInt());
        assertEquals(1, spawns.get());
        assertEquals(2, statusCalls.get());

        // Mutation reuses the same worker AND invalidates the status cache
        ObjectNode saved = service.saveApiKey("openai", "work", "sk-warm", true);
        assertTrue(saved.path("ok").asBoolean());
        assertEquals(1, spawns.get());
        assertEquals(1, actionCalls.get());

        // Subsequent status sees a refreshed sequence number (> 2)
        ObjectNode afterMutation = service.status();
        assertTrue(afterMutation.path("seq").asInt() >= 3, "Expected invalidated/refreshed status, got " + afterMutation);
        assertEquals(1, spawns.get());
    }

    @Test
    void fallsBackToOneShotStatusWhenWorkerFlagIsUnsupported() throws Exception {
        AtomicInteger workerAttempts = new AtomicInteger();
        AtomicInteger oneShotAttempts = new AtomicInteger();
        AtomicReference<String> lastStdin = new AtomicReference<>();

        service = new HarnessAuthWebService(
                () -> List.of("/opt/kompile/bin/kompile"),
                cmd -> {
                    if (cmd.contains("--web-worker")) {
                        workerAttempts.incrementAndGet();
                        return new FakeFailingProcess(2);
                    }
                    oneShotAttempts.incrementAndGet();
                    return new FakeOneShotProcess("{\"ok\":true,\"providers\":[{\"id\":\"openai\",\"connected\":true}]}\n", lastStdin);
                },
                true,
                true);

        ObjectNode first = service.status();
        assertTrue(first.path("ok").asBoolean());
        assertEquals(1, workerAttempts.get());
        assertEquals(1, oneShotAttempts.get());

        // Forced refresh should remember --web-worker is unsupported and go directly to --web-status
        ObjectNode second = service.status(true);
        assertTrue(second.path("ok").asBoolean());
        assertEquals(1, workerAttempts.get());
        assertEquals(2, oneShotAttempts.get());
    }

    @Test
    void mutationFollowedByForcedStatusRefreshDoesNotTriggerDoubleProbe() throws Exception {
        PipedOutputStream cliStdoutWriter = new PipedOutputStream();
        PipedInputStream cliStdout = new PipedInputStream(cliStdoutWriter);
        PipedOutputStream hostStdinWriter = new PipedOutputStream();
        PipedInputStream cliStdin = new PipedInputStream(hostStdinWriter);

        AtomicInteger statusCalls = new AtomicInteger();
        FakeInteractiveProcess proc = new FakeInteractiveProcess(cliStdout, hostStdinWriter);
        Thread fakeWorker = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(cliStdin, StandardCharsets.UTF_8));
                 PrintWriter out = new PrintWriter(cliStdoutWriter, true, StandardCharsets.UTF_8)) {
                out.println("{\"type\":\"ready\"}");
                String line;
                while ((line = in.readLine()) != null) {
                    var frame = JsonUtils.standardMapper().readTree(line);
                    String id = frame.path("id").asText("");
                    String op = frame.path("op").asText("");
                    if ("shutdown".equals(op)) {
                        out.println("{\"type\":\"bye\",\"ok\":true}");
                        proc.finish(0);
                        return;
                    }
                    if ("status".equals(op)) {
                        int n = statusCalls.incrementAndGet();
                        out.println("{\"id\":\"" + id + "\",\"ok\":true,\"response\":{\"ok\":true,\"seq\":" + n + ",\"providers\":[]}}");
                    } else if ("action".equals(op)) {
                        out.println("{\"id\":\"" + id + "\",\"ok\":true,\"response\":{\"ok\":true}}");
                    }
                }
            } catch (IOException ignored) {
                proc.finish(1);
            }
        }, "fake-auth-worker-no-double-probe");
        fakeWorker.setDaemon(true);
        fakeWorker.start();

        service = new HarnessAuthWebService(
                () -> List.of("/opt/kompile/bin/kompile"),
                cmd -> proc,
                true,
                true);

        // Initial status = 1 call
        assertEquals(1, service.status().path("seq").asInt());
        assertEquals(1, statusCalls.get());

        // Mutation invalidates cache lazily without spawning a racing background probe
        assertTrue(service.saveApiKey("openai", "work", "sk-test", true).path("ok").asBoolean());
        Thread.sleep(60);
        assertEquals(1, statusCalls.get(), "Mutation alone must not eagerly fire a racing status probe");

        // Immediate UI refresh triggers exactly one status call (total = 2, not 3)
        ObjectNode refreshed = service.status(true);
        assertEquals(2, refreshed.path("seq").asInt());
        assertEquals(2, statusCalls.get());
    }

    @Test
    void warmWorkerRunsCliCommandsAndFeedsProcessesAndSourcesReadCaches() throws Exception {
        PipedOutputStream cliStdoutWriter = new PipedOutputStream();
        PipedInputStream cliStdout = new PipedInputStream(cliStdoutWriter);
        PipedOutputStream hostStdinWriter = new PipedOutputStream();
        PipedInputStream cliStdin = new PipedInputStream(hostStdinWriter);

        AtomicInteger cliWorkerCalls = new AtomicInteger();
        AtomicInteger fallbackSpawns = new AtomicInteger();
        FakeInteractiveProcess proc = new FakeInteractiveProcess(cliStdout, hostStdinWriter);
        Thread fakeWorker = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(cliStdin, StandardCharsets.UTF_8));
                 PrintWriter out = new PrintWriter(cliStdoutWriter, true, StandardCharsets.UTF_8)) {
                out.println("{\"type\":\"ready\"}");
                String line;
                while ((line = in.readLine()) != null) {
                    var frame = JsonUtils.standardMapper().readTree(line);
                    String id = frame.path("id").asText("");
                    String op = frame.path("op").asText("");
                    if ("shutdown".equals(op)) {
                        out.println("{\"type\":\"bye\",\"ok\":true}");
                        proc.finish(0);
                        return;
                    }
                    if ("cli".equals(op)) {
                        int n = cliWorkerCalls.incrementAndGet();
                        String stdout = "{\"ok\":true,\"seq\":" + n + ",\"processes\":[],\"sources\":[]}";
                        ObjectNode resp = JsonUtils.standardMapper().createObjectNode()
                                .put("exitCode", 0)
                                .put("stdout", stdout)
                                .put("stderr", "");
                        ObjectNode envelope = JsonUtils.standardMapper().createObjectNode()
                                .put("id", id)
                                .put("ok", true);
                        envelope.set("response", resp);
                        out.println(JsonUtils.standardMapper().writeValueAsString(envelope));
                    }
                }
            } catch (IOException ignored) {
                proc.finish(1);
            }
        }, "fake-auth-worker-cli");
        fakeWorker.setDaemon(true);
        fakeWorker.start();

        service = new HarnessAuthWebService(
                () -> List.of("/opt/kompile/bin/kompile"),
                cmd -> proc,
                true,
                true);

        HarnessProcessesWebService processes = new HarnessProcessesWebService((args, timeout) -> {
            fallbackSpawns.incrementAndGet();
            return new HarnessProcessesWebService.CommandOutcome(0, "{\"ok\":true,\"fallback\":true}", "");
        }, true, true);
        processes.setAuthWorker(service);

        ObjectNode p1 = processes.list(null, "all", "all");
        ObjectNode p2 = processes.list(null, "all", "all");
        assertEquals(1, p1.path("seq").asInt());
        assertEquals(1, p2.path("seq").asInt(), "Second identical list() within TTL must hit read cache");
        assertEquals(1, cliWorkerCalls.get());
        assertEquals(0, fallbackSpawns.get(), "Warm worker should avoid cold fallback subprocesses");

        // Mutation invalidates read cache so next list() hits worker again
        processes.cleanup(null);
        ObjectNode p3 = processes.list(null, "all", "all");
        assertTrue(p3.path("seq").asInt() > 1);
        assertEquals(0, fallbackSpawns.get());

        HarnessSourcesWebService sources = new HarnessSourcesWebService(
                (args, timeout) -> {
                    fallbackSpawns.incrementAndGet();
                    return new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true,\"fallback\":true}", "");
                },
                (args, log) -> null,
                Path.of(System.getProperty("java.io.tmpdir")),
                true,
                true);
        sources.setAuthWorker(service);

        int callsBeforeSources = cliWorkerCalls.get();
        ObjectNode s1 = sources.status();
        ObjectNode s2 = sources.status();
        assertEquals(s1.path("seq").asInt(), s2.path("seq").asInt(), "Second status() within TTL must hit read cache");
        assertEquals(callsBeforeSources + 1, cliWorkerCalls.get());
        assertEquals(0, fallbackSpawns.get());
    }

    @Test
    void testIntegrationRunsDryRunPreviewAndValidatesSourceType() throws Exception {
        AtomicReference<List<String>> capturedCmd = new AtomicReference<>();
        AtomicReference<String> ignoredStdin = new AtomicReference<>();
        service = new HarnessAuthWebService(
                () -> List.of("/opt/kompile/bin/kompile"),
                (cmd, env) -> {
                    capturedCmd.set(cmd);
                    return new FakeOneShotProcess("Dry-run loaded 2 Google Drive documents\n- Roadmap.pdf\n- Spec.docx\n", ignoredStdin);
                },
                false,
                false);

        ObjectNode res = service.testIntegration("gdrive", "root", 3);
        assertTrue(res.path("ok").asBoolean());
        assertEquals("gdrive", res.path("sourceType").asText());
        assertEquals("Dry-run loaded 2 Google Drive documents", res.path("summary").asText());
        assertTrue(capturedCmd.get().containsAll(List.of("auth", "source", "ingest", "gdrive", "--local", "--dry-run", "--max-documents", "3", "--path", "root", "--set", "maxFiles=3")));

        assertThrows(IllegalArgumentException.class, () -> service.testIntegration("rm -rf /", "", 3));
    }

    @Test
    void startLoginPassesValidatedGoogleScopesEnvironmentVariable() throws Exception {
        AtomicReference<Map<String, String>> capturedEnv = new AtomicReference<>();
        PipedOutputStream cliStdoutWriter = new PipedOutputStream();
        PipedInputStream cliStdout = new PipedInputStream(cliStdoutWriter);
        PipedOutputStream hostStdinWriter = new PipedOutputStream();
        PipedInputStream ignoredCliStdin = new PipedInputStream(hostStdinWriter);
        FakeInteractiveProcess proc = new FakeInteractiveProcess(cliStdout, hostStdinWriter);
        try (PrintWriter out = new PrintWriter(cliStdoutWriter, true, StandardCharsets.UTF_8)) {
            out.println("{\"type\":\"url\",\"url\":\"https://accounts.google.com/o/oauth2/v2/auth\",\"instructions\":\"Sign in\"}");
        }
        service = new HarnessAuthWebService(
                () -> List.of("/opt/kompile/bin/kompile"),
                (cmd, env) -> {
                    capturedEnv.set(env);
                    return proc;
                },
                false,
                false);

        ObjectNode snap = service.startLogin("google", "browser", null, false, null, null,
                "https://www.googleapis.com/auth/drive.readonly https://www.googleapis.com/auth/gmail.readonly");
        assertEquals("https://accounts.google.com/o/oauth2/v2/auth", snap.path("authorizationUrl").asText());
        String passedScopes = capturedEnv.get().get("KOMPILE_GOOGLE_SCOPES");
        assertNotNull(passedScopes);
        assertTrue(passedScopes.contains("drive.readonly"));
        assertTrue(passedScopes.contains("gmail.readonly"));
        assertTrue(passedScopes.contains("email"));
        assertTrue(passedScopes.contains("profile"));

        assertThrows(IllegalArgumentException.class, () -> service.startLogin(
                "google", "browser", null, false, null, null, "https://evil.example/scope"));
    }

    @Test
    void runCliCommandMarksCliOpUnsupportedWhenOlderWorkerRejectsIt() throws Exception {
        PipedOutputStream cliStdoutWriter = new PipedOutputStream();
        PipedInputStream cliStdout = new PipedInputStream(cliStdoutWriter);
        PipedOutputStream hostStdinWriter = new PipedOutputStream();
        PipedInputStream cliStdin = new PipedInputStream(hostStdinWriter);

        AtomicInteger cliAttempts = new AtomicInteger();
        FakeInteractiveProcess proc = new FakeInteractiveProcess(cliStdout, hostStdinWriter);
        Thread fakeWorker = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(cliStdin, StandardCharsets.UTF_8));
                 PrintWriter out = new PrintWriter(cliStdoutWriter, true, StandardCharsets.UTF_8)) {
                out.println("{\"type\":\"ready\"}");
                String line;
                while ((line = in.readLine()) != null) {
                    var frame = JsonUtils.standardMapper().readTree(line);
                    String id = frame.path("id").asText("");
                    String op = frame.path("op").asText("");
                    if ("shutdown".equals(op)) {
                        out.println("{\"type\":\"bye\",\"ok\":true}");
                        proc.finish(0);
                        return;
                    }
                    if ("cli".equals(op)) {
                        cliAttempts.incrementAndGet();
                        out.println("{\"id\":\"" + id + "\",\"ok\":false,\"response\":{\"ok\":false,\"error\":\"Unsupported worker op: cli\"}}");
                    }
                }
            } catch (IOException ignored) {
                proc.finish(1);
            }
        }, "fake-auth-worker-legacy");
        fakeWorker.setDaemon(true);
        fakeWorker.start();

        service = new HarnessAuthWebService(
                () -> List.of("/opt/kompile/bin/kompile"),
                cmd -> proc,
                true,
                true);

        assertNull(service.runCliCommand(List.of("processes", "list", "--json"), 10));
        assertEquals(1, cliAttempts.get());
        // Second call short-circuits immediately without hitting the legacy worker again
        assertNull(service.runCliCommand(List.of("sources", "status", "--json"), 10));
        assertEquals(1, cliAttempts.get());
    }

    @Test
    void prewarmOnStartupDoesNotDeadlockAndCoalescesConcurrentStatusRequests() throws Exception {
        PipedOutputStream cliStdoutWriter = new PipedOutputStream();
        PipedInputStream cliStdout = new PipedInputStream(cliStdoutWriter);
        PipedOutputStream hostStdinWriter = new PipedOutputStream();
        PipedInputStream cliStdin = new PipedInputStream(hostStdinWriter);

        AtomicInteger statusCalls = new AtomicInteger();
        FakeInteractiveProcess proc = new FakeInteractiveProcess(cliStdout, hostStdinWriter);
        Thread fakeWorker = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(cliStdin, StandardCharsets.UTF_8));
                 PrintWriter out = new PrintWriter(cliStdoutWriter, true, StandardCharsets.UTF_8)) {
                out.println("{\"type\":\"ready\"}");
                String line;
                while ((line = in.readLine()) != null) {
                    var frame = JsonUtils.standardMapper().readTree(line);
                    String id = frame.path("id").asText("");
                    String op = frame.path("op").asText("");
                    if ("shutdown".equals(op)) {
                        out.println("{\"type\":\"bye\",\"ok\":true}");
                        proc.finish(0);
                        return;
                    }
                    if ("status".equals(op)) {
                        int n = statusCalls.incrementAndGet();
                        try {
                            Thread.sleep(80);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        out.println("{\"id\":\"" + id + "\",\"ok\":true,\"response\":{\"ok\":true,\"seq\":" + n + ",\"providers\":[]}}");
                    }
                }
            } catch (IOException ignored) {
                proc.finish(1);
            }
        }, "fake-auth-worker-prewarm");
        fakeWorker.setDaemon(true);
        fakeWorker.start();

        service = new HarnessAuthWebService(
                () -> List.of("/opt/kompile/bin/kompile"),
                cmd -> proc,
                true,
                true);

        long startNanos = System.nanoTime();
        service.prewarmOnStartup();
        var concurrentPool = Executors.newSingleThreadExecutor();
        ObjectNode first;
        ObjectNode second;
        try {
            Future<ObjectNode> concurrentForced = concurrentPool.submit(() -> service.status(true));
            first = service.status(false);
            second = concurrentForced.get(3, TimeUnit.SECONDS);
        } finally {
            concurrentPool.shutdownNow();
        }
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        assertTrue(first.path("ok").asBoolean());
        assertTrue(second.path("ok").asBoolean());
        assertEquals(1, statusCalls.get(), "Startup prewarm and concurrent status calls should coalesce onto one probe");
        assertTrue(elapsedMs < 3_000L, "prewarmOnStartup() must not self-deadlock status(), took " + elapsedMs + "ms");
    }

    @Test
    void slowCliCommandDoesNotBlockAuthStatus() throws Exception {
        CountDownLatch cliInProgress = new CountDownLatch(1);
        CountDownLatch releaseCli = new CountDownLatch(1);

        // Two independent fake worker processes: one for cliWorkerSlot (slow), one for authWorkerSlot (fast).
        AtomicInteger workerSpawns = new AtomicInteger();
        service = new HarnessAuthWebService(
                () -> List.of("/opt/kompile/bin/kompile"),
                cmd -> {
                    int spawn = workerSpawns.incrementAndGet();
                    PipedOutputStream cliStdoutWriter = new PipedOutputStream();
                    PipedInputStream cliStdout = new PipedInputStream(cliStdoutWriter);
                    PipedOutputStream hostStdinWriter = new PipedOutputStream();
                    PipedInputStream cliStdin = new PipedInputStream(hostStdinWriter);
                    FakeInteractiveProcess proc = new FakeInteractiveProcess(cliStdout, hostStdinWriter);
                    Thread t = new Thread(() -> {
                        try (BufferedReader in = new BufferedReader(new InputStreamReader(cliStdin, StandardCharsets.UTF_8));
                             PrintWriter out = new PrintWriter(cliStdoutWriter, true, StandardCharsets.UTF_8)) {
                            out.println("{\"type\":\"ready\"}");
                            String line;
                            while ((line = in.readLine()) != null) {
                                var frame = JsonUtils.standardMapper().readTree(line);
                                String id = frame.path("id").asText("");
                                String op = frame.path("op").asText("");
                                if ("shutdown".equals(op)) {
                                    out.println("{\"type\":\"bye\",\"ok\":true}");
                                    proc.finish(0);
                                    return;
                                }
                                if ("cli".equals(op)) {
                                    cliInProgress.countDown();
                                    try {
                                        releaseCli.await(5, TimeUnit.SECONDS);
                                    } catch (InterruptedException ignored) {
                                        Thread.currentThread().interrupt();
                                    }
                                    out.println("{\"id\":\"" + id + "\",\"ok\":true,\"response\":{\"ok\":true,\"exitCode\":0,\"stdout\":\"{}\",\"stderr\":\"\"}}");
                                } else if ("status".equals(op)) {
                                    out.println("{\"id\":\"" + id + "\",\"ok\":true,\"response\":{\"ok\":true,\"providers\":[{\"id\":\"openai\",\"connected\":true}]}}");
                                }
                            }
                        } catch (IOException ignored) {
                            proc.finish(1);
                        }
                    }, "fake-worker-slot-" + spawn);
                    t.setDaemon(true);
                    t.start();
                    return proc;
                },
                true,
                true);

        var exec = Executors.newSingleThreadExecutor();
        try {
            Future<HarnessAuthWebService.CliWorkerResult> slowCli = exec.submit(
                    () -> service.runCliCommand(List.of("sources", "status", "--json"), 10));
            assertTrue(cliInProgress.await(3, TimeUnit.SECONDS), "CLI command should enter the CLI worker");

            long startNanos = System.nanoTime();
            ObjectNode authStatus = service.status(true);
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

            assertTrue(authStatus.path("ok").asBoolean());
            assertTrue(elapsedMs < 2_000L,
                    "Auth status must not block behind a slow sources/processes CLI command, took " + elapsedMs + "ms");

            releaseCli.countDown();
            HarnessAuthWebService.CliWorkerResult cliResult = slowCli.get(3, TimeUnit.SECONDS);
            assertNotNull(cliResult);
            assertEquals(0, cliResult.exitCode());
        } finally {
            releaseCli.countDown();
            exec.shutdownNow();
        }
    }

    @Test
    void timedOutStatusClearsInFlightFutureSoNextCallRecovers() throws Exception {
        AtomicInteger callCount = new AtomicInteger();
        CountDownLatch releaseHungFallback = new CountDownLatch(1);
        service = new HarnessAuthWebService(
                () -> List.of("/opt/kompile/bin/kompile"),
                cmd -> {
                    int n = callCount.incrementAndGet();
                    if (n == 1) {
                        // First status attempt hangs until released
                        PipedOutputStream neverWritten = new PipedOutputStream();
                        PipedInputStream hangingStdout = new PipedInputStream(neverWritten);
                        return new Process() {
                            @Override public OutputStream getOutputStream() { return OutputStream.nullOutputStream(); }
                            @Override public InputStream getInputStream() { return hangingStdout; }
                            @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
                            @Override public int waitFor() throws InterruptedException {
                                releaseHungFallback.await(10, TimeUnit.SECONDS);
                                return 1;
                            }
                            @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
                                return releaseHungFallback.await(timeout, unit);
                            }
                            @Override public int exitValue() { return 1; }
                            @Override public void destroy() { releaseHungFallback.countDown(); }
                            @Override public boolean isAlive() { return releaseHungFallback.getCount() > 0; }
                        };
                    }
                    return new FakeOneShotProcess("{\"ok\":true,\"providers\":[{\"id\":\"openai\",\"connected\":true}]}\n",
                            new AtomicReference<>());
                },
                false,
                true);
        service.setStatusTimeoutsForTest(1, 1, 5);

        HarnessAuthWebService.StatusUnavailableException firstErr = assertThrows(
                HarnessAuthWebService.StatusUnavailableException.class, () -> service.status());
        assertTrue(firstErr.getMessage().contains("timed out"));
        assertTrue(firstErr.getMessage().contains("oneshot-fallback-waiting"),
                "Timeout message must name active phase: " + firstErr.getMessage());
        assertTrue(firstErr.getMessage().contains("/opt/kompile/bin/kompile"),
                "Timeout message must name resolved launcher: " + firstErr.getMessage());
        assertNotNull(firstErr.diagnostics());
        assertEquals("oneshot-fallback-waiting", firstErr.diagnostics().path("phase").asText());
        assertEquals("/opt/kompile/bin/kompile", firstErr.diagnostics().path("launcher").asText());
        assertTrue(firstErr.diagnostics().path("events").size() > 0);

        ObjectNode liveDiag = service.statusDiagnostics();
        assertEquals("oneshot-fallback-waiting", liveDiag.path("phase").asText());

        // Second call must NOT coalesce onto the timed-out future; it should start fresh and succeed.
        ObjectNode recovered = service.status();
        assertTrue(recovered.path("ok").asBoolean());
        assertEquals("openai", recovered.path("providers").get(0).path("id").asText());
        assertEquals("completed", service.statusDiagnostics().path("phase").asText());
        releaseHungFallback.countDown();
    }

    private static final class FakeFailingProcess extends Process {
        private final int exitCode;
        FakeFailingProcess(int exitCode) { this.exitCode = exitCode; }
        @Override public OutputStream getOutputStream() { return OutputStream.nullOutputStream(); }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public InputStream getErrorStream() { return new ByteArrayInputStream("Unknown option: --web-worker\n".getBytes(StandardCharsets.UTF_8)); }
        @Override public int waitFor() { return exitCode; }
        @Override public boolean waitFor(long timeout, TimeUnit unit) { return true; }
        @Override public int exitValue() { return exitCode; }
        @Override public void destroy() { }
        @Override public boolean isAlive() { return false; }
    }

    private static final class FakeOneShotProcess extends Process {
        private final InputStream stdout;
        private final ByteArrayOutputStream stdin;
        private final AtomicReference<String> stdinCapture;

        FakeOneShotProcess(String stdoutText, AtomicReference<String> stdinCapture) {
            this.stdout = new ByteArrayInputStream(stdoutText.getBytes(StandardCharsets.UTF_8));
            this.stdinCapture = stdinCapture;
            this.stdin = new ByteArrayOutputStream() {
                @Override
                public void close() throws IOException {
                    super.close();
                    stdinCapture.set(toString(StandardCharsets.UTF_8));
                }
            };
        }

        @Override public OutputStream getOutputStream() { return stdin; }
        @Override public InputStream getInputStream() { return stdout; }
        @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public int waitFor() { return 0; }
        @Override public boolean waitFor(long timeout, TimeUnit unit) { return true; }
        @Override public int exitValue() { return 0; }
        @Override public void destroy() { }
        @Override public boolean isAlive() { return false; }
    }

    private static final class FakeInteractiveProcess extends Process {
        private final InputStream stdout;
        private final OutputStream stdin;
        private volatile boolean alive = true;
        private volatile int exitCode = 0;

        FakeInteractiveProcess(InputStream stdout, OutputStream stdin) {
            this.stdout = stdout;
            this.stdin = stdin;
        }

        void finish(int code) {
            this.exitCode = code;
            this.alive = false;
        }

        @Override public OutputStream getOutputStream() { return stdin; }
        @Override public InputStream getInputStream() { return stdout; }
        @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public int waitFor() { return exitCode; }
        @Override public boolean waitFor(long timeout, TimeUnit unit) { return !alive; }
        @Override public int exitValue() { return exitCode; }
        @Override public void destroy() { alive = false; }
        @Override public boolean isAlive() { return alive; }
    }
}
