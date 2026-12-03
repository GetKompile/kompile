/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import ai.kompile.cli.common.KompileHome;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Tells a launcher that Kompile's MCP server has handed its tools to the agent that started it.
 * <p>
 * agy connects its MCP servers in the background: a prompt sent before the {@code kompile
 * mcp-stdio} it started has answered {@code tools/list} runs without Kompile's tools (agy
 * 1.5.18, verified live), while agy's own tools are already redirected to them. So the launcher
 * names a marker file in {@link #ENV}, which reaches the server through agy's environment; the
 * server creates it once it has sent its first tool list ({@link #signal}), and the launcher
 * holds the first prompt until it exists ({@link #await}).
 */
public final class McpToolsReady {

    /** The marker file a Kompile MCP server creates after its first {@code tools/list} answer. */
    public static final String ENV = "KOMPILE_MCP_TOOLS_READY_FILE";

    /** Markers this process has created: later tool lists for the same launcher are free. */
    private static final Set<String> SIGNALLED = ConcurrentHashMap.newKeySet();

    private McpToolsReady() {
    }

    /** A fresh marker path for one agent process; nothing exists there yet. */
    public static Path newMarker() throws IOException {
        Path directory = KompileHome.runtimeDirectory().toPath().resolve("mcp-tools-ready");
        Files.createDirectories(directory);
        return directory.resolve(UUID.randomUUID() + ".ready");
    }

    /**
     * Create {@code marker} (the value of {@link #ENV}), once per marker in this process;
     * nothing when it is blank. A failure is reported, never thrown: the server keeps serving.
     */
    public static void signal(String marker) {
        if (marker == null || marker.isBlank() || !SIGNALLED.add(marker.trim())) return;
        write(marker);
    }

    /** Create {@code marker} atomically, so a waiter never sees a half-written file. */
    static void write(String marker) {
        try {
            Path file = Path.of(marker.trim());
            Path staging = file.resolveSibling(file.getFileName() + "." + ProcessHandle.current().pid() + ".tmp");
            Files.writeString(staging, Long.toString(ProcessHandle.current().pid()), StandardCharsets.UTF_8);
            try {
                Files.move(staging, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(staging, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            System.err.println("[MCP] Could not report the tools as ready at " + marker + ": " + e.getMessage());
        }
    }

    /** What {@link #await} saw. */
    public enum Outcome { READY, STOPPED, TIMED_OUT }

    /**
     * Wait until {@code marker} exists, {@code stop} holds (the agent exited, the turn was
     * cancelled) or {@code timeoutMs} passes.
     */
    public static Outcome await(Path marker, long timeoutMs, BooleanSupplier stop) {
        long deadline = System.nanoTime() + Math.max(0, timeoutMs) * 1_000_000L;
        while (true) {
            if (Files.exists(marker)) return Outcome.READY;
            if (stop != null && stop.getAsBoolean()) return Outcome.STOPPED;
            if (System.nanoTime() >= deadline) return Outcome.TIMED_OUT;
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Outcome.STOPPED;
            }
        }
    }
}
