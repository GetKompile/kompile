/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.channel.runtime;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lightweight pure-JDK HTTP webhook server for headless {@code kompile auth channel serve}.
 * Exposes {@code /api/kclaw/channels/webhook/whatsapp} (Meta WhatsApp Cloud API GET challenge
 * verification and HMAC-SHA256-verified POST ingress) plus {@code /health}, with zero Spring
 * or external web-server dependencies.
 */
@Slf4j
public final class HarnessWebhookServer implements AutoCloseable {

    public static final String WHATSAPP_WEBHOOK_PATH = "/api/kclaw/channels/webhook/whatsapp";
    private static final String WHATSAPP_SIGNATURE_HEADER = "X-Hub-Signature-256";
    private static final int MAX_WEBHOOK_BODY_BYTES = 1024 * 1024;

    private final HarnessChannelService service;
    private final HttpServer server;
    private final ExecutorService executor;

    public HarnessWebhookServer(HarnessChannelService service, String bindHost, int port) throws IOException {
        if (service == null) {
            throw new IllegalArgumentException("service is required");
        }
        String host = (bindHost == null || bindHost.isBlank()) ? "127.0.0.1" : bindHost.trim();
        this.service = service;
        this.server = HttpServer.create(new InetSocketAddress(host, port), 0);
        this.executor = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "harness-webhook-http");
            t.setDaemon(true);
            return t;
        });
        this.server.setExecutor(executor);
        this.server.createContext("/health", this::handleHealth);
        this.server.createContext(WHATSAPP_WEBHOOK_PATH, this::handleWhatsAppWebhook);
    }

    public void start() {
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public String baseUrl() {
        String host = server.getAddress().getHostString();
        return "http://" + host + ":" + port();
    }

    public String whatsAppWebhookUrl() {
        return baseUrl() + WHATSAPP_WEBHOOK_PATH;
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            writeResponse(exchange, 405, "text/plain; charset=utf-8", "method not allowed");
            return;
        }
        writeResponse(exchange, 200, "text/plain; charset=utf-8", "ok");
    }

    private void handleWhatsAppWebhook(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        if ("GET".equalsIgnoreCase(method)) {
            Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
            String challenge = service.verifyWhatsAppWebhook(
                    query.getOrDefault("hub.mode", ""),
                    query.getOrDefault("hub.verify_token", ""),
                    query.getOrDefault("hub.challenge", ""));
            if (challenge != null) {
                writeResponse(exchange, 200, "text/plain; charset=utf-8", challenge);
            } else {
                writeResponse(exchange, 403, "text/plain; charset=utf-8", "Verification failed");
            }
            return;
        }
        if ("POST".equalsIgnoreCase(method)) {
            byte[] rawBytes = exchange.getRequestBody().readNBytes(MAX_WEBHOOK_BODY_BYTES + 1);
            if (rawBytes.length > MAX_WEBHOOK_BODY_BYTES) {
                writeResponse(exchange, 413, "text/plain; charset=utf-8", "Payload too large");
                return;
            }
            String signature = exchange.getRequestHeaders().getFirst(WHATSAPP_SIGNATURE_HEADER);
            HarnessChannelService.WebhookDispatchOutcome outcome =
                    service.handleWhatsAppWebhook(rawBytes, signature);
            switch (outcome) {
                case NOT_FOUND -> writeResponse(exchange, 404, "text/plain; charset=utf-8",
                        "No matching WhatsApp channel adapter");
                case UNAUTHORIZED -> writeResponse(exchange, 403, "text/plain; charset=utf-8",
                        "Invalid signature");
                case ACCEPTED -> writeResponse(exchange, 200, "text/plain; charset=utf-8", "OK");
            }
            return;
        }
        writeResponse(exchange, 405, "text/plain; charset=utf-8", "Method not allowed");
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> params = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return params;
        }
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            if (eq < 0) {
                params.put(urlDecode(pair), "");
            } else {
                params.put(urlDecode(pair.substring(0, eq)), urlDecode(pair.substring(eq + 1)));
            }
        }
        return params;
    }

    private static String urlDecode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static void writeResponse(HttpExchange exchange, int status, String contentType, String body)
            throws IOException {
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        } finally {
            exchange.close();
        }
    }

    @Override
    public void close() {
        try {
            server.stop(1);
        } catch (Exception e) {
            log.debug("Ignoring webhook server stop error: {}", e.getMessage());
        }
        executor.shutdownNow();
    }
}
