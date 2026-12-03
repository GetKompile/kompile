/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which OTLP records are model requests, and how their attributes map onto a journal entry. The
 * mappings are data ({@value #RESOURCE}, user-overridable through {@code ~/.kompile/config/}
 * {@value #USER_FILE} with the same schema); code only interprets them.
 *
 * <p>A field value is a template: {@code {a|b}} takes the first non-blank attribute among
 * {@code a}, {@code b} (record attributes, then resource attributes); any other text is literal.
 * A template whose placeholder resolves to nothing is null, so a required field (session, source)
 * drops the record rather than inventing a value.</p>
 */
public final class OtlpUsageMappings {

    public static final String RESOURCE = "ai/kompile/cli/main/usage/otel-usage-mappings.json";
    public static final String USER_FILE = "otel-usage-mappings.json";
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([^{}]+)}");

    /**
     * One mapping. {@code eventName} (when set) must equal the record body or its {@code event.name}
     * attribute; {@code requires} lists attributes that must be present; {@code fields} holds the
     * templates keyed by {@code sessionId, source, agent, provider, model, input, output, cacheRead,
     * cacheWrite, requestId, agentId, querySource, durationMs, vendorCostUsd}, plus the account the
     * request is charged to: {@code accountVendor} (the key format, {@code claude}),
     * {@code accountOrganization} and {@code accountUser}.
     * {@code inputIncludesCache} marks a GenAI-style input count that includes cache tokens, which
     * the journal stores without them. {@code claudeSessionProject} resolves the project directory
     * from the Claude Code transcript named by {@code session.id}.
     */
    public record Mapping(String name, String eventName, List<String> requires, Map<String, String> fields,
                          boolean inputIncludesCache, boolean claudeSessionProject) {

        public String field(String key) {
            return fields.get(key);
        }
    }

    private final List<Mapping> mappings;

    public OtlpUsageMappings(List<Mapping> mappings) {
        this.mappings = List.copyOf(mappings);
    }

    public List<Mapping> mappings() {
        return mappings;
    }

    /** The shipped mappings only. */
    public static OtlpUsageMappings shipped() {
        return new OtlpUsageMappings(parseMappings(readShipped()));
    }

    /** The user's mappings (tried first) then the shipped ones. A broken user file is ignored. */
    public static OtlpUsageMappings load(Path userFile) {
        List<Mapping> all = new ArrayList<>();
        if (userFile != null && Files.isRegularFile(userFile)) {
            try {
                all.addAll(parseMappings(MAPPER.readTree(Files.readString(userFile))));
            } catch (Exception malformed) {
                // A broken override must not stop the receiver; the shipped mappings still apply.
            }
        }
        all.addAll(parseMappings(readShipped()));
        return new OtlpUsageMappings(all);
    }

    public static OtlpUsageMappings loadDefault() {
        return load(KompileHome.configDirectory().toPath().resolve(USER_FILE));
    }

    /** The first mapping that applies to a record with this body and merged attributes, or null. */
    public Mapping match(String body, Map<String, String> attributes) {
        for (Mapping mapping : mappings) {
            String event = mapping.eventName();
            if (event != null && !event.equals(body) && !event.equals(attributes.get("event.name"))) continue;
            boolean complete = true;
            for (String key : mapping.requires()) {
                String value = attributes.get(key);
                if (value == null || value.isBlank()) {
                    complete = false;
                    break;
                }
            }
            if (complete) return mapping;
        }
        return null;
    }

    /** Expands a template against {@code attributes}; null when the template is null or a placeholder is empty. */
    public static String resolve(String template, Map<String, String> attributes) {
        if (template == null) return null;
        Matcher matcher = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (matcher.find()) {
            String value = null;
            for (String key : matcher.group(1).split("\\|")) {
                String candidate = attributes.get(key.strip());
                if (candidate != null && !candidate.isBlank()) {
                    value = candidate;
                    break;
                }
            }
            if (value == null) return null;
            out.append(template, last, matcher.start()).append(value);
            last = matcher.end();
        }
        out.append(template, last, template.length());
        String resolved = out.toString().strip();
        return resolved.isEmpty() ? null : resolved;
    }

    static List<Mapping> parseMappings(JsonNode root) {
        List<Mapping> out = new ArrayList<>();
        if (root == null || root.path("schemaVersion").asInt(0) != 1) return out;
        for (JsonNode node : root.path("mappings")) {
            JsonNode fieldNodes = node.path("fields");
            if (!fieldNodes.isObject()) continue;
            Map<String, String> fields = new LinkedHashMap<>();
            fieldNodes.fields().forEachRemaining(entry -> {
                if (entry.getValue().isTextual()) fields.put(entry.getKey(), entry.getValue().asText());
            });
            List<String> requires = new ArrayList<>();
            for (JsonNode required : node.path("requires")) {
                if (required.isTextual()) requires.add(required.asText());
            }
            JsonNode event = node.get("eventName");
            out.add(new Mapping(
                    node.path("name").asText("unnamed"),
                    event != null && event.isTextual() ? event.asText() : null,
                    List.copyOf(requires),
                    Map.copyOf(fields),
                    node.path("inputIncludesCache").asBoolean(false),
                    node.path("claudeSessionProject").asBoolean(false)));
        }
        return out;
    }

    private static JsonNode readShipped() {
        try (InputStream in = OtlpUsageMappings.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) return MAPPER.createObjectNode();
            return MAPPER.readTree(in);
        } catch (Exception unreadable) {
            return MAPPER.createObjectNode();
        }
    }
}
