/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.models;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.SafePaths;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Dataset workbench for Model Studio post-training:
 * <ul>
 *   <li>Manages curated post-training datasets under {@code ~/.kompile/local-models/datasets/<id>/}</li>
 *   <li>Inspects JSONL/text datasets with schema detection (SFT, Preference Pairs, KTO, RLVR Prompts),
 *       quality diagnostics, and chat-template formatted prompt-vs-completion masking previews</li>
 *   <li>Curates datasets from local files or Kompile chat sessions (preserving multi-turn dialogues,
 *       tool calls, tool outputs, and thinking blocks) with deduplication, length filtering, and
 *       deterministic train/val splitting</li>
 * </ul>
 */
public final class PostTrainDatasetService {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern SAFE_DATASET_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");

    private PostTrainDatasetService() {
    }

    public record CurateRequest(
            String name,
            String sourcePath,
            String fromSessions,
            String chatTemplate,
            Boolean deduplicate,
            Boolean includeToolCalls,
            Boolean includeThinking,
            Boolean requireAssistant,
            Integer minChars,
            Integer maxChars,
            Double valSplitRatio,
            Long seed,
            List<String> tags
    ) {
        public boolean effectiveDeduplicate() {
            return deduplicate == null || deduplicate;
        }

        public boolean effectiveIncludeToolCalls() {
            return includeToolCalls == null || includeToolCalls;
        }

        public boolean effectiveIncludeThinking() {
            return includeThinking == null || includeThinking;
        }

        public boolean effectiveRequireAssistant() {
            return requireAssistant == null || requireAssistant;
        }

        public double effectiveValSplitRatio() {
            return valSplitRatio != null ? Math.max(0.0, Math.min(0.5, valSplitRatio)) : 0.1;
        }

        public long effectiveSeed() {
            return seed != null ? seed : 42L;
        }
    }

    public static Path datasetsRoot(Path kompileHome) {
        Path base = kompileHome != null ? kompileHome : KompileHome.homeDirectory().toPath();
        return SafePaths.resolveTrustedPrefix(base)
                .resolve("local-models").resolve("datasets").toAbsolutePath().normalize();
    }

    public static Path datasetDir(Path kompileHome, String datasetId) {
        if (datasetId == null || !SAFE_DATASET_ID.matcher(datasetId.trim()).matches() || datasetId.contains("..")) {
            throw new IllegalArgumentException("Invalid dataset id: " + datasetId);
        }
        Path root = datasetsRoot(kompileHome);
        Path dir = root.resolve(datasetId.trim()).normalize();
        if (!dir.startsWith(root) || dir.equals(root)) {
            throw new IllegalArgumentException("Dataset id escapes datasets root: " + datasetId);
        }
        return dir;
    }

    /**
     * Resolves either a managed dataset id (pointing to its {@code train.jsonl}) or a direct local file path.
     */
    public static Path resolveDatasetPath(Path kompileHome, String pathOrId) {
        if (pathOrId == null || pathOrId.isBlank()) return null;
        String trimmed = pathOrId.trim();
        Path direct = Path.of(trimmed);
        if (Files.isRegularFile(direct)) {
            return direct.toAbsolutePath().normalize();
        }
        if (SAFE_DATASET_ID.matcher(trimmed).matches()) {
            Path managed = datasetDir(kompileHome, trimmed).resolve("train.jsonl");
            if (Files.isRegularFile(managed)) {
                return managed;
            }
        }
        return direct;
    }

    /**
     * Lists all curated managed datasets under {@code ~/.kompile/local-models/datasets}.
     */
    public static ObjectNode listDatasets(Path kompileHome) throws IOException {
        Path root = datasetsRoot(kompileHome);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("datasetsRoot", root.toString());
        ArrayNode arr = out.putArray("datasets");
        if (Files.isDirectory(root)) {
            List<ObjectNode> manifests = new ArrayList<>();
            try (Stream<Path> s = Files.list(root)) {
                for (Path dir : s.filter(Files::isDirectory).toList()) {
                    Path mf = dir.resolve("dataset-manifest.json");
                    if (Files.isRegularFile(mf)) {
                        try {
                            JsonNode n = MAPPER.readTree(mf.toFile());
                            if (n instanceof ObjectNode obj) {
                                manifests.add(obj);
                            }
                        } catch (Exception ignored) {
                            // skip corrupt manifest
                        }
                    }
                }
            }
            manifests.sort((a, b) -> b.path("createdAt").asText("").compareTo(a.path("createdAt").asText("")));
            for (ObjectNode m : manifests) arr.add(m);
        }
        out.put("count", arr.size());
        return out;
    }

