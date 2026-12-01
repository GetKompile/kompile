/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Sends priced usage entries to an OTLP/HTTP JSON logs endpoint (any vendor's collector) as
 * {@code gen_ai.*} model-request records, so a dashboard outside Kompile can chart them. Offering
 * is O(1) and never blocks or throws: a full queue drops the entry and counts it. A daemon thread
 * drains the queue in batches. Entries recorded from a receiver ({@code otel:*} sources) are
 * exported only when {@code export.includeReceived} is set, so a telemetry loop cannot form.
 */
public final class UsageOtlpExporter implements AutoCloseable {

    public static final int DEFAULT_CAPACITY = 2048;
    static final int BATCH = 256;
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final Object LOCK = new Object();
    private static Path configFile;
    private static long configStamp = Long.MIN_VALUE;
    private static UsageOtlpExporter current;

    private final URI endpoint;
    private final boolean includeReceived;
    private final BlockingQueue<TokenUsageJournal.Entry> queue;
    private final HttpClient client =
            ai.kompile.cli.common.http.KompileHttpClient.sharedHttpClient(TIMEOUT);
    private final Thread worker;
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong exported = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private volatile boolean closed;

    /** @throws IllegalArgumentException when {@code endpoint} is not an http(s) URI */
    public UsageOtlpExporter(String endpoint, boolean includeReceived, int capacity) {
        URI uri = URI.create(endpoint);
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("usage export endpoint must be http(s): " + endpoint);
        }
        this.endpoint = uri;
        this.includeReceived = includeReceived;
        this.queue = new ArrayBlockingQueue<>(Math.max(1, capacity));
        this.worker = new Thread(this::drainLoop, "usage-otlp-exporter");
        this.worker.setDaemon(true);
        this.worker.start();
    }

    /** Queues {@code entry} for export. False when it was skipped, dropped, or the exporter is closed. */
    public boolean offer(TokenUsageJournal.Entry entry) {
        if (entry == null || closed) return false;
        if (!includeReceived && isReceived(entry)) return false;
        if (queue.offer(entry)) return true;
        dropped.incrementAndGet();
        return false;
    }

    public long droppedCount() {
        return dropped.get();
    }

    public long exportedCount() {
        return exported.get();
    }

    public long failedCount() {
        return failed.get();
    }

    @Override
    public void close() {
        closed = true;
        worker.interrupt();
    }

    /**
     * Hook for the journal: offers {@code entry} to the exporter configured in
     * {@code usage-telemetry.json}, if any. A no-op when no endpoint is set. Never throws.
     */
    public static void offerShared(TokenUsageJournal.Entry entry) {
        try {
            UsageOtlpExporter exporter = shared();
            if (exporter != null) exporter.offer(entry);
        } catch (RuntimeException ignored) {
            // Export is best-effort; the journal write that called us has already succeeded.
        }
    }

    /** The process's exporter for the current config, rebuilt when the config file changes. */
    static UsageOtlpExporter shared() {
        Path file = UsageTelemetryConfig.file();
        long stamp = stamp(file);
        synchronized (LOCK) {
            if (file.equals(configFile) && stamp == configStamp) return current;
            configFile = file;
            configStamp = stamp;
            if (current != null) {
                current.close();
                current = null;
            }
            UsageTelemetryConfig config = UsageTelemetryConfig.load(file);
            if (config.exportEndpoint() != null) {
                try {
                    current = new UsageOtlpExporter(config.exportEndpoint(), config.exportIncludeReceived(),
                            DEFAULT_CAPACITY);
                } catch (IllegalArgumentException badEndpoint) {
                    current = null;
                }
            }
            return current;
        }
    }

    /** The OTLP/HTTP JSON logs request carrying {@code batch}, one log record per entry. */
    static ObjectNode logsPayload(List<TokenUsageJournal.Entry> batch) {
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode group = root.putArray("resourceLogs").addObject();
        addAttribute(group.putObject("resource").putArray("attributes"), "service.name", "kompile");
        ObjectNode scope = group.putArray("scopeLogs").addObject();
        scope.putObject("scope").put("name", "ai.kompile.usage");
        ArrayNode records = scope.putArray("logRecords");
        for (TokenUsageJournal.Entry entry : batch) records.add(logRecord(entry));
        return root;
    }

    static ObjectNode logRecord(TokenUsageJournal.Entry entry) {
        ObjectNode record = MAPPER.createObjectNode();
        String nanos = Long.toString(epochNanos(entry.at()));
        record.put("timeUnixNano", nanos);
        record.put("observedTimeUnixNano", nanos);
        record.put("severityText", "INFO");
        record.putObject("body").put("stringValue", "model_request");
        ArrayNode attributes = record.putArray("attributes");
        TokenUsageJournal.Detail detail = entry.detail();
        addAttribute(attributes, "gen_ai.provider.name", entry.provider());
        addAttribute(attributes, "gen_ai.request.model", entry.model());
        addAttribute(attributes, "gen_ai.agent.name", entry.agent());
        addAttribute(attributes, "gen_ai.conversation.id", entry.sessionId());
        addAttribute(attributes, "kompile.session.id", entry.sessionId());
        if (entry.subagent()) addAttribute(attributes, "kompile.parent.session.id", entry.parentSessionId());
        // gen_ai.usage.input_tokens includes cache reads and writes; the journal's input does not.
        addIntAttribute(attributes, "gen_ai.usage.input_tokens", entry.input() + entry.cacheRead() + entry.cacheWrite());
        addIntAttribute(attributes, "gen_ai.usage.output_tokens", entry.output());
        addIntAttribute(attributes, "gen_ai.usage.cache_read.input_tokens", entry.cacheRead());
        addIntAttribute(attributes, "gen_ai.usage.cache_creation.input_tokens", entry.cacheWrite());
        if (detail != null) {
            addAttribute(attributes, "gen_ai.response.id", detail.requestId());
            addAttribute(attributes, "kompile.source", detail.source());
            addAttribute(attributes, "kompile.agent.id", detail.agentId());
            if (detail.durationMs() != null) addIntAttribute(attributes, "kompile.duration_ms", detail.durationMs());
        }
        Double usd = entry.costUsd();
        if (usd != null) {
            ObjectNode attribute = attributes.addObject();
            attribute.put("key", "kompile.cost.usd");
            attribute.putObject("value").put("doubleValue", usd);
        }
        return record;
    }

    private void drainLoop() {
        List<TokenUsageJournal.Entry> batch = new ArrayList<>(BATCH);
        while (!closed) {
            try {
                batch.add(queue.take());
                queue.drainTo(batch, BATCH - 1);
                send(batch);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            batch.clear();
        }
    }

    private void send(List<TokenUsageJournal.Entry> batch) throws InterruptedException {
        try {
            String body = MAPPER.writeValueAsString(logsPayload(batch));
            HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .timeout(TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() / 100 == 2) {
                exported.addAndGet(batch.size());
            } else {
                failed.addAndGet(batch.size());
            }
        } catch (IOException | RuntimeException unreachable) {
            failed.addAndGet(batch.size());
        }
    }

    private static boolean isReceived(TokenUsageJournal.Entry entry) {
        TokenUsageJournal.Detail detail = entry.detail();
        String source = detail == null ? null : detail.source();
        return source != null && source.startsWith("otel:");
    }

    private static void addAttribute(ArrayNode attributes, String key, String value) {
        if (value == null) return;
        ObjectNode attribute = attributes.addObject();
        attribute.put("key", key);
        attribute.putObject("value").put("stringValue", value);
    }

    /** OTLP JSON carries int64 as a decimal string. */
    private static void addIntAttribute(ArrayNode attributes, String key, long value) {
        ObjectNode attribute = attributes.addObject();
        attribute.put("key", key);
        attribute.putObject("value").put("intValue", Long.toString(value));
    }

    private static long epochNanos(Instant at) {
        return at.getEpochSecond() * 1_000_000_000L + at.getNano();
    }

    private static long stamp(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.getLastModifiedTime(file).toMillis() : -1;
        } catch (IOException unreadable) {
            return -1;
        }
    }
}
