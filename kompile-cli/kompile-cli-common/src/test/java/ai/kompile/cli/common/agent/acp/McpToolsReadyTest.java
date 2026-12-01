/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Kompile's MCP server tells the launcher agy holds its tools; the launcher waits for that, bounded. */
class McpToolsReadyTest {

    @TempDir
    Path dir;

    @Test
    void theMarkerIsWrittenWholeAndAWaiterSeesIt() throws Exception {
        Path marker = dir.resolve("agy.ready");
        assertEquals(McpToolsReady.Outcome.TIMED_OUT, McpToolsReady.await(marker, 200, () -> false));

        Thread server = new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                return;
            }
            McpToolsReady.write(marker.toString());
        });
        server.start();
        assertEquals(McpToolsReady.Outcome.READY, McpToolsReady.await(marker, 10_000, () -> false));
        server.join();
        assertEquals(Long.toString(ProcessHandle.current().pid()), Files.readString(marker));
        try (var siblings = Files.list(dir)) {
            assertEquals(List.of(marker), siblings.toList(), "no staging file is left beside the marker");
        }
    }

    @Test
    void eachLaunchersMarkerIsCreatedOnceAndABlankOneIsIgnored() throws Exception {
        Path first = dir.resolve("first.ready");
        Path second = dir.resolve("second.ready");
        McpToolsReady.signal(first.toString());
        assertTrue(Files.exists(first));

        // A later tool list for the same launcher does not touch the file again.
        Files.delete(first);
        McpToolsReady.signal(first.toString());
        assertFalse(Files.exists(first));

        // Another launcher served by this process still gets its signal.
        McpToolsReady.signal(second.toString());
        assertTrue(Files.exists(second));

        McpToolsReady.signal(" ");
        McpToolsReady.signal(null);
        try (var siblings = Files.list(dir)) {
            assertEquals(List.of(second), siblings.toList());
        }
    }

    @Test
    void aWaitEndsAsSoonAsItsStopHolds() {
        AtomicBoolean exited = new AtomicBoolean(true);
        long started = System.nanoTime();
        assertEquals(McpToolsReady.Outcome.STOPPED,
                McpToolsReady.await(dir.resolve("never.ready"), 10_000, exited::get));
        assertTrue((System.nanoTime() - started) / 1_000_000L < 2_000);
    }

    @Test
    void aFreshMarkerLivesUnderKompilesRuntimeDirectoryAndDoesNotExistYet() throws Exception {
        String realHome = System.getProperty("user.home");
        System.setProperty("user.home", dir.toString());
        try {
            Path first = McpToolsReady.newMarker();
            Path second = McpToolsReady.newMarker();
            assertTrue(first.startsWith(dir.resolve(".kompile").resolve("run")), first.toString());
            assertFalse(Files.exists(first));
            assertFalse(first.equals(second), "every agent process gets its own marker");
        } finally {
            System.setProperty("user.home", realHome);
        }
    }
}
