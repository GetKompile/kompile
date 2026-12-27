/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.KompileLocalServingBootstrap;
import ai.kompile.cli.main.project.LocalProjectModelBootstrap;
import ai.kompile.modelmanager.KompileModelManager;
import ai.kompile.utils.GgufMetadataReader;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Thinking controls a local model declares in its own chat template.
 *
 * <p>A local model has no vendor API to ask, so its thinking levels come from the files kept
 * with it — the chat template the serving engine renders, read in the engine's order:
 * {@code tokenizer_config.json}, then {@code chat_template.jinja}, then the GGUF's
 * {@code tokenizer.chat_template}. A template argument counts only when the template guards it
 * as caller-supplied ({@code is defined} or {@code | default}): a boolean switch
 * ({@code enable_thinking}, {@code thinking}) offers thinking on/off, and
 * {@code reasoning_effort} offers exactly the levels the template compares it against. Nothing
 * the file does not declare is offered.</p>
 *
 * <p>The chosen level reaches the model as chat-template arguments; the serving engine copies
 * them into the template context unchanged.</p>
 */
final class LocalModelThinking {

    static final String ENABLED = "enabled";
    static final String DISABLED = "disabled";
    static final String CAPABILITY_SOURCE = "local:chat_template";

    /** Template arguments that switch reasoning on or off, most common first. */
    private static final List<String> TOGGLE_ARGUMENTS = List.of("enable_thinking", "thinking");
    /** Template argument that selects a reasoning level. */
    private static final String EFFORT_ARGUMENT = "reasoning_effort";

    private static final Pattern TAG = Pattern.compile("\\{%(.*?)%}|\\{\\{(.*?)}}", Pattern.DOTALL);
    private static final String LEVEL = "([A-Za-z0-9_-]{1,32})";
    private static final String GGUF_CHAT_TEMPLATE_KEY = "tokenizer.chat_template";

    private static final Map<String, CachedControls> CACHE = new ConcurrentHashMap<>();

    private LocalModelThinking() {
    }

    /**
     * What a template lets the caller choose. {@code toggleArgument} and {@code effortArgument}
     * are null when the template has no such argument; {@code defaultValue} is one of
     * {@link #values()} or blank when the template does not state its default.
     */
    record Controls(String toggleArgument, String effortArgument, List<String> efforts,
                    String defaultValue) {
        static final Controls NONE = new Controls(null, null, List.of(), "");

        Controls {
            efforts = efforts == null ? List.of() : List.copyOf(efforts);
            defaultValue = defaultValue == null ? "" : defaultValue;
        }

        /** Selectable values: thinking off plus each level, or on/off for a bare switch. */
        List<String> values() {
            List<String> values = new ArrayList<>();
            if (!efforts.isEmpty()) {
                if (toggleArgument != null) values.add(DISABLED);
                values.addAll(efforts);
            } else if (toggleArgument != null) {
                values.add(ENABLED);
                values.add(DISABLED);
            }
            return List.copyOf(values);
        }

        Map<String, String> labels() {
            Map<String, String> labels = new LinkedHashMap<>();
            for (String value : values()) {
                labels.put(value, switch (value) {
                    case ENABLED -> "Thinking on";
                    case DISABLED -> "Thinking off";
                    default -> value;
                });
            }
            return labels;
        }

        /**
         * Template arguments for {@code choice}: empty for the model's own default or a value
         * this template does not offer, so nothing undeclared is ever sent.
         */
        Map<String, Object> templateArguments(String choice) {
            String value = choice == null ? "" : choice.trim();
            if (value.isEmpty()) return Map.of();
            String matched = resolveAllowedChoice(values(), value);
            if (matched == null) return Map.of();
            Map<String, Object> arguments = new LinkedHashMap<>();
            if (ENABLED.equals(matched) || DISABLED.equals(matched)) {
                arguments.put(toggleArgument, ENABLED.equals(matched));
            } else if (isOffAlias(matched)) {
                if (toggleArgument != null) arguments.put(toggleArgument, false);
                arguments.put(effortArgument, matched);
            } else {
                if (toggleArgument != null) arguments.put(toggleArgument, true);
                arguments.put(effortArgument, matched);
            }
            return Map.copyOf(arguments);
        }

        private static String resolveAllowedChoice(List<String> allowedValues, String value) {
            for (String allowed : allowedValues) {
                if (allowed.equalsIgnoreCase(value)) {
                    return allowed;
                }
            }
            if (isOffAlias(value)) {
                for (String allowed : allowedValues) {
                    if (DISABLED.equalsIgnoreCase(allowed) || isOffAlias(allowed)) {
                        return allowed;
                    }
                }
            } else if (isOnAlias(value)) {
                for (String allowed : allowedValues) {
                    if (ENABLED.equalsIgnoreCase(allowed)) {
                        return allowed;
                    }
                }
            }
            return null;
        }

        private static boolean isOffAlias(String value) {
            String lower = value.trim().toLowerCase(Locale.ROOT);
            return "off".equals(lower) || "none".equals(lower)
                    || "disabled".equals(lower) || "false".equals(lower);
        }

        private static boolean isOnAlias(String value) {
            String lower = value.trim().toLowerCase(Locale.ROOT);
            return "on".equals(lower) || "enabled".equals(lower) || "true".equals(lower);
        }
    }

