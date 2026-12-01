/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Google Code Assist ({@code cloudcode-pa.googleapis.com/v1internal}), the API a personal
 * Google login (Google AI Pro/Ultra or the free tier) runs Gemini on. Kompile's own loop talks
 * to it with the stored {@code gemini} OAuth login; agy is not involved.
 *
 * <p>The chat keeps its history in the OpenAI chat shape every direct route shares, so
 * compaction and replay work unchanged; this class translates that history into a
 * Gemini {@code generateContent} request wrapped in Code Assist's envelope
 * ({@code {model, project, user_prompt_id, request}}), and reads the SSE answer back.
 * A Code Assist request needs the user's Code Assist project, which {@code loadCodeAssist}
 * names (and {@code onboardUser} creates on first use); it is resolved once per login.</p>
 */
final class CodeAssistClient {

    static final String ENDPOINT = "https://cloudcode-pa.googleapis.com";
    static final String VERSION = "v1internal";
    /**
     * The signature Gemini accepts on a function call whose own signature is unknown (a call
     * made on another route, or before signatures were kept), so a Gemini 3 history that
     * replays it is not rejected.
     */
    static final String SKIP_SIGNATURE = "skip_thought_signature_validator";

    private static final Duration SETUP_TIMEOUT = Duration.ofSeconds(30);
    private static final int ONBOARD_POLLS = 12;
    /** Project per login (credential name, else the token), so a new chat skips the lookup. */
    private static final Map<String, String> PROJECTS = new ConcurrentHashMap<>();

    private final ObjectMapper mapper;
    private final HttpClient http;

    CodeAssistClient(ObjectMapper mapper, HttpClient http) {
        this.mapper = mapper;
        this.http = http;
    }

    static String url(String method, boolean stream) {
        return ENDPOINT + "/" + VERSION + ":" + method + (stream ? "?alt=sse" : "");
    }

    // ---- setup: the user's Code Assist project -------------------------------------------

    /** The login's Code Assist project: cached, else loadCodeAssist, else onboarding it. */
    String project(String token, String loginKey) throws IOException, InterruptedException {
        String key = loginKey == null || loginKey.isBlank() ? Integer.toHexString(token.hashCode()) : loginKey;
        String cached = PROJECTS.get(key);
        if (cached != null) return cached;
        String configured = blankToNull(System.getenv("GOOGLE_CLOUD_PROJECT"));
        ObjectNode load = mapper.createObjectNode();
        if (configured != null) load.put("cloudaicompanionProject", configured);
        load.set("metadata", metadata(configured));
        JsonNode loaded = post(token, "loadCodeAssist", load);
        String project = projectId(loaded.path("cloudaicompanionProject"));
        if (loaded.hasNonNull("currentTier") || loaded.hasNonNull("paidTier")) {
            project = project != null ? project : configured;
            if (project == null) {
                throw new IOException("Google Code Assist names no project for this login (" + accountState(loaded)
                        + "); set GOOGLE_CLOUD_PROJECT to the Google Cloud project it should use");
            }
        } else {
            project = onboard(token, loaded, configured);
        }
        PROJECTS.put(key, project);
        return project;
    }

    /** Forget a login's project after the API rejected it, so the next turn resolves it again. */
    static void forgetProject(String loginKey) {
        if (loginKey != null) PROJECTS.remove(loginKey);
    }

