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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3ArchiveBlobStoreTest {

    @TempDir
    Path tempDir;

    private HttpServer mockS3;
    private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    private final Map<String, Map<Integer, byte[]>> multiparts = new ConcurrentHashMap<>();
    private final AtomicInteger uploadCounter = new AtomicInteger();
    private volatile String lastAuthHeader;
    private int port;

    @BeforeEach
    void setUp() throws IOException {
        mockS3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockS3.createContext("/", this::handleS3);
        mockS3.start();
        port = mockS3.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (mockS3 != null) {
            mockS3.stop(0);
        }
    }

    @Test
    void singlePutHeadGetListAndDeleteWithSigV4() throws IOException {
        S3ArchiveBlobStore store = newStore(false, 1024 * 1024, 4096);
        Path src = tempDir.resolve("sample.txt");
        byte[] content = "hello s3 archive store".getBytes(StandardCharsets.UTF_8);
        Files.write(src, content);

        ArchiveBlobStore.BlobMeta putMeta = store.put("blobs/chats/s1/files.tar.gz", src, null);
        assertEquals("blobs/chats/s1/files.tar.gz", putMeta.key());
        assertEquals(content.length, putMeta.size());
        assertTrue(lastAuthHeader != null && lastAuthHeader.startsWith("AWS4-HMAC-SHA256 Credential=AKIA_TEST/20261130/auto/s3/aws4_request"));

        Optional<ArchiveBlobStore.BlobMeta> head = store.head("blobs/chats/s1/files.tar.gz");
        assertTrue(head.isPresent());
        assertEquals(content.length, head.get().size());
        assertTrue(store.head("blobs/chats/missing.tar.gz").isEmpty());

        Path dst = tempDir.resolve("downloaded.txt");
        store.get("blobs/chats/s1/files.tar.gz", dst);
        assertArrayEquals(content, Files.readAllBytes(dst));

        List<ArchiveBlobStore.BlobMeta> listed = store.list("blobs/chats/");
        assertEquals(1, listed.size());
        assertEquals("blobs/chats/s1/files.tar.gz", listed.get(0).key());

        store.delete("blobs/chats/s1/files.tar.gz");
        assertTrue(store.head("blobs/chats/s1/files.tar.gz").isEmpty());
    }

    @Test
    void multipartUploadAssemblesAllParts() throws IOException {
        S3ArchiveBlobStore store = newStore(false, 4096, 2048);
        Path big = tempDir.resolve("big.bin");
        byte[] payload = new byte[7000];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31 + 7);
        }
        Files.write(big, payload);

        ArchiveBlobStore.BlobMeta meta = store.put("blobs/chats/big/files.tar.gz", big, null);
        assertEquals(payload.length, meta.size());

        Path downloaded = tempDir.resolve("big-out.bin");
        store.get("blobs/chats/big/files.tar.gz", downloaded);
        assertArrayEquals(payload, Files.readAllBytes(downloaded));
    }

    @Test
    void rejectsTraversalKeysAndReadOnlyMutations() throws IOException {
        S3ArchiveBlobStore ro = newStore(true, 1024 * 1024, 4096);
        Path src = tempDir.resolve("a.txt");
        Files.writeString(src, "x");
        assertThrows(IOException.class, () -> ro.put("blobs/a.txt", src, null));
        assertThrows(IOException.class, () -> ro.delete("blobs/a.txt"));
        assertThrows(IllegalArgumentException.class, () -> ro.head("../secret"));
        assertThrows(IllegalArgumentException.class, () -> ro.head("/leading"));
    }

    private S3ArchiveBlobStore newStore(boolean readOnly, long mpThreshold, int mpPartSize) {
        Clock fixed = Clock.fixed(Instant.parse("2026-11-30T00:00:00Z"), ZoneOffset.UTC);
        return new S3ArchiveBlobStore(
                "http://127.0.0.1:" + port,
                "auto",
                "test-bucket",
                "kompile/",
                true,
                readOnly,
                "AKIA_TEST",
                "SECRET_TEST_KEY",
                null,
                HttpClient.newHttpClient(),
                fixed,
                mpThreshold,
                mpPartSize);
    }

    private void handleS3(HttpExchange ex) throws IOException {
        try {
            lastAuthHeader = ex.getRequestHeaders().getFirst("Authorization");
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getRawPath();
            String query = ex.getRequestURI().getRawQuery();
            String bucketPrefix = "/test-bucket";
            if (!path.startsWith(bucketPrefix)) {
                send(ex, 404, "NoSuchBucket");
                return;
            }
            String key = path.length() > bucketPrefix.length() + 1
                    ? URLDecoder.decode(path.substring(bucketPrefix.length() + 1), StandardCharsets.UTF_8) : "";

            if ("GET".equals(method) && key.isEmpty() && query != null && query.contains("list-type=2")) {
                String prefix = queryParam(query, "prefix");
                StringBuilder xml = new StringBuilder("<ListBucketResult><IsTruncated>false</IsTruncated>");
                for (Map.Entry<String, byte[]> e : new TreeMap<>(objects).entrySet()) {
                    if (e.getKey().startsWith(prefix)) {
                        xml.append("<Contents><Key>").append(e.getKey()).append("</Key><Size>")
                                .append(e.getValue().length).append("</Size><ETag>\"etag-")
                                .append(e.getValue().length).append("\"</ETag><LastModified>2026-11-30T00:00:00Z</LastModified></Contents>");
                    }
                }
                xml.append("</ListBucketResult>");
                send(ex, 200, xml.toString());
                return;
            }

            if ("POST".equals(method) && query != null && query.contains("uploads")) {
                String id = "up-" + uploadCounter.incrementAndGet();
                multiparts.put(id, new TreeMap<>());
                send(ex, 200, "<InitiateMultipartUploadResult><UploadId>" + id + "</UploadId></InitiateMultipartUploadResult>");
                return;
            }

            if ("PUT".equals(method) && query != null && query.contains("uploadId=")) {
                String id = queryParam(query, "uploadId");
                int part = Integer.parseInt(queryParam(query, "partNumber"));
                byte[] data = ex.getRequestBody().readAllBytes();
                multiparts.get(id).put(part, data);
                ex.getResponseHeaders().set("ETag", "\"part-" + part + "\"");
                send(ex, 200, "");
                return;
            }

            if ("POST".equals(method) && query != null && query.contains("uploadId=")) {
                String id = queryParam(query, "uploadId");
                ByteArrayOutputStream combined = new ByteArrayOutputStream();
                for (byte[] chunk : multiparts.remove(id).values()) {
                    combined.write(chunk);
                }
                objects.put(key, combined.toByteArray());
                send(ex, 200, "<CompleteMultipartUploadResult><ETag>\"mp-etag\"</ETag></CompleteMultipartUploadResult>");
                return;
            }

            if ("PUT".equals(method)) {
                byte[] data = ex.getRequestBody().readAllBytes();
                objects.put(key, data);
                ex.getResponseHeaders().set("ETag", "\"etag-" + data.length + "\"");
                send(ex, 200, "");
            } else if ("HEAD".equals(method)) {
                byte[] data = objects.get(key);
                if (data == null) {
                    ex.sendResponseHeaders(404, -1);
                } else {
                    ex.getResponseHeaders().set("Content-Length", Integer.toString(data.length));
                    ex.getResponseHeaders().set("ETag", "\"etag-" + data.length + "\"");
                    ex.sendResponseHeaders(200, -1);
                }
            } else if ("GET".equals(method)) {
                byte[] data = objects.get(key);
                if (data == null) {
                    send(ex, 404, "NoSuchKey");
                } else {
                    ex.sendResponseHeaders(200, data.length);
                    try (OutputStream out = ex.getResponseBody()) {
                        out.write(data);
                    }
                }
            } else if ("DELETE".equals(method)) {
                objects.remove(key);
                ex.sendResponseHeaders(204, -1);
            } else {
                send(ex, 405, "MethodNotAllowed");
            }
        } finally {
            ex.close();
        }
    }

    private static String queryParam(String q, String key) {
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            if (key.equals(URLDecoder.decode(k, StandardCharsets.UTF_8))) {
                return eq >= 0 ? URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8) : "";
            }
        }
        return "";
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(b);
        }
    }
}
