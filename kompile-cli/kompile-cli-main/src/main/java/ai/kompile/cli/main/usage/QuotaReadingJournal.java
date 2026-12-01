/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;

/**
 * Quota readings, one JSON line each, in {@code ~/.kompile/usage/quota-readings.jsonl}; shared by
 * every Kompile process (appends take a file lock). Past {@value #ROTATE_BYTES} bytes the file
 * moves to {@code .1} (one generation is kept), so reading stays cheap.
 */
public final class QuotaReadingJournal {
    static final String FILE = "quota-readings.jsonl";
    static final long ROTATE_BYTES = 16L * 1024 * 1024;
    private static final int TAIL_BYTES = 128 * 1024;
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private QuotaReadingJournal() { }

    public static Path defaultPath() {
        return KompileHome.homeDirectory().toPath().resolve("usage").resolve(FILE);
    }

    public static void append(Path file, QuotaReading reading) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        byte[] line = (MAPPER.writeValueAsString(toJson(reading)) + "\n").getBytes(StandardCharsets.UTF_8);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.APPEND);
             FileLock ignored = channel.lock()) {
            if (channel.size() > ROTATE_BYTES) {
                Files.copy(file, rotated(file), StandardCopyOption.REPLACE_EXISTING);
                channel.truncate(0);
            }
            channel.write(ByteBuffer.wrap(line));
        }
    }

    /** Readings in {@code [from, to)}, oldest first, from the current and the rotated file. */
    public static List<QuotaReading> read(Path file, Instant from, Instant to) {
        List<QuotaReading> out = new ArrayList<>();
        for (Path path : List.of(rotated(file), file)) {
            if (!Files.isRegularFile(path)) continue;
            try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    QuotaReading reading = parse(line);
                    if (reading != null && !reading.at().isBefore(from) && reading.at().isBefore(to)) out.add(reading);
                }
            } catch (IOException unreadable) {
                // A reading that cannot be read is a gap, never a zero.
            }
        }
        out.sort(Comparator.comparing(QuotaReading::at));
        return out;
    }

    /** True when any process recorded a reading for {@code route} within {@code maxAge} of {@code now}. */
    public static boolean recent(Path file, String route, Instant now, Duration maxAge) {
        return route != null && newest(file, reading -> route.equals(reading.route()), now.minus(maxAge)) != null;
    }

    /**
     * The newest reading any process recorded for {@code route} within the file's tail, or null.
     * The live chat shows it when this process skipped its own lookup (another took one recently).
     */
    public static QuotaReading latest(Path file, String route) {
        return route == null ? null : newest(file, reading -> route.equals(reading.route()), null);
    }

    /**
     * The newest reading of {@code account}, by any route, within the file's tail and not older than
     * {@code floor} (null: any age), or null. Routes sharing a login share its quota and its rate limit.
     */
    public static QuotaReading latestOfAccount(Path file, String account, Instant floor) {
        return account == null ? null : newest(file, reading -> account.equals(reading.account()), floor);
    }

    /** Scans newest first in {@value #TAIL_BYTES}-byte chunks from EOF; stops at the first match or {@code floor}. */
    private static QuotaReading newest(Path file, Predicate<QuotaReading> match, Instant floor) {
        if (file == null || !Files.isRegularFile(file)) return null;
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            long end = raf.length();
            byte[] carry = new byte[0];
            while (end > 0) {
                long start = Math.max(0, end - TAIL_BYTES);
                int chunkLen = (int) (end - start);
                byte[] chunk = new byte[chunkLen + carry.length];
                raf.seek(start);
                raf.readFully(chunk, 0, chunkLen);
                if (carry.length > 0) System.arraycopy(carry, 0, chunk, chunkLen, carry.length);
                int firstNewline = start == 0 ? -1 : indexOf(chunk, (byte) '\n');
                int textStart;
                if (start > 0) {
                    if (firstNewline < 0) {
                        // A single line longer than TAIL_BYTES: carry it backward until its start.
                        carry = chunk;
                        end = start;
                        continue;
                    }
                    carry = java.util.Arrays.copyOf(chunk, firstNewline);
                    textStart = firstNewline + 1;
                } else {
                    carry = new byte[0];
                    textStart = 0;
                }
                String[] lines = new String(chunk, textStart, chunk.length - textStart, StandardCharsets.UTF_8).split("\n");
                for (int i = lines.length - 1; i >= 0; i--) {
                    QuotaReading reading = parse(lines[i]);
                    if (reading == null) continue;
                    if (floor != null && reading.at().isBefore(floor)) return null;
                    if (match.test(reading)) return reading;
                }
                end = start;
            }
        } catch (IOException unreadable) {
            return null;
        }
        return null;
    }

    private static int indexOf(byte[] bytes, byte target) {
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == target) return i;
        }
        return -1;
    }

    static Path rotated(Path file) {
        return file.resolveSibling(file.getFileName() + ".1");
    }

    static ObjectNode toJson(QuotaReading reading) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("at", reading.at().toString());
        node.put("vendor", reading.vendor());
        if (reading.route() != null) node.put("route", reading.route());
        if (reading.account() != null) node.put("account", reading.account());
        if (reading.plan() != null) node.put("plan", reading.plan());
        if (reading.model() != null) node.put("model", reading.model());
        ArrayNode windows = node.putArray("windows");
        for (QuotaReading.Window window : reading.windows()) {
            ObjectNode w = windows.addObject();
            w.put("id", window.id());
            w.put("used", window.usedPercent());
            if (window.resetsAt() != null) w.put("resetsAt", window.resetsAt().toString());
        }
        return node;
    }

    static QuotaReading parse(String line) {
        if (line == null || line.isBlank()) return null;
        try {
            JsonNode node = MAPPER.readTree(line);
            if (!node.hasNonNull("at") || !node.hasNonNull("vendor")) return null;
            List<QuotaReading.Window> windows = new ArrayList<>();
            for (JsonNode w : node.path("windows")) {
                if (!w.hasNonNull("id") || !w.path("used").isNumber()) continue;
                Instant reset = null;
                if (w.hasNonNull("resetsAt")) {
                    try { reset = Instant.parse(w.get("resetsAt").asText()); }
                    catch (RuntimeException malformed) { reset = null; }
                }
                windows.add(new QuotaReading.Window(w.get("id").asText(), w.get("used").asDouble(), reset));
            }
            return new QuotaReading(Instant.parse(node.get("at").asText()), node.get("vendor").asText(),
                    text(node, "route"), text(node, "account"), text(node, "plan"), text(node, "model"), windows);
        } catch (Exception malformed) {
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asText() : null;
    }
}
