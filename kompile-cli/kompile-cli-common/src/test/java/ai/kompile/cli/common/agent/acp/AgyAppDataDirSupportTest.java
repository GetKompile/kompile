/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgyAppDataDirSupportTest {

    @TempDir
    Path dir;

    @Test
    void extractsRelativeAppDataDirFromCrossAppResumeError() {
        String realError = "Session not found: d1e0501f-65cc-4f22-86ea-6dfd3ceb03a8 belongs to another app "
                + "(app data dir \"antigravity\") and cannot be loaded or resumed here";
        assertEquals("antigravity", AgyAppDataDirSupport.extractRequiredAppDataDir(realError));
        assertNull(AgyAppDataDirSupport.extractRequiredAppDataDir("Session not found: unknown"));
        assertNull(AgyAppDataDirSupport.extractRequiredAppDataDir(
                "belongs to another app (app data dir \"/etc/passwd\")"));
        assertNull(AgyAppDataDirSupport.extractRequiredAppDataDir(
                "belongs to another app (app data dir \"../antigravity\")"));
    }

    @Test
    void withAppDataDirReplacesExistingFlagAndUpdatesIdentity() {
        AgyAcpSession.Launch base = new AgyAcpSession.Launch(
                "agy", List.of("acp", "--app-data-dir", "antigravity-cli", "--dangerously-skip-permissions"),
                dir, env -> List.of(), "id-1", true);
        AgyAcpSession.Launch updated = AgyAppDataDirSupport.withAppDataDir(base, "antigravity");
        assertEquals(List.of("acp", "--dangerously-skip-permissions", "--app-data-dir", "antigravity"),
                updated.arguments());
        assertEquals("antigravity", AgyAppDataDirSupport.currentAppDataDir(updated.arguments()));
        assertTrue(updated.identity().contains("app-data-dir=antigravity"));
        assertThrows(IllegalArgumentException.class, () -> AgyAppDataDirSupport.withAppDataDir(base, "../escape"));
    }

    @Test
    void openWithAppDataDirRetryRecoversFromCrossAppSessionResumeError() throws Exception {
        Path log = dir.resolve("retry.log");
        Path fakeAgy = dir.resolve("fake-agy-appdir.sh");
        Files.writeString(fakeAgy, """
                #!/usr/bin/env bash
                log="$FAKE_ACP_LOG"
                echo "ARGS $*" >> "$log"
                app_dir="antigravity-cli"
                prev=""
                for a in "$@"; do
                  if [[ "$prev" == "--app-data-dir" ]]; then app_dir="$a"; fi
                  prev="$a"
                done
                while IFS= read -r line; do
                  id=""; method=""; sid=""
                  [[ $line =~ \\"id\\":([0-9]+) ]] && id="${BASH_REMATCH[1]}"
                  [[ $line =~ \\"method\\":\\"([^\\"]+)\\" ]] && method="${BASH_REMATCH[1]}"
                  [[ $line =~ \\"sessionId\\":\\"([^\\"]+)\\" ]] && sid="${BASH_REMATCH[1]}"
                  case "$method" in
                    initialize)
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"protocolVersion":1,"agentInfo":{"name":"Fake ACP"},"agentCapabilities":{},"authMethods":[{"id":"oauth-personal"}]}}' ;;
                    session/resume)
                      if [[ "$app_dir" != "antigravity" ]]; then
                        echo '{"jsonrpc":"2.0","id":'"$id"',"error":{"code":-32602,"message":"Session not found: '"$sid"' belongs to another app (app data dir \\"antigravity\\") and cannot be loaded or resumed here"}}'
                      else
                        echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"sessionId":"'"$sid"'"}}'
                      fi ;;
                  esac
                done
                """, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(fakeAgy, PosixFilePermissions.fromString("rwxr-xr-x"));

        AgyAcpSession.Launch launch = new AgyAcpSession.Launch(
                fakeAgy.toString(), List.of("acp"), dir, env -> {
                    env.put("FAKE_ACP_LOG", log.toString());
                    return List.of();
                }, "initial", true);

        String targetSession = "d1e0501f-65cc-4f22-86ea-6dfd3ceb03a8";
        try (AgyAcpSession session = new AgyAcpSession()) {
            String resumed = AgyAppDataDirSupport.openWithAppDataDirRetry(session, launch, targetSession);
            assertEquals(targetSession, resumed);
        }

        List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
        assertEquals(2, lines.size());
        assertEquals("ARGS acp", lines.get(0));
        assertEquals("ARGS acp --app-data-dir antigravity", lines.get(1));
    }

    @Test
    void openWithAppDataDirRetryCallbackRebuildsLaunchSoSubsequentTurnReusesServer() throws Exception {
        Path log = dir.resolve("retry-callback.log");
        Path fakeAgy = dir.resolve("fake-agy-callback.sh");
        Files.writeString(fakeAgy, """
                #!/usr/bin/env bash
                log="$FAKE_ACP_LOG"
                echo "ARGS $*" >> "$log"
                app_dir="antigravity-cli"
                prev=""
                for a in "$@"; do
                  if [[ "$prev" == "--app-data-dir" ]]; then app_dir="$a"; fi
                  prev="$a"
                done
                while IFS= read -r line; do
                  id=""; method=""; sid=""
                  [[ $line =~ \\"id\\":([0-9]+) ]] && id="${BASH_REMATCH[1]}"
                  [[ $line =~ \\"method\\":\\"([^\\"]+)\\" ]] && method="${BASH_REMATCH[1]}"
                  [[ $line =~ \\"sessionId\\":\\"([^\\"]+)\\" ]] && sid="${BASH_REMATCH[1]}"
                  case "$method" in
                    initialize)
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"protocolVersion":1,"agentInfo":{"name":"Fake ACP"},"agentCapabilities":{},"authMethods":[{"id":"oauth-personal"}]}}' ;;
                    session/resume)
                      if [[ "$app_dir" != "antigravity" ]]; then
                        echo '{"jsonrpc":"2.0","id":'"$id"',"error":{"code":-32602,"message":"Session not found: '"$sid"' belongs to another app (app data dir \\"antigravity\\") and cannot be loaded or resumed here"}}'
                      else
                        echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"sessionId":"'"$sid"'"}}'
                      fi ;;
                  esac
                done
                """, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(fakeAgy, PosixFilePermissions.fromString("rwxr-xr-x"));

        java.util.concurrent.atomic.AtomicReference<String> resolvedDir = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.function.Function<String, AgyAcpSession.Launch> buildLaunch = appDataDir -> {
            List<String> args = appDataDir == null
                    ? List.of("acp")
                    : List.of("acp", "--app-data-dir", appDataDir);
            String identity = "canonical:" + (appDataDir == null ? "default" : appDataDir);
            return new AgyAcpSession.Launch(fakeAgy.toString(), args, dir, env -> {
                env.put("FAKE_ACP_LOG", log.toString());
                return List.of();
            }, identity, true);
        };

        String targetSession = "d1e0501f-65cc-4f22-86ea-6dfd3ceb03a8";
        try (AgyAcpSession session = new AgyAcpSession()) {
            String first = AgyAppDataDirSupport.openWithAppDataDirRetry(
                    session, buildLaunch.apply(resolvedDir.get()), targetSession, requiredDir -> {
                        resolvedDir.set(requiredDir);
                        return buildLaunch.apply(requiredDir);
                    });
            assertEquals(targetSession, first);
            assertEquals("antigravity", resolvedDir.get());

            // Second turn builds the same canonical Launch and must NOT restart the ACP server.
            String second = AgyAppDataDirSupport.openWithAppDataDirRetry(
                    session, buildLaunch.apply(resolvedDir.get()), targetSession, requiredDir -> {
                        resolvedDir.set(requiredDir);
                        return buildLaunch.apply(requiredDir);
                    });
            assertEquals(targetSession, second);
        }

        List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
        assertEquals(2, lines.size(), "second turn must reuse the retried antigravity ACP server: " + lines);
        assertEquals("ARGS acp", lines.get(0));
        assertEquals("ARGS acp --app-data-dir antigravity", lines.get(1));
    }
}
