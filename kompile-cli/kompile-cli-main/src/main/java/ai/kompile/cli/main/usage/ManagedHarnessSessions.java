/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Which outside-harness sessions Kompile launched itself. Kompile already journals those requests,
 * so the usage receiver skips their telemetry ({@code kompile.managed=true}) and the importers skip
 * their transcripts. Backed by the append-only {@code ~/.kompile/usage/managed-sessions.jsonl}
 * ({@code {harness, sessionId, at}} per line) with an in-memory cache. Never throws.
 */
public final class ManagedHarnessSessions {

    public static final String CLAUDE_CODE = "claude-code";
    public static final String FILE_NAME = "managed-sessions.jsonl";
    /** The OTel resource attribute that tags a child Kompile launched; the receiver skips records carrying it. */
    public static final String MANAGED_RESOURCE_ATTRIBUTE = "kompile.managed=true";
    static final String OTEL_RESOURCE_ATTRIBUTES_ENV = "OTEL_RESOURCE_ATTRIBUTES";
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Object LOCK = new Object();
    private static final Set<String> KNOWN = new HashSet<>();
    private static Path loadedFrom;

    private ManagedHarnessSessions() { }

    /** Remembers that Kompile launched {@code sessionId} under {@code harness}. Idempotent. */
    public static void record(String harness, String sessionId) {
        if (blank(harness) || blank(sessionId)) return;
        try {
            synchronized (LOCK) {
                Path file = file();
                ensureLoaded(file);
                String key = key(harness, sessionId);
                if (KNOWN.contains(key)) return;
                Files.createDirectories(file.toAbsolutePath().getParent());
                ObjectNode line = MAPPER.createObjectNode();
                line.put("harness", harness);
                line.put("sessionId", sessionId);
                line.put("at", Instant.now().toString());
                Files.writeString(file, MAPPER.writeValueAsString(line) + "\n", StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE);
                KNOWN.add(key);
            }
        } catch (Exception ignored) {
            // Bookkeeping must never break the launch it describes.
        }
    }

    /** True when Kompile launched this session. Unknown or unreadable state answers false. */
    public static boolean isManaged(String harness, String sessionId) {
        if (blank(harness) || blank(sessionId)) return false;
        try {
            synchronized (LOCK) {
                ensureLoaded(file());
                return KNOWN.contains(key(harness, sessionId));
            }
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * Tags a child process's environment with {@link #MANAGED_RESOURCE_ATTRIBUTE}, appended to any
     * {@code OTEL_RESOURCE_ATTRIBUTES} the parent already set, so the child's own telemetry says it
     * is Kompile-managed. Idempotent.
     */
    public static ProcessBuilder markTelemetry(ProcessBuilder builder) {
        if (builder == null) return null;
        Map<String, String> env = builder.environment();
        String existing = env.get(OTEL_RESOURCE_ATTRIBUTES_ENV);
        if (existing == null || existing.isBlank()) {
            env.put(OTEL_RESOURCE_ATTRIBUTES_ENV, MANAGED_RESOURCE_ATTRIBUTE);
        } else if (!existing.contains(MANAGED_RESOURCE_ATTRIBUTE)) {
            String base = existing.strip();
            env.put(OTEL_RESOURCE_ATTRIBUTES_ENV,
                    base.endsWith(",") ? base + MANAGED_RESOURCE_ATTRIBUTE : base + "," + MANAGED_RESOURCE_ATTRIBUTE);
        }
        return builder;
    }

    static Path file() {
        return KompileHome.homeDirectory().toPath().resolve("usage").resolve(FILE_NAME);
    }

    /** Reloads the cache when the home directory (and so the file) has changed since the last call. */
    private static void ensureLoaded(Path file) {
        if (file.equals(loadedFrom)) return;
        KNOWN.clear();
        loadedFrom = file;
        if (!Files.isRegularFile(file)) return;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    JsonNode node = MAPPER.readTree(line);
                    String harness = node.path("harness").asText("");
                    String id = node.path("sessionId").asText("");
                    if (!harness.isEmpty() && !id.isEmpty()) KNOWN.add(key(harness, id));
                } catch (IOException malformed) {
                    // Skip a torn or hand-edited line; the rest still count.
                }
            }
        } catch (IOException unreadable) {
            // An unreadable file leaves the cache empty; isManaged answers false for unknown sessions.
        }
    }

    private static String key(String harness, String sessionId) {
        return harness.strip() + '\n' + sessionId.strip();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
