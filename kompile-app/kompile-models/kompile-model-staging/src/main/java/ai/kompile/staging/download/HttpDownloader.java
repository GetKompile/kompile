/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.staging.download;

import ai.kompile.staging.config.StagingAssetLimits;
import ai.kompile.staging.http.SafeHttpTransport;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.*;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Generic HTTP downloader for direct URLs, GitHub releases, S3, etc.
 */
@Component
public class HttpDownloader implements DownloadService {

    private static final Logger log = LoggerFactory.getLogger(HttpDownloader.class);
    private static final int BUFFER_SIZE = 256 * 1024;
    private static final int WRITE_BATCH_BYTES = 2 * 1024 * 1024;
    private static final int SHA256_BUFFER_SIZE = 1024 * 1024;
    private static final long PARALLEL_MIN_BYTES = 16L * 1024L * 1024L;
    private static final long PARALLEL_CHUNK_BYTES = 16L * 1024L * 1024L;
    private static final long LARGE_PARALLEL_CHUNK_BYTES = 32L * 1024L * 1024L;
    private static final int PARALLEL_CONNECTIONS = 12;
    private static final int CONNECTION_TIMEOUT = 30000;
    private static final int READ_TIMEOUT = 120000;
    private static final Pattern CONTENT_RANGE_PATTERN =
            Pattern.compile("^[Bb][Yy][Tt][Ee][Ss]\\s+([0-9]+)-([0-9]+)/([0-9]+)$");

    private final StagingAssetLimits limits;
    private final SafeHttpTransport httpTransport;

    public HttpDownloader() {
        this(new StagingAssetLimits(), new SafeHttpTransport());
    }

    @Autowired
    public HttpDownloader(
            StagingAssetLimits limits,
            SafeHttpTransport httpTransport) {
        this.limits = limits;
        this.httpTransport = httpTransport;
    }

    @Override
    public String getSourceName() {
        return "http";
    }

    @Override
    public boolean canHandle(String source) {
        return "http".equalsIgnoreCase(source) ||
               "https".equalsIgnoreCase(source) ||
               "github".equalsIgnoreCase(source) ||
               "s3".equalsIgnoreCase(source);
    }

    @Override
    public DownloadResult download(DownloadRequest request, Path destination) {
        return download(request, destination, progress -> {});
    }

    @Override
    public DownloadResult download(DownloadRequest request, Path destination,
                                   Consumer<DownloadProgress> progressCallback) {
        long startTime = System.currentTimeMillis();
        Map<String, Path> downloadedFiles = new HashMap<>();

        try {
            progressCallback.accept(DownloadProgress.initializing(
                    "Preparing to download from: "
                            + safeUrlForDiagnostics(request.getRepository())));

            Files.createDirectories(destination);

            String url = request.getRepository();

            // For GitHub, construct release URL
            if ("github".equalsIgnoreCase(request.getSource())) {
                url = buildGitHubReleaseUrl(request);
            }

            // Download the file (hashing inline when not an archive to avoid re-reading multi-GB payloads)
            String fileName = getFileName(url);
            Path downloadPath = destination.resolve(fileName);
            boolean isTarGz = fileName.endsWith(".tar.gz") || fileName.endsWith(".tgz");
            MessageDigest inlineDigest = isTarGz ? null : MessageDigest.getInstance("SHA-256");

            long bytesDownloaded = downloadFile(url, downloadPath, request.getAuthToken(),
                    inlineDigest, progress -> progressCallback.accept(progress));

            downloadedFiles.put("archive", downloadPath);

            // Extract if it's an archive
            if (isTarGz) {
                progressCallback.accept(DownloadProgress.extracting(fileName));
                extractTarGz(downloadPath, destination);
                Files.deleteIfExists(downloadPath);
                downloadedFiles.remove("archive");

                // Find extracted files
                findExtractedFiles(destination, downloadedFiles);
            } else {
                // Raw single-file download (.gguf, .ggml, .onnx, .pb, .h5, .sdz, .fb, ...).
                // StagingService routes on modelPath, so the downloaded file IS the model.
                downloadedFiles.put("model", downloadPath);
            }

            // Use inline checksum when available; otherwise compute on extracted model file
            Path modelPath = downloadedFiles.get("model");
            String checksum = inlineDigest != null
                    ? formatSha256(inlineDigest.digest())
                    : (modelPath != null && Files.exists(modelPath) ? calculateSha256(modelPath) : null);

            // Verify checksum if expected
            if (request.getExpectedChecksum() != null && checksum != null) {
                progressCallback.accept(DownloadProgress.verifying(
                        modelPath != null ? modelPath.getFileName().toString() : "model"));
                if (!request.getExpectedChecksum().equals(checksum)) {
                    return DownloadResult.failure("Checksum mismatch. Expected: " +
                            request.getExpectedChecksum() + ", Got: " + checksum);
                }
            }

            progressCallback.accept(DownloadProgress.completed(
                    "Download completed: " + downloadedFiles.size() + " files"));

            long duration = System.currentTimeMillis() - startTime;

            return DownloadResult.builder()
                    .success(true)
                    .modelPath(downloadedFiles.get("model"))
                    .vocabPath(downloadedFiles.get("vocab"))
                    .downloadedFiles(downloadedFiles)
                    .checksum(checksum)
                    .totalBytes(bytesDownloaded)
                    .durationMs(duration)
                    .build();

        } catch (Exception e) {
            log.error("Failed to download: {}",
                    safeUrlForDiagnostics(request.getRepository()), e);
            progressCallback.accept(DownloadProgress.failed(e.getMessage()));
            return DownloadResult.failure("Download failed: " + e.getMessage());
        }
    }

