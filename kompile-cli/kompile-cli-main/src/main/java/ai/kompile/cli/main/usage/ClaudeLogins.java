/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * When Claude Code's own login changed: every {@code /login} and {@code /logout} typed into
 * Claude Code is kept, with its time, in {@code <config>/history.jsonl}. Between two of them the
 * login every Claude Code process without a setup token runs on stayed the same. Only those
 * command lines are read (no prompt text is kept); the result is cached by file size.
 */
public final class ClaudeLogins {
    private static final Pattern COMMAND = Pattern.compile("\"display\":\"/(login|logout)(\\s[^\"]*)?\"");
    private static final Pattern TIME = Pattern.compile("\"timestamp\":(\\d{10,16})");
    private static final Map<Path, Cached> CACHE = new ConcurrentHashMap<>();

    private record Cached(long size, List<Instant> times) { }

    private ClaudeLogins() { }

    /** Every login change recorded under {@code configDir}, oldest first; empty when there is no history. */
    public static List<Instant> of(Path configDir) {
        if (configDir == null) return List.of();
        Path history = configDir.resolve("history.jsonl");
        long size;
        try {
            size = Files.isRegularFile(history) ? Files.size(history) : -1;
        } catch (IOException unreadable) {
            size = -1;
        }
        if (size < 0) return List.of();
        Cached cached = CACHE.get(history);
        if (cached != null && cached.size() == size) return cached.times();
        List<Instant> times = new ArrayList<>();
        // Lenient decoding: one bad byte in years of history must not hide every login.
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(Files.newInputStream(history), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.contains("\"display\":\"/log")) continue;
                if (!COMMAND.matcher(line).find()) continue;
                Matcher time = TIME.matcher(line);
                if (time.find()) times.add(Instant.ofEpochMilli(Long.parseLong(time.group(1))));
            }
        } catch (IOException | RuntimeException unreadable) {
            return List.of();
        }
        times.sort(null);
        List<Instant> value = List.copyOf(times);
        CACHE.put(history, new Cached(size, value));
        return value;
    }
}
