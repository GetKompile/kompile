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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MobileWebModelRunnerBridgeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private String originalUserHome;
    private MobileHarnessEngine engine;

    @BeforeEach
    void setUp() throws Exception {
        originalUserHome = System.getProperty("user.home");
        engine = new MobileHarnessEngine(tempDir.resolve("user-home"), tempDir.resolve("workspace"), "");
    }

    @AfterEach
    void tearDown() {
        if (engine != null) {
            engine.close();
        }
        if (originalUserHome != null) {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    void mobileHarnessPackagesServesAndStopsBundledWebGpuRunner() throws Exception {
        Path exportDir = tempDir.resolve("mobile-web-export");
        Files.createDirectories(exportDir.resolve("artifacts/webgpu"));
        Files.write(exportDir.resolve("plan.bin"), "SDWP_MOBILE_TEST".getBytes(StandardCharsets.UTF_8));
        Files.write(exportDir.resolve("artifacts/webgpu/k0.spv"), new byte[]{3, 2, 0x23, 7, 0, 0, 0, 0});

        JsonNode pkg = MAPPER.readTree(engine.callJson(
                "models.web_runner_package",
                MAPPER.createObjectNode().put("exportDir", exportDir.toString()).toString()));
        assertTrue(pkg.path("ok").asBoolean());
        assertTrue(pkg.path("hasWebPlan").asBoolean());
        assertEquals("spirv", pkg.path("shaderFormat").asText());

        String outputPath = pkg.path("outputPath").asText();
        JsonNode statusBefore = MAPPER.readTree(engine.callJson("models.web_runner_status", "{}"));
        assertTrue(statusBefore.path("ok").asBoolean());
        assertTrue(statusBefore.path("bundledWasmAvailable").asBoolean());
        assertEquals(1, statusBefore.path("webReadyModels").asInt());
        assertFalse(statusBefore.path("running").asBoolean());

        JsonNode started = MAPPER.readTree(engine.callJson(
                "models.web_runner_serve",
                MAPPER.createObjectNode().put("modelPath", outputPath).put("port", 0).toString()));
        assertTrue(started.path("ok").asBoolean());
        assertTrue(started.path("running").asBoolean());
        String url = started.path("url").asText();
        assertTrue(url.startsWith("http://127.0.0.1:"));

        HttpURLConnection wasmConn = (HttpURLConnection) new URL(url + "pkg/sdx_web_runtime_bg.wasm").openConnection();
        assertEquals(200, wasmConn.getResponseCode());
        assertEquals("application/wasm", wasmConn.getContentType());
        byte[] wasm = wasmConn.getInputStream().readAllBytes();
        assertEquals(0x00, wasm[0]);
        assertEquals('a', wasm[1]);
        assertEquals('s', wasm[2]);
        assertEquals('m', wasm[3]);

        JsonNode stopped = MAPPER.readTree(engine.callJson("models.web_runner_stop", "{}"));
        assertTrue(stopped.path("ok").asBoolean());
        assertTrue(stopped.path("stopped").asBoolean());
        assertFalse(stopped.path("running").asBoolean());
    }
}