    @Override
    public boolean isAvailable(DownloadRequest request) {
        try {
            String url = request.getRepository();
            if ("github".equalsIgnoreCase(request.getSource())) {
                url = buildGitHubReleaseUrl(request);
            }
            try (SafeHttpTransport.Response response = httpTransport.execute(
                    URI.create(url),
                    "HEAD",
                    requestHeaders(request.getAuthToken()),
                    CONNECTION_TIMEOUT,
                    READ_TIMEOUT,
                    limits.getMaxRedirects())) {
                return response.statusCode() == 200;
            }
        } catch (Exception e) {
            return false;
        }
    }

    private String buildGitHubReleaseUrl(DownloadRequest request) {
        // Format: owner/repo for repository, revision for tag
        String[] parts = request.getRepository().split("/");
        if (parts.length < 2) {
            throw new IllegalArgumentException("Invalid GitHub repository format");
        }
        String owner = parts[0];
        String repo = parts[1];
        String tag = request.getRevision() != null ? request.getRevision() : "latest";
        String fileName = request.getModelId() + ".tar.gz";

        return String.format("https://github.com/%s/%s/releases/download/%s/%s",
                owner, repo, tag, fileName);
    }

    private String getFileName(String url) {
        int queryStart = url.indexOf('?');
        String path = queryStart > 0 ? url.substring(0, queryStart) : url;
        int lastSlash = path.lastIndexOf('/');
        return lastSlash >= 0 ? path.substring(lastSlash + 1) : "download";
    }

    /**
     * Download one bounded remote asset without archive extraction. Callers can
     * provide the authentication scheme required by the source while retaining
     * the shared DNS, redirect, and credential-forwarding policy.
     */
    public long downloadAsset(
            String url,
            Path destination,
            Map<String, String> headers,
            long maximumBytes) throws IOException {
        if (maximumBytes <= 0L) {
            throw new IOException("Remote asset byte limit must be positive");
        }
        Path parent = destination.toAbsolutePath().normalize().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Map<String, String> requestHeaders = new HashMap<>();
        requestHeaders.put("User-Agent", "Kompile-Model-Staging/1.0");
        if (headers != null) {
            requestHeaders.putAll(headers);
        }
        return downloadFile(
                url,
                destination,
                requestHeaders,
                maximumBytes,
                null,
                progress -> { });
    }

    private long downloadFile(String urlStr, Path destination, String authToken,
                             MessageDigest inlineDigest,
                             Consumer<DownloadProgress> progressCallback) throws IOException {
        return downloadFile(
                urlStr,
                destination,
                requestHeaders(authToken),
                limits.getTotalBytes(),
                inlineDigest,
                progressCallback);
    }

    private record ContentRange(long start, long end, long total) { }

