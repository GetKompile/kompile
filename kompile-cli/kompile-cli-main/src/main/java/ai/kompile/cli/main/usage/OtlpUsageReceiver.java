/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.config.ClaudeProcessEnvironment;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Local OTLP/HTTP JSON receiver for outside agent harnesses. Claude Code (once
 * {@code claude-code telemetry enable} points it here) posts one {@code claude_code.api_request}
 * log record per model request; each mapped request becomes a {@link TokenUsageJournal} entry in
 * its session's journal, priced like any other.
 *
 * <p>Serves {@code POST /v1/logs} and {@code /v1/traces} on the configured loopback address. Only
 * OTLP JSON is accepted; protobuf gets a 415 that names the setting to change. Records from
 * Kompile-launched sessions ({@code kompile.managed=true} resource attribute) are skipped, since
 * Kompile journals those itself. So are headless sessions (the transcript's {@code entrypoint} is
 * {@code sdk-cli}, as for every worker Kompile launches) unless {@code receiver.includeHeadless}
 * is set: a worker launched by a Kompile process built before the managed marker carries no
 * marker, and its requests are already in Kompile's own journal (the same rule as
 * {@code kompile usage import}). Duplicate request ids within a session are dropped; the journal
 * is scanned once, on first sight of a session. Each batch refreshes
 * {@code ~/.kompile/usage/receiver-status.json}.</p>
 */
public final class OtlpUsageReceiver {