    private record CachedControls(long modified, long size, Controls controls, boolean supportsTools) {
    }

    /**
     * Whether {@code modelId}'s chat template declares tool-calling support.
     * Returns {@code true} when no local template is found (fail-open so remote/unknown models
     * are unaffected), and {@code false} only when a local chat template exists and does not
     * reference any tool-calling variable ({@code tools}, {@code tool_calls},
     * {@code available_tools}, or {@code functions}).
     */
    static boolean supportsToolCalling(String modelId, KompileModelManager manager) {
        Path location;
        try {
            location = modelLocation(modelId, manager);
        } catch (RuntimeException unavailable) {
            return true;
        }
        return location == null || supportsToolCallingLocation(location);
    }

    static boolean supportsToolCallingLocation(Path location) {
        CachedControls cached = cachedForLocation(location);
        return cached == null || cached.supportsTools();
    }

    static boolean templateDeclaresTools(String template) {
        if (template == null || template.isBlank()) return true;
        StringBuilder code = new StringBuilder();
        Matcher tags = TAG.matcher(template);
        while (tags.find()) {
            code.append(tags.group(1) != null ? tags.group(1) : tags.group(2)).append('\n');
        }
        String jinja = code.toString();
        return Pattern.compile("(?<![A-Za-z0-9_])(tools|tool_calls|available_tools|functions)(?![A-Za-z0-9_])")
                .matcher(jinja).find();
    }

    /** The discovery entry for {@code modelId}, carrying its template's thinking levels. */
    static LiveModelDiscovery.Model liveModel(String modelId, KompileModelManager manager) {
        Controls controls = forModel(modelId, manager);
        List<String> values = controls.values();
        if (values.isEmpty()) {
            return new LiveModelDiscovery.Model(modelId, List.of());
        }
        return new LiveModelDiscovery.Model(modelId, values, controls.labels(),
                controls.defaultValue(), false, CAPABILITY_SOURCE);
    }

    /** Chat-template arguments for the configured local model and thinking choice. */
    static Map<String, Object> templateArguments(String modelId, String thinking) {
        if (thinking == null || thinking.isBlank()) return Map.of();
        try {
            return forModel(modelId, new KompileModelManager()).templateArguments(thinking);
        } catch (RuntimeException unavailable) {
            return Map.of();
        }
    }

    /** Controls declared by {@code modelId}'s template, or {@link Controls#NONE}. */
    static Controls forModel(String modelId, KompileModelManager manager) {
        Path location;
        try {
            location = modelLocation(modelId, manager);
        } catch (RuntimeException unavailable) {
            return Controls.NONE;
        }
        return location == null ? Controls.NONE : forLocation(location);
    }

    /** Controls declared by the template kept with a model directory or file, cached per file. */
    static Controls forLocation(Path location) {
        CachedControls cached = cachedForLocation(location);
        return cached == null ? Controls.NONE : cached.controls();
    }

    private static CachedControls cachedForLocation(Path location) {
        Path source = templateSource(location);
        if (source == null) return null;
        String key = source.toAbsolutePath().normalize().toString();
        long modified;
        long size;
        try {
            modified = Files.getLastModifiedTime(source).toMillis();
            size = Files.size(source);
        } catch (IOException unreadable) {
            return null;
        }
        CachedControls cached = CACHE.get(key);
        if (cached != null && cached.modified() == modified && cached.size() == size) {
            return cached;
        }
        String template = readTemplate(source);
        Controls controls = parse(template);
        boolean supportsTools = templateDeclaresTools(template);
        CachedControls fresh = new CachedControls(modified, size, controls, supportsTools);
        CACHE.put(key, fresh);
        return fresh;
    }

