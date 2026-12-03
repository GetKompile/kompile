/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.modelmanager;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class KompileModelManagerHuggingFaceDownloadTest {

    @TempDir
    Path tempDir;

    @Test
    void treeDiscoveryDownloadsPreferredGgufWithoutConfigJsonAndStripsAuthAcrossHosts() throws Exception {
        List<String> cdnAuthHeaders = new CopyOnWriteArrayList<>();
        HttpServer cdn = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cdn.createContext("/blob/q4", exchange -> {
            cdnAuthHeaders.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            byte[] body = "gguf-q4-bytes".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        cdn.start();

        List<String> hubRequestedPaths = new CopyOnWriteArrayList<>();
        List<String> hubAuthHeaders = new CopyOnWriteArrayList<>();
        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            hubRequestedPaths.add(path);
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth != null) {
                hubAuthHeaders.add(auth);
            }
            if (path.equals("/api/models/Qwen/Qwen2.5-0.5B-Instruct-GGUF/tree/main")) {
                byte[] body = """
                        [
                          {"type":"file","path":"qwen2.5-0.5b-instruct-fp16.gguf","size":900},
                          {"type":"file","path":"qwen2.5-0.5b-instruct-q4_k_m.gguf","size":400},
                          {"type":"file","path":"qwen2.5-0.5b-instruct-q8_0.gguf","size":600},
                          {"type":"file","path":"tokenizer.json","size":12}
                        ]
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(body);
                }
                return;
            }
            if (path.equals("/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf")) {
                exchange.getResponseHeaders().set("Location",
                        "http://127.0.0.1:" + cdn.getAddress().getPort() + "/blob/q4");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            if (path.equals("/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/tokenizer.json")) {
                byte[] body = "{\"version\":\"1.0\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(body);
                }
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        hub.start();

        try {
            KompileModelManager manager = new KompileModelManager(tempDir);
            manager.setHuggingFaceBaseUrlForTest("http://127.0.0.1:" + hub.getAddress().getPort());

            Path dir = manager.downloadPipelineModel(
                    "Qwen/Qwen2.5-0.5B-Instruct-GGUF", "main", "hf-secret-token", null);

            assertTrue(Files.isRegularFile(dir.resolve("qwen2.5-0.5b-instruct-q4_k_m.gguf")));
            assertFalse(Files.exists(dir.resolve("qwen2.5-0.5b-instruct-fp16.gguf")),
                    "Should download only the preferred quantization, not every GGUF variant");
            assertFalse(Files.exists(dir.resolve("qwen2.5-0.5b-instruct-q8_0.gguf")));
            assertTrue(Files.isRegularFile(dir.resolve("tokenizer.json")));
            assertTrue(manager.isPipelineModelCached("Qwen/Qwen2.5-0.5B-Instruct-GGUF"),
                    "Self-contained GGUF repo must count as cached without config.json");
            assertTrue(hubAuthHeaders.contains("Bearer hf-secret-token"),
                    "HuggingFace Hub requests must include Bearer token");
            assertEquals(List.of("null"), cdnAuthHeaders,
                    "Cross-origin redirect to CDN/S3 must not forward HuggingFace Authorization header");
        } finally {
            hub.stop(0);
            cdn.stop(0);
        }
    }

    @Test
    void treeDiscoveryDownloadsOnnxSubdirectoryLayout() throws Exception {
        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/api/models/intfloat/sample-onnx/tree/main")) {
                byte[] body = "[{\"type\":\"directory\",\"path\":\"onnx\"}]"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/api/models/intfloat/sample-onnx/tree/main/onnx")) {
                byte[] body = """
                        [
                          {"type":"file","path":"onnx/model.onnx","size":128},
                          {"type":"file","path":"onnx/tokenizer.json","size":16}
                        ]
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/intfloat/sample-onnx/resolve/main/onnx/model.onnx")) {
                byte[] body = "onnx-bytes".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/intfloat/sample-onnx/resolve/main/onnx/tokenizer.json")) {
                byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        hub.start();

        try {
            KompileModelManager manager = new KompileModelManager(tempDir);
            manager.setHuggingFaceBaseUrlForTest("http://127.0.0.1:" + hub.getAddress().getPort());

            Path dir = manager.downloadPipelineModel("intfloat/sample-onnx", null, null, null);
            assertTrue(Files.isRegularFile(dir.resolve("model.onnx")));
            assertTrue(Files.isRegularFile(dir.resolve("tokenizer.json")));
            assertTrue(manager.isPipelineModelCached("intfloat/sample-onnx"));
        } finally {
            hub.stop(0);
        }
    }

    @Test
    void managedDownloaderOnlySendsAuthToHuggingFaceOriginHosts() throws Exception {
        assertTrue(ManagedModelArtifactDownloader.isHuggingFaceAuthHost(new URL("https://huggingface.co/foo")));
        assertTrue(ManagedModelArtifactDownloader.isHuggingFaceAuthHost(new URL("https://hf.co/foo")));
        assertFalse(ManagedModelArtifactDownloader.isHuggingFaceAuthHost(new URL("https://cdn-lfs.huggingface.co/foo")));
        assertFalse(ManagedModelArtifactDownloader.isHuggingFaceAuthHost(new URL("https://xethub.hf.co/foo")));
    }
}
