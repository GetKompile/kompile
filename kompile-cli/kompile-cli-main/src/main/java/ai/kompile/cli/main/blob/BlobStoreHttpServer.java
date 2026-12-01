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

package ai.kompile.cli.main.blob;

import ai.kompile.cli.common.blob.ArchiveBlobStore;
import ai.kompile.cli.common.blob.BlobStoreConfig;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.sync.PeerTls;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lightweight, harness-native TLS/HTTPS blob store server backed by {@link LocalKompileBlobAdapter}.
 *
 * <p>Uses zero Spring or {@code kompile-app} dependencies — pure JDK {@link HttpsServer} plus
 * {@link PeerTls} certificate pinning and constant-time Bearer token authentication.</p>
 */
public final class BlobStoreHttpServer implements AutoCloseable {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final String BLOBS_PATH = "/v1/blobs";
    private static final Map<Path, BlobStoreHttpServer> RUNNING = new ConcurrentHashMap<>();

    private final Path kompileHome;
    private final ArchiveBlobStore adapter;
    private final String bindHost;
    private final int boundPort;
    private final String fingerprint;
    private final Path tokenFile;
    private final byte[] expectedTokenBytes;
    private final HttpServer server;
    private final ExecutorService executor;

    public record ServerInfo(String endpoint,
                             String bind,
                             int port,
                             String fingerprint,
                             String tokenFile,
                             boolean readOnly) {}

