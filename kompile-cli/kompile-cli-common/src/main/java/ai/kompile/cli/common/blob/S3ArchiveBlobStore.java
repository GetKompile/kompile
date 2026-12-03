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

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Pure-JDK S3-compatible {@link ArchiveBlobStore} using AWS Signature Version 4.
 *
 * <p>Works with AWS S3, Cloudflare R2, MinIO, Backblaze B2, DigitalOcean Spaces, and GCS
 * S3-interoperability endpoints with zero cloud-SDK dependencies and full GraalVM native-image
 * compatibility. Supports single-PUT uploads and S3 multipart uploads for large archives.</p>
 */
public final class S3ArchiveBlobStore implements ArchiveBlobStore {

    private static final String EMPTY_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final long MULTIPART_THRESHOLD_BYTES = 16L * 1024 * 1024;
    private static final int MULTIPART_PART_BYTES = 8 * 1024 * 1024;
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(5);
    private static final DateTimeFormatter AMZ_DATE_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_STAMP_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

    private final URI endpoint;
    private final String region;
    private final String bucket;
    private final String prefix;
    private final boolean pathStyle;
    private final boolean readOnly;
    private final String accessKey;
    private final String secretKey;
    private final String sessionToken;
    private final HttpClient http;
    private final Clock clock;
    private final long multipartThresholdBytes;
    private final int multipartPartBytes;

    public S3ArchiveBlobStore(String endpointUrl,
                              String region,
                              String bucket,
                              String prefix,
                              boolean pathStyle,
                              boolean readOnly,
                              String accessKey,
                              String secretKey,
                              String sessionToken) {
        this(endpointUrl, region, bucket, prefix, pathStyle, readOnly,
                accessKey, secretKey, sessionToken,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build(),
                Clock.systemUTC(),
                MULTIPART_THRESHOLD_BYTES,
                MULTIPART_PART_BYTES);
    }

    S3ArchiveBlobStore(String endpointUrl,
                       String region,
                       String bucket,
                       String prefix,
                       boolean pathStyle,
                       boolean readOnly,
                       String accessKey,
                       String secretKey,
                       String sessionToken,
                       HttpClient http,
                       Clock clock,
                       long multipartThresholdBytes,
                       int multipartPartBytes) {
        if (bucket == null || bucket.isBlank()) {
            throw new IllegalArgumentException("S3 bucket must not be blank");
        }
        String effectiveRegion = (region == null || region.isBlank()) ? "us-east-1" : region.trim();
        String effectiveEndpoint = (endpointUrl == null || endpointUrl.isBlank())
                ? "https://s3." + effectiveRegion + ".amazonaws.com"
                : stripTrailingSlash(endpointUrl.trim());
        this.endpoint = URI.create(effectiveEndpoint);
        this.region = effectiveRegion;
        this.bucket = bucket.trim();
        String normPrefix = prefix == null ? "" : prefix.trim();
        while (normPrefix.startsWith("/")) {
            normPrefix = normPrefix.substring(1);
        }
        if (!normPrefix.isEmpty() && !normPrefix.endsWith("/")) {
            normPrefix = normPrefix + "/";
        }
        ArchiveBlobStore.validatePrefix(normPrefix);
        this.prefix = normPrefix;
        this.pathStyle = pathStyle;
        this.readOnly = readOnly;
        this.accessKey = accessKey == null ? "" : accessKey.trim();
        this.secretKey = secretKey == null ? "" : secretKey.trim();
        this.sessionToken = (sessionToken == null || sessionToken.isBlank()) ? null : sessionToken.trim();
        this.http = http;
        this.clock = clock;
        this.multipartThresholdBytes = Math.max(1024L, multipartThresholdBytes);
        this.multipartPartBytes = Math.max(1024, multipartPartBytes);
    }

    @Override
    public boolean isReadOnly() {
        return readOnly;
    }

