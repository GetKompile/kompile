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
    void structuredProgressReportsRealByteCountsAndCompletion() throws Exception {
        byte[] ggufBody = new byte[1200];
        java.util.Arrays.fill(ggufBody, (byte) 'G');
        byte[] tokBody = "{\"version\":\"1.0\"}".getBytes(StandardCharsets.UTF_8);

        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/api/models/Org/Progress-GGUF/tree/main")) {
                byte[] body = ("""
                        [
                          {"type":"file","path":"model-q4_k_m.gguf","size":%d},
                          {"type":"file","path":"tokenizer.json","size":%d}
                        ]
                        """.formatted(ggufBody.length, tokBody.length)).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/Org/Progress-GGUF/resolve/main/model-q4_k_m.gguf")) {
                exchange.sendResponseHeaders(200, ggufBody.length);
                try (var out = exchange.getResponseBody()) { out.write(ggufBody); }
                return;
            }
            if (path.equals("/Org/Progress-GGUF/resolve/main/tokenizer.json")) {
                exchange.sendResponseHeaders(200, tokBody.length);
                try (var out = exchange.getResponseBody()) { out.write(tokBody); }
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        hub.start();

        try {
            KompileModelManager manager = new KompileModelManager(tempDir);
            manager.setHuggingFaceBaseUrlForTest("http://127.0.0.1:" + hub.getAddress().getPort());
            List<KompileModelManager.DownloadProgress> events = new CopyOnWriteArrayList<>();

            Path dir = manager.downloadPipelineModel("Org/Progress-GGUF", "main", null, null, events::add);
            assertTrue(Files.isRegularFile(dir.resolve("model-q4_k_m.gguf")));
            assertFalse(events.isEmpty(), "Should emit structured progress events");
            assertEquals("resolving", events.get(0).phase());
            assertTrue(events.stream().anyMatch(e -> "downloading".equals(e.phase())
                    && "model-q4_k_m.gguf".equals(e.fileName())
                    && e.fileBytesDownloaded() == ggufBody.length
                    && e.fileTotalBytes() == ggufBody.length));
            KompileModelManager.DownloadProgress last = events.get(events.size() - 1);
            assertEquals("completed", last.phase());
            assertEquals(ggufBody.length + tokBody.length, last.bytesDownloaded());
            assertEquals(ggufBody.length + tokBody.length, last.totalBytes());
        } finally {
            hub.stop(0);
        }
    }

    @Test
    void shardedSafetensorsFailsClosedOnMissingShardAndResumesWhenRecovered() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean failShard2 = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicInteger shard1Attempts = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/org/sharded-model/resolve/main/config.json")) {
                byte[] body = "{\"model_type\":\"qwen4_exp\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/org/sharded-model/resolve/main/model.safetensors.index.json")) {
                byte[] body = """
                        {
                          "weight_map": {
                            "layer.0": "model-00001-of-00002.safetensors",
                            "layer.1": "model-00002-of-00002.safetensors"
                          }
                        }
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/org/sharded-model/resolve/main/model-00001-of-00002.safetensors")) {
                if (shard1Attempts.incrementAndGet() == 1) {
                    exchange.getResponseHeaders().set("Retry-After", "0");
                    exchange.sendResponseHeaders(429, -1);
                    exchange.close();
                    return;
                }
                byte[] body = "shard-1-bytes".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/org/sharded-model/resolve/main/model-00002-of-00002.safetensors")) {
                if (failShard2.get()) {
                    exchange.sendResponseHeaders(500, -1);
                    exchange.close();
                    return;
                }
                byte[] body = "shard-2-bytes".getBytes(StandardCharsets.UTF_8);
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

            java.io.IOException err = assertThrows(java.io.IOException.class,
                    () -> manager.downloadPipelineModel("org/sharded-model", "main", null, null));
            assertTrue(err.getMessage().contains("model-00002-of-00002.safetensors"),
                    "Error must name the failed shard: " + err.getMessage());
            assertTrue(shard1Attempts.get() >= 2, "Transient 429 on shard 1 should have been retried");

            Path dir = manager.getPipelineModelDirectory("org/sharded-model");
            assertTrue(Files.isRegularFile(dir.resolve("model-00001-of-00002.safetensors")));
            assertFalse(Files.exists(dir.resolve("model-00002-of-00002.safetensors")));
            assertFalse(manager.isPipelineModelCached("org/sharded-model"),
                    "Incomplete sharded safetensors directory must NOT be treated as cached");

            // Once shard 2 recovers, re-running resumes cleanly and marks cached.
            failShard2.set(false);
            manager.downloadPipelineModel("org/sharded-model", "main", null, null);
            assertTrue(Files.isRegularFile(dir.resolve("model-00002-of-00002.safetensors")));
            assertTrue(manager.isPipelineModelCached("org/sharded-model"));
        } finally {
            hub.stop(0);
        }
    }

    @Test
    void treeDiscoveryDownloadsSubdirSplitGgufExcludesMtpAndFetchesCompanionTokenizer() throws Exception {
        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/api/models/unsloth/Qwen3.8-Flash-Next-GGUF/tree/main")) {
                byte[] body = """
                        [
                          {"type":"directory","path":"BF16","size":0},
                          {"type":"directory","path":"Q8_0","size":0},
                          {"type":"directory","path":"UD-Q4_K_XL","size":0},
                          {"type":"file","path":"mmproj-BF16.gguf","size":100},
                          {"type":"file","path":"mtp-Qwen3.8-Flash-Next-Q8_0.gguf","size":200}
                        ]
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/api/models/unsloth/Qwen3.8-Flash-Next-GGUF/tree/main/UD-Q4_K_XL")) {
                byte[] body = """
                        [
                          {"type":"file","path":"UD-Q4_K_XL/Qwen3.8-Flash-Next-UD-Q4_K_XL-00001-of-00002.gguf","size":16},
                          {"type":"file","path":"UD-Q4_K_XL/Qwen3.8-Flash-Next-UD-Q4_K_XL-00002-of-00002.gguf","size":24}
                        ]
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/unsloth/Qwen3.8-Flash-Next-GGUF/resolve/main/UD-Q4_K_XL/Qwen3.8-Flash-Next-UD-Q4_K_XL-00001-of-00002.gguf")) {
                byte[] body = "gguf-split-part1".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/unsloth/Qwen3.8-Flash-Next-GGUF/resolve/main/UD-Q4_K_XL/Qwen3.8-Flash-Next-UD-Q4_K_XL-00002-of-00002.gguf")) {
                byte[] body = "gguf-split-part2-payload".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/unsloth/Qwen3.8-Flash-Next-GGUF/resolve/main/mmproj-BF16.gguf")) {
                byte[] body = "mmproj-bytes".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/unsloth/Qwen3.8-Flash-Next/resolve/main/tokenizer.json")) {
                byte[] body = "{\"version\":\"1.0\"}".getBytes(StandardCharsets.UTF_8);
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

            Path dir = manager.downloadPipelineModel("unsloth/Qwen3.8-Flash-Next-GGUF", "main", null, null);
            assertTrue(Files.isRegularFile(dir.resolve("Qwen3.8-Flash-Next-UD-Q4_K_XL-00001-of-00002.gguf")));
            assertTrue(Files.isRegularFile(dir.resolve("Qwen3.8-Flash-Next-UD-Q4_K_XL-00002-of-00002.gguf")));
            assertTrue(Files.isRegularFile(dir.resolve("mmproj-BF16.gguf")));
            assertTrue(Files.isRegularFile(dir.resolve("tokenizer.json")),
                    "Should fetch companion tokenizer.json from base repo when GGUF repo omits it");
            assertFalse(Files.exists(dir.resolve("mtp-Qwen3.8-Flash-Next-Q8_0.gguf")),
                    "Must NOT download mtp-*.gguf sidecar as main model");
            assertTrue(manager.isPipelineModelCached("unsloth/Qwen3.8-Flash-Next-GGUF"));

            // Deleting one shard of the split GGUF must mark the cache incomplete.
            Files.delete(dir.resolve("Qwen3.8-Flash-Next-UD-Q4_K_XL-00002-of-00002.gguf"));
            assertFalse(manager.isPipelineModelCached("unsloth/Qwen3.8-Flash-Next-GGUF"),
                    "Incomplete split GGUF directory must NOT be treated as cached");
        } finally {
            hub.stop(0);
        }
    }

    @Test
    void explicitPreferredQuantSelectsMatchingSubdirectoryInsteadOfDefaultRank() throws Exception {
        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/api/models/unsloth/Qwen3.8-Flash-Next-GGUF/tree/main")) {
                byte[] body = """
                        [
                          {"type":"directory","path":"UD-Q4_K_XL","size":0},
                          {"type":"directory","path":"UD-Q2_K_XL","size":0}
                        ]
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/api/models/unsloth/Qwen3.8-Flash-Next-GGUF/tree/main/UD-Q2_K_XL")) {
                byte[] body = """
                        [
                          {"type":"file","path":"UD-Q2_K_XL/Qwen3.8-Flash-Next-UD-Q2_K_XL-00001-of-00002.gguf","size":12},
                          {"type":"file","path":"UD-Q2_K_XL/Qwen3.8-Flash-Next-UD-Q2_K_XL-00002-of-00002.gguf","size":12}
                        ]
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.contains("UD-Q2_K_XL-00001") || path.contains("UD-Q2_K_XL-00002")) {
                byte[] body = "q2-shard-dat".getBytes(StandardCharsets.UTF_8);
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

            Path dir = manager.downloadPipelineModel(
                    "unsloth/Qwen3.8-Flash-Next-GGUF", "main", null, null, null, "UD-Q2_K_XL");
            assertTrue(Files.isRegularFile(dir.resolve("Qwen3.8-Flash-Next-UD-Q2_K_XL-00001-of-00002.gguf")));
            assertTrue(Files.isRegularFile(dir.resolve("Qwen3.8-Flash-Next-UD-Q2_K_XL-00002-of-00002.gguf")));
        } finally {
            hub.stop(0);
        }
    }

    @Test
    void shardedSafetensorsProgressNeverReportsPrematureHundredPercentAndResolvesTotalAcrossAllShards(
            @TempDir Path tempDir) throws Exception {
        byte[] tokenizerBytes = new byte[1000];
        byte[] shard1Bytes = new byte[4000];
        byte[] shard2Bytes = new byte[6000];
        String indexJson = """
                {
                  "metadata": {"total_size": 10000},
                  "weight_map": {
                    "layer.0": "model-00001-of-00002.safetensors",
                    "layer.1": "model-00002-of-00002.safetensors"
                  }
                }
                """;
        byte[] indexBytes = indexJson.getBytes(StandardCharsets.UTF_8);

        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/api/models/unsloth/Sharded-Progress-Test/tree/main")) {
                byte[] body = """
                        [
                          {"type":"file","path":"tokenizer.json","size":1000},
                          {"type":"file","path":"model-00001-of-00002.safetensors","size":4000},
                          {"type":"file","path":"model-00002-of-00002.safetensors","size":6000}
                        ]
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.endsWith("/tokenizer.json")) {
                exchange.sendResponseHeaders(200, tokenizerBytes.length);
                try (var out = exchange.getResponseBody()) { out.write(tokenizerBytes); }
                return;
            }
            if (path.endsWith("/model.safetensors.index.json")) {
                exchange.sendResponseHeaders(200, indexBytes.length);
                try (var out = exchange.getResponseBody()) { out.write(indexBytes); }
                return;
            }
            if (path.endsWith("/model-00001-of-00002.safetensors")) {
                exchange.sendResponseHeaders(200, shard1Bytes.length);
                try (var out = exchange.getResponseBody()) { out.write(shard1Bytes); }
                return;
            }
            if (path.endsWith("/model-00002-of-00002.safetensors")) {
                exchange.sendResponseHeaders(200, shard2Bytes.length);
                try (var out = exchange.getResponseBody()) { out.write(shard2Bytes); }
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        hub.start();
        try {
            KompileModelManager manager = new KompileModelManager(tempDir);
            manager.setHuggingFaceBaseUrlForTest("http://127.0.0.1:" + hub.getAddress().getPort());

            List<KompileModelManager.DownloadProgress> events = new java.util.ArrayList<>();
            manager.downloadPipelineModel("unsloth/Sharded-Progress-Test", "main", null, null, events::add);

            // Probing files (tokenizer.json, index) must NEVER claim totalBytes = tokenizer size
            for (KompileModelManager.DownloadProgress e : events) {
                if ("tokenizer.json".equals(e.fileName())) {
                    assertEquals(-1L, e.totalBytes(), "probing file must not set overall totalBytes");
                }
            }

            long expectedTotal = tokenizerBytes.length + indexBytes.length + shard1Bytes.length + shard2Bytes.length;
            List<KompileModelManager.DownloadProgress> shard1Events = events.stream()
                    .filter(e -> "model-00001-of-00002.safetensors".equals(e.fileName()))
                    .toList();
            assertFalse(shard1Events.isEmpty());
            for (KompileModelManager.DownloadProgress e : shard1Events) {
                assertEquals(expectedTotal, e.totalBytes(), "shard 1 must report exact total across all shards");
                assertTrue(e.bytesDownloaded() <= e.totalBytes(), "bytesDownloaded must never exceed totalBytes");
                assertEquals(1, e.fileIndex());
                assertEquals(2, e.totalFiles());
            }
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
