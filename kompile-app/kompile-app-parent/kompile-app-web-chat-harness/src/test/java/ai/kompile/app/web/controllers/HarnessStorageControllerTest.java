/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.services.agent.HarnessStorageWebService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HarnessStorageControllerTest {

    @TempDir
    Path tempDir;

    @Test
    void endpointsExposeOverviewBrowseGcConfigPinAndErrors() throws Exception {
        Path home = Files.createDirectories(tempDir.resolve("home"));
        Files.createDirectories(home.resolve("models"));
        Files.writeString(home.resolve("models/test.bin"), "x".repeat(512));
        Path conv = Files.createDirectories(home.resolve("conversations"));
        Files.writeString(conv.resolve("s1.txt"), "hello");
        Files.createDirectories(conv.resolve("s1/tmp"));
        Files.writeString(conv.resolve("s1/tmp/a.tmp"), "scratch");

        HarnessStorageController controller = new HarnessStorageController(new HarnessStorageWebService(home));

        ObjectNode overview = controller.overview(null);
        assertTrue(overview.path("ok").asBoolean());
        assertTrue(overview.path("kompileHomeBytes").asLong() >= 512);

        ObjectNode browse = controller.browse("kompile-home", "", null);
        assertTrue(browse.path("ok").asBoolean());
        assertTrue(browse.path("entryCount").asInt() >= 2);

        ObjectNode report = controller.executeGc(new HarnessStorageController.GcExecuteRequest(
                "report", List.of(), false, false, null, null, null, null));
        assertTrue(report.path("ok").asBoolean());
        assertTrue(report.path("dryRun").asBoolean());

        ObjectNode cfg = controller.getConfig();
        assertTrue(cfg.path("ok").asBoolean());
        assertTrue(cfg.has("config"));
        assertTrue(cfg.has("logRetention"));

        ObjectNode updatedCfg = controller.updateConfig(new HarnessStorageController.UpdateGcConfigRequest(
                21L, null, null, null, null, null, null, null, null, null, false));
        assertEquals(21L, updatedCfg.path("config").path("chatMaxAgeDays").asLong());

        ObjectNode updatedLog = controller.updateLogRetention(new HarnessStorageController.UpdateLogRetentionRequest(
                14L, 512L, 40, true, 45L, false));
        assertEquals(14L, updatedLog.path("logRetention").path("maxAgeDays").asLong());

        assertTrue(controller.pinSession("s1", new HarnessStorageController.PinSessionRequest(true)).path("pinned").asBoolean());
        assertTrue(controller.cleanSessionTmp("s1").path("ok").asBoolean());

        ResponseStatusException badPath = assertThrows(ResponseStatusException.class,
                () -> controller.browse("kompile-home", "../../etc", null));
        assertEquals(400, badPath.getStatusCode().value());

        ResponseStatusException badAction = assertThrows(ResponseStatusException.class,
                () -> controller.executeGc(new HarnessStorageController.GcExecuteRequest(
                        "bogus", List.of(), false, false, null, null, null, null)));
        assertEquals(400, badAction.getStatusCode().value());

        Files.createDirectories(home.resolve("cache/vulkan/pipeline_cache"));
        Files.writeString(home.resolve("cache/vulkan/pipeline_cache/a.bin"), "p".repeat(256));
        ResponseStatusException unconfirmedCache = assertThrows(ResponseStatusException.class,
                () -> controller.clearCache(new HarnessStorageController.ClearCacheRequest(
                        "cache:vulkan", "pipeline_cache", false, null)));
        assertEquals(400, unconfirmedCache.getStatusCode().value());

        ObjectNode cleared = controller.clearCache(new HarnessStorageController.ClearCacheRequest(
                "cache:vulkan", "pipeline_cache", true, null));
        assertTrue(cleared.path("ok").asBoolean());
        assertEquals(256L, cleared.path("reclaimedBytes").asLong());
    }
}
