/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.install;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.nd4j.common.io.ResumableDownloader;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResumableDownloaderOptimizationTest {

    @Test
    void parallelRangeDownloadUsesMultipleConcurrentStreamsWithoutExtraHeadRequest(@TempDir Path tempDir)
            throws Exception {
        byte[] payload = deterministicPayload(1024 * 1024); // 1 MiB
        String expectedSha = sha256(payload);
        String etag = "\"parallel-v1\"";

        AtomicInteger headCount = new AtomicInteger();
        AtomicInteger rangeRequests = new AtomicInteger();
        AtomicInteger activeInFlight = new AtomicInteger();
        AtomicInteger peakConcurrent = new AtomicInteger();
        AtomicBoolean sawIfRange = new AtomicBoolean();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.createContext("/artifact.bin", exchange -> {
            if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
                headCount.incrementAndGet();
                exchange.sendResponseHeaders(405, -1);
                exchange.close();
                return;
            }
            int current = activeInFlight.incrementAndGet();
            peakConcurrent.accumulateAndGet(current, Math::max);
            try {
                // Brief delay so concurrent workers overlap measurably.
                Thread.sleep(25);
                String rangeHeader = exchange.getRequestHeaders().getFirst("Range");
                String ifRange = exchange.getRequestHeaders().getFirst("If-Range");
                if (etag.equals(ifRange)) {
                    sawIfRange.set(true);
                }
                serveByteRange(exchange, payload, etag, true, rangeHeader, rangeRequests);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                activeInFlight.decrementAndGet();
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            Path dest = tempDir.resolve("artifact.bin");
            ResumableDownloader downloader = new ResumableDownloader();
            ResumableDownloader.DownloadPolicy policy = ResumableDownloader.DownloadPolicy.builder()
                    .parallelConnections(4)
                    .minParallelBytes(256 * 1024)
                    .parallelChunkBytes(128 * 1024) // 8 chunks
                    .connectTimeout(Duration.ofSeconds(5))
                    .readIdleTimeout(Duration.ofSeconds(10))
                    .build();
            ResumableDownloader.DownloadResult result = downloader.download(
                    ResumableDownloader.DownloadRequest.builder(
                                    URI.create("http://127.0.0.1:" + port + "/artifact.bin"), dest)
                            .expectedSha256(expectedSha)
                            .build(),
                    policy,
                    event -> { },
                    new ResumableDownloader.CancellationHandle());

            assertEquals(0, headCount.get(), "Should never issue extra HEAD probe");
            assertTrue(rangeRequests.get() >= 7, "Expected >= 7 range chunk requests, got " + rangeRequests.get());
            assertTrue(peakConcurrent.get() >= 2, "Expected concurrent connections >= 2, got " + peakConcurrent.get());
            assertTrue(sawIfRange.get(), "Range requests must send If-Range validator");
            assertEquals(payload.length, result.getBytes());
            assertEquals(expectedSha, result.getSha256());
            assertFalse(result.isResumed());
            assertArrayEquals(payload, Files.readAllBytes(dest));
            assertFalse(Files.exists(dest.resolveSibling("artifact.bin.partial")));
            assertFalse(Files.exists(dest.resolveSibling("artifact.bin.partial.metadata")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void parallelDownloadResumesOnlyMissingChunksAfterCancellation(@TempDir Path tempDir) throws Exception {
        byte[] payload = deterministicPayload(1024 * 1024); // 1 MiB -> 8 chunks of 128 KiB
        String expectedSha = sha256(payload);
        String etag = "\"resume-parallel-v1\"";

        AtomicBoolean firstPhase = new AtomicBoolean(true);
        AtomicInteger completedRangesInPhase1 = new AtomicInteger();
        Set<String> phase1CompletedRanges = ConcurrentHashMap.newKeySet();
        Set<String> phase2RequestedRanges = ConcurrentHashMap.newKeySet();
        ResumableDownloader.CancellationHandle cancel1 = new ResumableDownloader.CancellationHandle();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.createContext("/resume.bin", exchange -> {
            String rangeHeader = exchange.getRequestHeaders().getFirst("Range");
            if (firstPhase.get()) {
                if (rangeHeader != null && completedRangesInPhase1.incrementAndGet() >= 4) {
                    // Cancel mid-download once several chunks have already been persisted.
                    cancel1.cancel();
                    exchange.close();
                    return;
                }
                serveByteRange(exchange, payload, etag, true, rangeHeader, new AtomicInteger());
                if (rangeHeader != null) {
                    phase1CompletedRanges.add(rangeHeader);
                }
            } else {
                if (rangeHeader != null) {
                    phase2RequestedRanges.add(rangeHeader);
                }
                serveByteRange(exchange, payload, etag, true, rangeHeader, new AtomicInteger());
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            Path dest = tempDir.resolve("resume.bin");
            ResumableDownloader downloader = new ResumableDownloader();
            ResumableDownloader.DownloadPolicy policy = ResumableDownloader.DownloadPolicy.builder()
                    .parallelConnections(2)
                    .minParallelBytes(256 * 1024)
                    .parallelChunkBytes(128 * 1024)
                    .maxAttempts(2)
                    .initialBackoff(Duration.ofMillis(10))
                    .maxBackoff(Duration.ofMillis(20))
                    .build();
            ResumableDownloader.DownloadRequest req = ResumableDownloader.DownloadRequest.builder(
                            URI.create("http://127.0.0.1:" + port + "/resume.bin"), dest)
                    .expectedSha256(expectedSha)
                    .build();

            assertThrows(ResumableDownloader.DownloadCancelledException.class,
                    () -> downloader.download(req, policy, event -> { }, cancel1));

            long resumable = downloader.resumableBytes(req);
            assertTrue(resumable >= 128 * 1024 && resumable < payload.length,
                    "Expected partial parallel progress, got resumableBytes=" + resumable);

            // Resume phase: should only download missing chunks, never all 8.
            firstPhase.set(false);
            ResumableDownloader.DownloadResult result = downloader.download(
                    req, policy, event -> { }, new ResumableDownloader.CancellationHandle());

            assertTrue(result.isResumed(), "Second invocation should resume existing parallel state");
            assertEquals(expectedSha, result.getSha256());
            assertArrayEquals(payload, Files.readAllBytes(dest));
            assertTrue(phase2RequestedRanges.size() < 8,
                    "Expected fewer than 8 chunk requests on resume, got " + phase2RequestedRanges.size());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void parallelDownloadRetriesOnlyFailingChunkAndReresolvesExpiredRedirect(@TempDir Path tempDir)
            throws Exception {
        byte[] payload = deterministicPayload(768 * 1024); // 6 chunks of 128 KiB
        String expectedSha = sha256(payload);
        String etag = "\"redirect-v1\"";

        AtomicInteger redirectCount = new AtomicInteger();
        AtomicBoolean injected503 = new AtomicBoolean(false);
        AtomicBoolean expiredV1 = new AtomicBoolean(false);
        AtomicInteger v2Hits = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.createContext("/entry.bin", exchange -> {
            int n = redirectCount.incrementAndGet();
            String target = (n == 1) ? "/cdn/v1/entry.bin" : "/cdn/v2/entry.bin";
            exchange.getResponseHeaders().add("Location", target);
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/cdn/v1/entry.bin", exchange -> {
            String rangeHeader = exchange.getRequestHeaders().getFirst("Range");
            if (rangeHeader != null && expiredV1.compareAndSet(false, true)) {
                // Simulate expired signed CDN URL on first range chunk!
                exchange.sendResponseHeaders(403, -1);
                exchange.close();
                return;
            }
            serveByteRange(exchange, payload, etag, true, rangeHeader, new AtomicInteger());
        });
        server.createContext("/cdn/v2/entry.bin", exchange -> {
            v2Hits.incrementAndGet();
            String rangeHeader = exchange.getRequestHeaders().getFirst("Range");
            if (rangeHeader != null && injected503.compareAndSet(false, true)) {
                exchange.sendResponseHeaders(503, -1);
                exchange.close();
                return;
            }
            serveByteRange(exchange, payload, etag, true, rangeHeader, new AtomicInteger());
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            Path dest = tempDir.resolve("entry.bin");
            ResumableDownloader downloader = new ResumableDownloader();
            ResumableDownloader.DownloadPolicy policy = ResumableDownloader.DownloadPolicy.builder()
                    .parallelConnections(4)
                    .minParallelBytes(256 * 1024)
                    .parallelChunkBytes(128 * 1024)
                    .maxAttempts(4)
                    .initialBackoff(Duration.ofMillis(10))
                    .maxBackoff(Duration.ofMillis(30))
                    .build();
            ResumableDownloader.DownloadResult result = downloader.download(
                    ResumableDownloader.DownloadRequest.builder(
                                    URI.create("http://127.0.0.1:" + port + "/entry.bin"), dest)
                            .expectedSha256(expectedSha)
                            .build(),
                    policy,
                    event -> { },
                    new ResumableDownloader.CancellationHandle());

            assertEquals(expectedSha, result.getSha256());
            assertArrayEquals(payload, Files.readAllBytes(dest));
            assertTrue(expiredV1.get(), "Expected 403 expiration trigger on /cdn/v1");
            assertTrue(v2Hits.get() >= 1, "Expected re-resolution to /cdn/v2 after 403");
            assertTrue(injected503.get(), "Expected transient 503 recovery on /cdn/v2");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fallsBackToSingleStreamWithInlineSha256WhenServerLacksAcceptRanges(@TempDir Path tempDir)
            throws Exception {
        byte[] payload = deterministicPayload(512 * 1024);
        String expectedSha = sha256(payload);
        AtomicInteger requestCount = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/single.bin", exchange -> {
            requestCount.incrementAndGet();
            serveByteRange(exchange, payload, "\"single-v1\"", false, null, new AtomicInteger());
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            Path dest = tempDir.resolve("single.bin");
            ResumableDownloader downloader = new ResumableDownloader();
            ResumableDownloader.DownloadPolicy policy = ResumableDownloader.DownloadPolicy.builder()
                    .parallelConnections(4)
                    .minParallelBytes(128 * 1024)
                    .parallelChunkBytes(128 * 1024)
                    .build();
            ResumableDownloader.DownloadResult result = downloader.download(
                    ResumableDownloader.DownloadRequest.builder(
                                    URI.create("http://127.0.0.1:" + port + "/single.bin"), dest)
                            .expectedSha256(expectedSha)
                            .build(),
                    policy,
                    event -> { },
                    new ResumableDownloader.CancellationHandle());

            assertEquals(1, requestCount.get(), "Single-stream fallback should take exactly 1 HTTP request");
            assertEquals(expectedSha, result.getSha256());
            assertArrayEquals(payload, Files.readAllBytes(dest));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void parallelConnectionsSignificantlyOutperformsSingleStreamOnThrottledConnections(@TempDir Path tempDir)
            throws Exception {
        byte[] payload = deterministicPayload(512 * 1024); // 8 chunks of 64 KiB
        String expectedSha = sha256(payload);
        String etag = "\"bench-v1\"";

        // Simulate a per-connection rate-shaped CDN (~120ms per 64 KiB chunk per TCP stream).
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.createContext("/throttled.bin", exchange -> {
            String rangeHeader = exchange.getRequestHeaders().getFirst("Range");
            exchange.getResponseHeaders().add("ETag", etag);
            exchange.getResponseHeaders().add("Accept-Ranges", "bytes");
            int start = 0;
            int end = payload.length - 1;
            int status = 200;
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                String spec = rangeHeader.substring("bytes=".length());
                String[] parts = spec.split("-", 2);
                start = Integer.parseInt(parts[0]);
                end = parts[1].isEmpty() ? payload.length - 1 : Integer.parseInt(parts[1]);
                status = 206;
                exchange.getResponseHeaders().add("Content-Range",
                        "bytes " + start + "-" + end + "/" + payload.length);
            }
            int len = end - start + 1;
            exchange.sendResponseHeaders(status, len);
            try (OutputStream os = exchange.getResponseBody()) {
                int pos = start;
                while (pos <= end) {
                    int step = Math.min(32 * 1024, end - pos + 1);
                    os.write(payload, pos, step);
                    os.flush();
                    pos += step;
                    Thread.sleep(45); // ~700 KB/s per connection
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // Expected when Worker 0 disconnects after reading chunk 0 of 200 OK.
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            URI uri = URI.create("http://127.0.0.1:" + port + "/throttled.bin");
            ResumableDownloader downloader = new ResumableDownloader();

            long t0 = System.nanoTime();
            ResumableDownloader.DownloadResult singleResult = downloader.download(
                    ResumableDownloader.DownloadRequest.builder(uri, tempDir.resolve("single.bin"))
                            .expectedSha256(expectedSha).build(),
                    ResumableDownloader.DownloadPolicy.builder().parallelConnections(1).build(),
                    event -> { },
                    new ResumableDownloader.CancellationHandle());
            long singleMs = (System.nanoTime() - t0) / 1_000_000L;

            long t1 = System.nanoTime();
            ResumableDownloader.DownloadResult parallelResult = downloader.download(
                    ResumableDownloader.DownloadRequest.builder(uri, tempDir.resolve("parallel.bin"))
                            .expectedSha256(expectedSha).build(),
                    ResumableDownloader.DownloadPolicy.builder()
                            .parallelConnections(4)
                            .minParallelBytes(128 * 1024)
                            .parallelChunkBytes(64 * 1024)
                            .build(),
                    event -> { },
                    new ResumableDownloader.CancellationHandle());
            long parallelMs = (System.nanoTime() - t1) / 1_000_000L;

            assertEquals(expectedSha, singleResult.getSha256());
            assertEquals(expectedSha, parallelResult.getSha256());
            assertTrue(parallelMs * 2 < singleMs,
                    "Expected 4-connection parallel download to be >2x faster than single stream (single="
                            + singleMs + "ms, parallel=" + parallelMs + "ms)");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void parallelDownloadHedgesSlowStragglerAndHashesInline(@TempDir Path tempDir) throws Exception {
        byte[] payload = deterministicPayload(512 * 1024); // 4 chunks of 128 KiB
        String expectedSha = sha256(payload);
        String etag = "\"hedge-v1\"";

        AtomicInteger lastChunkHits = new AtomicInteger();
        AtomicBoolean sawInlineVerify = new AtomicBoolean(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.createContext("/straggler.bin", exchange -> {
            String rangeHeader = exchange.getRequestHeaders().getFirst("Range");
            if (rangeHeader != null && rangeHeader.startsWith("bytes=393216-")) {
                int hit = lastChunkHits.incrementAndGet();
                if (hit == 1) {
                    // Stall the primary socket on the final chunk for 6 seconds so an idle worker
                    // hedges it after HEDGE_MIN_AGE_NANOS (1.5s) and finishes quickly.
                    try {
                        Thread.sleep(6000);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            serveByteRange(exchange, payload, etag, true, rangeHeader, new AtomicInteger());
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            Path dest = tempDir.resolve("straggler.bin");
            ResumableDownloader downloader = new ResumableDownloader();
            ResumableDownloader.DownloadPolicy policy = ResumableDownloader.DownloadPolicy.builder()
                    .parallelConnections(4)
                    .minParallelBytes(128 * 1024)
                    .parallelChunkBytes(128 * 1024)
                    .build();
            long t0 = System.nanoTime();
            ResumableDownloader.DownloadResult result = downloader.download(
                    ResumableDownloader.DownloadRequest.builder(
                                    URI.create("http://127.0.0.1:" + port + "/straggler.bin"), dest)
                            .expectedSha256(expectedSha)
                            .build(),
                    policy,
                    event -> {
                        if (event.getType() == ResumableDownloader.EventType.VERIFY
                                && event.getMessage() != null
                                && event.getMessage().contains("inline")) {
                            sawInlineVerify.set(true);
                        }
                    },
                    new ResumableDownloader.CancellationHandle());
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

            assertEquals(expectedSha, result.getSha256());
            assertArrayEquals(payload, Files.readAllBytes(dest));
            assertTrue(lastChunkHits.get() >= 2, "Expected speculative hedge request for stalled final chunk");
            assertTrue(elapsedMs < 4500, "Expected hedge to bypass 6s straggler stall (took " + elapsedMs + "ms)");
            assertTrue(sawInlineVerify.get(), "Expected pipelined inline SHA-256 verification on parallel download");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void stripsAuthorizationHeaderOnCrossOriginRedirect(@TempDir Path tempDir) throws Exception {
        byte[] payload = deterministicPayload(64 * 1024);
        String expectedSha = sha256(payload);

        java.util.concurrent.atomic.AtomicReference<String> originAuth = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> cdnAuth = new java.util.concurrent.atomic.AtomicReference<>();

        HttpServer cdnServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cdnServer.createContext("/blob.bin", exchange -> {
            cdnAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            serveByteRange(exchange, payload, "\"cdn-v1\"", true, null, new AtomicInteger());
        });
        cdnServer.start();

        HttpServer originServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int cdnPort = cdnServer.getAddress().getPort();
        originServer.createContext("/entry.bin", exchange -> {
            originAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + cdnPort + "/blob.bin");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        originServer.start();

        try {
            int originPort = originServer.getAddress().getPort();
            Path dest = tempDir.resolve("auth-redirect.bin");
            ResumableDownloader downloader = new ResumableDownloader();
            ResumableDownloader.DownloadResult result = downloader.download(
                    ResumableDownloader.DownloadRequest.builder(
                                    URI.create("http://127.0.0.1:" + originPort + "/entry.bin"), dest)
                            .header("Authorization", "Bearer secret-token")
                            .expectedSha256(expectedSha)
                            .build(),
                    ResumableDownloader.DownloadPolicy.defaults(),
                    event -> { },
                    new ResumableDownloader.CancellationHandle());

            assertEquals(expectedSha, result.getSha256());
            assertArrayEquals(payload, Files.readAllBytes(dest));
            assertEquals("Bearer secret-token", originAuth.get(), "Origin must receive Authorization header");
            assertEquals(null, cdnAuth.get(), "Cross-origin redirect target must NOT receive Authorization header");
        } finally {
            originServer.stop(0);
            cdnServer.stop(0);
        }
    }

    @Test
    void computeSha256FalseSkipsHashingUnlessExpectedShaProvided(@TempDir Path tempDir) throws Exception {
        byte[] payload = deterministicPayload(512 * 1024);
        String expectedSha = sha256(payload);
        String etag = "\"nosha-v1\"";

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.createContext("/model.bin", exchange -> {
            String rangeHeader = exchange.getRequestHeaders().getFirst("Range");
            serveByteRange(exchange, payload, etag, true, rangeHeader, new AtomicInteger());
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            URI uri = URI.create("http://127.0.0.1:" + port + "/model.bin");
            ResumableDownloader downloader = new ResumableDownloader();
            ResumableDownloader.DownloadPolicy noShaPolicy = ResumableDownloader.DownloadPolicy.builder()
                    .parallelConnections(4)
                    .minParallelBytes(128 * 1024)
                    .parallelChunkBytes(128 * 1024)
                    .computeSha256(false)
                    .build();

            Path destNoSha = tempDir.resolve("nosha.bin");
            AtomicBoolean sawShaVerifyWhenDisabled = new AtomicBoolean(false);
            ResumableDownloader.DownloadResult noShaResult = downloader.download(
                    ResumableDownloader.DownloadRequest.builder(uri, destNoSha).build(),
                    noShaPolicy,
                    event -> {
                        if (event.getType() == ResumableDownloader.EventType.VERIFY
                                && event.getMessage() != null
                                && event.getMessage().contains("SHA-256")) {
                            sawShaVerifyWhenDisabled.set(true);
                        }
                    },
                    new ResumableDownloader.CancellationHandle());

            assertEquals(null, noShaResult.getSha256(), "computeSha256(false) without expectedSha256 must skip SHA-256");
            assertTrue(!sawShaVerifyWhenDisabled.get(), "SHA-256 VERIFY event must not fire when SHA-256 is skipped");
            assertArrayEquals(payload, Files.readAllBytes(destNoSha));

            // When expectedSha256 is explicitly set, SHA-256 verification must still run even if policy says false.
            Path destWithSha = tempDir.resolve("withsha.bin");
            ResumableDownloader.DownloadResult verifiedResult = downloader.download(
                    ResumableDownloader.DownloadRequest.builder(uri, destWithSha)
                            .expectedSha256(expectedSha)
                            .build(),
                    noShaPolicy,
                    event -> { },
                    new ResumableDownloader.CancellationHandle());

            assertEquals(expectedSha, verifiedResult.getSha256());
            assertArrayEquals(payload, Files.readAllBytes(destWithSha));
        } finally {
            server.stop(0);
        }
    }

    private static void serveByteRange(HttpExchange exchange, byte[] payload, String etag,
                                       boolean advertiseRanges, String rangeHeader,
                                       AtomicInteger rangeCounter) throws IOException {
        exchange.getResponseHeaders().add("ETag", etag);
        if (advertiseRanges) {
            exchange.getResponseHeaders().add("Accept-Ranges", "bytes");
        }
        if (advertiseRanges && rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            rangeCounter.incrementAndGet();
            String spec = rangeHeader.substring("bytes=".length());
            String[] parts = spec.split("-", 2);
            int start = Integer.parseInt(parts[0]);
            int end = parts[1].isEmpty() ? payload.length - 1 : Integer.parseInt(parts[1]);
            int len = end - start + 1;
            exchange.getResponseHeaders().add("Content-Range",
                    "bytes " + start + "-" + end + "/" + payload.length);
            exchange.sendResponseHeaders(206, len);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload, start, len);
            } catch (IOException ignored) {
            }
            return;
        }
        exchange.sendResponseHeaders(200, payload.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(payload);
        } catch (IOException ignored) {
            // Expected when Worker 0 disconnects after reading chunk 0 of 200 OK.
        }
    }

    private static byte[] deterministicPayload(int size) {
        byte[] data = new byte[size];
        new Random(42L).nextBytes(data);
        return data;
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
