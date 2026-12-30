/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.kclaw.gateway.channel;

import ai.kompile.cli.common.http.KompileHttpClient;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.gateway.core.gateway.channel.ChannelMessageChunker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

@Slf4j
public class DefaultWhatsAppApiClient implements WhatsAppApiClient {

    private static final String DEFAULT_API_BASE = "https://graph.facebook.com/v22.0";

    private final String apiBase;
    private String accessToken;
    private String phoneNumberId;
    private String verifyToken;
    private String appSecret;
    private HttpClient httpClient;
    private ObjectMapper objectMapper;
    private final List<WhatsAppMessageHandler> handlers = new CopyOnWriteArrayList<>();
    private volatile boolean running = false;
    private volatile String lastValidationError;

    public DefaultWhatsAppApiClient() {
        this(KompileHttpClient.sharedHttpClient(Duration.ofSeconds(10)),
                JsonUtils.standardMapper(),
                DEFAULT_API_BASE);
    }

    public DefaultWhatsAppApiClient(HttpClient httpClient, ObjectMapper objectMapper) {
        this(httpClient, objectMapper, DEFAULT_API_BASE);
    }

    public DefaultWhatsAppApiClient(HttpClient httpClient, ObjectMapper objectMapper, String apiBase) {
        this.httpClient = httpClient;
        this.objectMapper = objectMapper;
        String base = apiBase == null || apiBase.isBlank() ? DEFAULT_API_BASE : apiBase;
        this.apiBase = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    public String getLastValidationError() {
        return lastValidationError;
    }

    /** Validate access to the configured business phone before accepting the connection. */
    public boolean validateCredentials(String accessToken, String phoneNumberId) {
        this.lastValidationError = null;
        if (accessToken == null || accessToken.isBlank()
                || phoneNumberId == null || phoneNumberId.isBlank()) {
            this.lastValidationError = "WhatsApp accessToken and phoneNumberId are required";
            return false;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(apiBase + "/" + phoneNumberId.trim() + "?fields=id"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + accessToken.trim())
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(
                    request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return true;
            }
            String detail = extractMetaError(response.body());
            this.lastValidationError = "WhatsApp Graph API rejected credentials (HTTP "
                    + response.statusCode() + ")" + (detail.isEmpty() ? snippet(response.body()) : ": " + detail);
            log.warn("{}", this.lastValidationError);
            return false;
        } catch (Exception e) {
            this.lastValidationError = "WhatsApp credential validation failed: " + e.getMessage();
            log.warn("{}", this.lastValidationError);
            return false;
        }
    }

    private String extractMetaError(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        try {
            JsonNode err = objectMapper.readTree(body).path("error");
            if (!err.isObject()) {
                return "";
            }
            String msg = err.path("message").asText("");
            int code = err.path("code").asInt(0);
            int subcode = err.path("error_subcode").asInt(0);
            if (msg.isBlank() && code == 0) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            if (!msg.isBlank()) {
                sb.append(msg);
            }
            if (code != 0) {
                if (!sb.isEmpty()) sb.append(" ");
                sb.append("(code ").append(code);
                if (subcode != 0) sb.append("/").append(subcode);
                sb.append(")");
            }
            return sb.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    @Override
    public void start(String accessToken, String phoneNumberId, String verifyToken, String appSecret) {
        this.accessToken = accessToken;
        this.phoneNumberId = phoneNumberId;
        this.verifyToken = verifyToken;
        this.appSecret = appSecret;
        this.running = true;
        log.info("WhatsApp API client started for phone number {}", phoneNumberId);
        notifyReady();
    }

    /**
     * Verifies the webhook challenge from Meta's webhook verification request.
     * Returns the challenge string if verification succeeds, null otherwise.
     */
    @Override
    public String verifyWebhook(String mode, String token, String challenge) {
        if ("subscribe".equals(mode) && constantTimeEquals(verifyToken, token)) {
            log.info("WhatsApp webhook verified");
            return challenge;
        }
        log.warn("WhatsApp webhook verification failed: mode={}, tokenMatch={}", mode, verifyToken != null && verifyToken.equals(token));
        return null;
    }

    @Override
    public boolean verifyWebhookSignature(byte[] payload, String signature) {
        if (payload == null || signature == null || appSecret == null || appSecret.isBlank()
                || !signature.startsWith("sha256=")) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(appSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String expected = "sha256=" + HexFormat.of().formatHex(mac.doFinal(payload));
            return MessageDigest.isEqual(
                    expected.getBytes(StandardCharsets.US_ASCII),
                    signature.getBytes(StandardCharsets.US_ASCII));
        } catch (Exception e) {
            log.warn("Could not validate WhatsApp webhook signature", e);
            return false;
        }
    }

    /**
     * Processes an incoming webhook payload from Meta's WhatsApp Business API.
     */
    @SuppressWarnings("unchecked")
    public void processWebhookPayload(Map<String, Object> body) {
        if (!running) return;

        try {
            List<Map<String, Object>> entries = (List<Map<String, Object>>) body.get("entry");
            if (entries == null) return;

            for (Map<String, Object> entry : entries) {
                List<Map<String, Object>> changes = (List<Map<String, Object>>) entry.get("changes");
                if (changes == null) continue;

                for (Map<String, Object> change : changes) {
                    Map<String, Object> value = (Map<String, Object>) change.get("value");
                    if (value == null) continue;

                    // Handle incoming messages
                    List<Map<String, Object>> messages = (List<Map<String, Object>>) value.get("messages");
                    if (messages != null) {
                        List<Map<String, Object>> contactList = (List<Map<String, Object>>) value.get("contacts");

                        for (Map<String, Object> msg : messages) {
                            String from = (String) msg.get("from");
                            String fromName = resolveContactName(contactList, from);
                            String textContent = extractMessageText(msg);

                            WhatsAppMessage waMsg = new WhatsAppMessage(
                                    (String) msg.get("id"),
                                    from,
                                    fromName,
                                    textContent,
                                    msg.get("timestamp") != null ?
                                            Long.parseLong(msg.get("timestamp").toString()) * 1000 :
                                            System.currentTimeMillis(),
                                    (String) msg.get("id"),
                                    (String) msg.get("type"),
                                    (Map<String, Object>) msg.get("image"),
                                    (Map<String, Object>) msg.get("location")
                            );

                            notifyMessage(waMsg);
                        }
                    }

                    // Handle status updates
                    List<Map<String, Object>> statuses = (List<Map<String, Object>>) value.get("statuses");
                    if (statuses != null) {
                        for (Map<String, Object> status : statuses) {
                            notifyStatusUpdate(
                                    (String) status.get("id"),
                                    (String) status.get("status"),
                                    (String) status.get("recipient_id")
                            );
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.error("Failed to process WhatsApp webhook payload", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static String resolveContactName(List<Map<String, Object>> contactList, String from) {
        if (contactList == null || contactList.isEmpty()) {
            return "";
        }
        Map<String, Object> matched = null;
        if (from != null) {
            for (Map<String, Object> candidate : contactList) {
                if (from.equals(candidate.get("wa_id"))) {
                    matched = candidate;
                    break;
                }
            }
        }
        if (matched == null && contactList.size() == 1) {
            matched = contactList.get(0);
        }
        if (matched == null) {
            return "";
        }
        Object profile = matched.get("profile");
        if (profile instanceof Map<?, ?> profileMap) {
            Object name = profileMap.get("name");
            if (name != null) {
                return name.toString();
            }
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    private static String extractMessageText(Map<String, Object> msg) {
        Map<String, Object> textObj = (Map<String, Object>) msg.get("text");
        if (textObj != null && textObj.get("body") instanceof String body && !body.isEmpty()) {
            return body;
        }
        Map<String, Object> button = (Map<String, Object>) msg.get("button");
        if (button != null && button.get("text") instanceof String text && !text.isEmpty()) {
            return text;
        }
        Map<String, Object> interactive = (Map<String, Object>) msg.get("interactive");
        if (interactive != null) {
            Map<String, Object> buttonReply = (Map<String, Object>) interactive.get("button_reply");
            if (buttonReply != null && buttonReply.get("title") instanceof String title && !title.isEmpty()) {
                return title;
            }
            Map<String, Object> listReply = (Map<String, Object>) interactive.get("list_reply");
            if (listReply != null && listReply.get("title") instanceof String title && !title.isEmpty()) {
                return title;
            }
        }
        for (String mediaKey : List.of("image", "document", "video")) {
            Object media = msg.get(mediaKey);
            if (media instanceof Map<?, ?> mediaMap
                    && mediaMap.get("caption") instanceof String caption && !caption.isEmpty()) {
                return caption;
            }
        }
        return "";
    }

    public String getVerifyToken() {
        return verifyToken;
    }

    private static boolean constantTimeEquals(String expected, String supplied) {
        if (expected == null || supplied == null) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void stop() {
        this.running = false;
        log.info("WhatsApp API client stopped");
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void sendTextMessage(String to, String text) {
        if (!running || accessToken == null) {
            throw new IllegalStateException("WhatsApp client is not running or configured");
        }
        String recipient = normalizeRecipient(to);

        try {
            String url = apiBase + "/" + phoneNumberId + "/messages";
            for (String chunk : ChannelMessageChunker.split(text, 4096)) {
                String body = objectMapper.writeValueAsString(Map.of(
                        "messaging_product", "whatsapp",
                        "recipient_type", "individual",
                        "to", recipient,
                        "type", "text",
                        "text", Map.of("body", chunk)
                ));

                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(30))
                        .header("Authorization", "Bearer " + accessToken)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();

                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new IllegalStateException("WhatsApp rejected the message (HTTP "
                            + response.statusCode() + ")" + snippet(response.body()));
                }
            }
        } catch (Exception e) {
            log.error("Failed to send WhatsApp message to {}", recipient, e);
            throw e instanceof RuntimeException runtime
                    ? runtime
                    : new IllegalStateException("Failed to send WhatsApp message", e);
        }
    }

    @Override
    public void sendReply(String to, String text, String messageId) {
        if (!running || accessToken == null) {
            throw new IllegalStateException("WhatsApp client is not running or configured");
        }
        String recipient = normalizeRecipient(to);

        try {
            String url = apiBase + "/" + phoneNumberId + "/messages";
            for (String chunk : ChannelMessageChunker.split(text, 4096)) {
                String body = objectMapper.writeValueAsString(Map.of(
                        "messaging_product", "whatsapp",
                        "recipient_type", "individual",
                        "to", recipient,
                        "type", "text",
                        "text", Map.of("body", chunk),
                        "context", Map.of("message_id", messageId)
                ));
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(30))
                        .header("Authorization", "Bearer " + accessToken)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();
                HttpResponse<String> response = httpClient.send(
                        request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new IllegalStateException("WhatsApp rejected the reply (HTTP "
                            + response.statusCode() + ")" + snippet(response.body()));
                }
            }
        } catch (Exception e) {
            log.error("Failed to send WhatsApp reply", e);
            throw e instanceof RuntimeException runtime
                    ? runtime
                    : new IllegalStateException("Failed to send WhatsApp reply", e);
        }
    }

    private static String normalizeRecipient(String to) {
        String digits = to == null ? "" : to.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) {
            throw new IllegalArgumentException("WhatsApp recipient phone number is required");
        }
        return digits;
    }

    @Override
    public void markAsRead(String messageId) {
        if (!running || accessToken == null) return;

        try {
            String body = objectMapper.writeValueAsString(Map.of(
                    "messaging_product", "whatsapp",
                    "status", "read",
                    "message_id", messageId
            ));

            String url = apiBase + "/" + phoneNumberId + "/messages";

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(java.time.Duration.ofSeconds(30))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            httpClient.send(request, HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) {
            log.debug("Failed to mark message as read", e);
        }
    }

    private static String snippet(String body) {
        if (body == null || body.isBlank()) return "";
        String cleaned = body.replaceAll("\\s+", " ").trim();
        return ": " + (cleaned.length() <= 200 ? cleaned : cleaned.substring(0, 200));
    }

    @Override
    public void addMessageHandler(WhatsAppMessageHandler handler) {
        handlers.add(handler);
    }

    @Override
    public void removeMessageHandler(WhatsAppMessageHandler handler) {
        handlers.remove(handler);
    }

    public void notifyMessage(WhatsAppMessage message) {
        for (WhatsAppMessageHandler handler : handlers) {
            try {
                handler.onMessage(message);
            } catch (Exception e) {
                log.error("Error in WhatsApp message handler", e);
            }
        }
    }

    public void notifyStatusUpdate(String messageId, String status, String recipientId) {
        for (WhatsAppMessageHandler handler : handlers) {
            try {
                handler.onStatusUpdate(messageId, status, recipientId);
            } catch (Exception e) {
                log.error("Error in WhatsApp status handler", e);
            }
        }
    }

    private void notifyReady() {
        for (WhatsAppMessageHandler handler : handlers) {
            try {
                handler.onReady();
            } catch (Exception e) {
                log.error("Error in WhatsApp ready handler", e);
            }
        }
    }
}
