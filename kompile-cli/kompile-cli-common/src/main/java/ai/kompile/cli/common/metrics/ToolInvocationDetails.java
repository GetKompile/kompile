package ai.kompile.cli.common.metrics;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Exact invocation-keyed content, separate from the bounded token journal.
 *
 * <p>New invocations are stored in a single gzip-compressed JSON bundle
 * ({@code details/<session>/<invocation>.json.gz}) instead of five separate plain-text files
 * per call, cutting inode count by ~6x and payload bytes by ~85% while deduplicating identical
 * {@code output}/{@code rawOutput} bodies. Legacy uncompressed directories
 * ({@code details/<session>/<invocation>/<field>.txt}) remain transparently readable.
 */
public final class ToolInvocationDetails {
    /** Upper bound for stored detail field strings and page offsets (exceeds Jackson's 20M default). */
    public static final int MAX_DETAIL_STRING_LENGTH = 100_000_000;
    private static final ObjectMapper JSON = createMapper();
    public static final int PAGE_CHARS = 32768;
    private static final Set<String> FIELDS = Set.of("arguments", "output", "rawOutput", "structured");
    private static final String BUNDLE_SUFFIX = ".json.gz";
    private final Path root;

    private static ObjectMapper createMapper() {
        ObjectMapper mapper = JsonUtils.newStandardMapper();
        mapper.getFactory().setStreamReadConstraints(
                StreamReadConstraints.builder()
                        .maxStringLength(MAX_DETAIL_STRING_LENGTH)
                        .build());
        return mapper;
    }

    public ToolInvocationDetails(Path toolCallsDirectory) {
        root = toolCallsDirectory.resolve("details").toAbsolutePath().normalize();
    }

    private Path sessionDirectory(String session) {
        if (!safeId(session)) throw new IllegalArgumentException("Invalid session or invocation ID");
        Path dir = root.resolve(session);
        requireSafeSubtree(dir);
        return dir;
    }

    private Path directory(String session, String invocation) {
        if (!safeId(session) || !safeId(invocation)) throw new IllegalArgumentException("Invalid session or invocation ID");
        Path dir = root.resolve(session).resolve(invocation);
        requireSafeSubtree(dir);
        return dir;
    }

    private Path bundleFile(String session, String invocation) {
        if (!safeId(session) || !safeId(invocation)) throw new IllegalArgumentException("Invalid session or invocation ID");
        Path file = root.resolve(session).resolve(invocation + BUNDLE_SUFFIX);
        requireSafeSubtree(file);
        return file;
    }

    private void requireSafeSubtree(Path target) {
        // Never follow a user-created symlink out of the managed detail tree.
        for (Path p = target; p != null && p.startsWith(root); p = p.getParent()) {
            if (Files.isSymbolicLink(p)) throw new IllegalArgumentException("Symlinked invocation details are not allowed");
        }
    }

