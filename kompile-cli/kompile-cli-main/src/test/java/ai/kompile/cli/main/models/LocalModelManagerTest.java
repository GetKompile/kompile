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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock("java.lang.System.properties")
class LocalModelManagerTest {

    @TempDir
    Path temp;

    @Test
    void searchesDownloadsListsStatusAndRemovesHuggingFaceModels() throws Exception {
        Path home = Files.createDirectories(temp.resolve("home"));
        Path install = Files.createDirectories(temp.resolve("install"));
        Path cacheDir = Files.createDirectories(temp.resolve("hf-cache"));

        // Stage dummy runtime + serving markers
        Files.createDirectories(install.resolve("lib"));
        Files.writeString(install.resolve("lib/kompile-local-runtime.jar"), "rt", StandardCharsets.UTF_8);
        Files.writeString(install.resolve("lib/kompile-model-serving.jar"), "srv", StandardCharsets.UTF_8);

        byte[] ggufBytes = "GGUF-DUMMY-Q4KM-WEIGHTS".getBytes(StandardCharsets.UTF_8);
        byte[] tokBytes = "{\"version\":\"1.0\"}".getBytes(StandardCharsets.UTF_8);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;

        server.createContext("/api/models", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body;
            if (path.endsWith("/tree/main")) {
                body = """
                        [
                          {"type":"file","path":"qwen2.5-0.5b-instruct-q8_0.gguf","size":900000},
                          {"type":"file","path":"qwen2.5-0.5b-instruct-q4_k_m.gguf","size":%d},
                          {"type":"file","path":"tokenizer.json","size":%d}
                        ]
                        """.formatted(ggufBytes.length, tokBytes.length);
            } else {
                body = """
                        [
                          {
                            "id": "Qwen/Qwen2.5-0.5B-Instruct-GGUF",
                            "downloads": 125000,
                            "likes": 420,
                            "pipeline_tag": "text-generation",
                            "gated": false,
                            "private": false,
                            "tags": ["gguf", "qwen2"]
                          }
                        ]
                        """;
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.createContext("/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/", exchange -> {
            String p = exchange.getRequestURI().getPath();
            byte[] data = p.endsWith("q4_k_m.gguf") ? ggufBytes : tokBytes;
            exchange.sendResponseHeaders(200, data.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(data);
            }
        });
        server.start();

        String prevHfBase = System.getProperty(HuggingFaceModelSearch.HF_API_BASE_PROP);
        String prevCache = System.getProperty(LocalModelManagerService.CACHE_DIR_PROP);
        String prevStaging = System.getProperty(LocalModelManagerService.STAGING_URL_PROP);
        System.setProperty(HuggingFaceModelSearch.HF_API_BASE_PROP, baseUrl);
        System.setProperty(LocalModelManagerService.CACHE_DIR_PROP, cacheDir.toString());
        System.setProperty(LocalModelManagerService.STAGING_URL_PROP, "http://127.0.0.1:1");
        try {
            ObjectNode search1 = LocalModelManagerService.searchHuggingFace(home, install, "Qwen2.5", true, 10);
            assertTrue(search1.path("ok").asBoolean());
            assertEquals(1, search1.path("count").asInt());
            JsonNode first = search1.path("models").get(0);
            assertEquals("Qwen/Qwen2.5-0.5B-Instruct-GGUF", first.path("id").asText());
            assertTrue(first.path("ggufReady").asBoolean());
            assertFalse(first.path("cachedLocally").asBoolean());

            // Download via pure-Java HF fallback with structured byte progress
            java.util.List<LocalModelDownloadProgress> progressEvents = new java.util.ArrayList<>();
            ObjectNode dl = LocalModelManagerService.downloadFromHuggingFace(
                    home, "Qwen/Qwen2.5-0.5B-Instruct-GGUF", "main", null, progressEvents::add);
            assertTrue(dl.path("ok").asBoolean());
            assertTrue(dl.path("sizeBytes").asLong() >= ggufBytes.length);
            assertFalse(progressEvents.isEmpty(), "Expected byte-level download progress events");
            assertEquals("resolving", progressEvents.get(0).phase());
            assertTrue(progressEvents.stream().anyMatch(e ->
                    "downloading".equals(e.phase())
                            && "qwen2.5-0.5b-instruct-q4_k_m.gguf".equals(e.fileName())
                            && e.fileBytesDownloaded() == ggufBytes.length
                            && e.fileTotalBytes() == ggufBytes.length
                            && e.totalFiles() == 2));
            LocalModelDownloadProgress lastProgress = progressEvents.get(progressEvents.size() - 1);
            assertEquals("completed", lastProgress.phase());
            assertEquals(ggufBytes.length + "{\"version\":\"1.0\"}".length(), lastProgress.bytesDownloaded());
            ObjectNode jsonEvt = lastProgress.toJsonEvent(
                    ai.kompile.cli.common.util.JsonUtils.standardMapper(),
                    "Qwen/Qwen2.5-0.5B-Instruct-GGUF",
                    System.nanoTime() - 500_000_000L);
            assertEquals("progress", jsonEvt.path("type").asText());
            assertEquals(100.0, jsonEvt.path("percent").asDouble(), 0.1);
            assertTrue(jsonEvt.path("bytesPerSecond").asLong() > 0L);
            Path cachedDir = Path.of(dl.path("directory").asText());
            assertTrue(Files.isRegularFile(cachedDir.resolve("qwen2.5-0.5b-instruct-q4_k_m.gguf")));
            assertTrue(Files.isRegularFile(cachedDir.resolve("tokenizer.json")));

            // List now finds the cached HuggingFace model
            ObjectNode list = LocalModelManagerService.list(home, install);
            assertTrue(list.path("ok").asBoolean());
            assertTrue(list.path("count").asInt() >= 1);
            boolean found = false;
            for (JsonNode m : list.path("models")) {
                if ("Qwen/Qwen2.5-0.5B-Instruct-GGUF".equals(m.path("id").asText())) {
                    found = true;
                    assertEquals("huggingface-cache", m.path("source").asText());
                    assertTrue(m.path("removable").asBoolean());
                }
            }
            assertTrue(found, list.toPrettyString());

            // Second search annotates cachedLocally=true
            ObjectNode search2 = LocalModelManagerService.searchHuggingFace(home, install, "Qwen2.5", true, 10);
            assertTrue(search2.path("models").get(0).path("cachedLocally").asBoolean());

            // Status reports local runtime & serving ready
            ObjectNode status = LocalModelManagerService.status(home, install);
            assertTrue(status.path("localRuntimeInstalled").asBoolean());
            assertTrue(status.path("modelServingInstalled").asBoolean());
            assertTrue(status.path("installedCount").asInt() >= 1);

            // Remove refuses traversal
            assertThrows(IOException.class, () ->
                    LocalModelManagerService.removeCachedModel(home, "../outside"));

            // Remove deletes cached model cleanly
            ObjectNode removed = LocalModelManagerService.removeCachedModel(home, "Qwen/Qwen2.5-0.5B-Instruct-GGUF");
            assertTrue(removed.path("ok").asBoolean());
            assertFalse(Files.exists(cachedDir));
        } finally {
            server.stop(0);
            restoreProp(HuggingFaceModelSearch.HF_API_BASE_PROP, prevHfBase);
            restoreProp(LocalModelManagerService.CACHE_DIR_PROP, prevCache);
            restoreProp(LocalModelManagerService.STAGING_URL_PROP, prevStaging);
        }
    }

    private static void restoreProp(String key, String prev) {
        if (prev == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, prev);
        }
    }
}
