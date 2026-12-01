/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Loads provider-owned thinking fallbacks and selection-to-wire mappings from
 * classpath resources.
 *
 * <p>Live provider metadata is resolved before fallback choices are consulted.
 * Wire mappings remain transport metadata and therefore also apply to live
 * selections. Every resource must identify itself as {@code DOCUMENTED_FALLBACK},
 * name the classpath resource, and point to an upstream authoritative source.
 * Invalid or missing resources fail closed and never invent a selector.</p>
 */
final class ProviderThinkingConfig {
    static final String RESOURCE_ROOT = "/ai/kompile/cli/main/chat/providers/";
    static final String DOCUMENTED_FALLBACK = "DOCUMENTED_FALLBACK";

    private static final ObjectMapper MAPPER =
            ai.kompile.cli.common.util.JsonUtils.standardMapper();
    private static final Map<String, Optional<Config>> CACHE = new ConcurrentHashMap<>();

    private ProviderThinkingConfig() {
    }

    static ThinkingCapabilityProvider forProvider(String providerId) {
        String normalized = normalizeProvider(providerId);
        return model -> load(normalized)
                .map(config -> config.resolve(model))
                .orElseGet(ThinkingCapabilityProvider.ThinkingCapabilities::none);
    }

    static Optional<Config> load(String providerId) {
        String normalized = normalizeProvider(providerId);
        if (normalized.isBlank()) {
            return Optional.empty();
        }
        return CACHE.computeIfAbsent(normalized, ProviderThinkingConfig::read);
    }

    /** Translate a provider-facing selection tier to the value sent on the wire. */
    static String wireValue(String providerId, String selectedValue) {
        if (selectedValue == null || selectedValue.isBlank()) {
            return selectedValue;
        }
        String normalized = selectedValue.trim();
        return load(providerId)
                .map(config -> config.wireValue(normalized))
                .orElse(normalized);
    }

    static void clearCacheForTests() {
        CACHE.clear();
    }

    /**
     * Documented input modalities for a model from the provider's fallback
     * resource: {@code "text"} and, for vision-capable lines, {@code "image"}.
     * Empty is UNKNOWN, never a negative — a provider with no resource, a model
     * matching no profile, or a profile that declares no modalities keeps the
     * current send-and-see behavior instead of inventing a restriction.
     */
    static Set<String> modalities(String providerId, String modelId) {
        String normalized = normalizeProvider(providerId);
        if (normalized.isBlank() || modelId == null || modelId.isBlank()) {
            return Set.of();
        }
        return load(normalized)
                .map(config -> config.modalities(modelId))
                .orElseGet(Set::of);
    }

    private static Optional<Config> read(String providerId) {
        if (!providerId.matches("[a-z0-9][a-z0-9-]*")) {
            return Optional.empty();
        }
        String resourcePath = RESOURCE_ROOT + providerId + ".json";
        try (InputStream input = ProviderThinkingConfig.class.getResourceAsStream(resourcePath)) {
            if (input == null) {
                return Optional.empty();
            }
            JsonNode root = MAPPER.readTree(input);
            return Optional.of(parse(root, providerId, resourcePath));
        } catch (IOException | IllegalArgumentException error) {
            return Optional.empty();
        }
    }

    private static Config parse(JsonNode root, String expectedProvider, String resourcePath) {
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Provider thinking resource must be a JSON object");
        }
        int schemaVersion = root.path("schemaVersion").asInt(-1);
        if (schemaVersion != 1) {
            throw new IllegalArgumentException("Unsupported provider thinking schema");
        }
        String provider = text(root, "provider");
        if (!expectedProvider.equals(normalizeProvider(provider))) {
            throw new IllegalArgumentException("Provider id does not match resource name");
        }
        String metadataSource = text(root, "metadataSource");
        if (!DOCUMENTED_FALLBACK.equals(metadataSource)) {
            throw new IllegalArgumentException(
                    "Provider resource must clearly declare DOCUMENTED_FALLBACK");
        }

