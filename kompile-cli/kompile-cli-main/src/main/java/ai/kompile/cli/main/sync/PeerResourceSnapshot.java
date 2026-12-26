/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.registry.KompileHomeIdentity;
import ai.kompile.cli.main.chat.harness.eval.BuiltinEvalService;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.models.LocalModelManagerService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.management.OperatingSystemMXBean;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Passive, read-only snapshot of a peer's compute capacity, current utilization, active workloads,
 * and available local models for peer-based task scheduling.
 *
 * <p>Never initializes ND4J, loads weights, or mutates host state.</p>
 */
public final class PeerResourceSnapshot {

    public record GpuInfo(
            int index,
            String name,
            long totalVramMb,
            long usedVramMb,
            long freeVramMb,
            int utilizationPct
    ) { }

    public record Snapshot(
            String peer,
            String hostname,
            String homeId,
            String osName,
            String osArch,
            String platform,
            String backendProfile,
            boolean online,
            boolean allowModels,
            boolean allowEvals,
            boolean allowHostControl,
            int cpuCores,
            double cpuLoad,          // [0.0, 1.0] or -1 if unavailable
            double loadAverage1m,    // or -1 if unavailable
            long ramTotalMb,
            long ramFreeMb,
            List<GpuInfo> gpus,
            long totalVramMb,
            long freeVramMb,
            int activeAgents,
            int runningEvalJobs,
            List<String> runningModels,
            List<String> installedModels,
            double availabilityScore, // [0.0, 1.0]
            String status,            // idle | available | busy | saturated | offline
            String sampledAt,
            String error
    ) {
        public boolean hasModel(String modelId) {
            if (modelId == null || modelId.isBlank()) {
                return false;
            }
            for (String m : runningModels) {
                if (modelId.equalsIgnoreCase(m)) return true;
            }
            for (String m : installedModels) {
                if (modelId.equalsIgnoreCase(m)) return true;
            }
            return false;
        }

        public boolean isModelWarm(String modelId) {
            if (modelId == null || modelId.isBlank()) {
                return false;
            }
            for (String m : runningModels) {
                if (modelId.equalsIgnoreCase(m)) return true;
            }
            return false;
        }
    }

    private PeerResourceSnapshot() { }

