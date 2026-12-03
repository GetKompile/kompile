/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.insights;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The project edit-coordinator's message bus: what is waiting in each session's mailbox, and how
 * fast acked messages were acknowledged.
 *
 * <p>A mailbox file is removed when its message is acknowledged, so acknowledgment history comes
 * from the ack journal that {@code CoordinationStateManager} appends to at
 * {@code .kompile/coordination/message-acks/YYYY-MM.jsonl} (one JSON line per ack: message id,
 * sender, target, sent and ack times, latency). Only acks since the journal existed are known;
 * earlier ones are gone with their files.</p>
 */
public final class MessageInsights implements InsightSource {

    /** Most messages read per inbox, and most journal lines per month file, before the cut is disclosed. */
    static final int MAX_MESSAGES_PER_INBOX = 1_000;
    static final int MAX_JOURNAL_LINES = 50_000;

    private final Path coordinationDir;
    private final InsightsConfig config;

    /** @param coordinationDir the project's {@code .kompile/coordination}; injectable for tests */
    public MessageInsights(Path coordinationDir, InsightsConfig config) {
        this.coordinationDir = coordinationDir == null ? Path.of("") : coordinationDir.toAbsolutePath().normalize();
        this.config = config == null ? InsightsConfig.defaults() : config;
    }

    @Override
    public String topic() {
        return "messages";
    }

    @Override
    public String description() {
        return "edit-coordinator messages: pending mailbox per session and how long acked messages took, from the ack journal";
    }

    @Override
    public List<String> keywords() {
        return List.of("message", "ack", "inbox", "broadcast", "mail");
    }

    @Override
    public InsightReport report(InsightsQuery query) throws IOException {
        List<String> coverage = new ArrayList<>();
        Pending pending = pending(query, coverage);
        Acks acks = acks(query, coverage);

        String headline = headline(query, pending, acks);
        StringBuilder text = new StringBuilder(headline).append('\n');
        appendPending(text, pending);
        appendAcks(text, acks);
        text.append("Coverage: ").append(String.join(" ", coverage)).append('\n');
        return InsightReport.builder()
                .topic(topic())
                .headline(headline)
                .text(text.toString())
                .build();
    }

    private String headline(InsightsQuery query, Pending pending, Acks acks) {
        List<String> parts = new ArrayList<>();
        long pendingCount = pending.inboxes.values().stream().mapToInt(box -> box.messages.size()).sum();
        parts.add(Format.count(pendingCount, "pending message")
                + " across " + Format.count(pending.inboxes.size(), "mailbox", "mailboxes"));
        if (pending.expired > 0) {
            parts.add(Format.count(pending.expired) + " expired, awaiting eviction");
        }
        if (acks.latencies.isEmpty()) {
            parts.add("no acked messages in " + query.getWindow().label());
        } else {
            parts.add(Format.count(acks.latencies.size(), "acked message") + " in " + query.getWindow().label()
                    + ", ack time avg " + Format.duration(average(acks.latencies))
                    + ", median " + Format.duration(median(acks.latencies))
                    + ", max " + Format.duration(acks.latencies.get(acks.latencies.size() - 1)));
        }
        return "Messages, " + query.getWindow().label() + ": " + String.join("; ", parts);
    }

    private void appendPending(StringBuilder text, Pending pending) {
        if (pending.inboxes.isEmpty()) {
            return;
        }
        text.append('\n').append("Pending by mailbox (oldest first):\n");
        var table = new TextTable("session", "pending", "oldest", "age")
                .left(2);
        List<Map.Entry<String, Box>> boxes = new ArrayList<>(pending.inboxes.entrySet());
        boxes.sort(Comparator.comparingLong((Map.Entry<String, Box> entry) -> entry.getValue().oldest().toEpochMilli()));
        int shown = 0;
        for (Map.Entry<String, Box> entry : boxes) {
            if (shown >= config.getMaxRows()) {
                break;
            }
            Box box = entry.getValue();
            table.row(entry.getKey(), Format.count(box.messages.size()),
                    Format.dateTime(box.oldest(), pending.zone),
                    Format.ago(box.oldest(), pending.now));
            shown++;
        }
        text.append(table.render());
        if (boxes.size() > shown) {
            text.append("(+").append(Format.count(boxes.size() - shown)).append(" more mailboxes)\n");
        }
    }