    private String onboard(String token, JsonNode loaded, String configured) throws IOException, InterruptedException {
        String tier = defaultTier(loaded);
        ObjectNode body = mapper.createObjectNode();
        body.put("tierId", tier);
        // The free tier runs in Google's managed project; every other tier needs the user's own.
        if (!"free-tier".equals(tier) && configured != null) body.put("cloudaicompanionProject", configured);
        body.set("metadata", metadata(configured));
        for (int poll = 0; poll < ONBOARD_POLLS; poll++) {
            JsonNode operation = post(token, "onboardUser", body);
            if (operation.path("done").asBoolean(false)) {
                String id = projectId(operation.path("response").path("cloudaicompanionProject"));
                if (id != null) return id;
                if (configured != null) return configured;
                throw new IOException("Google Code Assist onboarding to " + tier + " finished without a project ("
                        + accountState(loaded) + "; onboarding answered " + fieldNames(operation.path("response"))
                        + "); set GOOGLE_CLOUD_PROJECT to the Google Cloud project it should use");
            }
            Thread.sleep(5_000L);
        }
        throw new IOException("Google Code Assist onboarding did not finish within a minute; retry the turn");
    }

    /** A project as Code Assist names it: a plain id, or an object carrying one. */
    static String projectId(JsonNode project) {
        if (project == null) return null;
        if (project.isTextual()) return blankToNull(project.asText());
        return blankToNull(project.path("id").asText(null));
    }

    /**
     * What loadCodeAssist said about the account, for a failure the user can act on: its tiers
     * and Google's reasons it is ineligible for others. Holds no credential.
     */
    static String accountState(JsonNode loaded) {
        List<String> facts = new ArrayList<>();
        String current = loaded.path("currentTier").path("id").asText("");
        String paid = loaded.path("paidTier").path("id").asText("");
        facts.add("current tier " + (current.isBlank() ? "none" : current));
        if (!paid.isBlank()) facts.add("paid tier " + paid);
        List<String> allowed = new ArrayList<>();
        for (JsonNode tier : loaded.path("allowedTiers")) {
            allowed.add(tier.path("id").asText("?") + (tier.path("isDefault").asBoolean(false) ? "*" : "")
                    + (tier.path("userDefinedCloudaicompanionProject").asBoolean(false) ? " (needs your project)" : ""));
        }
        facts.add("allowed tiers " + (allowed.isEmpty() ? "none" : String.join(", ", allowed)));
        for (JsonNode ineligible : loaded.path("ineligibleTiers")) {
            String reason = ineligible.path("reasonMessage").asText(ineligible.path("reasonCode").asText(""));
            if (!reason.isBlank()) facts.add(ineligible.path("tierId").asText("a tier") + " ineligible: " + reason);
        }
        return String.join("; ", facts);
    }