    /** Collects a live passive resource snapshot for the local host. */
    public static Snapshot sampleLocal(
            String peerLabel,
            Path kompileHome,
            Path installRoot,
            Path workDir,
            CoordinationStateManager coordination,
            boolean allowModels,
            boolean allowEvals,
            boolean allowHostControl) {

        Path normHome = kompileHome.toAbsolutePath().normalize();
        String hostname = KompileHomeIdentity.localHostname();
        String homeId = "";
        try {
            homeId = KompileHomeIdentity.loadOrCreate(normHome).homeId();
        } catch (Exception ignored) { }

        String osName = System.getProperty("os.name", "unknown");
        String osArch = System.getProperty("os.arch", "unknown");
        String platform = "";
        String backendProfile = "";
        try {
            if (installRoot != null) {
                RemoteInstallProbe probe = RemoteInstallProbe.probeLocal(installRoot);
                platform = probe.platform();
                backendProfile = probe.effectiveBackend();
            }
        } catch (Exception ignored) { }

        int cpuCores = Math.max(1, Runtime.getRuntime().availableProcessors());
        double cpuLoad = -1.0;
        double loadAvg = -1.0;
        long ramTotalMb = 0L;
        long ramFreeMb = 0L;

        try {
            var bean = ManagementFactory.getOperatingSystemMXBean();
            loadAvg = bean.getSystemLoadAverage();
            if (bean instanceof OperatingSystemMXBean sunOs) {
                double load = sunOs.getCpuLoad();
                if (load >= 0.0 && load <= 1.0) {
                    cpuLoad = load;
                }
                long total = sunOs.getTotalMemorySize();
                long free = sunOs.getFreeMemorySize();
                if (total > 0) ramTotalMb = total / (1024L * 1024L);
                if (free >= 0) ramFreeMb = free / (1024L * 1024L);
            }
        } catch (Exception ignored) { }
        if (cpuLoad < 0.0 && loadAvg >= 0.0) {
            cpuLoad = Math.min(1.0, loadAvg / cpuCores);
        }

        List<GpuInfo> gpus = sampleNvidiaGpus();
        long totalVramMb = 0L;
        long freeVramMb = 0L;
        for (GpuInfo g : gpus) {
            totalVramMb += g.totalVramMb();
            freeVramMb += g.freeVramMb();
        }

        int activeAgents = 0;
        try {
            if (coordination != null) {
                activeAgents = coordination.queryAgents().size();
            }
        } catch (Exception ignored) { }

        int runningEvalJobs = 0;
        try {
            BuiltinEvalService evalSvc = new BuiltinEvalService(
                    workDir != null ? workDir : normHome,
                    normHome.resolve("evals").resolve("jobs"),
                    null);
            ObjectNode jobs = evalSvc.listJobs("running");
            runningEvalJobs = jobs.path("runningCount").asInt(0);
        } catch (Exception ignored) { }

        Set<String> runningModels = new LinkedHashSet<>();
        Set<String> installedModels = new LinkedHashSet<>();
        try {
            Path defaultHome = ai.kompile.cli.common.KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
            boolean probeLocalModels = normHome.equals(defaultHome)
                    || java.nio.file.Files.isDirectory(normHome.resolve("models"))
                    || java.nio.file.Files.isRegularFile(normHome.resolve("local-model-servers.json"));
            if (probeLocalModels) {
                ObjectNode status = LocalModelManagerService.status(normHome, installRoot);
                JsonNode servers = status.path("runningServers");
                if (!servers.isArray()) {
                    servers = status.path("servers");
                }
                if (servers.isArray()) {
                    for (JsonNode srv : servers) {
                        String modelId = srv.path("modelId").asText(srv.path("model").asText("")).trim();
                        if (!modelId.isEmpty() && srv.path("running").asBoolean(true)) {
                            runningModels.add(modelId);
                        }
                    }
                }
                ObjectNode list = LocalModelManagerService.list(normHome, installRoot);
                JsonNode models = list.path("models");
                if (models.isArray()) {
                    for (JsonNode m : models) {
                        String id = m.path("id").asText(m.path("modelId").asText("")).trim();
                        if (!id.isEmpty()) {
                            installedModels.add(id);
                        }
                    }
                }
            }
        } catch (Exception ignored) { }

        double availability = computeAvailabilityScore(
                true, cpuLoad, ramTotalMb, ramFreeMb, totalVramMb, freeVramMb, gpus, activeAgents, runningEvalJobs);
        String statusLabel = classifyStatus(true, availability);

        return new Snapshot(
                peerLabel == null || peerLabel.isBlank() ? "local" : peerLabel,
                hostname, homeId, osName, osArch, platform, backendProfile,
                true, allowModels, allowEvals, allowHostControl,
                cpuCores, round4(cpuLoad), round2(loadAvg),
                ramTotalMb, ramFreeMb,
                gpus, totalVramMb, freeVramMb,
                activeAgents, runningEvalJobs,
                new ArrayList<>(runningModels), new ArrayList<>(installedModels),
                round4(availability), statusLabel,
                Instant.now().toString(), null);
    }

    public static Snapshot offline(String peerName, String error) {
        return new Snapshot(
                peerName, "", "", "", "", "", "",
                false, false, false, false,
                0, -1.0, -1.0,
                0L, 0L,
                List.of(), 0L, 0L,
                0, 0,
                List.of(), List.of(),
                0.0, "offline",
                Instant.now().toString(),
                error == null ? "unreachable" : error);
    }

