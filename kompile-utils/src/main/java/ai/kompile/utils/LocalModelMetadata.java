/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.utils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Pure-JDK inspector for local model metadata kept beside or inside model artifacts:
 * chat-template thinking/reasoning controls, declared context length, and vision projector presence.
 *
 * <p>Shared across {@code kompile-utils}, {@code kompile-pipelines-app-llm},
 * {@code kompile-model-staging}, and {@code kompile-cli-main} so model staging, the serving engine,
 * and the CLI/web chat harnesses reconcile the exact same local model metadata without drifting.</p>
 */
public final class LocalModelMetadata {

    public static final String ENABLED = "enabled";
    public static final String DISABLED = "disabled";
    public static final String GGUF_CHAT_TEMPLATE_KEY = "tokenizer.chat_template";

    /** Template arguments that switch reasoning on or off, most common first. */
    private static final List<String> TOGGLE_ARGUMENTS = List.of("enable_thinking", "thinking");
    /** Template argument that selects a reasoning effort level. */
    private static final String EFFORT_ARGUMENT = "reasoning_effort";
    /** Standard effort levels used by templates that interpolate reasoning_effort directly (e.g. gpt-oss). */
    private static final List<String> STANDARD_EFFORT_LEVELS = List.of("low", "medium", "high");

    private static final Pattern TAG = Pattern.compile("\\{%(.*?)%}|\\{\\{(.*?)}}", Pattern.DOTALL);
    private static final String LEVEL = "([A-Za-z0-9_-]{1,32})";

    private static final List<String> CONTEXT_CONFIG_KEYS = List.of(
            "max_position_embeddings",
            "max_seq_len",
            "seq_length",
            "n_ctx",
            "model_max_length",
            "context_length");

    private static final List<String> MTP_LAYER_CONFIG_KEYS = List.of(
            "mtp_num_hidden_layers",
            "num_nextn_predict_layers",
            "num_mtp_layers",
            "nextn_predict_layers");

    private static final Map<String, CachedControls> TEMPLATE_CACHE = new ConcurrentHashMap<>();

    private LocalModelMetadata() {
    }

    /**
     * Thinking controls declared by a chat template.
     */
    public record ThinkingControls(
            String toggleArgument,
            String effortArgument,
            List<String> efforts,
            String defaultValue) {
        public static final ThinkingControls NONE = new ThinkingControls(null, null, List.of(), "");

        public ThinkingControls {
            efforts = efforts == null ? List.of() : List.copyOf(efforts);
            defaultValue = defaultValue == null ? "" : defaultValue.trim();
        }

        public boolean supported() {
            return !values().isEmpty();
        }

        /** Whether thinking is active by default when the caller passes no template arguments. */
        public boolean defaultThinkingEnabled() {
            if (ENABLED.equals(defaultValue)) return true;
            if (DISABLED.equals(defaultValue) || defaultValue.isEmpty()) return false;
            return !isOffLevel(defaultValue);
        }

        /** Selectable values: thinking off plus each level, or on/off for a bare switch. */
        public List<String> values() {
            List<String> values = new ArrayList<>();
            if (!efforts.isEmpty()) {
                boolean hasOffEffort = efforts.stream().anyMatch(ThinkingControls::isOffLevel);
                if (toggleArgument != null && !hasOffEffort) values.add(DISABLED);
                values.addAll(efforts);
            } else if (toggleArgument != null) {
                values.add(ENABLED);
                values.add(DISABLED);
            }
            return List.copyOf(values);
        }

        public Map<String, String> labels() {
            Map<String, String> labels = new LinkedHashMap<>();
            for (String value : values()) {
                labels.put(value, switch (value) {
                    case ENABLED -> "Thinking on";
                    case DISABLED -> "Thinking off";
                    default -> value;
                });
            }
            return Map.copyOf(labels);
        }

        /**
         * Template arguments for {@code choice}: empty for the model's own default or a value
         * this template does not offer, so nothing undeclared is ever sent.
         */
        public Map<String, Object> templateArguments(String choice) {
            String value = choice == null ? "" : choice.trim();
            if (value.isEmpty()) return Map.of();
            String matched = null;
            for (String allowed : values()) {
                if (allowed.equalsIgnoreCase(value)) {
                    matched = allowed;
                    break;
                }
            }
            if (matched == null) return Map.of();
            Map<String, Object> arguments = new LinkedHashMap<>();
            if (ENABLED.equals(matched) || DISABLED.equals(matched)) {
                arguments.put(toggleArgument, ENABLED.equals(matched));
            } else if (isOffLevel(matched)) {
                if (toggleArgument != null) arguments.put(toggleArgument, false);
                arguments.put(effortArgument, matched);
            } else {
                if (toggleArgument != null) arguments.put(toggleArgument, true);
                arguments.put(effortArgument, matched);
            }
            return Map.copyOf(arguments);
        }

        private static boolean isOffLevel(String level) {
            if (level == null) return false;
            String lower = level.trim().toLowerCase(Locale.ROOT);
            return "none".equals(lower) || "off".equals(lower)
                    || "disabled".equals(lower) || "false".equals(lower);
        }

        /**
         * Whether a chat request with {@code templateArguments} should use thinking-mode sampling.
         * Explicit toggle or effort arguments always win; when none are passed, falls back to
         * {@code defaultEnabled}.
         */
        public static boolean isThinkingEnabled(Map<String, Object> templateArguments, boolean defaultEnabled) {
            if (templateArguments != null && !templateArguments.isEmpty()) {
                for (String toggleKey : TOGGLE_ARGUMENTS) {
                    Boolean explicit = parseBoolean(templateArguments.get(toggleKey));
                    if (explicit != null) {
                        return explicit;
                    }
                }
                Object effort = templateArguments.get(EFFORT_ARGUMENT);
                if (effort != null) {
                    String text = String.valueOf(effort).trim().toLowerCase(Locale.ROOT);
                    if (!text.isEmpty()) {
                        return !"none".equals(text) && !"off".equals(text)
                                && !"disabled".equals(text) && !"false".equals(text);
                    }
                }
            }
            return defaultEnabled;
        }
    }

