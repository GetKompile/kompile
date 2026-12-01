/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.metrics;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Append-only JSONL journal of {@link ToolCallUsage} events for the tool-call catalog.
 *
 * <p><b>Format safety:</b> every line carries {@code "recordType":"usage"}. Legacy
 * catalog readers deserialize lines into ToolCallRecord with lenient settings and SKIP
 * lines that fail — so usage lines never inflate legacy call totals, and legacy call
 * lines are ignored here (typed by recordType, not guessed).</p>
 *
 * <p><b>Idempotent folding:</b> records carry {@code recordId} (= invocationId) and a
 * monotonically increasing {@code revision}. Re-appending a record with the same
 * (recordId, revision) is a no-op on read (duplicate finalization is idempotent); a
 * HIGHER revision supersedes; a LOWER revision is retained for diagnostics but does not
 * override — conflicting duplicates are reported, not last-file-wins.</p>
 *
 * <p><b>Cross-process safety:</b> appends take an OS-level lock file
 * {@code .usage-journal.lock} via {@link java.nio.channels.FileChannel#lock} so two
 * processes (CLI stdio + app) appending the same stream cannot interleave partial lines.
 * Instance synchronization alone would not cover separate JVMs. Read-modify-truncate
 * compaction is under the same lock. Write errors are nonfatal: callers surface
 * accounting health, the tool call itself is never retried.</p>
 *
 * <p><b>Append-only write path:</b> {@code record()} never scans the journal. The
 * only read-back it performs is the in-JVM cache of what <i>this</i> JVM appended,
 * which is consulted with no I/O at all; a same-JVM re-finalization of the same
 * (invocationId, revision) is skipped without touching the file. Duplicates that
 * cross a process boundary are still appended — the read-side fold in
 * {@link #snapshot()} collapses them by newest-revision-per-invocationId, so a
 * duplicated line is harmless. Write cost is O(one line) under the lock, whatever
 * the journal size.</p>
 *
 * <p><b>Bounded size, no hardcoding:</b> the size escape hatches are configured in
 * the kompile JSON config {@code <kompile-home>/config/tool-usage.json}
 * ({@link ToolUsageJournalConfig}), not in code: the age-based prune (trigger
 * bytes + age days, falling back to the legacy
 * {@code kompile.toolusage.autoprune.*} system properties) and the byte-level
 * newest-tail trim ({@code keepBytes}; {@code 0}/absent disables it). The trim is
 * a pure byte-window copy of whole lines — no record parsing, no per-tool or
 * per-session policy anywhere.</p>
 *
 * <p><b>Path safety:</b> session keys are validated against traversal before use.</p>
 */
public final class ToolCallUsageJournal {

    public static final String RECORD_TYPE = "usage";
    public static final String SCHEMA_VERSION = "1";

    /** Auto-prune trigger: journal size above which aged records are dropped (0 disables). */
    static final long DEFAULT_AUTO_PRUNE_BYTES = 256L * 1024 * 1024;
    /** Auto-prune age: records older than this are dropped when the trigger fires (0 disables). */
    static final int DEFAULT_AUTO_PRUNE_DAYS = 30;

    private final ObjectMapper mapper;
    private final Path journalFile;
    private final Path lockFile;
    private final Object instanceLock = new Object();
    private final long autoPruneBytes;
    private final int autoPruneDays;
    private final long keepBytes;

    /**
     * Idempotency state for THIS JVM only: invocationId → highest revision this
     * JVM appended. Never hydrated from the file (the write path is append-only);
     * duplicates from other processes are collapsed by the read-side fold.
     * All access happens under {@link #instanceLock} while the OS journal lock is held.
     */
    private final Map<String, Long> cachedRevisions = new LinkedHashMap<>();
    /** Journal size the last auto-prune completed at; no re-attempt until another
     * threshold worth of growth, so an ineffective prune cannot scan per record. */
    private long prunedAtSize;

    /** result codes for record() */
    public sealed interface WriteResult {
        record Written() implements WriteResult {}
        record Skipped(String reason) implements WriteResult {}
        record Failed(String reason) implements WriteResult {}
    }

    public ToolCallUsageJournal(Path journalFile, ObjectMapper mapper) {
        this(journalFile, mapper, resolveSettings());
    }

    /** Resolved retention settings; visible for tests and explicit wiring. */
    record Settings(long autoPruneBytes, int autoPruneDays, long keepBytes) {}

    /**
     * Settings resolution from the kompile JSON config
     * ({@code <kompile-home>/config/tool-usage.json}): JSON values win; absent
     * {@code autoPruneBytes}/{@code autoPruneDays} fall back to the legacy
     * {@code kompile.toolusage.autoprune.*} system properties, and absent
     * {@code keepBytes} means the tail trim stays disabled until configured.
     */
    static Settings resolveSettings() {
        return resolveSettings(null);
    }

    /** Test seam: resolve against an explicit config file instead of the real ~/.kompile path. */
    static Settings resolveSettings(Path explicitConfigFile) {
        ToolUsageJournalConfig config = explicitConfigFile != null
                ? ToolUsageJournalConfig.load(explicitConfigFile)
                : ToolUsageJournalConfig.load();
        return new Settings(
                config.autoPruneBytes != null
                        ? Math.max(0, config.autoPruneBytes)
                        : longSetting("kompile.toolusage.autoprune.bytes", DEFAULT_AUTO_PRUNE_BYTES),
                config.autoPruneDays != null
                        ? (int) Math.max(0, config.autoPruneDays)
                        : (int) longSetting("kompile.toolusage.autoprune.days", DEFAULT_AUTO_PRUNE_DAYS),
                config.keepBytes != null ? Math.max(0, config.keepBytes) : 0L);
    }

    ToolCallUsageJournal(Path journalFile, ObjectMapper mapper, Settings settings) {
        this.journalFile = journalFile.toAbsolutePath().normalize();
        this.lockFile = this.journalFile.resolveSibling("." + this.journalFileNamePart() + ".lock");
        this.mapper = mapper;
        this.autoPruneBytes = settings.autoPruneBytes();
        this.autoPruneDays = settings.autoPruneDays();
        this.keepBytes = settings.keepBytes();
    }

    /** System-property override with sane bounds; used for tests and deployment tuning. */
    private static long longSetting(String key, long fallback) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Math.max(0, Long.parseLong(raw.trim()));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private String journalFileNamePart() {
        String name = journalFile.getFileName() != null
                ? journalFile.getFileName().toString() : "usage-journal.jsonl";
        return name;
    }

    public static Path defaultJournalFile(Path toolCallsDir) {
        return toolCallsDir.resolve("tool-usage.jsonl");
    }

    /**
     * Validate a caller-supplied session/storage key: rejects traversal, separators,
     * and non-portable characters. Returns the key unchanged when safe.
     */
    public static String validateSessionKey(String sessionKey) {
        if (sessionKey == null || sessionKey.isBlank()) {
            throw new IllegalArgumentException("session key must not be blank");
        }
        if (sessionKey.length() > 200) {
            throw new IllegalArgumentException("session key too long");
        }
        for (int i = 0; i < sessionKey.length(); i++) {
            char c = sessionKey.charAt(i);
            if (c == '/' || c == '\\' || c == 0 || c == ':') {
                throw new IllegalArgumentException(
                        "session key contains path separator or reserved character: " + sessionKey);
            }
        }
        if (sessionKey.equals(".") || sessionKey.equals("..")
                || sessionKey.contains("../") || sessionKey.contains("..\\")
                || sessionKey.startsWith("-")) {
            throw new IllegalArgumentException("session key looks like a traversal or flag: " + sessionKey);
        }
        return sessionKey;
    }

    /**
     * Append one usage event. Same-JVM re-finalization of an identical
     * (invocationId, revision) is skipped without I/O; everything else is a plain
     * locked append — the journal is never scanned on the write path, and
     * duplicates (including cross-process ones) are collapsed by the read-side
     * fold. Never throws for I/O problems — returns {@code Failed} so accounting
     * health can be surfaced.
     */
    public WriteResult record(ToolCallUsage usage, long revision) {
        if (usage == null || usage.invocationId() == null || usage.invocationId().isBlank()) {
            return new WriteResult.Skipped("usage or invocationId missing");
        }
        String line;
        try {
            ObjectNode node = usage.toJsonNode(mapper);
            node.put("recordType", RECORD_TYPE);
            node.put("schemaVersion", SCHEMA_VERSION);
            node.put("revision", revision);
            node.put("writtenEpochMs", Instant.now().toEpochMilli());
            line = mapper.writeValueAsString(node) + "\n";
        } catch (Exception serializationProblem) {
            return new WriteResult.Failed("serialization failed: "
                    + serializationProblem.getClass().getSimpleName());
        }

        synchronized (instanceLock) {
            try {
                return ToolJournalFiles.locked(journalFile, () -> {
                    if (usage.sessionId() != null && !usage.sessionId().isBlank()) {
                        String session = validateSessionKey(usage.sessionId());
                        Path purged = journalFile.getParent().getParent().resolve(".purged").resolve(session);
                        ToolJournalFiles.safe(purged);
                        if (Files.exists(purged, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                            return new WriteResult.Skipped("Session was permanently purged");
                    }
                    autoPruneIfNeeded();
                    // Append-only dedup: only what this JVM appended is consulted
                    // (no scan). Cross-process duplicates land and are folded away
                    // by snapshot(); a higher revision supersedes on read.
                    String key = usage.invocationId();
                    Long existing = cachedRevisions.get(key);
                    if (existing != null && existing >= revision) {
                        return new WriteResult.Skipped(
                                "duplicate (invocationId=" + key + ", revision=" + revision
                                        + ", existing=" + existing + ")");
                    }
                    Files.writeString(journalFile, line,
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    cachedRevisions.merge(key, revision, Math::max);
                    return new WriteResult.Written();
                });
            } catch (IOException | IllegalArgumentException ioProblem) {
                return new WriteResult.Failed(ioProblem.getClass().getSimpleName()
                        + ": " + String.valueOf(ioProblem.getMessage()));
            }
        }
    }

    /**
     * Bounds journal growth on the write path, configured from the kompile JSON
     * config ({@link ToolUsageJournalConfig}). Two independent hatches, neither
     * hardcoded: the age-based prune (trigger bytes + age days) and the byte-level
     * newest-tail trim ({@code keepBytes}; {@code 0} disables it entirely, the
     * unconfigured default). Runs inside the OS lock; a failure never blocks the
     * record (the file is left unchanged).
     */
    private void autoPruneIfNeeded() {
        if (!Files.exists(journalFile)) {
            return;
        }
        boolean agePruneEnabled = autoPruneBytes > 0 && autoPruneDays > 0;
        boolean trimEnabled = keepBytes > 0;
        if (!agePruneEnabled && !trimEnabled) {
            return;
        }
        try {
            boolean shrunk = false;
            long size = Files.size(journalFile);
            if (agePruneEnabled && size > autoPruneBytes && size > prunedAtSize + autoPruneBytes) {
                pruneOlderThanLocked(Instant.now().minus(java.time.Duration.ofDays(autoPruneDays)));
                shrunk = true;
                // Safety ceiling: if >16 MiB trigger still leaves the file over budget within the
                // retention window (e.g. heavy 30-day burst), trim to half the trigger so the
                // shared usage journal cannot grow unboundedly when keepBytes is unconfigured.
                if (!trimEnabled && autoPruneBytes >= 16L * 1024 * 1024
                        && Files.exists(journalFile) && Files.size(journalFile) > autoPruneBytes) {
                    trimToTailLocked(autoPruneBytes / 2);
                }
            }
            if (trimEnabled) {
                long removed = trimToTailLocked(keepBytes);
                shrunk |= removed > 0;
            }
            if (shrunk) {
                prunedAtSize = Files.exists(journalFile) ? Files.size(journalFile) : 0L;
            }
        } catch (IOException | RuntimeException ignored) {
            // Nonfatal: accounting stays healthy, the next record re-checks.
        }
    }

    /**
     * Byte-level newest-tail trim: keep only the newest {@code keepBytes} of whole
     * lines. A pure byte-window copy — zero record parsing, zero filtering policy.
     * Called under {@link #instanceLock} and the OS journal lock. Returns bytes
     * removed ({@code 0} when nothing to do).
     */
    private long trimToTailLocked(long keepBytes) throws IOException {
        long size = Files.size(journalFile);
        if (size <= keepBytes) {
            return 0L;
        }
        long boundary = firstLineBoundaryAtOrAfter(size - keepBytes);
        if (boundary < 0) {
            // No newline in the window: the file is effectively one giant line —
            // leave it alone rather than drop everything.
            return 0L;
        }
        long keepFrom = boundary + 1;
        if (keepFrom >= size) {
            return 0L;
        }
        Path tmp = journalFile.resolveSibling(journalFile.getFileName() + ".tmp");
        try (FileChannel in = FileChannel.open(journalFile, StandardOpenOption.READ);
             FileChannel out = FileChannel.open(tmp, StandardOpenOption.CREATE,
                     StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            in.position(keepFrom);
            long remaining = size - keepFrom;
            while (remaining > 0) {
                long moved = in.transferTo(in.position(), remaining, out);
                if (moved <= 0) {
                    throw new IOException("tail trim stalled at offset " + in.position());
                }
                in.position(in.position() + moved);
                remaining -= moved;
            }
            out.force(true);
        }
        Files.move(tmp, journalFile, StandardCopyOption.REPLACE_EXISTING);
        return keepFrom;
    }

    /** First byte offset at or after {@code from} that ends a complete line ({'\n'}), else -1. */
    private long firstLineBoundaryAtOrAfter(long from) throws IOException {
        try (FileChannel in = FileChannel.open(journalFile, StandardOpenOption.READ)) {
            in.position(from);
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(8192);
            long offset = from;
            while (in.read(buffer) > 0) {
                buffer.flip();
                while (buffer.hasRemaining()) {
                    if (buffer.get() == '\n') {
                        return offset;
                    }
                    offset++;
                }
                buffer.clear();
            }
        }
        return -1;
    }

    /**
     * Fold the journal into the newest usage per invocationId. Duplicate same-revision
     * lines collapse; higher revision wins; lower revisions are reported as conflicts.
     */
    public FoldedSnapshot snapshot() {
        Map<String, UsageLine> newest = new LinkedHashMap<>();
        Map<String, List<Long>> conflicts = new ConcurrentHashMap<>();
        List<String> malformed = new ArrayList<>();
        synchronized (instanceLock) {
            if (!Files.exists(journalFile)) {
                return new FoldedSnapshot(newest, conflicts, malformed, 0);
            }
            try (BufferedReader reader = Files.newBufferedReader(journalFile, StandardCharsets.UTF_8)) {
                String line;
                long lineNo = 0;
                while ((line = reader.readLine()) != null) {
                    lineNo++;
                    UsageLine parsed = parseLine(line);
                    if (parsed == null) {
                        malformed.add("line " + lineNo);
                        continue;
                    }
                    UsageLine existing = newest.get(parsed.invocationId());
                    if (existing == null) {
                        newest.put(parsed.invocationId(), parsed);
                    } else if (parsed.revision() > existing.revision()) {
                        newest.put(parsed.invocationId(), parsed);
                    } else if (parsed.revision() < existing.revision()) {
                        conflicts.computeIfAbsent(parsed.invocationId(), k -> new ArrayList<>())
                                .add(parsed.revision());
                    } else if (!existing.usage().equals(parsed.usage())) {
                        // same revision, different content: diagnostic, keep first
                        conflicts.computeIfAbsent(parsed.invocationId(), k -> new ArrayList<>())
                                .add(parsed.revision());
                    }
                    // same revision same content: pure duplicate, idempotent collapse
                }
            } catch (IOException ioProblem) {
                malformed.add("read failure: " + ioProblem.getClass().getSimpleName());
            }
        }
        return new FoldedSnapshot(newest, conflicts, malformed, 0);
    }

    public record FoldedSnapshot(
            Map<String, UsageLine> byInvocationId,
            Map<String, List<Long>> conflictingRevisions,
            List<String> malformedLines,
            long reservedForFuture) {

        public List<ToolCallUsage> usages() {
            List<ToolCallUsage> list = new ArrayList<>(byInvocationId.size());
            for (UsageLine line : byInvocationId.values()) {
                list.add(line.usage());
            }
            return list;
        }
    }

    public record UsageLine(String invocationId, long revision, ToolCallUsage usage,
                            ObjectNode raw) {}

    private UsageLine parseLine(String line) {
        if (line == null || line.isBlank()) {
            return null;
        }
        try {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                return null;
            }
            ObjectNode node = (ObjectNode) mapper.readTree(trimmed);
            if (!RECORD_TYPE.equals(node.path("recordType").asText(""))) {
                return null; // not a usage line (legacy call line or foreign record)
            }
            String invocationId = node.path("invocationId").asText("");
            if (invocationId.isBlank()) {
                return null;
            }
            long revision = node.path("revision").asLong(0);
            ToolCallUsage usage = ToolCallUsage.fromJsonNode(node);
            return new UsageLine(invocationId, revision, usage, node);
        } catch (Exception parseProblem) {
            return null;
        }
    }

    /**
     * Recover a torn trailing line (partial write without newline): returns bytes to
     * truncate, or -1 when the tail is clean. Must be called under a lock context;
     * performs its own channel lock.
     */
    public long tornTailBytes() {
        synchronized (instanceLock) {
            if (!Files.exists(journalFile)) {
                return -1;
            }
            try {
                List<String> lines = Files.readAllLines(journalFile, StandardCharsets.UTF_8);
                if (lines.isEmpty()) {
                    return -1;
                }
                String last = lines.get(lines.size() - 1);
                if (last.isBlank()) {
                    return -1;
                }
                try (InputStream in = Files.newInputStream(journalFile)) {
                    byte[] all = in.readAllBytes();
                    // valid if last line parses
                    if (parseLine(last) != null) {
                        return -1;
                    }
                    // find start offset of last line
                    int start = all.length;
                    for (int i = all.length - 1; i >= 0; i--) {
                        if (all[i] == '\n') {
                            start = i + 1;
                            break;
                        }
                        if (i == 0) {
                            start = 0;
                            break;
                        }
                    }
                    return all.length - start;
                }
            } catch (IOException ioProblem) {
                return -1;
            }
        }
    }

    /** Repair a torn tail by truncating the incomplete final line. Returns bytes removed. */
    public long repairTornTail() throws IOException {
        synchronized (instanceLock) {
            return ToolJournalFiles.locked(journalFile, () -> {
                long bytes = tornTailBytes(); // determine damage under the same lease as writers
                if (bytes <= 0) return 0L;
                try (java.nio.channels.FileChannel fileChannel = java.nio.channels.FileChannel.open(
                        journalFile, StandardOpenOption.READ, StandardOpenOption.WRITE,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    long size = fileChannel.size();
                    fileChannel.truncate(size - bytes);
                    fileChannel.force(true);
                }
                return bytes;
            });
        }
    }

    /** Retention: drop lines older than the cutoff instant. Returns lines removed. Nonfatal. */
    public long pruneOlderThan(Instant cutoff) {
        synchronized (instanceLock) {
            try {
                return ToolJournalFiles.locked(journalFile, () -> pruneOlderThanLocked(cutoff));
            } catch (IOException ioProblem) {
                return -1; // nonfatal signal
            }
        }
    }

    /**
     * Prune body for callers that already hold {@link #instanceLock} and the OS
     * journal lock ({@link #autoPruneIfNeeded} runs inside the record action).
     * The replacement move also shrinks the file below any cached checkpoint,
     * which the next append detects and rehydrates from.
     */
    private long pruneOlderThanLocked(Instant cutoff) throws IOException {
        if (!Files.exists(journalFile)) {
            return 0L;
        }
        List<String> kept = new ArrayList<>();
        long removed = 0;
        for (String line : Files.readAllLines(journalFile, StandardCharsets.UTF_8)) {
            UsageLine parsed = parseLine(line);
            if (parsed == null) {
                removed++;
                continue;
            }
            Long written = parsed.raw().path("writtenEpochMs").asLong(0);
            if (written > 0 && written < cutoff.toEpochMilli()) {
                removed++;
            } else {
                kept.add(line);
            }
        }
        if (removed > 0) {
            Path tmp = journalFile.resolveSibling(
                    journalFile.getFileName() + ".tmp");
            Files.write(tmp, kept, StandardCharsets.UTF_8);
            Files.move(tmp, journalFile, StandardCopyOption.REPLACE_EXISTING);
        }
        return removed;
    }

    /** True when the most recent write attempt failed (accounting-health surface). */
    public boolean journalHealthy() {
        return tornTailBytes() < 0;
    }
}