    public static double computeAvailabilityScore(
            boolean online,
            double cpuLoad,
            long ramTotalMb,
            long ramFreeMb,
            long totalVramMb,
            long freeVramMb,
            List<GpuInfo> gpus,
            int activeAgents,
            int runningEvalJobs) {
        if (!online) {
            return 0.0;
        }
        double cpuHeadroom = cpuLoad >= 0.0 ? Math.max(0.0, 1.0 - Math.min(1.0, cpuLoad)) : 0.75;
        double ramHeadroom = ramTotalMb > 0 ? Math.max(0.0, Math.min(1.0, (double) ramFreeMb / ramTotalMb)) : 0.70;

        double base;
        if (totalVramMb > 0) {
            double vramHeadroom = Math.max(0.0, Math.min(1.0, (double) freeVramMb / totalVramMb));
            double gpuUtilHeadroom = 1.0;
            if (gpus != null && !gpus.isEmpty()) {
                double avgUtil = gpus.stream().mapToInt(GpuInfo::utilizationPct).average().orElse(0.0) / 100.0;
                gpuUtilHeadroom = Math.max(0.0, 1.0 - Math.min(1.0, avgUtil));
            }
            base = 0.45 * vramHeadroom + 0.15 * gpuUtilHeadroom + 0.20 * ramHeadroom + 0.20 * cpuHeadroom;
        } else {
            base = 0.55 * cpuHeadroom + 0.45 * ramHeadroom;
        }

        // Penalize peers already running eval jobs or many concurrent agents
        double workloadPenalty = Math.min(0.45, runningEvalJobs * 0.15 + Math.max(0, activeAgents - 1) * 0.05);
        return Math.max(0.05, Math.min(1.0, base - workloadPenalty));
    }

    public static String classifyStatus(boolean online, double availabilityScore) {
        if (!online) return "offline";
        if (availabilityScore >= 0.75) return "idle";
        if (availabilityScore >= 0.45) return "available";
        if (availabilityScore >= 0.20) return "busy";
        return "saturated";
    }

    public static ObjectNode toJson(Snapshot s, ObjectMapper mapper) {
        ObjectNode n = mapper.createObjectNode();
        n.put("peer", s.peer());
        n.put("hostname", s.hostname());
        n.put("homeId", s.homeId());
        n.put("osName", s.osName());
        n.put("osArch", s.osArch());
        n.put("platform", s.platform());
        n.put("backendProfile", s.backendProfile());
        n.put("online", s.online());
        n.put("allowModels", s.allowModels());
        n.put("allowEvals", s.allowEvals());
        n.put("allowHostControl", s.allowHostControl());
        n.put("cpuCores", s.cpuCores());
        n.put("cpuLoad", s.cpuLoad());
        n.put("loadAverage1m", s.loadAverage1m());
        n.put("ramTotalMb", s.ramTotalMb());
        n.put("ramFreeMb", s.ramFreeMb());
        n.put("totalVramMb", s.totalVramMb());
        n.put("freeVramMb", s.freeVramMb());
        ArrayNode gpus = n.putArray("gpus");
        for (GpuInfo g : s.gpus()) {
            ObjectNode gn = gpus.addObject();
            gn.put("index", g.index());
            gn.put("name", g.name());
            gn.put("totalVramMb", g.totalVramMb());
            gn.put("usedVramMb", g.usedVramMb());
            gn.put("freeVramMb", g.freeVramMb());
            gn.put("utilizationPct", g.utilizationPct());
        }
        n.put("activeAgents", s.activeAgents());
        n.put("runningEvalJobs", s.runningEvalJobs());
        ArrayNode running = n.putArray("runningModels");
        s.runningModels().forEach(running::add);
        ArrayNode installed = n.putArray("installedModels");
        s.installedModels().forEach(installed::add);
        n.put("availabilityScore", s.availabilityScore());
        n.put("status", s.status());
        n.put("sampledAt", s.sampledAt());
        if (s.error() != null && !s.error().isBlank()) {
            n.put("error", s.error());
        }
        return n;
    }