    private void appendAcks(StringBuilder text, Acks acks) {
        if (acks.latencies.isEmpty() && acks.perTarget.isEmpty()) {
            return;
        }
        text.append('\n').append("Ack time by target session:\n");
        var table = new TextTable("session", "acked", "avg", "median", "max");
        List<Map.Entry<String, List<Long>>> targets = new ArrayList<>(acks.perTarget.entrySet());
        targets.sort((a, b) -> Long.compare(average(b.getValue()), average(a.getValue())));
        int shown = 0;
        for (Map.Entry<String, List<Long>> target : targets) {
            if (shown >= config.getMaxRows()) {
                break;
            }
            List<Long> sorted = target.getValue().stream().sorted().toList();
            table.row(target.getKey(), Format.count(sorted.size()),
                    Format.duration(average(sorted.stream().mapToLong(Long::longValue).toArray())),
                    Format.duration(median(new ArrayList<>(sorted))),
                    Format.duration(sorted.get(sorted.size() - 1)));
            shown++;
        }
        text.append(table.render());
        if (targets.size() > shown) {
            text.append("(+").append(Format.count(targets.size() - shown)).append(" more sessions)\n");
        }
    }

    // ── Pending: the live mailboxes ──────────────────────────────────────

    private record Box(List<Instant> messages) {
        Instant oldest() {
            return messages.stream().min(Comparator.naturalOrder()).orElse(Instant.now());
        }
    }

    private record Pending(Map<String, Box> inboxes, long expired, Instant now, ZoneId zone) {
    }

    /**
     * Every inbox's pending messages as send times. Scoped to {@code query}'s session ids when it
     * names one: an inbox shows when the session is its target; its acks count sender and target.
     */
    private Pending pending(InsightsQuery query, List<String> coverage) throws IOException {
        Path messagesDir = coordinationDir.resolve("messages");
        Set<String> sessionIds = query.getSessionIds();
        Map<String, Box> inboxes = new LinkedHashMap<>();
        long[] expired = {0};
        if (!Files.isDirectory(messagesDir, LinkOption.NOFOLLOW_LINKS)) {
            coverage.add("no project mailbox at " + messagesDir);
            return new Pending(inboxes, 0, query.getNow(), query.getZone());
        }
        try (DirectoryStream<Path> inboxesStream = Files.newDirectoryStream(messagesDir, Files::isDirectory)) {
            for (Path inbox : inboxesStream) {
                String sessionId = inbox.getFileName().toString();
                List<Instant> sentAt = new ArrayList<>();
                int[] seen = {0};
                boolean[] cut = {false};
                try (DirectoryStream<Path> files = Files.newDirectoryStream(inbox, "*.message.json")) {
                    for (Path file : files) {
                        if (++seen[0] > MAX_MESSAGES_PER_INBOX) {
                            cut[0] = true;
                            break;
                        }
                        Map<String, Object> message = readJson(file, coverage);
                        if (message == null) {
                            continue;
                        }
                        Instant at = Values.instant(Values.text(message.get("sentAt")), query.getZone());
                        if (!sessionIds.isEmpty() && !matches(sessionIds, message)) {
                            continue;
                        }
                        if (at == null) {
                            coverage.add("a message in " + sessionId + "'s mailbox has no readable sentAt");
                            continue;
                        }
                        if (isExpired(message, query.getNow())) {
                            expired[0]++;
                        }
                        sentAt.add(at);
                    }
                }
                if (cut[0]) {
                    coverage.add(sessionId + "'s mailbox scan stopped at " + Format.count(MAX_MESSAGES_PER_INBOX, "message"));
                }
                if (!sentAt.isEmpty()) {
                    inboxes.put(sessionId, new Box(sentAt.stream().sorted().toList()));
                }
            }
        }
        return new Pending(inboxes, expired[0], query.getNow(), query.getZone());
    }

    private static boolean matches(Set<String> sessionIds, Map<String, Object> message) {
        String sender = Values.text(message.get("senderSessionId"));
        String target = Values.text(message.get("targetSessionId"));
        return sessionIds.contains(sender) || sessionIds.contains(target);
    }

    private static boolean isExpired(Map<String, Object> message, Instant now) {
        Instant expires = Values.instant(Values.text(message.get("expiresAt")), ZoneId.systemDefault());
        return expires != null && now.isAfter(expires);
    }

    // ── Acks: the journal ────────────────────────────────────────────────

    private record Acks(List<Long> latencies, Map<String, List<Long>> perTarget) {
    }

