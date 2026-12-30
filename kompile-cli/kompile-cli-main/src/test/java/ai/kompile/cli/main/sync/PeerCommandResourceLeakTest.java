/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PeerCommandResourceLeakTest {

    @Test
    void repeatedPeerCommandStatusDoesNotLeakCoordinatorHeartbeatThreads(@TempDir Path tempDir) throws Exception {
        Path profileDir = tempDir.resolve("profile");
        Path projectDir = tempDir.resolve("project");
        String uniqueSession = "peer-leak-check-" + System.nanoTime();

        for (int i = 0; i < 5; i++) {
            int exitList = new CommandLine(new PeerCommand()).execute(
                    "list",
                    "--home", profileDir.toString(),
                    "--project", projectDir.toString(),
                    "--session", uniqueSession
            );
            assertEquals(0, exitList);
            int exitLocalStatus = new CommandLine(new PeerCommand()).execute(
                    "local_status",
                    "--home", profileDir.toString(),
                    "--project", projectDir.toString(),
                    "--session", uniqueSession
            );
            assertEquals(0, exitLocalStatus);
        }

        // Allow any daemon thread shutting down to exit cleanly.
        long deadline = System.currentTimeMillis() + 2_000L;
        long leaked;
        do {
            leaked = Thread.getAllStackTraces().keySet().stream()
                    .filter(Thread::isAlive)
                    .filter(t -> ("coord-heartbeat-" + uniqueSession).equals(t.getName()))
                    .count();
            if (leaked == 0) break;
            Thread.sleep(25L);
        } while (System.currentTimeMillis() < deadline);

        assertEquals(0L, leaked, "PeerCommand must not leak CoordinationStateManager heartbeat threads");
    }

    @Test
    void closeLocalResourcesPreservesLiveAgentRegistrationOnDisk(@TempDir Path tempDir) {
        String sessionId = "live-session-" + System.nanoTime();
        CoordinationStateManager live = new CoordinationStateManager(tempDir, sessionId, JsonUtils.standardMapper());
        try {
            live.registerAgent("testing", null, "live-agent", 0, ProcessHandle.current().pid());
            assertTrue(live.queryAgents().stream().anyMatch(a -> sessionId.equals(a.getSessionId())));

            CoordinationStateManager shortLived = CoordinationStateManager.forCli(
                    tempDir, sessionId, JsonUtils.standardMapper());
            shortLived.closeLocalResources();

            assertTrue(live.queryAgents().stream().anyMatch(a -> sessionId.equals(a.getSessionId())),
                    "closeLocalResources must not deregister another live coordinator's on-disk session");
        } finally {
            live.shutdown();
        }
    }
}
