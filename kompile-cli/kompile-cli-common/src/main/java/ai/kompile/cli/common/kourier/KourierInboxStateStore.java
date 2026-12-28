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
import ai.kompile.cli.common.kourier.KourierModels.KourierAlert;
import ai.kompile.cli.common.kourier.KourierModels.TriageRecord;
import ai.kompile.cli.common.kourier.KourierModels.TriageState;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * File-backed persistence for Kourier inbox triage overlays (read/ack/snooze/archive) and
 * local reminder/schedule alerts under {@code ~/.kompile/kourier/}.
 */
public final class KourierInboxStateStore {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int MAX_ALERTS = 300;

    private final Path kourierDir;
    private final Path triageFile;
    private final Path alertsFile;
    private final Object lock = new Object();

    public KourierInboxStateStore() {
        this(KompileHome.homeDirectory().toPath());
    }

    public KourierInboxStateStore(Path kompileHome) {
        this.kourierDir = kompileHome.toAbsolutePath().normalize().resolve("kourier");
        this.triageFile = this.kourierDir.resolve("inbox-state.json");
        this.alertsFile = this.kourierDir.resolve("alerts.jsonl");
    }

    public Map<String, TriageRecord> loadTriageMap() {
        synchronized (lock) {
            if (!Files.isRegularFile(triageFile)) {
                return Map.of();
            }
            try {
                JsonNode root = MAPPER.readTree(Files.readString(triageFile, StandardCharsets.UTF_8));
                JsonNode items = root.path("items");
                if (!items.isObject()) {
                    return Map.of();
                }
                Map<String, TriageRecord> out = new LinkedHashMap<>();
                var fields = items.fields();
                while (fields.hasNext()) {
                    var entry = fields.next();
                    try {
                        TriageRecord rec = MAPPER.treeToValue(entry.getValue(), TriageRecord.class);
                        if (rec != null && rec.itemId() != null) {
                            out.put(rec.itemId(), rec);
                        }
                    } catch (Exception ignored) {
                    }
                }
                return out;
            } catch (Exception ignored) {
                return Map.of();
            }
        }
    }

    public TriageRecord setTriage(String itemId, TriageState state, long snoozeUntilMs) throws IOException {
        if (itemId == null || itemId.isBlank()) {
            throw new IllegalArgumentException("itemId is required");
        }
        TriageState effectiveState = state != null ? state : TriageState.READ;
        synchronized (lock) {
            Map<String, TriageRecord> map = new LinkedHashMap<>(loadTriageMap());
            TriageRecord rec = new TriageRecord(
                    itemId.trim(),
                    effectiveState,
                    System.currentTimeMillis(),
                    effectiveState == TriageState.SNOOZED ? snoozeUntilMs : 0L
            );
            map.put(rec.itemId(), rec);
            writeTriageMap(map);
            return rec;
        }
    }

    public void appendAlert(KourierAlert alert) throws IOException {
        if (alert == null) return;
        synchronized (lock) {
            Files.createDirectories(kourierDir);
            Files.writeString(alertsFile, MAPPER.writeValueAsString(alert) + "\n",
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            trimAlertsIfNeeded();
        }
    }

    public List<KourierAlert> listAlerts(int limit) {
        synchronized (lock) {
            if (!Files.isRegularFile(alertsFile)) {
                return List.of();
            }
            List<KourierAlert> all = new ArrayList<>();
            try {
                for (String line : Files.readAllLines(alertsFile, StandardCharsets.UTF_8)) {
                    if (line == null || line.isBlank()) continue;
                    try {
                        all.add(MAPPER.readValue(line, KourierAlert.class));
                    } catch (Exception ignored) {
                    }
                }
            } catch (IOException ignored) {
                return List.of();
            }
            all.sort(Comparator.comparingLong(KourierAlert::timestampMs).reversed());
            int cap = limit <= 0 ? 100 : Math.min(limit, MAX_ALERTS);
            return all.size() > cap ? new ArrayList<>(all.subList(0, cap)) : all;
        }
    }

    private void trimAlertsIfNeeded() {
        try {
            List<String> lines = Files.readAllLines(alertsFile, StandardCharsets.UTF_8);
            if (lines.size() > MAX_ALERTS + 50) {
                List<String> tail = lines.subList(lines.size() - MAX_ALERTS, lines.size());
                writeAtomic(alertsFile, String.join("\n", tail) + "\n");
            }
        } catch (IOException ignored) {
        }
    }

    private void writeTriageMap(Map<String, TriageRecord> map) throws IOException {
        Files.createDirectories(kourierDir);
        ObjectNode root = MAPPER.createObjectNode();
        root.put("schemaVersion", 1);
        ObjectNode items = root.putObject("items");
        for (Map.Entry<String, TriageRecord> e : map.entrySet()) {
            items.set(e.getKey(), MAPPER.valueToTree(e.getValue()));
        }
        writeAtomic(triageFile, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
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
}
