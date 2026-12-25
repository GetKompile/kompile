/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools.grounding;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.web.client.RestTemplate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Pure-JDK HTTP client for the crawl and graph grounding tools.
 *
 * <p>Supports two construction paths:</p>
 * <ul>
 *   <li>Production: {@link #GroundingBackendClient(String)} — uses {@link HttpClient} with zero
 *       Spring dependencies so the slim {@code kompile-cli-harness} can talk to remote
 *       {@code kompile-app} servers out of the box.</li>
 *   <li>Testing: {@link #GroundingBackendClient(String, RestTemplate)} — delegates to
 *       {@link RestTemplateGroundingTransport} so existing {@code MockRestServiceServer} tests
 *       run without any real HTTP server.</li>
 * </ul>
 *
 * <p>{@link #isAvailable()} returns {@code true} only when a non-blank base URL was supplied at
 * construction time — no port probing, no global static state.</p>
 */
public class GroundingBackendClient {

    private static final ObjectMapper ERROR_MAPPER = new ObjectMapper();
    private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(35);
    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "apikey", "token", "accesstoken", "refreshtoken", "secret", "password",
            "authorization", "credential", "credentials", "privatekey", "clientsecret");

    private final String baseUrl;
    private final Transport transport;
    private final boolean jdkTransport;

    /** Production constructor — pure JDK HttpClient with sensible connect/read timeouts. */
    GroundingBackendClient(String baseUrl) {
        this.baseUrl = normalise(baseUrl);
        this.transport = new JdkHttpTransport();
        this.jdkTransport = true;
    }

    /**
     * Visible for testing — accepts an injected Spring {@code RestTemplate} so existing
     * {@code MockRestServiceServer} tests intercept calls without starting a real server.
     */
    GroundingBackendClient(String baseUrl, RestTemplate restTemplate) {
        this.baseUrl = normalise(baseUrl);
        this.transport = new RestTemplateGroundingTransport(restTemplate);
        this.jdkTransport = false;
    }

    /** Pure-JDK transport constructor for custom test stubs. */
    GroundingBackendClient(String baseUrl, Transport transport) {
        this.baseUrl = normalise(baseUrl);
        this.transport = transport;
        this.jdkTransport = false;
    }

    /** Returns {@code true} when a non-blank base URL was supplied at construction time. */
    boolean isAvailable() {
        return baseUrl != null;
    }

    /** True when using the production pure-JDK HttpClient transport (zero Spring classes). */
    boolean usesJdkHttpClient() {
        return jdkTransport;
    }

    GroundingResponse post(String path, String jsonBody) {
        return transport.postJson(baseUrl + path, jsonBody, DEFAULT_READ_TIMEOUT);
    }

    GroundingResponse post(String path, String jsonBody, Duration readTimeout) {
        Duration effective = readTimeout != null ? readTimeout : DEFAULT_READ_TIMEOUT;
        return transport.postJson(baseUrl + path, jsonBody, effective);
    }

    GroundingResponse put(String path, String jsonBody) {
        return transport.putJson(baseUrl + path, jsonBody, DEFAULT_READ_TIMEOUT);
    }

    GroundingResponse put(String path, String jsonBody, Duration readTimeout) {
        Duration effective = readTimeout != null ? readTimeout : DEFAULT_READ_TIMEOUT;
        return transport.putJson(baseUrl + path, jsonBody, effective);
    }

    GroundingResponse postMultipartFile(
            String path, Path file, Long factSheetId, boolean requireManaged) {
        return transport.postMultipartFile(baseUrl + path, file, factSheetId, requireManaged);
    }

    GroundingResponse get(String path) {
        return transport.getJson(baseUrl + path, DEFAULT_READ_TIMEOUT);
    }

    GroundingResponse get(String path, Duration readTimeout) {
        Duration effective = readTimeout != null ? readTimeout : DEFAULT_READ_TIMEOUT;
        return transport.getJson(baseUrl + path, effective);
    }

    GroundingResponse delete(String path) {
        return transport.deleteJson(baseUrl + path);
    }

    BinaryResponse getBytes(String path) {
        return transport.getBytes(baseUrl + path);
    }

    /**
     * The server's own explanation in an error body: its {@code message}, else its
     * {@code error}, else the body itself cut to 200 characters.
     */
    static String errorMessage(String body) {
        if (body == null || body.isBlank()) return "";
        try {
            JsonNode json = ERROR_MAPPER.readTree(body);
            String msg = json.path("message").asText(null);
            if (msg != null && !msg.isBlank()) return msg;
            msg = json.path("error").asText(null);
            if (msg != null && !msg.isBlank()) return msg;
        } catch (Exception ignored) {
            // Not JSON: report the body as sent.
        }
        return body.length() > 200 ? body.substring(0, 200) + "..." : body;
    }

    /** Why a request never got an answer, as its innermost cause puts it. */
    static String failureReason(Throwable failure) {
        String reason = null;
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message != null && !message.isBlank()) {
                reason = cause instanceof UnknownHostException ? "unknown host " + message : message;
            }
        }
        return reason != null ? reason : failure.getClass().getSimpleName();
    }

    /** Pure-Jackson graph selector conflict check shared by remote and local paths. */
    public static String selectorConflict(JsonNode params) {
        if (params == null) {
            return null;
        }
        boolean hasFactSheetId = params.hasNonNull("factSheetId") || params.hasNonNull("fact_sheet_id");
        boolean hasKnowledgeBase = false;
        for (String field : List.of("knowledgeBase", "knowledge_base")) {
            JsonNode value = params.get(field);
            if (value != null && !value.isNull() && !value.asText("").trim().isBlank()) {
                hasKnowledgeBase = true;
                break;
            }
        }
        return hasFactSheetId && hasKnowledgeBase
                ? "knowledgeBase and factSheetId are mutually exclusive graph selectors"
                : null;
    }

    /** Pure-Jackson properties node to map conversion. */
    static Map<String, Object> propertiesMap(JsonNode properties, ObjectMapper mapper) {
        return properties != null && properties.isObject()
                ? mapper.convertValue(properties, new TypeReference<Map<String, Object>>() {})
                : Map.of();
    }

    /** Lightweight pure-Jackson credential redaction for remote-only harness responses. */
    static JsonNode redactSensitive(JsonNode node) {
        if (node == null || node.isNull()) return node;
        if (node.isObject()) {
            ObjectNode copy = ERROR_MAPPER.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String normalized = entry.getKey().toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
                boolean sensitive = SENSITIVE_KEYS.contains(normalized)
                        || normalized.endsWith("secret")
                        || normalized.endsWith("password")
                        || normalized.endsWith("apikey")
                        || normalized.endsWith("token");
                if (sensitive && entry.getValue().isTextual() && !entry.getValue().asText("").isBlank()) {
                    copy.put(entry.getKey(), "***");
                } else {
                    copy.set(entry.getKey(), redactSensitive(entry.getValue()));
                }
            }
            return copy;
        }
        if (node.isArray()) {
            ArrayNode copy = ERROR_MAPPER.createArrayNode();
            for (JsonNode child : node) {
                copy.add(redactSensitive(child));
            }
            return copy;
        }
        return node;
    }

    private static String normalise(String url) {
        if (url == null || url.isBlank()) return null;
        return url.replaceAll("/+$", "");
    }

    /** Unchecked transport error (connection refused, DNS error, socket timeout, I/O error). */
    static final class TransportException extends RuntimeException {
        TransportException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    interface Transport {
        GroundingResponse postJson(String url, String jsonBody, Duration readTimeout);
        default GroundingResponse putJson(String url, String jsonBody, Duration readTimeout) {
            throw new UnsupportedOperationException("PUT not implemented on transport");
        }
        GroundingResponse postMultipartFile(String url, Path file, Long factSheetId, boolean requireManaged);
        GroundingResponse getJson(String url, Duration readTimeout);
        GroundingResponse deleteJson(String url);
        BinaryResponse getBytes(String url);
    }

    private static final class JdkHttpTransport implements Transport {

        private HttpClient client(Duration connectTimeout) {
            return ai.kompile.cli.common.http.KompileHttpClient.sharedHttpClient(connectTimeout);
        }

        @Override
        public GroundingResponse postJson(String url, String jsonBody, Duration readTimeout) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(readTimeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody == null ? "" : jsonBody, StandardCharsets.UTF_8))
                    .build();
            return sendString(request, readTimeout);
        }

        @Override
        public GroundingResponse putJson(String url, String jsonBody, Duration readTimeout) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(readTimeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(jsonBody == null ? "" : jsonBody, StandardCharsets.UTF_8))
                    .build();
            return sendString(request, readTimeout);
        }

        @Override
        public GroundingResponse postMultipartFile(
                String url, Path file, Long factSheetId, boolean requireManaged) {
            try {
                String boundary = "----KompileBoundary" + UUID.randomUUID().toString().replace("-", "");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                String fileName = file.getFileName() != null ? file.getFileName().toString() : "graph.kgraph";
                writeAscii(out, "--" + boundary + "\r\n");
                writeAscii(out, "Content-Disposition: form-data; name=\"file\"; filename=\""
                        + fileName.replace("\"", "_") + "\"\r\n");
                writeAscii(out, "Content-Type: application/octet-stream\r\n\r\n");
                out.write(Files.readAllBytes(file));
                writeAscii(out, "\r\n");
                if (factSheetId != null) {
                    writeFormField(out, boundary, "factSheetId", factSheetId.toString());
                }
                if (requireManaged) {
                    writeFormField(out, boundary, "requireManaged", "true");
                }
                writeAscii(out, "--" + boundary + "--\r\n");

                HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                        .timeout(DEFAULT_READ_TIMEOUT)
                        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()))
                        .build();
                return sendString(request, DEFAULT_READ_TIMEOUT);
            } catch (IOException e) {
                throw new TransportException("Failed to build multipart request for " + url + ": " + e.getMessage(), e);
            }
        }

        @Override
        public GroundingResponse getJson(String url, Duration readTimeout) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(readTimeout)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            return sendString(request, readTimeout);
        }

        @Override
        public GroundingResponse deleteJson(String url) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(DEFAULT_READ_TIMEOUT)
                    .header("Accept", "application/json")
                    .DELETE()
                    .build();
            return sendString(request, DEFAULT_READ_TIMEOUT);
        }

        @Override
        public BinaryResponse getBytes(String url) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(DEFAULT_READ_TIMEOUT)
                    .GET()
                    .build();
            try {
                HttpResponse<byte[]> resp = client(DEFAULT_CONNECT_TIMEOUT).send(request, HttpResponse.BodyHandlers.ofByteArray());
                return new BinaryResponse(resp.statusCode(), resp.body() != null ? resp.body() : new byte[0]);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TransportException("Interrupted waiting for " + url, e);
            } catch (IOException e) {
                throw new TransportException("I/O error on GET " + url + ": " + e.getMessage(), e);
            }
        }

        private GroundingResponse sendString(HttpRequest request, Duration readTimeout) {
            Duration connectTimeout = readTimeout.compareTo(DEFAULT_CONNECT_TIMEOUT) < 0
                    ? readTimeout
                    : DEFAULT_CONNECT_TIMEOUT;
            HttpClient client = client(connectTimeout);
            try {
                HttpResponse<String> resp = client.send(
                        request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                return new GroundingResponse(resp.statusCode(), resp.body() != null ? resp.body() : "");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TransportException("Interrupted waiting for " + request.uri(), e);
            } catch (IOException e) {
                throw new TransportException("I/O error on " + request.method() + " " + request.uri()
                        + ": " + e.getMessage(), e);
            }
        }

        private static void writeFormField(ByteArrayOutputStream out, String boundary, String name, String value)
                throws IOException {
            writeAscii(out, "--" + boundary + "\r\n");
            writeAscii(out, "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n");
            out.write(value.getBytes(StandardCharsets.UTF_8));
            writeAscii(out, "\r\n");
        }

        private static void writeAscii(ByteArrayOutputStream out, String s) throws IOException {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Minimal response wrapper: status code and body string. */
    record GroundingResponse(int statusCode, String body) {}

    /** Status code and raw body bytes of a binary download. */
    record BinaryResponse(int statusCode, byte[] body) {
        boolean successful() {
            return statusCode >= 200 && statusCode < 300;
        }

        String bodyText() {
            return body == null || body.length == 0 ? "" : new String(body, StandardCharsets.UTF_8);
        }
    }
}
