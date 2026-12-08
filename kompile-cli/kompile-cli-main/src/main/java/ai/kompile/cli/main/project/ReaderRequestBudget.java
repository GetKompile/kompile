/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.project;

import ai.kompile.core.llm.ModelContextWindows;
import ai.kompile.pipeline.serving.definition.ChatPipelineComposition;
import ai.kompile.pipeline.serving.definition.PipelineDefinitionValidator;
import ai.kompile.pipeline.serving.definition.UnifiedPipelineDefinition;
import ai.kompile.utils.NativeImageInfo;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only request budget preflight estimator for native {@code CHAT_MODEL} pipelines.
 *
 * <p>Covers text, image, and PDF inputs without making any provider network request or mutating
 * project state. Accounts for serialized {@code jsonSchema} token and wire-transport overhead
 * and validates {@code selection.requireSupported("json_schema")} before execution.</p>
 */
public final class ReaderRequestBudget {
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();
    private static final int JSON_ENVELOPE_OVERHEAD_BYTES = 512;
    private static final int JSON_SCHEMA_WRAPPER_OVERHEAD_BYTES = 192;
    private static final int DEFAULT_IMAGE_DIM_FALLBACK = 1024;

    private ReaderRequestBudget() { }

    public static Map<String, Object> estimate(
            Path root,
            UnifiedPipelineDefinition definition,
            Map<String, Object> input,
            boolean product) throws IOException {
        var validation = PipelineDefinitionValidator.validate(definition);
        if (!validation.valid() || !PipelineDefinitionValidator.isChatModel(definition)) {
            throw new IllegalArgumentException(
                    "Invalid host chat definition: " + String.join("; ", validation.errors()));
        }
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Map<String, Object> safeInput = input == null ? Map.of() : input;
        if (definition.getInputs() != null) {
            for (var entry : definition.getInputs().entrySet()) {
                if (entry.getValue().isRequired() && !safeInput.containsKey(entry.getKey())) {
                    throw new IOException("Missing required CHAT_MODEL input: " + entry.getKey());
                }
            }
        }
        String runPromptCacheKey = ChatModelPipelineRunner.optionalNonBlankInputString(safeInput, "promptCacheKey");
        String runPromptCacheRetention = NativeChatModels.normalizePromptCacheRetention(
                ChatModelPipelineRunner.optionalNonBlankInputString(safeInput, "promptCacheRetention"));
        String runCredentialName = ChatModelPipelineRunner.optionalNonBlankInputString(safeInput, "credentialName");

        var plan = ChatPipelineComposition.containsChat(definition)
                ? ChatPipelineComposition.plan(definition)
                : new ChatPipelineComposition.Plan(List.of(new ChatPipelineComposition.Stage(
                        "chat", List.of("pipeline_input"), Map.of(), definition)), "chat");

        Map<String, Map<String, Object>> preview = new LinkedHashMap<>();
        preview.put("pipeline_input", safeInput);

        List<Map<String, Object>> stageBudgets = new ArrayList<>();
        long totalEstimatedInputTokens = 0L;
        long totalEstimatedTransportBytes = 0L;
        long totalJsonSchemaTokens = 0L;
        long totalJsonSchemaBytes = 0L;
        long minContextWindow = Long.MAX_VALUE;
        boolean allWithinBudget = true;
        List<String> allWarnings = new ArrayList<>();

        for (var stage : plan.stages()) {
            var single = stage.definition();
            Map<String, Object> options = new LinkedHashMap<>();
            if (single.getModelBindings() != null) options.put("modelBindings", single.getModelBindings());
            if (single.getModelDefinitions() != null) options.put("modelDefinitions", single.getModelDefinitions());
            if (single.getModelSetId() != null) options.put("modelSetId", single.getModelSetId());
            Map<String, Object> stageProcessor = new LinkedHashMap<>(single.getProcessor());
            if (runPromptCacheKey != null) stageProcessor.put("promptCacheKey", runPromptCacheKey);
            if (runPromptCacheRetention != null) stageProcessor.put("promptCacheRetention", runPromptCacheRetention);
            if (runCredentialName != null) stageProcessor.put("credentialName", runCredentialName);

            var pipeline = new LocalCrawlCapabilities.ResolvedPipeline(
                    single.getPipelineId(), "LLM", "auto", "no-op",
                    0, 0, options, Map.copyOf(stageProcessor));

            Map<String, Object> stageInput = ChatPipelineComposition.input(stage, preview);
            Map<String, Object> stageBudget = estimateStage(normalizedRoot, stage.name(), pipeline, stageInput, product);
            stageBudgets.add(stageBudget);

            totalEstimatedInputTokens += ((Number) stageBudget.get("estimatedInputTokens")).longValue();
            totalEstimatedTransportBytes += ((Number) stageBudget.get("estimatedTransportBytes")).longValue();
            totalJsonSchemaTokens += ((Number) stageBudget.get("jsonSchemaEstimatedTokens")).longValue();
            totalJsonSchemaBytes += ((Number) stageBudget.get("jsonSchemaBytes")).longValue();
            long stageContext = ((Number) stageBudget.get("contextWindowTokens")).longValue();
            if (stageContext > 0L) minContextWindow = Math.min(minContextWindow, stageContext);
            if (!Boolean.TRUE.equals(stageBudget.get("withinBudget"))) allWithinBudget = false;
            @SuppressWarnings("unchecked")
            List<String> stageWarnings = (List<String>) stageBudget.get("warnings");
            if (stageWarnings != null) allWarnings.addAll(stageWarnings);

            preview.put(stage.name(), Map.of("text", "intermediate text"));
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("pipelineId", definition.getPipelineId());
        result.put("readOnly", true);
        result.put("stageCount", stageBudgets.size());
        result.put("estimatedInputTokens", totalEstimatedInputTokens);
        result.put("estimatedTransportBytes", totalEstimatedTransportBytes);
        result.put("jsonSchemaEstimatedTokens", totalJsonSchemaTokens);
        result.put("jsonSchemaBytes", totalJsonSchemaBytes);
        long effectiveWindow = minContextWindow == Long.MAX_VALUE ? ModelContextWindows.DEFAULT_CONTEXT_WINDOW : minContextWindow;
        result.put("contextWindowTokens", effectiveWindow);
        result.put("estimatedHeadroomTokens", effectiveWindow - totalEstimatedInputTokens);
        result.put("withinBudget", allWithinBudget);
        result.put("warnings", List.copyOf(allWarnings));
        if (stageBudgets.size() == 1) {
            Map<String, Object> only = stageBudgets.get(0);
            result.put("provider", only.get("provider"));
            result.put("model", only.get("model"));
            result.put("protocol", only.get("protocol"));
            if (only.containsKey("credentialName")) result.put("credentialName", only.get("credentialName"));
            result.put("inputKind", only.get("inputKind"));
            result.put("hasJsonSchema", only.get("hasJsonSchema"));
            result.put("jsonSchemaChars", only.get("jsonSchemaChars"));
            if (only.containsKey("pdf")) result.put("pdf", only.get("pdf"));
            if (only.containsKey("image")) result.put("image", only.get("image"));
            if (only.containsKey("text")) result.put("text", only.get("text"));
        }
        result.put("stages", List.copyOf(stageBudgets));
        return Map.copyOf(result);
    }

    private static Map<String, Object> estimateStage(
            Path root,
            String stageName,
            LocalCrawlCapabilities.ResolvedPipeline pipeline,
            Map<String, Object> input,
            boolean product) throws IOException {
        NativeChatModels.Selection selection = ChatModelPipelineRunner.preflightAndResolve(root, pipeline, input, product);

        Object schemaObj = pipeline.processor().get("jsonSchema");
        if (schemaObj == null) schemaObj = pipeline.chunkerOptions().get("jsonSchema");
        String operation = ChatModelPipelineRunner.stringOption(pipeline, "operation", null);
        boolean hasJsonSchema = schemaObj != null || "json_schema".equals(operation);
        if (hasJsonSchema) {
            selection.requireSupported("json_schema");
        }

        String systemPrompt = ChatModelPipelineRunner.stringOption(pipeline, "systemPrompt",
                ChatModelPipelineRunner.DEFAULT_SYSTEM_PROMPT);
        String promptTemplate = ChatModelPipelineRunner.stringOption(pipeline, "prompt", "");

        long systemBytes = utf8Bytes(systemPrompt);
        long promptBytes = utf8Bytes(promptTemplate);
        long systemTokens = estimateTextTokens(systemPrompt, systemBytes);
        long promptTokens = estimateTextTokens(promptTemplate, promptBytes);

        long jsonSchemaChars = 0L;
        long jsonSchemaBytes = 0L;
        long jsonSchemaTokens = 0L;
        long jsonSchemaTransportBytes = 0L;
        if (schemaObj != null) {
            String serializedSchema = MAPPER.writeValueAsString(schemaObj);
            jsonSchemaChars = serializedSchema.length();
            jsonSchemaBytes = utf8Bytes(serializedSchema);
            // Structured-output schemas add grammar/field token overhead on top of raw text tokens.
            jsonSchemaTokens = estimateTextTokens(serializedSchema, jsonSchemaBytes) + 32L;
            jsonSchemaTransportBytes = jsonSchemaBytes + JSON_SCHEMA_WRAPPER_OVERHEAD_BYTES;
        }

        List<String> warnings = new ArrayList<>();
        boolean withinBudget = true;
        int maxInputChars = ChatModelPipelineRunner.intOption(pipeline, "maxInputChars", 1_000_000, 1_000, 10_000_000);
        int maxResponseChars = ChatModelPipelineRunner.intOption(pipeline, "maxResponseChars", 4_000_000, 1_000, 20_000_000);
        long maxImageBytes = ChatModelPipelineRunner.longOption(pipeline, "maxImageBytes", 7L * 1024L * 1024L,
                64L * 1024L, 32L * 1024L * 1024L);
        int maxImageDimension = ChatModelPipelineRunner.optionalIntOption(pipeline, "maxImageDimension", 64, 16_384);

        String inputKind;
        long inputTokens = 0L;
        long inputTransportBytes = 0L;
        Map<String, Object> textInfo = null;
        Map<String, Object> imageInfo = null;
        Map<String, Object> pdfInfo = null;

        if (input.containsKey("text")) {
            inputKind = "text";
            String text = (String) input.get("text");
            long bytes = utf8Bytes(text);
            inputTokens = estimateTextTokens(text, bytes);
            inputTransportBytes = bytes;
            textInfo = Map.of(
                    "chars", text.length(),
                    "bytes", bytes,
                    "estimatedTokens", inputTokens,
                    "maxInputChars", maxInputChars);
        } else {
            Path file = ChatModelPipelineRunner.inputFile(root, input);
            ChatModelPipelineRunner.MediaKind kind = ChatModelPipelineRunner.mediaKind(file);
            if (kind == ChatModelPipelineRunner.MediaKind.TEXT) {
                inputKind = "text";
                String text = Files.readString(file, StandardCharsets.UTF_8);
                long bytes = utf8Bytes(text);
                if (text.length() > maxInputChars) {
                    withinBudget = false;
                    warnings.add("Text input length " + text.length() + " exceeds maxInputChars=" + maxInputChars);
                }
                inputTokens = estimateTextTokens(text, bytes);
                inputTransportBytes = bytes;
                textInfo = Map.of(
                        "chars", text.length(),
                        "bytes", bytes,
                        "estimatedTokens", inputTokens,
                        "maxInputChars", maxInputChars);
            } else if (kind == ChatModelPipelineRunner.MediaKind.IMAGE) {
                inputKind = "image";
                long rawBytes = Files.size(file);
                long base64Bytes = ((rawBytes + 2L) / 3L) * 4L;
                int[] dims = readImageDimensions(file);
                int width = dims[0];
                int height = dims[1];
                int[] effective = scaledDimensions(width, height, maxImageDimension);
                inputTokens = estimateImageTokens(effective[0], effective[1]);
                inputTransportBytes = base64Bytes;
                if (rawBytes > maxImageBytes && maxImageDimension <= 0) {
                    withinBudget = false;
                    warnings.add("Image size " + rawBytes + " bytes exceeds maxImageBytes=" + maxImageBytes);
                }
                Map<String, Object> img = new LinkedHashMap<>();
                img.put("rawBytes", rawBytes);
                img.put("base64Bytes", base64Bytes);
                img.put("maxImageBytes", maxImageBytes);
                img.put("width", width);
                img.put("height", height);
                img.put("effectiveWidth", effective[0]);
                img.put("effectiveHeight", effective[1]);
                if (maxImageDimension > 0) img.put("maxImageDimension", maxImageDimension);
                img.put("estimatedTokens", inputTokens);
                imageInfo = Map.copyOf(img);
            } else {
                inputKind = "pdf";
                int maxPages = ChatModelPipelineRunner.intOption(pipeline, "maxPages", 20, 1, Integer.MAX_VALUE);
                int batchSize = ChatModelPipelineRunner.intOption(pipeline, "pageBatchSize", 1, 1, 20);
                int dpi = ChatModelPipelineRunner.intOption(pipeline, "pdfRenderDpi", 144, 72, 300);
                ChatModelPipelineRunner.PdfPageSelection pages = ChatModelPipelineRunner.selectPdfPages(
                        ChatModelPipelineRunner.pdfPageCount(file), maxPages,
                        ChatModelPipelineRunner.pageRangeOption(pipeline));
                int selectedCount = pages.pageNumbers().size();
                int batches = (selectedCount + batchSize - 1) / batchSize;
                // Letter page (8.5x11 in) rendered at configured DPI, capped by maxImageDimension if set.
                int estWidth = Math.round(8.5f * dpi);
                int estHeight = Math.round(11.0f * dpi);
                int[] effective = scaledDimensions(estWidth, estHeight, maxImageDimension);
                long tokensPerPage = estimateImageTokens(effective[0], effective[1]);
                long estPngBytesPerPage = Math.min(maxImageBytes, Math.max(64_000L, (long) effective[0] * effective[1] / 2L));
                long estBase64PerPage = ((estPngBytesPerPage + 2L) / 3L) * 4L;
                inputTokens = tokensPerPage * selectedCount;
                inputTransportBytes = estBase64PerPage * selectedCount;

                Map<String, Object> pdf = new LinkedHashMap<>();
                pdf.put("totalPages", pages.totalPages());
                pdf.put("selectedPageCount", selectedCount);
                pdf.put("selectedPageRange", ChatModelPipelineRunner.formatPageRange(pages.pageNumbers()));
                pdf.put("maxPages", maxPages);
                pdf.put("pageBatchSize", batchSize);
                pdf.put("estimatedBatches", batches);
                pdf.put("pdfRenderDpi", dpi);
                pdf.put("estimatedTokensPerPage", tokensPerPage);
                pdf.put("estimatedTokens", inputTokens);
                if (maxImageDimension > 0) pdf.put("maxImageDimension", maxImageDimension);
                pdfInfo = Map.copyOf(pdf);
            }
        }

        long estimatedInputTokens = systemTokens + promptTokens + inputTokens + jsonSchemaTokens;
        long estimatedTransportBytes = JSON_ENVELOPE_OVERHEAD_BYTES + systemBytes + promptBytes
                + inputTransportBytes + jsonSchemaTransportBytes;
        long contextWindow = ModelContextWindows.getContextWindow(selection.model());
        if (estimatedInputTokens > contextWindow) {
            withinBudget = false;
            warnings.add("Estimated input tokens (" + estimatedInputTokens
                    + ") exceed model context window (" + contextWindow + ")");
        } else if (estimatedInputTokens > (long) (contextWindow * 0.85)) {
            warnings.add("Estimated input tokens (" + estimatedInputTokens
                    + ") exceed 85% of model context window (" + contextWindow + ")");
        }

        Map<String, Object> stage = new LinkedHashMap<>();
        stage.put("stage", stageName);
        stage.put("provider", selection.provider());
        stage.put("model", selection.model());
        stage.put("protocol", selection.protocol());
        String credName = ChatModelPipelineRunner.stringOption(pipeline, "credentialName", null);
        if (credName != null) stage.put("credentialName", credName);
        stage.put("inputKind", inputKind);
        stage.put("hasJsonSchema", hasJsonSchema);
        stage.put("jsonSchemaChars", jsonSchemaChars);
        stage.put("jsonSchemaBytes", jsonSchemaBytes);
        stage.put("jsonSchemaEstimatedTokens", jsonSchemaTokens);
        stage.put("jsonSchemaTransportBytes", jsonSchemaTransportBytes);
        stage.put("systemPromptEstimatedTokens", systemTokens);
        stage.put("promptEstimatedTokens", promptTokens);
        stage.put("inputEstimatedTokens", inputTokens);
        stage.put("estimatedInputTokens", estimatedInputTokens);
        stage.put("estimatedTransportBytes", estimatedTransportBytes);
        stage.put("contextWindowTokens", contextWindow);
        stage.put("estimatedHeadroomTokens", contextWindow - estimatedInputTokens);
        stage.put("maxResponseChars", maxResponseChars);
        stage.put("withinBudget", withinBudget);
        stage.put("warnings", List.copyOf(warnings));
        if (textInfo != null) stage.put("text", textInfo);
        if (imageInfo != null) stage.put("image", imageInfo);
        if (pdfInfo != null) stage.put("pdf", pdfInfo);
        return Map.copyOf(stage);
    }

    static long estimateTextTokens(String text, long utf8Bytes) {
        if (text == null || text.isEmpty()) return 0L;
        // Conservative estimate accounting for multi-byte UTF-8 (CJK/scripts) and JSON punctuation.
        long byChars = (text.length() + 3L) / 4L;
        long byBytes = (utf8Bytes + 2L) / 3L;
        return Math.max(byChars, byBytes);
    }

    static long estimateImageTokens(int width, int height) {
        int w = Math.max(1, width);
        int h = Math.max(1, height);
        long tilesX = (w + 511L) / 512L;
        long tilesY = (h + 511L) / 512L;
        return 85L + 170L * tilesX * tilesY;
    }

    static int[] scaledDimensions(int width, int height, int maxDimension) {
        if (maxDimension <= 0 || (width <= maxDimension && height <= maxDimension)) {
            return new int[]{width, height};
        }
        double scale = Math.min((double) maxDimension / width, (double) maxDimension / height);
        return new int[]{
                Math.max(1, (int) Math.round(width * scale)),
                Math.max(1, (int) Math.round(height * scale))
        };
    }

    private static int[] readImageDimensions(Path file) {
        if (NativeImageInfo.isRunningInNativeImage()) {
            return new int[]{DEFAULT_IMAGE_DIM_FALLBACK, DEFAULT_IMAGE_DIM_FALLBACK};
        }
        try (ImageInputStream in = ImageIO.createImageInputStream(file.toFile())) {
            if (in != null) {
                Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
                if (readers.hasNext()) {
                    ImageReader reader = readers.next();
                    try {
                        reader.setInput(in);
                        int w = reader.getWidth(0);
                        int h = reader.getHeight(0);
                        if (w > 0 && h > 0) return new int[]{w, h};
                    } finally {
                        reader.dispose();
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Fall back to default estimate when header dimensions cannot be read.
        }
        return new int[]{DEFAULT_IMAGE_DIM_FALLBACK, DEFAULT_IMAGE_DIM_FALLBACK};
    }

    private static long utf8Bytes(String value) {
        return value == null || value.isEmpty() ? 0L : value.getBytes(StandardCharsets.UTF_8).length;
    }
}