    private static String fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names.isEmpty() ? "no fields" : "fields " + String.join(", ", names);
    }

    static String defaultTier(JsonNode loaded) {
        for (JsonNode tier : loaded.path("allowedTiers")) {
            if (tier.path("isDefault").asBoolean(false)) return tier.path("id").asText("legacy-tier");
        }
        return "legacy-tier";
    }

    private ObjectNode metadata(String project) {
        ObjectNode metadata = mapper.createObjectNode();
        metadata.put("ideType", "IDE_UNSPECIFIED");
        metadata.put("platform", "PLATFORM_UNSPECIFIED");
        metadata.put("pluginType", "GEMINI");
        if (project != null) metadata.put("duetProject", project);
        return metadata;
    }

    /** The models this login has quota for, from {@code retrieveUserQuota}; one id per model. */
    List<String> models(String token, String loginKey) throws IOException, InterruptedException {
        ObjectNode body = mapper.createObjectNode();
        body.put("project", project(token, loginKey));
        Set<String> ids = new LinkedHashSet<>();
        for (JsonNode bucket : post(token, "retrieveUserQuota", body).path("buckets")) {
            String id = bucket.path("modelId").asText("").strip();
            if (!id.isEmpty()) ids.add(id);
        }
        return List.copyOf(ids);
    }

    private JsonNode post(String token, String method, ObjectNode body) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url(method, false)))
                .timeout(SETUP_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() / 100 != 2) {
            throw new CodeAssistHttpException(method, response.statusCode(), response.body());
        }
        return mapper.readTree(response.body() == null || response.body().isBlank() ? "{}" : response.body());
    }

    /** A Code Assist setup call the API refused; the status decides how the chat reports it. */
    static final class CodeAssistHttpException extends IOException {
        final int status;
        final String body;

        CodeAssistHttpException(String method, int status, String body) {
            super("Google Code Assist " + method + " failed (HTTP " + status + ")"
                    + (body == null || body.isBlank() ? "" : ": " + errorMessage(body)));
            this.status = status;
            this.body = body;
        }
    }

    static String errorMessage(String body) {
        try {
            JsonNode error = new ObjectMapper().readTree(body).path("error");
            String message = error.path("message").asText("");
            if (!message.isBlank()) return message;
        } catch (IOException notJson) {
            // fall through to the raw text
        }
        String raw = body.strip();
        return raw.length() > 300 ? raw.substring(0, 300) + "…" : raw;
    }

    // ---- request: OpenAI-shaped history → a Code Assist generateContent request ----------

    /**
     * The Code Assist request for one turn. {@code messages} is the turn's OpenAI-shaped
     * history (system prompt first); {@code signatures} holds the Gemini thought signature of
     * each earlier function call by call id.
     */
    ObjectNode request(String model, String project, String sessionId, ArrayNode messages,
                       ArrayNode toolDefs, Map<String, String> signatures, int maxOutputTokens) {
        ObjectNode inner = mapper.createObjectNode();
        StringBuilder system = new StringBuilder();
        inner.set("contents", contents(messages, signatures, system));
        if (!system.isEmpty()) {
            ObjectNode instruction = inner.putObject("systemInstruction");
            instruction.put("role", "user");
            instruction.putArray("parts").addObject().put("text", system.toString());
        }
        if (toolDefs != null && !toolDefs.isEmpty()) inner.set("tools", tools(toolDefs));
        ObjectNode generation = inner.putObject("generationConfig");
        if (maxOutputTokens > 0) generation.put("maxOutputTokens", maxOutputTokens);
        generation.putObject("thinkingConfig").put("includeThoughts", true);
        if (sessionId != null) inner.put("session_id", sessionId);

        ObjectNode envelope = mapper.createObjectNode();
        envelope.put("model", model);
        envelope.put("project", project);
        envelope.put("user_prompt_id", UUID.randomUUID().toString());
        envelope.set("request", inner);
        return envelope;
    }

    /** Kompile's MCP tool definitions as one Gemini tool of function declarations. */
    ArrayNode tools(ArrayNode toolDefs) {
        ArrayNode tools = mapper.createArrayNode();
        ArrayNode declarations = tools.addObject().putArray("functionDeclarations");
        for (JsonNode tool : toolDefs) {
            ObjectNode declaration = declarations.addObject();
            declaration.put("name", tool.path("name").asText());
            declaration.put("description", tool.path("description").asText(""));
            JsonNode schema = tool.path("inputSchema");
            // Full JSON Schema rides as parametersJsonSchema; Gemini's own subset never has to fit it.
            declaration.set("parametersJsonSchema", schema.isObject() ? schema
                    : mapper.createObjectNode().put("type", "object"));
        }
        return tools;
    }

    /**
     * Gemini contents from OpenAI-shaped messages: system text goes to {@code system};
     * an assistant turn becomes a {@code model} content (text, then its function calls with
     * their signatures); consecutive tool results become one {@code user} content of
     * function responses, named after the calls they answer.
     */
    ArrayNode contents(ArrayNode messages, Map<String, String> signatures, StringBuilder system) {
        ArrayNode contents = mapper.createArrayNode();
        Map<String, String> callNames = new HashMap<>();
        for (JsonNode message : messages) {
            String role = message.path("role").asText("");
            switch (role) {
                case "system", "developer" -> {
                    String text = text(message.path("content"));
                    if (!text.isBlank()) {
                        if (!system.isEmpty()) system.append("\n\n");
                        system.append(text);
                    }
                }
                case "assistant" -> {
                    ArrayNode parts = mapper.createArrayNode();
                    String text = text(message.path("content"));
                    if (!text.isBlank()) parts.addObject().put("text", text);
                    boolean first = true;
                    for (JsonNode call : message.path("tool_calls")) {
                        String id = call.path("id").asText("");
                        String name = call.path("function").path("name").asText("");
                        callNames.put(id, name);
                        ObjectNode part = parts.addObject();
                        ObjectNode functionCall = part.putObject("functionCall");
                        functionCall.put("name", name);
                        functionCall.set("args", arguments(call.path("function").path("arguments")));
                        String signature = signatures.get(id);
                        // Gemini signs the first call of a step; a call without one gets the skip value.
                        if (signature != null) part.put("thoughtSignature", signature);
                        else if (first) part.put("thoughtSignature", SKIP_SIGNATURE);
                        first = false;
                    }
                    if (!parts.isEmpty()) append(contents, "model", parts);
                }
                case "tool" -> {
                    String id = message.path("tool_call_id").asText("");
                    String name = message.path("name").asText(callNames.getOrDefault(id, ""));
                    if (name.isBlank()) name = callNames.getOrDefault(id, "tool");
                    ObjectNode response = mapper.createObjectNode();
                    response.put("output", text(message.path("content")));
                    ArrayNode parts = mapper.createArrayNode();
                    ObjectNode functionResponse = parts.addObject().putObject("functionResponse");
                    functionResponse.put("name", name);
                    functionResponse.set("response", response);
                    append(contents, "user", parts);
                }
                default -> {
                    ArrayNode parts = userParts(message.path("content"));
                    if (!parts.isEmpty()) append(contents, "user", parts);
                }
            }
        }
        return contents;
    }

    /** Add parts as a content of {@code role}, merged into the last content when it has that role. */
    private void append(ArrayNode contents, String role, ArrayNode parts) {
        if (!contents.isEmpty()) {
            JsonNode last = contents.get(contents.size() - 1);
            if (role.equals(last.path("role").asText()) && last.path("parts") instanceof ArrayNode existing) {
                existing.addAll(parts);
                return;
            }
        }
        ObjectNode content = contents.addObject();
        content.put("role", role);
        content.set("parts", parts);
    }

    /** A user message's text and images (OpenAI {@code image_url} data URLs) as Gemini parts. */
    private ArrayNode userParts(JsonNode content) {
        ArrayNode parts = mapper.createArrayNode();
        if (content.isTextual()) {
            if (!content.asText().isEmpty()) parts.addObject().put("text", content.asText());
            return parts;
        }
        for (JsonNode block : content) {
            String type = block.path("type").asText("");
            if ("text".equals(type) || "input_text".equals(type)) {
                String text = block.path("text").asText("");
                if (!text.isEmpty()) parts.addObject().put("text", text);
            } else if ("image_url".equals(type)) {
                String url = block.path("image_url").path("url").asText(block.path("image_url").asText(""));
                int comma = url.indexOf(',');
                if (url.startsWith("data:") && comma > 0) {
                    String header = url.substring(5, comma);
                    String mime = header.contains(";") ? header.substring(0, header.indexOf(';')) : header;
                    ObjectNode inline = parts.addObject().putObject("inlineData");
                    inline.put("mimeType", mime);
                    inline.put("data", url.substring(comma + 1));
                }
            }
        }
        return parts;
    }

    private JsonNode arguments(JsonNode arguments) {
        if (arguments.isObject()) return arguments;
        String text = arguments.asText("");
        if (text.isBlank()) return mapper.createObjectNode();
        try {
            JsonNode parsed = mapper.readTree(text);
            return parsed.isObject() ? parsed : mapper.createObjectNode().set("value", parsed);
        } catch (IOException notJson) {
            return mapper.createObjectNode().put("value", text);
        }
    }

    private static String text(JsonNode content) {
        if (content.isTextual()) return content.asText();
        if (!content.isArray()) return "";
        StringBuilder text = new StringBuilder();
        for (JsonNode block : content) {
            String value = block.path("text").asText("");
            if (!value.isEmpty()) {
                if (!text.isEmpty()) text.append('\n');
                text.append(value);
            }
        }
        return text.toString();
    }

    // ---- response: the SSE answer ---------------------------------------------------------

    /** What one streamed Code Assist answer reports, in order. */
    interface Sink {
        void text(String delta);

        void thought(String delta);

        void toolCall(String id, String name, JsonNode arguments, String signature);

        /** Cumulative usage of the request so far; the last report wins. */
        void usage(long prompt, long cached, long candidates, long thoughts);

        /** The candidate's finish reason; its arrival ends the answer. */
        void finish(String reason);

        void error(String message);
    }

    /**
     * Read Code Assist's SSE answer. Each event's {@code data:} lines join into one JSON
     * {@code {response: {candidates, usageMetadata}}} chunk; returns false when cancelled.
     */
    boolean read(InputStream stream, Sink sink, BooleanSupplier cancelled) throws IOException {
        int calls = 0;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            StringBuilder data = new StringBuilder();
            String line;
            while (true) {
                line = reader.readLine();
                if (cancelled.getAsBoolean()) return false;
                if (line == null || line.isBlank()) {
                    if (!data.isEmpty()) {
                        calls = chunk(data.toString(), sink, calls);
                        data.setLength(0);
                    }
                    if (line == null) return true;
                    continue;
                }
                if (line.startsWith("data:")) {
                    if (!data.isEmpty()) data.append('\n');
                    data.append(line.substring(5).strip());
                }
            }
        }
    }

    private int chunk(String data, Sink sink, int calls) {
        JsonNode root;
        try {
            root = mapper.readTree(data);
        } catch (IOException notJson) {
            return calls;
        }
        if (root.has("error")) {
            sink.error(root.path("error").path("message").asText(root.path("error").toString()));
            return calls;
        }
        JsonNode response = root.has("response") ? root.path("response") : root;
        JsonNode candidate = response.path("candidates").path(0);
        for (JsonNode part : candidate.path("content").path("parts")) {
            if (part.has("functionCall")) {
                JsonNode call = part.path("functionCall");
                String id = call.path("id").asText("");
                if (id.isBlank()) id = "gca_" + (++calls) + "_" + UUID.randomUUID().toString().substring(0, 8);
                JsonNode args = call.path("args");
                sink.toolCall(id, call.path("name").asText(""),
                        args.isObject() ? args : mapper.createObjectNode(),
                        part.path("thoughtSignature").asText(null));
            } else if (part.has("text")) {
                String text = part.path("text").asText("");
                if (text.isEmpty()) continue;
                if (part.path("thought").asBoolean(false)) sink.thought(text);
                else sink.text(text);
            }
        }
        JsonNode usage = response.path("usageMetadata");
        if (usage.isObject()) {
            sink.usage(usage.path("promptTokenCount").asLong(0), usage.path("cachedContentTokenCount").asLong(0),
                    usage.path("candidatesTokenCount").asLong(0), usage.path("thoughtsTokenCount").asLong(0));
        }
        String finish = candidate.path("finishReason").asText("");
        if (!finish.isBlank() && !"FINISH_REASON_UNSPECIFIED".equals(finish)) sink.finish(finish);
        return calls;
    }

    /** Finish reasons that mean Gemini declined the content. */
    static boolean refusal(String reason) {
        return List.of("SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "IMAGE_SAFETY")
                .contains(reason);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    /** Model ids as discovery rows. */
    static List<LiveModelDiscovery.Model> discoveryRows(List<String> ids) {
        List<LiveModelDiscovery.Model> rows = new ArrayList<>();
        for (String id : ids) rows.add(new LiveModelDiscovery.Model(id, List.of()));
        return rows;
    }
}
