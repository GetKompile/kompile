/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.kourier;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleActionMode;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleItem;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleKind;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleRunRecord;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleStatus;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleType;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * File-backed store for Kourier reminders and recurring tasks under {@code ~/.kompile/kourier/},
 * with read &amp; status interoperability with CLI {@code ScheduledLoopManager} JSON files under
 * {@code ~/.kompile/scheduled-loops/}.
 */
public final class KourierScheduleStore {

    public static final String SOURCE_KOURIER = "kourier";
    public static final String SOURCE_SCHEDULED_LOOP = "scheduled-loop";

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int MAX_RUN_HISTORY = 500;

    private final Path kompileHome;
    private final Path kourierDir;
    private final Path schedulesFile;
    private final Path runsFile;
    private final Path loopsDir;
    private final Object lock = new Object();

    public KourierScheduleStore() {
        this(KompileHome.homeDirectory().toPath());
    }

    public KourierScheduleStore(Path kompileHome) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.kourierDir = this.kompileHome.resolve("kourier");
        this.schedulesFile = this.kourierDir.resolve("schedules.json");
        this.runsFile = this.kourierDir.resolve("runs.jsonl");
        this.loopsDir = this.kompileHome.resolve("scheduled-loops");
    }

    public List<ScheduleItem> listAll() {
        synchronized (lock) {
            Instant now = Instant.now();
            Map<String, ScheduleItem> byId = new LinkedHashMap<>();
            for (ScheduleItem item : readKourierSchedules()) {
                byId.put(item.id(), withComputedNextFire(item, now));
            }
            for (ScheduleItem loopItem : readCliScheduledLoops(now)) {
                byId.putIfAbsent(loopItem.id(), loopItem);
            }
            List<ScheduleItem> sorted = new ArrayList<>(byId.values());
            sorted.sort(Comparator.comparing(
                    (ScheduleItem s) -> s.status() == ScheduleStatus.ACTIVE ? 0 : 1)
                    .thenComparing(s -> s.nextFireAt() != null ? s.nextFireAt() : "9999")
                    .thenComparing(s -> s.title() != null ? s.title() : ""));
            return sorted;
        }
    }

    public Optional<ScheduleItem> findById(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        return listAll().stream().filter(s -> id.equals(s.id())).findFirst();
    }

    public ScheduleItem upsert(ScheduleItem input) throws IOException {
        if (input == null) {
            throw new IllegalArgumentException("Schedule item is required");
        }
        ScheduleKind kind = input.kind() != null ? input.kind() : ScheduleKind.REMINDER;
        ScheduleType type = input.scheduleType() != null ? input.scheduleType() : ScheduleType.ONCE;
        Optional<String> validationError = KourierCronSupport.validate(type, input.dueAt(), input.schedule());
        if (validationError.isPresent()) {
            throw new IllegalArgumentException(validationError.get());
        }
        String title = input.title() != null && !input.title().isBlank()
                ? input.title().trim()
                : (input.prompt() != null && !input.prompt().isBlank()
                        ? truncate(input.prompt().trim(), 80)
                        : (kind == ScheduleKind.REMINDER ? "Reminder" : "Recurring Task"));

        synchronized (lock) {
            Instant now = Instant.now();
            String nowIso = now.toString();
            List<ScheduleItem> existing = new ArrayList<>(readKourierSchedules());
            String id = (input.id() != null && !input.id().isBlank())
                    ? input.id().trim()
                    : "ksc-" + UUID.randomUUID().toString().substring(0, 8);

            ScheduleItem prev = null;
            for (ScheduleItem s : existing) {
                if (id.equals(s.id())) {
                    prev = s;
                    break;
                }
            }
            ScheduleActionMode mode = input.actionMode() != null
                    ? input.actionMode()
                    : (input.prompt() != null && !input.prompt().isBlank() && kind == ScheduleKind.RECURRING_TASK
                            ? ScheduleActionMode.RUN_PROMPT
                            : ScheduleActionMode.NOTIFY_INBOX);
            ScheduleStatus status = input.status() != null
                    ? input.status()
                    : (prev != null ? prev.status() : ScheduleStatus.ACTIVE);
            String targetPeer = input.targetPeer() != null && !input.targetPeer().isBlank()
                    ? input.targetPeer().trim()
                    : KourierModels.LOCAL_PEER;
            String createdAt = prev != null && prev.createdAt() != null ? prev.createdAt() : nowIso;

            ScheduleItem saved = new ScheduleItem(
                    id,
                    title,
                    kind,
                    type,
                    type == ScheduleType.ONCE ? input.dueAt() : null,
                    type != ScheduleType.ONCE ? input.schedule().trim() : null,
                    input.timezone() != null && !input.timezone().isBlank()
                            ? input.timezone().trim()
                            : KourierCronSupport.resolveZone(null).getId(),
                    targetPeer,
                    blankToNull(input.workingDirectory()),
                    blankToNull(input.targetSessionId()),
                    blankToNull(input.prompt()),
                    mode,
                    status,
                    createdAt,
                    nowIso,
                    prev != null ? prev.lastFiredAt() : input.lastFiredAt(),
                    null,
                    prev != null ? prev.fireCount() : input.fireCount(),
                    prev != null ? prev.lastResultSessionId() : input.lastResultSessionId(),
                    prev != null ? prev.lastOutcomeSummary() : input.lastOutcomeSummary(),
                    SOURCE_KOURIER,
                    null
            );
            saved = withComputedNextFire(saved, now);

            List<ScheduleItem> nextList = new ArrayList<>();
            boolean replaced = false;
            for (ScheduleItem s : existing) {
                if (id.equals(s.id())) {
                    nextList.add(saved);
                    replaced = true;
                } else {
                    nextList.add(s);
                }
            }
            if (!replaced) {
                nextList.add(saved);
            }
            writeKourierSchedules(nextList);
            return saved;
        }
    }

    public Optional<ScheduleItem> updateStatus(String id, ScheduleStatus status) throws IOException {
        if (id == null || id.isBlank() || status == null) {
            return Optional.empty();
        }
        synchronized (lock) {
            List<ScheduleItem> existing = new ArrayList<>(readKourierSchedules());
            Instant now = Instant.now();
            for (int i = 0; i < existing.size(); i++) {
                ScheduleItem cur = existing.get(i);
                if (id.equals(cur.id())) {
                    ScheduleItem updated = withComputedNextFire(new ScheduleItem(
                            cur.id(), cur.title(), cur.kind(), cur.scheduleType(),
                            cur.dueAt(), cur.schedule(), cur.timezone(), cur.targetPeer(),
                            cur.workingDirectory(), cur.targetSessionId(), cur.prompt(),
                            cur.actionMode(), status, cur.createdAt(), now.toString(),
                            cur.lastFiredAt(), null, cur.fireCount(),
                            cur.lastResultSessionId(), cur.lastOutcomeSummary(),
                            cur.sourceStore(), cur.loopScope()), now);
                    existing.set(i, updated);
                    writeKourierSchedules(existing);
                    return Optional.of(updated);
                }
            }
            // Fallback: update CLI ScheduledLoopManager file if this id came from ~/.kompile/scheduled-loops/
            Optional<ScheduleItem> updatedLoop = updateCliLoopStatus(id, status, now);
            if (updatedLoop.isPresent()) {
                return updatedLoop;
            }
            return Optional.empty();
        }
    }

    public boolean delete(String id) throws IOException {
        if (id == null || id.isBlank()) {
            return false;
        }
        synchronized (lock) {
            List<ScheduleItem> existing = new ArrayList<>(readKourierSchedules());
            boolean removed = existing.removeIf(s -> id.equals(s.id()));
            if (removed) {
                writeKourierSchedules(existing);
                return true;
            }
            return deleteCliLoop(id);
        }
    }

    public Optional<ScheduleItem> recordFireOutcome(
            String id,
            Instant firedAt,
            boolean success,
            String sessionId,
            String outcomeSummary,
            String error) throws IOException {
        synchronized (lock) {
            Instant ts = firedAt != null ? firedAt : Instant.now();
            List<ScheduleItem> existing = new ArrayList<>(readKourierSchedules());
            for (int i = 0; i < existing.size(); i++) {
                ScheduleItem cur = existing.get(i);
                if (id.equals(cur.id())) {
                    ScheduleStatus nextStatus = cur.scheduleType() == ScheduleType.ONCE
                            ? (success ? ScheduleStatus.COMPLETED : ScheduleStatus.FAILED)
                            : cur.status();
                    ScheduleItem updated = withComputedNextFire(new ScheduleItem(
                            cur.id(), cur.title(), cur.kind(), cur.scheduleType(),
                            cur.dueAt(), cur.schedule(), cur.timezone(), cur.targetPeer(),
                            cur.workingDirectory(), cur.targetSessionId(), cur.prompt(),
                            cur.actionMode(), nextStatus, cur.createdAt(), ts.toString(),
                            ts.toString(), null, cur.fireCount() + 1,
                            sessionId != null ? sessionId : cur.lastResultSessionId(),
                            outcomeSummary != null ? truncate(outcomeSummary, 400) : cur.lastOutcomeSummary(),
                            cur.sourceStore(), cur.loopScope()), ts);
                    existing.set(i, updated);
                    writeKourierSchedules(existing);
                    appendRun(new ScheduleRunRecord(
                            "run-" + UUID.randomUUID().toString().substring(0, 8),
                            cur.id(),
                            cur.title(),
                            cur.targetPeer(),
                            ts.toEpochMilli(),
                            success ? (cur.actionMode() == ScheduleActionMode.NOTIFY_INBOX ? "NOTIFIED" : "OK") : "FAILED",
                            sessionId,
                            cur.workingDirectory(),
                            outcomeSummary != null ? truncate(outcomeSummary, 400) : "",
                            error
                    ));
                    return Optional.of(updated);
                }
            }
            return Optional.empty();
        }
    }

    public List<ScheduleRunRecord> listRuns(int limit) {
        synchronized (lock) {
            if (!Files.isRegularFile(runsFile)) {
                return List.of();
            }
            List<ScheduleRunRecord> all = new ArrayList<>();
            try {
                for (String line : Files.readAllLines(runsFile, StandardCharsets.UTF_8)) {
                    if (line == null || line.isBlank()) continue;
                    try {
                        all.add(MAPPER.readValue(line, ScheduleRunRecord.class));
                    } catch (Exception ignored) {
                    }
                }
            } catch (IOException ignored) {
                return List.of();
            }
            all.sort(Comparator.comparingLong(ScheduleRunRecord::firedAtMs).reversed());
            int cap = limit <= 0 ? 100 : Math.min(limit, MAX_RUN_HISTORY);
            return all.size() > cap ? new ArrayList<>(all.subList(0, cap)) : all;
        }
    }

    public void appendRun(ScheduleRunRecord record) throws IOException {
        synchronized (lock) {
            Files.createDirectories(kourierDir);
            String line = MAPPER.writeValueAsString(record) + "\n";
            Files.writeString(runsFile, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            trimRunsIfNeeded();
        }
    }

    private void trimRunsIfNeeded() {
        try {
            List<String> lines = Files.readAllLines(runsFile, StandardCharsets.UTF_8);
            if (lines.size() > MAX_RUN_HISTORY + 100) {
                List<String> tail = lines.subList(lines.size() - MAX_RUN_HISTORY, lines.size());
                writeAtomic(runsFile, String.join("\n", tail) + "\n");
            }
        } catch (IOException ignored) {
        }
    }

    private List<ScheduleItem> readKourierSchedules() {
        if (!Files.isRegularFile(schedulesFile)) {
            return List.of();
        }
        try {
            JsonNode root = MAPPER.readTree(Files.readString(schedulesFile, StandardCharsets.UTF_8));
            JsonNode items = root.isArray() ? root : root.path("schedules");
            if (!items.isArray()) {
                return List.of();
            }
            List<ScheduleItem> out = new ArrayList<>();
            for (JsonNode n : items) {
                try {
                    out.add(MAPPER.treeToValue(n, ScheduleItem.class));
                } catch (Exception ignored) {
                }
            }
            return out;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private void writeKourierSchedules(List<ScheduleItem> items) throws IOException {
        Files.createDirectories(kourierDir);
        ObjectNode root = MAPPER.createObjectNode();
        root.put("schemaVersion", 1);
        root.put("updatedAt", Instant.now().toString());
        ArrayNode arr = root.putArray("schedules");
        for (ScheduleItem item : items) {
            arr.add(MAPPER.valueToTree(item));
        }
        writeAtomic(schedulesFile, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
    }

    private List<ScheduleItem> readCliScheduledLoops(Instant now) {
        if (!Files.isDirectory(loopsDir)) {
            return List.of();
        }
        List<ScheduleItem> out = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(loopsDir, "*.json")) {
            for (Path file : stream) {
                if (!Files.isRegularFile(file)) continue;
                String scope = file.getFileName().toString().replaceFirst("\\.json$", "");
                try {
                    JsonNode root = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
                    JsonNode arr = root.isArray() ? root : root.path("loops");
                    if (!arr.isArray()) continue;
                    for (JsonNode n : arr) {
                        String rawId = n.path("id").asText("");
                        if (rawId.isBlank()) continue;
                        String schedule = n.path("schedule").asText("");
                        boolean isCron = n.path("isCron").asBoolean(false)
                                || KourierCronSupport.parseCron(schedule).isPresent();
                        ScheduleType type = isCron ? ScheduleType.CRON : ScheduleType.INTERVAL;
                        String prompt = n.path("prompt").asText("");
                        String rawStatus = n.path("status").asText("ACTIVE").toUpperCase(Locale.ROOT);
                        ScheduleStatus status = switch (rawStatus) {
                            case "PAUSED" -> ScheduleStatus.PAUSED;
                            case "STOPPED" -> ScheduleStatus.COMPLETED;
                            default -> ScheduleStatus.ACTIVE;
                        };
                        String id = "loop:" + scope + ":" + rawId;
                        ScheduleItem item = new ScheduleItem(
                                id,
                                truncate(prompt.isBlank() ? "CLI Loop " + rawId : prompt, 80),
                                ScheduleKind.RECURRING_TASK,
                                type,
                                null,
                                schedule,
                                KourierCronSupport.resolveZone(null).getId(),
                                KourierModels.LOCAL_PEER,
                                null,
                                null,
                                prompt,
                                ScheduleActionMode.RUN_PROMPT,
                                status,
                                blankToNull(n.path("createdAt").asText(null)),
                                blankToNull(n.path("lastFiredAt").asText(null)),
                                blankToNull(n.path("lastFiredAt").asText(null)),
                                null,
                                n.path("fireCount").asInt(0),
                                null,
                                null,
                                SOURCE_SCHEDULED_LOOP,
                                scope
                        );
                        out.add(withComputedNextFire(item, now));
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    private Optional<ScheduleItem> updateCliLoopStatus(String compositeId, ScheduleStatus status, Instant now)
            throws IOException {
        if (!compositeId.startsWith("loop:")) {
            return Optional.empty();
        }
        String[] parts = compositeId.split(":", 3);
        if (parts.length != 3) {
            return Optional.empty();
        }
        Path file = loopsDir.resolve(parts[1] + ".json");
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        JsonNode root = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        JsonNode arr = root.isArray() ? root : root.path("loops");
        if (!arr.isArray()) {
            return Optional.empty();
        }
        boolean found = false;
        String loopStatus = switch (status) {
            case PAUSED -> "PAUSED";
            case COMPLETED, FAILED -> "STOPPED";
            default -> "ACTIVE";
        };
        for (JsonNode n : arr) {
            if (n instanceof ObjectNode obj && parts[2].equals(obj.path("id").asText(""))) {
                obj.put("status", loopStatus);
                found = true;
                break;
            }
        }
        if (!found) {
            return Optional.empty();
        }
        writeAtomic(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
        return readCliScheduledLoops(now).stream().filter(s -> compositeId.equals(s.id())).findFirst();
    }

    private boolean deleteCliLoop(String compositeId) throws IOException {
        if (!compositeId.startsWith("loop:")) {
            return false;
        }
        String[] parts = compositeId.split(":", 3);
        if (parts.length != 3) {
            return false;
        }
        Path file = loopsDir.resolve(parts[1] + ".json");
        if (!Files.isRegularFile(file)) {
            return false;
        }
        JsonNode root = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        ArrayNode arr = root.isArray() ? (ArrayNode) root
                : (root.path("loops").isArray() ? (ArrayNode) root.path("loops") : null);
        if (arr == null) {
            return false;
        }
        boolean removed = false;
        for (int i = arr.size() - 1; i >= 0; i--) {
            if (parts[2].equals(arr.get(i).path("id").asText(""))) {
                arr.remove(i);
                removed = true;
            }
        }
        if (removed) {
            writeAtomic(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
        }
        return removed;
    }

    private static ScheduleItem withComputedNextFire(ScheduleItem item, Instant now) {
        String next = KourierCronSupport.nextFireAfter(item, now).map(Instant::toString).orElse(null);
        return new ScheduleItem(
                item.id(), item.title(), item.kind(), item.scheduleType(),
                item.dueAt(), item.schedule(), item.timezone(), item.targetPeer(),
                item.workingDirectory(), item.targetSessionId(), item.prompt(),
                item.actionMode(), item.status(), item.createdAt(), item.updatedAt(),
                item.lastFiredAt(), next, item.fireCount(),
                item.lastResultSessionId(), item.lastOutcomeSummary(),
                item.sourceStore(), item.loopScope()
        );
    }

    private static void writeAtomic(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = Files.createTempFile(file.getParent(), "." + file.getFileName() + ".", ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) return s;
        return s.substring(0, Math.max(0, max - 1)).trim() + "…";
    }
}
