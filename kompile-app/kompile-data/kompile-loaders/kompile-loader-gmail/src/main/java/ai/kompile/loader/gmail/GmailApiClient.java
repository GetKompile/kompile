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
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.loader.gmail;

import com.fasterxml.jackson.databind.JsonNode;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Low-level HTTP client for the Gmail REST API v1.
 * Uses java.net.http.HttpClient directly — no Google SDK dependency.
 */
@Slf4j
public class GmailApiClient {

    /** Thrown when Gmail returns HTTP 401 and no token refresh can recover the session. */
    public static final class GmailAuthenticationException extends IOException {
        public GmailAuthenticationException(String message) {
            super(message);
        }
    }

    private static final String DEFAULT_GMAIL_API = "https://gmail.googleapis.com/gmail/v1/users/me";
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int MAX_RETRIES = 3;

    private final Supplier<String> tokenSupplier;
    private final Runnable tokenRefresher;
    private final String baseUrl;
    private final HttpClient httpClient;

    public GmailApiClient(String accessToken) {
        this(() -> accessToken, null, DEFAULT_GMAIL_API);
    }

    /**
     * Constructs a client backed by a dynamic token supplier and optional refresh callback so
     * long-running crawls can recover transparently from mid-crawl HTTP 401 token expiry.
     */
    public GmailApiClient(Supplier<String> tokenSupplier, Runnable tokenRefresher) {
        this(tokenSupplier, tokenRefresher, DEFAULT_GMAIL_API);
    }

    /**
     * Package-private overload allowing tests to point this client at an in-process fake HTTP
     * server instead of the real Gmail API, per the shared "in-process fake servers only, never
     * real ... endpoints" test rule.
     */
    GmailApiClient(String accessToken, String baseUrl) {
        this(() -> accessToken, null, baseUrl);
    }

    GmailApiClient(Supplier<String> tokenSupplier, Runnable tokenRefresher, String baseUrl) {
        this.tokenSupplier = tokenSupplier;
        this.tokenRefresher = tokenRefresher;
        this.baseUrl = baseUrl;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .build();
    }

    /**
     * Lists message IDs matching the given Gmail search query.
     * Paginates automatically up to maxResults.
     */
    public List<String> listMessageIds(String query, int maxResults) throws IOException, InterruptedException {
        List<String> ids = new ArrayList<>();
        String pageToken = null;
        int batchSize = Math.min(maxResults, 500);

        while (ids.size() < maxResults) {
            StringBuilder url = new StringBuilder(baseUrl)
                    .append("/messages?maxResults=").append(batchSize);
            if (query != null && !query.isBlank()) {
                url.append("&q=").append(URLEncoder.encode(query, StandardCharsets.UTF_8));
            }
            if (pageToken != null) {
                url.append("&pageToken=").append(pageToken);
            }

            JsonNode response = getJson(url.toString());
            JsonNode messages = response.get("messages");
            if (messages == null || !messages.isArray() || messages.isEmpty()) {
                break;
            }

            for (JsonNode msg : messages) {
                if (ids.size() >= maxResults) break;
                ids.add(msg.get("id").asText());
            }

            JsonNode nextToken = response.get("nextPageToken");
            if (nextToken == null || nextToken.isNull()) {
                break;
            }
            pageToken = nextToken.asText();
        }

        return ids;
    }

    /**
     * Fetches a full message by ID (format=full).
     */
    public JsonNode getMessage(String messageId) throws IOException, InterruptedException {
        return getJson(baseUrl + "/messages/" + messageId + "?format=full");
    }

    /**
     * Fetches message metadata only (format=metadata), with threading and date headers.
     */
    public JsonNode getMessageMetadata(String messageId) throws IOException, InterruptedException {
        return getJson(baseUrl + "/messages/" + messageId
                + "?format=metadata&metadataHeaders=From&metadataHeaders=To"
                + "&metadataHeaders=Subject&metadataHeaders=Date"
                + "&metadataHeaders=Message-ID&metadataHeaders=In-Reply-To"
                + "&metadataHeaders=References&metadataHeaders=Cc"
                + "&metadataHeaders=Bcc&metadataHeaders=List-Id"
                + "&metadataHeaders=Reply-To");
    }

