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
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Read-only request budget preflight estimator for native {@code CHAT_MODEL} pipelines.
 *
 * <p>Covers text, image, and PDF inputs without making any provider network request or mutating
 * project state. Honors the optional v1 {@code params.budget} contract, accounts for serialized
 * {@code jsonSchema} token and wire-transport overhead, and validates
 * {@code selection.requireSupported("json_schema")} before execution.</p>
 */
public final class ReaderRequestBudget {
    public static final int SCHEMA_VERSION = 1;
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();
    private static final int JSON_ENVELOPE_OVERHEAD_BYTES = 512;
    private static final int JSON_SCHEMA_WRAPPER_OVERHEAD_BYTES = 192;
    private static final int DEFAULT_IMAGE_DIM_FALLBACK = 1024;
    private static final int DEFAULT_MAX_IMAGES = 20;
    private static final long DEFAULT_MAX_TRANSPORT_BYTES = 32L * 1024L * 1024L;
    private static final double DEFAULT_HEADROOM_PERCENT = 10.0;

    private ReaderRequestBudget() { }

    public static Map<String, Object> estimate(
            Path root,
            UnifiedPipelineDefinition definition,
            Map<String, Object> input,
            boolean product) throws IOException {
        return estimate(root, definition, input, Map.of(), product);
    }