    /** Reconciled local artifact metadata. */
    public record ModelInfo(
            ThinkingControls thinking,
            int contextLength,
            Boolean supportsImageInput,
            int mtpPredictorLayers) {
        public static final ModelInfo EMPTY = new ModelInfo(ThinkingControls.NONE, 0, null, 0);

        public ModelInfo(ThinkingControls thinking, int contextLength, Boolean supportsImageInput) {
            this(thinking, contextLength, supportsImageInput, 0);
        }

        public ModelInfo {
            thinking = thinking == null ? ThinkingControls.NONE : thinking;
            contextLength = Math.max(0, contextLength);
            mtpPredictorLayers = Math.max(0, mtpPredictorLayers);
        }

        /** Whether this local model artifact declares or contains bundled NextN/MTP speculative layers. */
        public boolean hasBundledMtp() {
            return mtpPredictorLayers > 0;
        }
    }

    private record CachedControls(long modified, long size, ThinkingControls controls) {
    }

    /** Inspect a local model file or directory for thinking controls, context length, vision assets, and MTP layers. */
    public static ModelInfo inspectLocation(Path location) {
        if (location == null) return ModelInfo.EMPTY;
        ThinkingControls controls = thinkingForLocation(location);
        int contextLength = readContextLength(location);
        Boolean imageInput = detectImageInputSupport(location);
        int mtpLayers = detectBundledMtpLayers(location);
        return new ModelInfo(controls, contextLength, imageInput, mtpLayers);
    }

    /** Thinking controls declared by the chat template kept with {@code location}, cached per file. */
    public static ThinkingControls thinkingForLocation(Path location) {
        Path source = templateSource(location);
        if (source == null) return ThinkingControls.NONE;
        String key = source.toAbsolutePath().normalize().toString();
        long modified;
        long size;
        try {
            modified = Files.getLastModifiedTime(source).toMillis();
            size = Files.size(source);
        } catch (IOException unreadable) {
            return ThinkingControls.NONE;
        }
        CachedControls cached = TEMPLATE_CACHE.get(key);
        if (cached != null && cached.modified() == modified && cached.size() == size) {
            return cached.controls();
        }
        ThinkingControls controls = parseChatTemplate(readTemplate(source));
        TEMPLATE_CACHE.put(key, new CachedControls(modified, size, controls));
        return controls;
    }