    public static Snapshot fromJson(String peerNameOverride, JsonNode n) {
        String peer = (peerNameOverride != null && !peerNameOverride.isBlank())
                ? peerNameOverride
                : n.path("peer").asText("local");
        List<GpuInfo> gpus = new ArrayList<>();
        if (n.path("gpus").isArray()) {
            for (JsonNode g : n.path("gpus")) {
                gpus.add(new GpuInfo(
                        g.path("index").asInt(0),
                        g.path("name").asText(""),
                        g.path("totalVramMb").asLong(0L),
                        g.path("usedVramMb").asLong(0L),
                        g.path("freeVramMb").asLong(0L),
                        g.path("utilizationPct").asInt(0)));
            }
        }
        List<String> running = new ArrayList<>();
        if (n.path("runningModels").isArray()) {
            for (JsonNode m : n.path("runningModels")) {
                if (m.isTextual() && !m.asText().isBlank()) running.add(m.asText());
            }
        }
        List<String> installed = new ArrayList<>();
        if (n.path("installedModels").isArray()) {
            for (JsonNode m : n.path("installedModels")) {
                if (m.isTextual() && !m.asText().isBlank()) installed.add(m.asText());
            }
        }
        return new Snapshot(
                peer,
                n.path("hostname").asText(""),
                n.path("homeId").asText(""),
                n.path("osName").asText(""),
                n.path("osArch").asText(""),
                n.path("platform").asText(""),
                n.path("backendProfile").asText(""),
                n.path("online").asBoolean(true),
                n.path("allowModels").asBoolean(false),
                n.path("allowEvals").asBoolean(true),
                n.path("allowHostControl").asBoolean(false),
                n.path("cpuCores").asInt(0),
                n.path("cpuLoad").asDouble(-1.0),
                n.path("loadAverage1m").asDouble(-1.0),
                n.path("ramTotalMb").asLong(0L),
                n.path("ramFreeMb").asLong(0L),
                gpus,
                n.path("totalVramMb").asLong(0L),
                n.path("freeVramMb").asLong(0L),
                n.path("activeAgents").asInt(0),
                n.path("runningEvalJobs").asInt(0),
                running,
                installed,
                n.path("availabilityScore").asDouble(0.0),
                n.path("status").asText("available"),
                n.path("sampledAt").asText(Instant.now().toString()),
                n.hasNonNull("error") ? n.get("error").asText() : null);
    }

    private static List<GpuInfo> sampleNvidiaGpus() {
        List<GpuInfo> gpus = new ArrayList<>();
        Process proc = null;
        try {
            proc = new ProcessBuilder(
                    "nvidia-smi",
                    "--query-gpu=index,name,memory.total,memory.used,memory.free,utilization.gpu",
                    "--format=csv,noheader,nounits")
                    .redirectErrorStream(true)
                    .start();
            boolean done = proc.waitFor(1500, TimeUnit.MILLISECONDS);
            if (!done || proc.exitValue() != 0) {
                return gpus;
            }
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.toLowerCase(Locale.ROOT).startsWith("nvidia-smi")) {
                        continue;
                    }
                    String[] parts = trimmed.split(",");
                    if (parts.length < 6) {
                        continue;
                    }
                    int idx = parseIntSafe(parts[0], gpus.size());
                    String name = parts[1].trim();
                    long total = parseLongSafe(parts[2], 0L);
                    long used = parseLongSafe(parts[3], 0L);
                    long free = parseLongSafe(parts[4], Math.max(0L, total - used));
                    int util = parseIntSafe(parts[5], 0);
                    gpus.add(new GpuInfo(idx, name, total, used, free, util));
                }
            }
        } catch (Exception ignored) {
            // nvidia-smi unavailable on CPU-only or macOS hosts
        } finally {
            if (proc != null && proc.isAlive()) {
                proc.destroyForcibly();
            }
        }
        return gpus;
    }

    private static int parseIntSafe(String raw, int fallback) {
        try {
            return (int) Math.round(Double.parseDouble(raw.trim()));
        } catch (Exception e) {
            return fallback;
        }
    }

    private static long parseLongSafe(String raw, long fallback) {
        try {
            return Math.round(Double.parseDouble(raw.trim()));
        } catch (Exception e) {
            return fallback;
        }
    }

    private static double round4(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return -1.0;
        return Math.round(v * 10_000.0) / 10_000.0;
    }

    private static double round2(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return -1.0;
        return Math.round(v * 100.0) / 100.0;
    }
}