    public static Map<String, Object> estimate(
            Path root,
            UnifiedPipelineDefinition definition,
            Map<String, Object> input,
            Map<String, Object> budget,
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

        Set<String> allUnavailable = new LinkedHashSet<>();
        Set<String> allReasons = new LinkedHashSet<>();
        BudgetSpec budgetSpec = parseBudget(budget, allUnavailable);

        var plan = ChatPipelineComposition.containsChat(definition)
                ? ChatPipelineComposition.plan(definition)
                : new ChatPipelineComposition.Plan(List.of(new ChatPipelineComposition.Stage(
                        "chat", List.of("pipeline_input"), Map.of(), definition)), "chat");

        Map<String, Map<String, Object>> preview = new LinkedHashMap<>();
        preview.put("pipeline_input", safeInput);

        List<Map<String, Object>> stageBudgets = new ArrayList<>();
        long totalEstimatedInputTokens = 0L;
        long totalEstimatedOutputTokens = 0L;
        long totalReservedOutputTokens = 0L;
        long totalEstimatedTransportBytes = 0L;
        long totalJsonSchemaTokens = 0L;
        long totalJsonSchemaBytes = 0L;
        Long minContextTokens = null;
        Long minOutputTokens = null;
        long minMaxImageBytes = Long.MAX_VALUE;
        int minMaxResponseChars = Integer.MAX_VALUE;
        int minMaxInputChars = Integer.MAX_VALUE;
        String aggregateSource = null;
        List<String> allWarnings = new ArrayList<>();

        for (var stage : plan.stages()) {
            var single = stage.definition();
            Map<String, Object> options = new LinkedHashMap<>();
            if (single.getModelBindings() != null) options.put("modelBindings", single.getModelBindings());
            if (single.getModelDefinitions() != null) options.put("modelDefinitions", single.getModelDefinitions());
            Map<String, Object> processor = new LinkedHashMap<>(
                    single.getProcessor() == null ? Map.of() : single.getProcessor());
            if (runPromptCacheKey != null) processor.put("promptCacheKey", runPromptCacheKey);
            if (runPromptCacheRetention != null) processor.put("promptCacheRetention", runPromptCacheRetention);
            if (runCredentialName != null) processor.put("credentialName", runCredentialName);
            var pipeline = new LocalCrawlCapabilities.ResolvedPipeline(
                    single.getPipelineId(), "chat_model", "none", "chat_model", 0, 0, options, processor);

            Map<String, Object> stageInput = ChatPipelineComposition.input(stage, preview);
            StageEstimate stageEstimate = estimateStage(
                    normalizedRoot, stage.name(), pipeline, stageInput, budgetSpec, product);
            stageBudgets.add(stageEstimate.stageMap);

            totalEstimatedInputTokens = saturatingAdd(totalEstimatedInputTokens, stageEstimate.estimatedInputTokens);
            totalEstimatedOutputTokens = saturatingAdd(totalEstimatedOutputTokens, stageEstimate.estimatedOutputTokens);
            totalReservedOutputTokens = saturatingAdd(totalReservedOutputTokens, stageEstimate.reservedOutputTokens);
            totalEstimatedTransportBytes = saturatingAdd(totalEstimatedTransportBytes, stageEstimate.estimatedTransportBytes);
            totalJsonSchemaTokens = saturatingAdd(totalJsonSchemaTokens, stageEstimate.jsonSchemaTokens);
            totalJsonSchemaBytes = saturatingAdd(totalJsonSchemaBytes, stageEstimate.jsonSchemaBytes);
            if (stageEstimate.contextTokens != null) {
                minContextTokens = minContextTokens == null
                        ? stageEstimate.contextTokens
                        : Math.min(minContextTokens, stageEstimate.contextTokens);
            }
            if (stageEstimate.outputTokens != null) {
                minOutputTokens = minOutputTokens == null
                        ? stageEstimate.outputTokens
                        : Math.min(minOutputTokens, stageEstimate.outputTokens);
            }
            minMaxImageBytes = Math.min(minMaxImageBytes, stageEstimate.maxImageBytes);
            minMaxResponseChars = Math.min(minMaxResponseChars, stageEstimate.maxResponseChars);
            minMaxInputChars = Math.min(minMaxInputChars, stageEstimate.maxInputChars);
            aggregateSource = mergeSources(aggregateSource, stageEstimate.limitSource);

            allUnavailable.addAll(stageEstimate.unavailable);
            allReasons.addAll(stageEstimate.reasons);
            allWarnings.addAll(stageEstimate.warnings);

            preview.put(stage.name(), Map.of("text", "intermediate text"));
        }

        boolean fits = allUnavailable.isEmpty() && allReasons.isEmpty();

        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("contextTokens", minContextTokens);
        limits.put("outputTokens", minOutputTokens);
        limits.put("maxImages", budgetSpec.maxImages);
        limits.put("maxImageBytes", minMaxImageBytes == Long.MAX_VALUE ? 7L * 1024L * 1024L : minMaxImageBytes);
        limits.put("maxTransportBytes", budgetSpec.maxTransportBytes);
        limits.put("maxResponseChars", minMaxResponseChars == Integer.MAX_VALUE ? 4_000_000 : minMaxResponseChars);
        limits.put("maxInputChars", minMaxInputChars == Integer.MAX_VALUE ? 1_000_000 : minMaxInputChars);
        limits.put("source", aggregateSource == null ? "unknown" : aggregateSource);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("schemaVersion", SCHEMA_VERSION);
        result.put("fits", fits);
        result.put("unavailable", List.copyOf(allUnavailable));
        result.put("reasons", List.copyOf(allReasons));
        result.put("limits", Collections.unmodifiableMap(limits));
        result.put("estimatedInputTokens", totalEstimatedInputTokens);
        result.put("reservedOutputTokens", totalReservedOutputTokens);
        result.put("estimatedOutputTokens", totalEstimatedOutputTokens);
        result.put("reasoningAllowance", budgetSpec.reasoningTokens);
        result.put("estimatedTransportBytes", totalEstimatedTransportBytes);
        result.put("estimateOnly", true);

        result.put("pipelineId", definition.getPipelineId());
        result.put("readOnly", true);
        result.put("stageCount", stageBudgets.size());
        result.put("jsonSchemaEstimatedTokens", totalJsonSchemaTokens);
        result.put("jsonSchemaBytes", totalJsonSchemaBytes);
        long effectiveWindow = minContextTokens != null ? minContextTokens : ModelContextWindows.DEFAULT_CONTEXT_WINDOW;
        result.put("contextWindowTokens", effectiveWindow);
        result.put("estimatedHeadroomTokens", effectiveWindow - totalEstimatedInputTokens);
        result.put("withinBudget", fits);
        result.put("warnings", List.copyOf(allWarnings));

        if (!stageBudgets.isEmpty()) {
            Map<String, Object> first = stageBudgets.get(0);
            result.put("provider", first.get("provider"));
            result.put("model", first.get("model"));
            if (stageBudgets.size() == 1) {
                result.put("protocol", first.get("protocol"));
                if (first.containsKey("credentialName")) result.put("credentialName", first.get("credentialName"));
                result.put("inputKind", first.get("inputKind"));
                result.put("hasJsonSchema", first.get("hasJsonSchema"));
                result.put("jsonSchemaChars", first.get("jsonSchemaChars"));
                if (first.containsKey("pdf")) result.put("pdf", first.get("pdf"));
                if (first.containsKey("image")) result.put("image", first.get("image"));
                if (first.containsKey("text")) result.put("text", first.get("text"));
            }
        }
        result.put("stages", List.copyOf(stageBudgets));
        return Collections.unmodifiableMap(result);
    }

