/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.app.services.agent;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Slim web-harness bridge to Kompile CLI's {@code kompile auth source} NoteSync operations
 * (Obsidian/Notion sync config, connection listing, test, pull, and bidirectional sync).
 * Keeps zero server-crawl or ML dependencies on the chat-harness classpath.
 */
@Service
public class HarnessIntegrationsWebService {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;

    @FunctionalInterface
    public interface CommandRunner {
        CommandOutcome run(List<String> cliArgs, int timeoutSeconds) throws IOException;
    }

    public record CommandOutcome(int exitCode, String stdout, String stderr) { }

    private final CommandRunner runner;

    @Autowired
    public HarnessIntegrationsWebService() {
        this(HarnessIntegrationsWebService::executeLauncher);
    }

    HarnessIntegrationsWebService(CommandRunner runner) {
        this.runner = runner;
    }

    public ObjectNode getSyncConfig() throws IOException {
        return runJson(List.of("auth", "source", "sync-config"), DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode updateSyncConfig(
            Boolean obsidianEnabled,
            Boolean obsidianFileWatchEnabled,
            Boolean notionEnabled,
            Boolean schedulerEnabled,
            Long schedulerCheckIntervalMs) throws IOException {
        List<String> args = new ArrayList<>();
        args.add("auth");
        args.add("source");
        args.add("sync-config");
        if (obsidianEnabled != null) {
            args.add("--obsidian-enabled");
            args.add(Boolean.toString(obsidianEnabled));
        }
        if (obsidianFileWatchEnabled != null) {
            args.add("--obsidian-watch");
            args.add(Boolean.toString(obsidianFileWatchEnabled));
        }
        if (notionEnabled != null) {
            args.add("--notion-enabled");
            args.add(Boolean.toString(notionEnabled));
        }
        if (schedulerEnabled != null) {
            args.add("--scheduler-enabled");
            args.add(Boolean.toString(schedulerEnabled));
        }
        if (schedulerCheckIntervalMs != null) {
            if (schedulerCheckIntervalMs <= 0) {
                throw new IllegalArgumentException("schedulerCheckIntervalMs must be positive");
            }
            args.add("--scheduler-interval-ms");
            args.add(Long.toString(schedulerCheckIntervalMs));
        }
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode listSyncConnections(long factSheetId) throws IOException {
        if (factSheetId <= 0) {
            throw new IllegalArgumentException("factSheetId must be positive");
        }
        return runJson(
                List.of("auth", "source", "list", "--fact-sheet-id", Long.toString(factSheetId), "--json"),
                DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode testSyncConnection(long connectionId) throws IOException {
        requirePositiveId(connectionId);
        return runJson(
                List.of("auth", "source", "test", Long.toString(connectionId), "--json"),
                DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode pullSyncConnection(long connectionId) throws IOException {
        requirePositiveId(connectionId);
        return runJson(
                List.of("auth", "source", "pull", Long.toString(connectionId), "--json"),
                120);
    }

    public ObjectNode triggerSyncConnection(long connectionId) throws IOException {
        requirePositiveId(connectionId);
        return runJson(
                List.of("auth", "source", "sync", Long.toString(connectionId), "--json"),
                120);
    }

    private static void requirePositiveId(long connectionId) {
        if (connectionId <= 0) {
            throw new IllegalArgumentException("connectionId must be positive");
        }
    }

    private ObjectNode runJson(List<String> args, int timeoutSeconds) throws IOException {
        CommandOutcome outcome = runner.run(args, timeoutSeconds);
        JsonNode parsed = extractJson(outcome.stdout());
        if (outcome.exitCode() != 0) {
            String detail = !outcome.stderr().isBlank() ? outcome.stderr().trim() : outcome.stdout().trim();
            throw new IOException("Integration command failed (exit " + outcome.exitCode() + ")"
                    + (detail.isEmpty() ? "" : ": " + detail));
        }
        if (parsed instanceof ObjectNode obj) {
            return obj;
        }
        ObjectNode wrapper = MAPPER.createObjectNode();
        wrapper.put("ok", true);
        if (parsed != null) {
            wrapper.set("items", parsed);
        }
        return wrapper;
    }

    private static JsonNode extractJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            return MAPPER.readTree(trimmed);
        } catch (IOException ignored) {
            int objStart = trimmed.indexOf('{');
            int arrStart = trimmed.indexOf('[');
            int start = (objStart >= 0 && (arrStart < 0 || objStart < arrStart)) ? objStart : arrStart;
            if (start < 0) {
                return null;
            }
            int end = start == objStart ? trimmed.lastIndexOf('}') : trimmed.lastIndexOf(']');
            if (end <= start) {
                return null;
            }
            try {
                return MAPPER.readTree(trimmed.substring(start, end + 1));
            } catch (IOException ignoredInner) {
                return null;
            }
        }
    }

    private static CommandOutcome executeLauncher(List<String> cliArgs, int timeoutSeconds) throws IOException {
        List<String> command = new ArrayList<>(KompileCliHarnessClient.resolveLauncher());
        command.addAll(cliArgs);
        Process process = new ProcessBuilder(command).start();
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        Thread outThread = drain(process.getInputStream(), stdout, "harness-int-out");
        Thread errThread = drain(process.getErrorStream(), stderr, "harness-int-err");
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("Kompile CLI integration command timed out after " + timeoutSeconds + "s");
            }
            outThread.join(2_000L);
            errThread.join(2_000L);
            return new CommandOutcome(process.exitValue(), stdout.toString(), stderr.toString());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("Interrupted waiting for Kompile CLI integration command", interrupted);
        }
    }

    private static Thread drain(InputStream stream, StringBuilder dest, String name) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (dest.length() < 65_536) {
                        if (!dest.isEmpty()) dest.append('\n');
                        dest.append(line);
                    }
                }
            } catch (IOException ignored) {
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }
}