    private long downloadFile(
            String urlStr,
            Path destination,
            Map<String, String> headers,
            long maximumBytes,
            MessageDigest inlineDigest,
            Consumer<DownloadProgress> progressCallback) throws IOException {
        URI uri;
        try {
            uri = SafeHttpTransport.validateRemoteUri(URI.create(urlStr));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid remote download URI");
        }

        boolean probeRange = maximumBytes >= PARALLEL_MIN_BYTES;
        Map<String, String> initialHeaders = new HashMap<>(headers);
        if (probeRange) {
            initialHeaders.put("Range", "bytes=0-" + (PARALLEL_CHUNK_BYTES - 1L));
            initialHeaders.putIfAbsent("Accept-Encoding", "identity");
        }

        SafeHttpTransport.Response response = httpTransport.execute(
                uri,
                "GET",
                initialHeaders,
                CONNECTION_TIMEOUT,
                READ_TIMEOUT,
                limits.getMaxRedirects());
        if (probeRange && response.statusCode() == 416) {
            response.close();
            response = httpTransport.execute(
                    uri,
                    "GET",
                    headers,
                    CONNECTION_TIMEOUT,
                    READ_TIMEOUT,
                    limits.getMaxRedirects());
        }

        try (SafeHttpTransport.Response activeResponse = response) {
            int responseCode = activeResponse.statusCode();
            ContentRange cr = responseCode == 206
                    ? parseContentRange(activeResponse.header("Content-Range"))
                    : null;
            if (responseCode == 206 && (cr == null || cr.start() != 0L)) {
                throw new IOException("Invalid Content-Range header for "
                        + SafeHttpTransport.safeUriForDiagnostics(activeResponse.uri()));
            }
            if (responseCode != 200 && responseCode != 206) {
                throw new IOException("HTTP " + responseCode + " for "
                        + SafeHttpTransport.safeUriForDiagnostics(activeResponse.uri()));
            }

            long contentLength = cr != null ? cr.total() : activeResponse.contentLength();
            if (contentLength > maximumBytes) {
                throw new IOException("Remote download exceeds its configured byte limit");
            }

            if (cr != null && cr.total() > cr.end() + 1L && cr.total() >= PARALLEL_MIN_BYTES) {
                return downloadFileParallel(
                        uri, activeResponse, cr, headers, destination, inlineDigest, progressCallback);
            }

            String fileName = destination.getFileName().toString();
            try (InputStream in = new BufferedInputStream(activeResponse.body(), BUFFER_SIZE);
                 OutputStream out = new BufferedOutputStream(Files.newOutputStream(destination), BUFFER_SIZE)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                long bytesDownloaded = 0;
                int bytesRead;
                long lastProgressUpdate = System.currentTimeMillis();
                long bytesAtLastUpdate = 0;

                while ((bytesRead = in.read(buffer)) != -1) {
                    try {
                        bytesDownloaded = Math.addExact(bytesDownloaded, bytesRead);
                    } catch (ArithmeticException overflow) {
                        throw new IOException("Remote download byte count overflowed", overflow);
                    }
                    if (bytesDownloaded > maximumBytes) {
                        throw new IOException(
                                "Remote download exceeded its configured byte limit");
                    }
                    out.write(buffer, 0, bytesRead);
                    if (inlineDigest != null) {
                        inlineDigest.update(buffer, 0, bytesRead);
                    }

                    long now = System.currentTimeMillis();
                    if (now - lastProgressUpdate >= 500) {
                        long elapsed = now - lastProgressUpdate;
                        long bytesDelta = bytesDownloaded - bytesAtLastUpdate;
                        long bytesPerSecond = elapsed > 0 ? (bytesDelta * 1000) / elapsed : 0;

                        progressCallback.accept(DownloadProgress.downloading(
                                fileName, bytesDownloaded, contentLength, bytesPerSecond));

                        lastProgressUpdate = now;
                        bytesAtLastUpdate = bytesDownloaded;
                    }
                }
                if (cr != null && bytesDownloaded != cr.total()) {
                    throw new IOException("Truncated partial download for " + fileName
                            + ": expected " + cr.total() + " bytes, got " + bytesDownloaded);
                }

                return bytesDownloaded;
            }
        }
    }

