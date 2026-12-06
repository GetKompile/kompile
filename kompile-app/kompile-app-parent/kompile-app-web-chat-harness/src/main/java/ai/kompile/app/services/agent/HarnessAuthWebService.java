/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.app.services.agent;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Spring adapter connecting the web chat harness auth UI to the authoritative
 * {@code kompile auth --web-status|--web-action|--web-login} CLI bridge.
 *
 * <p>No credentials, tokens, or OAuth client logic live here: every read, API-key save,
 * credential switch, logout, and interactive sign-in flow executes in the local Kompile CLI.</p>
 */
@Service
public class HarnessAuthWebService implements AutoCloseable {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
    private static final int MAX_ACTIVE_FLOWS = 8;
    private static final long FLOW_TTL_MS = Duration.ofMinutes(10).toMillis();
    private static final int MAX_STDOUT_CHARS = 4 * 1024 * 1024;
    private static final int MAX_STDERR_CHARS = 16 * 1024;

    @FunctionalInterface
    interface Launcher {
        List<String> resolve() throws IOException;
    }

    @FunctionalInterface
    interface Starter {
        Process start(List<String> command) throws IOException;
    }

    private final Launcher launcher;
    private final Starter starter;
    private final Map<String, LoginFlow> flows = new ConcurrentHashMap<>();
    private final ScheduledExecutorService reaper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "kompile-web-auth-reaper");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public HarnessAuthWebService() {
        this(KompileCliHarnessClient::resolveLauncher, command -> new ProcessBuilder(command).start());
    }

    HarnessAuthWebService(Launcher launcher, Starter starter) {
        this.launcher = launcher;
        this.starter = starter;
        reaper.scheduleWithFixedDelay(this::reapExpiredFlows, 1, 1, TimeUnit.MINUTES);
    }

    public ObjectNode status() throws IOException {
        return runSingleJson(List.of("auth", "--web-status"), null, 45);
    }

    public ObjectNode saveApiKey(String provider, String credentialName, String apiKey, boolean activate) throws IOException {
        validateProvider(provider);
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("API key is required");
        }
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "api-key");
        req.put("provider", provider.trim());
        if (credentialName != null && !credentialName.isBlank()) {
            validateToken(credentialName, "credentialName");
            req.put("credentialName", credentialName.trim());
        }
        req.put("apiKey", apiKey);
        req.put("activate", activate);
        return runSingleJson(List.of("auth", "--web-action"), req, 20);
    }

    public ObjectNode switchCredential(String provider, String credentialName) throws IOException {
        validateProvider(provider);
        validateToken(credentialName, "credentialName");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "switch");
        req.put("provider", provider.trim());
        req.put("credentialName", credentialName.trim());
        return runSingleJson(List.of("auth", "--web-action"), req, 20);
    }

    public ObjectNode logout(String provider, String credentialName) throws IOException {
        validateProvider(provider);
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "logout");
        req.put("provider", provider.trim());
        if (credentialName != null && !credentialName.isBlank()) {
            validateToken(credentialName, "credentialName");
            req.put("credentialName", credentialName.trim());
        }
        return runSingleJson(List.of("auth", "--web-action"), req, 20);
    }

    public ObjectNode saveClientRegistration(
            String provider,
            String clientId,
            String clientSecret,
            String tenantId) throws IOException {
        validateProvider(provider);
        boolean hasId = clientId != null && !clientId.isBlank();
        boolean hasSecret = clientSecret != null && !clientSecret.isBlank();
        if (!hasId && !hasSecret) {
            throw new IllegalArgumentException("At least one of clientId or clientSecret is required");
        }
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "client-set");
        req.put("provider", provider.trim());
        if (hasId) req.put("clientId", clientId.trim());
        if (hasSecret) req.put("clientSecret", clientSecret.trim());
        if (tenantId != null && !tenantId.isBlank()) req.put("tenantId", tenantId.trim());
        return runSingleJson(List.of("auth", "--web-action"), req, 20);
    }

    public ObjectNode removeClientRegistration(String provider) throws IOException {
        validateProvider(provider);
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "client-remove");
        req.put("provider", provider.trim());
        return runSingleJson(List.of("auth", "--web-action"), req, 20);
    }

    public ObjectNode saveErpConnection(
            String sourceType,
            String name,
            String serviceRoot,
            String tenant,
            String username,
            String secret,
            Long expiresAt) throws IOException {
        validateToken(sourceType, "sourceType");
        validateToken(name, "name");
        if (serviceRoot == null || serviceRoot.isBlank()) {
            throw new IllegalArgumentException("ERP serviceRoot is required");
        }
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("ERP secret is required");
        }
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "erp-save");
        req.put("sourceType", sourceType.trim());
        req.put("name", name.trim());
        req.put("serviceRoot", serviceRoot.trim());
        if (tenant != null && !tenant.isBlank()) req.put("tenant", tenant.trim());
        if (username != null && !username.isBlank()) req.put("username", username.trim());
        req.put("secret", secret);
        if (expiresAt != null && expiresAt > 0) req.put("expiresAt", expiresAt);
        return runSingleJson(List.of("auth", "--web-action"), req, 20);
    }

    public ObjectNode removeErpConnection(String sourceType, String name) throws IOException {
        validateToken(sourceType, "sourceType");
        validateToken(name, "name");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "erp-remove");
        req.put("sourceType", sourceType.trim());
        req.put("name", name.trim());
        return runSingleJson(List.of("auth", "--web-action"), req, 20);
    }

    public ObjectNode saveObsidianVault(
            String name,
            String vaultPath,
            String restApiUrl,
            String restApiToken,
            Boolean enabled,
            Boolean autoWatch,
            Integer syncIntervalMinutes) throws IOException {
        validateToken(name, "name");
        boolean hasPath = vaultPath != null && !vaultPath.isBlank();
        boolean hasUrl = restApiUrl != null && !restApiUrl.isBlank();
        if (!hasPath && !hasUrl) {
            throw new IllegalArgumentException("Obsidian vault requires vaultPath or restApiUrl");
        }
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "obsidian-save");
        req.put("name", name.trim());
        if (hasPath) req.put("vaultPath", vaultPath.trim());
        if (hasUrl) req.put("restApiUrl", restApiUrl.trim());
        if (restApiToken != null && !restApiToken.isBlank()) req.put("restApiToken", restApiToken.trim());
        if (enabled != null) req.put("enabled", enabled);
        if (autoWatch != null) req.put("autoWatch", autoWatch);
        if (syncIntervalMinutes != null) req.put("syncIntervalMinutes", syncIntervalMinutes);
        return runSingleJson(List.of("auth", "--web-action"), req, 20);
    }

    public ObjectNode removeObsidianVault(String name) throws IOException {
        validateToken(name, "name");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "obsidian-remove");
        req.put("name", name.trim());
        return runSingleJson(List.of("auth", "--web-action"), req, 20);
    }

    public ObjectNode startLogin(
            String provider,
            String method,
            String credentialName,
            Boolean manual,
            String enterpriseDomain,
            String gateway) throws IOException {
        validateProvider(provider);
        reapExpiredFlows();
        long running = flows.values().stream().filter(f -> !f.isDone()).count();
        if (running >= MAX_ACTIVE_FLOWS) {
            throw new IllegalStateException("Too many active sign-in flows; cancel an existing flow first");
        }

        ObjectNode startPayload = MAPPER.createObjectNode();
        startPayload.put("provider", provider.trim());
        if (method != null && !method.isBlank()) startPayload.put("method", method.trim());
        if (credentialName != null && !credentialName.isBlank()) {
            validateToken(credentialName, "credentialName");
            startPayload.put("credentialName", credentialName.trim());
        }
        startPayload.put("manual", manual == null || manual);
        if (enterpriseDomain != null && !enterpriseDomain.isBlank()) {
            startPayload.put("enterpriseDomain", enterpriseDomain.trim());
        }
        if (gateway != null && !gateway.isBlank()) {
            startPayload.put("gateway", gateway.trim());
        }

        List<String> cmd = new ArrayList<>(launcher.resolve());
        cmd.add("auth");
        cmd.add("--web-login");
        Process process = starter.start(List.copyOf(cmd));
        LoginFlow flow = new LoginFlow(UUID.randomUUID().toString(), provider.trim(), process);
        flows.put(flow.flowId, flow);
        flow.startReaders();
        flow.sendFrame(startPayload);
        flow.awaitActionable(4_000L);
        return flow.snapshot();
    }

    public ObjectNode pollLogin(String flowId) {
        return requireFlow(flowId).snapshot();
    }

    public ObjectNode replyLogin(String flowId, String promptId, String value) throws IOException {
        LoginFlow flow = requireFlow(flowId);
        if (flow.isDone()) {
            return flow.snapshot();
        }
        ObjectNode reply = MAPPER.createObjectNode();
        reply.put("type", "reply");
        if (promptId != null && !promptId.isBlank()) reply.put("promptId", promptId.trim());
        reply.put("value", value == null ? "" : value);
        flow.clearPromptAndSend(reply);
        flow.awaitProgress(6_000L);
        return flow.snapshot();
    }

    public ObjectNode cancelLogin(String flowId) {
        LoginFlow flow = requireFlow(flowId);
        flow.cancel();
        return flow.snapshot();
    }

    private LoginFlow requireFlow(String flowId) {
        LoginFlow flow = flowId == null ? null : flows.get(flowId);
        if (flow == null) {
            throw new NoSuchElementException("Unknown sign-in flow: " + flowId);
        }
        return flow;
    }

    private ObjectNode runSingleJson(List<String> args, ObjectNode stdinPayload, int timeoutSeconds) throws IOException {
        List<String> cmd = new ArrayList<>(launcher.resolve());
        cmd.addAll(args);
        Process process = starter.start(List.copyOf(cmd));
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        Thread outThread = drain(process.getInputStream(), stdout, MAX_STDOUT_CHARS, "kompile-web-auth-out");
        Thread errThread = drain(process.getErrorStream(), stderr, MAX_STDERR_CHARS, "kompile-web-auth-err");
        try {
            if (stdinPayload != null) {
                try (OutputStream os = process.getOutputStream()) {
                    os.write(MAPPER.writeValueAsBytes(stdinPayload));
                    os.write('\n');
                    os.flush();
                }
            } else {
                try { process.getOutputStream().close(); } catch (IOException ignored) { }
            }
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                terminate(process);
                throw new IOException("Kompile CLI auth command timed out after " + timeoutSeconds + "s");
            }
            outThread.join(2000L);
            errThread.join(2000L);
            ObjectNode parsed = extractJsonObject(stdout.toString());
            if (parsed != null) {
                return parsed;
            }
            String errText = stderr.toString().trim();
            if (errText.isEmpty()) errText = stdout.toString().trim();
            throw new IOException("Kompile CLI auth returned invalid response (exit " + process.exitValue() + ")"
                    + (errText.isEmpty() ? "" : ": " + errText));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            terminate(process);
            throw new IOException("Interrupted waiting for Kompile CLI auth", interrupted);
        }
    }

    private void reapExpiredFlows() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, LoginFlow> entry : flows.entrySet()) {
            LoginFlow flow = entry.getValue();
            if (now - flow.lastTouchedMs > FLOW_TTL_MS) {
                flows.remove(entry.getKey(), flow);
                flow.cancel();
            }
        }
    }

    @Override
    @PreDestroy
    public void close() {
        reaper.shutdownNow();
        for (LoginFlow flow : List.copyOf(flows.values())) {
            flow.cancel();
        }
        flows.clear();
    }

    private static ObjectNode extractJsonObject(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        try {
            JsonNode direct = MAPPER.readTree(trimmed);
            if (direct instanceof ObjectNode obj) {
                return obj;
            }
        } catch (IOException ignored) {
            // Fall through to line-by-line extraction if incidental output preceded the JSON.
        }
        // Scan bottom-up for the final JSON object line emitted by WebAuthBridge so earlier
        // diagnostic lines containing braces cannot break parsing into a 503.
        String[] lines = trimmed.split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (!line.startsWith("{") || !line.endsWith("}")) {
                continue;
            }
            try {
                JsonNode parsed = MAPPER.readTree(line);
                if (parsed instanceof ObjectNode obj) {
                    return obj;
                }
            } catch (IOException ignored) {
                // Keep scanning earlier lines.
            }
        }
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        try {
            JsonNode node = MAPPER.readTree(trimmed.substring(start, end + 1));
            return node instanceof ObjectNode obj ? obj : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    private static Thread drain(InputStream stream, StringBuilder dest, int maxChars, String name) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (dest.length() < maxChars) {
                        if (!dest.isEmpty()) dest.append('\n');
                        int remaining = maxChars - dest.length();
                        dest.append(line, 0, Math.min(line.length(), remaining));
                    }
                }
            } catch (IOException ignored) {
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void terminate(Process process) {
        if (process == null || !process.isAlive()) return;
        try {
            process.descendants().forEach(ProcessHandle::destroy);
        } catch (RuntimeException ignored) {
        }
        process.destroy();
        try {
            if (!process.waitFor(1, TimeUnit.SECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        } catch (RuntimeException ignored) {
            process.destroyForcibly();
        }
    }

    private static void validateProvider(String provider) {
        validateToken(provider, "provider");
    }

    private static void validateToken(String value, String field) {
        if (value == null || !SAFE_ID.matcher(value.trim()).matches()) {
            throw new IllegalArgumentException("Invalid " + field);
        }
    }

    private static final class LoginFlow {
        final String flowId;
        final String provider;
        final Process process;
        final BufferedWriter stdin;
        final List<String> messages = new ArrayList<>();
        final StringBuilder stderr = new StringBuilder();
        volatile long lastTouchedMs = System.currentTimeMillis();

        String authorizationUrl;
        String instructions;
        ObjectNode deviceCode;
        ObjectNode pendingPrompt;
        boolean done;
        boolean ok;
        Integer exitCode;
        String account;
        String finalMessage;
        int eventSeq;

        LoginFlow(String flowId, String provider, Process process) {
            this.flowId = flowId;
            this.provider = provider;
            this.process = process;
            this.stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        }

        void startReaders() {
            drain(process.getErrorStream(), stderr, MAX_STDERR_CHARS, "kompile-web-auth-login-err-" + flowId);
            Thread reader = new Thread(this::readStdout, "kompile-web-auth-login-out-" + flowId);
            reader.setDaemon(true);
            reader.start();
        }

        private void readStdout() {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isBlank()) continue;
                    handleLine(line);
                }
            } catch (IOException ignored) {
            } finally {
                int rc = -1;
                try {
                    if (process.waitFor(2, TimeUnit.SECONDS)) {
                        rc = process.exitValue();
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (RuntimeException ignored) {
                }
                synchronized (this) {
                    if (!done) {
                        done = true;
                        ok = rc == 0;
                        exitCode = rc;
                        if (finalMessage == null || finalMessage.isBlank()) {
                            String errText = stderr.toString().trim();
                            finalMessage = ok ? "Sign-in finished."
                                    : (errText.isEmpty() ? "Sign-in process ended (exit " + rc + ")." : errText);
                        }
                        pendingPrompt = null;
                        eventSeq++;
                        notifyAll();
                    }
                }
            }
        }

        private synchronized void handleLine(String line) {
            lastTouchedMs = System.currentTimeMillis();
            JsonNode frame;
            try {
                frame = MAPPER.readTree(line);
            } catch (IOException nonJson) {
                if (messages.size() < 50) messages.add(line.strip());
                eventSeq++;
                notifyAll();
                return;
            }
            if (!frame.isObject()) return;
            String type = frame.path("type").asText("");
            switch (type) {
                case "info" -> {
                    String msg = frame.path("message").asText("");
                    if (!msg.isBlank() && messages.size() < 50) messages.add(msg);
                }
                case "url" -> {
                    authorizationUrl = frame.path("url").asText(null);
                    instructions = frame.path("instructions").asText(null);
                }
                case "device_code" -> {
                    ObjectNode dc = MAPPER.createObjectNode();
                    dc.put("userCode", frame.path("userCode").asText(""));
                    dc.put("verificationUri", frame.path("verificationUri").asText(""));
                    if (frame.has("intervalSeconds")) dc.put("intervalSeconds", frame.path("intervalSeconds").asInt());
                    if (frame.has("expiresInSeconds")) dc.put("expiresInSeconds", frame.path("expiresInSeconds").asInt());
                    deviceCode = dc;
                }
                case "prompt" -> {
                    ObjectNode p = MAPPER.createObjectNode();
                    p.put("promptId", frame.path("promptId").asText(""));
                    p.put("message", frame.path("message").asText(""));
                    p.put("secret", frame.path("secret").asBoolean(false));
                    pendingPrompt = p;
                }
                case "done" -> {
                    done = true;
                    ok = frame.path("ok").asBoolean(false);
                    exitCode = frame.has("exitCode") ? frame.path("exitCode").asInt() : (ok ? 0 : 1);
                    account = frame.path("account").asText(null);
                    finalMessage = frame.path("message").asText(null);
                    pendingPrompt = null;
                }
                default -> {
                    // Ignore unknown frame types cleanly.
                }
            }
            eventSeq++;
            notifyAll();
        }

        synchronized void sendFrame(ObjectNode frame) throws IOException {
            lastTouchedMs = System.currentTimeMillis();
            stdin.write(MAPPER.writeValueAsString(frame));
            stdin.newLine();
            stdin.flush();
        }

        synchronized void clearPromptAndSend(ObjectNode reply) throws IOException {
            pendingPrompt = null;
            sendFrame(reply);
        }

        synchronized void awaitActionable(long maxWaitMs) {
            long deadline = System.currentTimeMillis() + maxWaitMs;
            while (!done && authorizationUrl == null && deviceCode == null && pendingPrompt == null) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) break;
                try {
                    wait(remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            // Many CLI flows (including agy) emit `url` immediately followed by `prompt`;
            // wait briefly so the first response carries both together.
            if (!done && authorizationUrl != null && pendingPrompt == null && deviceCode == null) {
                long settleDeadline = Math.min(deadline, System.currentTimeMillis() + 250L);
                while (!done && pendingPrompt == null && deviceCode == null) {
                    long remaining = settleDeadline - System.currentTimeMillis();
                    if (remaining <= 0) break;
                    try {
                        wait(remaining);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }

        synchronized void awaitProgress(long maxWaitMs) {
            int baseline = eventSeq;
            long deadline = System.currentTimeMillis() + maxWaitMs;
            while (!done && eventSeq == baseline && pendingPrompt == null) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) break;
                try {
                    wait(remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        void cancel() {
            synchronized (this) {
                if (!done) {
                    try {
                        sendFrame(MAPPER.createObjectNode().put("type", "cancel"));
                    } catch (IOException ignored) {
                    }
                    done = true;
                    ok = false;
                    exitCode = 130;
                    finalMessage = "Sign-in cancelled.";
                    pendingPrompt = null;
                    eventSeq++;
                    notifyAll();
                }
            }
            terminate(process);
        }

        synchronized boolean isDone() {
            return done;
        }

        synchronized ObjectNode snapshot() {
            lastTouchedMs = System.currentTimeMillis();
            ObjectNode out = MAPPER.createObjectNode();
            out.put("flowId", flowId);
            out.put("provider", provider);
            out.put("done", done);
            out.put("ok", ok);
            if (exitCode != null) out.put("exitCode", exitCode);
            if (authorizationUrl != null && !authorizationUrl.isBlank()) out.put("authorizationUrl", authorizationUrl);
            if (instructions != null && !instructions.isBlank()) out.put("instructions", instructions);
            if (deviceCode != null) out.set("deviceCode", deviceCode.deepCopy());
            if (pendingPrompt != null) out.set("prompt", pendingPrompt.deepCopy());
            if (account != null && !account.isBlank()) out.put("account", account);
            if (finalMessage != null && !finalMessage.isBlank()) out.put("message", finalMessage);
            ArrayNode msgs = out.putArray("messages");
            messages.forEach(msgs::add);
            return out;
        }
    }
}
