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
    void downloadsKokoroOnnxQuantizedVariantAndPreservesVoicesSubdirectory(@TempDir Path tempDir) throws Exception {
        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/api/models/onnx-community/Kokoro-82M-v1.0-ONNX/tree/main")) {
                byte[] body = """
                        [
                          {"type":"directory","path":"onnx"},
                          {"type":"directory","path":"voices"},
                          {"type":"file","path":"config.json","size":2},
                          {"type":"file","path":"tokenizer.json","size":2}
                        ]
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/api/models/onnx-community/Kokoro-82M-v1.0-ONNX/tree/main/onnx")) {
                byte[] body = """
                        [
                          {"type":"file","path":"onnx/model.onnx","size":16},
                          {"type":"file","path":"onnx/model_quantized.onnx","size":12},
                          {"type":"file","path":"onnx/model_fp16.onnx","size":14}
                        ]
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/api/models/onnx-community/Kokoro-82M-v1.0-ONNX/tree/main/voices")) {
                byte[] body = """
                        [
                          {"type":"file","path":"voices/af_heart.bin","size":8},
                          {"type":"file","path":"voices/af_bella.bin","size":8}
                        ]
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.endsWith("/config.json") || path.endsWith("/tokenizer.json")) {
                byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.endsWith("/onnx/model_quantized.onnx")) {
                byte[] body = "int8-onnx-ok".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.endsWith("/voices/af_heart.bin") || path.endsWith("/voices/af_bella.bin")) {
                byte[] body = "voicebin".getBytes(StandardCharsets.UTF_8);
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
                    "onnx-community/Kokoro-82M-v1.0-ONNX", "main", null, null, null, "int8");
            assertTrue(Files.isRegularFile(dir.resolve("model_quantized.onnx")));
            assertFalse(Files.exists(dir.resolve("model.onnx")));
            assertTrue(Files.isRegularFile(dir.resolve("voices/af_heart.bin")));
            assertTrue(Files.isRegularFile(dir.resolve("voices/af_bella.bin")));
        } finally {
            hub.stop(0);
        }
    }

    @Test
    void parallelRangeDownloadReassemblesMultiChunkFileWithChunkRetryAndAuthStripping() throws Exception {
        final int payloadSize = 64 * 1024;
        byte[] expected = new byte[payloadSize];
        for (int i = 0; i < payloadSize; i++) {
            expected[i] = (byte) ((i * 31 + 17) & 0xFF);
        }

        List<String> cdnRangeHeaders = new CopyOnWriteArrayList<>();
        List<String> cdnAuthHeaders = new CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean injectedChunk3Failure = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.ExecutorService serverPool = java.util.concurrent.Executors.newFixedThreadPool(8);

        HttpServer cdn = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cdn.setExecutor(serverPool);
        cdn.createContext("/cdn/model.gguf", exchange -> {
            cdnAuthHeaders.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            String range = exchange.getRequestHeaders().getFirst("Range");
            cdnRangeHeaders.add(String.valueOf(range));
            if (range != null && range.startsWith("bytes=")) {
                String[] parts = range.substring("bytes=".length()).split("-");
                int start = Integer.parseInt(parts[0]);
                int end = Math.min(payloadSize - 1, Integer.parseInt(parts[1]));
                if (start == 24576 && injectedChunk3Failure.compareAndSet(false, true)) {
                    exchange.sendResponseHeaders(503, -1);
                    exchange.close();
                    return;
                }
                int len = end - start + 1;
                exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
                exchange.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + payloadSize);
                exchange.sendResponseHeaders(206, len);
                try (var out = exchange.getResponseBody()) {
                    out.write(expected, start, len);
                }
                return;
            }
            exchange.sendResponseHeaders(200, payloadSize);
            try (var out = exchange.getResponseBody()) {
                out.write(expected);
            }
        });
        cdn.start();

        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.setExecutor(serverPool);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/org/parallel-model/resolve/main/model.gguf")) {
                exchange.getResponseHeaders().set("Location",
                        "http://127.0.0.1:" + cdn.getAddress().getPort() + "/cdn/model.gguf");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        hub.start();

        String prevConc = System.getProperty("kompile.hf.download.concurrency");
        String prevChunk = System.getProperty("kompile.hf.download.chunkBytes");
        String prevMin = System.getProperty("kompile.hf.download.parallelMinBytes");
        System.setProperty("kompile.hf.download.concurrency", "4");
        System.setProperty("kompile.hf.download.chunkBytes", "8192");
        System.setProperty("kompile.hf.download.parallelMinBytes", "16384");
        try {
            KompileModelManager manager = new KompileModelManager(tempDir);
            manager.setHuggingFaceBaseUrlForTest("http://127.0.0.1:" + hub.getAddress().getPort());
            List<KompileModelManager.DownloadProgress> events = new CopyOnWriteArrayList<>();

            Path dir = manager.downloadPipelineModel(
                    "org/parallel-model", "main", "hf-secret-parallel", null, events::add);

            byte[] actual = Files.readAllBytes(dir.resolve("model.gguf"));
            assertArrayEquals(expected, actual, "Parallel ranged download must reassemble exact bytes");
            assertTrue(injectedChunk3Failure.get(), "Test must exercise per-chunk transient 503 retry");
            assertTrue(cdnRangeHeaders.size() >= 9,
                    "Expected >= 9 range requests (8 chunks + 1 chunk retry), got: " + cdnRangeHeaders);
            assertTrue(cdnAuthHeaders.stream().allMatch("null"::equals),
                    "Cross-origin CDN chunk requests must never receive HF Authorization header: " + cdnAuthHeaders);
            KompileModelManager.DownloadProgress completed = events.stream()
                    .filter(e -> "completed".equals(e.phase()))
                    .findFirst().orElseThrow();
            assertEquals(payloadSize, completed.bytesDownloaded());
        } finally {
            restoreProp("kompile.hf.download.concurrency", prevConc);
            restoreProp("kompile.hf.download.chunkBytes", prevChunk);
            restoreProp("kompile.hf.download.parallelMinBytes", prevMin);
            hub.stop(0);
            cdn.stop(0);
            serverPool.shutdownNow();
        }
    }

    @Test
    void parallelRangeDownloadFallsBackToSingleStreamWhenSubsequentChunkReturns200() throws Exception {
        final int payloadSize = 40 * 1024;
        byte[] expected = new byte[payloadSize];
        for (int i = 0; i < payloadSize; i++) {
            expected[i] = (byte) ((i * 13 + 7) & 0xFF);
        }

        java.util.concurrent.ExecutorService serverPool = java.util.concurrent.Executors.newFixedThreadPool(4);
        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.setExecutor(serverPool);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/org/fallback-model/resolve/main/model.gguf")) {
                String range = exchange.getRequestHeaders().getFirst("Range");
                if (range != null && range.equals("bytes=0-8191")) {
                    exchange.getResponseHeaders().set("Content-Range", "bytes 0-8191/" + payloadSize);
                    exchange.sendResponseHeaders(206, 8192);
                    try (var out = exchange.getResponseBody()) {
                        out.write(expected, 0, 8192);
                    }
                    return;
                }
                // Simulate a misbehaving proxy/CDN that returns HTTP 200 for non-zero offsets.
                exchange.sendResponseHeaders(200, payloadSize);
                try (var out = exchange.getResponseBody()) {
                    out.write(expected);
                }
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        hub.start();

        String prevConc = System.getProperty("kompile.hf.download.concurrency");
        String prevChunk = System.getProperty("kompile.hf.download.chunkBytes");
        String prevMin = System.getProperty("kompile.hf.download.parallelMinBytes");
        System.setProperty("kompile.hf.download.concurrency", "4");
        System.setProperty("kompile.hf.download.chunkBytes", "8192");
        System.setProperty("kompile.hf.download.parallelMinBytes", "16384");
        try {
            KompileModelManager manager = new KompileModelManager(tempDir);
            manager.setHuggingFaceBaseUrlForTest("http://127.0.0.1:" + hub.getAddress().getPort());

            Path dir = manager.downloadPipelineModel("org/fallback-model", "main", null, null);
            assertArrayEquals(expected, Files.readAllBytes(dir.resolve("model.gguf")));
        } finally {
            restoreProp("kompile.hf.download.concurrency", prevConc);
            restoreProp("kompile.hf.download.chunkBytes", prevChunk);
            restoreProp("kompile.hf.download.parallelMinBytes", prevMin);
            hub.stop(0);
            serverPool.shutdownNow();
        }
    }

    private static void restoreProp(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    void singleFileCandidateWeightAndRedirectedTreeWithZeroByteAuxStillReportTotalBytes(@TempDir Path tempDir) throws Exception {
        byte[] configBytes = "{\"model_type\":\"llama\"}".getBytes(StandardCharsets.UTF_8);
        byte[] safetensorsBytes = new byte[4096];
        byte[] ggufBytes = new byte[8192];
        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/org/single-st/resolve/main/config.json".equals(path)) {
                exchange.sendResponseHeaders(200, configBytes.length);
                try (var out = exchange.getResponseBody()) { out.write(configBytes); }
                return;
            }
            if ("/org/single-st/resolve/main/model.safetensors".equals(path)) {
                exchange.sendResponseHeaders(200, safetensorsBytes.length);
                try (var out = exchange.getResponseBody()) { out.write(safetensorsBytes); }
                return;
            }
            if ("/api/models/org/redir-gguf/tree/main".equals(path)) {
                exchange.getResponseHeaders().set("Location", "/api/models/org/redir-gguf-canon/tree/main");
                exchange.sendResponseHeaders(307, -1);
                exchange.close();
                return;
            }
            if ("/api/models/org/redir-gguf-canon/tree/main".equals(path)) {
                byte[] body = ("[{\"type\":\"file\",\"path\":\"model-Q4_K_M.gguf\",\"size\":0,\"lfs\":{\"size\":" + ggufBytes.length + "}},"
                        + "{\"type\":\"file\",\"path\":\"chat_template.jinja\",\"size\":0}]")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if ("/org/redir-gguf/resolve/main/model-Q4_K_M.gguf".equals(path)) {
                exchange.sendResponseHeaders(200, ggufBytes.length);
                try (var out = exchange.getResponseBody()) { out.write(ggufBytes); }
                return;
            }
            if ("/org/redir-gguf/resolve/main/chat_template.jinja".equals(path)) {
                exchange.sendResponseHeaders(200, 0);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        hub.start();
        try {
            KompileModelManager manager = new KompileModelManager(tempDir.resolve("models"));
            manager.setHuggingFaceBaseUrlForTest("http://127.0.0.1:" + hub.getAddress().getPort());

            List<KompileModelManager.DownloadProgress> singleEvents = new CopyOnWriteArrayList<>();
            manager.downloadPipelineModel("org/single-st", "main", null, null, singleEvents::add);
            KompileModelManager.DownloadProgress stProgress = singleEvents.stream()
                    .filter(e -> "model.safetensors".equals(e.fileName()))
                    .findFirst().orElseThrow();
            assertEquals(1, stProgress.fileIndex());
            assertEquals(1, stProgress.totalFiles());
            assertEquals(configBytes.length + safetensorsBytes.length, stProgress.totalBytes());
            assertEquals(safetensorsBytes.length, stProgress.fileTotalBytes());

            List<KompileModelManager.DownloadProgress> redirEvents = new CopyOnWriteArrayList<>();
            manager.downloadPipelineModel("org/redir-gguf", "main", null, null, redirEvents::add);
            KompileModelManager.DownloadProgress ggufProgress = redirEvents.stream()
                    .filter(e -> "model-Q4_K_M.gguf".equals(e.fileName()))
                    .findFirst().orElseThrow();
            assertEquals(ggufBytes.length, ggufProgress.totalBytes());
            assertEquals(ggufBytes.length, ggufProgress.fileTotalBytes());
        } finally {
            hub.stop(0);
        }
    }

    @Test
    void parallelRangeDownloadResumesCompletedChunksWithoutRedownloading(@TempDir Path tempDir) throws Exception {
        final int payloadSize = 64 * 1024;
        final int chunkSize = 8 * 1024;
        byte[] expected = new byte[payloadSize];
        for (int i = 0; i < payloadSize; i++) {
            expected[i] = (byte) ((i * 29 + 11) & 0xFF);
        }

        java.util.concurrent.atomic.AtomicBoolean failLastChunk = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.Map<String, java.util.concurrent.atomic.AtomicInteger> rangeHits = new java.util.concurrent.ConcurrentHashMap<>();
        java.util.concurrent.ExecutorService serverPool = java.util.concurrent.Executors.newFixedThreadPool(8);
        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.setExecutor(serverPool);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/org/resume-model/resolve/main/model.gguf".equals(path)) {
                String range = exchange.getRequestHeaders().getFirst("Range");
                rangeHits.computeIfAbsent(String.valueOf(range), k -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
                if (range != null && range.startsWith("bytes=")) {
                    String[] parts = range.substring("bytes=".length()).split("-");
                    int start = Integer.parseInt(parts[0]);
                    int end = Math.min(payloadSize - 1, Integer.parseInt(parts[1]));
                    if (failLastChunk.get() && start == payloadSize - chunkSize) {
                        // Fail all retries on the final chunk during run 1 so run 1 fails after writing chunks 0..6.
                        exchange.sendResponseHeaders(500, -1);
                        exchange.close();
                        return;
                    }
                    int len = end - start + 1;
                    exchange.getResponseHeaders().set("ETag", "\"resume-v1\"");
                    exchange.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + payloadSize);
                    exchange.sendResponseHeaders(206, len);
                    try (var out = exchange.getResponseBody()) {
                        out.write(expected, start, len);
                    }
                    return;
                }
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        hub.start();

        String prevConc = System.getProperty("kompile.hf.download.concurrency");
        String prevChunk = System.getProperty("kompile.hf.download.chunkBytes");
        String prevMin = System.getProperty("kompile.hf.download.parallelMinBytes");
        String prevHedge = System.getProperty("kompile.hf.download.hedgeMinAgeMs");
        System.setProperty("kompile.hf.download.concurrency", "4");
        System.setProperty("kompile.hf.download.chunkBytes", Integer.toString(chunkSize));
        System.setProperty("kompile.hf.download.parallelMinBytes", "16384");
        System.setProperty("kompile.hf.download.hedgeMinAgeMs", "0");
        try {
            KompileModelManager manager = new KompileModelManager(tempDir);
            manager.setHuggingFaceBaseUrlForTest("http://127.0.0.1:" + hub.getAddress().getPort());

            assertThrows(java.io.IOException.class,
                    () -> manager.downloadPipelineModel("org/resume-model", "main", null, null));

            int middleChunkHitsAfterFirstRun = rangeHits.getOrDefault("bytes=16384-24575",
                    new java.util.concurrent.atomic.AtomicInteger()).get();
            assertEquals(1, middleChunkHitsAfterFirstRun, "middle chunk should have completed on run 1");

            // Now allow the final chunk to succeed and re-run: completed chunks 1..6 must NOT be re-requested!
            failLastChunk.set(false);
            Path dir = manager.downloadPipelineModel("org/resume-model", "main", null, null);
            assertArrayEquals(expected, Files.readAllBytes(dir.resolve("model.gguf")));
            assertEquals(1, rangeHits.get("bytes=16384-24575").get(),
                    "completed chunk 2 should be skipped on resume without re-downloading");
            assertFalse(Files.exists(dir.resolve(".model.gguf.kompile.part")));
            assertFalse(Files.exists(dir.resolve(".model.gguf.kompile.part.meta")));
        } finally {
            restoreProp("kompile.hf.download.concurrency", prevConc);
            restoreProp("kompile.hf.download.chunkBytes", prevChunk);
            restoreProp("kompile.hf.download.parallelMinBytes", prevMin);
            restoreProp("kompile.hf.download.hedgeMinAgeMs", prevHedge);
            hub.stop(0);
            serverPool.shutdownNow();
        }
    }

    @Test
    void parallelRangeDownloadHedgesSlowTailStragglerWithoutDoubleCountingBytes(@TempDir Path tempDir) throws Exception {
        final int payloadSize = 48 * 1024;
        final int chunkSize = 8 * 1024;
        byte[] expected = new byte[payloadSize];
        for (int i = 0; i < payloadSize; i++) {
            expected[i] = (byte) ((i * 19 + 5) & 0xFF);
        }

        java.util.concurrent.atomic.AtomicInteger lastChunkHits = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.ExecutorService serverPool = java.util.concurrent.Executors.newFixedThreadPool(8);
        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.setExecutor(serverPool);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/org/hedge-model/resolve/main/model.gguf".equals(path)) {
                String range = exchange.getRequestHeaders().getFirst("Range");
                if (range != null && range.startsWith("bytes=")) {
                    String[] parts = range.substring("bytes=".length()).split("-");
                    int start = Integer.parseInt(parts[0]);
                    int end = Math.min(payloadSize - 1, Integer.parseInt(parts[1]));
                    int len = end - start + 1;
                    exchange.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + payloadSize);
                    exchange.sendResponseHeaders(206, len);
                    try (var out = exchange.getResponseBody()) {
                        if (start == payloadSize - chunkSize && lastChunkHits.incrementAndGet() == 1) {
                            // Slow straggler: write a few bytes then stall so an idle worker hedges and wins.
                            out.write(expected, start, 1024);
                            out.flush();
                            try {
                                Thread.sleep(4000);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            }
                            out.write(expected, start + 1024, len - 1024);
                        } else {
                            out.write(expected, start, len);
                        }
                    } catch (java.io.IOException ignored) {
                        // Expected when hedge wins and closes the losing stream.
                    }
                    return;
                }
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        hub.start();

        String prevConc = System.getProperty("kompile.hf.download.concurrency");
        String prevChunk = System.getProperty("kompile.hf.download.chunkBytes");
        String prevMin = System.getProperty("kompile.hf.download.parallelMinBytes");
        String prevHedge = System.getProperty("kompile.hf.download.hedgeMinAgeMs");
        String prevStall = System.getProperty("kompile.hf.download.stallTimeoutMs");
        System.setProperty("kompile.hf.download.concurrency", "4");
        System.setProperty("kompile.hf.download.chunkBytes", Integer.toString(chunkSize));
        System.setProperty("kompile.hf.download.parallelMinBytes", "16384");
        System.setProperty("kompile.hf.download.hedgeMinAgeMs", "150");
        System.setProperty("kompile.hf.download.stallTimeoutMs", "10000");
        try {
            KompileModelManager manager = new KompileModelManager(tempDir);
            manager.setHuggingFaceBaseUrlForTest("http://127.0.0.1:" + hub.getAddress().getPort());

            List<KompileModelManager.DownloadProgress> events = new CopyOnWriteArrayList<>();
            long t0 = System.nanoTime();
            Path dir = manager.downloadPipelineModel("org/hedge-model", "main", null, null, events::add);
            long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            assertArrayEquals(expected, Files.readAllBytes(dir.resolve("model.gguf")));
            assertTrue(lastChunkHits.get() >= 2, "expected hedge request for slow tail chunk, got hits=" + lastChunkHits.get());
            assertTrue(elapsedMs < 3000L, "hedging should beat 4000ms straggler, took " + elapsedMs + "ms");
            KompileModelManager.DownloadProgress completed = events.stream()
                    .filter(e -> "completed".equals(e.phase()))
                    .findFirst().orElseThrow();
            assertEquals(payloadSize, completed.bytesDownloaded());
        } finally {
            restoreProp("kompile.hf.download.concurrency", prevConc);
            restoreProp("kompile.hf.download.chunkBytes", prevChunk);
            restoreProp("kompile.hf.download.parallelMinBytes", prevMin);
            restoreProp("kompile.hf.download.hedgeMinAgeMs", prevHedge);
            restoreProp("kompile.hf.download.stallTimeoutMs", prevStall);
            hub.stop(0);
            serverPool.shutdownNow();
        }
    }

    @Test
    void managedDownloaderOnlySendsAuthToHuggingFaceOriginHosts() throws Exception {
        assertTrue(ManagedModelArtifactDownloader.isHuggingFaceAuthHost(new URL("https://huggingface.co/foo")));
        assertTrue(ManagedModelArtifactDownloader.isHuggingFaceAuthHost(new URL("https://hf.co/foo")));
        assertFalse(ManagedModelArtifactDownloader.isHuggingFaceAuthHost(new URL("https://cdn-lfs.huggingface.co/foo")));
        assertFalse(ManagedModelArtifactDownloader.isHuggingFaceAuthHost(new URL("https://xethub.hf.co/foo")));
    }

    @Test
    void prefetchedRootTreeSkipsBlindCandidate404ProbesOnGgufRepo(@TempDir Path tempDir) throws Exception {
        byte[] ggufBytes = "GGUF-weight-payload".getBytes(StandardCharsets.UTF_8);
        byte[] tokBytes = "{\"version\":\"1.0\"}".getBytes(StandardCharsets.UTF_8);
        List<String> requestedResolvePaths = new CopyOnWriteArrayList<>();

        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/api/models/org/tree-skip-gguf/tree/main")) {
                byte[] body = """
                        [
                          {"type":"file","path":"tokenizer.json","size":17},
                          {"type":"file","path":"model-Q4_K_M.gguf","size":19}
                        ]
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.contains("/resolve/main/")) {
                requestedResolvePaths.add(path);
            }
            if (path.endsWith("/tokenizer.json")) {
                exchange.sendResponseHeaders(200, tokBytes.length);
                try (var out = exchange.getResponseBody()) { out.write(tokBytes); }
                return;
            }
            if (path.endsWith("/model-Q4_K_M.gguf")) {
                exchange.sendResponseHeaders(200, ggufBytes.length);
                try (var out = exchange.getResponseBody()) { out.write(ggufBytes); }
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        hub.start();
        try {
            KompileModelManager manager = new KompileModelManager(tempDir);
            manager.setHuggingFaceBaseUrlForTest("http://127.0.0.1:" + hub.getAddress().getPort());

            Path dir = manager.downloadPipelineModel("org/tree-skip-gguf", "main", null, null);
            assertArrayEquals(ggufBytes, Files.readAllBytes(dir.resolve("model-Q4_K_M.gguf")));
            assertArrayEquals(tokBytes, Files.readAllBytes(dir.resolve("tokenizer.json")));
            assertEquals(2, requestedResolvePaths.size(),
                    "Expected only the 2 files listed in tree API (no blind 404 probes), got: " + requestedResolvePaths);
        } finally {
            hub.stop(0);
        }
    }

    @Test
    void hop0XetDownloadsViaCasAndFallsBackToLegacyOnCasOutage(@TempDir Path tempDir) throws Exception {
        byte[] payload = new byte[32 * 1024];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) ((i * 29 + 7) & 0xFF);
        }
        byte[] encoded = ai.kompile.modelmanager.xet.XorbDecoder.encodeChunk(
                payload, ai.kompile.modelmanager.xet.XorbDecoder.COMPRESSION_BG4_LZ4);
        String fileId = "0".repeat(63) + "a";
        String xorbHash = "c".repeat(64);
        java.util.concurrent.atomic.AtomicBoolean breakCas = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicInteger legacyHits = new java.util.concurrent.atomic.AtomicInteger(0);

        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = hub.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/api/models/org/xet-mm/tree/main")) {
                byte[] body = ("[{\"type\":\"file\",\"path\":\"model.gguf\",\"size\":" + payload.length + "}]")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/org/xet-mm/resolve/main/model.gguf")) {
                exchange.getResponseHeaders().add("X-Xet-Hash", fileId);
                exchange.getResponseHeaders().add("X-Linked-Size", Integer.toString(payload.length));
                exchange.getResponseHeaders().add("Location", baseUrl + "/legacy/model.gguf");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            if (path.equals("/legacy/model.gguf")) {
                legacyHits.incrementAndGet();
                exchange.sendResponseHeaders(200, payload.length);
                try (var out = exchange.getResponseBody()) { out.write(payload); }
                return;
            }
            if (path.equals("/api/models/org/xet-mm/xet-read-token/main")) {
                if (breakCas.get()) {
                    exchange.sendResponseHeaders(503, -1);
                    exchange.close();
                    return;
                }
                long exp = System.currentTimeMillis() / 1000L + 3600L;
                byte[] body = ("{\"accessToken\":\"mm_tok\",\"exp\":" + exp
                        + ",\"casUrl\":\"" + baseUrl + "/cas\"}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/cas/v2/reconstructions/" + fileId)) {
                if (breakCas.get()) {
                    exchange.sendResponseHeaders(503, -1);
                    exchange.close();
                    return;
                }
                String json = """
                        {
                          "offset_into_first_range": 0,
                          "terms": [{"hash": "%s", "unpacked_length": %d, "range": {"start": 0, "end": 1}}],
                          "xorbs": {"%s": [{"url": "%s/cdn/x0", "ranges": [{"chunks": {"start": 0, "end": 1}, "bytes": {"start": 0, "end": %d}}]}]}
                        }
                        """.formatted(xorbHash, payload.length, xorbHash, baseUrl, encoded.length - 1);
                byte[] body = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/cdn/x0")) {
                exchange.getResponseHeaders().add("Content-Range", "bytes 0-" + (encoded.length - 1) + "/" + encoded.length);
                exchange.sendResponseHeaders(206, encoded.length);
                try (var out = exchange.getResponseBody()) { out.write(encoded); }
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        hub.start();

        String prevMin = System.getProperty(ai.kompile.modelmanager.xet.XetCasClient.XET_MIN_BYTES_PROP);
        System.setProperty(ai.kompile.modelmanager.xet.XetCasClient.XET_MIN_BYTES_PROP, "1024");
        try {
            KompileModelManager mm1 = new KompileModelManager(tempDir.resolve("run1"));
            mm1.setHuggingFaceBaseUrlForTest(baseUrl);
            Path dir1 = mm1.downloadPipelineModel("org/xet-mm", "main", null, null);
            assertArrayEquals(payload, Files.readAllBytes(dir1.resolve("model.gguf")));
            assertEquals(0, legacyHits.get(), "Happy-path Xet must bypass legacy fallback URL");

            breakCas.set(true);
            KompileModelManager mm2 = new KompileModelManager(tempDir.resolve("run2"));
            mm2.setHuggingFaceBaseUrlForTest(baseUrl);
            Path dir2 = mm2.downloadPipelineModel("org/xet-mm", "main", null, null);
            assertArrayEquals(payload, Files.readAllBytes(dir2.resolve("model.gguf")));
            assertTrue(legacyHits.get() >= 1, "CAS outage must fall back cleanly to legacy HTTP");
        } finally {
            restoreProp(ai.kompile.modelmanager.xet.XetCasClient.XET_MIN_BYTES_PROP, prevMin);
            hub.stop(0);
        }
    }
}