    @Override
    public Optional<BlobMeta> head(String key) throws IOException {
        String valid = ArchiveBlobStore.validateKey(key);
        HttpResponse<Void> resp = send("HEAD", fullKey(valid), Map.of(),
                HttpRequest.BodyPublishers.noBody(), EMPTY_SHA256, HttpResponse.BodyHandlers.discarding());
        if (resp.statusCode() == 404) {
            return Optional.empty();
        }
        ensureSuccess(resp.statusCode(), "HEAD " + valid, null);
        long size = resp.headers().firstValueAsLong("content-length").orElse(0L);
        String etag = stripQuotes(resp.headers().firstValue("etag").orElse(""));
        Instant modified = resp.headers().firstValue("last-modified")
                .map(S3ArchiveBlobStore::parseHttpDate).orElse(Instant.EPOCH);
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
        long size = Files.size(sourceFile);
        String objectKey = fullKey(valid);
        if (size > multipartThresholdBytes) {
            return putMultipart(valid, objectKey, sourceFile, size);
        }
        String sha = (sha256Hex == null || sha256Hex.isBlank())
                ? ArchiveBlobStore.sha256File(sourceFile) : sha256Hex;
        HttpResponse<String> resp = send("PUT", objectKey, Map.of(),
                HttpRequest.BodyPublishers.ofFile(sourceFile), sha, HttpResponse.BodyHandlers.ofString());
        ensureSuccess(resp.statusCode(), "PUT " + valid, resp.body());
        String etag = stripQuotes(resp.headers().firstValue("etag").orElse(sha));
        return new BlobMeta(valid, size, etag, Instant.now(clock));
    }