    /**
     * Downloads an attachment by message ID and attachment ID.
     * Returns the raw bytes (base64url-decoded).
     */
    public byte[] getAttachment(String messageId, String attachmentId) throws IOException, InterruptedException {
        JsonNode response = getJson(baseUrl + "/messages/" + messageId
                + "/attachments/" + attachmentId);
        JsonNode dataNode = response.get("data");
        if (dataNode == null || dataNode.isNull() || dataNode.asText().isBlank()) {
            throw new IOException("Gmail attachment response missing data payload for message " + messageId);
        }
        return Base64.getUrlDecoder().decode(dataNode.asText());
    }

    /**
     * Lists all labels for the authenticated user.
     */
    public List<JsonNode> listLabels() throws IOException, InterruptedException {
        JsonNode response = getJson(baseUrl + "/labels");
        JsonNode labels = response.get("labels");
        List<JsonNode> result = new ArrayList<>();
        if (labels != null && labels.isArray()) {
            labels.forEach(result::add);
        }
        return result;
    }

    /**
     * Lists threads matching the query. Returns thread IDs with snippet.
     */
    public List<JsonNode> listThreads(String query, int maxResults) throws IOException, InterruptedException {
        List<JsonNode> threads = new ArrayList<>();
        String pageToken = null;
        int batchSize = Math.min(maxResults, 500);

        while (threads.size() < maxResults) {
            StringBuilder url = new StringBuilder(baseUrl)
                    .append("/threads?maxResults=").append(batchSize);
            if (query != null && !query.isBlank()) {
                url.append("&q=").append(URLEncoder.encode(query, StandardCharsets.UTF_8));
            }
            if (pageToken != null) {
                url.append("&pageToken=").append(pageToken);
            }

            JsonNode response = getJson(url.toString());
            JsonNode threadNodes = response.get("threads");
            if (threadNodes == null || !threadNodes.isArray() || threadNodes.isEmpty()) {
                break;
            }

            for (JsonNode t : threadNodes) {
                if (threads.size() >= maxResults) break;
                threads.add(t);
            }

            JsonNode nextToken = response.get("nextPageToken");
            if (nextToken == null || nextToken.isNull()) {
                break;
            }
            pageToken = nextToken.asText();
        }

        return threads;
    }

    /**
     * Fetches a full thread (all messages in the thread).
     */
    public JsonNode getThread(String threadId) throws IOException, InterruptedException {
        return getJson(baseUrl + "/threads/" + threadId + "?format=full");
    }

    /**
     * Gets the user's Gmail profile (email address, messages total, threads total, history ID).
     */
    public JsonNode getProfile() throws IOException, InterruptedException {
        return getJson(baseUrl + "/profile");
    }

    /**
     * Lists history records since the given historyId, paginating up to {@code maxResults}.
     * Used for incremental sync — returns aggregated added/deleted message history records.
     */
    public JsonNode listHistory(String startHistoryId, int maxResults) throws IOException, InterruptedException {
        int cap = Math.max(1, maxResults);
        int pageSize = Math.min(cap, 500);
        ArrayNode allHistory = MAPPER.createArrayNode();
        String pageToken = null;
        String latestHistoryId = startHistoryId;

        while (allHistory.size() < cap) {
            StringBuilder url = new StringBuilder(baseUrl)
                    .append("/history?startHistoryId=").append(URLEncoder.encode(startHistoryId, StandardCharsets.UTF_8))
                    .append("&maxResults=").append(pageSize);
            if (pageToken != null) {
                url.append("&pageToken=").append(URLEncoder.encode(pageToken, StandardCharsets.UTF_8));
            }
            JsonNode page = getJson(url.toString());
            if (page.has("historyId") && !page.get("historyId").isNull()) {
                latestHistoryId = page.get("historyId").asText();
            }
            JsonNode records = page.get("history");
            if (records != null && records.isArray()) {
                for (JsonNode record : records) {
                    if (allHistory.size() >= cap) break;
                    allHistory.add(record);
                }
            }
            JsonNode nextToken = page.get("nextPageToken");
            if (nextToken == null || nextToken.isNull() || nextToken.asText().isBlank()) {
                break;
            }
            pageToken = nextToken.asText();
        }

        ObjectNode combined = MAPPER.createObjectNode();
        combined.set("history", allHistory);
        if (latestHistoryId != null) {
            combined.put("historyId", latestHistoryId);
        }
        return combined;
    }

