package ai.kompile.cli.common.metrics;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Explicit maintenance: remove global records only after their session payload was purged. */
public final class ToolJournalCompactor {
    private static final int MAX_RECORD_BYTES = 8 * 1024 * 1024;
    private static final long DEFAULT_COMBINED_MAX_BYTES = 256L * 1024 * 1024;
    private static final long DEFAULT_COMBINED_KEEP_BYTES = 128L * 1024 * 1024;
    private final Path root;
    public ToolJournalCompactor(Path conversations) { root = conversations.toAbsolutePath().normalize(); }

    public record FileResult(String file, long originalBytes, long retainedBytes, long removedRecords) {
        public long reclaimableBytes() { return originalBytes - retainedBytes; }
    }
    public record Result(boolean dryRun, List<FileResult> files) {
        public long reclaimableBytes() { return files.stream().mapToLong(FileResult::reclaimableBytes).sum(); }
        public long removedRecords() { return files.stream().mapToLong(FileResult::removedRecords).sum(); }
    }

    public Result compact(boolean dryRun) throws IOException {
        ToolJournalFiles.safe(root);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return new Result(dryRun, List.of());
        // A dry run reads only .purged receipts and streams append-only journals without
        // creating lock files or blocking active chat sessions on .retention.lock.
        if (dryRun) return run(true);
        // Serialize against other maintenance operations via .maintenance.lock and take a
        // shared .retention.lock (compatible with active chat writers, mutually exclusive
        // with legacy exclusive retention leases).
        return ToolJournalFiles.exclusiveMaintenance(root, "Retention/restore is running",
                () -> ToolJournalFiles.sharedRetention(root, false, () -> run(false)));
    }

    private Result run(boolean dryRun) throws IOException {
        Set<String> purged = purgedSessions();
        List<FileResult> results = new ArrayList<>();
        for (String name : List.of("all-tool-calls.jsonl", "tool-usage.jsonl")) {
            Path file = root.resolve("tool-calls").resolve(name); ToolJournalFiles.safe(file);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
            FileResult purgedResult = null;
            if (!purged.isEmpty()) {
                purgedResult = dryRun ? rewrite(file, purged, true)
                        : ToolJournalFiles.locked(file, () -> rewrite(file, purged, false));
            }
            // Cap oversized combined catalog even before sessions are purged; per-session <id>.jsonl stays complete.
            if ("all-tool-calls.jsonl".equals(name)) {
                long maxBytes = longProperty("kompile.toolcalls.combined.maxBytes", DEFAULT_COMBINED_MAX_BYTES);
                long keepBytes = longProperty("kompile.toolcalls.combined.keepBytes", DEFAULT_COMBINED_KEEP_BYTES);
                long currentBytes = purgedResult != null ? purgedResult.retainedBytes() : Files.size(file);
                if (maxBytes > 0 && keepBytes > 0 && keepBytes < maxBytes && currentBytes > maxBytes) {
                    long trimmed = dryRun ? Math.max(0L, currentBytes - keepBytes)
                            : ToolJournalFiles.locked(file, () -> trimToNewestWholeLines(file, keepBytes));
                    long original = purgedResult != null ? purgedResult.originalBytes() : currentBytes;
                    long retained = Math.max(0L, currentBytes - trimmed);
                    long removed = purgedResult != null ? purgedResult.removedRecords() : 0L;
                    purgedResult = new FileResult(name, original, retained, removed);
                }
            }
            if (purgedResult != null) results.add(purgedResult);
        }
        return new Result(dryRun, List.copyOf(results));
    }

    /**
     * Byte-level newest-tail trim keeping whole JSONL lines within {@code keepBytes}.
     * Safe for append-only combined catalogs where per-session {@code <id>.jsonl} holds full history.
     */
    public static long trimToNewestWholeLines(Path file, long keepBytes) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return 0L;
        long size = Files.size(file);
        if (size <= keepBytes || keepBytes <= 0) return 0L;
        long from = size - keepBytes;
        long boundary = -1L;
        try (FileChannel in = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            in.position(from);
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(8192);
            long offset = from;
            outer:
            while (in.read(buffer) > 0) {
                buffer.flip();
                while (buffer.hasRemaining()) {
                    if (buffer.get() == '\n') {
                        boundary = offset;
                        break outer;
                    }
                    offset++;
                }
                buffer.clear();
            }
        }
        if (boundary < 0) return 0L;
        long keepFrom = boundary + 1;
        if (keepFrom >= size) return 0L;
        Path tmp = Files.createTempFile(file.getParent(), ".trim-", ".tmp");
        try {
            try (FileChannel in = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                 FileChannel out = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                in.position(keepFrom);
                long remaining = size - keepFrom;
                while (remaining > 0) {
                    long moved = in.transferTo(in.position(), remaining, out);
                    if (moved <= 0) throw new IOException("journal tail trim stalled at " + in.position());
                    in.position(in.position() + moved);
                    remaining -= moved;
                }
                out.force(true);
            }
            try { Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            return keepFrom;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static long longProperty(String key, long fallback) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) return fallback;
        try { return Math.max(0L, Long.parseLong(raw.trim())); }
        catch (NumberFormatException ignored) { return fallback; }
    }