    /**
     * The file holding the template the serving engine renders for this model, in engine order:
     * {@code tokenizer_config.json} with a {@code chat_template}, then {@code chat_template.jinja},
     * then a GGUF (the model itself or one beside it), then a SameDiff artifact ({@code .sdz}/
     * {@code .sdnb}) with embedded {@code tokenizer.chat_template} metadata.
     */
    public static Path templateSource(Path location) {
        if (location == null) return null;
        Path directory = Files.isDirectory(location) ? location : location.toAbsolutePath().getParent();
        if (directory == null) return null;
        Path tokenizerConfig = directory.resolve("tokenizer_config.json");
        if (Files.isRegularFile(tokenizerConfig) && !readTokenizerConfigTemplate(tokenizerConfig).isBlank()) {
            return tokenizerConfig;
        }
        Path jinja = directory.resolve("chat_template.jinja");
        if (Files.isRegularFile(jinja)) return jinja;
        if (Files.isRegularFile(location) && isGguf(location)) return location;
        Path gguf = findGgufInDirectory(directory);
        if (gguf != null) return gguf;
        Path sameDiff = SameDiffMetadataReader.resolveTargetFile(location);
        if (sameDiff != null && SameDiffMetadataReader.isSameDiffArtifact(sameDiff)
                && SameDiffMetadataReader.readChatTemplate(sameDiff).isPresent()) {
            return sameDiff;
        }
        return null;
    }

    /**
     * Read the raw Jinja chat template declared beside or inside {@code location}
     * ({@code tokenizer_config.json}, {@code chat_template.jinja}, GGUF header, or SameDiff
     * metadata), or empty string when none is declared.
     */
    public static String readChatTemplate(Path location) {
        Path source = templateSource(location);
        return source == null ? "" : readTemplate(source);
    }

    /**
     * Context length declared in the model file itself (SameDiff {@code .sdz}/{@code .sdnb}
     * FlatGraph metadata or GGUF header) or sibling {@code config.json}, or 0 when unknown.
     */
    public static int readContextLength(Path location) {
        if (location == null) return 0;
        if (Files.isRegularFile(location)) {
            if (SameDiffMetadataReader.isSameDiffArtifact(location)) {
                Optional<Integer> fromSd = SameDiffMetadataReader.readContextLength(location);
                if (fromSd.isPresent() && fromSd.get() > 0) {
                    return fromSd.get();
                }
            } else if (isGguf(location)) {
                Optional<Integer> fromGguf = GgufMetadataReader.readContextLength(location);
                if (fromGguf.isPresent() && fromGguf.get() > 0) {
                    return fromGguf.get();
                }
            }
        }
        Path directory = Files.isDirectory(location) ? location : location.toAbsolutePath().getParent();
        if (directory != null) {
            Path configJson = directory.resolve("config.json");
            if (Files.isRegularFile(configJson)) {
                int fromConfig = readContextLengthFromConfigJson(configJson);
                if (fromConfig > 0) return fromConfig;
            }
            Optional<Integer> fromDirSd = SameDiffMetadataReader.readContextLength(directory);
            if (fromDirSd.isPresent() && fromDirSd.get() > 0) {
                return fromDirSd.get();
            }
            Path gguf = findGgufInDirectory(directory);
            if (gguf != null) {
                Optional<Integer> fromGguf = GgufMetadataReader.readContextLength(gguf);
                if (fromGguf.isPresent() && fromGguf.get() > 0) {
                    return fromGguf.get();
                }
            }
        }
        return 0;
    }