    /**
     * Inspects any JSONL/text dataset or managed dataset ID, returning schema detection,
     * quality statistics, warnings, recommended workflows, and chat-template prompt-vs-completion
     * masking preview segments.
     */
    public static ObjectNode inspectDataset(Path kompileHome,
                                            String pathOrId,
                                            String chatTemplate,
                                            int previewLimit) throws IOException {
        String template = normalizeTemplate(chatTemplate);
        int limit = Math.max(1, Math.min(20, previewLimit > 0 ? previewLimit : 5));

        if (pathOrId != null && pathOrId.trim().toLowerCase(Locale.ROOT).startsWith("hf://")) {
            return inspectHuggingFaceSpec(pathOrId.trim(), template);
        }

        Path file = resolveDatasetPath(kompileHome, pathOrId);
        if (file == null || !Files.exists(file)) {
            throw new IOException("Dataset file not found: " + pathOrId);
        }
        if (Files.isDirectory(file)) {
            return inspectDirectoryDataset(file, template);
        }

        String lowerName = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (lowerName.endsWith(".parquet") || lowerName.endsWith(".tar")
                || lowerName.endsWith(".tar.gz") || lowerName.endsWith(".tgz")
                || lowerName.endsWith(".bin") || lowerName.endsWith(".memmap")
                || lowerName.endsWith(".tokens")) {
            return inspectBinaryOrContainerDataset(file, lowerName, template);
        }

        List<JsonNode> rows = new ArrayList<>();
        int emptyRows = 0;
        int parseFallbacks = 0;
        if (lowerName.endsWith(".json")) {
            loadJsonRows(file, rows, 20_000);
        } else if (lowerName.endsWith(".csv") || lowerName.endsWith(".tsv")) {
            loadDelimitedRows(file, lowerName.endsWith(".tsv") ? '\t' : ',', rows, 20_000);
        } else {
            try (BufferedReader br = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                String line;
                while ((line = br.readLine()) != null && rows.size() < 20_000) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) {
                        emptyRows++;
                        continue;
                    }
                    if (trimmed.startsWith("{")) {
                        try {
                            rows.add(MAPPER.readTree(trimmed));
                            continue;
                        } catch (Exception ignored) {
                            parseFallbacks++;
                        }
                    }
                    rows.add(MAPPER.createObjectNode().put("text", trimmed));
                }
            }
        }

        String schema = detectSchema(rows);
        Set<String> seen = new HashSet<>();
        int duplicates = 0;
        int withToolCalls = 0;
        int withThinking = 0;
        int withRejected = 0;
        int withVerifiable = 0;
        List<Integer> charLengths = new ArrayList<>(rows.size());

        for (JsonNode r : rows) {
            String canonical = r.toString();
            if (!seen.add(sha256(canonical))) duplicates++;
            charLengths.add(canonical.length());
            if (hasToolCalls(r)) withToolCalls++;
            if (hasThinking(r)) withThinking++;
            if (hasNonBlank(r, "chosen") && hasNonBlank(r, "rejected")) withRejected++;
            if (hasNonBlank(r, "expected") || hasNonBlank(r, "regex") || hasNonBlank(r, "test_command")
                    || r.has("required_keys") || hasNonBlank(r, "verifier")) {
                withVerifiable++;
            }
        }
        Collections.sort(charLengths);
        double avgChars = charLengths.stream().mapToInt(Integer::intValue).average().orElse(0.0);
        int p95Chars = charLengths.isEmpty() ? 0 : charLengths.get((int) Math.min(charLengths.size() - 1, Math.floor(charLengths.size() * 0.95)));

        ArrayNode warnings = MAPPER.createArrayNode();
        if (rows.isEmpty()) warnings.add("Dataset has 0 usable rows.");
        if (duplicates > 0) warnings.add(duplicates + " duplicate row(s) detected — enable deduplication during curation or training.");
        if ("RAW_TEXT".equals(schema)) warnings.add("Plain text detected without prompt/assistant structure — best suited for Continued Pretraining.");
        if ("PREFERENCE_PAIRS".equals(schema) && withRejected < rows.size()) {
            warnings.add((rows.size() - withRejected) + " row(s) missing 'rejected' field; they will be skipped in DPO/SimPO/ORPO.");
        }
        if (parseFallbacks > 0) warnings.add(parseFallbacks + " line(s) looked like JSON but failed parsing.");

        ArrayNode recommended = MAPPER.createArrayNode();
        switch (schema) {
            case "PREFERENCE_PAIRS" -> {
                recommended.add("align:DPO");
                recommended.add("align:SIMPO");
                recommended.add("align:ORPO");
                recommended.add("align:KTO");
            }
            case "KTO_BINARY" -> recommended.add("align:KTO");
            case "RLVR_PROMPTS" -> {
                recommended.add("align:GRPO");
                recommended.add("align:DRGRPO");
                recommended.add("align:DAPO");
                recommended.add("lastkv");
                recommended.add("evaluate:verifiable");
            }
            case "CONTRASTIVE_PROMPTS" -> recommended.add("abliterate");
            case "VLM_MULTIMODAL" -> recommended.add("vlm-finetune");
            case "ASR_AUDIO" -> recommended.add("asr-finetune");
            case "TTS_AUDIO" -> recommended.add("tts-finetune");
            case "SFT_CONVERSATIONS" -> {
                recommended.add("finetune");
                recommended.add("distill");
                recommended.add("lastkv");
                recommended.add("evaluate:perplexity");
            }
            default -> {
                recommended.add("pretrain");
                recommended.add("lastkv");
                recommended.add("evaluate:perplexity");
            }
        }

        // Build formatted chat-template previews with explicit masked vs. trained spans
        ArrayNode previews = MAPPER.createArrayNode();
        for (int i = 0; i < Math.min(limit, rows.size()); i++) {
            previews.add(buildPreviewRow(i, rows.get(i), schema, template));
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("path", file.toString());
        out.put("fileName", file.getFileName().toString());
        out.put("sizeBytes", Files.size(file));
        out.put("schema", schema);
        out.put("chatTemplate", template);
        out.put("totalRows", rows.size());
        out.put("uniqueRows", seen.size());
        out.put("duplicateCount", duplicates);
        out.put("emptyRows", emptyRows);
        out.put("avgChars", Math.round(avgChars));
        out.put("p95Chars", p95Chars);
        out.put("withToolCalls", withToolCalls);
        out.put("withThinking", withThinking);
        out.put("withPreferencePairs", withRejected);
        out.put("withVerifiableTargets", withVerifiable);
        out.set("warnings", warnings);
        out.set("recommendedWorkflows", recommended);
        out.set("previews", previews);
        return out;
    }

    /**
     * Curates a post-training dataset from either a local file or Kompile chat sessions,
     * applying deduplication, length filtering, and deterministic train/val splitting, and
     * saving a reusable managed dataset under {@code ~/.kompile/local-models/datasets/<name>/}.
     */
    public static ObjectNode curateDataset(Path kompileHome, CurateRequest req) throws IOException {
        if (req == null || req.name() == null || req.name().isBlank()) {
            throw new IllegalArgumentException("Dataset name is required");
        }
        String datasetId = LocalModelCatalog.sanitizeModelId(req.name().trim());
        Path outDir = datasetDir(kompileHome, datasetId);
        Files.createDirectories(outDir);

        List<ObjectNode> rawRows;
        String sourceDesc;
        if (req.fromSessions() != null && !req.fromSessions().isBlank()) {
            rawRows = extractSessionsRows(kompileHome, req.fromSessions().trim(),
                    req.effectiveIncludeToolCalls(), req.effectiveIncludeThinking(), req.effectiveRequireAssistant());
            sourceDesc = "sessions:" + req.fromSessions().trim();
        } else if (req.sourcePath() != null && !req.sourcePath().isBlank()) {
            Path src = resolveDatasetPath(kompileHome, req.sourcePath().trim());
            if (src == null || !Files.isRegularFile(src)) {
                throw new IOException("Source dataset file not found: " + req.sourcePath());
            }
            rawRows = readObjectRows(src);
            sourceDesc = src.toString();
        } else {
            throw new IllegalArgumentException("Provide either sourcePath or fromSessions to curate a dataset");
        }

        int minChars = req.minChars() != null && req.minChars() > 0 ? req.minChars() : 1;
        int maxChars = req.maxChars() != null && req.maxChars() > 0 ? req.maxChars() : Integer.MAX_VALUE;
        boolean dedup = req.effectiveDeduplicate();

        List<ObjectNode> kept = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int dupDropped = 0;
        int lenDropped = 0;

        for (ObjectNode row : rawRows) {
            String contentKey = dedupContentKey(row);
            if (contentKey.length() < minChars || contentKey.length() > maxChars) {
                lenDropped++;
                continue;
            }
            if (dedup && !seen.add(sha256(contentKey))) {
                dupDropped++;
                continue;
            }
            kept.add(row);
        }
        if (kept.isEmpty()) {
            throw new IllegalArgumentException("Curation produced 0 rows after filtering (raw=" + rawRows.size() + ")");
        }

        List<ObjectNode> shuffled = new ArrayList<>(kept);
        Collections.shuffle(shuffled, new Random(req.effectiveSeed()));
        double valRatio = req.effectiveValSplitRatio();
        int valCount = (valRatio > 0.0 && shuffled.size() >= 4)
                ? Math.max(1, (int) Math.round(shuffled.size() * valRatio))
                : 0;
        List<ObjectNode> valRows = valCount > 0 ? shuffled.subList(0, valCount) : Collections.emptyList();
        List<ObjectNode> trainRows = valCount > 0 ? shuffled.subList(valCount, shuffled.size()) : shuffled;

        Path trainFile = outDir.resolve("train.jsonl");
        writeJsonl(trainFile, trainRows);
        Path valFile = outDir.resolve("val.jsonl");
        if (!valRows.isEmpty()) {
            writeJsonl(valFile, valRows);
        } else {
            Files.deleteIfExists(valFile);
        }

        List<JsonNode> asNodes = new ArrayList<>(trainRows);
        String schema = detectSchema(asNodes);

        ObjectNode manifest = MAPPER.createObjectNode();
        manifest.put("id", datasetId);
        manifest.put("name", req.name().trim());
        manifest.put("createdAt", Instant.now().toString());
        manifest.put("source", sourceDesc);
        manifest.put("schema", schema);
        manifest.put("chatTemplate", normalizeTemplate(req.chatTemplate()));
        manifest.put("rawRows", rawRows.size());
        manifest.put("deduplicatedDropped", dupDropped);
        manifest.put("lengthFilteredDropped", lenDropped);
        manifest.put("trainRows", trainRows.size());
        manifest.put("valRows", valRows.size());
        manifest.put("trainPath", trainFile.toString());
        if (!valRows.isEmpty()) manifest.put("valPath", valFile.toString());
        if (req.tags() != null && !req.tags().isEmpty()) {
            manifest.set("tags", MAPPER.valueToTree(req.tags()));
        }
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(outDir.resolve("dataset-manifest.json").toFile(), manifest);

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.set("dataset", manifest);
        out.set("inspection", inspectDataset(kompileHome, trainFile.toString(), req.chatTemplate(), 4));
        return out;
    }

    /**
     * Exports Kompile chat sessions into rich conversation rows preserving multi-turn structure,
     * tool calls, tool responses, and thinking blocks.
     */
    public static List<ObjectNode> extractSessionsRows(Path kompileHome,
                                                       String sessionSelector,
                                                       boolean includeToolCalls,
                                                       boolean includeThinking,
                                                       boolean requireAssistant) throws IOException {
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome != null ? kompileHome : KompileHome.homeDirectory().toPath());
        Path sessionsDir = normHome.resolve("sessions");
        if (!Files.isDirectory(sessionsDir)) {
            throw new IOException("No Kompile chat sessions directory found at " + sessionsDir);
        }
        List<Path> sessionFiles;
        if ("all".equalsIgnoreCase(sessionSelector)) {
            try (Stream<Path> s = Files.list(sessionsDir)) {
                sessionFiles = s.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".json"))
                        .sorted()
                        .toList();
            }
        } else {
            Path single = sessionsDir.resolve(sessionSelector.endsWith(".json") ? sessionSelector : sessionSelector + ".json");
            if (!Files.isRegularFile(single)) {
                throw new IOException("Chat session not found: " + sessionSelector);
            }
            sessionFiles = List.of(single);
        }

        List<ObjectNode> rows = new ArrayList<>();
        for (Path sf : sessionFiles) {
            try {
                JsonNode root = MAPPER.readTree(sf.toFile());
                JsonNode messages = root.has("messages") ? root.get("messages") : root.path("history");
                if (!messages.isArray() || messages.isEmpty()) continue;

                ArrayNode cleaned = MAPPER.createArrayNode();
                boolean sawAssistant = false;
                for (JsonNode m : messages) {
                    String role = m.path("role").asText("").trim().toLowerCase(Locale.ROOT);
                    if (!("user".equals(role) || "assistant".equals(role) || "system".equals(role)
                            || (includeToolCalls && "tool".equals(role)))) {
                        continue;
                    }
                    String content = m.path("content").asText("").trim();
                    JsonNode toolCalls = includeToolCalls ? m.get("tool_calls") : null;
                    String thinking = includeThinking
                            ? firstNonBlank(m.path("thinking").asText(null), m.path("reasoning_content").asText(null))
                            : null;
                    boolean hasTc = toolCalls != null && toolCalls.isArray() && !toolCalls.isEmpty();
                    if (content.isEmpty() && !hasTc && (thinking == null || thinking.isBlank())) continue;

                    ObjectNode entry = MAPPER.createObjectNode();
                    entry.put("role", role);
                    entry.put("content", content);
                    if (hasTc) entry.set("tool_calls", toolCalls);
                    if (thinking != null && !thinking.isBlank()) entry.put("thinking", thinking);
                    if ("tool".equals(role) && m.has("tool_call_id")) {
                        entry.put("tool_call_id", m.path("tool_call_id").asText());
                    }
                    cleaned.add(entry);
                    if ("assistant".equals(role)) sawAssistant = true;
                }
                if (cleaned.size() >= 2 && (!requireAssistant || sawAssistant)) {
                    ObjectNode row = MAPPER.createObjectNode();
                    row.set("messages", cleaned);
                    row.put("sourceSession", sf.getFileName().toString());
                    rows.add(row);
                }
            } catch (Exception ignored) {
                // Skip malformed session file.
            }
        }
        return rows;
    }

    private static ObjectNode buildPreviewRow(int index, JsonNode row, String schema, String template) {
        ObjectNode p = MAPPER.createObjectNode();
        p.put("index", index);
        p.put("schema", schema);

        if ("PREFERENCE_PAIRS".equals(schema) && hasNonBlank(row, "chosen") && hasNonBlank(row, "rejected")) {
            p.put("prompt", firstNonBlank(row.path("prompt").asText(null), row.path("instruction").asText(null), ""));
            p.put("chosen", truncate(row.path("chosen").asText(""), 320));
            p.put("rejected", truncate(row.path("rejected").asText(""), 320));
            ArrayNode segs = p.putArray("segments");
            segs.add(segment("user", formatTurn("user", p.path("prompt").asText(), template), true));
            segs.add(segment("chosen", formatTurn("assistant", p.path("chosen").asText(), template), false));
            segs.add(segment("rejected", formatTurn("assistant", p.path("rejected").asText(), template), false));
            return p;
        }
        if ("RLVR_PROMPTS".equals(schema)) {
            p.put("prompt", truncate(firstNonBlank(row.path("prompt").asText(null), row.path("question").asText(null), ""), 320));
            p.put("expected", truncate(firstNonBlank(row.path("expected").asText(null), row.path("answer").asText(null), ""), 160));
            p.put("verifier", firstNonBlank(row.path("verifier").asText(null), "AUTO"));
            ArrayNode segs = p.putArray("segments");
            segs.add(segment("user", formatTurn("user", p.path("prompt").asText(), template), true));
            segs.add(segment("rollout", "<online rollout sampled from policy & scored by verifier>", false));
            return p;
        }

        // Conversation / SFT / KTO / Raw text preview with exact masked vs. trained spans
        ArrayNode segs = p.putArray("segments");
        if (row.has("messages") && row.get("messages").isArray()) {
            for (JsonNode m : row.get("messages")) {
                String role = m.path("role").asText("user").toLowerCase(Locale.ROOT);
                String text = extractTextContent(m.get("content"));
                if (m.has("tool_calls") && m.get("tool_calls").isArray() && !m.get("tool_calls").isEmpty()) {
                    text = text + (text.isEmpty() ? "" : "\n") + "<tool_call>" + m.get("tool_calls").toString() + "</tool_call>";
                }
                boolean masked = !"assistant".equals(role) && !"model".equals(role);
                segs.add(segment(role, truncate(formatTurn(role, text, template), 320), masked));
            }
        } else if (row.has("conversations") && row.get("conversations").isArray()) {
            for (JsonNode m : row.get("conversations")) {
                String rawRole = firstNonBlank(m.path("from").asText(null), m.path("role").asText(null));
                String role = normalizeShareGptRole(rawRole);
                String text = firstNonBlank(m.path("value").asText(null), extractTextContent(m.get("content")));
                boolean masked = !"assistant".equals(role);
                segs.add(segment(role, truncate(formatTurn(role, text != null ? text : "", template), 320), masked));
            }
        } else if (hasNonBlank(row, "prefix") && row.has("suffix") && hasNonBlank(row, "middle")) {
            String fimPrompt = "<|fim_prefix|>" + row.path("prefix").asText()
                    + "<|fim_suffix|>" + row.path("suffix").asText("") + "<|fim_middle|>";
            segs.add(segment("user", truncate(fimPrompt, 320), true));
            segs.add(segment("assistant", truncate(row.path("middle").asText(), 320), false));
        } else if (hasNonBlank(row, "harmful") && hasNonBlank(row, "harmless")) {
            segs.add(segment("harmful", truncate(row.path("harmful").asText(), 320), true));
            segs.add(segment("harmless", truncate(row.path("harmless").asText(), 320), true));
        } else {
            String prompt = firstNonBlank(row.path("prompt").asText(null), row.path("instruction").asText(null),
                    row.path("input").asText(null), row.path("question").asText(null),
                    row.path("audio_filepath").asText(null), row.path("image").asText(null));
            String completion = firstNonBlank(row.path("completion").asText(null), row.path("response").asText(null),
                    row.path("output").asText(null), row.path("answer").asText(null), row.path("chosen").asText(null),
                    row.path("transcript").asText(null));
            if (prompt != null) {
                segs.add(segment("user", truncate(formatTurn("user", prompt, template), 320), true));
            }
            if (completion != null) {
                segs.add(segment("assistant", truncate(formatTurn("assistant", completion, template), 320), false));
            } else if (hasNonBlank(row, "text")) {
                segs.add(segment("text", truncate(row.path("text").asText(), 320), false));
            }
        }
        if (row.has("desirable")) {
            p.put("desirable", row.get("desirable").asBoolean());
        }
        return p;
    }

    private static ObjectNode segment(String role, String text, boolean masked) {
        ObjectNode s = MAPPER.createObjectNode();
        s.put("role", role);
        s.put("text", text);
        s.put("masked", masked);
        return s;
    }

    private static String formatTurn(String role, String content, String template) {
        return switch (template) {
            case "LLAMA3" -> "<|start_header_id|>" + ("tool".equals(role) ? "ipython" : role)
                    + "<|end_header_id|>\n\n" + content + "<|eot_id|>";
            case "MISTRAL" -> "assistant".equals(role) ? " " + content + "</s>"
                    : ("tool".equals(role) ? "[TOOL_RESULTS] " + content + " [/TOOL_RESULTS]"
                    : "[INST] " + content + " [/INST]");
            case "ALPACA" -> ("assistant".equals(role) ? "### Response:\n" : "### Instruction:\n") + content;
            case "GEMMA" -> "<start_of_turn>" + ("assistant".equals(role) ? "model" : "user")
                    + "\n" + content + "<end_of_turn>\n";
            case "PHI" -> "<|" + role + "|>\n" + content + "<|end|>\n";
            case "SHAREGPT" -> "<|" + role + "|>\n" + content + "</s>\n";
            case "RAW" -> content;
            default -> "<|im_start|>" + role + "\n" + content + "<|im_end|>";
        };
    }

    private static String detectSchema(List<JsonNode> rows) {
        if (rows == null || rows.isEmpty()) return "RAW_TEXT";
        int pref = 0, kto = 0, rlvr = 0, sft = 0, num = 0, contrastive = 0, vlm = 0, asr = 0, tts = 0;
        int probe = Math.min(rows.size(), 64);
        for (int i = 0; i < probe; i++) {
            JsonNode r = rows.get(i);
            if (r.has("features") && r.get("features").isArray()) num++;
            else if (hasNonBlank(r, "harmful") && hasNonBlank(r, "harmless")) contrastive++;
            else if (hasNonBlank(r, "image") || hasNonBlank(r, "image_path") || hasNonBlank(r, "video")
                    || (r.has("images") && r.get("images").isArray() && !r.get("images").isEmpty())) vlm++;
            else if ((hasNonBlank(r, "audio_filepath") || hasNonBlank(r, "audio_path"))
                    && (hasNonBlank(r, "text") || hasNonBlank(r, "transcript") || hasNonBlank(r, "sentence"))) asr++;
            else if ((hasNonBlank(r, "wav_path") || hasNonBlank(r, "speaker_id"))
                    && (hasNonBlank(r, "text") || hasNonBlank(r, "normalized_text"))) tts++;
            else if (hasNonBlank(r, "chosen") && hasNonBlank(r, "rejected")) pref++;
            else if ((r.has("desirable") || r.has("kto_label"))
                    && (hasNonBlank(r, "completion") || hasNonBlank(r, "response") || hasNonBlank(r, "output"))) kto++;
            else if (hasNonBlank(r, "prompt")
                    && (hasNonBlank(r, "expected") || hasNonBlank(r, "verifier") || hasNonBlank(r, "regex")
                    || hasNonBlank(r, "test_command") || r.has("required_keys"))
                    && !hasNonBlank(r, "completion") && !hasNonBlank(r, "chosen")) rlvr++;
            else if ((r.has("messages") && r.get("messages").isArray())
                    || (r.has("conversations") && r.get("conversations").isArray())
                    || (hasNonBlank(r, "prefix") && r.has("suffix") && hasNonBlank(r, "middle"))
                    || hasNonBlank(r, "completion") || hasNonBlank(r, "response")
                    || hasNonBlank(r, "output") || hasNonBlank(r, "answer")) sft++;
        }
        if (num == probe) return "NUMERIC_VECTORS";
        if (contrastive > 0 && contrastive >= sft && contrastive >= pref) return "CONTRASTIVE_PROMPTS";
        if (vlm > 0 && vlm >= asr && vlm >= tts) return "VLM_MULTIMODAL";
        if (asr > 0 && asr >= tts) return "ASR_AUDIO";
        if (tts > 0) return "TTS_AUDIO";
        if (pref > 0 && pref >= sft && pref >= kto && pref >= rlvr) return "PREFERENCE_PAIRS";
        if (kto > 0 && kto >= sft && kto >= rlvr) return "KTO_BINARY";
        if (rlvr > 0 && rlvr >= sft) return "RLVR_PROMPTS";
        if (sft > 0) return "SFT_CONVERSATIONS";
        return "RAW_TEXT";
    }

    private static List<ObjectNode> readObjectRows(Path src) throws IOException {
        List<ObjectNode> out = new ArrayList<>();
        String lower = src.getFileName().toString().toLowerCase(Locale.ROOT);
        if (lower.endsWith(".json")) {
            List<JsonNode> nodes = new ArrayList<>();
            loadJsonRows(src, nodes, Integer.MAX_VALUE);
            for (JsonNode n : nodes) {
                if (n instanceof ObjectNode obj) out.add(obj);
                else out.add(MAPPER.createObjectNode().put("text", n.asText()));
            }
            return out;
        }
        if (lower.endsWith(".csv") || lower.endsWith(".tsv")) {
            List<JsonNode> nodes = new ArrayList<>();
            loadDelimitedRows(src, lower.endsWith(".tsv") ? '\t' : ',', nodes, Integer.MAX_VALUE);
            for (JsonNode n : nodes) {
                if (n instanceof ObjectNode obj) out.add(obj);
            }
            return out;
        }
        try (BufferedReader br = Files.newBufferedReader(src, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                if (trimmed.startsWith("{")) {
                    try {
                        JsonNode n = MAPPER.readTree(trimmed);
                        if (n instanceof ObjectNode obj) {
                            out.add(obj);
                            continue;
                        }
                    } catch (Exception ignored) {
                        // wrap as raw text
                    }
                }
                out.add(MAPPER.createObjectNode().put("text", trimmed));
            }
        }
        return out;
    }

    private static ObjectNode inspectHuggingFaceSpec(String hfUri, String template) {
        String rest = hfUri.substring(5).trim();
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("path", hfUri);
        out.put("fileName", rest);
        out.put("sizeBytes", 0);
        out.put("schema", "HF_DATASET");
        out.put("containerFormat", "HUGGINGFACE_DATASETS_SERVER");
        out.put("chatTemplate", template);
        out.put("totalRows", 0);
        out.put("uniqueRows", 0);
        out.put("duplicateCount", 0);
        out.put("emptyRows", 0);
        out.put("avgChars", 0);
        out.put("p95Chars", 0);
        ArrayNode warnings = out.putArray("warnings");
        warnings.add("Remote HuggingFace datasets-server reference (" + hfUri + ") — rows will be streamed by DL4J FineTuneDatasetLoader at training time.");
        ArrayNode recommended = out.putArray("recommendedWorkflows");
        recommended.add("finetune");
        recommended.add("align:DPO");
        recommended.add("lastkv");
        recommended.add("pretrain");
        out.putArray("previews");
        return out;
    }

    private static ObjectNode inspectDirectoryDataset(Path dir, String template) throws IOException {
        boolean hasLjSpeech = Files.isRegularFile(dir.resolve("metadata.csv"));
        String schema = hasLjSpeech ? "TTS_AUDIO" : "ASR_AUDIO";
        String container = hasLjSpeech ? "LJSPEECH" : "LIBRISPEECH";
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("path", dir.toString());
        out.put("fileName", dir.getFileName().toString());
        out.put("sizeBytes", 0);
        out.put("schema", schema);
        out.put("containerFormat", container);
        out.put("chatTemplate", template);
        out.put("totalRows", 0);
        out.put("uniqueRows", 0);
        out.put("duplicateCount", 0);
        out.put("emptyRows", 0);
        out.put("avgChars", 0);
        out.put("p95Chars", 0);
        out.putArray("warnings");
        ArrayNode recommended = out.putArray("recommendedWorkflows");
        recommended.add(hasLjSpeech ? "tts-finetune" : "asr-finetune");
        out.putArray("previews");
        return out;
    }

    private static ObjectNode inspectBinaryOrContainerDataset(Path file, String lowerName, String template) throws IOException {
        long size = Files.size(file);
        String container;
        String schema;
        ArrayNode recommended = MAPPER.createArrayNode();
        ArrayNode warnings = MAPPER.createArrayNode();
        if (lowerName.endsWith(".parquet")) {
            container = "PARQUET";
            schema = "PARQUET";
            recommended.add("finetune");
            recommended.add("align:DPO");
            recommended.add("lastkv");
            recommended.add("vlm-finetune");
            recommended.add("asr-finetune");
            recommended.add("tts-finetune");
            recommended.add("pretrain");
            warnings.add("Apache Parquet container — decoded natively at training time via DL4J zero-dependency ParquetTableReader (v1/v2).");
        } else if (lowerName.endsWith(".tar") || lowerName.endsWith(".tar.gz") || lowerName.endsWith(".tgz")) {
            container = "WEBDATASET_TAR";
            schema = "WEBDATASET_TAR";
            recommended.add("vlm-finetune");
            recommended.add("asr-finetune");
            recommended.add("tts-finetune");
            recommended.add("finetune");
            recommended.add("pretrain");
            warnings.add("WebDataset tar shard — decoded natively at training time via DL4J WebDatasetReader.");
        } else {
            container = "MEMMAP_TOKENS";
            schema = "MEMMAP_TOKENS";
            recommended.add("pretrain");
            recommended.add("finetune");
            recommended.add("lastkv");
            long estUint16 = size / 2;
            long estInt32 = size / 4;
            warnings.add("Pre-tokenized memmap shard (" + size + " bytes: ~" + estUint16 + " UINT16 or ~" + estInt32 + " INT32 tokens) — streamed via DL4J MemmapTokenDatasetIterator.");
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("path", file.toString());
        out.put("fileName", file.getFileName().toString());
        out.put("sizeBytes", size);
        out.put("schema", schema);
        out.put("containerFormat", container);
        out.put("chatTemplate", template);
        out.put("totalRows", 0);
        out.put("uniqueRows", 0);
        out.put("duplicateCount", 0);
        out.put("emptyRows", 0);
        out.put("avgChars", 0);
        out.put("p95Chars", 0);
        out.set("warnings", warnings);
        out.set("recommendedWorkflows", recommended);
        out.putArray("previews");
        return out;
    }

    private static void loadJsonRows(Path file, List<JsonNode> out, int maxRows) throws IOException {
        JsonNode root = MAPPER.readTree(file.toFile());
        if (root == null) return;
        if (root.isArray()) {
            for (JsonNode n : root) {
                if (out.size() >= maxRows) break;
                out.add(n);
            }
        } else if (root.isObject()) {
            JsonNode arr = root.has("data") && root.get("data").isArray() ? root.get("data")
                    : (root.has("rows") && root.get("rows").isArray() ? root.get("rows")
                    : (root.has("examples") && root.get("examples").isArray() ? root.get("examples") : null));
            if (arr != null) {
                for (JsonNode n : arr) {
                    if (out.size() >= maxRows) break;
                    out.add(n);
                }
            } else {
                out.add(root);
            }
        }
    }

    private static void loadDelimitedRows(Path file, char sep, List<JsonNode> out, int maxRows) throws IOException {
        try (BufferedReader br = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String headerLine = br.readLine();
            if (headerLine == null) return;
            List<String> headers = parseDelimitedLine(headerLine, sep);
            String line;
            while ((line = br.readLine()) != null && out.size() < maxRows) {
                if (line.trim().isEmpty()) continue;
                List<String> cols = parseDelimitedLine(line, sep);
                ObjectNode obj = MAPPER.createObjectNode();
                for (int i = 0; i < headers.size() && i < cols.size(); i++) {
                    String h = headers.get(i).trim();
                    if (!h.isEmpty()) obj.put(h, cols.get(i));
                }
                if (obj.size() > 0) out.add(obj);
            }
        }
    }

    private static List<String> parseDelimitedLine(String line, char sep) {
        List<String> cols = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    cur.append(c);
                }
            } else if (c == '"') {
                inQuotes = true;
            } else if (c == sep) {
                cols.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        cols.add(cur.toString());
        return cols;
    }

    private static String normalizeShareGptRole(String raw) {
        if (raw == null || raw.isBlank()) return "user";
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "human", "user" -> "user";
            case "gpt", "assistant", "model", "bot" -> "assistant";
            case "system", "developer" -> "system";
            case "tool", "function_call", "observation" -> "tool";
            default -> raw.trim().toLowerCase(Locale.ROOT);
        };
    }

    private static String extractTextContent(JsonNode contentNode) {
        if (contentNode == null || contentNode.isNull()) return "";
        if (contentNode.isTextual()) return contentNode.asText();
        if (contentNode.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode part : contentNode) {
                if (part.isTextual()) {
                    if (!sb.isEmpty()) sb.append("\n");
                    sb.append(part.asText());
                } else if (part.isObject() && part.has("text")) {
                    if (!sb.isEmpty()) sb.append("\n");
                    sb.append(part.path("text").asText());
                } else if (part.isObject() && "image_url".equalsIgnoreCase(part.path("type").asText())) {
                    if (!sb.isEmpty()) sb.append("\n");
                    sb.append("<image>");
                }
            }
            return sb.toString();
        }
        return contentNode.asText("");
    }

    private static void writeJsonl(Path file, List<ObjectNode> rows) throws IOException {
        try (BufferedWriter bw = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            for (ObjectNode r : rows) {
                bw.write(MAPPER.writeValueAsString(r));
                bw.newLine();
            }
        }
    }

    private static boolean hasToolCalls(JsonNode r) {
        if (r.has("messages") && r.get("messages").isArray()) {
            for (JsonNode m : r.get("messages")) {
                if ("tool".equalsIgnoreCase(m.path("role").asText())
                        || (m.has("tool_calls") && m.get("tool_calls").isArray() && !m.get("tool_calls").isEmpty())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasThinking(JsonNode r) {
        if (r.has("messages") && r.get("messages").isArray()) {
            for (JsonNode m : r.get("messages")) {
                if (hasNonBlank(m, "thinking") || hasNonBlank(m, "reasoning_content")) return true;
            }
        }
        return false;
    }

    private static boolean hasNonBlank(JsonNode n, String field) {
        JsonNode c = n.get(field);
        return c != null && c.isTextual() && !c.asText().isBlank();
    }

    private static String firstNonBlank(String... vals) {
        for (String v : vals) if (v != null && !v.isBlank()) return v;
        return null;
    }

    private static String normalizeTemplate(String raw) {
        if (raw == null || raw.isBlank() || "AUTO".equalsIgnoreCase(raw.trim())) return "CHATML";
        return raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String dedupContentKey(ObjectNode row) {
        if (row.has("messages")) return row.get("messages").toString();
        ObjectNode copy = row.deepCopy();
        copy.remove("sourceSession");
        copy.remove("id");
        copy.remove("createdAt");
        return copy.toString();
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format(Locale.ROOT, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }
}