    private record BudgetSpec(
            boolean provided,
            int maxImages,
            long maxTransportBytes,
            double headroomPercent,
            long reasoningTokens,
            double ocrTokensPerMegapixel,
            Long contextTokens,
            Long outputTokens) {
    }

    private record StageEstimate(
            Map<String, Object> stageMap,
            long estimatedInputTokens,
            long estimatedOutputTokens,
            long reservedOutputTokens,
            long estimatedTransportBytes,
            long jsonSchemaTokens,
            long jsonSchemaBytes,
            Long contextTokens,
            Long outputTokens,
            long maxImageBytes,
            int maxResponseChars,
            int maxInputChars,
            String limitSource,
            List<String> unavailable,
            List<String> reasons,
            List<String> warnings) {
    }

    private static BudgetSpec parseBudget(Map<String, Object> budget, Set<String> unavailable) {
        if (budget == null || budget.isEmpty()) {
            return new BudgetSpec(false, DEFAULT_MAX_IMAGES, DEFAULT_MAX_TRANSPORT_BYTES,
                    DEFAULT_HEADROOM_PERCENT, 0L, 0.0, null, null);
        }
        Long schemaVersion = parseOptionalLong(budget, "schemaVersion", false, unavailable);
        if (schemaVersion == null || schemaVersion != SCHEMA_VERSION) {
            unavailable.add("budget.schemaVersion must be 1");
        }
        Long maxImagesRaw = parseRequiredLong(budget, "maxImages", 1L, Integer.MAX_VALUE, unavailable);
        Long maxTransportRaw = parseRequiredLong(budget, "maxTransportBytes", 1L, Long.MAX_VALUE, unavailable);
        Double headroomRaw = parseRequiredDouble(budget, "headroomPercent", 0.0, 99.0, unavailable);
        Long reasoningRaw = parseRequiredLong(budget, "reasoningTokens", 0L, Long.MAX_VALUE, unavailable);
        Double ocrPerMpRaw = parseRequiredDouble(budget, "ocrTokensPerMegapixel", 0.0001, 1_000_000.0, unavailable);
        Long contextOverride = parseOptionalLong(budget, "contextTokens", true, unavailable);
        Long outputOverride = parseOptionalLong(budget, "outputTokens", true, unavailable);

        return new BudgetSpec(
                true,
                maxImagesRaw != null ? maxImagesRaw.intValue() : DEFAULT_MAX_IMAGES,
                maxTransportRaw != null ? maxTransportRaw : DEFAULT_MAX_TRANSPORT_BYTES,
                headroomRaw != null ? headroomRaw : DEFAULT_HEADROOM_PERCENT,
                reasoningRaw != null ? reasoningRaw : 0L,
                ocrPerMpRaw != null ? ocrPerMpRaw : 0.0,
                contextOverride,
                outputOverride);
    }

    private static Long parseRequiredLong(Map<String, Object> budget, String key, long min, long max,
                                          Set<String> unavailable) {
        Object raw = budget.get(key);
        if (raw == null) {
            unavailable.add("budget." + key + " is required");
            return null;
        }
        Long parsed = asWholeLong(raw);
        if (parsed == null || parsed < min || parsed > max) {
            unavailable.add("budget." + key + " must be an integer between " + min + " and " + max);
            return null;
        }
        return parsed;
    }

