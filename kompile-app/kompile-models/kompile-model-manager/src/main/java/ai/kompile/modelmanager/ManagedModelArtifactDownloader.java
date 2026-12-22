/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.modelmanager;

import ai.kompile.modelmanager.xet.XetCasClient;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Direct, atomic, checksum-verifying component acquisition for managed model manifests. */
public final class ManagedModelArtifactDownloader {
    private static final int BUFFER_SIZE = 256 * 1024;
    private static final int VERIFY_BUFFER_SIZE = 1024 * 1024;
    private static final int WRITE_BATCH_BYTES = 2 * 1024 * 1024;
    private static final long PARALLEL_MIN_BYTES = 16L * 1024L * 1024L;
    private static final long PARALLEL_CHUNK_BYTES = 8L * 1024L * 1024L;
    private static final int PARALLEL_CONNECTIONS = 8;
    private static final int CONNECT_TIMEOUT_MS = 30_000;
    private static final int READ_TIMEOUT_MS = 120_000;
    private static final int MAX_REDIRECTS = 8;
    private static final long MAX_UNDECLARED_COMPONENT_BYTES = 2L * 1024L * 1024L * 1024L;
    private static final Pattern CONTENT_RANGE_PATTERN =
            Pattern.compile("^[Bb][Yy][Tt][Ee][Ss]\\s+([0-9]+)-([0-9]+)/([0-9]+)$");
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofMillis(CONNECT_TIMEOUT_MS))
            .executor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "kompile-managed-artifact-http");
                t.setDaemon(true);
                return t;
            }))
            .build();

    public record Acquisition(
            ManagedModelArtifactCatalog.Definition definition,
            Path directory,
            Map<String, Path> components,
            boolean downloaded) {
        public Acquisition {
            components = Map.copyOf(components);
        }

        public Path primaryModel() {
            return components.get(definition.primaryComponentKey());
        }

        public Path tokenizer() {
            return components.get(definition.tokenizerComponentKey());
        }
    }

    public Acquisition acquire(
            ManagedModelArtifactCatalog.Definition definition,
            Path targetDirectory,
            boolean force,
            boolean dryRun) throws IOException {
        return acquire(definition, targetDirectory, force, dryRun, defaultHuggingFaceToken());
    }

    public Acquisition acquire(
            ManagedModelArtifactCatalog.Definition definition,
            Path targetDirectory,
            boolean force,
            boolean dryRun,
            String bearerToken) throws IOException {
        Path directory = targetDirectory.toAbsolutePath().normalize();
        Map<String, Path> components = new LinkedHashMap<>();
        boolean downloaded = false;
        if (!dryRun) {
            Files.createDirectories(directory);
        }

        for (ManagedModelArtifactCatalog.Component component : definition.components()) {
            Path target = directory.resolve(component.localFileName()).normalize();
            if (!target.startsWith(directory)) {
                throw new IOException("Managed model component escapes target directory: "
                        + component.localFileName());
            }
            components.put(component.key(), target);
            if (dryRun) {
                continue;
            }
            if (!force && validCached(target, component.sha256(), component.expectedBytes())) {
                continue;
            }
            URL url = componentUrl(definition, component);
            download(url, target, component.sha256(), component.expectedBytes(), bearerToken, 0);
            downloaded = true;
        }
        return new Acquisition(definition, directory, components, downloaded);
    }

    public static URL componentUrl(
            ManagedModelArtifactCatalog.Definition definition,
            ManagedModelArtifactCatalog.Component component) throws IOException {
        if (!"HUGGINGFACE".equalsIgnoreCase(definition.source())) {
            throw new IOException("Unsupported managed model source: " + definition.source());
        }
        return URI.create("https://huggingface.co/" + definition.repository()
                + "/resolve/" + definition.revision() + "/" + component.remotePath()).toURL();
    }

    private record ResolvedResponse(
            URL finalUrl,
            HttpResponse<InputStream> response,
            XetCasClient.HeaderProbe xetProbe) {
        ResolvedResponse(URL finalUrl, HttpResponse<InputStream> response) {
            this(finalUrl, response, null);
        }
    }

    private record ContentRange(long start, long end, long total) { }

    private void download(
            URL url, Path target, String expectedSha256, long expectedBytes, String bearerToken, int redirects)
            throws IOException {
        long byteLimit = expectedBytes > 0 ? expectedBytes : MAX_UNDECLARED_COMPONENT_BYTES;
        boolean tryRange = expectedBytes <= 0 || expectedBytes >= PARALLEL_MIN_BYTES;
        String probeRange = tryRange ? ("bytes=0-" + (PARALLEL_CHUNK_BYTES - 1L)) : null;
        URI initialUri = URI.create(url.toString());
        boolean allowXetHop0 = XetCasClient.isEnabled()
                && (expectedBytes <= 0 || expectedBytes >= XetCasClient.minBytes())
                && XetCasClient.parseResolveUri(initialUri) != null;

        ResolvedResponse resolved = sendFollowingRedirects(url, bearerToken, probeRange, redirects, allowXetHop0);
        if (resolved.xetProbe() != null) {
            XetCasClient.HeaderProbe xetProbe = resolved.xetProbe();
            if (expectedBytes > 0 && xetProbe.totalSize() > 0 && xetProbe.totalSize() != expectedBytes) {
                throw new IOException("Content-Length mismatch downloading " + url
                        + ": expected " + expectedBytes + " bytes but server declared " + xetProbe.totalSize());
            }
            if (xetProbe.totalSize() > byteLimit) {
                throw new IOException("Managed model component exceeds download limit: " + xetProbe.totalSize()
                        + " > " + byteLimit + " bytes");
            }
            boolean needSha = expectedSha256 != null && !expectedSha256.isBlank();
            try {
                XetCasClient.DownloadOutcome outcome = XetCasClient.shared().downloadFromHeaderProbe(
                        initialUri, xetProbe, target, bearerToken, expectedBytes, byteLimit,
                        PARALLEL_CONNECTIONS, needSha,
                        candidate -> resolveRedirect(url, candidate.toString()),
                        null);
                if (outcome.usedXet()) {
                    if (expectedBytes > 0 && outcome.bytesWritten() != expectedBytes) {
                        Files.deleteIfExists(target);
                        throw new IOException("Size mismatch for " + target.getFileName()
                                + ": expected " + expectedBytes + " bytes but got " + outcome.bytesWritten());
                    }
                    if (needSha && !expectedSha256.equalsIgnoreCase(outcome.sha256Hex())) {
                        Files.deleteIfExists(target);
                        throw new IOException("SHA-256 mismatch for " + target.getFileName()
                                + ": expected " + expectedSha256 + " but got " + outcome.sha256Hex());
                    }
                    return;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted downloading " + url, ie);
            } catch (IOException xetFailure) {
                // Fall back cleanly to standard HTTP range download below.
            }
            resolved = sendFollowingRedirects(url, bearerToken, probeRange, redirects, false);
        }
        HttpResponse<InputStream> response = resolved.response();
        int status = response.statusCode();
        if (status == 416 && probeRange != null) {
            closeQuietly(response.body());
            resolved = sendFollowingRedirects(url, bearerToken, null, redirects);
            response = resolved.response();
            status = response.statusCode();
        }
        if (status != HttpURLConnection.HTTP_OK && status != HttpURLConnection.HTTP_PARTIAL) {
            closeQuietly(response.body());
            throw new IOException("HTTP " + status + " downloading " + resolved.finalUrl());
        }

        ContentRange cr = status == HttpURLConnection.HTTP_PARTIAL
                ? parseContentRange(response.headers().firstValue("Content-Range").orElse(null))
                : null;
        if (status == HttpURLConnection.HTTP_PARTIAL && (cr == null || cr.start() != 0L)) {
            closeQuietly(response.body());
            resolved = sendFollowingRedirects(url, bearerToken, null, redirects);
            response = resolved.response();
            status = response.statusCode();
            cr = null;
            if (status != HttpURLConnection.HTTP_OK) {
                closeQuietly(response.body());
                throw new IOException("HTTP " + status + " downloading " + resolved.finalUrl());
            }
        }

        long contentLength = cr != null
                ? cr.total()
                : response.headers().firstValueAsLong("Content-Length").orElse(-1L);
        if (expectedBytes > 0 && contentLength >= 0 && contentLength != expectedBytes) {
            closeQuietly(response.body());
            throw new IOException("Content-Length mismatch downloading " + resolved.finalUrl()
                    + ": expected " + expectedBytes + " bytes but server declared "
                    + contentLength);
        }
        if (contentLength > byteLimit) {
            closeQuietly(response.body());
            throw new IOException("Managed model component exceeds download limit: " + contentLength
                    + " > " + byteLimit + " bytes");
        }

        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        Path temp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".part");
        boolean useParallel = cr != null && cr.total() > cr.end() + 1L && cr.total() >= PARALLEL_MIN_BYTES;
        try {
            long written;
            String actualSha256 = null;
            boolean needSha = expectedSha256 != null && !expectedSha256.isBlank();
            if (useParallel) {
                written = downloadParallel(url, resolved.finalUrl(), response, cr, bearerToken, temp);
                if (needSha) {
                    actualSha256 = sha256(temp);
                }
            } else {
                MessageDigest inlineDigest = needSha ? newSha256Digest() : null;
                try (InputStream input = new BufferedInputStream(response.body(), BUFFER_SIZE);
                     OutputStream output = new BufferedOutputStream(Files.newOutputStream(temp), BUFFER_SIZE)) {
                    written = copyBounded(input, output, byteLimit, inlineDigest);
                }
                if (cr != null && written != cr.total()) {
                    throw new IOException("Truncated partial download for " + temp.getFileName()
                            + ": expected " + cr.total() + " bytes but got " + written);
                }
                if (inlineDigest != null) {
                    actualSha256 = HexFormat.of().formatHex(inlineDigest.digest());
                }
            }

            if (expectedBytes > 0 && written != expectedBytes) {
                throw new IOException("Size mismatch for " + temp.getFileName()
                        + ": expected " + expectedBytes + " bytes but got " + written);
            }
            if (needSha) {
                if (!expectedSha256.equalsIgnoreCase(actualSha256)) {
                    throw new IOException("SHA-256 mismatch for " + temp.getFileName()
                            + ": expected " + expectedSha256 + " but got " + actualSha256);
                }
            } else if (written == 0L) {
                throw new IOException("Downloaded model component is empty: " + temp);
            }
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private ResolvedResponse sendFollowingRedirects(
            URL initialUrl, String bearerToken, String rangeHeader, int startRedirects) throws IOException {
        return sendFollowingRedirects(initialUrl, bearerToken, rangeHeader, startRedirects, false);
    }

    private ResolvedResponse sendFollowingRedirects(
            URL initialUrl, String bearerToken, String rangeHeader, int startRedirects,
            boolean interceptXetOnHop0) throws IOException {
        URL current = initialUrl;
        for (int redirects = startRedirects; redirects <= MAX_REDIRECTS; redirects++) {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(current.toString()))
                    .timeout(Duration.ofMillis(READ_TIMEOUT_MS))
                    .header("User-Agent", "Kompile-ModelManager/1.0")
                    .header("Accept-Encoding", "identity")
                    .GET();
            if (rangeHeader != null && !rangeHeader.isBlank()) {
                req.header("Range", rangeHeader);
            }
            if (bearerToken != null && !bearerToken.isBlank() && isHuggingFaceAuthHost(current)) {
                req.header("Authorization", "Bearer " + bearerToken.trim());
            }
            HttpResponse<InputStream> response;
            try {
                response = HTTP_CLIENT.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted downloading " + current, ie);
            }
            int status = response.statusCode();
            if (redirects == startRedirects && interceptXetOnHop0) {
                XetCasClient.HeaderProbe xetProbe = XetCasClient.inspectResponseHeaders(response);
                if (xetProbe != null && (xetProbe.totalSize() <= 0L || xetProbe.totalSize() >= XetCasClient.minBytes())) {
                    closeQuietly(response.body());
                    return new ResolvedResponse(current, null, xetProbe);
                }
            }
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                closeQuietly(response.body());
                String location = response.headers().firstValue("Location").orElse(null);
                if (location == null || location.isBlank()) {
                    throw new IOException("Redirect without Location downloading " + current);
                }
                current = resolveRedirect(current, location);
                continue;
            }
            return new ResolvedResponse(current, response);
        }
        throw new IOException("Too many redirects downloading " + initialUrl);
    }

    private long downloadParallel(
            URL initialUrl,
            URL resolvedUrl,
            HttpResponse<InputStream> firstResponse,
            ContentRange firstRange,
            String bearerToken,
            Path temp) throws IOException {
        long total = firstRange.total();
        long firstEnd = firstRange.end();
        long chunkSize = total >= 256L * 1024L * 1024L ? 16L * 1024L * 1024L : PARALLEL_CHUNK_BYTES;

        try (RandomAccessFile raf = new RandomAccessFile(temp.toFile(), "rw")) {
            raf.setLength(total);
        }

        ConcurrentLinkedQueue<long[]> pending = new ConcurrentLinkedQueue<>();
        for (long pos = firstEnd + 1L; pos < total; pos += chunkSize) {
            long end = Math.min(total - 1L, pos + chunkSize - 1L);
            pending.add(new long[]{pos, end});
        }

        int workers = Math.min(PARALLEL_CONNECTIONS - 1, pending.size());
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicInteger threadId = new AtomicInteger(1);
        ExecutorService pool = workers > 0
                ? Executors.newFixedThreadPool(workers, r -> {
                    Thread t = new Thread(r, "kompile-managed-artifact-dl-" + threadId.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                })
                : null;

        List<Future<?>> futures = new ArrayList<>(workers);
        Throwable failure = null;
        try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
            Runnable worker = () -> {
                ByteBuffer directBatch = ByteBuffer.allocateDirect(WRITE_BATCH_BYTES);
                byte[] readBuf = new byte[BUFFER_SIZE];
                try {
                    long[] range;
                    while (!cancelled.get() && (range = pending.poll()) != null) {
                        fetchRangeToChannel(initialUrl, resolvedUrl, bearerToken,
                                range[0], range[1], channel, directBatch, readBuf, cancelled);
                    }
                } catch (Throwable t) {
                    cancelled.set(true);
                    throw new RuntimeException(t);
                }
            };
            if (pool != null) {
                for (int i = 0; i < workers; i++) {
                    futures.add(pool.submit(worker));
                }
            }

            try {
                ByteBuffer mainBatch = ByteBuffer.allocateDirect(WRITE_BATCH_BYTES);
                byte[] mainReadBuf = new byte[BUFFER_SIZE];
                streamRangeBody(firstResponse.body(), 0L, firstEnd + 1L, channel, mainBatch, mainReadBuf, cancelled);
                long[] range;
                while (!cancelled.get() && (range = pending.poll()) != null) {
                    fetchRangeToChannel(initialUrl, resolvedUrl, bearerToken,
                            range[0], range[1], channel, mainBatch, mainReadBuf, cancelled);
                }
            } catch (Throwable t) {
                cancelled.set(true);
                failure = t;
            } finally {
                if (pool != null) {
                    if (failure != null) {
                        pool.shutdownNow();
                    } else {
                        pool.shutdown();
                    }
                    for (Future<?> f : futures) {
                        try {
                            f.get();
                        } catch (ExecutionException ee) {
                            Throwable cause = ee.getCause();
                            if (cause instanceof RuntimeException && cause.getCause() != null) {
                                cause = cause.getCause();
                            }
                            if (failure == null) {
                                failure = cause;
                            }
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            if (failure == null) {
                                failure = ie;
                            }
                        }
                    }
                }
            }
        }
        if (failure != null) {
            if (failure instanceof IOException io) throw io;
            throw new IOException("Parallel download failed for " + initialUrl + ": " + failure.getMessage(), failure);
        }
        return total;
    }

    private void fetchRangeToChannel(
            URL initialUrl,
            URL resolvedUrl,
            String bearerToken,
            long start,
            long end,
            FileChannel channel,
            ByteBuffer directBatch,
            byte[] readBuf,
            AtomicBoolean cancelled) throws IOException {
        String rangeHeader = "bytes=" + start + "-" + end;
        long expectedLen = end - start + 1L;
        IOException lastError = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (cancelled.get()) {
                throw new IOException("Download cancelled");
            }
            URL target = attempt == 1 ? resolvedUrl : initialUrl;
            try {
                ResolvedResponse resolved = sendFollowingRedirects(target, bearerToken, rangeHeader, 0);
                HttpResponse<InputStream> response = resolved.response();
                int status = response.statusCode();
                if (status != HttpURLConnection.HTTP_PARTIAL) {
                    closeQuietly(response.body());
                    throw new IOException("HTTP " + status + " for range " + rangeHeader + " on " + resolved.finalUrl());
                }
                streamRangeBody(response.body(), start, expectedLen, channel, directBatch, readBuf, cancelled);
                return;
            } catch (IOException io) {
                lastError = io;
                if (cancelled.get() || attempt >= 3) {
                    throw io;
                }
                try {
                    Thread.sleep(250L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted waiting to retry range " + rangeHeader, ie);
                }
            }
        }
        throw lastError;
    }

    private static void streamRangeBody(
            InputStream body,
            long startOffset,
            long expectedLen,
            FileChannel channel,
            ByteBuffer directBatch,
            byte[] readBuf,
            AtomicBoolean cancelled) throws IOException {
        long written = 0L;
        long batchPos = startOffset;
        directBatch.clear();
        try (InputStream in = body) {
            while (true) {
                if (cancelled.get()) {
                    throw new IOException("Download cancelled");
                }
                int maxRead = (int) Math.min(directBatch.remaining(),
                        Math.min(readBuf.length, expectedLen - (written + directBatch.position()) + 1L));
                if (maxRead <= 0) {
                    maxRead = Math.min(directBatch.remaining(), readBuf.length);
                }
                int n = in.read(readBuf, 0, maxRead);
                if (n == -1) {
                    break;
                }
                if (n == 0) {
                    continue;
                }
                if (written + directBatch.position() + n > expectedLen) {
                    throw new IOException("Range overflow at offset " + startOffset);
                }
                directBatch.put(readBuf, 0, n);
                if (!directBatch.hasRemaining() || written + directBatch.position() == expectedLen) {
                    int len = directBatch.position();
                    writeFullyDirectAt(channel, directBatch, batchPos);
                    written += len;
                    batchPos += len;
                }
            }
            if (directBatch.position() > 0) {
                int len = directBatch.position();
                writeFullyDirectAt(channel, directBatch, batchPos);
                written += len;
            }
        }
        if (written != expectedLen) {
            throw new IOException("Truncated range at offset " + startOffset
                    + ": expected " + expectedLen + " bytes, got " + written);
        }
    }

    private static void writeFullyDirectAt(FileChannel channel, ByteBuffer directBatch, long position) throws IOException {
        directBatch.flip();
        long pos = position;
        while (directBatch.hasRemaining()) {
            pos += channel.write(directBatch, pos);
        }
        directBatch.clear();
    }

    private static ContentRange parseContentRange(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        Matcher m = CONTENT_RANGE_PATTERN.matcher(header.trim());
        if (!m.matches()) {
            return null;
        }
        try {
            long start = Long.parseLong(m.group(1));
            long end = Long.parseLong(m.group(2));
            long total = Long.parseLong(m.group(3));
            if (start < 0L || end < start || total <= end) {
                return null;
            }
            return new ContentRange(start, end, total);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
                // Best-effort close.
            }
        }
    }

    static long copyBounded(InputStream input, OutputStream output, long maxBytes)
            throws IOException {
        return copyBounded(input, output, maxBytes, null);
    }

    private static long copyBounded(
            InputStream input, OutputStream output, long maxBytes, MessageDigest digest)
            throws IOException {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        byte[] buffer = new byte[BUFFER_SIZE];
        long total = 0L;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            if (read == 0) {
                continue;
            }
            if (total > maxBytes - read) {
                throw new IOException("Managed model download exceeded " + maxBytes + " bytes");
            }
            output.write(buffer, 0, read);
            if (digest != null) {
                digest.update(buffer, 0, read);
            }
            total += read;
        }
        return total;
    }

    static URL resolveRedirect(URL current, String location) throws IOException {
        URL resolved = URI.create(current.toString()).resolve(location).toURL();
        if (!"https".equalsIgnoreCase(resolved.getProtocol())) {
            throw new IOException("Refusing non-HTTPS managed model redirect from "
                    + current + " to " + resolved);
        }
        String host = resolved.getHost() == null ? "" : resolved.getHost().toLowerCase();
        if (!(host.equals("huggingface.co") || host.endsWith(".huggingface.co")
                || host.equals("hf.co") || host.endsWith(".hf.co")
                || host.equals("xethub.hf.co") || host.endsWith(".xethub.hf.co"))) {
            throw new IOException("Refusing managed model redirect to untrusted host: " + resolved);
        }
        return resolved;
    }

    static boolean isHuggingFaceAuthHost(URL url) {
        String host = url == null || url.getHost() == null ? "" : url.getHost().toLowerCase();
        return host.equals("huggingface.co") || host.equals("hf.co");
    }

    private static String defaultHuggingFaceToken() {
        String token = System.getenv("HF_TOKEN");
        if (token != null && !token.isBlank()) {
            return token.trim();
        }
        token = System.getenv("HUGGING_FACE_HUB_TOKEN");
        return token != null && !token.isBlank() ? token.trim() : null;
    }

    private static boolean validCached(
            Path target, String expectedSha256, long expectedBytes) throws IOException {
        if (!Files.isRegularFile(target)) {
            return false;
        }
        if (expectedBytes > 0 && Files.size(target) != expectedBytes) {
            return false;
        }
        if (expectedSha256 == null || expectedSha256.isBlank()) {
            return Files.size(target) > 0;
        }
        return expectedSha256.equalsIgnoreCase(sha256(target));
    }

    private static MessageDigest newSha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    public static String sha256(Path file) throws IOException {
        MessageDigest digest = newSha256Digest();
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[VERIFY_BUFFER_SIZE];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