    private long downloadFileParallel(
            URI initialUri,
            SafeHttpTransport.Response firstResponse,
            ContentRange firstRange,
            Map<String, String> originalHeaders,
            Path destination,
            MessageDigest inlineDigest,
            Consumer<DownloadProgress> progressCallback) throws IOException {
        long total = firstRange.total();
        long firstEnd = firstRange.end();
        long chunkSize = total >= 2L * 1024L * 1024L * 1024L
                ? LARGE_PARALLEL_CHUNK_BYTES
                : PARALLEL_CHUNK_BYTES;

        List<long[]> chunks = new ArrayList<>();
        chunks.add(new long[]{0L, firstEnd});
        for (long pos = firstEnd + 1L; pos < total; pos += chunkSize) {
            chunks.add(new long[]{pos, Math.min(total - 1L, pos + chunkSize - 1L)});
        }
        int totalChunks = chunks.size();
        boolean[] chunkDone = new boolean[totalChunks];
        Object hashSignal = new Object();

        try (RandomAccessFile raf = new RandomAccessFile(destination.toFile(), "rw")) {
            raf.setLength(total);
        }

        ConcurrentLinkedQueue<Integer> pending = new ConcurrentLinkedQueue<>();
        for (int i = 1; i < totalChunks; i++) {
            pending.add(i);
        }

        AtomicReference<URI> activeUri = new AtomicReference<>(firstResponse.uri());
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicLong bytesDownloaded = new AtomicLong(0L);
        AtomicLong lastProgressMs = new AtomicLong(System.currentTimeMillis());
        AtomicLong lastProgressBytes = new AtomicLong(0L);
        String fileName = destination.getFileName().toString();

        AtomicReference<Throwable> hashFailure = new AtomicReference<>();
        Thread hasherThread = null;
        if (inlineDigest != null) {
            hasherThread = new Thread(() -> {
                byte[] buf = new byte[SHA256_BUFFER_SIZE];
                try (RandomAccessFile reader = new RandomAccessFile(destination.toFile(), "r")) {
                    for (int idx = 0; idx < totalChunks; idx++) {
                        synchronized (hashSignal) {
                            while (!chunkDone[idx] && !cancelled.get()) {
                                hashSignal.wait(200L);
                            }
                        }
                        if (cancelled.get()) {
                            return;
                        }
                        long[] range = chunks.get(idx);
                        reader.seek(range[0]);
                        long rem = range[1] - range[0] + 1L;
                        while (rem > 0L) {
                            int n = reader.read(buf, 0, (int) Math.min(buf.length, rem));
                            if (n < 0) {
                                throw new IOException("Unexpected EOF while hashing chunk " + idx);
                            }
                            inlineDigest.update(buf, 0, n);
                            rem -= n;
                        }
                    }
                } catch (Throwable t) {
                    hashFailure.set(t);
                    cancelled.set(true);
                }
            }, "kompile-http-dl-hasher");
            hasherThread.setDaemon(true);
            hasherThread.start();
        }

        int workers = Math.min(PARALLEL_CONNECTIONS - 1, pending.size());
        AtomicInteger workerNum = new AtomicInteger(1);
        ExecutorService pool = workers > 0
                ? Executors.newFixedThreadPool(workers, r -> {
                    Thread t = new Thread(r, "kompile-http-dl-" + workerNum.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                })
                : null;

        List<Future<?>> futures = new ArrayList<>(workers);
        Throwable failure = null;
        try (FileChannel channel = FileChannel.open(destination, StandardOpenOption.WRITE)) {
            Runnable workerTask = () -> {
                ByteBuffer directBatch = ByteBuffer.allocateDirect(WRITE_BATCH_BYTES);
                byte[] readBuf = new byte[BUFFER_SIZE];
                try {
                    Integer idx;
                    while (!cancelled.get() && (idx = pending.poll()) != null) {
                        long[] range = chunks.get(idx);
                        fetchChunkToChannel(initialUri, activeUri, originalHeaders,
                                range[0], range[1], channel, directBatch, readBuf,
                                bytesDownloaded, total, fileName, lastProgressMs, lastProgressBytes,
                                progressCallback, cancelled);
                        synchronized (hashSignal) {
                            chunkDone[idx] = true;
                            hashSignal.notifyAll();
                        }
                    }
                } catch (Throwable t) {
                    cancelled.set(true);
                    synchronized (hashSignal) {
                        hashSignal.notifyAll();
                    }
                    throw new RuntimeException(t);
                }
            };
            if (pool != null) {
                for (int i = 0; i < workers; i++) {
                    futures.add(pool.submit(workerTask));
                }
            }

            try {
                ByteBuffer mainBatch = ByteBuffer.allocateDirect(WRITE_BATCH_BYTES);
                byte[] mainReadBuf = new byte[BUFFER_SIZE];
                streamChunkBody(firstResponse.body(), 0L, firstEnd + 1L, channel, mainBatch, mainReadBuf,
                        bytesDownloaded, total, fileName, lastProgressMs, lastProgressBytes,
                        progressCallback, cancelled);
                synchronized (hashSignal) {
                    chunkDone[0] = true;
                    hashSignal.notifyAll();
                }
                Integer idx;
                while (!cancelled.get() && (idx = pending.poll()) != null) {
                    long[] range = chunks.get(idx);
                    fetchChunkToChannel(initialUri, activeUri, originalHeaders,
                            range[0], range[1], channel, mainBatch, mainReadBuf,
                            bytesDownloaded, total, fileName, lastProgressMs, lastProgressBytes,
                            progressCallback, cancelled);
                    synchronized (hashSignal) {
                        chunkDone[idx] = true;
                        hashSignal.notifyAll();
                    }
                }
            } catch (Throwable t) {
                cancelled.set(true);
                failure = t;
            } finally {
                synchronized (hashSignal) {
                    hashSignal.notifyAll();
                }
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
                if (hasherThread != null) {
                    try {
                        hasherThread.join();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        if (failure == null) {
                            failure = ie;
                        }
                    }
                }
            }
        }
        if (failure == null && hashFailure.get() != null) {
            failure = hashFailure.get();
        }
        if (failure != null) {
            if (failure instanceof IOException io) throw io;
            throw new IOException("Parallel HTTP download failed: " + failure.getMessage(), failure);
        }
        return total;
    }

    private void fetchChunkToChannel(
            URI initialUri,
            AtomicReference<URI> activeUri,
            Map<String, String> originalHeaders,
            long start,
            long end,
            FileChannel channel,
            ByteBuffer directBatch,
            byte[] readBuf,
            AtomicLong bytesDownloaded,
            long totalLength,
            String fileName,
            AtomicLong lastProgressMs,
            AtomicLong lastProgressBytes,
            Consumer<DownloadProgress> progressCallback,
            AtomicBoolean cancelled) throws IOException {
        String rangeHeader = "bytes=" + start + "-" + end;
        long expectedLen = end - start + 1L;
        IOException lastError = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (cancelled.get()) {
                throw new IOException("Download cancelled");
            }
            URI target = attempt == 1 ? activeUri.get() : initialUri;
            Map<String, String> chunkHeaders = new HashMap<>(originalHeaders);
            if (!sameOrigin(initialUri, target)) {
                chunkHeaders.remove("Authorization");
            }
            chunkHeaders.put("Range", rangeHeader);
            chunkHeaders.putIfAbsent("Accept-Encoding", "identity");
            try (SafeHttpTransport.Response resp = httpTransport.execute(
                    target, "GET", chunkHeaders, CONNECTION_TIMEOUT, READ_TIMEOUT, limits.getMaxRedirects())) {
                int code = resp.statusCode();
                if (code != 206) {
                    throw new IOException("HTTP " + code + " for range " + rangeHeader);
                }
                activeUri.set(resp.uri());
                streamChunkBody(resp.body(), start, expectedLen, channel, directBatch, readBuf,
                        bytesDownloaded, totalLength, fileName, lastProgressMs, lastProgressBytes,
                        progressCallback, cancelled);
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
                    throw new IOException("Interrupted waiting to retry chunk", ie);
                }
            }
        }
        throw lastError;
    }

    private static void streamChunkBody(
            InputStream body,
            long startOffset,
            long expectedLen,
            FileChannel channel,
            ByteBuffer directBatch,
            byte[] readBuf,
            AtomicLong bytesDownloaded,
            long totalLength,
            String fileName,
            AtomicLong lastProgressMs,
            AtomicLong lastProgressBytes,
            Consumer<DownloadProgress> progressCallback,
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
                    throw new IOException("Chunk overflow for " + fileName + " at offset " + startOffset);
                }
                directBatch.put(readBuf, 0, n);
                long nowTotal = bytesDownloaded.addAndGet(n);
                long now = System.currentTimeMillis();
                long prevMs = lastProgressMs.get();
                if (now - prevMs >= 500L && lastProgressMs.compareAndSet(prevMs, now)) {
                    long prevBytes = lastProgressBytes.getAndSet(nowTotal);
                    long elapsed = now - prevMs;
                    long bps = elapsed > 0 ? ((nowTotal - prevBytes) * 1000L) / elapsed : 0L;
                    progressCallback.accept(DownloadProgress.downloading(fileName, nowTotal, totalLength, bps));
                }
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
            throw new IOException("Truncated chunk for " + fileName + " at offset " + startOffset
                    + ": expected " + expectedLen + ", got " + written);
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

    private static boolean sameOrigin(URI a, URI b) {
        if (a == null || b == null) return false;
        return String.valueOf(a.getScheme()).equalsIgnoreCase(String.valueOf(b.getScheme()))
                && String.valueOf(a.getHost()).equalsIgnoreCase(String.valueOf(b.getHost()))
                && a.getPort() == b.getPort();
    }

    private static Map<String, String> requestHeaders(String authToken) {
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", "Kompile-Model-Staging/1.0");
        if (authToken != null && !authToken.isBlank()) {
            headers.put("Authorization", "token " + authToken);
        }
        return headers;
    }

    private static String safeUrlForDiagnostics(String value) {
        try {
            return SafeHttpTransport.safeUriForDiagnostics(URI.create(value));
        } catch (RuntimeException invalid) {
            return "<invalid-remote-uri>";
        }
    }

    private void extractTarGz(Path archive, Path destination) throws IOException {
        try (InputStream fi = Files.newInputStream(archive);
             BufferedInputStream bi = new BufferedInputStream(fi, BUFFER_SIZE);
             GzipCompressorInputStream gzi = new GzipCompressorInputStream(bi);
             TarArchiveInputStream ti = new TarArchiveInputStream(gzi)) {

            TarArchiveEntry entry;
            while ((entry = ti.getNextTarEntry()) != null) {
                Path entryPath = destination.resolve(entry.getName()).normalize();

                // Security check - prevent path traversal
                if (!entryPath.startsWith(destination)) {
                    throw new IOException("Tar entry outside destination: " + entry.getName());
                }

                if (entry.isDirectory()) {
                    Files.createDirectories(entryPath);
                } else {
                    Files.createDirectories(entryPath.getParent());
                    try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(entryPath), BUFFER_SIZE)) {
                        byte[] buffer = new byte[BUFFER_SIZE];
                        int bytesRead;
                        while ((bytesRead = ti.read(buffer)) != -1) {
                            out.write(buffer, 0, bytesRead);
                        }
                    }
                }
            }
        }
    }

    private void findExtractedFiles(Path directory, Map<String, Path> files) throws IOException {
        Files.walk(directory)
                .filter(Files::isRegularFile)
                .forEach(path -> {
                    String name = path.getFileName().toString().toLowerCase();
                    if (name.endsWith(".sdz") || name.endsWith(".fb")) {
                        files.put("model", path);
                    } else if (name.equals("vocab.txt")) {
                        files.put("vocab", path);
                    } else if (name.equals("tokenizer_config.json")) {
                        files.put("tokenizer_config", path);
                    } else if (name.equals("tokenizer.json")) {
                        files.put("tokenizer", path);
                    }
                });
    }

    private String calculateSha256(Path file) throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream is = new BufferedInputStream(Files.newInputStream(file), SHA256_BUFFER_SIZE)) {
            byte[] buffer = new byte[SHA256_BUFFER_SIZE];
            int bytesRead;
            while ((bytesRead = is.read(buffer)) != -1) {
                digest.update(buffer, 0, bytesRead);
            }
        }
        return formatSha256(digest.digest());
    }

    private static String formatSha256(byte[] hashBytes) {
        StringBuilder sb = new StringBuilder("sha256:");
        for (byte b : hashBytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