    private static Double parseRequiredDouble(Map<String, Object> budget, String key, double min, double max,
                                              Set<String> unavailable) {
        Object raw = budget.get(key);
        if (raw == null) {
            unavailable.add("budget." + key + " is required");
            return null;
        }
        Double parsed = asFiniteDouble(raw);
        if (parsed == null || parsed < min || parsed > max) {
            unavailable.add("budget." + key + " must be a number between " + min + " and " + max);
            return null;
        }
        return parsed;
    }

    private static Long parseOptionalLong(Map<String, Object> budget, String key, boolean requirePositive,
                                          Set<String> unavailable) {
        if (!budget.containsKey(key) || budget.get(key) == null) {
            return null;
        }
        Long parsed = asWholeLong(budget.get(key));
        if (parsed == null || (requirePositive && parsed < 1L)) {
            unavailable.add("budget." + key + " must be a positive integer");
            return null;
        }
        return parsed;
    }

    private static Long asWholeLong(Object raw) {
        if (raw instanceof Byte || raw instanceof Short || raw instanceof Integer || raw instanceof Long) {
            return ((Number) raw).longValue();
        }
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isFinite(d) && d == Math.rint(d) && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) {
                return (long) d;
            }
            return null;
        }
        if (raw instanceof String s) {
            String trimmed = s.trim();
            if (trimmed.isEmpty()) return null;
            try {
                return Long.parseLong(trimmed);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Double asFiniteDouble(Object raw) {
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? d : null;
        }
        if (raw instanceof String s) {
            String trimmed = s.trim();
            if (trimmed.isEmpty()) return null;
            try {
                double d = Double.parseDouble(trimmed);
                return Double.isFinite(d) ? d : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static StageEstimate estimateStage(
            Path root,
            String stageName,
            LocalCrawlCapabilities.ResolvedPipeline pipeline,
            Map<String, Object> input,
            BudgetSpec budgetSpec,
            boolean product) throws IOException {
        NativeChatModels.Selection selection = ChatModelPipelineRunner.preflightAndResolve(
                root, pipeline, input, product, false);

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

        List<String> unavailable = new ArrayList<>();
        List<String> reasons = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        int maxInputChars = ChatModelPipelineRunner.intOption(pipeline, "maxInputChars", 1_000_000, 1_000, 10_000_000);
        int maxResponseChars = ChatModelPipelineRunner.intOption(pipeline, "maxResponseChars", 4_000_000, 1_000, 20_000_000);
        long maxImageBytes = ChatModelPipelineRunner.longOption(pipeline, "maxImageBytes", 7L * 1024L * 1024L,
                64L * 1024L, 32L * 1024L * 1024L);
        int maxImageDimension = ChatModelPipelineRunner.optionalIntOption(pipeline, "maxImageDimension", 64, 16_384);

        String inputKind;
        long inputTokens = 0L;
        long inputTransportBytes = 0L;
        int imageCount = 0;
        Map<String, Object> textInfo = null;
        Map<String, Object> imageInfo = null;
        Map<String, Object> pdfInfo = null;

        if (input.containsKey("text")) {
            inputKind = "text";
            String text = (String) input.get("text");
            long bytes = utf8Bytes(text);
            if (text.length() > maxInputChars) {
                String msg = "maxInputChars: text input length " + text.length() + " exceeds maxInputChars=" + maxInputChars;
                reasons.add(msg);
                warnings.add(msg);
            }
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
                    String msg = "maxInputChars: text input length " + text.length() + " exceeds maxInputChars=" + maxInputChars;
                    reasons.add(msg);
                    warnings.add(msg);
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
                imageCount = 1;
                long rawBytes = Files.size(file);
                long base64Bytes = ((rawBytes + 2L) / 3L) * 4L;
                int[] dims = readImageDimensions(file);
                int width = dims[0];
                int height = dims[1];
                int[] effective = scaledDimensions(width, height, maxImageDimension);
                inputTokens = estimateImageTokens(effective[0], effective[1], budgetSpec.ocrTokensPerMegapixel);
                inputTransportBytes = base64Bytes;
                if (rawBytes > maxImageBytes && maxImageDimension <= 0) {
                    String msg = "maxImageBytes: image size " + rawBytes + " bytes exceeds maxImageBytes=" + maxImageBytes;
                    reasons.add(msg);
                    warnings.add(msg);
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
                imageCount = selectedCount;
                int batches = (selectedCount + batchSize - 1) / batchSize;
                int estWidth = Math.round(8.5f * dpi);
                int estHeight = Math.round(11.0f * dpi);
                int[] effective = scaledDimensions(estWidth, estHeight, maxImageDimension);
                long tokensPerPage = estimateImageTokens(effective[0], effective[1], budgetSpec.ocrTokensPerMegapixel);
                long estPngBytesPerPage = Math.min(maxImageBytes,
                        Math.max(128L * 1024L, ((long) effective[0] * effective[1]) / 3L));
                long base64BytesPerPage = ((estPngBytesPerPage + 2L) / 3L) * 4L;
                inputTokens = tokensPerPage * selectedCount;
                inputTransportBytes = base64BytesPerPage * selectedCount;
                Map<String, Object> pdf = new LinkedHashMap<>();
                pdf.put("totalPages", pages.totalPages());
                pdf.put("selectedPages", selectedCount);
                pdf.put("batches", batches);
                pdf.put("pageBatchSize", batchSize);
                pdf.put("pdfRenderDpi", dpi);
                pdf.put("estimatedPageWidth", effective[0]);
                pdf.put("estimatedPageHeight", effective[1]);
                pdf.put("estimatedTokensPerPage", tokensPerPage);
                pdf.put("estimatedBase64BytesPerPage", base64BytesPerPage);
                pdfInfo = Map.copyOf(pdf);
            }
        }

        long estimatedInputTokens = systemTokens + promptTokens + jsonSchemaTokens + inputTokens;
        long estimatedTransportBytes = JSON_ENVELOPE_OVERHEAD_BYTES
                + systemBytes + promptBytes + jsonSchemaTransportBytes + inputTransportBytes;

        boolean knownModel = ModelContextWindows.isKnown(selection.provider(), selection.model());
        Long contextTokens;
        String contextSource;
        if (budgetSpec.contextTokens != null) {
            contextTokens = budgetSpec.contextTokens;
            contextSource = "budget";
        } else if (knownModel) {
            contextTokens = (long) ModelContextWindows.getContextWindow(selection.provider(), selection.model());
            contextSource = "catalog";
        } else {
            contextTokens = null;
            contextSource = "unknown";
            unavailable.add("Unknown model context window for " + selection.provider() + "/" + selection.model()
                    + "; supply budget.contextTokens");
        }

        Long outputTokens;
        String outputSource;
        if (budgetSpec.outputTokens != null) {
            outputTokens = budgetSpec.outputTokens;
            outputSource = "budget";
        } else if (knownModel) {
            outputTokens = (long) ModelContextWindows.getMaxOutputTokens(selection.provider(), selection.model());
            outputSource = "catalog";
        } else {
            outputTokens = null;
            outputSource = "unknown";
            unavailable.add("Unknown model output token limit for " + selection.provider() + "/" + selection.model()
                    + "; supply budget.outputTokens");
        }
        String limitSource = mergeSources(contextSource, outputSource);

        long estimatedOutputTokens = Math.max(256L, Math.min(4_096L,
                inputTokens / 2L + (jsonSchemaTokens > 0L ? 256L : 512L)));
        long reservedOutputTokens = saturatingAdd(estimatedOutputTokens, budgetSpec.reasoningTokens);

        if (imageCount > budgetSpec.maxImages) {
            String msg = "maxImages: request contains " + imageCount + " image(s), exceeding maxImages="
                    + budgetSpec.maxImages;
            reasons.add(msg);
            warnings.add(msg);
        }
        if (estimatedTransportBytes > budgetSpec.maxTransportBytes) {
            String msg = "maxTransportBytes: estimated transport (" + estimatedTransportBytes
                    + " bytes) exceeds maxTransportBytes=" + budgetSpec.maxTransportBytes;
            reasons.add(msg);
            warnings.add(msg);
        }
        if (outputTokens != null && reservedOutputTokens > outputTokens) {
            String msg = "outputTokens: reserved output + reasoning tokens (" + reservedOutputTokens
                    + ") exceed outputTokens=" + outputTokens;
            reasons.add(msg);
            warnings.add(msg);
        }
        long estimatedOutputChars = estimatedOutputTokens * 4L;
        if (estimatedOutputChars > maxResponseChars || jsonSchemaChars > maxResponseChars) {
            String msg = "maxResponseChars: estimated response (~" + estimatedOutputChars
                    + " chars) exceeds maxResponseChars=" + maxResponseChars;
            reasons.add(msg);
            warnings.add(msg);
        }
        if (contextTokens != null) {
            long headroomTokens = Math.round(Math.ceil(contextTokens * (budgetSpec.headroomPercent / 100.0)));
            long totalDemand = saturatingAdd(saturatingAdd(estimatedInputTokens, reservedOutputTokens), headroomTokens);
            if (totalDemand > contextTokens) {
                String msg = "contextTokens: estimated input (" + estimatedInputTokens
                        + ") + reserved output (" + reservedOutputTokens
                        + ") + headroom (" + headroomTokens + ") = " + totalDemand
                        + " exceeds contextTokens=" + contextTokens;
                reasons.add(msg);
                warnings.add(msg);
            } else if (estimatedInputTokens > (long) (contextTokens * 0.85)) {
                warnings.add("Estimated input tokens (" + estimatedInputTokens
                        + ") exceed 85% of model context window (" + contextTokens + ")");
            }
        }

        boolean stageFits = unavailable.isEmpty() && reasons.isEmpty();
        long effectiveWindow = contextTokens != null ? contextTokens : ModelContextWindows.DEFAULT_CONTEXT_WINDOW;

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
        stage.put("estimatedOutputTokens", estimatedOutputTokens);
        stage.put("reservedOutputTokens", reservedOutputTokens);
        stage.put("reasoningAllowance", budgetSpec.reasoningTokens);
        stage.put("estimatedTransportBytes", estimatedTransportBytes);
        stage.put("contextWindowTokens", effectiveWindow);
        stage.put("estimatedHeadroomTokens", effectiveWindow - estimatedInputTokens);
        stage.put("maxResponseChars", maxResponseChars);
        stage.put("fits", stageFits);
        stage.put("withinBudget", stageFits);
        stage.put("unavailable", List.copyOf(unavailable));
        stage.put("reasons", List.copyOf(reasons));
        stage.put("warnings", List.copyOf(warnings));
        if (textInfo != null) stage.put("text", textInfo);
        if (imageInfo != null) stage.put("image", imageInfo);
        if (pdfInfo != null) stage.put("pdf", pdfInfo);

        return new StageEstimate(
                Collections.unmodifiableMap(stage),
                estimatedInputTokens,
                estimatedOutputTokens,
                reservedOutputTokens,
                estimatedTransportBytes,
                jsonSchemaTokens,
                jsonSchemaBytes,
                contextTokens,
                outputTokens,
                maxImageBytes,
                maxResponseChars,
                maxInputChars,
                limitSource,
                List.copyOf(unavailable),
                List.copyOf(reasons),
                List.copyOf(warnings));
    }

    private static String mergeSources(String first, String second) {
        if (first == null) return second;
        if (second == null || first.equals(second)) return first;
        if ("unknown".equals(first) || "unknown".equals(second)) return "unknown";
        return "budget+catalog";
    }

    private static long saturatingAdd(long a, long b) {
        return Long.MAX_VALUE - a < b ? Long.MAX_VALUE : a + b;
    }

    static long estimateTextTokens(String text, long utf8Bytes) {
        if (text == null || text.isEmpty()) return 0L;
        long byChars = (text.length() + 3L) / 4L;
        long byBytes = (utf8Bytes + 2L) / 3L;
        return Math.max(byChars, byBytes);
    }

    static long estimateImageTokens(int width, int height) {
        return estimateImageTokens(width, height, 0.0);
    }

    static long estimateImageTokens(int width, int height, double ocrTokensPerMegapixel) {
        int w = Math.max(1, width);
        int h = Math.max(1, height);
        if (ocrTokensPerMegapixel > 0.0) {
            double megapixels = (w * (double) h) / 1_000_000.0;
            return Math.max(85L, Math.round(Math.ceil(megapixels * ocrTokensPerMegapixel)));
        }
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