    private Set<String> purgedSessions() throws IOException {
        Set<String> ids = new HashSet<>();
        Path markers = root.resolve(".purged"); ToolJournalFiles.safe(markers);
        if (!Files.isDirectory(markers, LinkOption.NOFOLLOW_LINKS)) return ids;
        try (var paths = Files.list(markers)) {
            for (Path marker : paths.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).toList()) {
                String id = marker.getFileName().toString();
                if (!id.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]*") || id.contains("..")) continue;
                // Reappearing session data or a pin is never erased from a shared journal.
                boolean present = false;
                for (String suffix : List.of("", ".txt", ".context.json", ".context.jsonl", ".context", ".pinned")) {
                    Path path = root.resolve(id + suffix); ToolJournalFiles.safe(path);
                    if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) { present = true; break; }
                }
                Path perSession = root.resolve("tool-calls").resolve(id + ".jsonl"); ToolJournalFiles.safe(perSession);
                Path details = root.resolve("tool-calls/details").resolve(id); ToolJournalFiles.safe(details);
                if (!present && !Files.exists(perSession, LinkOption.NOFOLLOW_LINKS)
                        && !Files.exists(details, LinkOption.NOFOLLOW_LINKS)) ids.add(id);
            }
        }
        return ids;
    }

    private FileResult rewrite(Path file, Set<String> purged, boolean dryRun) throws IOException {
        Path temporary = dryRun ? null : Files.createTempFile(file.getParent(), ".compact-", ".tmp");
        long original = Files.size(file), retained = 0, removed = 0, consumed = 0;
        try {
            try (var input = new BufferedInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS));
                 OutputStream output = dryRun ? OutputStream.nullOutputStream()
                         : new BufferedOutputStream(Files.newOutputStream(temporary, StandardOpenOption.WRITE))) {
                ByteArrayOutputStream record = new ByteArrayOutputStream();
                int next;
                while (consumed < original && (next = input.read()) != -1) {
                    consumed++;
                    record.write(next);
                    if (record.size() > MAX_RECORD_BYTES) throw new IOException("Journal record exceeds 8 MiB; no compaction committed");
                    if (next != '\n') continue;
                    byte[] bytes = record.toByteArray();
                    if (belongsToPurged(bytes, purged)) removed++;
                    else { output.write(bytes); retained += bytes.length; }
                    record.reset();
                }
                // Never discard/repair an unterminated record during compaction.
                byte[] tail = record.toByteArray(); output.write(tail); retained += tail.length;
                if (consumed != original || Files.size(file) != original)
                    throw new IOException("Journal changed during compaction; no replacement committed");
            }
            if (!dryRun && removed > 0) {
                try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
                // Atomic replacement is required; no truncate/in-place rewrite fallback.
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                try (FileChannel parent = FileChannel.open(file.getParent(), StandardOpenOption.READ)) {
                    parent.force(true);
                } catch (java.nio.file.AccessDeniedException | UnsupportedOperationException unsupported) {
                    if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) {
                        throw unsupported;
                    }
                }
            }
            return new FileResult(file.getFileName().toString(), original, retained, removed);
        } finally { if (temporary != null) Files.deleteIfExists(temporary); }
    }

    private boolean belongsToPurged(byte[] bytes, Set<String> purged) {
        try {
            JsonNode record = JsonUtils.standardMapper().readerFor(JsonNode.class)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(bytes);
            // Keep malformed/unknown/anonymous records byte-for-byte, and every revision of live calls.
            return record != null && record.isObject() && record.path("sessionId").isTextual()
                    && purged.contains(record.path("sessionId").asText());
        } catch (IOException malformed) { return false; }
    }
}