    private JsonNode getJson(String url) throws IOException, InterruptedException {
        boolean authRetried = false;
        for (int attempt = 0; attempt < MAX_RETRIES; attempt++) {
            String currentToken = tokenSupplier.get();
            if (currentToken == null || currentToken.isBlank()) {
                throw new GmailAuthenticationException("Gmail API access token is unavailable or expired.");
            }
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", "Bearer " + currentToken)
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(60))
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200) {
                return MAPPER.readTree(response.body());
            }

            if (response.statusCode() == 429) {
                long waitMs = parseRetryAfterMillis(
                        response.headers().firstValue("Retry-After").orElse(null), attempt);
                log.warn("Gmail API rate limited (429), waiting {}ms before retry (attempt {}/{})",
                        waitMs, attempt + 1, MAX_RETRIES);
                Thread.sleep(waitMs);
                continue;
            }

            if (response.statusCode() == 401) {
                if (tokenRefresher != null && !authRetried && attempt + 1 < MAX_RETRIES) {
                    authRetried = true;
                    log.info("Gmail API returned 401; refreshing OAuth token and retrying");
                    tokenRefresher.run();
                    continue;
                }
                throw new GmailAuthenticationException(
                        "Gmail API authentication failed (401). Access token may be expired.");
            }

            if (response.statusCode() == 403) {
                if (isQuotaRateLimitError(response.body()) && attempt + 1 < MAX_RETRIES) {
                    long waitMs = 1000L * (1L << attempt);
                    log.warn("Gmail API quota burst (403), waiting {}ms before retry (attempt {}/{})",
                            waitMs, attempt + 1, MAX_RETRIES);
                    Thread.sleep(waitMs);
                    continue;
                }
                throw new IOException("Gmail API access forbidden (403). Check OAuth scopes. Response: "
                        + response.body());
            }

            if (response.statusCode() == 404) {
                throw new IOException("Gmail API resource not found (404): " + url);
            }

            if (response.statusCode() >= 500) {
                log.warn("Gmail API server error {}, retrying (attempt {}/{})",
                        response.statusCode(), attempt + 1, MAX_RETRIES);
                Thread.sleep(1000L * (attempt + 1));
                continue;
            }

            throw new IOException("Gmail API request failed with status " + response.statusCode()
                    + ": " + response.body());
        }

        throw new IOException("Gmail API request failed after " + MAX_RETRIES + " retries: " + url);
    }

    private static boolean isQuotaRateLimitError(String body) {
        if (body == null || body.isBlank()) return false;
        String lower = body.toLowerCase(Locale.ROOT);
        return lower.contains("ratelimitexceeded") || lower.contains("userratelimitexceeded");
    }

    private static long parseRetryAfterMillis(String headerValue, int attempt) {
        if (headerValue != null && !headerValue.isBlank()) {
            String trimmed = headerValue.trim();
            try {
                return Math.min(30_000L, Math.max(0L, Long.parseLong(trimmed) * 1000L));
            } catch (NumberFormatException notSeconds) {
                try {
                    Instant retryAt = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                    long diff = Duration.between(Instant.now(), retryAt).toMillis();
                    return Math.min(30_000L, Math.max(500L, diff));
                } catch (Exception ignored) {
                    // Fall through to bounded exponential backoff
                }
            }
        }
        return Math.min(30_000L, 1000L * (1L << Math.min(attempt + 1, 5)));
    }
}