        Source source = parseSource(root.path("source"), null);
        Map<String, String> wireValues = parseWireValues(root.path("wireValues"));
        JsonNode profilesNode = root.path("profiles");
        if (!profilesNode.isArray()) {
            throw new IllegalArgumentException("profiles must be an array");
        }
        List<Profile> profiles = new ArrayList<>();
        for (JsonNode profileNode : profilesNode) {
            profiles.add(parseProfile(profileNode, source));
        }
        return new Config(
                provider,
                metadataSource,
                "classpath:" + resourcePath,
                source,
                wireValues,
                List.copyOf(profiles));
    }

    private static Map<String, String> parseWireValues(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("wireValues must be an object");
        }
        Map<String, String> values = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> {
            String selected = entry.getKey() == null ? "" : entry.getKey().trim();
            String wire = entry.getValue().isTextual()
                    ? entry.getValue().asText().trim() : "";
            if (selected.isBlank() || wire.isBlank()) {
                throw new IllegalArgumentException(
                        "wireValues keys and values must be non-blank strings");
            }
            values.put(selected, wire);
        });
        return Map.copyOf(values);
    }

    private static Profile parseProfile(JsonNode node, Source inheritedSource) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("Profile must be an object");
        }
        JsonNode patternsNode = node.path("modelPatterns");
        if (!patternsNode.isArray() || patternsNode.isEmpty()) {
            throw new IllegalArgumentException("Profile requires modelPatterns");
        }
        List<Pattern> patterns = new ArrayList<>();
        for (JsonNode patternNode : patternsNode) {
            String expression = patternNode.asText("").trim();
            if (expression.isBlank()) {
                throw new IllegalArgumentException("Model pattern cannot be blank");
            }
            try {
                patterns.add(Pattern.compile(expression, Pattern.CASE_INSENSITIVE));
            } catch (PatternSyntaxException error) {
                throw new IllegalArgumentException("Invalid model pattern: " + expression, error);
            }
        }

        JsonNode optionsNode = node.path("options");
        if (!optionsNode.isArray() || optionsNode.isEmpty()) {
            throw new IllegalArgumentException("Profile requires thinking options");
        }
        List<ThinkingCapabilityProvider.Option> options = new ArrayList<>();
        LinkedHashSet<String> values = new LinkedHashSet<>();
        for (JsonNode optionNode : optionsNode) {
            String value = text(optionNode, "value");
            if (value.isBlank() || !values.add(value)) {
                throw new IllegalArgumentException("Thinking option values must be non-blank and unique");
            }
            options.add(new ThinkingCapabilityProvider.Option(
                    value,
                    textOr(optionNode, "label", value),
                    textOr(optionNode, "description", "")));
        }

        String defaultValue = textOr(node, "defaultValue", "");
        if (!defaultValue.isBlank() && !values.contains(defaultValue)) {
            throw new IllegalArgumentException("defaultValue must name a configured option");
        }
        List<String> modalities = new ArrayList<>();
        JsonNode modalitiesNode = node.path("modalities");
        if (!modalitiesNode.isMissingNode() && !modalitiesNode.isNull()) {
            if (!modalitiesNode.isArray() || modalitiesNode.isEmpty()) {
                throw new IllegalArgumentException(
                        "modalities must be a non-empty array when present");
            }
            for (JsonNode modalityNode : modalitiesNode) {
                String modality = modalityNode.asText("").trim();
                if (modality.isBlank() || !modalities.add(modality)) {
                    throw new IllegalArgumentException(
                            "Modalities must be non-blank and unique");
                }
            }
        }
        Source source = node.has("source")
                ? parseSource(node.path("source"), inheritedSource)
                : inheritedSource;
        return new Profile(
                List.copyOf(patterns),
                List.copyOf(options),
                defaultValue,
                node.path("mandatory").asBoolean(false),
                source,
                List.copyOf(modalities));
    }

    private static Source parseSource(JsonNode node, Source inherited) {
        String label = textOr(node, "label", inherited == null ? "" : inherited.label());
        String url = textOr(node, "url", inherited == null ? "" : inherited.url());
        String verifiedAt = textOr(
                node, "verifiedAt", inherited == null ? "" : inherited.verifiedAt());
        String notice = textOr(node, "notice", inherited == null ? "" : inherited.notice());
        if (label.isBlank() || url.isBlank() || verifiedAt.isBlank()) {
            throw new IllegalArgumentException(
                    "Provider source requires label, url, and verifiedAt");
        }
        if (!notice.toUpperCase(Locale.ROOT).contains(DOCUMENTED_FALLBACK)) {
            throw new IllegalArgumentException(
                    "Provider source notice must clearly say DOCUMENTED_FALLBACK");
        }
        try {
            LocalDate.parse(verifiedAt);
        } catch (DateTimeParseException error) {
            throw new IllegalArgumentException("verifiedAt must be ISO-8601", error);
        }
        return new Source(label, url, verifiedAt, notice);
    }

    private static String text(JsonNode node, String field) {
        return textOr(node, field, "");
    }

    private static String textOr(JsonNode node, String field, String fallback) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return fallback == null ? "" : fallback;
        }
        String value = node.path(field).asText(null);
        return value == null ? (fallback == null ? "" : fallback) : value.trim();
    }

    private static String normalizeProvider(String providerId) {
        return providerId == null ? "" : providerId.trim().toLowerCase(Locale.ROOT);
    }

    record Config(
            String provider,
            String metadataSource,
            String resourcePath,
            Source source,
            Map<String, String> wireValues,
            List<Profile> profiles) {
        Config {
            wireValues = wireValues == null ? Map.of() : Map.copyOf(wireValues);
            profiles = profiles == null ? List.of() : List.copyOf(profiles);
        }

        String wireValue(String selectedValue) {
            return wireValues.getOrDefault(selectedValue, selectedValue);
        }

        ThinkingCapabilityProvider.ThinkingCapabilities resolve(
                LiveModelDiscovery.Model model) {
            if (model == null || model.id().isBlank()) {
                return ThinkingCapabilityProvider.ThinkingCapabilities.none();
            }
            return profiles.stream()
                    .filter(profile -> profile.matches(model.id()))
                    .findFirst()
                    .map(profile -> new ThinkingCapabilityProvider.ThinkingCapabilities(
                            profile.options(),
                            profile.defaultValue(),
                            ThinkingCapabilityProvider.Source.DOCUMENTED_FALLBACK,
                            resourcePath,
                            profile.source().url(),
                            profile.source().label(),
                            profile.source().verifiedAt(),
                            profile.mandatory()))
                    .orElseGet(ThinkingCapabilityProvider.ThinkingCapabilities::none);
        }

        /** First matching profile's modalities; no match is an empty UNKNOWN. */
        Set<String> modalities(String modelId) {
            return profiles.stream()
                    .filter(profile -> profile.matches(modelId))
                    .findFirst()
                    .map(profile -> Set.copyOf(profile.modalities()))
                    .orElseGet(Set::of);
        }
    }

    record Source(String label, String url, String verifiedAt, String notice) {
    }

    record Profile(
            List<Pattern> modelPatterns,
            List<ThinkingCapabilityProvider.Option> options,
            String defaultValue,
            boolean mandatory,
            Source source,
            List<String> modalities) {
        Profile {
            modelPatterns = modelPatterns == null ? List.of() : List.copyOf(modelPatterns);
            options = options == null ? List.of() : List.copyOf(options);
            defaultValue = defaultValue == null ? "" : defaultValue;
            modalities = modalities == null ? List.of() : List.copyOf(modalities);
        }

        boolean matches(String modelId) {
            return modelId != null
                    && modelPatterns.stream()
                    .anyMatch(pattern -> pattern.matcher(modelId.trim()).matches());
        }
    }
}
