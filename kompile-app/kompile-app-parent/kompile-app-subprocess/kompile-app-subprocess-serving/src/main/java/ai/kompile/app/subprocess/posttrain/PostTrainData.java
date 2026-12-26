/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.subprocess.posttrain;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.deeplearning4j.llm.tokenizer.Encoding;
import org.eclipse.deeplearning4j.llm.tokenizer.Tokenizer;
import org.nd4j.linalg.api.buffer.DataType;
import org.nd4j.linalg.api.ndarray.INDArray;
import org.nd4j.linalg.factory.Nd4j;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

/**
 * Post-training dataset pipeline: schema detection, chat-template rendering,
 * exact token-level assistant-only response masking ({@code loss_mask}),
 * deduplication, length filtering, deterministic train/val splitting,
 * and padded mini-batch collation for SFT, preference alignment (DPO/ORPO/SimPO),
 * unpaired binary feedback (KTO), and online RLVR (GRPO/DrGRPO/DAPO/PPO).
 */
public final class PostTrainData {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    public static final int DEFAULT_MAX_SAMPLES = 50_000;

    private PostTrainData() {
    }

    public enum SchemaKind {
        SFT_CONVERSATIONS,
        PREFERENCE_PAIRS,
        KTO_BINARY,
        RLVR_PROMPTS,
        NUMERIC_VECTORS,
        RAW_TEXT
    }

    public enum TemplateStyle {
        AUTO,
        CHATML,
        QWEN,
        LLAMA3,
        MISTRAL,
        ALPACA,
        RAW
    }

    public record ChatMessage(String role, String content, String toolCallsJson, String thinking) {
        public String renderedContent() {
            StringBuilder sb = new StringBuilder();
            if (thinking != null && !thinking.isBlank()) {
                sb.append("<think>\n").append(thinking.trim()).append("\n</think>\n");
            }
            if (content != null && !content.isBlank()) {
                sb.append(content);
            }
            if (toolCallsJson != null && !toolCallsJson.isBlank()) {
                if (!sb.isEmpty()) sb.append("\n");
                sb.append("<tool_call>\n").append(toolCallsJson).append("\n</tool_call>");
            }
            return sb.toString();
        }
    }

    public record TokenizedSample(
            int[] inputIds,
            int[] targetIds,
            float[] lossMask,
            int promptTokens,
            int responseTokens,
            String renderedText
    ) {
    }

    public record SftBatch(
            INDArray inputIds,
            INDArray targetIds,
            INDArray lossMask,
            INDArray attentionMask,
            int activeTokens,
            int totalTokens
    ) implements AutoCloseable {
        @Override
        public void close() {
            closeQuietly(inputIds);
            closeQuietly(targetIds);
            closeQuietly(lossMask);
            closeQuietly(attentionMask);
        }
    }

    public record PreferenceExample(
            String prompt,
            TokenizedSample chosen,
            TokenizedSample rejected
    ) {
    }

    public record PreferenceBatch(
            INDArray chosenInputIds,
            INDArray chosenTargetIds,
            INDArray chosenLossMask,
            INDArray chosenAttentionMask,
            INDArray rejectedInputIds,
            INDArray rejectedTargetIds,
            INDArray rejectedLossMask,
            INDArray rejectedAttentionMask
    ) implements AutoCloseable {
        @Override
        public void close() {
            closeQuietly(chosenInputIds);
            closeQuietly(chosenTargetIds);
            closeQuietly(chosenLossMask);
            closeQuietly(chosenAttentionMask);
            closeQuietly(rejectedInputIds);
            closeQuietly(rejectedTargetIds);
            closeQuietly(rejectedLossMask);
            closeQuietly(rejectedAttentionMask);
        }
    }

    public record KtoExample(
            TokenizedSample sample,
            boolean desirable
    ) {
    }

    public record KtoBatch(
            INDArray inputIds,
            INDArray targetIds,
            INDArray lossMask,
            INDArray attentionMask,
            INDArray desirability
    ) implements AutoCloseable {
        @Override
        public void close() {
            closeQuietly(inputIds);
            closeQuietly(targetIds);
            closeQuietly(lossMask);
            closeQuietly(attentionMask);
            closeQuietly(desirability);
        }
    }

    public record RlvrExample(
            String promptText,
            String formattedPrompt,
            int[] promptTokenIds,
            String expected,
            String verifierType,
            String verifierPattern,
            String verifierCommand,
            List<String> requiredJsonKeys
    ) {
    }

    public record SplitResult<T>(
            List<T> train,
            List<T> val,
            int rawRows,
            int deduplicatedDropped,
            int filteredDropped
    ) {
    }

