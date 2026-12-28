/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.models;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalWebModelServiceTest {

    @Test
    void packagesAndDiscoversLocalWebSdzModels(@TempDir Path tempHome) throws Exception {
        Path exportDir = tempHome.resolve("raw-export");
        Files.createDirectories(exportDir.resolve("artifacts/webgpu"));
        Files.write(exportDir.resolve("plan.bin"), "SDWP_CLI_TEST".getBytes(StandardCharsets.UTF_8));
        Files.write(exportDir.resolve("artifacts/webgpu/k0.spv"), new byte[]{3, 2, 0x23, 7, 0, 0, 0, 0});

        ObjectNode pkg = LocalWebModelService.packageWebModel(tempHome, exportDir, null, null);
        assertTrue(pkg.path("ok").asBoolean());
        assertTrue(pkg.path("hasWebPlan").asBoolean());
        assertEquals("spirv", pkg.path("shaderFormat").asText());
        assertTrue(pkg.path("bundledWasmAvailable").asBoolean());

        ObjectNode status = LocalWebModelService.webStatus(tempHome);
        assertTrue(status.path("ok").asBoolean());
        assertTrue(status.path("bundledWasmAvailable").asBoolean());
        assertEquals(1, status.path("webReadyModels").asInt());
        assertEquals(1, status.path("models").size());
        assertTrue(status.path("models").get(0).path("hasWebPlan").asBoolean());

        String id = status.path("models").get(0).path("id").asText();
        Path resolved = LocalWebModelService.resolveSdzPath(tempHome, id);
        assertEquals(Path.of(pkg.path("outputPath").asText()), resolved);

        // compileWebModel fast-paths already web-ready archives without spawning a subprocess
        List<ObjectNode> events = new ArrayList<>();
        ObjectNode compiled = LocalWebModelService.compileWebModel(
                tempHome, tempHome, id, null, false, false, false, events::add);
        assertTrue(compiled.path("ok").asBoolean());
        assertTrue(compiled.path("alreadyReady").asBoolean());
        assertEquals("ready", compiled.path("stage").asText());
        assertEquals(1, events.size());
        assertEquals("web/chat-qwen-0.5b/model",
                LocalWebModelService.defaultWebModelId("chat/qwen-0.5b.sdz", null));
    }
}
