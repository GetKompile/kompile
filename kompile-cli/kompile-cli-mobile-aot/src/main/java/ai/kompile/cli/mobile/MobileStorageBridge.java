/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.mobile;

import ai.kompile.cli.common.gc.GcConfig;
import ai.kompile.cli.common.gc.GcFiles;
import ai.kompile.cli.common.gc.GcOptions;
import ai.kompile.cli.common.gc.GcReport;
import ai.kompile.cli.common.gc.GcResult;
import ai.kompile.cli.common.gc.GcService;
import ai.kompile.cli.common.gc.GcTarget;
import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.tools.GcTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Pure-Java mobile bridge for Web Harness Storage &amp; Disk Space:
 * subsystem disk breakdown, largest-first directory browser confined to {@code kompileHome},
 * {@code kompile gc} / {@code /gc} dry-run and execution, cache/tmp cleanup, session pin/restore/tmp
 * cleanup, and GC/log retention settings.
 */
final class MobileStorageBridge {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final List<String> SUBSYSTEM_DIRS = List.of(
            "conversations", "logs", "memory", "skills", "roles", "cache", "tmp", "peer", "channels", "config");

    private final Path kompileHome;
    private final Path workDir;

    MobileStorageBridge(Path kompileHome, Path workDir) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.workDir = workDir.toAbsolutePath().normalize();
    }

    ObjectNode overview() throws IOException {
        ObjectNode out = ok();
        out.put("kompileHome", kompileHome.toString());
        long totalBytes = Files.exists(kompileHome) ? GcFiles.size(kompileHome) : 0L;
        out.put("totalBytes", totalBytes);
        out.put("totalFormatted", GcReport.formatBytes(totalBytes));

        ArrayNode subsystems = out.putArray("subsystems");
        long accounted = 0L;
        for (String name : SUBSYSTEM_DIRS) {
            Path dir = kompileHome.resolve(name);
            long size = Files.exists(dir) ? GcFiles.size(dir) : 0L;
            accounted += size;
            ObjectNode s = subsystems.addObject();
            s.put("name", name);
            s.put("path", dir.toString());
            s.put("bytes", size);
            s.put("formatted", GcReport.formatBytes(size));
            s.put("exists", Files.exists(dir));
        }
        long other = Math.max(0L, totalBytes - accounted);
        if (other > 0L) {
            subsystems.addObject()
                    .put("name", "other")
                    .put("path", kompileHome.toString())
                    .put("bytes", other)
                    .put("formatted", GcReport.formatBytes(other))
                    .put("exists", true);
        }

        // GC targets preview
        GcConfig cfg = GcConfig.load(kompileHome.resolve("gc-config.json").toFile());
        GcOptions opts = cfg.toOptions(kompileHome, workDir);
        GcService svc = GcService.withDefaultTargets();
        GcReport report = svc.report(opts);
        ArrayNode targets = out.putArray("gcTargets");
        for (GcTarget t : svc.targets()) {
            GcResult r = report.results().stream()
                    .filter(res -> t.id().equals(res.targetId()))
                    .findFirst()
                    .orElse(null);
            ObjectNode n = targets.addObject();
            n.put("id", t.id());
            n.put("description", t.description());
            n.put("reversible", t.reversible());
            n.put("defaultSelected", t.defaultSelected());
            n.put("scannedBytes", r != null ? r.scannedBytes() : 0L);
            n.put("scannedFormatted", GcReport.formatBytes(r != null ? r.scannedBytes() : 0L));
            n.put("reclaimableBytes", r != null ? r.reclaimedBytes() : 0L);
            n.put("reclaimableFormatted", GcReport.formatBytes(r != null ? r.reclaimedBytes() : 0L));
            n.put("items", r != null ? r.items() : 0);
        }

        // Trash / archived conversations
        Path trashDir = kompileHome.resolve("conversations").resolve(".trash");
        ArrayNode trash = out.putArray("archivedSessions");
        if (Files.isDirectory(trashDir)) {
            try (Stream<Path> s = Files.list(trashDir)) {
                s.sorted().forEach(p -> {
                    try {
                        long sz = GcFiles.size(p);
                        trash.addObject()
                                .put("name", p.getFileName().toString())
                                .put("bytes", sz)
                                .put("formatted", GcReport.formatBytes(sz));
                    } catch (IOException ignored) {
                    }
                });
            }
        }
        return out;
    }

    ObjectNode browse(JsonNode params) throws IOException {
        String rel = params.path("path").asText("").trim();
        int limit = Math.max(1, Math.min(params.path("limit").asInt(100), 500));
        Path target = rel.isEmpty() ? kompileHome : kompileHome.resolve(rel).toAbsolutePath().normalize();
        if (!target.startsWith(kompileHome)) {
            return errorNode("Path escapes Kompile storage root.");
        }
        if (!Files.isDirectory(target)) {
            return errorNode("Directory not found: " + rel);
        }
        List<Map.Entry<Path, Long>> entries = new ArrayList<>();
        try (Stream<Path> stream = Files.list(target)) {
            stream.forEach(p -> {
                try {
                    long sz = Files.isSymbolicLink(p) ? 0L : GcFiles.size(p);
                    entries.add(Map.entry(p, sz));
                } catch (IOException ignored) {
                }
            });
        }
        entries.sort(Comparator.<Map.Entry<Path, Long>>comparingLong(Map.Entry::getValue).reversed());

        ObjectNode out = ok();
        out.put("path", kompileHome.relativize(target).toString());
        out.put("absolutePath", target.toString());
        ArrayNode arr = out.putArray("entries");
        int count = 0;
        for (Map.Entry<Path, Long> e : entries) {
            if (count++ >= limit) break;
            Path p = e.getKey();
            ObjectNode item = arr.addObject();
            item.put("name", p.getFileName().toString());
            item.put("relativePath", kompileHome.relativize(p).toString());
            item.put("directory", Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS));
            item.put("bytes", e.getValue());
            item.put("formatted", GcReport.formatBytes(e.getValue()));
        }
        return out;
    }

    ObjectNode runGc(JsonNode params, ToolContext context) {
        try {
            GcTool tool = new GcTool(MAPPER);
            ObjectNode toolParams = MAPPER.createObjectNode();
            String action = params.path("action").asText("report").trim();
            toolParams.put("action", action);
            if (params.has("apply")) toolParams.put("apply", params.path("apply").asBoolean(false));
            if (params.has("targets") && params.get("targets").isArray()) {
                toolParams.set("targets", params.get("targets").deepCopy());
            }
            if (params.has("sessionId") && !params.path("sessionId").asText("").isBlank()) {
                toolParams.put("session_id", params.path("sessionId").asText(""));
            }
            ToolResult res = tool.execute(toolParams, context);
            ObjectNode out = ok();
            out.put("action", action);
            out.put("apply", params.path("apply").asBoolean(false));
            out.put("output", res.getOutput() != null ? res.getOutput() : "");
            out.put("isError", res.isError());
            if (res.isError()) {
                out.put("ok", false);
                out.put("error", res.getOutput() != null ? res.getOutput() : "GC failed");
            }
            return out;
        } catch (Exception e) {
            return errorNode("GC failed: " + e.getMessage());
        }
    }

    ObjectNode getGcConfig() {
        GcConfig cfg = GcConfig.load(kompileHome.resolve("gc-config.json").toFile());
        ObjectNode out = ok();
        out.set("gcConfig", MAPPER.valueToTree(cfg));
        out.set("logRetention", readJsonOrDefault(kompileHome.resolve("log-retention.json")));
        return out;
    }

    ObjectNode saveGcConfig(JsonNode params) throws IOException {
        Path file = kompileHome.resolve("gc-config.json");
        GcConfig current = GcConfig.load(file.toFile());
        ObjectNode merged = MAPPER.valueToTree(current);
        JsonNode patch = params.has("gcConfig") && params.get("gcConfig").isObject() ? params.get("gcConfig") : params;
        if (patch.isObject()) {
            var it = patch.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                if (!"ok".equals(e.getKey())) {
                    merged.set(e.getKey(), e.getValue().deepCopy());
                }
            }
        }
        GcConfig updated = MAPPER.treeToValue(merged, GcConfig.class);
        updated.save(file.toFile());
        return getGcConfig();
    }

    ObjectNode saveLogRetention(JsonNode params) throws IOException {
        Path file = kompileHome.resolve("log-retention.json");
        ObjectNode current = readJsonOrDefault(file);
        JsonNode patch = params.has("logRetention") && params.get("logRetention").isObject()
                ? params.get("logRetention")
                : params;
        if (patch.isObject()) {
            var it = patch.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                if (!"ok".equals(e.getKey())) {
                    current.set(e.getKey(), e.getValue().deepCopy());
                }
            }
        }
        writeJsonAtomic(file, current);
        return getGcConfig();
    }

    ObjectNode clearCachesOrTmp(boolean tmpOnly) throws IOException {
        Path target = kompileHome.resolve(tmpOnly ? "tmp" : "cache");
        long before = Files.exists(target) ? GcFiles.size(target) : 0L;
        if (Files.isDirectory(target)) {
            try (Stream<Path> s = Files.list(target)) {
                s.forEach(SessionTmpPaths::deleteRecursivelyQuietly);
            }
        }
        long after = Files.exists(target) ? GcFiles.size(target) : 0L;
        long reclaimed = Math.max(0L, before - after);
        return ok()
                .put("target", tmpOnly ? "tmp" : "cache")
                .put("reclaimedBytes", reclaimed)
                .put("reclaimedFormatted", GcReport.formatBytes(reclaimed));
    }

    ObjectNode clearSessionTmp(JsonNode params) throws IOException {
        String sid = params.path("sessionId").asText("").trim();
        if (sid.isEmpty()) {
            return errorNode("sessionId is required.");
        }
        Path tmp = SessionTmpPaths.sessionTmpRoot(sid, kompileHome.resolve("conversations"));
        long before = Files.exists(tmp) ? GcFiles.size(tmp) : 0L;
        SessionTmpPaths.deleteRecursivelyQuietly(tmp);
        return ok()
                .put("sessionId", sid)
                .put("reclaimedBytes", before)
                .put("reclaimedFormatted", GcReport.formatBytes(before));
    }

    private static ObjectNode readJsonOrDefault(Path file) {
        if (Files.isRegularFile(file)) {
            try {
                JsonNode n = MAPPER.readTree(file.toFile());
                if (n instanceof ObjectNode obj) return obj;
            } catch (Exception ignored) {
            }
        }
        return MAPPER.createObjectNode();
    }

    private static void writeJsonAtomic(Path target, ObjectNode root) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.getParent(), "storage-cfg-", ".tmp");
        try {
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), root);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static ObjectNode ok() {
        return MAPPER.createObjectNode().put("ok", true);
    }

    private static ObjectNode errorNode(String msg) {
        return MAPPER.createObjectNode().put("ok", false).put("error", msg == null ? "Unknown error" : msg);
    }
}
