/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.subprocess;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphMatrixSubprocessAuthorityAttachTest {

    @TempDir
    Path tempDir;

    @Test
    void attachesOnlyWhenRemoteSubprocessIsGenerationAuthorityForExactSameDataDir() throws Exception {
        Path projectA = tempDir.resolve("project-a").resolve("data");
        Path projectB = tempDir.resolve("project-b").resolve("data");
        AtomicReference<String> capsPayload = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/capabilities", exchange -> {
            byte[] bytes = capsPayload.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

            // 1. Matching authority + same canonical dataDir -> attach
            capsPayload.set("{\"protocolVersion\":2,\"generationAuthority\":true,\"dataDir\":\""
                    + projectA.toAbsolutePath().normalize() + "\"}");
            assertTrue(GraphMatrixSubprocessLauncher.probeMatchingAuthority(
                    baseUrl, projectA.resolve(".").toString(), null));

            // 2. Different project dataDir -> refuse to attach (project isolation)
            assertFalse(GraphMatrixSubprocessLauncher.probeMatchingAuthority(
                    baseUrl, projectB.toString(), null));

            // 3. Explicit indexPath mismatch -> refuse to attach
            assertFalse(GraphMatrixSubprocessLauncher.probeMatchingAuthority(
                    baseUrl, projectA.toString(), tempDir.resolve("custom-index").toString()));

            // 4. Non-authority matrix subprocess (e.g. another reader) -> refuse to attach
            capsPayload.set("{\"protocolVersion\":2,\"generationAuthority\":false,\"dataDir\":\""
                    + projectA.toAbsolutePath().normalize() + "\"}");
            assertFalse(GraphMatrixSubprocessLauncher.probeMatchingAuthority(
                    baseUrl, projectA.toString(), null));
        } finally {
            server.stop(0);
        }
    }
}