    public static final String LOGS_PATH = "/v1/logs";
    public static final String TRACES_PATH = "/v1/traces";
    public static final String STATUS_FILE = "receiver-status.json";
    static final String MANAGED_ATTRIBUTE = "kompile.managed";
    static final String PROTOBUF_HINT = "Kompile's usage receiver accepts OTLP/HTTP JSON only. "
            + "Set OTEL_EXPORTER_OTLP_LOGS_PROTOCOL=http/json (see `kompile usage telemetry enable`).";
    static final long MAX_BODY_BYTES = 16L * 1024 * 1024;
    static final int SEEN_PER_SESSION = 50_000;
    static final long RETRY_SECONDS = 30;
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern SAFE_SESSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,159}");
    private static final Object SHARED_LOCK = new Object();
    private static boolean sharedStarted;
    private static OtlpUsageReceiver shared;

    /** Lifetime totals since this receiver started. */
    public record Counts(long batches, long received, long appended, long duplicates, long managedSkipped,
                         long unmapped, long errors) { }

    private final String host;
    private final int requestedPort;
    private final Path conversationsDir;
    private final Path claudeProjectsDir;
    private final Path statusFile;
    private final OtlpUsageMappings mappings;
    private final Instant startedAt = Instant.now();
    /** A Claude Code session's transcript facts: where it ran and how it was launched. */
    private record SessionFacts(String cwd, String entrypoint) {
        boolean headless() { return ClaudeProcessEnvironment.isHeadlessEntrypoint(entrypoint); }
    }
    static final String HEADLESS_ENTRYPOINT = "sdk-cli";
    private final Map<String, SessionFacts> factsBySession = new HashMap<>();
    private volatile boolean includeHeadless;
    private final Map<String, Set<String>> seenBySession = new HashMap<>();
    private HttpServer server;
    private ExecutorService executor;
    private long batches;
    private long received;
    private long appended;
    private long duplicates;
    private long managedSkipped;
    private long unmapped;
    private long errors;
    private Instant lastEventAt;

    /**
     * @param conversationsDir   where session token journals live ({@code <session>.token-usage.jsonl})
     * @param claudeProjectsDir  Claude Code's {@code ~/.claude/projects}, for session working directories
     * @param statusFile         where the status snapshot is written after each batch
     */
    public OtlpUsageReceiver(String host, int port, Path conversationsDir, Path claudeProjectsDir, Path statusFile,
                             OtlpUsageMappings mappings) {
        this.host = host;
        this.requestedPort = port;
        this.conversationsDir = conversationsDir;
        this.claudeProjectsDir = claudeProjectsDir;
        this.statusFile = statusFile;
        this.mappings = mappings;
    }

    /** A receiver over the current user's Kompile home and Claude Code projects. */
    public static OtlpUsageReceiver forHome(String host, int port) {
        Path home = KompileHome.homeDirectory().toPath();
        return new OtlpUsageReceiver(host, port, home.resolve("conversations"),
                Path.of(System.getProperty("user.home"), ".claude", "projects"),
                defaultStatusFile(), OtlpUsageMappings.loadDefault());
    }

    public static Path defaultStatusFile() {
        return KompileHome.homeDirectory().toPath().resolve("usage").resolve(STATUS_FILE);
    }

    /**
     * Starts this process's receiver once. MCP stdio servers and interactive chats call it at
     * startup. Never throws and never writes to stdout. When the port is held by another process,
     * binding is retried every {@value #RETRY_SECONDS} seconds on a daemon thread, so a surviving
     * process takes over when the holder exits.
     */
    public static void startShared() {
        synchronized (SHARED_LOCK) {
            if (sharedStarted) return;
            sharedStarted = true;
        }
        try {
            UsageTelemetryConfig config = UsageTelemetryConfig.load();
            if (!config.receiverEnabled()) return;
            Thread binder = new Thread(() -> bindWithRetry(config), "usage-otlp-receiver-bind");
            binder.setDaemon(true);
            binder.start();
        } catch (RuntimeException ignored) {
            // Telemetry receipt is optional; the chat or MCP server carries on without it.
        }
    }

    private static void bindWithRetry(UsageTelemetryConfig config) {
        while (true) {
            try {
                OtlpUsageReceiver receiver = forHome(config.receiverHost(), config.receiverPort())
                        .includeHeadless(config.receiverIncludeHeadless());
                receiver.start();
                synchronized (SHARED_LOCK) {
                    shared = receiver;
                }
                return;
            } catch (Exception busyOrBroken) {
                try {
                    Thread.sleep(Duration.ofSeconds(RETRY_SECONDS).toMillis());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    public synchronized void start() throws IOException {
        if (server != null) return;
        HttpServer created = HttpServer.create(
                new InetSocketAddress(InetAddress.getByName(host), requestedPort), 0);
        ExecutorService pool = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "usage-otlp-receiver");
            thread.setDaemon(true);
            return thread;
        });
        created.setExecutor(pool);
        created.createContext(LOGS_PATH, exchange -> handle(exchange, false));
        created.createContext(TRACES_PATH, exchange -> handle(exchange, true));
        created.start();
        server = created;
        executor = pool;
        writeStatus();
    }

    public synchronized void stop() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    public synchronized int port() {
        return server == null ? -1 : server.getAddress().getPort();
    }

    public synchronized boolean isRunning() {
        return server != null;
    }

    public synchronized Counts counts() {
        return new Counts(batches, received, appended, duplicates, managedSkipped, unmapped, errors);
    }

    /** Maps and journals one OTLP JSON export ({@code resourceLogs} or {@code resourceSpans}). */
    public synchronized void ingest(boolean traces, JsonNode export) {
        batches++;
        for (JsonNode group : export.path(traces ? "resourceSpans" : "resourceLogs")) {
            Map<String, String> resource = OtlpAttributes.flatten(group.path("resource").path("attributes"));
            boolean managed = "true".equalsIgnoreCase(resource.get(MANAGED_ATTRIBUTE));
            for (JsonNode scope : group.path(traces ? "scopeSpans" : "scopeLogs")) {
                for (JsonNode record : scope.path(traces ? "spans" : "logRecords")) {
                    received++;
                    if (managed) {
                        managedSkipped++;
                    } else {
                        ingestRecord(record, resource, traces);
                    }
                }
            }
        }
        writeStatus();
    }

    private void ingestRecord(JsonNode record, Map<String, String> resource, boolean traces) {
        Map<String, String> attributes = new HashMap<>(resource);
        attributes.putAll(OtlpAttributes.flatten(record.path("attributes")));
        JsonNode body = record.path("body");
        String bodyText = !traces && body.isObject() && body.get("stringValue") != null
                ? body.get("stringValue").asText() : null;
        OtlpUsageMappings.Mapping mapping = mappings.match(bodyText, attributes);
        if (mapping != null && mapping.claudeSessionProject() && !includeHeadless) {
            SessionFacts facts = factsFor(attributes.get("session.id"));
            if (facts != null && facts.headless()) {
                // A headless run is a Kompile worker unless configured otherwise: Kompile journaled it.
                managedSkipped++;
                return;
            }
        }
        TokenUsageJournal.Entry entry = mapping == null ? null : toEntry(mapping, attributes, timestamp(record, traces));
        if (entry == null) {
            unmapped++;
            return;
        }
        String requestId = entry.detail().requestId();
        Set<String> seen = seenFor(entry.sessionId());
        if (requestId != null && seen.contains(requestId)) {
            duplicates++;
            return;
        }
        try {
            TokenUsageJournal.append(TokenUsageJournal.pathFor(conversationsDir, entry.sessionId()), entry);
        } catch (IOException unwritable) {
            errors++;
            return;
        }
        if (requestId != null) seen.add(requestId);
        appended++;
        lastEventAt = Instant.now();
    }

    private TokenUsageJournal.Entry toEntry(OtlpUsageMappings.Mapping mapping, Map<String, String> attributes,
                                            Instant at) {
        String sessionId = OtlpUsageMappings.resolve(mapping.field("sessionId"), attributes);
        String source = OtlpUsageMappings.resolve(mapping.field("source"), attributes);
        if (sessionId == null || source == null || !SAFE_SESSION.matcher(sessionId).matches()) return null;
        long cacheRead = OtlpAttributes.toLong(OtlpUsageMappings.resolve(mapping.field("cacheRead"), attributes));
        long cacheWrite = OtlpAttributes.toLong(OtlpUsageMappings.resolve(mapping.field("cacheWrite"), attributes));
        long input = OtlpAttributes.toLong(OtlpUsageMappings.resolve(mapping.field("input"), attributes));
        if (mapping.inputIncludesCache()) input = Math.max(0, input - cacheRead - cacheWrite);
        long output = OtlpAttributes.toLong(OtlpUsageMappings.resolve(mapping.field("output"), attributes));
        if (input + output + cacheRead + cacheWrite == 0) return null;
        String durationText = OtlpUsageMappings.resolve(mapping.field("durationMs"), attributes);
        Long durationMs = durationText == null ? null : OtlpAttributes.toLong(durationText);
        Double vendorCost = OtlpAttributes.toDouble(OtlpUsageMappings.resolve(mapping.field("vendorCostUsd"), attributes));
        String project = mapping.claudeSessionProject() ? projectFor(attributes.get("session.id")) : null;
        // Cache writes arrive without their lifetime; the journal prices them at the source's default.
        TokenUsageJournal.Detail detail = new TokenUsageJournal.Detail(0, 0, source,
                OtlpUsageMappings.resolve(mapping.field("requestId"), attributes),
                OtlpUsageMappings.resolve(mapping.field("agentId"), attributes),
                OtlpUsageMappings.resolve(mapping.field("querySource"), attributes),
                durationMs, vendorCost, null).withAccount(account(mapping, attributes));
        return new TokenUsageJournal.Entry(at, sessionId, project,
                OtlpUsageMappings.resolve(mapping.field("agent"), attributes),
                OtlpUsageMappings.resolve(mapping.field("provider"), attributes),
                OtlpUsageMappings.resolve(mapping.field("model"), attributes),
                input, output, cacheRead, cacheWrite, null, 0, detail);
    }

    /**
     * The account a mapped request is charged to, from the harness's own account attributes
     * ({@code accountVendor} names the key format; Claude Code sends {@code organization.id} and
     * {@code user.account_uuid}). Only the opaque {@link UsageAccounts} key is journaled.
     */
    static String account(OtlpUsageMappings.Mapping mapping, Map<String, String> attributes) {
        String vendor = mapping.field("accountVendor");
        if (!UsageAccounts.CLAUDE.equals(vendor)) return null;
        return UsageAccounts.claude(OtlpUsageMappings.resolve(mapping.field("accountOrganization"), attributes),
                OtlpUsageMappings.resolve(mapping.field("accountUser"), attributes));
    }

    /** The journal's request ids, scanned from disk on first sight of the session. */
    private Set<String> seenFor(String sessionId) {
        Set<String> seen = seenBySession.get(sessionId);
        if (seen == null) {
            seen = Collections.newSetFromMap(new LinkedHashMap<String, Boolean>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > SEEN_PER_SESSION;
                }
            });
            loadRequestIds(TokenUsageJournal.pathFor(conversationsDir, sessionId), seen);
            seenBySession.put(sessionId, seen);
        }
        return seen;
    }

    private static void loadRequestIds(Path journal, Set<String> into) {
        if (!Files.isRegularFile(journal)) return;
        try (BufferedReader reader = Files.newBufferedReader(journal, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    String requestId = textOrNull(MAPPER.readTree(line).get("requestId"));
                    if (requestId != null) into.add(requestId);
                } catch (IOException malformed) {
                    // A torn line is skipped; the rest of the journal still dedups.
                }
            }
        } catch (IOException unreadable) {
            // Unreadable history: new requests are still recorded, and only duplicates of it slip through.
        }
    }

    /** Whether to journal headless ({@code sdk-cli}) Claude Code sessions too; off by default. */
    public OtlpUsageReceiver includeHeadless(boolean include) {
        this.includeHeadless = include;
        return this;
    }

    /** The working directory of a Claude Code session, from its transcript's first {@code cwd} field. */
    private String projectFor(String sessionId) {
        SessionFacts facts = factsFor(sessionId);
        return facts == null ? null : facts.cwd();
    }

    /** The session's transcript facts, cached once its first {@code cwd} line is written; null when not found. */
    private SessionFacts factsFor(String sessionId) {
        if (sessionId == null || !SAFE_SESSION.matcher(sessionId).matches()) return null;
        SessionFacts known = factsBySession.get(sessionId);
        if (known != null) return known;
        SessionFacts facts = null;
        try (DirectoryStream<Path> projects = Files.newDirectoryStream(claudeProjectsDir)) {
            for (Path project : projects) {
                Path transcript = project.resolve(sessionId + ".jsonl");
                if (Files.isRegularFile(transcript)) {
                    facts = firstFacts(transcript);
                    if (facts != null) break;
                }
            }
        } catch (IOException | RuntimeException absent) {
            return null;
        }
        if (facts != null) factsBySession.put(sessionId, facts);
        return facts;
    }

    private static SessionFacts firstFacts(Path transcript) {
        try (BufferedReader reader = Files.newBufferedReader(transcript, StandardCharsets.UTF_8)) {
            String line;
            for (int scanned = 0; scanned < 200 && (line = reader.readLine()) != null; scanned++) {
                if (line.isBlank()) continue;
                try {
                    JsonNode node = MAPPER.readTree(line);
                    String cwd = textOrNull(node.get("cwd"));
                    if (cwd != null) return new SessionFacts(cwd, textOrNull(node.get("entrypoint")));
                } catch (IOException malformed) {
                    // Skip a line that is not JSON.
                }
            }
        } catch (IOException unreadable) {
            return null;
        }
        return null;
    }

    private static Instant timestamp(JsonNode record, boolean traces) {
        long nanos = nanos(record.get(traces ? "startTimeUnixNano" : "timeUnixNano"));
        if (nanos <= 0) nanos = nanos(record.get("observedTimeUnixNano"));
        return nanos > 0 ? Instant.ofEpochSecond(nanos / 1_000_000_000L, nanos % 1_000_000_000L) : Instant.now();
    }

    private static long nanos(JsonNode node) {
        if (node == null || node.isNull()) return 0;
        return node.isNumber() ? node.asLong() : OtlpAttributes.toLong(node.asText());
    }

    private void handle(HttpExchange exchange, boolean traces) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                respond(exchange, 405, error("POST only"));
                return;
            }
            String contentType = header(exchange, "Content-Type");
            if (contentType.contains("protobuf")) {
                respond(exchange, 415, error(PROTOBUF_HINT));
                return;
            }
            byte[] raw = readBody(exchange);
            if (raw == null) {
                respond(exchange, 413, error("export request exceeds " + MAX_BODY_BYTES + " bytes"));
                return;
            }
            JsonNode export = parse(raw);
            if (export == null) {
                respond(exchange, 415, error(PROTOBUF_HINT));
                return;
            }
            ingest(traces, export);
            respond(exchange, 200, MAPPER.createObjectNode());
        } catch (IOException | RuntimeException failure) {
            synchronized (this) {
                errors++;
            }
            try {
                respond(exchange, 500, error("usage receiver failed to record the export"));
            } catch (IOException | RuntimeException alreadyAnswered) {
                // The response was already started; nothing more to tell the sender.
            }
        }
    }

    private static byte[] readBody(HttpExchange exchange) throws IOException {
        InputStream in = exchange.getRequestBody();
        if ("gzip".equalsIgnoreCase(header(exchange, "Content-Encoding"))) {
            in = new GZIPInputStream(in);
        }
        byte[] bytes = in.readNBytes((int) MAX_BODY_BYTES + 1);
        return bytes.length > MAX_BODY_BYTES ? null : bytes;
    }

    private static JsonNode parse(byte[] raw) {
        try {
            JsonNode node = MAPPER.readTree(raw);
            return node != null && node.isObject() ? node : null;
        } catch (IOException notJson) {
            return null;
        }
    }

    private static void respond(HttpExchange exchange, int status, JsonNode body) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static ObjectNode error(String message) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("error", message);
        return node;
    }

    private static String header(HttpExchange exchange, String name) {
        String value = exchange.getRequestHeaders().getFirst(name);
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isNull() || node.isContainerNode()) return null;
        String text = node.asText();
        return text.isBlank() ? null : text;
    }

    /** Writes the status snapshot via a temp file and rename, so readers never see a partial file. */
    private void writeStatus() {
        try {
            ObjectNode status = MAPPER.createObjectNode();
            status.put("pid", ProcessHandle.current().pid());
            status.put("host", host);
            status.put("port", port());
            status.put("startedAt", startedAt.toString());
            if (lastEventAt != null) status.put("lastEventAt", lastEventAt.toString());
            status.put("updatedAt", Instant.now().toString());
            ObjectNode counts = status.putObject("counts");
            counts.put("batches", batches);
            counts.put("received", received);
            counts.put("appended", appended);
            counts.put("duplicates", duplicates);
            counts.put("managedSkipped", managedSkipped);
            counts.put("unmapped", unmapped);
            counts.put("errors", errors);
            Files.createDirectories(statusFile.toAbsolutePath().getParent());
            Path temp = statusFile.resolveSibling(statusFile.getFileName() + ".tmp-" + ProcessHandle.current().pid());
            Files.writeString(temp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(status) + "\n",
                    StandardCharsets.UTF_8);
            try {
                Files.move(temp, statusFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException notAtomic) {
                Files.move(temp, statusFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception ignored) {
            // Status is observability; a failed write must not fail the batch it describes.
        }
    }
}
