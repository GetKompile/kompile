/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.modelmanager.xet;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XetCasClientTest {

    private static final String FILE_ID = "0".repeat(63) + "1";
    private static final String XORB_A = "a".repeat(64);
    private static final String XORB_B = "b".repeat(64);

    @Test
    void downloadsV2MultiRangeMultipartWithSharedChunkDedupAndCacheReuse(@TempDir Path tempDir) throws Exception {
        // Build Xorb A with 4 chunks (mixed compression):
        //   chunk 0 (LZ4), chunk 1 (BG4+LZ4), chunk 2 (None - skipped in multipart), chunk 3 (BG4+LZ4)
        byte[] a0 = "header-weights-repeat-".repeat(200).getBytes(StandardCharsets.UTF_8);
        byte[] a1 = floatChunk(2048, 1.0f);
        byte[] a2 = "unused-middle-chunk".repeat(100).getBytes(StandardCharsets.UTF_8);
        byte[] a3 = floatChunk(2048, 2.0f);

        byte[] ea0 = XorbDecoder.encodeChunk(a0, XorbDecoder.COMPRESSION_LZ4);
        byte[] ea1 = XorbDecoder.encodeChunk(a1, XorbDecoder.COMPRESSION_BG4_LZ4);
        byte[] ea2 = XorbDecoder.encodeChunk(a2, XorbDecoder.COMPRESSION_NONE);
        byte[] ea3 = XorbDecoder.encodeChunk(a3, XorbDecoder.COMPRESSION_BG4_LZ4);

        byte[] xorbABytes = concat(ea0, ea1, ea2, ea3);
        int a0End = ea0.length - 1;
        int a1End = ea0.length + ea1.length - 1;
        int a3Start = ea0.length + ea1.length + ea2.length;
        int a3End = xorbABytes.length - 1;

        // Build Xorb B with 2 chunks (LZ4 + None)
        byte[] b0 = "xorb-b-chunk-0-".repeat(300).getBytes(StandardCharsets.UTF_8);
        byte[] b1 = "xorb-b-chunk-1-".repeat(300).getBytes(StandardCharsets.UTF_8);
        byte[] eb0 = XorbDecoder.encodeChunk(b0, XorbDecoder.COMPRESSION_LZ4);
        byte[] eb1 = XorbDecoder.encodeChunk(b1, XorbDecoder.COMPRESSION_NONE);
        byte[] xorbBBytes = concat(eb0, eb1);

        // File reconstruction:
        //   Term 0: Xorb A [0, 2) -> a0 + a1
        //   Term 1: Xorb B [0, 2) -> b0 + b1
        //   Term 2: Xorb A [1, 2) -> a1 AGAIN (intra-file dedup sharing chunk 1 with Term 0!)
        //   Term 3: Xorb A [3, 4) -> a3 (second range in Xorb A's multi-range fetch!)
        byte[] expectedFile = concat(a0, a1, b0, b1, a1, a3);
        String expectedSha = sha256Hex(expectedFile);

        AtomicInteger xorbAHits = new AtomicInteger();
        AtomicInteger xorbBHits = new AtomicInteger();
        AtomicInteger tokenHits = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(4));
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;

        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/org/test-model/resolve/main/model.safetensors")) {
                exchange.getResponseHeaders().add("X-Xet-Hash", FILE_ID);
                exchange.getResponseHeaders().add("X-Linked-Size", Integer.toString(expectedFile.length));
                exchange.getResponseHeaders().add("Location", baseUrl + "/legacy-fallback");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            if (path.equals("/api/models/org/test-model/xet-read-token/main")) {
                tokenHits.incrementAndGet();
                long exp = System.currentTimeMillis() / 1000L + 3600L;
                byte[] body = ("{\"accessToken\":\"xet_tok_1\",\"exp\":" + exp
                        + ",\"casUrl\":\"" + baseUrl + "/cas\"}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
                return;
            }
            if (path.equals("/cas/v2/reconstructions/" + FILE_ID)) {
                assertEquals("Bearer xet_tok_1", exchange.getRequestHeaders().getFirst("Authorization"));
                String json = """
                        {
                          "offset_into_first_range": 0,
                          "terms": [
                            {"hash": "%s", "unpacked_length": %d, "range": {"start": 0, "end": 2}},
                            {"hash": "%s", "unpacked_length": %d, "range": {"start": 0, "end": 2}},
                            {"hash": "%s", "unpacked_length": %d, "range": {"start": 1, "end": 2}},
                            {"hash": "%s", "unpacked_length": %d, "range": {"start": 3, "end": 4}}
                          ],
                          "xorbs": {
                            "%s": [{
                              "url": "%s/cdn/xorbA?sig=ok",
                              "ranges": [
                                {"chunks": {"start": 0, "end": 2}, "bytes": {"start": 0, "end": %d}},
                                {"chunks": {"start": 3, "end": 4}, "bytes": {"start": %d, "end": %d}}
                              ]
                            }],
                            "%s": [{
                              "url": "%s/cdn/xorbB?sig=ok",
                              "ranges": [
                                {"chunks": {"start": 0, "end": 2}, "bytes": {"start": 0, "end": %d}}
                              ]
                            }]
                          }
                        }
                        """.formatted(
                        XORB_A, a0.length + a1.length,
                        XORB_B, b0.length + b1.length,
                        XORB_A, a1.length,
                        XORB_A, a3.length,
                        XORB_A, baseUrl, a1End, a3Start, a3End,
                        XORB_B, baseUrl, xorbBBytes.length - 1);
                byte[] body = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
                return;
            }
            if (path.equals("/cdn/xorbA")) {
                xorbAHits.incrementAndGet();
                String range = exchange.getRequestHeaders().getFirst("Range");
                assertEquals("bytes=0-" + a1End + "," + a3Start + "-" + a3End, range);
                String boundary = "xet_boundary_123";
                ByteArrayOutputStream mp = new ByteArrayOutputStream();
                mp.write(("--" + boundary + "\r\nContent-Type: application/octet-stream\r\n"
                        + "Content-Range: bytes 0-" + a1End + "/" + xorbABytes.length + "\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
                mp.write(xorbABytes, 0, a1End + 1);
                mp.write(("\r\n--" + boundary + "\r\nContent-Type: application/octet-stream\r\n"
                        + "Content-Range: bytes " + a3Start + "-" + a3End + "/" + xorbABytes.length + "\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
                mp.write(xorbABytes, a3Start, a3End - a3Start + 1);
                mp.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.ISO_8859_1));
                byte[] mpBytes = mp.toByteArray();
                exchange.getResponseHeaders().add("Content-Type", "multipart/byteranges; boundary=" + boundary);
                exchange.sendResponseHeaders(206, mpBytes.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(mpBytes); }
                return;
            }
            if (path.equals("/cdn/xorbB")) {
                xorbBHits.incrementAndGet();
                exchange.getResponseHeaders().add("Content-Range",
                        "bytes 0-" + (xorbBBytes.length - 1) + "/" + xorbBBytes.length);
                exchange.sendResponseHeaders(206, xorbBBytes.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(xorbBBytes); }
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();

        String prevMin = System.getProperty(XetCasClient.XET_MIN_BYTES_PROP);
        System.setProperty(XetCasClient.XET_MIN_BYTES_PROP, "1024");
        try {
            XetChunkCache cache = new XetChunkCache(tempDir.resolve("xet-cache"), 64L * 1024L * 1024L);
            XetCasClient client = new XetCasClient(null, cache);
            URI resolveUri = URI.create(baseUrl + "/org/test-model/resolve/main/model.safetensors");

            Path dest1 = tempDir.resolve("model-1.safetensors");
            XetCasClient.DownloadOutcome out1 = client.tryDownload(
                    resolveUri, dest1, "hf_secret", -1L, -1L, 4, true, null, null);

            assertTrue(out1.usedXet());
            assertEquals(expectedFile.length, out1.bytesWritten());
            assertEquals(expectedSha, out1.sha256Hex());
            assertArrayEquals(expectedFile, Files.readAllBytes(dest1));
            assertEquals(1, xorbAHits.get(), "Xorb A must be fetched in ONE multi-range request");
            assertEquals(1, xorbBHits.get());
            assertTrue(out1.wireBytesFetched() < expectedFile.length,
                    "Compressed Xet wire transfer should be smaller than uncompressed file");

            // Second download to a different file path should hit local XetChunkCache with ZERO CDN hits!
            Path dest2 = tempDir.resolve("model-2.safetensors");
            XetCasClient.DownloadOutcome out2 = client.tryDownload(
                    resolveUri, dest2, "hf_secret", -1L, -1L, 4, true, null, null);
            assertTrue(out2.usedXet());
            assertEquals(expectedSha, out2.sha256Hex());
            assertArrayEquals(expectedFile, Files.readAllBytes(dest2));
            assertEquals(1, xorbAHits.get(), "Second download must serve Xorb A from local dedup cache");
            assertEquals(1, xorbBHits.get(), "Second download must serve Xorb B from local dedup cache");
            assertEquals(0L, out2.wireBytesFetched());
            assertTrue(out2.cacheHits() >= 3);
            assertEquals(1, tokenHits.get(), "Read token should be reused from cache");
        } finally {
            restoreProp(XetCasClient.XET_MIN_BYTES_PROP, prevMin);
            server.stop(0);
        }
    }

    @Test
    void fallsBackToV1AndSupportsWindowedResumeAndExpiredSignedUrlRefresh(@TempDir Path tempDir) throws Exception {
        // 4 chunks of 40 KiB each = 160 KiB total; set windowBytes = 64 KiB so it spans 3 windows
        // with mid-chunk boundaries (offset_into_first_range > 0 on windows 2 & 3)!
        byte[] c0 = fillBytes(40 * 1024, 1);
        byte[] c1 = fillBytes(40 * 1024, 2);
        byte[] c2 = fillBytes(40 * 1024, 3);
        byte[] c3 = fillBytes(40 * 1024, 4);
        byte[] expectedFile = concat(c0, c1, c2, c3);

        byte[] e0 = XorbDecoder.encodeChunk(c0, XorbDecoder.COMPRESSION_LZ4);
        byte[] e1 = XorbDecoder.encodeChunk(c1, XorbDecoder.COMPRESSION_BG4_LZ4);
        byte[] e2 = XorbDecoder.encodeChunk(c2, XorbDecoder.COMPRESSION_NONE);
        byte[] e3 = XorbDecoder.encodeChunk(c3, XorbDecoder.COMPRESSION_LZ4);
        byte[] xorbBytes = concat(e0, e1, e2, e3);
        int[] chunkStarts = {0, e0.length, e0.length + e1.length, e0.length + e1.length + e2.length};
        int[] chunkEnds = {e0.length - 1, e0.length + e1.length - 1,
                e0.length + e1.length + e2.length - 1, xorbBytes.length - 1};
        int[] rawStarts = {0, 40 * 1024, 80 * 1024, 120 * 1024};

        AtomicInteger v2Hits = new AtomicInteger();
        AtomicInteger v1Hits = new AtomicInteger();
        AtomicBoolean failWindow2Once = new AtomicBoolean(true);
        AtomicBoolean expireUrlOnce = new AtomicBoolean(true);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(4));
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;

        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/org/window-model/resolve/main/weights.gguf")) {
                exchange.getResponseHeaders().add("X-Xet-Hash", FILE_ID);
                exchange.getResponseHeaders().add("X-Linked-Size", Integer.toString(expectedFile.length));
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            if (path.equals("/api/models/org/window-model/xet-read-token/main")) {
                long exp = System.currentTimeMillis() / 1000L + 3600L;
                byte[] body = ("{\"accessToken\":\"tok_v1\",\"exp\":" + exp
                        + ",\"casUrl\":\"" + baseUrl + "/cas\"}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
                return;
            }
            if (path.equals("/cas/v2/reconstructions/" + FILE_ID)) {
                v2Hits.incrementAndGet();
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            if (path.equals("/cas/v1/reconstructions/" + FILE_ID)) {
                v1Hits.incrementAndGet();
                String range = exchange.getRequestHeaders().getFirst("Range");
                long rStart = 0;
                long rEnd = expectedFile.length - 1L;
                if (range != null && range.startsWith("bytes=")) {
                    String[] parts = range.substring(6).split("-", 2);
                    rStart = Long.parseLong(parts[0]);
                    rEnd = Math.min(expectedFile.length - 1L, Long.parseLong(parts[1]));
                }
                if (rStart >= expectedFile.length) {
                    exchange.sendResponseHeaders(416, -1);
                    exchange.close();
                    return;
                }
                // Simulate hard network crash on first attempt at window 2 (rStart == 65536) to test .xet.meta resume!
                if (rStart == 65536L && failWindow2Once.compareAndSet(true, false)) {
                    exchange.sendResponseHeaders(500, -1);
                    exchange.close();
                    return;
                }
                int cStart = (int) (rStart / (40 * 1024));
                int cEnd = Math.min(4, (int) (rEnd / (40 * 1024)) + 1);
                long offsetIntoFirst = rStart - rawStarts[cStart];
                long unpacked = (long) (cEnd - cStart) * 40L * 1024L;
                String sig = (rStart == 0L && expireUrlOnce.compareAndSet(true, false)) ? "expired" : "fresh";
                String json = """
                        {
                          "offset_into_first_range": %d,
                          "terms": [
                            {"hash": "%s", "unpacked_length": %d, "range": {"start": %d, "end": %d}}
                          ],
                          "fetch_info": {
                            "%s": [{
                              "range": {"start": %d, "end": %d},
                              "url": "%s/cdn/xorb?sig=%s",
                              "url_range": {"start": %d, "end": %d}
                            }]
                          }
                        }
                        """.formatted(
                        offsetIntoFirst, XORB_A, unpacked, cStart, cEnd,
                        XORB_A, cStart, cEnd, baseUrl, sig, chunkStarts[cStart], chunkEnds[cEnd - 1]);
                byte[] body = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
                return;
            }
            if (path.equals("/cdn/xorb")) {
                if ("sig=expired".equals(exchange.getRequestURI().getQuery())) {
                    exchange.sendResponseHeaders(403, -1);
                    exchange.close();
                    return;
                }
                String range = exchange.getRequestHeaders().getFirst("Range");
                String[] parts = range.substring(6).split("-", 2);
                int s = Integer.parseInt(parts[0]);
                int e = Integer.parseInt(parts[1]);
                int len = e - s + 1;
                exchange.getResponseHeaders().add("Content-Range", "bytes " + s + "-" + e + "/" + xorbBytes.length);
                exchange.sendResponseHeaders(206, len);
                try (OutputStream os = exchange.getResponseBody()) { os.write(xorbBytes, s, len); }
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();

        String prevMin = System.getProperty(XetCasClient.XET_MIN_BYTES_PROP);
        String prevWin = System.getProperty(XetCasClient.XET_WINDOW_BYTES_PROP);
        System.setProperty(XetCasClient.XET_MIN_BYTES_PROP, "1024");
        System.setProperty(XetCasClient.XET_WINDOW_BYTES_PROP, "65536"); // 64 KiB windows
        try {
            // Disable chunk cache to verify windowed resume + signed URL refresh over network
            XetCasClient client = new XetCasClient(null, new XetChunkCache(tempDir.resolve("no-cache"), 0L));
            URI uri = URI.create(baseUrl + "/org/window-model/resolve/main/weights.gguf");
            Path dest = tempDir.resolve("weights.gguf");

            XetCasClient.DownloadOutcome outcome = client.tryDownload(
                    uri, dest, null, -1L, -1L, 4, false, null, null);
            assertTrue(outcome.usedXet());
            assertEquals(expectedFile.length, outcome.bytesWritten());
            assertArrayEquals(expectedFile, Files.readAllBytes(dest));
            assertEquals(1, v2Hits.get(), "Client must cache v1 fallback after first 404 on /v2/");
            assertTrue(v1Hits.get() >= 4, "Expected v1 windowed + refresh + retry calls");
        } finally {
            restoreProp(XetCasClient.XET_MIN_BYTES_PROP, prevMin);
            restoreProp(XetCasClient.XET_WINDOW_BYTES_PROP, prevWin);
            server.stop(0);
        }
    }

    @Test
    void cacheEvictsOldestEntriesWhenExceedingMaxBytes(@TempDir Path tempDir) throws Exception {
        XetChunkCache cache = new XetChunkCache(tempDir.resolve("lru"), 2500L);
        byte[] e1 = XorbDecoder.encodeChunk(fillBytes(1000, 1), XorbDecoder.COMPRESSION_NONE);
        byte[] e2 = XorbDecoder.encodeChunk(fillBytes(1000, 2), XorbDecoder.COMPRESSION_NONE);
        byte[] e3 = XorbDecoder.encodeChunk(fillBytes(1000, 3), XorbDecoder.COMPRESSION_NONE);

        String h1 = "1".repeat(64);
        String h2 = "2".repeat(64);
        String h3 = "3".repeat(64);
        cache.put(h1, 0, 1, e1);
        Thread.sleep(15);
        cache.put(h2, 0, 1, e2);
        Thread.sleep(15);
        cache.put(h3, 0, 1, e3);
        cache.evictIfNeeded();

        // Total 3024 > 2500, target = 2125 -> oldest (h1) must be evicted, newest (h3) retained.
        assertEquals(null, cache.get(h1, 0, 1));
        assertArrayEquals(e3, cache.get(h3, 0, 1));
    }

    @Test
    void rejectsCorruptUnpackedLengthMismatch(@TempDir Path tempDir) throws Exception {
        byte[] c0 = fillBytes(4096, 9);
        byte[] e0 = XorbDecoder.encodeChunk(c0, XorbDecoder.COMPRESSION_NONE);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/cas/v2/reconstructions/" + FILE_ID)) {
                // Deliberately lie about unpacked_length (4096 vs 9999)
                String json = """
                        {
                          "offset_into_first_range": 0,
                          "terms": [{"hash": "%s", "unpacked_length": 9999, "range": {"start": 0, "end": 1}}],
                          "xorbs": {"%s": [{"url": "%s/cdn/x0", "ranges": [{"chunks": {"start": 0, "end": 1}, "bytes": {"start": 0, "end": %d}}]}]}
                        }
                        """.formatted(XORB_A, XORB_A, baseUrl, e0.length - 1);
                byte[] body = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
                return;
            }
            if (path.equals("/cdn/x0")) {
                exchange.getResponseHeaders().add("Content-Range", "bytes 0-" + (e0.length - 1) + "/" + e0.length);
                exchange.sendResponseHeaders(206, e0.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(e0); }
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        try {
            XetCasClient client = new XetCasClient(null, new XetChunkCache(tempDir.resolve("c"), 0L));
            XetCasClient.CachedToken tok = new XetCasClient.CachedToken("t", System.currentTimeMillis() / 1000L + 3600, baseUrl + "/cas");
            assertThrows(IOException.class, () -> client.downloadByFileId(
                    null, FILE_ID, null, tok, tempDir.resolve("bad.bin"), -1L, -1L, 2, false, null, null));
        } finally {
            server.stop(0);
        }
    }

    private static byte[] floatChunk(int numFloats, float base) {
        ByteBuffer bb = ByteBuffer.allocate(numFloats * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < numFloats; i++) {
            bb.putFloat(base + (i % 32) * 0.001f);
        }
        return bb.array();
    }

    private static byte[] fillBytes(int len, int seed) {
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            out[i] = (byte) ((i * 31 + seed * 17) & 0xFF);
        }
        return out;
    }

    private static byte[] concat(byte[]... parts) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.write(p);
        }
        return out.toByteArray();
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(data));
    }

    private static void restoreProp(String key, String prev) {
        if (prev == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, prev);
        }
    }
}