    private BlobMeta putMultipart(String logicalKey, String objectKey, Path sourceFile, long size) throws IOException {
        HttpResponse<String> initResp = send("POST", objectKey, Map.of("uploads", ""),
                HttpRequest.BodyPublishers.noBody(), EMPTY_SHA256, HttpResponse.BodyHandlers.ofString());
        ensureSuccess(initResp.statusCode(), "INIT MULTIPART " + logicalKey, initResp.body());
        String uploadId = extractXmlText(initResp.body(), "UploadId");
        if (uploadId == null || uploadId.isBlank()) {
            throw new IOException("S3 CreateMultipartUpload returned no UploadId");
        }
        List<String> partEtags = new ArrayList<>();
        try {
            try (FileChannel ch = FileChannel.open(sourceFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buf = new byte[multipartPartBytes];
                int partNumber = 1;
                long remaining = size;
                while (remaining > 0) {
                    int want = (int) Math.min(buf.length, remaining);
                    int filled = 0;
                    while (filled < want) {
                        int n = ch.read(ByteBuffer.wrap(buf, filled, want - filled));
                        if (n < 0) {
                            break;
                        }
                        filled += n;
                    }
                    byte[] payload = filled == buf.length ? buf : Arrays.copyOf(buf, filled);
                    String partSha = sha256Bytes(payload);
                    Map<String, String> query = new TreeMap<>();
                    query.put("partNumber", Integer.toString(partNumber));
                    query.put("uploadId", uploadId);
                    HttpResponse<String> partResp = send("PUT", objectKey, query,
                            HttpRequest.BodyPublishers.ofByteArray(payload), partSha,
                            HttpResponse.BodyHandlers.ofString());
                    ensureSuccess(partResp.statusCode(), "UPLOAD PART " + partNumber + " " + logicalKey, partResp.body());
                    String etag = stripQuotes(partResp.headers().firstValue("etag").orElse(""));
                    partEtags.add(etag);
                    remaining -= filled;
                    partNumber++;
                }
            }
            StringBuilder xml = new StringBuilder("<CompleteMultipartUpload>");
            for (int i = 0; i < partEtags.size(); i++) {
                xml.append("<Part><PartNumber>").append(i + 1)
                        .append("</PartNumber><ETag>\"").append(escapeXml(partEtags.get(i)))
                        .append("\"</ETag></Part>");
            }
            xml.append("</CompleteMultipartUpload>");
            byte[] completeBytes = xml.toString().getBytes(StandardCharsets.UTF_8);
            HttpResponse<String> completeResp = send("POST", objectKey, Map.of("uploadId", uploadId),
                    HttpRequest.BodyPublishers.ofByteArray(completeBytes), sha256Bytes(completeBytes),
                    HttpResponse.BodyHandlers.ofString());
            ensureSuccess(completeResp.statusCode(), "COMPLETE MULTIPART " + logicalKey, completeResp.body());
            String finalEtag = stripQuotes(extractXmlText(completeResp.body(), "ETag"));
            if (finalEtag.isEmpty()) {
                finalEtag = stripQuotes(completeResp.headers().firstValue("etag").orElse(""));
            }
            return new BlobMeta(logicalKey, size, finalEtag, Instant.now(clock));
        } catch (IOException | RuntimeException failure) {
            try {
                send("DELETE", objectKey, Map.of("uploadId", uploadId),
                        HttpRequest.BodyPublishers.noBody(), EMPTY_SHA256, HttpResponse.BodyHandlers.discarding());
            } catch (IOException ignored) {
                // Best-effort abort.
            }
            throw failure;
        }
    }

    @Override
    public void get(String key, Path destinationFile) throws IOException {
        String valid = ArchiveBlobStore.validateKey(key);
        Path dest = destinationFile.toAbsolutePath().normalize();
        Path parent = dest.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = Files.createTempFile(parent, ".s3-get-", ".tmp");
        try {
            HttpResponse<Path> resp = send("GET", fullKey(valid), Map.of(),
                    HttpRequest.BodyPublishers.noBody(), EMPTY_SHA256, HttpResponse.BodyHandlers.ofFile(tmp));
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
        HttpResponse<String> resp = send("DELETE", fullKey(valid), Map.of(),
                HttpRequest.BodyPublishers.noBody(), EMPTY_SHA256, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() == 404) {
            return;
        }
        ensureSuccess(resp.statusCode(), "DELETE " + valid, resp.body());
    }

    @Override
    public List<BlobMeta> list(String keyPrefix) throws IOException {
        String validPrefix = ArchiveBlobStore.validatePrefix(keyPrefix);
        String fullPrefix = prefix + validPrefix;
        List<BlobMeta> out = new ArrayList<>();
        String continuation = null;
        while (true) {
            Map<String, String> query = new TreeMap<>();
            query.put("list-type", "2");
            if (!fullPrefix.isEmpty()) {
                query.put("prefix", fullPrefix);
            }
            if (continuation != null && !continuation.isEmpty()) {
                query.put("continuation-token", continuation);
            }
            HttpResponse<String> resp = send("GET", null, query,
                    HttpRequest.BodyPublishers.noBody(), EMPTY_SHA256, HttpResponse.BodyHandlers.ofString());
            ensureSuccess(resp.statusCode(), "LIST " + validPrefix, resp.body());
            Document doc = parseXml(resp.body());
            NodeList contents = doc.getElementsByTagName("Contents");
            for (int i = 0; i < contents.getLength(); i++) {
                Element el = (Element) contents.item(i);
                String rawKey = childText(el, "Key");
                if (rawKey == null || rawKey.endsWith("/") || !rawKey.startsWith(prefix)) {
                    continue;
                }
                String logical = rawKey.substring(prefix.length());
                if (logical.isEmpty()) {
                    continue;
                }
                long size = parseLong(childText(el, "Size"));
                String etag = stripQuotes(childText(el, "ETag"));
                Instant modified = parseIsoInstant(childText(el, "LastModified"));
                out.add(new BlobMeta(logical, size, etag, modified));
            }
            String truncated = extractXmlText(doc, "IsTruncated");
            if (!"true".equalsIgnoreCase(truncated)) {
                break;
            }
            continuation = extractXmlText(doc, "NextContinuationToken");
            if (continuation == null || continuation.isBlank()) {
                break;
            }
        }
        return out;
    }

    private <T> HttpResponse<T> send(String method,
                                     String objectKey,
                                     Map<String, String> queryParams,
                                     HttpRequest.BodyPublisher body,
                                     String payloadSha256,
                                     HttpResponse.BodyHandler<T> handler) throws IOException {
        String canonicalUri = canonicalUri(objectKey);
        String canonicalQuery = canonicalQueryString(queryParams);
        String host = hostHeader();
        String fullUrl = baseSchemeAndHost(host) + canonicalUri
                + (canonicalQuery.isEmpty() ? "" : "?" + canonicalQuery);

        Instant now = Instant.now(clock);
        String amzDate = AMZ_DATE_FMT.format(now);
        String dateStamp = DATE_STAMP_FMT.format(now);

        Map<String, String> signedHeadersMap = new TreeMap<>();
        signedHeadersMap.put("host", host);
        signedHeadersMap.put("x-amz-content-sha256", payloadSha256);
        signedHeadersMap.put("x-amz-date", amzDate);
        if (sessionToken != null) {
            signedHeadersMap.put("x-amz-security-token", sessionToken);
        }

        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(fullUrl))
                .timeout(REQUEST_TIMEOUT)
                .method(method, body)
                .header("x-amz-content-sha256", payloadSha256)
                .header("x-amz-date", amzDate);
        if (sessionToken != null) {
            req.header("x-amz-security-token", sessionToken);
        }
        if (!accessKey.isEmpty() && !secretKey.isEmpty()) {
            String auth = signV4(method, canonicalUri, canonicalQuery, signedHeadersMap,
                    payloadSha256, amzDate, dateStamp);
            req.header("Authorization", auth);
        }

        try {
            return http.send(req.build(), handler);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("S3 request interrupted: " + method + " " + canonicalUri, e);
        }
    }

    private String signV4(String method,
                          String canonicalUri,
                          String canonicalQuery,
                          Map<String, String> headers,
                          String payloadHash,
                          String amzDate,
                          String dateStamp) throws IOException {
        StringBuilder canonicalHeaders = new StringBuilder();
        StringBuilder signedHeaderNames = new StringBuilder();
        for (Map.Entry<String, String> e : headers.entrySet()) {
            canonicalHeaders.append(e.getKey()).append(':').append(e.getValue().trim()).append('\n');
            if (!signedHeaderNames.isEmpty()) {
                signedHeaderNames.append(';');
            }
            signedHeaderNames.append(e.getKey());
        }
        String canonicalRequest = method + "\n"
                + canonicalUri + "\n"
                + canonicalQuery + "\n"
                + canonicalHeaders + "\n"
                + signedHeaderNames + "\n"
                + payloadHash;

        String scope = dateStamp + "/" + region + "/s3/aws4_request";
        String stringToSign = "AWS4-HMAC-SHA256\n"
                + amzDate + "\n"
                + scope + "\n"
                + sha256Bytes(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] kDate = hmacSha256(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), dateStamp);
        byte[] kRegion = hmacSha256(kDate, region);
        byte[] kService = hmacSha256(kRegion, "s3");
        byte[] kSigning = hmacSha256(kService, "aws4_request");
        String signature = HexFormat.of().formatHex(hmacSha256(kSigning, stringToSign));

        return "AWS4-HMAC-SHA256 Credential=" + accessKey + "/" + scope
                + ", SignedHeaders=" + signedHeaderNames
                + ", Signature=" + signature;
    }

