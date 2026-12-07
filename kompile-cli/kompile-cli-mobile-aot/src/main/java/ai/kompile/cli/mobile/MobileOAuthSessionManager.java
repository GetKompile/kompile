/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.mobile;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.WebAuthBridge;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.auth.oauth.OAuthProviderRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manages asynchronous OAuth login sessions inside the embedded mobile harness so Android/iOS UIs
 * can drive browser Custom Tabs, device-code screens, or manual code/token paste via polling
 * without blocking JNI threads.
 */
public final class MobileOAuthSessionManager {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private final Map<String, OAuthSession> sessions = new ConcurrentHashMap<>();

    public ObjectNode start(JsonNode request, CredentialStore store, OAuthProviderRegistry registry) {
        String sessionId = "oauth-" + UUID.randomUUID().toString().substring(0, 12);
        OAuthSession session = new OAuthSession(sessionId, request, store, registry);
        sessions.put(sessionId, session);
        session.start();

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("sessionId", sessionId);
        out.put("status", "running");
        return out;
    }

    public ObjectNode poll(String sessionId, long timeoutMs) {
        OAuthSession session = sessions.get(sessionId);
        if (session == null) {
            return error("Unknown OAuth session: " + sessionId);
        }
        return session.poll(Math.max(0L, Math.min(timeoutMs, 15_000L)));
    }

    public ObjectNode submitReply(String sessionId, String promptId, String value) {
        OAuthSession session = sessions.get(sessionId);
        if (session == null) {
            return error("Unknown OAuth session: " + sessionId);
        }
        session.submitReply(promptId, value == null ? "" : value);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("sessionId", sessionId);
        return out;
    }

    public ObjectNode cancel(String sessionId) {
        OAuthSession session = sessions.remove(sessionId);
        if (session == null) {
            return error("Unknown OAuth session: " + sessionId);
        }
        session.cancel();
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("sessionId", sessionId);
        out.put("status", "cancelled");
        return out;
    }

    public void closeAll() {
        for (OAuthSession session : sessions.values()) {
            session.cancel();
        }
        sessions.clear();
    }

    private static ObjectNode error(String message) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", false);
        out.put("error", message);
        return out;
    }

    private final class OAuthSession {
        private final String sessionId;
        private final JsonNode request;
        private final CredentialStore store;
        private final OAuthProviderRegistry registry;
        private final BlockingQueue<ObjectNode> events = new LinkedBlockingQueue<>();
        private final BlockingQueue<Reply> replies = new LinkedBlockingQueue<>();
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicInteger nextPromptId = new AtomicInteger(1);
        private volatile String status = "running";
        private volatile ObjectNode finalResult;
        private volatile Thread worker;

        private record Reply(String promptId, String value, boolean cancel) { }

        OAuthSession(String sessionId, JsonNode request, CredentialStore store, OAuthProviderRegistry registry) {
            this.sessionId = sessionId;
            this.request = request;
            this.store = store;
            this.registry = registry;
        }

        void start() {
            Thread t = new Thread(this::run, "mobile-oauth-" + sessionId);
            t.setDaemon(true);
            this.worker = t;
            t.start();
        }

        private void run() {
            OAuthProviderFlow.Interaction interaction = new OAuthProviderFlow.Interaction() {
                @Override
                public void info(String message) {
                    if (message == null || message.isBlank()) return;
                    ObjectNode ev = MAPPER.createObjectNode();
                    ev.put("type", "info");
                    ev.put("message", message);
                    events.offer(ev);
                }

                @Override
                public void authorizationUrl(URI url, String instructions) {
                    ObjectNode ev = MAPPER.createObjectNode();
                    ev.put("type", "url");
                    if (url != null) ev.put("url", url.toString());
                    if (instructions != null && !instructions.isBlank()) ev.put("instructions", instructions);
                    events.offer(ev);
                }

                @Override
                public void deviceCode(String userCode, URI verificationUri, Integer intervalSeconds, Integer expiresInSeconds) {
                    ObjectNode ev = MAPPER.createObjectNode();
                    ev.put("type", "device_code");
                    if (userCode != null) ev.put("userCode", userCode);
                    if (verificationUri != null) ev.put("verificationUri", verificationUri.toString());
                    if (intervalSeconds != null) ev.put("intervalSeconds", intervalSeconds);
                    if (expiresInSeconds != null) ev.put("expiresInSeconds", expiresInSeconds);
                    events.offer(ev);
                }

                @Override
                public String prompt(String message) throws IOException {
                    return awaitReply(message, false);
                }

                @Override
                public String secret(String message) throws IOException {
                    return awaitReply(message, true);
                }
            };

            try {
                ObjectNode res = WebAuthBridge.runEmbeddedOAuthLogin(request, store, registry, interaction);
                boolean ok = res.path("ok").asBoolean(false);
                status = ok ? "completed" : "failed";
                finalResult = res;
                ObjectNode done = MAPPER.createObjectNode();
                done.put("type", "done");
                done.put("ok", ok);
                done.set("result", res);
                events.offer(done);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                finishFailure("cancelled", "Sign-in cancelled.");
            } catch (Exception e) {
                String msg = e.getMessage() == null || e.getMessage().isBlank()
                        ? e.getClass().getSimpleName() : e.getMessage();
                finishFailure(cancelled.get() ? "cancelled" : "failed", msg);
            }
        }

        private String awaitReply(String message, boolean secret) throws IOException {
            String promptId = Integer.toString(nextPromptId.getAndIncrement());
            ObjectNode ev = MAPPER.createObjectNode();
            ev.put("type", "prompt");
            ev.put("promptId", promptId);
            ev.put("message", message == null ? "" : message);
            ev.put("secret", secret);
            events.offer(ev);

            while (!cancelled.get()) {
                try {
                    Reply r = replies.poll(250, TimeUnit.MILLISECONDS);
                    if (r == null) continue;
                    if (r.cancel()) {
                        throw new IOException("Sign-in cancelled.");
                    }
                    if (r.promptId() == null || r.promptId().isBlank() || promptId.equals(r.promptId())) {
                        return r.value();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Sign-in cancelled.");
                }
            }
            throw new IOException("Sign-in cancelled.");
        }

        private void finishFailure(String finalStatus, String message) {
            status = finalStatus;
            ObjectNode res = error(message);
            finalResult = res;
            ObjectNode done = MAPPER.createObjectNode();
            done.put("type", "done");
            done.put("ok", false);
            done.put("error", message);
            events.offer(done);
        }

        ObjectNode poll(long timeoutMs) {
            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", true);
            out.put("sessionId", sessionId);
            ArrayNode arr = out.putArray("events");
            try {
                ObjectNode first = timeoutMs > 0 && "running".equals(status)
                        ? events.poll(timeoutMs, TimeUnit.MILLISECONDS)
                        : events.poll();
                if (first != null) {
                    arr.add(first);
                    ObjectNode next;
                    while ((next = events.poll()) != null) {
                        arr.add(next);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            out.put("status", status);
            if (finalResult != null) {
                out.set("result", finalResult);
            }
            if (!"running".equals(status) && events.isEmpty()) {
                sessions.remove(sessionId);
            }
            return out;
        }

        void submitReply(String promptId, String value) {
            replies.offer(new Reply(promptId, value, false));
        }

        void cancel() {
            cancelled.set(true);
            replies.offer(new Reply(null, "", true));
            Thread t = worker;
            if (t != null) {
                t.interrupt();
            }
        }
    }
}
