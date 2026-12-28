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
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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

        // 4. HEAD probe returns Content-Length without reading body, and Range streaming works
        ResponseEntity<StreamingResponseBody> head = controller.serveModel("web/demo-web", null, HttpMethod.HEAD);
        assertEquals(HttpStatus.OK, head.getStatusCode());
        assertNull(head.getBody());
        assertTrue(head.getHeaders().getContentLength() > 16);
        assertEquals("bytes", head.getHeaders().getFirst("Accept-Ranges"));

        ResponseEntity<StreamingResponseBody> partial = controller.serveModel("web/demo-web", "bytes=0-15", HttpMethod.GET);
        assertEquals(HttpStatus.PARTIAL_CONTENT, partial.getStatusCode());
        assertNotNull(partial.getBody());
        ByteArrayOutputStream sliceBuf = new ByteArrayOutputStream();
        partial.getBody().writeTo(sliceBuf);
        assertEquals(16, sliceBuf.size());
        assertTrue(partial.getHeaders().getFirst("Content-Range").startsWith("bytes 0-15/"));

        // 5. Cataloged model ID in models/catalog.json resolves even when nested in a custom directory
        Path customDir = tempHome.resolve("custom-models");
        Files.createDirectories(customDir);
        Path catalogSdz = customDir.resolve("weights.sdz");
        Files.copy(tempHome.resolve("models/web/demo-web.sdz"), catalogSdz);
        String catalogJson = "[{\"id\":\"qwen-custom\",\"path\":\""
                + customDir.toString().replace("\\", "\\\\") + "\"}]";
        Files.writeString(tempHome.resolve("models/catalog.json"), catalogJson, StandardCharsets.UTF_8);

        ResponseEntity<StreamingResponseBody> catalogHead = controller.serveModel("qwen-custom", null, HttpMethod.HEAD);
        assertEquals(HttpStatus.OK, catalogHead.getStatusCode());
        assertEquals(Files.size(catalogSdz), catalogHead.getHeaders().getContentLength());

        // 6. Companion tokenizer.json next to cataloged .sdz is served and non-allowlisted files rejected
        Files.writeString(customDir.resolve("tokenizer.json"), "{\"model\":{\"type\":\"BPE\"}}", StandardCharsets.UTF_8);
        ResponseEntity<byte[]> tokRes = controller.serveCompanion("qwen-custom", "tokenizer.json", HttpMethod.GET);
        assertEquals(HttpStatus.OK, tokRes.getStatusCode());
        assertTrue(new String(tokRes.getBody(), StandardCharsets.UTF_8).contains("BPE"));
        assertThrows(ResponseStatusException.class,
                () -> controller.serveCompanion("qwen-custom", "../secrets.txt", HttpMethod.GET));

        // 7. Path traversal rejected
        assertThrows(ResponseStatusException.class, () -> controller.serveModel("../secret.sdz", null, HttpMethod.GET));
    }
}