    private String fullKey(String logicalKey) {
        return prefix + logicalKey;
    }

    private String hostHeader() {
        String baseHost = endpoint.getHost();
        String effectiveHost = pathStyle ? baseHost : bucket + "." + baseHost;
        int port = endpoint.getPort();
        if (port > 0 && !isDefaultPort(endpoint.getScheme(), port)) {
            return effectiveHost + ":" + port;
        }
        return effectiveHost;
    }

    private String baseSchemeAndHost(String hostHeader) {
        return endpoint.getScheme() + "://" + hostHeader;
    }

    private String canonicalUri(String objectKey) {
        StringBuilder sb = new StringBuilder();
        String basePath = endpoint.getPath();
        if (basePath != null && !basePath.isEmpty() && !basePath.equals("/")) {
            sb.append(encodePath(stripTrailingSlash(basePath)));
        }
        if (pathStyle) {
            sb.append('/').append(awsUriEncode(bucket));
        }
        if (objectKey != null && !objectKey.isEmpty()) {
            sb.append('/').append(encodePath(objectKey));
        } else if (sb.isEmpty()) {
            sb.append('/');
        }
        return sb.toString();
    }

    private static String encodePath(String path) {
        String[] parts = path.split("/", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                sb.append('/');
            }
            sb.append(awsUriEncode(parts[i]));
        }
        return sb.toString();
    }

    private static String canonicalQueryString(Map<String, String> params) {
        if (params == null || params.isEmpty()) {
            return "";
        }
        Map<String, String> sorted = new TreeMap<>(params);
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            if (!sb.isEmpty()) {
                sb.append('&');
            }
            sb.append(awsUriEncode(e.getKey())).append('=').append(awsUriEncode(e.getValue() == null ? "" : e.getValue()));
        }
        return sb.toString();
    }

    static String awsUriEncode(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        return URLEncoder.encode(input, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("*", "%2A")
                .replace("%7E", "~");
    }

    private static byte[] hmacSha256(byte[] key, String data) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IOException("HmacSHA256 failed", e);
        }
    }

    private static String sha256Bytes(byte[] data) {
        MessageDigest d = ArchiveBlobStore.newSha256();
        return HexFormat.of().formatHex(d.digest(data));
    }

    private static void ensureSuccess(int status, String op, String body) throws IOException {
        if (status < 200 || status >= 300) {
            String detail = body == null || body.isBlank() ? "" : ": " + truncate(body, 400);
            throw new IOException("S3 " + op + " failed with HTTP " + status + detail);
        }
    }

    private static Document parseXml(String xml) throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setExpandEntityReferences(false);
            try (InputStream in = new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))) {
                return factory.newDocumentBuilder().parse(in);
            }
        } catch (Exception e) {
            throw new IOException("Failed to parse S3 XML response: " + e.getMessage(), e);
        }
    }

    private static String extractXmlText(String xml, String tag) throws IOException {
        return extractXmlText(parseXml(xml), tag);
    }

    private static String extractXmlText(Document doc, String tag) {
        NodeList nodes = doc.getElementsByTagName(tag);
        if (nodes.getLength() == 0) {
            return "";
        }
        String text = nodes.item(0).getTextContent();
        return text == null ? "" : text.trim();
    }

    private static String childText(Element parent, String tag) {
        NodeList nodes = parent.getElementsByTagName(tag);
        if (nodes.getLength() == 0) {
            return null;
        }
        return nodes.item(0).getTextContent();
    }

    private static String stripTrailingSlash(String s) {
        String out = s;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    private static String stripQuotes(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        if (t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            return t.substring(1, t.length() - 1);
        }
        return t;
    }

    private static boolean isDefaultPort(String scheme, int port) {
        return ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443);
    }

    private static Instant parseHttpDate(String header) {
        try {
            return ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (Exception ignored) {
            return Instant.EPOCH;
        }
    }

    private static Instant parseIsoInstant(String text) {
        if (text == null || text.isBlank()) {
            return Instant.EPOCH;
        }
        try {
            return Instant.parse(text.trim());
        } catch (Exception ignored) {
            return Instant.EPOCH;
        }
    }

    private static long parseLong(String text) {
        if (text == null || text.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static String escapeXml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