    private BlobStoreHttpServer(Path kompileHome,
                                ArchiveBlobStore adapter,
                                String bindHost,
                                int port,
                                String fingerprint,
                                Path tokenFile,
                                String token,
                                SSLContext sslContext) throws IOException {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.adapter = adapter;
        this.bindHost = bindHost;
        this.fingerprint = fingerprint;
        this.tokenFile = tokenFile;
        this.expectedTokenBytes = token.getBytes(StandardCharsets.UTF_8);

        InetSocketAddress addr = new InetSocketAddress(bindHost, port);
        HttpsServer https = HttpsServer.create(addr, 0);
        https.setHttpsConfigurator(new HttpsConfigurator(sslContext));
        this.server = https;
        this.boundPort = server.getAddress().getPort();
        this.executor = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "kompile-blob-serve");
            t.setDaemon(true);
            return t;
        });
        this.server.setExecutor(executor);
        this.server.createContext(BLOBS_PATH, this::handle);
    }

    /** Starts (or returns the already-running) harness blob server for {@code kompileHome}. */
    public static synchronized BlobStoreHttpServer start(Path kompileHome, BlobStoreConfig config) throws Exception {
        Path normalized = kompileHome.toAbsolutePath().normalize();
        BlobStoreHttpServer existing = RUNNING.get(normalized);
        if (existing != null) {
            return existing;
        }
        BlobStoreConfig.ServeConfig sc = config.serve != null ? config.serve : new BlobStoreConfig.ServeConfig();
        Path identityDir = (sc.identityPath != null && !sc.identityPath.isBlank())
                ? Path.of(sc.identityPath).toAbsolutePath().normalize()
                : normalized.resolve("blob-server").resolve("identity");
        if (!Files.exists(identityDir, LinkOption.NOFOLLOW_LINKS)) {
            PeerTls.init(identityDir);
        }
        Path p12 = identityDir.resolve("identity.p12");
        Path passwordFile = identityDir.resolve("password");
        Path tokenFile = identityDir.resolve("token");
        String fingerprint = PeerTls.fingerprint(p12, passwordFile);
        String token = PeerTls.readSecret(tokenFile);
        SSLContext sslContext = PeerTls.serverContext(p12, passwordFile);

        Path storageRoot = (sc.storagePath != null && !sc.storagePath.isBlank())
                ? Path.of(sc.storagePath).toAbsolutePath().normalize()
                : normalized.resolve("blob-server").resolve("blobs");
        LocalKompileBlobAdapter adapter = new LocalKompileBlobAdapter(
                normalized,
                config.effectiveHostId(),
                sc.readOnly,
                sc.shareLiveTranscripts,
                sc.scopes,
                storageRoot);

        String bind = (sc.bind == null || sc.bind.isBlank()) ? "127.0.0.1" : sc.bind.trim();
        BlobStoreHttpServer created = new BlobStoreHttpServer(
                normalized, adapter, bind, sc.port, fingerprint, tokenFile, token, sslContext);
        created.server.start();
        RUNNING.put(normalized, created);
        return created;
    }

    public static Optional<BlobStoreHttpServer> running(Path kompileHome) {
        return Optional.ofNullable(RUNNING.get(kompileHome.toAbsolutePath().normalize()));
    }

    public static synchronized boolean stop(Path kompileHome) {
        BlobStoreHttpServer srv = RUNNING.remove(kompileHome.toAbsolutePath().normalize());
        if (srv == null) {
            return false;
        }
        srv.close();
        return true;
    }

    public ServerInfo info() {
        String displayHost = "0.0.0.0".equals(bindHost) ? "127.0.0.1" : bindHost;
        return new ServerInfo(
                "https://" + displayHost + ":" + boundPort,
                bindHost,
                boundPort,
                fingerprint,
                tokenFile.toString(),
                adapter.isReadOnly());
    }

    public int port() {
        return boundPort;
    }

    public String fingerprint() {
        return fingerprint;
    }

    public Path tokenFile() {
        return tokenFile;
    }

    private void handle(HttpExchange ex) throws IOException {
        try {
            if (!isAuthorized(ex)) {
                sendText(ex, 401, "Unauthorized");
                return;
            }
            String method = ex.getRequestMethod();
            String rawPath = ex.getRequestURI().getRawPath();
            if (BLOBS_PATH.equals(rawPath) || (BLOBS_PATH + "/").equals(rawPath)) {
                if ("GET".equals(method)) {
                    handleList(ex);
                } else {
                    sendText(ex, 405, "Method not allowed");
                }
                return;
            }
            if (!rawPath.startsWith(BLOBS_PATH + "/")) {
                sendText(ex, 404, "Not found");
                return;
            }
            String encodedKey = rawPath.substring((BLOBS_PATH + "/").length());
            String key = decodeKey(encodedKey);
            ArchiveBlobStore.validateKey(key);

            switch (method) {
                case "HEAD" -> handleHead(ex, key);
                case "GET" -> handleGet(ex, key);
                case "PUT" -> handlePut(ex, key);
                case "DELETE" -> handleDelete(ex, key);
                default -> sendText(ex, 405, "Method not allowed");
            }
        } catch (IllegalArgumentException bad) {
            sendText(ex, 400, bad.getMessage());
        } catch (NoSuchFileException missing) {
            sendText(ex, 404, missing.getMessage());
        } catch (IOException io) {
            String msg = io.getMessage() == null ? "I/O error" : io.getMessage();
            int status = msg.contains("read-only") || msg.contains("not permitted") ? 403 : 500;
            sendText(ex, status, msg);
        } finally {
            ex.close();
        }
    }

    private void handleList(HttpExchange ex) throws IOException {
        String prefix = queryParam(ex.getRequestURI().getRawQuery(), "prefix");
        List<ArchiveBlobStore.BlobMeta> metas = adapter.list(prefix);
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode arr = root.putArray("blobs");
        for (ArchiveBlobStore.BlobMeta m : metas) {
            ObjectNode n = arr.addObject();
            n.put("key", m.key());
            n.put("size", m.size());
            n.put("etag", m.etag());
            n.put("lastModified", m.lastModified().toString());
        }
        byte[] json = MAPPER.writeValueAsBytes(root);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(200, json.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(json);
        }
    }

    private void handleHead(HttpExchange ex, String key) throws IOException {
        Optional<ArchiveBlobStore.BlobMeta> meta = adapter.head(key);
        if (meta.isEmpty()) {
            ex.sendResponseHeaders(404, -1);
            return;
        }
        ArchiveBlobStore.BlobMeta m = meta.get();
        ex.getResponseHeaders().set("ETag", "\"" + m.etag() + "\"");
        ex.getResponseHeaders().set("X-Kompile-Modified", m.lastModified().toString());
        ex.getResponseHeaders().set("Content-Length", Long.toString(m.size()));
        ex.sendResponseHeaders(200, -1);
    }

    private void handleGet(HttpExchange ex, String key) throws IOException {
        Optional<ArchiveBlobStore.BlobMeta> meta = adapter.head(key);
        if (meta.isEmpty()) {
            sendText(ex, 404, "Blob not found");
            return;
        }
        ArchiveBlobStore.BlobMeta m = meta.get();
        String ifNoneMatch = ex.getRequestHeaders().getFirst("If-None-Match");
        if (ifNoneMatch != null && stripQuotes(ifNoneMatch).equals(m.etag())) {
            ex.getResponseHeaders().set("ETag", "\"" + m.etag() + "\"");
            ex.sendResponseHeaders(304, -1);
            return;
        }
        Path tmp = Files.createTempFile("kompile-blob-serve-", ".tmp");
        try {
            adapter.get(key, tmp);
            long size = Files.size(tmp);
            ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
            ex.getResponseHeaders().set("ETag", "\"" + m.etag() + "\"");
            ex.getResponseHeaders().set("X-Kompile-Modified", m.lastModified().toString());
            ex.sendResponseHeaders(200, size);
            try (InputStream in = Files.newInputStream(tmp, LinkOption.NOFOLLOW_LINKS);
                 OutputStream out = ex.getResponseBody()) {
                in.transferTo(out);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private void handlePut(HttpExchange ex, String key) throws IOException {
        if (adapter.isReadOnly()) {
            sendText(ex, 403, "Blob store server is read-only");
            return;
        }
        Path tmp = Files.createTempFile("kompile-blob-put-", ".tmp");
        try {
            try (InputStream in = ex.getRequestBody()) {
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            }
            String sha = ex.getRequestHeaders().getFirst("X-Kompile-Sha256");
            ArchiveBlobStore.BlobMeta stored = adapter.put(key, tmp, sha);
            ex.getResponseHeaders().set("ETag", "\"" + stored.etag() + "\"");
            sendText(ex, 200, "OK");
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private void handleDelete(HttpExchange ex, String key) throws IOException {
        if (adapter.isReadOnly()) {
            sendText(ex, 403, "Blob store server is read-only");
            return;
        }
        adapter.delete(key);
        ex.sendResponseHeaders(204, -1);
    }

    private boolean isAuthorized(HttpExchange ex) {
        String header = ex.getRequestHeaders().getFirst("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            return false;
        }
        byte[] supplied = header.substring("Bearer ".length()).trim().getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expectedTokenBytes, supplied);
    }

    private static String decodeKey(String encodedPath) {
        String[] parts = encodedPath.split("/", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                sb.append('/');
            }
            sb.append(URLDecoder.decode(parts[i], StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private static String queryParam(String rawQuery, String name) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            if (name.equals(URLDecoder.decode(k, StandardCharsets.UTF_8))) {
                return eq >= 0 ? URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8) : "";
            }
        }
        return "";
    }

    private static String stripQuotes(String s) {
        String t = s.trim();
        return t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"") ? t.substring(1, t.length() - 1) : t;
    }

    private static void sendText(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = (body == null ? "" : body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Override
    public void close() {
        RUNNING.remove(kompileHome, this);
        server.stop(0);
        executor.shutdownNow();
    }
}
