package ai.kompile.app.services.agent;

import ai.kompile.cli.common.WebChatContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pty4j.PtyProcess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CliTerminalServiceActionsTest {

    @TempDir
    Path directory;

    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, String> previous = new HashMap<>();
    private CliTerminalService service;

    @BeforeEach
    void setUp() throws Exception {
        setProp(WebChatContext.WORKING_DIRECTORY, directory.toRealPath().toString());
        setProp(WebChatContext.MODE, "single");
        setProp(WebChatContext.CONFIG_SCOPE, "project");
        setProp(WebChatContext.WORKFLOW, "");
    }

    @AfterEach
    void tearDown() {
        try {
            if (service != null) service.close();
        } finally {
            previous.forEach((key, value) -> {
                if (value == null) System.clearProperty(key);
                else System.setProperty(key, value);
            });
        }
    }

    private void setProp(String key, String value) {
        if (!previous.containsKey(key)) previous.put(key, System.getProperty(key));
        System.setProperty(key, value);
    }

    @Test
    void buildsAllowlistedAuthAndSetupCommands() {
        List<String> launcher = List.of("/opt/kompile/bin/kompile");
        Path dir = Path.of("/tmp/project");

        assertEquals(List.of("/opt/kompile/bin/kompile", "auth", "login"),
                CliTerminalService.command(launcher, dir, null, "auth-login", null));
        assertEquals(List.of("/opt/kompile/bin/kompile", "auth", "login", "agy"),
                CliTerminalService.command(launcher, dir, null, "auth-login", " agy "));
        assertEquals(List.of("/opt/kompile/bin/kompile", "auth", "login", "github-copilot"),
                CliTerminalService.command(launcher, dir, null, "auth-login", "github-copilot"));
        assertEquals(List.of("/opt/kompile/bin/kompile", "auth", "list"),
                CliTerminalService.command(launcher, dir, null, "auth-list", null));
        assertEquals(List.of("/opt/kompile/bin/kompile", "chat", "--setup", "--working-dir", dir.toString()),
                CliTerminalService.command(launcher, dir, null, "setup", null));
    }

    @Test
    void rejectsUnknownActionsAndUnsafeProvidersBeforeSpawn() {
        CliTerminalService.Starter starter = mock(CliTerminalService.Starter.class);
        service = new CliTerminalService(mapper, () -> List.of("kompile"), starter);

        assertThrows(IllegalArgumentException.class, () ->
                service.launch("owner", new CliTerminalService.Launch(null, 80, 24, "bash", null)));
        assertThrows(IllegalArgumentException.class, () ->
                service.launch("owner", new CliTerminalService.Launch(null, 80, 24, "auth-login", "agy; id")));
        assertThrows(IllegalArgumentException.class, () ->
                service.launch("owner", new CliTerminalService.Launch(null, 80, 24, "auth-login", "--oauth")));
        assertThrows(IllegalArgumentException.class, () ->
                service.launch("owner", new CliTerminalService.Launch(null, 80, 24, "auth-list", "agy")));
        verifyNoInteractions(starter);
    }

    @Test
    void launchesAuthLoginWithMetadataAndNoChatTranscript() throws Exception {
        PtyProcess process = mock(PtyProcess.class);
        when(process.getInputStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(process.pid()).thenReturn(4242L);
        when(process.isAlive()).thenReturn(true);
        AtomicReference<List<String>> captured = new AtomicReference<>();
        service = new CliTerminalService(mapper, () -> List.of("kompile"), (cmd, dir, env, cols, rows) -> {
            captured.set(cmd);
            return process;
        });

        CliTerminalService.Launch payload = mapper.readValue(
                "{\"workingDirectory\":null,\"cols\":100,\"rows\":24,\"action\":\"auth-login\",\"provider\":\"agy\"}",
                CliTerminalService.Launch.class);
        CliTerminalService.View view = service.launch("owner", payload);

        assertEquals(List.of("kompile", "auth", "login", "agy"), captured.get());
        assertEquals("auth-login", view.action());
        assertEquals("kompile auth login agy", view.command());
        assertNull(view.sessionId());
        assertThrows(IllegalArgumentException.class, () -> service.transcript("owner", view.id()));
    }

    @Test
    void legacyLaunchJsonDefaultsToChatAction() throws Exception {
        CliTerminalService.Launch legacy = mapper.readValue(
                "{\"workingDirectory\":null,\"cols\":100,\"rows\":24}",
                CliTerminalService.Launch.class);
        assertNull(legacy.action());
        assertNull(legacy.provider());
    }

    @Test
    void allowsMoreThanEightTerminalsPerOwnerUpToConfiguredCap() throws Exception {
        service = new CliTerminalService(mapper, () -> List.of("kompile"), (cmd, dir, env, cols, rows) -> {
            PtyProcess process = mock(PtyProcess.class);
            when(process.getInputStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
            when(process.pid()).thenReturn(5000L);
            when(process.isAlive()).thenReturn(true);
            return process;
        });

        for (int i = 0; i < CliTerminalService.MAX_TERMINALS_PER_OWNER; i++) {
            service.launch("owner", new CliTerminalService.Launch(null, 80, 24));
        }
        assertEquals(CliTerminalService.MAX_TERMINALS_PER_OWNER, service.list("owner").size());
        assertThrows(IllegalStateException.class, () ->
                service.launch("owner", new CliTerminalService.Launch(null, 80, 24)));
    }
}
