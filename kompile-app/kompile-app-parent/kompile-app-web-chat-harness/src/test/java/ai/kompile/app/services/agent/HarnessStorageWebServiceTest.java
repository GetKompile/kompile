/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.agent;

import ai.kompile.cli.common.gc.GcConfig;
import ai.kompile.cli.common.logs.LogRetentionConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HarnessStorageWebServiceTest {

    @TempDir
    Path tempDir;

    private Path createHome() throws IOException {
        Path home = Files.createDirectories(tempDir.resolve("kompile-home"));
        // Models
        Path models = Files.createDirectories(home.resolve("models/qwen"));
        Files.writeString(models.resolve("weights.bin"), "m".repeat(4096));
        // Cache
        Path dspCache = Files.createDirectories(home.resolve("cache/dsp"));
        Files.writeString(dspCache.resolve("plan.bin"), "c".repeat(2048));
        // Conversations (hot + scratch + old)
        Path conv = Files.createDirectories(home.resolve("conversations"));
        Files.writeString(conv.resolve("sess-active.txt"), "[title] Active Chat\nhello world\n");
        Path activeScratch = Files.createDirectories(conv.resolve("sess-active/tmp"));
        Files.writeString(activeScratch.resolve("scratch.txt"), "s".repeat(1024));

        Files.writeString(conv.resolve("sess-old.txt"), "[title] Old Chat\n" + "o".repeat(3072));
        Path oldToolResults = Files.createDirectories(conv.resolve("sess-old/tool-results"));
        Files.writeString(oldToolResults.resolve("001.txt"), "r".repeat(6000));
        FileTime fortyDaysAgo = FileTime.from(Instant.now().minus(Duration.ofDays(40)));
        Files.setLastModifiedTime(conv.resolve("sess-old.txt"), fortyDaysAgo);
        Files.setLastModifiedTime(oldToolResults.resolve("001.txt"), fortyDaysAgo);
        Files.setLastModifiedTime(oldToolResults, fortyDaysAgo);
        Files.setLastModifiedTime(conv.resolve("sess-old"), fortyDaysAgo);

        // Stale temp file & orphaned web attachment dir
        Path tmp = Files.createDirectories(home.resolve("tmp"));
        Path staleTmp = tmp.resolve("old-scratch.dat");
        Files.writeString(staleTmp, "t".repeat(1500));
        FileTime threeDaysAgo = FileTime.from(Instant.now().minus(Duration.ofDays(3)));
        Files.setLastModifiedTime(staleTmp, threeDaysAgo);

        Path runDir = Files.createDirectories(home.resolve("run"));
        Path orphanAttach = Files.createDirectories(runDir.resolve("web-chat-attachment-orphan"));
        Files.writeString(orphanAttach.resolve("img.bin"), "a".repeat(800));
        Files.setLastModifiedTime(orphanAttach.resolve("img.bin"), threeDaysAgo);
        Files.setLastModifiedTime(orphanAttach, threeDaysAgo);

        // Search index DB
        Files.writeString(conv.resolve(".search-index.db"), "i".repeat(512));
        return home;
    }

    @Test
    void overviewReportsDistinctHomeBreakdownCacheTargetsHotSessionsAndConfigs() throws Exception {
        Path home = createHome();
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Files.createDirectories(project.resolve(".kompile/memory"));
        Files.writeString(project.resolve(".kompile/memory/MEMORY.md"), "# Project Memory\n");

        HarnessStorageWebService service = new HarnessStorageWebService(home);
        ObjectNode overview = service.overview(project.toString());

        assertTrue(overview.path("ok").asBoolean());
        assertEquals(home.toString(), overview.path("kompileHome").asText());
        assertEquals(project.toString(), overview.path("workingDirectory").asText());
        assertTrue(overview.path("filesystem").path("available").asBoolean());

        // Categories sum cleanly to exact kompileHomeBytes (zero double-counting!)
        long homeBytes = overview.path("kompileHomeBytes").asLong();
        assertTrue(homeBytes > 10_000, "expected real byte total under home");
        long catSum = 0;
        for (JsonNode cat : overview.path("categories")) {
            catSum += cat.path("bytes").asLong();
        }
        assertEquals(homeBytes, catSum, "system aspect categories must partition ~/.kompile without double-counting");
        assertTrue(overview.path("projectKompileBytes").asLong() > 0);

        // Cache breakdown includes dsp
        assertEquals(1, overview.path("cacheBreakdown").size());
        assertEquals("dsp", overview.path("cacheBreakdown").get(0).path("name").asText());

        // Hot sessions include titles and scratch size
        assertTrue(overview.path("hotSessions").size() >= 2);
        boolean foundActive = false;
        for (JsonNode s : overview.path("hotSessions")) {
            if ("sess-active".equals(s.path("sessionId").asText())) {
                foundActive = true;
                assertEquals("Active Chat", s.path("title").asText());
                assertEquals(1024L, s.path("scratchBytes").asLong());
                assertFalse(s.path("pinned").asBoolean());
            }
        }
        assertTrue(foundActive, "expected sess-active in hotSessions");

        // Scratch listing
        assertEquals(1, overview.path("sessionScratch").size());
        assertEquals("sess-active", overview.path("sessionScratch").get(0).path("sessionId").asText());

        // Targets include both core and CLI-delegated targets
        List<String> targetIds = new ArrayList<>();
        for (JsonNode t : overview.path("targets")) {
            targetIds.add(t.path("id").asText());
        }
        assertTrue(targetIds.containsAll(List.of("chats", "trash", "journals", "logs", "temp",
                "session-tmp", "process-output", "aux-state", "compress", "models", "cache",
                "search-index", "memory", "drafts")));

        // Configs present
        assertEquals(GcConfig.DEFAULT_CHAT_MAX_AGE_DAYS, overview.path("config").path("chatMaxAgeDays").asLong());
        assertEquals(30L, overview.path("logRetention").path("maxAgeDays").asLong());
    }

    @Test
    void browseSortsLargestFirstInfersTargetsAndRejectsTraversal() throws Exception {
        Path home = createHome();
        HarnessStorageWebService service = new HarnessStorageWebService(home);

        ObjectNode root = service.browse("kompile-home", "", null);
        assertTrue(root.path("ok").asBoolean());
        assertTrue(root.path("totalBytes").asLong() > 0);
        assertTrue(root.path("entries").size() >= 4);
        long prev = Long.MAX_VALUE;
        for (JsonNode entry : root.path("entries")) {
            long sz = entry.path("sizeBytes").asLong();
            assertTrue(sz <= prev, "browse entries must be sorted largest-first");
            prev = sz;
        }

        ObjectNode convBrowse = service.browse("kompile-home", "conversations", null);
        assertEquals(2, convBrowse.path("breadcrumbs").size());
        boolean sawActiveDir = false;
        for (JsonNode entry : convBrowse.path("entries")) {
            if ("sess-active".equals(entry.path("name").asText())) {
                sawActiveDir = true;
                assertEquals("sess-active", entry.path("sessionId").asText());
                assertTrue(entry.path("canClearScratch").asBoolean());
            }
        }
        assertTrue(sawActiveDir);

        assertThrows(IllegalArgumentException.class,
                () -> service.browse("kompile-home", "../etc", null));
        assertThrows(IllegalArgumentException.class,
                () -> service.browse("unknown-root", "", null));
        assertThrows(IllegalArgumentException.class,
                () -> service.browse("project-kompile", "", null));
    }

    @Test
    void executeGcHandlesDryRunIrreversibleGuardApplyRestorePinAndCliDelegation() throws Exception {
        Path home = createHome();
        List<List<String>> capturedCli = new ArrayList<>();
        HarnessStorageWebService service = new HarnessStorageWebService(home, (args, workDir) -> {
            capturedCli.add(List.copyOf(args));
            return new HarnessStorageWebService.CliGcOutcome(0, "search-index compacted\n");
        });

        // Dry run report never deletes anything
        ObjectNode report = service.executeGc("report", List.of(), true, false, null, null, null, null);
        assertTrue(report.path("ok").asBoolean());
        assertTrue(report.path("dryRun").asBoolean());
        assertFalse(report.path("applied").asBoolean());
        assertTrue(Files.exists(home.resolve("conversations/sess-old.txt")));

        // Irreversible target without confirmation is rejected
        assertThrows(IllegalArgumentException.class, () ->
                service.executeGc("run", List.of("temp"), true, false, null, null, null, null));

        // Confirmed temp cleanup removes stale temp + orphaned web-chat-attachment dir
        ObjectNode tempApplied = service.executeGc("run", List.of("temp"), true, true, null, null, null, null);
        assertTrue(tempApplied.path("ok").asBoolean());
        assertTrue(tempApplied.path("applied").asBoolean());
        assertTrue(tempApplied.path("totalReclaimedBytes").asLong() >= 2300);
        assertFalse(Files.exists(home.resolve("tmp/old-scratch.dat")));
        assertFalse(Files.exists(home.resolve("run/web-chat-attachment-orphan")));

        // Reversible chats archive works without confirmIrreversible
        ObjectNode chatsApplied = service.executeGc("chats", List.of(), true, false, 30L, null, null, null);
        assertTrue(chatsApplied.path("ok").asBoolean());
        assertFalse(Files.exists(home.resolve("conversations/sess-old.txt")));

        // Overview now lists sess-old in archivedSessions and restore brings it back
        ObjectNode afterArchive = service.overview(null);
        assertEquals(1, afterArchive.path("archivedSessions").size());
        assertEquals("sess-old", afterArchive.path("archivedSessions").get(0).path("sessionId").asText());

        ObjectNode restored = service.restoreSession("sess-old");
        assertTrue(restored.path("restored").asBoolean());
        assertTrue(Files.exists(home.resolve("conversations/sess-old.txt")));

        // Pin & unpin
        assertTrue(service.pinSession("sess-old", true).path("pinned").asBoolean());
        assertTrue(Files.exists(home.resolve("conversations/sess-old.pinned")));
        assertFalse(service.pinSession("sess-old", false).path("pinned").asBoolean());
        assertFalse(Files.exists(home.resolve("conversations/sess-old.pinned")));

        // Clear explicit session scratch
        ObjectNode scratchCleared = service.cleanSessionTmp("sess-active");
        assertTrue(scratchCleared.path("ok").asBoolean());
        assertEquals(1024L, scratchCleared.path("reclaimedBytes").asLong());
        assertFalse(Files.exists(home.resolve("conversations/sess-active/tmp")));

        // CLI-delegated target invokes runner with expected args
        ObjectNode searchIdx = service.executeGc("run", List.of("search-index"), true, false, null, null, null, null);
        assertTrue(searchIdx.path("ok").asBoolean());
        assertEquals(1, capturedCli.size());
        assertEquals(List.of("gc", "run", "search-index", "--yes"), capturedCli.get(0));
    }

    @Test
    void webPurgeNeverDeletesArchivedConversationsByDefault() throws Exception {
        Path home = createHome();
        List<List<String>> capturedCli = new ArrayList<>();
        HarnessStorageWebService service = new HarnessStorageWebService(home, (args, cwd) -> {
            capturedCli.add(args);
            return new HarnessStorageWebService.CliGcOutcome(0, "search-index ok\n");
        });

        // Archive sess-old into .trash/ and backdate retiredAt past 7-day grace
        service.executeGc("chats", List.of(), true, false, 30L, null, null, null);
        Path archiveDir = home.resolve("conversations").resolve(
                Files.readString(home.resolve("conversations/.retired/sess-old")).strip());
        Path manifestPath = archiveDir.resolve("manifest.json");
        ObjectNode manifest = (ObjectNode) ai.kompile.cli.common.util.JsonUtils.standardMapper()
                .readTree(manifestPath.toFile());
        manifest.put("retiredAt", java.time.Instant.now().minus(java.time.Duration.ofDays(10)).toEpochMilli());
        ai.kompile.cli.common.util.JsonUtils.standardMapper().writeValue(manifestPath.toFile(), manifest);

        // Default purge runs journals + search-index and leaves .trash/ untouched
        ObjectNode purged = service.executeGc("purge", List.of(), true, true, null, 7L, null, null);
        assertTrue(purged.path("ok").asBoolean());
        assertTrue(Files.exists(archiveDir), "default web purge must NOT delete archived conversations");
        assertTrue(capturedCli.stream().anyMatch(args -> args.contains("search-index")));

        // Even naming trash directly compresses without permanently deleting conversations
        ObjectNode trashRun = service.executeGc("purge", List.of("trash"), true, true, null, 7L, null, null);
        assertTrue(trashRun.path("ok").asBoolean());
        assertTrue(Files.exists(archiveDir), "web trash target must preserve archived conversations");
    }

    @Test
    void updateConfigAndLogRetentionValidateAndPersist() throws Exception {
        Path home = createHome();
        HarnessStorageWebService service = new HarnessStorageWebService(home);

        ObjectNode updatedGc = service.updateConfig(
                14L, 512L, 25, 10L, 3L, 5L, 20L, 4, 3, false, false);
        assertTrue(updatedGc.path("ok").asBoolean());
        assertEquals(14L, updatedGc.path("config").path("chatMaxAgeDays").asLong());
        assertEquals(10L, updatedGc.path("config").path("trashGraceDays").asLong());
        assertFalse(updatedGc.path("config").path("autoArchiveAtStartup").asBoolean());

        GcConfig reloadedGc = GcConfig.load(home.resolve("config/gc-config.json").toFile());
        assertEquals(14L, reloadedGc.chatMaxAgeDays);
        assertEquals(512L, reloadedGc.chatMaxTotalMb);

        ObjectNode resetGc = service.updateConfig(
                null, null, null, null, null, null, null, null, null, null, true);
        assertEquals(GcConfig.DEFAULT_CHAT_MAX_AGE_DAYS, resetGc.path("config").path("chatMaxAgeDays").asLong());

        assertThrows(IllegalArgumentException.class, () ->
                service.updateConfig(null, null, null, 0L, null, null, null, null, null, null, false));

        ObjectNode updatedLogs = service.updateLogRetention(15L, 1024L, 50, false, 60L, false);
        assertTrue(updatedLogs.path("ok").asBoolean());
        assertEquals(15L, updatedLogs.path("logRetention").path("maxAgeDays").asLong());
        assertFalse(updatedLogs.path("logRetention").path("archiveEnabled").asBoolean());

        LogRetentionConfig reloadedLogs = LogRetentionConfig.load(home.resolve("config/log-retention.json").toFile());
        assertEquals(15L, reloadedLogs.maxAgeDays);
        assertEquals(60L, reloadedLogs.coldRetentionDays);
    }

    @Test
    void surfacesManagedAndExternalCachesTmpSummaryAndSupportsConfirmedClearing() throws Exception {
        Path home = createHome();
        Path userHome = Files.createDirectories(tempDir.resolve("user-home"));
        Path osTmp = Files.createDirectories(tempDir.resolve("os-tmp"));
        Path project = Files.createDirectories(tempDir.resolve("proj"));

        // Nested vulkan cache + agent-state
        Path vulkanPipe = Files.createDirectories(home.resolve("cache/vulkan/pipeline_cache"));
        Files.writeString(vulkanPipe.resolve("pipe.bin"), "p".repeat(5000));
        Path vulkanSpirv = Files.createDirectories(home.resolve("cache/vulkan/spirv_cache"));
        Files.writeString(vulkanSpirv.resolve("s.spv"), "v".repeat(1200));
        Path diffIdx = Files.createDirectories(home.resolve("agent-state/diff-index"));
        Files.writeString(diffIdx.resolve("idx.db"), "d".repeat(3000));

        // External caches under userHome + project javacpp
        Path ovCache = Files.createDirectories(userHome.resolve(".nd4j/openvino_cache"));
        Files.writeString(ovCache.resolve("m.blob"), "o".repeat(4000));
        Path javacpp = Files.createDirectories(userHome.resolve(".javacpp/cache"));
        Files.writeString(javacpp.resolve("lib.so"), "j".repeat(2000));
        Path projJavaCpp = Files.createDirectories(project.resolve(".kompile/javacpp"));
        Files.writeString(projJavaCpp.resolve("p.so"), "x".repeat(900));

        // OS tmp Kompile leftovers
        Path sysLeftover = Files.createDirectories(osTmp.resolve("serving-subprocess-javacpp-123"));
        Files.writeString(sysLeftover.resolve("lib.so"), "t".repeat(700));
        Files.writeString(osTmp.resolve("unrelated.tmp"), "u".repeat(500));

        HarnessStorageWebService service = new HarnessStorageWebService(home, userHome, osTmp, null);
        ObjectNode overview = service.overview(project.toString());

        // Tmp summary combines shared tmp + session scratch + run + system tmp leftovers
        JsonNode tmpSummary = overview.path("tmpSummary");
        assertEquals(1024L, tmpSummary.path("sessionScratchBytes").asLong());
        assertEquals(1, tmpSummary.path("sessionScratchCount").asInt());
        assertEquals(1500L, tmpSummary.path("sharedTmpBytes").asLong());
        assertEquals(700L, tmpSummary.path("systemTmpBytes").asLong());
        assertEquals(1, tmpSummary.path("systemTmpEntries").size());
        assertTrue(tmpSummary.path("totalBytes").asLong() >= 4024L);

        // Managed caches include kompile-cache (with 2-level children), external, and project
        assertEquals(6000L, overview.path("externalCachesTotalBytes").asLong());
        assertTrue(overview.path("managedCachesTotalBytes").asLong() >= 15_148L);
        boolean sawVulkan = false;
        boolean sawNd4j = false;
        for (JsonNode c : overview.path("managedCaches")) {
            if ("cache:vulkan".equals(c.path("id").asText())) {
                sawVulkan = true;
                assertEquals(6200L, c.path("sizeBytes").asLong());
                assertEquals("pipeline_cache", c.path("children").get(0).path("name").asText());
            }
            if ("ext:nd4j".equals(c.path("id").asText())) {
                sawNd4j = true;
                assertEquals("external", c.path("scope").asText());
                assertEquals(4000L, c.path("sizeBytes").asLong());
                assertEquals("openvino_cache", c.path("children").get(0).path("name").asText());
            }
        }
        assertTrue(sawVulkan, "expected cache:vulkan in managedCaches");
        assertTrue(sawNd4j, "expected ext:nd4j in managedCaches");

        // External cache is browsable cleanly
        ObjectNode extBrowse = service.browse("ext:nd4j", "", project.toString());
        assertTrue(extBrowse.path("ok").asBoolean());
        assertEquals("~/.nd4j", extBrowse.path("breadcrumbs").get(0).path("label").asText());
        assertEquals("openvino_cache", extBrowse.path("entries").get(0).path("name").asText());

        // Clearing requires confirmation and rejects path traversal
        assertThrows(IllegalArgumentException.class, () ->
                service.clearCache("cache:vulkan", "pipeline_cache", false, project.toString()));
        assertThrows(IllegalArgumentException.class, () ->
                service.clearCache("cache:vulkan", "../dsp", true, project.toString()));

        // Clearing single subdir only removes that subdir
        ObjectNode clearedSub = service.clearCache("cache:vulkan", "pipeline_cache", true, project.toString());
        assertTrue(clearedSub.path("ok").asBoolean());
        assertEquals(5000L, clearedSub.path("reclaimedBytes").asLong());
        assertFalse(Files.exists(vulkanPipe));
        assertTrue(Files.exists(vulkanSpirv.resolve("s.spv")));

        // Clearing external cache removes its contents
        ObjectNode clearedExt = service.clearCache("ext:nd4j", null, true, project.toString());
        assertTrue(clearedExt.path("ok").asBoolean());
        assertEquals(4000L, clearedExt.path("reclaimedBytes").asLong());
        assertFalse(Files.exists(ovCache));

        // Clearing OS tmp removes only Kompile leftovers, leaving unrelated files intact
        assertThrows(IllegalArgumentException.class, () -> service.clearSystemTmp(false));
        ObjectNode clearedSys = service.clearSystemTmp(true);
        assertTrue(clearedSys.path("ok").asBoolean());
        assertEquals(700L, clearedSys.path("reclaimedBytes").asLong());
        assertFalse(Files.exists(sysLeftover));
        assertTrue(Files.exists(osTmp.resolve("unrelated.tmp")));
    }

    @Test
    void overviewIncludesManagedHarnessesUnderModelsRuntimeAndNeverDeletesThemInGc() throws Exception {
        Path home = createHome();
        Path geminiDir = Files.createDirectories(home.resolve("harnesses/gemini-cli/lib"));
        Files.writeString(geminiDir.resolve("bundle.js"), "g".repeat(9000));
        Files.writeString(home.resolve("harnesses/gemini-cli/.kompile-managed.json"),
                "{\"name\":\"gemini-cli\",\"displayName\":\"Gemini\",\"command\":\"gemini\",\"version\":\"0.5.0\"}");
        Path codexDir = Files.createDirectories(home.resolve("harnesses/codex-cli/bin"));
        Files.writeString(codexDir.resolve("codex"), "c".repeat(3000));

        HarnessStorageWebService service = new HarnessStorageWebService(home);
        ObjectNode overview = service.overview(null);
        assertTrue(overview.path("ok").asBoolean());
        assertTrue(overview.path("managedHarnessesTotalBytes").asLong() >= 12000L);
        assertEquals(2, overview.path("managedHarnesses").size());
        assertEquals("gemini-cli", overview.path("managedHarnesses").get(0).path("name").asText());
        assertEquals("Gemini", overview.path("managedHarnesses").get(0).path("displayName").asText());
        assertEquals("0.5.0", overview.path("managedHarnesses").get(0).path("version").asText());

        boolean harnessesInModelsRuntime = false;
        for (JsonNode cat : overview.path("categories")) {
            if ("models-runtime".equals(cat.path("id").asText())) {
                for (JsonNode top : cat.path("topEntries")) {
                    if ("harnesses".equals(top.path("name").asText())) {
                        harnessesInModelsRuntime = true;
                        assertEquals("harnesses", top.path("gcTargetId").asText());
                    }
                }
            }
        }
        assertTrue(harnessesInModelsRuntime, "harnesses directory must be grouped under models-runtime category");

        boolean sawHarnessesTarget = false;
        for (JsonNode t : overview.path("targets")) {
            if ("harnesses".equals(t.path("id").asText())) {
                sawHarnessesTarget = true;
                assertTrue(t.path("scannedBytes").asLong() >= 12000L);
                assertEquals(0L, t.path("reclaimableBytes").asLong());
            }
        }
        assertTrue(sawHarnessesTarget, "harnesses report-only target must appear in overview targets");

        // Running GC on harnesses must be report-only and never delete files.
        ObjectNode gcRun = service.executeGc("run", List.of("harnesses"), true, true, null, null, null, null);
        assertTrue(gcRun.path("ok").asBoolean());
        assertTrue(Files.exists(geminiDir.resolve("bundle.js")));
        assertTrue(Files.exists(codexDir.resolve("codex")));
    }
}