    public static TemplateStyle resolveTemplateStyle(String requested, Path modelDir) {
        if (requested != null && !requested.isBlank() && !"AUTO".equalsIgnoreCase(requested.trim())) {
            try {
                return TemplateStyle.valueOf(requested.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
            } catch (IllegalArgumentException ignored) {
                // fall through to auto-detection
            }
        }
        if (modelDir != null && Files.isDirectory(modelDir)) {
            try {
                Path cfg = modelDir.resolve("config.json");
                if (Files.isRegularFile(cfg)) {
                    String text = Files.readString(cfg, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                    if (text.contains("qwen")) return TemplateStyle.QWEN;
                    if (text.contains("llama-3") || text.contains("llama3")) return TemplateStyle.LLAMA3;
                    if (text.contains("mistral") || text.contains("mixtral")) return TemplateStyle.MISTRAL;
                }
                Path tokCfg = modelDir.resolve("tokenizer_config.json");
                if (Files.isRegularFile(tokCfg)) {
                    String text = Files.readString(tokCfg, StandardCharsets.UTF_8);
                    if (text.contains("<|im_start|>")) return TemplateStyle.CHATML;
                    if (text.contains("<|start_header_id|>")) return TemplateStyle.LLAMA3;
                    if (text.contains("[INST]")) return TemplateStyle.MISTRAL;
                }
            } catch (IOException ignored) {
                // default below
            }
        }
        return TemplateStyle.CHATML;
    }

    /**
     * Reads JSONL or plain-text dataset rows up to {@code maxSamples}.
     */
    public static List<JsonNode> readRows(Path datasetPath, int maxSamples) throws IOException {
        if (datasetPath == null || !Files.isRegularFile(datasetPath)) {
            throw new IOException("Dataset file not found: " + datasetPath);
        }
        int cap = maxSamples > 0 ? maxSamples : DEFAULT_MAX_SAMPLES;
        List<JsonNode> rows = new ArrayList<>();
        try (BufferedReader br = Files.newBufferedReader(datasetPath, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null && rows.size() < cap) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                if (trimmed.startsWith("{")) {
                    try {
                        rows.add(MAPPER.readTree(trimmed));
                        continue;
                    } catch (Exception ignored) {
                        // Fall through to plain text wrapper.
                    }
                }
                rows.add(MAPPER.createObjectNode().put("text", trimmed));
            }
        }
        return rows;
    }

    /**
     * Infers the dominant post-training schema of a dataset.
     */
    public static SchemaKind detectSchema(List<JsonNode> rows) {
        if (rows == null || rows.isEmpty()) {
            return SchemaKind.RAW_TEXT;
        }
        int pref = 0, kto = 0, rlvr = 0, sft = 0, num = 0;
        int probe = Math.min(rows.size(), 64);
        for (int i = 0; i < probe; i++) {
            JsonNode r = rows.get(i);
            if (r.has("features") && r.get("features").isArray()) {
                num++;
            } else if (hasNonBlank(r, "chosen") && hasNonBlank(r, "rejected")) {
                pref++;
            } else if ((r.has("desirable") || r.has("kto_label"))
                    && (hasNonBlank(r, "completion") || hasNonBlank(r, "response") || hasNonBlank(r, "output"))) {
                kto++;
            } else if (hasNonBlank(r, "prompt")
                    && (hasNonBlank(r, "expected") || hasNonBlank(r, "verifier") || hasNonBlank(r, "regex")
                    || hasNonBlank(r, "test_command") || r.has("required_keys"))
                    && !hasNonBlank(r, "completion") && !hasNonBlank(r, "chosen")) {
                rlvr++;
            } else if ((r.has("messages") && r.get("messages").isArray())
                    || hasNonBlank(r, "completion") || hasNonBlank(r, "response")
                    || hasNonBlank(r, "output") || hasNonBlank(r, "answer") || hasNonBlank(r, "target")) {
                sft++;
            }
        }
        if (num == probe) return SchemaKind.NUMERIC_VECTORS;
        if (pref > 0 && pref >= sft && pref >= kto && pref >= rlvr) return SchemaKind.PREFERENCE_PAIRS;
        if (kto > 0 && kto >= sft && kto >= rlvr) return SchemaKind.KTO_BINARY;
        if (rlvr > 0 && rlvr >= sft) return SchemaKind.RLVR_PROMPTS;
        if (sft > 0) return SchemaKind.SFT_CONVERSATIONS;
        return SchemaKind.RAW_TEXT;
    }

    /**
     * Extracts structured conversation messages from a JSONL row.
     */
    public static List<ChatMessage> extractMessages(JsonNode row) {
        List<ChatMessage> out = new ArrayList<>();
        if (row.has("messages") && row.get("messages").isArray()) {
            for (JsonNode msg : row.get("messages")) {
                String role = msg.path("role").asText("user").trim().toLowerCase(Locale.ROOT);
                String content = msg.path("content").asText("");
                String thinking = firstNonBlank(
                        msg.path("thinking").asText(null),
                        msg.path("reasoning_content").asText(null));
                String toolCalls = null;
                if (msg.has("tool_calls") && msg.get("tool_calls").isArray() && !msg.get("tool_calls").isEmpty()) {
                    toolCalls = msg.get("tool_calls").toString();
                }
                if (!content.isBlank() || toolCalls != null || thinking != null) {
                    out.add(new ChatMessage(role, content, toolCalls, thinking));
                }
            }
            if (!out.isEmpty()) {
                return out;
            }
        }
        String system = row.path("system").asText(null);
        if (system != null && !system.isBlank()) {
            out.add(new ChatMessage("system", system, null, null));
        }
        String prompt = firstNonBlank(
                row.path("prompt").asText(null),
                row.path("instruction").asText(null),
                row.path("input").asText(null),
                row.path("question").asText(null));
        String extraInput = row.path("instruction").isTextual() && hasNonBlank(row, "input")
                ? row.path("input").asText(null) : null;
        if (prompt != null && extraInput != null && !prompt.equals(extraInput)) {
            prompt = prompt + "\n\n" + extraInput;
        }
        String completion = firstNonBlank(
                row.path("completion").asText(null),
                row.path("response").asText(null),
                row.path("output").asText(null),
                row.path("answer").asText(null),
                row.path("target").asText(null),
                row.path("chosen").asText(null));
        if (prompt != null && !prompt.isBlank()) {
            out.add(new ChatMessage("user", prompt, null, null));
        }
        if (completion != null && !completion.isBlank()) {
            out.add(new ChatMessage("assistant", completion, null, null));
        } else if (out.isEmpty()) {
            String raw = row.path("text").asText(null);
            if (raw != null && !raw.isBlank()) {
                out.add(new ChatMessage("assistant", raw, null, null));
            }
        }
        return out;
    }

    /**
     * Renders a list of chat messages using the selected template style, optionally appending
     * an open assistant generation prefix (used for inference/RLVR rollouts and exact prefix masking).
     */
    public static String renderMessages(List<ChatMessage> messages, TemplateStyle style, boolean addGenerationPrompt) {
        TemplateStyle eff = (style == null || style == TemplateStyle.AUTO) ? TemplateStyle.CHATML : style;
        StringBuilder sb = new StringBuilder();
        switch (eff) {
            case CHATML, QWEN -> {
                for (ChatMessage m : messages) {
                    sb.append("<|im_start|>").append(m.role()).append("\n")
                            .append(m.renderedContent())
                            .append("<|im_end|>\n");
                }
                if (addGenerationPrompt) {
                    sb.append("<|im_start|>assistant\n");
                }
            }
            case LLAMA3 -> {
                for (ChatMessage m : messages) {
                    sb.append("<|start_header_id|>").append(m.role()).append("<|end_header_id|>\n\n")
                            .append(m.renderedContent())
                            .append("<|eot_id|>");
                }
                if (addGenerationPrompt) {
                    sb.append("<|start_header_id|>assistant<|end_header_id|>\n\n");
                }
            }
            case MISTRAL -> {
                for (ChatMessage m : messages) {
                    if ("user".equals(m.role()) || "system".equals(m.role())) {
                        sb.append("[INST] ").append(m.renderedContent()).append(" [/INST]");
                    } else if ("assistant".equals(m.role())) {
                        sb.append(" ").append(m.renderedContent()).append("</s>");
                    } else {
                        sb.append("\n[").append(m.role()).append("] ").append(m.renderedContent()).append("\n");
                    }
                }
                if (addGenerationPrompt) {
                    sb.append(" ");
                }
            }
            case ALPACA -> {
                for (ChatMessage m : messages) {
                    if ("system".equals(m.role())) {
                        sb.append(m.renderedContent()).append("\n\n");
                    } else if ("user".equals(m.role())) {
                        sb.append("### Instruction:\n").append(m.renderedContent()).append("\n\n");
                    } else if ("assistant".equals(m.role())) {
                        sb.append("### Response:\n").append(m.renderedContent()).append("\n\n");
                    } else {
                        sb.append("### ").append(m.role()).append(":\n").append(m.renderedContent()).append("\n\n");
                    }
                }
                if (addGenerationPrompt) {
                    sb.append("### Response:\n");
                }
            }
            case RAW -> {
                for (int i = 0; i < messages.size(); i++) {
                    if (i > 0) sb.append("\n");
                    sb.append(messages.get(i).renderedContent());
                }
                if (addGenerationPrompt && !sb.isEmpty()) {
                    sb.append("\n");
                }
            }
            default -> {
                for (ChatMessage m : messages) {
                    sb.append(m.role()).append(": ").append(m.renderedContent()).append("\n");
                }
            }
        }
        return sb.toString();
    }

    /**
     * Tokenizes a conversation with exact token-level assistant-only response masking.
     *
     * <p>When {@code maskPromptTokens} is {@code true} (standard SFT / DPO / ORPO),
     * every prompt/system/user/tool token gets {@code lossMask[t] = 0.0f}, and only
     * target positions predicting assistant response tokens get {@code lossMask[t] = 1.0f}.
     * When {@code maskPromptTokens} is {@code false} (continued pretraining), all tokens
     * are trained ({@code 1.0f}).</p>
     */
    public static TokenizedSample tokenizeConversation(List<ChatMessage> messages,
                                                       Tokenizer tokenizer,
                                                       TemplateStyle style,
                                                       int maxSeqLen,
                                                       boolean maskPromptTokens) {
        if (messages == null || messages.isEmpty()) {
            return null;
        }
        int effMax = Math.max(4, maxSeqLen);
        String fullText = renderMessages(messages, style, false);
        int[] untruncated = encode(fullText, tokenizer, Integer.MAX_VALUE);
        if (untruncated.length < 2) {
            return null;
        }

        boolean hasAssistant = messages.stream().anyMatch(m -> "assistant".equals(m.role()));
        if (!maskPromptTokens || !hasAssistant) {
            int[] fullIds = untruncated.length > effMax ? Arrays.copyOf(untruncated, effMax) : untruncated;
            int seqLen = fullIds.length - 1;
            int[] inputIds = Arrays.copyOfRange(fullIds, 0, seqLen);
            int[] targetIds = Arrays.copyOfRange(fullIds, 1, fullIds.length);
            float[] lossMask = new float[seqLen];
            Arrays.fill(lossMask, 1.0f);
            return new TokenizedSample(inputIds, targetIds, lossMask, 0, seqLen, fullText);
        }

        // Exact token-prefix alignment per assistant turn over the full sequence first
        boolean[] fullAssistantPos = new boolean[untruncated.length];
        int lastAssistantStart = -1;
        for (int idx = 0; idx < messages.size(); idx++) {
            if (!"assistant".equals(messages.get(idx).role())) continue;
            List<ChatMessage> before = messages.subList(0, idx);
            List<ChatMessage> through = messages.subList(0, idx + 1);
            int[] prefixIds = encode(renderMessages(before, style, true), tokenizer, Integer.MAX_VALUE);
            int[] throughIds = (idx + 1 == messages.size())
                    ? untruncated
                    : encode(renderMessages(through, style, false), tokenizer, Integer.MAX_VALUE);
            int start = commonPrefixLength(prefixIds, untruncated);
            int end = (idx + 1 == messages.size())
                    ? untruncated.length
                    : Math.min(untruncated.length, commonPrefixLength(throughIds, untruncated));
            if (start < end) {
                lastAssistantStart = start;
            }
            for (int pos = Math.max(1, start); pos < end; pos++) {
                fullAssistantPos[pos] = true;
            }
        }

        // Window into effMax: if right-truncation would drop all assistant tokens,
        // left-truncate the prompt so the final assistant response stays in-window.
        int windowStart = 0;
        if (untruncated.length > effMax && lastAssistantStart >= effMax - 1) {
            int minResponseBudget = Math.max(2, effMax / 2);
            int desiredStart = Math.max(0, lastAssistantStart - (effMax - minResponseBudget));
            windowStart = Math.min(desiredStart, Math.max(0, untruncated.length - effMax));
        }
        int windowEnd = Math.min(untruncated.length, windowStart + effMax);
        int[] fullIds = Arrays.copyOfRange(untruncated, windowStart, windowEnd);
        int seqLen = fullIds.length - 1;
        int[] inputIds = Arrays.copyOfRange(fullIds, 0, seqLen);
        int[] targetIds = Arrays.copyOfRange(fullIds, 1, fullIds.length);
        float[] lossMask = new float[seqLen];

        int responseTokens = 0;
        for (int t = 0; t < seqLen; t++) {
            if (fullAssistantPos[windowStart + t + 1]) {
                lossMask[t] = 1.0f;
                responseTokens++;
            } else {
                lossMask[t] = 0.0f;
            }
        }

        if (responseTokens == 0) {
            return null;
        }
        int promptTokens = seqLen - responseTokens;
        return new TokenizedSample(inputIds, targetIds, lossMask, promptTokens, responseTokens, fullText);
    }

    /**
     * Loads, deduplicates, filters, tokenizes, and deterministically splits an SFT / Pretraining dataset.
     */
    public static SplitResult<TokenizedSample> prepareSftDataset(Path datasetPath,
                                                                 Tokenizer tokenizer,
                                                                 TemplateStyle style,
                                                                 int maxSeqLen,
                                                                 boolean maskPromptTokens,
                                                                 boolean deduplicate,
                                                                 double valSplitRatio,
                                                                 int maxSamples,
                                                                 long seed) throws IOException {
        List<JsonNode> rows = readRows(datasetPath, maxSamples);
        List<TokenizedSample> samples = new ArrayList<>();
        Set<String> seenHashes = new HashSet<>();
        int dedupDropped = 0;
        int filteredDropped = 0;

        for (JsonNode row : rows) {
            List<ChatMessage> msgs = extractMessages(row);
            if (msgs.isEmpty()) {
                filteredDropped++;
                continue;
            }
            String canonical = renderMessages(msgs, style, false);
            if (deduplicate) {
                String hash = sha256(canonical);
                if (!seenHashes.add(hash)) {
                    dedupDropped++;
                    continue;
                }
            }
            TokenizedSample sample = tokenizeConversation(msgs, tokenizer, style, maxSeqLen, maskPromptTokens);
            if (sample == null || sample.responseTokens() < 1) {
                filteredDropped++;
                continue;
            }
            samples.add(sample);
        }
        return splitDeterministically(samples, valSplitRatio, seed, rows.size(), dedupDropped, filteredDropped);
    }

    /**
     * Loads preference-pair examples ({@code prompt} + {@code chosen} + {@code rejected}) for DPO / ORPO / SimPO.
     */
    public static SplitResult<PreferenceExample> preparePreferenceDataset(Path datasetPath,
                                                                          Tokenizer tokenizer,
                                                                          TemplateStyle style,
                                                                          int maxSeqLen,
                                                                          boolean deduplicate,
                                                                          double valSplitRatio,
                                                                          int maxSamples,
                                                                          long seed) throws IOException {
        List<JsonNode> rows = readRows(datasetPath, maxSamples);
        List<PreferenceExample> examples = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int dedupDropped = 0;
        int filteredDropped = 0;

        for (JsonNode row : rows) {
            String prompt = firstNonBlank(
                    row.path("prompt").asText(null),
                    row.path("instruction").asText(null),
                    row.path("question").asText(null),
                    row.path("input").asText(null));
            String chosenText = firstNonBlank(
                    row.path("chosen").asText(null),
                    row.path("preferred").asText(null),
                    row.path("accepted").asText(null));
            String rejectedText = firstNonBlank(
                    row.path("rejected").asText(null),
                    row.path("dispreferred").asText(null),
                    row.path("non_preferred").asText(null));

            if (chosenText == null || rejectedText == null || chosenText.equals(rejectedText)) {
                filteredDropped++;
                continue;
            }
            if (deduplicate && !seen.add(sha256((prompt != null ? prompt : "") + "\0" + chosenText + "\0" + rejectedText))) {
                dedupDropped++;
                continue;
            }

            List<ChatMessage> chosenMsgs = new ArrayList<>();
            List<ChatMessage> rejectedMsgs = new ArrayList<>();
            if (prompt != null && !prompt.isBlank()) {
                chosenMsgs.add(new ChatMessage("user", prompt, null, null));
                rejectedMsgs.add(new ChatMessage("user", prompt, null, null));
            }
            chosenMsgs.add(new ChatMessage("assistant", chosenText, null, null));
            rejectedMsgs.add(new ChatMessage("assistant", rejectedText, null, null));

            TokenizedSample chosenTok = tokenizeConversation(chosenMsgs, tokenizer, style, maxSeqLen, true);
            TokenizedSample rejectedTok = tokenizeConversation(rejectedMsgs, tokenizer, style, maxSeqLen, true);
            if (chosenTok == null || rejectedTok == null) {
                filteredDropped++;
                continue;
            }
            examples.add(new PreferenceExample(prompt != null ? prompt : "", chosenTok, rejectedTok));
        }
        return splitDeterministically(examples, valSplitRatio, seed, rows.size(), dedupDropped, filteredDropped);
    }

    /**
     * Loads unpaired binary-feedback examples for KTO. Also accepts preference pairs by
     * splitting each {@code (chosen, rejected)} pair into two unpaired examples.
     */
    public static SplitResult<KtoExample> prepareKtoDataset(Path datasetPath,
                                                            Tokenizer tokenizer,
                                                            TemplateStyle style,
                                                            int maxSeqLen,
                                                            boolean deduplicate,
                                                            double valSplitRatio,
                                                            int maxSamples,
                                                            long seed) throws IOException {
        List<JsonNode> rows = readRows(datasetPath, maxSamples);
        List<KtoExample> examples = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int dedupDropped = 0;
        int filteredDropped = 0;

        for (JsonNode row : rows) {
            String prompt = firstNonBlank(
                    row.path("prompt").asText(null),
                    row.path("instruction").asText(null),
                    row.path("question").asText(null),
                    row.path("input").asText(null));
            if (hasNonBlank(row, "chosen") && hasNonBlank(row, "rejected")) {
                addKtoEntry(examples, seen, prompt, row.path("chosen").asText(), true, tokenizer, style, maxSeqLen, deduplicate);
                addKtoEntry(examples, seen, prompt, row.path("rejected").asText(), false, tokenizer, style, maxSeqLen, deduplicate);
                continue;
            }
            String completion = firstNonBlank(
                    row.path("completion").asText(null),
                    row.path("response").asText(null),
                    row.path("output").asText(null),
                    row.path("answer").asText(null));
            if (completion == null) {
                filteredDropped++;
                continue;
            }
            boolean desirable = true;
            if (row.has("desirable")) {
                desirable = row.get("desirable").isBoolean()
                        ? row.get("desirable").asBoolean()
                        : row.get("desirable").asDouble(1.0) > 0.5;
            } else if (row.has("kto_label")) {
                desirable = row.get("kto_label").isBoolean()
                        ? row.get("kto_label").asBoolean()
                        : row.get("kto_label").asDouble(1.0) > 0.5;
            } else if (row.has("label")) {
                JsonNode lbl = row.get("label");
                desirable = lbl.isBoolean() ? lbl.asBoolean() : lbl.asDouble(1.0) > 0.5;
            }
            if (!addKtoEntry(examples, seen, prompt, completion, desirable, tokenizer, style, maxSeqLen, deduplicate)) {
                dedupDropped++;
            }
        }
        return splitDeterministically(examples, valSplitRatio, seed, rows.size(), dedupDropped, filteredDropped);
    }

    private static boolean addKtoEntry(List<KtoExample> out,
                                       Set<String> seen,
                                       String prompt,
                                       String completion,
                                       boolean desirable,
                                       Tokenizer tokenizer,
                                       TemplateStyle style,
                                       int maxSeqLen,
                                       boolean deduplicate) {
        if (deduplicate && !seen.add(sha256((prompt != null ? prompt : "") + "\0" + completion + "\0" + desirable))) {
            return false;
        }
        List<ChatMessage> msgs = new ArrayList<>();
        if (prompt != null && !prompt.isBlank()) {
            msgs.add(new ChatMessage("user", prompt, null, null));
        }
        msgs.add(new ChatMessage("assistant", completion, null, null));
        TokenizedSample tok = tokenizeConversation(msgs, tokenizer, style, maxSeqLen, true);
        if (tok != null) {
            out.add(new KtoExample(tok, desirable));
        }
        return true;
    }

    /**
     * Loads verifiable prompt examples for online RLVR (GRPO / DrGRPO / DAPO / PPO) and verifiable evals.
     */
    public static List<RlvrExample> prepareRlvrDataset(Path datasetPath,
                                                       Tokenizer tokenizer,
                                                       TemplateStyle style,
                                                       int maxPromptLen,
                                                       String defaultVerifierType,
                                                       String defaultVerifierPattern,
                                                       String defaultVerifierCommand,
                                                       int maxSamples) throws IOException {
        List<JsonNode> rows = readRows(datasetPath, maxSamples);
        List<RlvrExample> examples = new ArrayList<>();
        for (JsonNode row : rows) {
            String prompt = firstNonBlank(
                    row.path("prompt").asText(null),
                    row.path("question").asText(null),
                    row.path("instruction").asText(null),
                    row.path("input").asText(null),
                    row.path("text").asText(null));
            if (prompt == null && row.has("messages") && row.get("messages").isArray()) {
                List<ChatMessage> msgs = extractMessages(row);
                List<ChatMessage> promptMsgs = new ArrayList<>();
                for (ChatMessage m : msgs) {
                    if (!"assistant".equals(m.role())) promptMsgs.add(m);
                }
                if (!promptMsgs.isEmpty()) {
                    prompt = promptMsgs.get(promptMsgs.size() - 1).content();
                }
            }
            if (prompt == null || prompt.isBlank()) continue;

            String expected = firstNonBlank(
                    row.path("expected").asText(null),
                    row.path("answer").asText(null),
                    row.path("ground_truth").asText(null),
                    row.path("solution").asText(null),
                    row.path("chosen").asText(null),
                    row.path("completion").asText(null),
                    row.path("target").asText(null));
            String verifier = firstNonBlank(
                    row.path("verifier").asText(null),
                    row.path("verifierType").asText(null),
                    defaultVerifierType,
                    "AUTO");
            String regex = firstNonBlank(
                    row.path("regex").asText(null),
                    row.path("verifierPattern").asText(null),
                    defaultVerifierPattern);
            String cmd = firstNonBlank(
                    row.path("test_command").asText(null),
                    row.path("verifierCommand").asText(null),
                    defaultVerifierCommand);

            List<String> reqKeys = new ArrayList<>();
            if (row.has("required_keys") && row.get("required_keys").isArray()) {
                for (JsonNode k : row.get("required_keys")) {
                    if (k.isTextual() && !k.asText().isBlank()) reqKeys.add(k.asText().trim());
                }
            }

            List<ChatMessage> promptMsgs = new ArrayList<>();
            if (hasNonBlank(row, "system")) {
                promptMsgs.add(new ChatMessage("system", row.path("system").asText(), null, null));
            }
            promptMsgs.add(new ChatMessage("user", prompt, null, null));
            String formatted = renderMessages(promptMsgs, style, true);
            int[] ids = encode(formatted, tokenizer, Math.max(4, maxPromptLen));
            if (ids.length == 0) continue;

            examples.add(new RlvrExample(prompt, formatted, ids, expected, verifier, regex, cmd, reqKeys));
        }
        return examples;
    }

    /**
     * Collates SFT samples into padded mini-batches of size {@code batchSize} with real
     * {@code attentionMask} and response-only {@code lossMask}.
     */
    public static List<SftBatch> collateSftBatches(List<TokenizedSample> samples,
                                                   int batchSize,
                                                   DataType inputDtype,
                                                   int padTokenId) {
        return collateSftBatches(samples, batchSize, inputDtype, padTokenId, Integer.MAX_VALUE, null);
    }

    /**
     * Collates SFT samples into DSP-friendly mini-batches honoring {@code maxSeqLen},
     * {@code maxTokensPerBatch}, sequence-length bucketing, and shape-grouped batch ordering.
     */
    public static List<SftBatch> collateSftBatches(List<TokenizedSample> samples,
                                                   int batchSize,
                                                   DataType inputDtype,
                                                   int padTokenId,
                                                   int maxSeqLen,
                                                   DspTrainingPlanManager planManager) {
        if (samples == null || samples.isEmpty()) return Collections.emptyList();
        int step = Math.max(1, batchSize);
        DataType inType = inputDtype != null ? inputDtype : DataType.INT32;
        List<SftBatch> batches = new ArrayList<>();

        if (planManager != null) {
            int maxCap = maxSeqLen > 0 && maxSeqLen < Integer.MAX_VALUE
                    ? planManager.effectiveMaxSeqLen(maxSeqLen, 1)
                    : maxSampleLength(samples);
            if (planManager.config().shouldGroupBatchesByShape()) {
                TreeMap<Integer, List<TokenizedSample>> byBucket = new TreeMap<>();
                for (TokenizedSample s : samples) {
                    int bLen = planManager.resolveBucketLength(s.inputIds().length, maxCap);
                    byBucket.computeIfAbsent(bLen, k -> new ArrayList<>()).add(s);
                }
                for (Map.Entry<Integer, List<TokenizedSample>> entry : byBucket.entrySet()) {
                    int bucketLen = entry.getKey();
                    List<TokenizedSample> group = entry.getValue();
                    int effBatch = planManager.effectiveBatchSizeForBucket(step, bucketLen, 1);
                    for (int i = 0; i < group.size(); i += effBatch) {
                        int end = Math.min(group.size(), i + effBatch);
                        SftBatch batch = buildPaddedSftBatch(group.subList(i, end), bucketLen, inType, padTokenId);
                        if (batch != null) batches.add(batch);
                    }
                }
                return batches;
            }

            // Dynamic (unbucketed) mode with optional maxTokensPerBatch cap
            int maxTokens = planManager.config().maxTokensPerBatch();
            int idx = 0;
            while (idx < samples.size()) {
                List<TokenizedSample> chunk = new ArrayList<>(step);
                int chunkMaxLen = 1;
                while (idx < samples.size() && chunk.size() < step) {
                    TokenizedSample cand = samples.get(idx);
                    int candLen = Math.min(Math.max(1, cand.inputIds().length), maxCap);
                    int nextMax = Math.max(chunkMaxLen, candLen);
                    if (!chunk.isEmpty() && maxTokens > 0 && (long) (chunk.size() + 1) * nextMax > maxTokens) {
                        break;
                    }
                    chunk.add(cand);
                    chunkMaxLen = nextMax;
                    idx++;
                }
                SftBatch batch = buildPaddedSftBatch(chunk, chunkMaxLen, inType, padTokenId);
                if (batch != null) batches.add(batch);
            }
            return batches;
        }

        for (int i = 0; i < samples.size(); i += step) {
            int end = Math.min(samples.size(), i + step);
            int maxLen = 1;
            for (int r = i; r < end; r++) {
                maxLen = Math.max(maxLen, samples.get(r).inputIds().length);
            }
            if (maxSeqLen > 0 && maxSeqLen < Integer.MAX_VALUE) {
                maxLen = Math.min(maxLen, maxSeqLen);
            }
            SftBatch batch = buildPaddedSftBatch(samples.subList(i, end), maxLen, inType, padTokenId);
            if (batch != null) batches.add(batch);
        }
        return batches;
    }

    /**
     * Collates a single group of samples (e.g., an RLVR rollout group) padded to a specific
     * DSP bucket sequence length {@code targetSeqLen}.
     */
    public static SftBatch collateSingleSftBatchPaddedTo(List<TokenizedSample> samples,
                                                         DataType inputDtype,
                                                         int padTokenId,
                                                         int targetSeqLen) {
        if (samples == null || samples.isEmpty()) return null;
        int maxLen = Math.max(1, targetSeqLen);
        DataType inType = inputDtype != null ? inputDtype : DataType.INT32;
        return buildPaddedSftBatch(samples, maxLen, inType, padTokenId);
    }

    private static SftBatch buildPaddedSftBatch(List<TokenizedSample> chunk,
                                                int targetSeqLen,
                                                DataType inType,
                                                int padTokenId) {
        int bSize = chunk.size();
        int maxLen = Math.max(1, targetSeqLen);
        long[][] inMat = new long[bSize][maxLen];
        int[][] tgtMat = new int[bSize][maxLen];
        float[][] maskMat = new float[bSize][maxLen];
        long[][] attnMat = new long[bSize][maxLen];
        int activeTokens = 0;

        for (int r = 0; r < bSize; r++) {
            TokenizedSample s = chunk.get(r);
            int len = Math.min(s.inputIds().length, maxLen);
            for (int t = 0; t < maxLen; t++) {
                if (t < len) {
                    inMat[r][t] = s.inputIds()[t];
                    tgtMat[r][t] = s.targetIds()[t];
                    maskMat[r][t] = s.lossMask()[t];
                    attnMat[r][t] = 1L;
                    if (s.lossMask()[t] > 0.5f) activeTokens++;
                } else {
                    inMat[r][t] = padTokenId;
                    tgtMat[r][t] = 0;
                    maskMat[r][t] = 0.0f;
                    attnMat[r][t] = 0L;
                }
            }
        }
        if (activeTokens == 0) return null;

        return new SftBatch(
                Nd4j.createFromArray(inMat).castTo(inType),
                Nd4j.createFromArray(tgtMat).castTo(DataType.INT32),
                Nd4j.createFromArray(maskMat).castTo(DataType.FLOAT),
                Nd4j.createFromArray(attnMat).castTo(DataType.INT64),
                activeTokens,
                bSize * maxLen
        );
    }

    private static int maxSampleLength(List<TokenizedSample> samples) {
        int max = 1;
        for (TokenizedSample s : samples) {
            if (s != null && s.inputIds().length > max) max = s.inputIds().length;
        }
        return max;
    }

    /**
     * Collates preference pairs into padded mini-batches for DPO / ORPO / SimPO.
     */
    public static List<PreferenceBatch> collatePreferenceBatches(List<PreferenceExample> examples,
                                                                 int batchSize,
                                                                 DataType inputDtype,
                                                                 int padTokenId) {
        return collatePreferenceBatches(examples, batchSize, inputDtype, padTokenId, Integer.MAX_VALUE, null);
    }

    /**
     * Collates preference pairs into DSP-friendly mini-batches honoring {@code maxSeqLen},
     * {@code maxTokensPerBatch} (accounting for 2 sequences per pair), bucketing, and shape grouping.
     * Chosen and rejected tensors in a batch are padded to the same bucket length so
     * concatenation along axis 0 requires no extra per-step padding and preserves exact plan shapes.
     */
    public static List<PreferenceBatch> collatePreferenceBatches(List<PreferenceExample> examples,
                                                                 int batchSize,
                                                                 DataType inputDtype,
                                                                 int padTokenId,
                                                                 int maxSeqLen,
                                                                 DspTrainingPlanManager planManager) {
        if (examples == null || examples.isEmpty()) return Collections.emptyList();
        int step = Math.max(1, batchSize);
        DataType inType = inputDtype != null ? inputDtype : DataType.INT32;
        List<PreferenceBatch> batches = new ArrayList<>();

        if (planManager != null) {
            int maxCap = maxSeqLen > 0 && maxSeqLen < Integer.MAX_VALUE
                    ? planManager.effectiveMaxSeqLen(maxSeqLen, 2)
                    : maxPreferenceLength(examples);
            if (planManager.config().shouldGroupBatchesByShape()) {
                TreeMap<Integer, List<PreferenceExample>> byBucket = new TreeMap<>();
                for (PreferenceExample ex : examples) {
                    int pairLen = Math.max(ex.chosen().inputIds().length, ex.rejected().inputIds().length);
                    int bLen = planManager.resolveBucketLength(pairLen, maxCap);
                    byBucket.computeIfAbsent(bLen, k -> new ArrayList<>()).add(ex);
                }
                for (Map.Entry<Integer, List<PreferenceExample>> entry : byBucket.entrySet()) {
                    int bucketLen = entry.getKey();
                    List<PreferenceExample> group = entry.getValue();
                    int effBatch = planManager.effectiveBatchSizeForBucket(step, bucketLen, 2);
                    for (int i = 0; i < group.size(); i += effBatch) {
                        int end = Math.min(group.size(), i + effBatch);
                        PreferenceBatch pb = buildPaddedPreferenceBatch(group.subList(i, end), bucketLen, inType, padTokenId);
                        if (pb != null) batches.add(pb);
                    }
                }
                return batches;
            }

            int maxTokens = planManager.config().maxTokensPerBatch();
            int idx = 0;
            while (idx < examples.size()) {
                List<PreferenceExample> chunk = new ArrayList<>(step);
                int chunkMaxLen = 1;
                while (idx < examples.size() && chunk.size() < step) {
                    PreferenceExample ex = examples.get(idx);
                    int pairLen = Math.min(maxCap, Math.max(1,
                            Math.max(ex.chosen().inputIds().length, ex.rejected().inputIds().length)));
                    int nextMax = Math.max(chunkMaxLen, pairLen);
                    if (!chunk.isEmpty() && maxTokens > 0 && (long) (chunk.size() + 1) * 2L * nextMax > maxTokens) {
                        break;
                    }
                    chunk.add(ex);
                    chunkMaxLen = nextMax;
                    idx++;
                }
                PreferenceBatch pb = buildPaddedPreferenceBatch(chunk, chunkMaxLen, inType, padTokenId);
                if (pb != null) batches.add(pb);
            }
            return batches;
        }

        for (int i = 0; i < examples.size(); i += step) {
            int end = Math.min(examples.size(), i + step);
            List<TokenizedSample> chosenList = new ArrayList<>(end - i);
            List<TokenizedSample> rejectedList = new ArrayList<>(end - i);
            for (int r = i; r < end; r++) {
                chosenList.add(examples.get(r).chosen());
                rejectedList.add(examples.get(r).rejected());
            }
            SftBatch cBatch = collateSftBatches(chosenList, chosenList.size(), inType, padTokenId).get(0);
            SftBatch rBatch = collateSftBatches(rejectedList, rejectedList.size(), inType, padTokenId).get(0);
            batches.add(new PreferenceBatch(
                    cBatch.inputIds(), cBatch.targetIds(), cBatch.lossMask(), cBatch.attentionMask(),
                    rBatch.inputIds(), rBatch.targetIds(), rBatch.lossMask(), rBatch.attentionMask()));
        }
        return batches;
    }

    private static PreferenceBatch buildPaddedPreferenceBatch(List<PreferenceExample> chunk,
                                                              int bucketLen,
                                                              DataType inType,
                                                              int padTokenId) {
        List<TokenizedSample> chosenList = new ArrayList<>(chunk.size());
        List<TokenizedSample> rejectedList = new ArrayList<>(chunk.size());
        for (PreferenceExample ex : chunk) {
            chosenList.add(ex.chosen());
            rejectedList.add(ex.rejected());
        }
        SftBatch cBatch = buildPaddedSftBatch(chosenList, bucketLen, inType, padTokenId);
        SftBatch rBatch = buildPaddedSftBatch(rejectedList, bucketLen, inType, padTokenId);
        if (cBatch == null || rBatch == null) {
            if (cBatch != null) cBatch.close();
            if (rBatch != null) rBatch.close();
            return null;
        }
        return new PreferenceBatch(
                cBatch.inputIds(), cBatch.targetIds(), cBatch.lossMask(), cBatch.attentionMask(),
                rBatch.inputIds(), rBatch.targetIds(), rBatch.lossMask(), rBatch.attentionMask());
    }

    private static int maxPreferenceLength(List<PreferenceExample> examples) {
        int max = 1;
        for (PreferenceExample ex : examples) {
            if (ex != null) {
                max = Math.max(max, Math.max(ex.chosen().inputIds().length, ex.rejected().inputIds().length));
            }
        }
        return max;
    }

    /**
     * Collates unpaired binary feedback into padded mini-batches for KTO.
     */
    public static List<KtoBatch> collateKtoBatches(List<KtoExample> examples,
                                                   int batchSize,
                                                   DataType inputDtype,
                                                   int padTokenId) {
        return collateKtoBatches(examples, batchSize, inputDtype, padTokenId, Integer.MAX_VALUE, null);
    }

    /**
     * Collates unpaired binary feedback into DSP-friendly mini-batches for KTO honoring
     * {@code maxSeqLen}, {@code maxTokensPerBatch}, bucketing, and shape grouping.
     */
    public static List<KtoBatch> collateKtoBatches(List<KtoExample> examples,
                                                   int batchSize,
                                                   DataType inputDtype,
                                                   int padTokenId,
                                                   int maxSeqLen,
                                                   DspTrainingPlanManager planManager) {
        if (examples == null || examples.isEmpty()) return Collections.emptyList();
        int step = Math.max(1, batchSize);
        DataType inType = inputDtype != null ? inputDtype : DataType.INT32;
        List<KtoBatch> batches = new ArrayList<>();

        if (planManager != null) {
            int maxCap = maxSeqLen > 0 && maxSeqLen < Integer.MAX_VALUE
                    ? planManager.effectiveMaxSeqLen(maxSeqLen, 1)
                    : maxKtoLength(examples);
            if (planManager.config().shouldGroupBatchesByShape()) {
                TreeMap<Integer, List<KtoExample>> byBucket = new TreeMap<>();
                for (KtoExample ex : examples) {
                    int bLen = planManager.resolveBucketLength(ex.sample().inputIds().length, maxCap);
                    byBucket.computeIfAbsent(bLen, k -> new ArrayList<>()).add(ex);
                }
                for (Map.Entry<Integer, List<KtoExample>> entry : byBucket.entrySet()) {
                    int bucketLen = entry.getKey();
                    List<KtoExample> group = entry.getValue();
                    int effBatch = planManager.effectiveBatchSizeForBucket(step, bucketLen, 1);
                    for (int i = 0; i < group.size(); i += effBatch) {
                        int end = Math.min(group.size(), i + effBatch);
                        KtoBatch kb = buildPaddedKtoBatch(group.subList(i, end), bucketLen, inType, padTokenId);
                        if (kb != null) batches.add(kb);
                    }
                }
                return batches;
            }

            int maxTokens = planManager.config().maxTokensPerBatch();
            int idx = 0;
            while (idx < examples.size()) {
                List<KtoExample> chunk = new ArrayList<>(step);
                int chunkMaxLen = 1;
                while (idx < examples.size() && chunk.size() < step) {
                    KtoExample ex = examples.get(idx);
                    int candLen = Math.min(maxCap, Math.max(1, ex.sample().inputIds().length));
                    int nextMax = Math.max(chunkMaxLen, candLen);
                    if (!chunk.isEmpty() && maxTokens > 0 && (long) (chunk.size() + 1) * nextMax > maxTokens) {
                        break;
                    }
                    chunk.add(ex);
                    chunkMaxLen = nextMax;
                    idx++;
                }
                KtoBatch kb = buildPaddedKtoBatch(chunk, chunkMaxLen, inType, padTokenId);
                if (kb != null) batches.add(kb);
            }
            return batches;
        }

        for (int i = 0; i < examples.size(); i += step) {
            int end = Math.min(examples.size(), i + step);
            List<TokenizedSample> toks = new ArrayList<>(end - i);
            float[] des = new float[end - i];
            for (int r = i; r < end; r++) {
                toks.add(examples.get(r).sample());
                des[r - i] = examples.get(r).desirable() ? 1.0f : 0.0f;
            }
            SftBatch b = collateSftBatches(toks, toks.size(), inType, padTokenId).get(0);
            batches.add(new KtoBatch(
                    b.inputIds(), b.targetIds(), b.lossMask(), b.attentionMask(),
                    Nd4j.createFromArray(des).castTo(DataType.FLOAT)));
        }
        return batches;
    }

    private static KtoBatch buildPaddedKtoBatch(List<KtoExample> chunk,
                                                int bucketLen,
                                                DataType inType,
                                                int padTokenId) {
        List<TokenizedSample> toks = new ArrayList<>(chunk.size());
        float[] des = new float[chunk.size()];
        for (int r = 0; r < chunk.size(); r++) {
            toks.add(chunk.get(r).sample());
            des[r] = chunk.get(r).desirable() ? 1.0f : 0.0f;
        }
        SftBatch b = buildPaddedSftBatch(toks, bucketLen, inType, padTokenId);
        if (b == null) return null;
        return new KtoBatch(
                b.inputIds(), b.targetIds(), b.lossMask(), b.attentionMask(),
                Nd4j.createFromArray(des).castTo(DataType.FLOAT));
    }

    private static int maxKtoLength(List<KtoExample> examples) {
        int max = 1;
        for (KtoExample ex : examples) {
            if (ex != null && ex.sample().inputIds().length > max) max = ex.sample().inputIds().length;
        }
        return max;
    }

    /**
     * Encodes text with a HuggingFace/SentencePiece {@link Tokenizer} when available,
     * falling back to deterministic UTF-8 byte encoding (shifted +1 so 0 remains pad).
     */
    public static int[] encode(String text, Tokenizer tokenizer, int maxLen) {
        if (text == null || text.isEmpty()) return new int[0];
        if (tokenizer != null) {
            try {
                Encoding enc = tokenizer.encode(text, false);
                int[] ids = enc.getIds();
                if (ids != null && ids.length > 0) {
                    return ids.length > maxLen ? Arrays.copyOf(ids, maxLen) : ids;
                }
            } catch (Exception ignored) {
                // Fall back to byte encoding.
            }
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        int len = Math.min(maxLen, bytes.length);
        int[] out = new int[len];
        for (int i = 0; i < len; i++) {
            out[i] = (bytes[i] & 0xFF) + 1;
        }
        return out;
    }

    public static String decode(int[] tokenIds, Tokenizer tokenizer) {
        if (tokenIds == null || tokenIds.length == 0) return "";
        if (tokenizer != null) {
            try {
                return tokenizer.decode(tokenIds, true);
            } catch (Exception ignored) {
                // Fall back to byte decode.
            }
        }
        byte[] bytes = new byte[tokenIds.length];
        int count = 0;
        for (int id : tokenIds) {
            if (id > 0 && id <= 256) {
                bytes[count++] = (byte) (id - 1);
            }
        }
        return new String(bytes, 0, count, StandardCharsets.UTF_8);
    }

    private static <T> SplitResult<T> splitDeterministically(List<T> all,
                                                             double valSplitRatio,
                                                             long seed,
                                                             int rawRows,
                                                             int dedupDropped,
                                                             int filteredDropped) {
        if (all.size() <= 1 || valSplitRatio <= 0.0) {
            return new SplitResult<>(new ArrayList<>(all), Collections.emptyList(), rawRows, dedupDropped, filteredDropped);
        }
        List<T> shuffled = new ArrayList<>(all);
        Collections.shuffle(shuffled, new Random(seed));
        int valCount = Math.max(1, Math.min(shuffled.size() - 1, (int) Math.round(shuffled.size() * Math.min(0.5, valSplitRatio))));
        List<T> val = new ArrayList<>(shuffled.subList(0, valCount));
        List<T> train = new ArrayList<>(shuffled.subList(valCount, shuffled.size()));
        return new SplitResult<>(train, val, rawRows, dedupDropped, filteredDropped);
    }

    private static int commonPrefixLength(int[] a, int[] b) {
        int lim = Math.min(a.length, b.length);
        int i = 0;
        while (i < lim && a[i] == b[i]) i++;
        return i;
    }

    private static boolean hasNonBlank(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return child != null && child.isTextual() && !child.asText().isBlank();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v;
        }
        return null;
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

    private static void closeQuietly(INDArray arr) {
        if (arr != null) {
            try {
                arr.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }
}
