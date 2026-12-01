/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AgyAcpPoolTest {

    @TempDir
    Path dir;
    private Path fake;
    private Path log;

    @BeforeEach
    void writeFake() throws IOException {
        fake = FakeAcpServer.write(dir);
        log = dir.resolve("acp.log");
    }

    private AgyAcpSession.Launch launch(String identity) {
        return new AgyAcpSession.Launch(fake.toString(), AgyAcpSession.serverArguments(true), dir, environment -> {
            environment.put("FAKE_ACP_LOG", log.toString());
            return List.of();
        }, identity, true);
    }

    @Test
    void eachTurnIsANewConversationOnTheWarmServer() throws Exception {
        try (AgyAcpPool pool = new AgyAcpPool(2)) {
            assertEquals("Hello world", pool.run(launch("a"), null, "one", e -> { }, () -> false, 10_000, null).text());
            assertEquals("Hello world", pool.run(launch("a"), null, "two", e -> { }, () -> false, 10_000, null).text());
            assertEquals(1, FakeAcpServer.count(log, "ARGS"), "the second turn reuses the warm server");
            assertEquals(2, FakeAcpServer.count(log, "METHOD session/new"), "every turn is its own conversation");
            assertEquals(1, pool.idleCount());
        }
    }

    @Test
    void aDifferentIdentityGetsItsOwnServer() throws Exception {
        try (AgyAcpPool pool = new AgyAcpPool(2)) {
            pool.run(launch("a"), null, "one", e -> { }, () -> false, 10_000, null);
            pool.run(launch("b"), null, "two", e -> { }, () -> false, 10_000, null);
            assertEquals(2, FakeAcpServer.count(log, "ARGS"));
            assertEquals(2, pool.idleCount());
        }
    }

    @Test
    void aFailedTurnStopsItsServerAndTheModelIsSelectedFirst() throws Exception {
        AtomicReference<AgyAcpSession> started = new AtomicReference<>();
        try (AgyAcpPool pool = new AgyAcpPool(2)) {
            assertThrows(AgyAcpSession.TurnFailedException.class, () -> pool.run(launch("a"), "claude-sonnet-4-6",
                    "SLOW", e -> { }, () -> false, 300, started::set));
            assertNotNull(started.get());
            assertFalse(started.get().isRunning(), "a timed-out turn's server is not kept");
            assertEquals(0, pool.idleCount());
            assertEquals(1, FakeAcpServer.count(log, "METHOD session/set_config_option"));
        }
    }

    @Test
    void closingThePoolStopsItsIdleServers() throws Exception {
        AtomicReference<AgyAcpSession> started = new AtomicReference<>();
        AgyAcpPool pool = new AgyAcpPool(2);
        pool.run(launch("a"), null, "one", e -> { }, () -> false, 10_000, started::set);
        pool.close();
        assertFalse(started.get().isRunning());
        assertEquals(0, pool.idleCount());
    }

    @Test
    void aPoolWithoutIdleRoomStopsEachServerAfterItsTurn() throws Exception {
        AtomicReference<AgyAcpSession> started = new AtomicReference<>();
        try (AgyAcpPool pool = new AgyAcpPool(0)) {
            pool.run(launch("a"), null, "one", e -> { }, () -> false, 10_000, started::set);
            assertFalse(started.get().isRunning());
        }
    }
}