    /**
     * Where {@code modelId}'s files are, the way the pickers list it: an existing path, a
     * project-registered artifact, a cached HuggingFace repository, or an installed model.
     * Never downloads.
     */
    static Path modelLocation(String modelId, KompileModelManager manager) {
        if (modelId == null || modelId.isBlank()) return null;
        String id = modelId.trim();
        Path asPath = expandHome(id);
        if (asPath != null && (asPath.isAbsolute() || id.startsWith(".")) && Files.exists(asPath)) {
            return asPath;
        }
        Path project = LocalProjectModelBootstrap.projectModelArtifact(id);
        if (project != null && Files.exists(project)) return project;
        if (KompileLocalModels.isHuggingFaceRepoId(id)) {
            Path directory = manager.getPipelineModelDirectory(id);
            return Files.isDirectory(directory) ? directory : null;
        }
        return KompileLocalServingBootstrap.installedModelPath(id);
    }

    /**
     * The file holding the template the serving engine would render for this model, in the
     * engine's order: {@code tokenizer_config.json} with a {@code chat_template}, then
     * {@code chat_template.jinja}, then a GGUF (the model itself or one beside it).
     */
    static Path templateSource(Path location) {
        if (location == null) return null;
        Path directory = Files.isDirectory(location) ? location : location.toAbsolutePath().getParent();
        if (directory == null) return null;
        Path tokenizerConfig = directory.resolve("tokenizer_config.json");
        if (Files.isRegularFile(tokenizerConfig) && !tokenizerConfigTemplate(tokenizerConfig).isBlank()) {
            return tokenizerConfig;
        }
        Path jinja = directory.resolve("chat_template.jinja");
        if (Files.isRegularFile(jinja)) return jinja;
        if (Files.isRegularFile(location) && isGguf(location)) return location;
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.filter(Files::isRegularFile)
                    .filter(LocalModelThinking::isGguf)
                    .sorted()
                    .findFirst()
                    .orElse(null);
        } catch (IOException unreadable) {
            return null;
        }
    }

    private static String readTemplate(Path source) {
        String name = source.getFileName().toString();
        if ("tokenizer_config.json".equals(name)) return tokenizerConfigTemplate(source);
        if (isGguf(source)) return GgufMetadataReader.readString(source, GGUF_CHAT_TEMPLATE_KEY).orElse("");
        try {
            return Files.readString(source);
        } catch (IOException unreadable) {
            return "";
        }
    }

    /** {@code chat_template} as a string, or the {@code default} entry of the named-list form. */
    private static String tokenizerConfigTemplate(Path tokenizerConfig) {
        try {
            JsonNode template = JsonUtils.standardMapper().readTree(tokenizerConfig.toFile())
                    .path("chat_template");
            if (template.isTextual()) return template.asText();
            if (template.isArray()) {
                String first = "";
                for (JsonNode entry : template) {
                    String text = entry.path("template").asText("");
                    if ("default".equals(entry.path("name").asText())) return text;
                    if (first.isEmpty()) first = text;
                }
                return first;
            }
        } catch (IOException | RuntimeException unreadable) {
            // An unreadable config declares nothing.
        }
        return "";
    }

    /** Thinking controls one template declares; {@link Controls#NONE} when it declares none. */
    static Controls parse(String template) {
        if (template == null || template.isBlank()) return Controls.NONE;
        StringBuilder code = new StringBuilder();
        Matcher tags = TAG.matcher(template);
        while (tags.find()) {
            code.append(tags.group(1) != null ? tags.group(1) : tags.group(2)).append('\n');
        }
        String jinja = code.toString();

        String toggle = null;
        for (String candidate : TOGGLE_ARGUMENTS) {
            if (isCallerArgument(jinja, candidate)) {
                toggle = candidate;
                break;
            }
        }
        List<String> efforts = List.of();
        String effortDefault = null;
        if (isCallerArgument(jinja, EFFORT_ARGUMENT)) {
            effortDefault = stringDefault(jinja, EFFORT_ARGUMENT);
            Set<String> levels = new LinkedHashSet<>(comparedLevels(jinja, EFFORT_ARGUMENT));
            if (effortDefault != null) levels.add(effortDefault);
            if (levels.size() >= 2) efforts = List.copyOf(levels);
        }
        if (toggle == null && efforts.isEmpty()) return Controls.NONE;

        Boolean toggleDefault = toggle == null ? null : toggleDefault(jinja, toggle);
        String defaultValue = "";
        if (Boolean.FALSE.equals(toggleDefault)) {
            defaultValue = DISABLED;
        } else if (!efforts.isEmpty()) {
            defaultValue = effortDefault == null ? "" : effortDefault;
        } else if (Boolean.TRUE.equals(toggleDefault)) {
            defaultValue = ENABLED;
        }
        return new Controls(toggle, efforts.isEmpty() ? null : EFFORT_ARGUMENT, efforts, defaultValue);
    }

    /** True when the template guards {@code name} as an argument the caller may pass. */
    private static boolean isCallerArgument(String jinja, String name) {
        String variable = variable(name);
        return Pattern.compile(variable + "\\s+is\\s+(not\\s+)?defined\\b").matcher(jinja).find()
                || Pattern.compile(variable + "\\s*\\|\\s*default\\b").matcher(jinja).find();
    }

    /** Levels the template compares {@code name} against, in the order they first appear. */
    private static List<String> comparedLevels(String jinja, String name) {
        String variable = variable(name);
        List<String> levels = new ArrayList<>();
        Matcher right = Pattern.compile(variable + "\\s*[!=]=\\s*(['\"])" + LEVEL + "\\1").matcher(jinja);
        while (right.find()) levels.add(right.group(2));
        Matcher left = Pattern.compile("(['\"])" + LEVEL + "\\1\\s*[!=]=\\s*" + variable).matcher(jinja);
        while (left.find()) levels.add(left.group(2));
        Matcher membership = Pattern.compile(variable + "\\s+(?:not\\s+)?in\\s*[\\[(]([^\\])]*)[\\])]")
                .matcher(jinja);
        while (membership.find()) {
            Matcher literal = Pattern.compile("(['\"])" + LEVEL + "\\1").matcher(membership.group(1));
            while (literal.find()) levels.add(literal.group(2));
        }
        return levels;
    }

    /** The literal level the template falls back to when the caller passes none, or null. */
    private static String stringDefault(String jinja, String name) {
        String variable = variable(name);
        List<Pattern> patterns = List.of(
                Pattern.compile(variable + "\\s*\\|\\s*default\\(\\s*(['\"])" + LEVEL + "\\1"),
                Pattern.compile("\\bset\\s+" + name + "\\s*=\\s*" + name + "\\s+if\\s+" + name
                        + "\\s+is\\s+defined\\s+else\\s*(['\"])" + LEVEL + "\\1"),
                Pattern.compile("\\bset\\s+" + name + "\\s*=\\s*(['\"])" + LEVEL + "\\1"));
        for (Pattern pattern : patterns) {
            Matcher matcher = pattern.matcher(jinja);
            if (matcher.find()) return matcher.group(2);
        }
        return null;
    }

    /**
     * Whether thinking is on when the caller passes nothing: an explicit {@code default(...)},
     * or a guard that only an explicit false (default on) or explicit true (default off)
     * changes. Null when the template does not say, or says both.
     */
    private static Boolean toggleDefault(String jinja, String name) {
        String variable = variable(name);
        Matcher explicit = Pattern.compile(variable + "\\s*\\|\\s*default\\(\\s*(true|false)\\s*\\)",
                Pattern.CASE_INSENSITIVE).matcher(jinja);
        if (explicit.find()) return Boolean.parseBoolean(explicit.group(1).toLowerCase(Locale.ROOT));
        String guard = variable + "\\s+is\\s+defined\\s+and\\s+";
        boolean onUnlessFalse = Pattern.compile(guard + "(?:not\\s+" + name + "\\b|" + name
                + "\\s+is\\s+false\\b|" + name + "\\s*==\\s*false\\b)", Pattern.CASE_INSENSITIVE)
                .matcher(jinja).find();
        boolean offUnlessTrue = Pattern.compile(guard + name
                + "\\b(?!\\s*(?:is\\s+false|==\\s*false))", Pattern.CASE_INSENSITIVE)
                .matcher(jinja).find();
        if (onUnlessFalse == offUnlessTrue) return null;
        return onUnlessFalse;
    }

    /** {@code name} as a bare template variable, never an attribute such as {@code message.name}. */
    private static String variable(String name) {
        return "(?<![\\w.])" + Pattern.quote(name) + "\\b";
    }

    private static boolean isGguf(Path path) {
        return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".gguf");
    }

    private static Path expandHome(String value) {
        try {
            if (value.equals("~") || value.startsWith("~/")) {
                return Path.of(System.getProperty("user.home", ".")).resolve(value.substring(Math.min(2, value.length())));
            }
            return Path.of(value);
        } catch (RuntimeException invalid) {
            return null;
        }
    }
}