    /** Ack latencies from the monthly journal files inside the report window. */
    private Acks acks(InsightsQuery query, List<String> coverage) throws IOException {
        Path acksDir = coordinationDir.resolve("message-acks");
        Set<String> sessionIds = query.getSessionIds();
        List<Long> latencies = new ArrayList<>();
        Map<String, List<Long>> perTarget = new LinkedHashMap<>();
        if (!Files.isDirectory(acksDir, LinkOption.NOFOLLOW_LINKS)) {
            coverage.add("no ack journal at " + acksDir + "; acks before it existed are not recorded");
            return new Acks(latencies, perTarget);
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(acksDir, "*.jsonl")) {
            for (Path file : files) {
                List<String> lines;
                try {
                    lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    coverage.add(file.getFileName() + " could not be read");
                    continue;
                }
                int line = 0;
                for (String entry : lines) {
                    if (++line > MAX_JOURNAL_LINES) {
                        coverage.add(file.getFileName() + " scan stopped at " + Format.count(MAX_JOURNAL_LINES, "line"));
                        break;
                    }
                    if (entry.isBlank()) {
                        continue;
                    }
                    Map<String, Object> ack = readJsonLine(entry, coverage);
                    if (ack == null) {
                        continue;
                    }
                    if (!sessionIds.isEmpty() && !matches(sessionIds, ack)) {
                        continue;
                    }
                    Long latency = ackLatency(ack, query.getZone());
                    if (latency == null || latency < 0) {
                        continue;
                    }
                    Instant ackedAt = Values.instant(Values.text(ack.get("ackedAt")), query.getZone());
                    if (ackedAt != null && !query.getWindow().contains(ackedAt)) {
                        continue;
                    }
                    latencies.add(latency);
                    perTarget.computeIfAbsent(Values.text(ack.get("targetSessionId")), k -> new ArrayList<>()).add(latency);
                }
            }
        }
        latencies.sort(Long::compare);
        return new Acks(latencies, perTarget);
    }

    /**
     * The recorded latency, or the send→ack gap when the journal predates the latency field.
     * -1 when the times do not say (a clock step back makes a negative gap unknown).
     */
    private static Long ackLatency(Map<String, Object> ack, ZoneId zone) {
        Long recorded = Values.number(ack.get("latencyMs"));
        if (recorded != null && recorded >= 0) {
            return recorded;
        }
        Instant sent = Values.instant(Values.text(ack.get("sentAt")), zone);
        Instant acked = Values.instant(Values.text(ack.get("ackedAt")), zone);
        if (sent == null || acked == null) {
            return null;
        }
        long ms = Duration.between(sent, acked).toMillis();
        return ms >= 0 ? ms : -1;
    }

    private static long average(long[] values) {
        return values.length == 0 ? -1 : java.util.Arrays.stream(values).sum() / values.length;
    }

    private static long average(List<Long> values) {
        return values.isEmpty() ? -1 : values.stream().mapToLong(Long::longValue).sum() / values.size();
    }

    private static long median(List<Long> sorted) {
        if (sorted.isEmpty()) {
            return -1;
        }
        int middle = sorted.size() / 2;
        return sorted.size() % 2 == 1 ? sorted.get(middle)
                : (sorted.get(middle - 1) + sorted.get(middle)) / 2;
    }

    // ── Shared readers ───────────────────────────────────────────────────

    /** One JSON object file, skipped (and disclosed) when unreadable. */
    private Map<String, Object> readJson(Path file, List<String> coverage) {
        try {
            return JsonReader.readObject(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            coverage.add(file.getFileName() + " could not be read");
            return null;
        }
    }

    /** One JSON object journal line, skipped (and disclosed) when unparsable. */
    private Map<String, Object> readJsonLine(String line, List<String> coverage) {
        Map<String, Object> ack = JsonReader.readObject(line);
        if (ack == null) {
            coverage.add("an ack journal line could not be parsed");
        }
        return ack;
    }

    /** Minimal JSON-object reader over Jackson, failures reported as null. */
    private static final class JsonReader {
        static Map<String, Object> readObject(String line) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> map = (Map<String, Object>) com.fasterxml.jackson.databind.json.JsonMapper
                        .builder().build().readValue(line, Map.class);
                return map;
            } catch (Exception e) {
                return null;
            }
        }
    }

    @Override
    public Panel.Line panelLine(InsightsQuery query) throws IOException {
        // The panel row is the project's mailbox state, with the asking session's own count
        // broken out — so the scan runs unscoped even when the query is session-scoped.
        List<String> coverage = new ArrayList<>();
        Pending pending = pending(query.toBuilder().sessionIds(Set.of()).build(), coverage);
        long mine = pending.inboxes.entrySet().stream()
                .filter(entry -> query.getSessionIds().contains(entry.getKey()))
                .mapToLong(entry -> entry.getValue().messages().size()).sum();
        long all = pending.inboxes.values().stream().mapToLong(box -> box.messages().size()).sum();
        // Adjectives and pronouns have no plural: "2 pending", never "2 pendings".
        return Panel.Line.of("Messages: " + Format.count(all) + " pending"
                + (mine != all && mine > 0 ? " · " + Format.count(mine) + " yours" : "")
                + (pending.expired > 0 ? " · " + Format.count(pending.expired) + " expired" : ""));
    }
}