    public static boolean safeId(String id) {
        return id != null && id.length() <= 256 && id.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]*")
                && !id.equals(".") && !id.equals("..");
    }

    public void request(ToolInvocationContext context, String arguments) throws IOException {
        Path bundle = bundleFile(context.sessionId(), context.invocationId());
        Files.createDirectories(bundle.getParent());
        ObjectNode doc = loadOrCreateBundle(bundle);
        doc.set("context", context.toJsonNode(JSON));
        doc.put("arguments", arguments == null ? "{}" : arguments);
        writeBundle(bundle, doc);
    }

    public void result(ToolInvocationContext context, String output, String rawOutput, String structured) throws IOException {
        Path bundle = bundleFile(context.sessionId(), context.invocationId());
        Files.createDirectories(bundle.getParent());
        ObjectNode doc = loadOrCreateBundle(bundle);
        if (!doc.has("context")) {
            doc.set("context", context.toJsonNode(JSON));
        }
        applyResultFields(doc, output, rawOutput, structured);
        writeBundle(bundle, doc);
    }

    /**
     * Writes request arguments and final result fields together in one compressed bundle write,
     * avoiding the read-gunzip-re-gzip round-trip of calling {@link #request} followed by
     * {@link #result}.
     */
    public void recordComplete(ToolInvocationContext context, String arguments,
                               String output, String rawOutput, String structured) throws IOException {
        Path bundle = bundleFile(context.sessionId(), context.invocationId());
        Files.createDirectories(bundle.getParent());
        ObjectNode doc = JSON.createObjectNode();
        doc.set("context", context.toJsonNode(JSON));
        doc.put("arguments", arguments == null ? "{}" : arguments);
        applyResultFields(doc, output, rawOutput, structured);
        writeBundle(bundle, doc);
    }

    private static void applyResultFields(ObjectNode doc, String output, String rawOutput, String structured) {
        if (output != null) doc.put("output", output);
        if (rawOutput != null) {
            if (output != null && output.equals(rawOutput)) {
                doc.remove("rawOutput");
                doc.put("rawOutputSameAsOutput", true);
            } else {
                doc.remove("rawOutputSameAsOutput");
                doc.put("rawOutput", rawOutput);
            }
        }
        if (structured != null) doc.put("structured", structured);
    }

    private static ObjectNode loadOrCreateBundle(Path bundle) throws IOException {
        ObjectNode existing = readBundle(bundle);
        return existing != null ? existing : JSON.createObjectNode();
    }

    private static ObjectNode readBundle(Path bundle) throws IOException {
        if (!Files.isRegularFile(bundle, LinkOption.NOFOLLOW_LINKS)) return null;
        try (InputStream raw = Files.newInputStream(bundle, LinkOption.NOFOLLOW_LINKS);
             GZIPInputStream gzip = new GZIPInputStream(new BufferedInputStream(raw, 16_384))) {
            JsonNode parsed = JSON.readTree(gzip);
            return parsed != null && parsed.isObject() ? (ObjectNode) parsed : null;
        }
    }

    private static void writeBundle(Path bundle, ObjectNode doc) throws IOException {
        if (Files.isSymbolicLink(bundle)) throw new IOException("Symlinked detail file");
        Path temporary = Files.createTempFile(bundle.getParent(), ".detail-", ".tmp");
        try {
            try (OutputStream raw = Files.newOutputStream(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                 GZIPOutputStream gzip = new GZIPOutputStream(new BufferedOutputStream(raw, 16_384))) {
                JSON.writeValue(gzip, doc);
            }
            try { Files.move(temporary, bundle, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temporary, bundle, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { Files.deleteIfExists(temporary); }
    }

    private static String extractBundleField(ObjectNode doc, String field) {
        if (doc == null) return null;
        if ("rawOutput".equals(field) && doc.path("rawOutputSameAsOutput").asBoolean(false) && doc.has("output")) {
            return doc.get("output").asText(null);
        }
        JsonNode value = doc.get(field);
        return value != null && !value.isNull() ? value.asText(null) : null;
    }

    public ObjectNode read(String session, String invocation) throws IOException {
        Path bundle = bundleFile(session, invocation);
        ObjectNode doc = readBundle(bundle);
        if (doc != null) {
            ObjectNode node = JSON.createObjectNode();
            JsonNode ctx = doc.get("context");
            if (ctx != null && ctx.isObject()) {
                node.set("context", ctx);
                node.put("available", true);
            } else {
                node.put("available", false);
                node.put("status", "Invocation content was not recorded for this historical call.");
            }
            for (String field : FIELDS) node.set(field, pageString(extractBundleField(doc, field), 0));
            return node;
        }

        Path dir = directory(session, invocation);
        ObjectNode node = JSON.createObjectNode();
        Path context = dir.resolve("context.json");
        if (Files.isRegularFile(context) && !Files.isSymbolicLink(context) && Files.size(context) <= 65536) {
            JsonNode parsed = JSON.readTree(context.toFile());
            node.set("context", parsed);
            node.put("available", true);
        } else {
            node.put("available", false);
            node.put("status", "Invocation content was not recorded for this historical call.");
        }
        for (String field : FIELDS) node.set(field, page(session, invocation, field, 0));
        return node;
    }

    /** Character offsets keep UTF-8 and JSON content readable without cutting bytes mid-codepoint. */
    public ObjectNode page(String session, String invocation, String field, long offset) throws IOException {
        if (!FIELDS.contains(field) || offset < 0 || offset > MAX_DETAIL_STRING_LENGTH) throw new IllegalArgumentException("Invalid detail page");
        Path bundle = bundleFile(session, invocation);
        ObjectNode doc = readBundle(bundle);
        if (doc != null) {
            return pageString(extractBundleField(doc, field), offset);
        }

        Path file = directory(session, invocation).resolve(field + ".txt");
        ObjectNode page = JSON.createObjectNode();
        page.put("offset", offset);
        if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) {
            page.put("available", false);
            page.put("status", "Not recorded");
            return page;
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            long skipped = 0;
            while (skipped < offset) {
                long n = reader.skip(offset - skipped);
                if (n == 0) { if (reader.read() < 0) break; n = 1; }
                skipped += n;
            }
            char[] chars = new char[PAGE_CHARS + 1];
            int count = 0;
            while (count < PAGE_CHARS) {
                int n = reader.read(chars, count, PAGE_CHARS - count);
                if (n < 0) break;
                count += n;
            }
            // A supplementary Unicode character may straddle the normal page boundary.
            if (count > 0 && Character.isHighSurrogate(chars[count - 1])) {
                int next = reader.read();
                if (next >= 0) chars[count++] = (char) next;
            }
            page.put("available", true);
            page.put("text", new String(chars, 0, count));
            page.put("nextOffset", skipped + count);
            page.put("hasMore", reader.read() >= 0);
            page.put("sizeBytes", Files.size(file));
        }
        return page;
    }

    /** Outcome of migrating legacy 5-file invocation directories into single {@code .json.gz} bundles. */
    public record CompressionResult(int migrated, long originalBytes, long compressedBytes,
                                    java.util.List<String> failures) {
        public long reclaimedBytes() { return Math.max(0L, originalBytes - compressedBytes); }
    }

    /**
     * Migrates pre-existing uncompressed {@code details/<session>/<invocation>/<field>.txt}
     * directories into verified {@code details/<session>/<invocation>.json.gz} bundles.
     * Never follows symlinks and removes a legacy directory only after verifying the bundle
     * reads back cleanly. In {@code dryRun} mode, nothing is written or deleted.
     */
    public CompressionResult compressLegacy(boolean dryRun) throws IOException {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(root)) {
            return new CompressionResult(0, 0L, 0L, java.util.List.of());
        }
        int migrated = 0;
        long originalBytes = 0L;
        long compressedBytes = 0L;
        java.util.List<String> failures = new java.util.ArrayList<>();

        java.util.List<Path> sessions;
        try (var stream = Files.list(root)) { sessions = stream.toList(); }
        for (Path sessionDir : sessions) {
            if (!Files.isDirectory(sessionDir, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(sessionDir)) continue;
            String session = sessionDir.getFileName().toString();
            if (!safeId(session)) continue;

            java.util.List<Path> entries;
            try (var stream = Files.list(sessionDir)) { entries = stream.toList(); }
            for (Path entry : entries) {
                if (!Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(entry)) continue;
                String invocation = entry.getFileName().toString();
                if (!safeId(invocation)) continue;
                try {
                    long dirBytes = legacyDirectoryBytes(entry);
                    if (dirBytes < 0L) continue; // not a recognized legacy invocation directory
                    Path bundle = sessionDir.resolve(invocation + BUNDLE_SUFFIX);
                    if (Files.isSymbolicLink(bundle)) continue;
                    if (dryRun) {
                        migrated++;
                        originalBytes += dirBytes;
                        continue;
                    }
                    if (!Files.isRegularFile(bundle, LinkOption.NOFOLLOW_LINKS)) {
                        ObjectNode doc = readLegacyDirectory(entry);
                        writeBundle(bundle, doc);
                        ObjectNode verified = readBundle(bundle);
                        if (verified == null) throw new IOException("Verification read returned null");
                        verifyBundleFields(doc, verified);
                    } else if (readBundle(bundle) == null) {
                        throw new IOException("Existing bundle failed verification");
                    }
                    long bundleSize = Files.size(bundle);
                    deleteLegacyDirectory(entry);
                    migrated++;
                    originalBytes += dirBytes;
                    compressedBytes += bundleSize;
                } catch (IOException | RuntimeException failure) {
                    failures.add(session + "/" + invocation + ": " + failure.getMessage());
                }
            }
        }
        return new CompressionResult(migrated, originalBytes, compressedBytes, java.util.List.copyOf(failures));
    }

    /** Returns total regular-file bytes if {@code dir} contains recognized detail files, else -1. */
    private static long legacyDirectoryBytes(Path dir) throws IOException {
        boolean recognized = false;
        long bytes = 0L;
        try (var files = Files.list(dir)) {
            for (Path f : files.toList()) {
                if (Files.isSymbolicLink(f) || !Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return -1L;
                String name = f.getFileName().toString();
                if ("context.json".equals(name) || (name.endsWith(".txt")
                        && FIELDS.contains(name.substring(0, name.length() - 4)))) {
                    recognized = true;
                    bytes += Files.size(f);
                } else if (name.startsWith(".detail-") && name.endsWith(".tmp")) {
                    bytes += Files.size(f);
                } else {
                    return -1L; // unknown file present — never discard unknown data
                }
            }
        }
        return recognized ? bytes : -1L;
    }

    private static ObjectNode readLegacyDirectory(Path dir) throws IOException {
        ObjectNode doc = JSON.createObjectNode();
        Path context = dir.resolve("context.json");
        if (Files.isRegularFile(context, LinkOption.NOFOLLOW_LINKS)) {
            JsonNode parsed = JSON.readTree(context.toFile());
            if (parsed != null && parsed.isObject()) doc.set("context", parsed);
        }
        String output = readLegacyField(dir, "output");
        String rawOutput = readLegacyField(dir, "rawOutput");
        String arguments = readLegacyField(dir, "arguments");
        String structured = readLegacyField(dir, "structured");
        if (arguments != null) doc.put("arguments", arguments);
        if (output != null) doc.put("output", output);
        if (rawOutput != null) {
            if (output != null && output.equals(rawOutput)) doc.put("rawOutputSameAsOutput", true);
            else doc.put("rawOutput", rawOutput);
        }
        if (structured != null) doc.put("structured", structured);
        return doc;
    }

    private static String readLegacyField(Path dir, String field) throws IOException {
        Path file = dir.resolve(field + ".txt");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    private static void verifyBundleFields(ObjectNode expected, ObjectNode actual) throws IOException {
        if (expected.has("context") != actual.has("context")) {
            throw new IOException("Context presence mismatch after compression");
        }
        for (String field : FIELDS) {
            String exp = extractBundleField(expected, field);
            String act = extractBundleField(actual, field);
            if (!java.util.Objects.equals(exp, act)) {
                throw new IOException("Field '" + field + "' mismatch after compression");
            }
        }
    }

    private static void deleteLegacyDirectory(Path dir) throws IOException {
        try (var walk = Files.walk(dir)) {
            for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static ObjectNode pageString(String content, long offset) {
        ObjectNode page = JSON.createObjectNode();
        page.put("offset", offset);
        if (content == null) {
            page.put("available", false);
            page.put("status", "Not recorded");
            return page;
        }
        int len = content.length();
        int start = (int) Math.min(offset, len);
        int end = Math.min(len, start + PAGE_CHARS);
        if (end > start && end < len && Character.isHighSurrogate(content.charAt(end - 1))) {
            end++;
        }
        page.put("available", true);
        page.put("text", content.substring(start, end));
        page.put("nextOffset", (long) end);
        page.put("hasMore", end < len);
        page.put("sizeBytes", (long) content.getBytes(StandardCharsets.UTF_8).length);
        return page;
    }
}
