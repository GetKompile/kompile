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

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarnessWebModelRunnerControllerTest {

    @Test
    void servesBundledWasmPackagesAndStreamsLocalSdzWithRange(@TempDir Path tempHome) throws Exception {
        HarnessWebModelRunnerController controller = new HarnessWebModelRunnerController(tempHome);

        // 1. Static bundled assets
        ResponseEntity<byte[]> html = controller.appIndex();
        assertEquals(HttpStatus.OK, html.getStatusCode());
        assertEquals("same-origin", html.getHeaders().getFirst("Cross-Origin-Opener-Policy"));
        assertEquals("require-corp", html.getHeaders().getFirst("Cross-Origin-Embedder-Policy"));
        assertTrue(new String(html.getBody(), StandardCharsets.UTF_8).contains("sdx-web-host.js"));

        ResponseEntity<byte[]> wasm = controller.appPkgWasm();
        assertEquals(HttpStatus.OK, wasm.getStatusCode());
        assertEquals("application/wasm", wasm.getHeaders().getFirst("Content-Type"));
        assertNotNull(wasm.getBody());
        assertTrue(wasm.getBody().length > 100_000);
        assertEquals(0x00, wasm.getBody()[0]);
        assertEquals('a', wasm.getBody()[1]);
        assertEquals('s', wasm.getBody()[2]);
        assertEquals('m', wasm.getBody()[3]);

        // 2. Package raw export directory into tempHome/models/web/demo-web.sdz
        Path exportDir = tempHome.resolve("raw-export");
        Files.createDirectories(exportDir.resolve("artifacts/webgpu"));
        Files.write(exportDir.resolve("plan.bin"), "SDWP_HARNESS_TEST".getBytes(StandardCharsets.UTF_8));
        Files.write(exportDir.resolve("artifacts/webgpu/k0.spv"), new byte[]{3, 2, 0x23, 7, 0, 0, 0, 0});

        ObjectNode pkg = controller.packageModel(
                new HarnessWebModelRunnerController.PackageWebModelRequest(exportDir.toString(), null, "demo-web"));
        assertTrue(pkg.path("ok").asBoolean());
        assertEquals("web/demo-web", pkg.path("id").asText());
        assertTrue(pkg.path("hasWebPlan").asBoolean());
        assertEquals("spirv", pkg.path("shaderFormat").asText());

        // 3. Status discovers it
        ObjectNode status = controller.status();
        assertTrue(status.path("bundledWasmAvailable").asBoolean());
        assertEquals(1, status.path("webReadyModels").asInt());
        assertEquals("web/demo-web", status.path("models").get(0).path("id").asText());

        // 4. Range streaming works
        ResponseEntity<byte[]> partial = controller.serveModel("web/demo-web", "bytes=0-15");
        assertEquals(HttpStatus.PARTIAL_CONTENT, partial.getStatusCode());
        assertEquals(16, partial.getBody().length);
        assertTrue(partial.getHeaders().getFirst("Content-Range").startsWith("bytes 0-15/"));

        // 5. Path traversal rejected
        assertThrows(ResponseStatusException.class, () -> controller.serveModel("../secret.sdz", null));
    }
}