    /**
     * Returns {@code Boolean.TRUE} when vision assets ({@code vision_config} in {@code config.json}
     * or an {@code mmproj} GGUF beside the model) are clearly present; {@code null} otherwise.
     */
    public static Boolean detectImageInputSupport(Path location) {
        if (location == null) return null;
        Path directory = Files.isDirectory(location) ? location : location.toAbsolutePath().getParent();
        if (directory == null || !Files.isDirectory(directory)) return null;
        Path configJson = directory.resolve("config.json");
        if (Files.isRegularFile(configJson)) {
            try {
                String content = Files.readString(configJson);
                if (Pattern.compile("\"vision_config\"\\s*:\\s*\\{").matcher(content).find()) {
                    return Boolean.TRUE;
                }
            } catch (IOException ignored) {
                // Unknown
            }
        }
        try (Stream<Path> entries = Files.list(directory)) {
            boolean hasMmproj = entries.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString().toLowerCase(Locale.ROOT))
                    .anyMatch(name -> name.contains("mmproj") && name.endsWith(".gguf"));
            if (hasMmproj) return Boolean.TRUE;
        } catch (IOException ignored) {
            // Unknown
        }
        return null;
    }

    /**
     * Detects bundled NextN/MTP speculative predictor layer count from a GGUF header/tensors,
     * HuggingFace {@code config.json} ({@code mtp_num_hidden_layers} / {@code num_nextn_predict_layers}),
     * or {@code model.safetensors.index.json}. Returns {@code 0} when no MTP layers are detected.
     */
    public static int detectBundledMtpLayers(Path location) {
        if (location == null) return 0;
        if (Files.isRegularFile(location) && isGguf(location)) {
            int fromGguf = readMtpLayersFromGguf(location);
            if (fromGguf > 0) return fromGguf;
        }
        Path directory = Files.isDirectory(location) ? location : location.toAbsolutePath().getParent();
        if (directory == null || !Files.isDirectory(directory)) return 0;
        Path configJson = directory.resolve("config.json");
        if (Files.isRegularFile(configJson)) {
            try {
                int fromConfig = extractMtpLayersFromConfigJson(Files.readString(configJson));
                if (fromConfig > 0) return fromConfig;
            } catch (IOException ignored) {
                // Best effort
            }
        }
        Path gguf = findGgufInDirectory(directory);
        if (gguf != null) {
            int fromGguf = readMtpLayersFromGguf(gguf);
            if (fromGguf > 0) return fromGguf;
        }
        Path stIndex = directory.resolve("model.safetensors.index.json");
        if (Files.isRegularFile(stIndex)) {
            try {
                String indexContent = Files.readString(stIndex);
                if (indexContent.contains("\"mtp.") || indexContent.contains(".nextn.")
                        || indexContent.contains("\"model.mtp.")) {
                    return 1;
                }
            } catch (IOException ignored) {
                // Best effort
            }
        }
        return 0;
    }

    private static int readMtpLayersFromGguf(Path gguf) {
        Optional<GgufMetadataReader.GgufTypeInfo> infoOpt = GgufMetadataReader.inspect(gguf);
        if (infoOpt.isEmpty()) return 0;
        GgufMetadataReader.GgufTypeInfo info = infoOpt.get();
        if (info.nextnPredictLayers() != null && info.nextnPredictLayers() > 0) {
            return info.nextnPredictLayers();
        }
        return info.hasNextnTensors() ? 1 : 0;
    }

    static int extractMtpLayersFromConfigJson(String json) {
        if (json == null || json.isBlank()) return 0;
        int textConfigKey = findJsonKey(json, "text_config", 0);
        if (textConfigKey >= 0) {
            int colon = skipWhitespace(json, textConfigKey);
            if (colon < json.length() && json.charAt(colon) == ':') {
                int objStart = skipWhitespace(json, colon + 1);
                if (objStart < json.length() && json.charAt(objStart) == '{') {
                    int objEnd = findMatchingDelimiter(json, objStart, '{', '}');
                    if (objEnd > objStart) {
                        int nested = extractFirstSmallPositiveInt(json.substring(objStart, objEnd + 1), MTP_LAYER_CONFIG_KEYS);
                        if (nested > 0) return nested;
                    }
                }
            }
        }
        return extractFirstSmallPositiveInt(json, MTP_LAYER_CONFIG_KEYS);
    }

    private static int extractFirstSmallPositiveInt(String json, List<String> keys) {
        for (String key : keys) {
            Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*([0-9]{1,3})\\b").matcher(json);
            if (m.find()) {
                try {
                    int parsed = Integer.parseInt(m.group(1));
                    if (parsed > 0) return parsed;
                } catch (NumberFormatException ignored) {
                    // Try next key
                }
            }
        }
        return 0;
    }

    /** Parse thinking controls declared by one Jinja chat template string. */
    public static ThinkingControls parseChatTemplate(String template) {
        if (template == null || template.isBlank()) return ThinkingControls.NONE;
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
            if (levels.size() >= 2) {
                efforts = List.copyOf(levels);
            } else if (effortDefault != null
                    && STANDARD_EFFORT_LEVELS.contains(effortDefault.toLowerCase(Locale.ROOT))) {
                // Templates like gpt-oss interpolate reasoning_effort directly with a standard
                // default (e.g. reasoning_effort | default('medium')) without explicit == branches.
                Set<String> standard = new LinkedHashSet<>(STANDARD_EFFORT_LEVELS);
                standard.addAll(levels);
                efforts = List.copyOf(standard);
            }
        }
        if (toggle == null && efforts.isEmpty()) return ThinkingControls.NONE;

        Boolean toggleDefault = toggle == null ? null : toggleDefault(jinja, toggle);
        String defaultValue = "";
        if (Boolean.FALSE.equals(toggleDefault)) {
            defaultValue = DISABLED;
        } else if (!efforts.isEmpty()) {
            defaultValue = effortDefault == null ? "" : effortDefault;
        } else if (Boolean.TRUE.equals(toggleDefault)) {
            defaultValue = ENABLED;
        }
        return new ThinkingControls(toggle, efforts.isEmpty() ? null : EFFORT_ARGUMENT, efforts, defaultValue);
    }

    public static void clearCacheForTests() {
        TEMPLATE_CACHE.clear();
    }

    private static String readTemplate(Path source) {
        String name = source.getFileName().toString();
        if ("tokenizer_config.json".equals(name)) return readTokenizerConfigTemplate(source);
        if (isGguf(source)) return GgufMetadataReader.readString(source, GGUF_CHAT_TEMPLATE_KEY).orElse("");
        if (SameDiffMetadataReader.isSameDiffArtifact(source)) {
            return SameDiffMetadataReader.readChatTemplate(source).orElse("");
        }
        try {
            return Files.readString(source);
        } catch (IOException unreadable) {
            return "";
        }
    }

    /**
     * Pure-JDK extractor for {@code "chat_template"} in {@code tokenizer_config.json}, supporting
     * both string values and the named-list form (preferring {@code "name": "default"}).
     */
    static String readTokenizerConfigTemplate(Path tokenizerConfig) {
        try {
            String json = Files.readString(tokenizerConfig);
            return extractChatTemplateFromJson(json);
        } catch (IOException unreadable) {
            return "";
        }
    }

    static String extractChatTemplateFromJson(String json) {
        if (json == null || json.isBlank()) return "";
        int keyPos = findJsonKey(json, "chat_template", 0);
        if (keyPos < 0) return "";
        int colon = skipWhitespace(json, keyPos);
        if (colon >= json.length() || json.charAt(colon) != ':') return "";
        int valStart = skipWhitespace(json, colon + 1);
        if (valStart >= json.length()) return "";
        char c = json.charAt(valStart);
        if (c == '"') {
            String[] parsed = readJsonString(json, valStart);
            return parsed == null ? "" : parsed[0];
        }
        if (c == '[') {
            // Array of { "name": "...", "template": "..." } objects.
            int arrayEnd = findMatchingDelimiter(json, valStart, '[', ']');
            if (arrayEnd < 0) return "";
            String arrayBody = json.substring(valStart + 1, arrayEnd);
            String first = "";
            int pos = 0;
            while (pos < arrayBody.length()) {
                int objStart = arrayBody.indexOf('{', pos);
                if (objStart < 0) break;
                int objEnd = findMatchingDelimiter(arrayBody, objStart, '{', '}');
                if (objEnd < 0) break;
                String obj = arrayBody.substring(objStart, objEnd + 1);
                String name = extractStringProperty(obj, "name");
                String tmpl = extractStringProperty(obj, "template");
                if ("default".equals(name) && !tmpl.isBlank()) return tmpl;
                if (first.isEmpty() && !tmpl.isBlank()) first = tmpl;
                pos = objEnd + 1;
            }
            return first;
        }
        return "";
    }

    static int readContextLengthFromConfigJson(Path configJson) {
        try {
            String json = Files.readString(configJson);
            return extractContextLengthFromConfigJson(json);
        } catch (IOException unreadable) {
            return 0;
        }
    }

    static int extractContextLengthFromConfigJson(String json) {
        if (json == null || json.isBlank()) return 0;
        // Prefer nested text_config if present (VLMs like Gemma 4 / Qwen-VL), else top-level keys.
        int textConfigKey = findJsonKey(json, "text_config", 0);
        if (textConfigKey >= 0) {
            int colon = skipWhitespace(json, textConfigKey);
            if (colon < json.length() && json.charAt(colon) == ':') {
                int objStart = skipWhitespace(json, colon + 1);
                if (objStart < json.length() && json.charAt(objStart) == '{') {
                    int objEnd = findMatchingDelimiter(json, objStart, '{', '}');
                    if (objEnd > objStart) {
                        int nested = extractFirstPositiveInt(json.substring(objStart, objEnd + 1), CONTEXT_CONFIG_KEYS);
                        if (nested > 0) return nested;
                    }
                }
            }
        }
        return extractFirstPositiveInt(json, CONTEXT_CONFIG_KEYS);
    }

    private static int extractFirstPositiveInt(String json, List<String> keys) {
        for (String key : keys) {
            Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*([0-9]{2,9})\\b").matcher(json);
            if (m.find()) {
                try {
                    int parsed = Integer.parseInt(m.group(1));
                    if (parsed > 0) return parsed;
                } catch (NumberFormatException ignored) {
                    // Try next key
                }
            }
        }
        return 0;
    }

    private static String extractStringProperty(String jsonObject, String key) {
        int afterKey = findJsonKey(jsonObject, key, 0);
        if (afterKey < 0) return "";
        int colon = skipWhitespace(jsonObject, afterKey);
        if (colon >= jsonObject.length() || jsonObject.charAt(colon) != ':') return "";
        int valStart = skipWhitespace(jsonObject, colon + 1);
        if (valStart >= jsonObject.length() || jsonObject.charAt(valStart) != '"') return "";
        String[] parsed = readJsonString(jsonObject, valStart);
        return parsed == null ? "" : parsed[0];
    }

    private static int findJsonKey(String json, String key, int fromIndex) {
        String quoted = "\"" + key + "\"";
        int idx = fromIndex;
        while (idx < json.length()) {
            char c = json.charAt(idx);
            if (c == '"') {
                String[] str = readJsonString(json, idx);
                if (str == null) return -1;
                int end = Integer.parseInt(str[1]);
                if (key.equals(str[0])) {
                    int next = skipWhitespace(json, end);
                    if (next < json.length() && json.charAt(next) == ':') {
                        return end;
                    }
                }
                idx = end;
            } else {
                idx++;
            }
        }
        return -1;
    }

    private static int findMatchingDelimiter(String s, int openIdx, char open, char close) {
        int depth = 0;
        boolean inString = false;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
            } else if (c == '"') {
                inString = true;
            } else if (c == open) {
                depth++;
            } else if (c == close) {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private static int skipWhitespace(String s, int idx) {
        while (idx < s.length() && Character.isWhitespace(s.charAt(idx))) idx++;
        return idx;
    }

    /** Returns { decodedString, String.valueOf(nextIndexAfterClosingQuote) } or null. */
    private static String[] readJsonString(String s, int quoteIdx) {
        if (quoteIdx >= s.length() || s.charAt(quoteIdx) != '"') return null;
        StringBuilder out = new StringBuilder();
        int i = quoteIdx + 1;
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') {
                return new String[]{out.toString(), Integer.toString(i)};
            }
            if (c == '\\') {
                if (i >= s.length()) return null;
                char esc = s.charAt(i++);
                switch (esc) {
                    case '"' -> out.append('"');
                    case '\\' -> out.append('\\');
                    case '/' -> out.append('/');
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'u' -> {
                        if (i + 4 > s.length()) return null;
                        String hex = s.substring(i, i + 4);
                        out.append((char) Integer.parseInt(hex, 16));
                        i += 4;
                    }
                    default -> out.append(esc);
                }
            } else {
                out.append(c);
            }
        }
        return null;
    }

    /** True when the template guards {@code name} as an argument the caller may pass. */
    private static boolean isCallerArgument(String jinja, String name) {
        String variable = variable(name);
        return Pattern.compile(variable + "\\s+is\\s+(not\\s+)?defined\\b").matcher(jinja).find()
                || Pattern.compile(variable + "\\s*\\|\\s*default\\b").matcher(jinja).find();
    }

    /** Local template variables assigned directly from caller argument {@code name}. */
    private static List<String> derivedVariables(String jinja, String name) {
        Set<String> names = new LinkedHashSet<>();
        names.add(name);
        Matcher alias = Pattern.compile("\\bset\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*" + variable(name))
                .matcher(jinja);
        while (alias.find()) {
            names.add(alias.group(1));
        }
        return List.copyOf(names);
    }

    /** Literal level strings the template compares {@code name} (or its aliases) against, in template order. */
    private static List<String> comparedLevels(String jinja, String name) {
        List<String> targets = derivedVariables(jinja, name);
        Set<String> enumLevels = new LinkedHashSet<>();
        for (String target : targets) {
            String variable = variable(target);
            Matcher membership = Pattern.compile(variable + "\\s+(?:not\\s+)?in\\s*[\\[(]([^\\])]+)[\\])]").matcher(jinja);
            while (membership.find()) {
                Matcher item = Pattern.compile("(['\"])" + LEVEL + "\\1").matcher(membership.group(1));
                while (item.find()) enumLevels.add(item.group(2));
            }
            // Handle dict-map lookup tables such as Muse Glimmer's:
            // set reasoning_effort_map = {'low': 8, 'medium': 32, 'high': 256, 'xhigh': 512}
            // if reasoning_effort in reasoning_effort_map
            Matcher mapMembership = Pattern.compile(variable + "\\s+(?:not\\s+)?in\\s+([A-Za-z_][A-Za-z0-9_]*)").matcher(jinja);
            while (mapMembership.find()) {
                String mapName = mapMembership.group(1);
                Matcher mapDef = Pattern.compile("\\bset\\s+" + Pattern.quote(mapName) + "\\s*=\\s*\\{([^}]+)}")
                        .matcher(jinja);
                while (mapDef.find()) {
                    Matcher key = Pattern.compile("(['\"])" + LEVEL + "\\1\\s*:").matcher(mapDef.group(1));
                    while (key.find()) enumLevels.add(key.group(2));
                }
            }
        }
        if (enumLevels.size() >= 2) {
            return List.copyOf(enumLevels);
        }
        Set<String> levels = new LinkedHashSet<>(enumLevels);
        for (String target : targets) {
            String variable = variable(target);
            Matcher equal = Pattern.compile(variable + "\\s*(?:==|!=)\\s*(['\"])" + LEVEL + "\\1").matcher(jinja);
            while (equal.find()) levels.add(equal.group(2));
        }
        return List.copyOf(levels);
    }

    /** The literal level the template falls back to when the caller passes none, or null. */
    private static String stringDefault(String jinja, String name) {
        String variable = variable(name);
        List<Pattern> patterns = List.of(
                Pattern.compile(variable + "\\s*\\|\\s*default\\(\\s*(['\"])" + LEVEL + "\\1"),
                Pattern.compile(variable + "\\s+if\\s+" + name + "\\s+is\\s+not\\s+none\\s+else\\s*(['\"])" + LEVEL + "\\1"),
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

    private static String variable(String name) {
        return "(?<![\\w.])" + Pattern.quote(name) + "\\b";
    }

    private static Boolean parseBoolean(Object value) {
        if (value instanceof Boolean b) return b;
        if (value instanceof String s) {
            if ("true".equalsIgnoreCase(s.trim())) return Boolean.TRUE;
            if ("false".equalsIgnoreCase(s.trim())) return Boolean.FALSE;
        }
        return null;
    }

    private static Path findGgufInDirectory(Path directory) {
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.filter(Files::isRegularFile)
                    .filter(LocalModelMetadata::isGguf)
                    .filter(p -> !p.getFileName().toString().toLowerCase(Locale.ROOT).contains("mmproj"))
                    .sorted()
                    .findFirst()
                    .orElse(null);
        } catch (IOException unreadable) {
            return null;
        }
    }

    private static boolean isGguf(Path path) {
        return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".gguf");
    }
}
