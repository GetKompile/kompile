/*
 *   Copyright 2026 Kompile Inc.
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
 *  limitations under the License.
 */

package ai.kompile.cli.common.blob;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * HTTP/TLS {@link ArchiveBlobStore} client for talking to another Kompile harness running
 * {@code /blob-store serve} (or {@code kompile blob-store serve}).
 *
 * <p>Protocol endpoints:</p>
 * <ul>
 *   <li>{@code GET  /v1/blobs?prefix=<p>} — JSON list of blob metadata</li>
 *   <li>{@code HEAD /v1/blobs/<key>} — metadata headers ({@code Content-Length}, {@code ETag}, {@code X-Kompile-Modified})</li>
 *   <li>{@code GET  /v1/blobs/<key>} — streams blob bytes</li>
 *   <li>{@code PUT  /v1/blobs/<key>} — uploads blob (when server is writable)</li>
 *   <li>{@code DELETE /v1/blobs/<key>} — deletes blob (when server is writable)</li>
 * </ul>
 */
public final class HttpArchiveBlobStore implements ArchiveBlobStore {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(5);

    private final String baseUrl;
    private final String bearerToken;
    private final boolean readOnly;
    private final HttpClient http;

    public HttpArchiveBlobStore(String endpointUrl,
                                String bearerToken,
                                boolean readOnly,
                                SSLContext sslContext) {
        if (endpointUrl == null || endpointUrl.isBlank()) {
            throw new IllegalArgumentException("kompile-http endpoint must not be blank");
        }
        String trimmed = endpointUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        this.baseUrl = trimmed;
        this.bearerToken = bearerToken == null ? "" : bearerToken.trim();
        this.readOnly = readOnly;
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30));
        if (sslContext != null) {
            // Identity is verified by exact SHA-256 certificate pin (PeerTls.clientContext);
            // self-signed peer certs do not carry per-IP SAN entries.
            SSLParameters sslParams = sslContext.getDefaultSSLParameters();
            sslParams.setEndpointIdentificationAlgorithm("");
            builder.sslContext(sslContext).sslParameters(sslParams);
        }
        this.http = builder.build();
    }

    @Override
    public boolean isReadOnly() {
        return readOnly;
    }

    @Override
    public Optional<BlobMeta> head(String key) throws IOException {
        String valid = ArchiveBlobStore.validateKey(key);
        HttpResponse<Void> resp = send(request(blobUri(valid))
                .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.discarding());
        if (resp.statusCode() == 404) {
            return Optional.empty();
        }
        ensureSuccess(resp.statusCode(), "HEAD " + valid, null);
        long size = resp.headers().firstValueAsLong("content-length").orElse(0L);
        String etag = stripQuotes(resp.headers().firstValue("etag").orElse(""));
        Instant modified = resp.headers().firstValue("x-kompile-modified")
                .map(HttpArchiveBlobStore::parseInstant).orElse(Instant.EPOCH);
        return Optional.of(new BlobMeta(valid, size, etag, modified));
    }

    @Override
    public BlobMeta put(String key, Path sourceFile, String sha256Hex) throws IOException {
        if (readOnly) {
            throw new IOException("Blob store is read-only");
        }
        String valid = ArchiveBlobStore.validateKey(key);
        if (sourceFile == null || Files.isSymbolicLink(sourceFile)
                || !Files.isRegularFile(sourceFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Source file must be a regular non-symlink file: " + sourceFile);
        }
        String sha = (sha256Hex == null || sha256Hex.isBlank())
                ? ArchiveBlobStore.sha256File(sourceFile) : sha256Hex;
        HttpRequest.Builder req = request(blobUri(valid))
                .PUT(HttpRequest.BodyPublishers.ofFile(sourceFile))
                .header("X-Kompile-Sha256", sha);
        HttpResponse<String> resp = send(req.build(), HttpResponse.BodyHandlers.ofString());
        ensureSuccess(resp.statusCode(), "PUT " + valid, resp.body());
        long size = Files.size(sourceFile);
        String etag = stripQuotes(resp.headers().firstValue("etag").orElse(sha));
        return new BlobMeta(valid, size, etag, Instant.now());
    }

    @Override
    public void get(String key, Path destinationFile) throws IOException {
        String valid = ArchiveBlobStore.validateKey(key);
        Path dest = destinationFile.toAbsolutePath().normalize();
        Path parent = dest.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = Files.createTempFile(parent, ".http-blob-", ".tmp");
        try {
            HttpResponse<Path> resp = send(request(blobUri(valid)).GET().build(),
                    HttpResponse.BodyHandlers.ofFile(tmp));
            if (resp.statusCode() == 404) {
                throw new NoSuchFileException("Blob not found: " + valid);
            }
            ensureSuccess(resp.statusCode(), "GET " + valid, null);
            try {
                Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Override
    public void delete(String key) throws IOException {
        if (readOnly) {
            throw new IOException("Blob store is read-only");
        }
        String valid = ArchiveBlobStore.validateKey(key);
        HttpResponse<String> resp = send(request(blobUri(valid)).DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() == 404) {
            return;
        }
        ensureSuccess(resp.statusCode(), "DELETE " + valid, resp.body());
    }

    @Override
    public List<BlobMeta> list(String prefix) throws IOException {
        String validPrefix = ArchiveBlobStore.validatePrefix(prefix);
        String url = baseUrl + "/v1/blobs?prefix=" + URLEncoder.encode(validPrefix, StandardCharsets.UTF_8);
        HttpResponse<String> resp = send(request(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        ensureSuccess(resp.statusCode(), "LIST " + validPrefix, resp.body());
        JsonNode root = MAPPER.readTree(resp.body());
        JsonNode items = root.isArray() ? root : root.path("blobs");
        List<BlobMeta> out = new ArrayList<>();
        if (items.isArray()) {
            for (JsonNode n : items) {
                String k = n.path("key").asText("");
                if (k.isEmpty()) {
                    continue;
                }
                long size = n.path("size").asLong(0L);
                String etag = n.path("etag").asText("");
                Instant modified = parseInstant(n.path("lastModified").asText(""));
                out.add(new BlobMeta(k, size, etag, modified));
            }
        }
        return out;
    }

    private HttpRequest.Builder request(URI uri) {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(REQUEST_TIMEOUT);
        if (!bearerToken.isEmpty()) {
            b.header("Authorization", "Bearer " + bearerToken);
        }
        return b;
    }

    private URI blobUri(String validKey) {
        String[] segments = validKey.split("/", -1);
        StringBuilder sb = new StringBuilder(baseUrl).append("/v1/blobs");
        for (String seg : segments) {
            sb.append('/').append(S3ArchiveBlobStore.awsUriEncode(seg));
        }
        return URI.create(sb.toString());
    }

    private <T> HttpResponse<T> send(HttpRequest req, HttpResponse.BodyHandler<T> handler) throws IOException {
        try {
            return http.send(req, handler);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("HTTP blob request interrupted: " + req.uri(), e);
        }
    }

    private static void ensureSuccess(int status, String op, String body) throws IOException {
        if (status < 200 || status >= 300) {
            String detail = body == null || body.isBlank() ? "" : ": " + body.substring(0, Math.min(300, body.length()));
            throw new IOException("kompile-http " + op + " failed with HTTP " + status + detail);
        }
    }

    private static Instant parseInstant(String text) {
        if (text == null || text.isBlank()) {
            return Instant.EPOCH;
        }
        try {
            return Instant.parse(text.trim());
        } catch (Exception ignored) {
            return Instant.EPOCH;
        }
    }

    private static String stripQuotes(String s) {
        String t = s == null ? "" : s.trim();
        if (t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            return t.substring(1, t.length() - 1);
        }
        return t;
    }
}
