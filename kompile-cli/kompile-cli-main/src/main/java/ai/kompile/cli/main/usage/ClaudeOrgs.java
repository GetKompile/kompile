/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Which account each Claude organization belongs to, and which organization each Claude Code
 * session was created on. Claude Code opens every session log with a {@code session-owner} line
 * naming the login the session was created on; it repeats that same line on every resumed turn
 * even after a {@code /login} switched accounts, so only the <em>first</em> one says who was
 * signed in then. The organization a turn actually used is its {@code credential_org}
 * attachment, which names no account: this index supplies it. An organization seen with more
 * than one account (a team organization) resolves to nobody.
 *
 * <p>Built from the head of every log under {@code <config>/projects/*}, once per process, and
 * rebuilt when a lookup misses on an index older than {@link #REFRESH_NANOS}. Never reads
 * credentials.
 */
public final class ClaudeOrgs {
    static final int HEAD_BYTES = 16 * 1024;
    static final long REFRESH_NANOS = TimeUnit.MINUTES.toNanos(5);
    private static final String TIMESTAMP = "\"timestamp\":\"";
    private static final Map<Path, ClaudeOrgs> INDEXES = new ConcurrentHashMap<>();

    /** A session created on {@code org} at {@code at}, its first timestamped line. */
    public record Sighting(Instant at, String org) { }

    private final Map<String, Set<String>> accounts = new HashMap<>();
    private final List<Sighting> creations;
    private final long builtNanos;

    private ClaudeOrgs(Map<String, Set<String>> accounts, List<Sighting> creations) {
        accounts.forEach((org, keys) -> this.accounts.put(org, new HashSet<>(keys)));
        this.creations = List.copyOf(creations);
        this.builtNanos = System.nanoTime();
    }

    /** The index for {@code configDir}, built on first use. */
    public static ClaudeOrgs of(Path configDir) {
        return INDEXES.computeIfAbsent(key(configDir), ClaudeOrgs::build);
    }

    /** The one account {@code org} belongs to, rebuilding a stale index once on a miss; null when unknown or shared. */
    public static String accountOf(Path configDir, String org) {
        if (configDir == null || org == null || org.isBlank()) return null;
        ClaudeOrgs index = of(configDir);
        String account = index.account(org);
        if (account == null && System.nanoTime() - index.builtNanos > REFRESH_NANOS) {
            index = build(key(configDir));
            INDEXES.put(key(configDir), index);
            account = index.account(org);
        }
        return account;
    }

    /** Record an owner line read elsewhere: {@code org} has account {@code account}. */
    public static void learn(Path configDir, String org, String account) {
        if (configDir == null || org == null || org.isBlank() || account == null) return;
        ClaudeOrgs index = of(configDir);
        synchronized (index) {
            index.accounts.computeIfAbsent(normalize(org), k -> new HashSet<>()).add(account);
        }
    }

    /** The one account seen with {@code org}; null when none or several. */
    public synchronized String account(String org) {
        Set<String> keys = org == null ? null : accounts.get(normalize(org));
        return keys != null && keys.size() == 1 ? keys.iterator().next() : null;
    }

    /** Sessions by creation time and organization, oldest first. */
    public List<Sighting> creations() {
        return creations;
    }

    static String normalize(String org) {
        return org.strip().toLowerCase(Locale.ROOT);
    }

    /** Forget every index (tests that rewrite a config directory). */
    static void clear() {
        INDEXES.clear();
    }

    private static Path key(Path configDir) {
        return configDir.toAbsolutePath().normalize();
    }

    private static ClaudeOrgs build(Path configDir) {
        Map<String, Set<String>> accounts = new HashMap<>();
        List<Sighting> creations = new ArrayList<>();
        Path projects = configDir.resolve("projects");
        if (Files.isDirectory(projects)) {
            try (DirectoryStream<Path> dirs = Files.newDirectoryStream(projects, Files::isDirectory)) {
                for (Path dir : dirs) {
                    try (DirectoryStream<Path> logs = Files.newDirectoryStream(dir, "*.jsonl")) {
                        for (Path log : logs) head(log, accounts, creations);
                    } catch (IOException unreadable) {
                        // A directory that cannot be listed adds nothing.
                    }
                }
            } catch (IOException unreadable) {
                // No projects to read.
            }
        }
        creations.sort((a, b) -> a.at().compareTo(b.at()));
        return new ClaudeOrgs(accounts, creations);
    }

    /** The log's first owner line and first timestamp, from its first {@value #HEAD_BYTES} bytes. */
    private static void head(Path log, Map<String, Set<String>> accounts, List<Sighting> creations) {
        byte[] bytes;
        try (InputStream in = Files.newInputStream(log)) {
            bytes = in.readNBytes(HEAD_BYTES);
        } catch (IOException unreadable) {
            return;
        }
        String org = null;
        Instant at = null;
        for (String line : new String(bytes, StandardCharsets.UTF_8).split("\n")) {
            if (org == null && line.contains("\"session-owner\"")) {
                try {
                    JsonNode node = JsonUtils.standardMapper().readTree(line);
                    String named = node.path("organizationUuid").asText("");
                    String account = UsageAccounts.claude(named, node.path("accountUuid").asText(""));
                    if (account == null) continue;
                    org = normalize(named);
                    accounts.computeIfAbsent(org, k -> new HashSet<>()).add(account);
                } catch (Exception malformed) {
                    // A truncated or foreign line.
                }
            }
            if (at == null) at = timestamp(line);
            if (org != null && at != null) break;
        }
        if (org != null && at != null) creations.add(new Sighting(at, org));
    }

    /** The line's {@code "timestamp"} (Claude Code stamps every message line), or null. */
    static Instant timestamp(String line) {
        int at = line.indexOf(TIMESTAMP);
        if (at < 0) return null;
        int start = at + TIMESTAMP.length();
        int end = line.indexOf('"', start);
        if (end < 0) return null;
        try {
            return Instant.parse(line.substring(start, end));
        } catch (RuntimeException notAnInstant) {
            return null;
        }
    }
}
