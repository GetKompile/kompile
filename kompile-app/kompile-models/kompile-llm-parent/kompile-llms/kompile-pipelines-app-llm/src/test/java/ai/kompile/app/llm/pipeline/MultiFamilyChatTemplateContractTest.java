/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.app.llm.pipeline;

import ai.kompile.utils.LocalModelMetadata;
import org.eclipse.deeplearning4j.llm.tokenizer.ChatTemplate;
import org.eclipse.deeplearning4j.llm.tokenizer.Encoding;
import org.eclipse.deeplearning4j.llm.tokenizer.HuggingFaceTokenizer;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Release-wide contract gate across real upstream HuggingFace {@code chat_template.jinja}
 * fixtures from every shipped model family.
 *
 * <p>Catches three classes of cross-release tokenizer regressions before a model hits Spark
 * or production:</p>
 * <ol>
 *   <li>MiniJinja template compilation/rendering drift (HF v5 sibling {@code chat_template.jinja},
 *       {@code {% generation %}}, {@code namespace()}, {@code is boolean}, {@code | items},
 *       {@code sort(attribute=...)}).</li>
 *   <li>{@link LocalModelMetadata#parseChatTemplate(String)} emitting unsupported or conflicting
 *       {@code templateArguments} (e.g. Qwen4 {@code enable_thinking=true + reasoning_effort=off}
 *       or NemoChonk {@code reasoning_effort=medium}).</li>
 *   <li>Atomic added-token / special-token encoding and stop-token discovery across both
 *       {@code special=true} (Qwen4 {@code <think>}/{@code </think>}) and {@code special=false}
 *       (Qwen3.6/3.8) tokenizer vocabularies.</li>
 * </ol>
 */
class MultiFamilyChatTemplateContractTest {

    record FamilySpec(
            String family,
            String resourceName,
            String bosToken,
            String eosToken,
            String stopToken,
            List<AddedTokenSpec> addedTokens,
            String expectedDefaultSuffix,
            boolean expectedDefaultThinking,
            List<String> expectedControlValues,
            boolean expectsPrefilledThink
    ) {}

    record AddedTokenSpec(int id, String content, boolean special) {}

    static Stream<FamilySpec> families() {
        return Stream.of(
                new FamilySpec(
                        "qwen4",
                        "qwen4.jinja",
                        null,
                        "<|im_end|>",
                        "<|im_end|>",
                        List.of(
                                new AddedTokenSpec(100, "<|endoftext|>", true),
                                new AddedTokenSpec(101, "<|im_start|>", true),
                                new AddedTokenSpec(102, "<|im_end|>", true),
                                new AddedTokenSpec(103, "<think>", true),
                                new AddedTokenSpec(104, "</think>", true),
                                new AddedTokenSpec(105, "<tool_call>", true),
                                new AddedTokenSpec(106, "</tool_call>", true)),
                        "<|im_start|>assistant\n<think>",
                        true,
                        List.of("xhigh", "high", "low", "off"),
                        true),
                new FamilySpec(
                        "qwen38_flash_next",
                        "qwen38_flash_next.jinja",
                        null,
                        "<|im_end|>",
                        "<|im_end|>",
                        List.of(
                                new AddedTokenSpec(100, "<|endoftext|>", true),
                                new AddedTokenSpec(101, "<|im_start|>", true),
                                new AddedTokenSpec(102, "<|im_end|>", true),
                                new AddedTokenSpec(103, "<think>", false),
                                new AddedTokenSpec(104, "</think>", false)),
                        "<|im_start|>assistant\n<think>\n",
                        true,
                        List.of("disabled", "xhigh", "medium", "low"),
                        true),
                new FamilySpec(
                        "qwen36",
                        "qwen36.jinja",
                        null,
                        "<|im_end|>",
                        "<|im_end|>",
                        List.of(
                                new AddedTokenSpec(100, "<|endoftext|>", true),
                                new AddedTokenSpec(101, "<|im_start|>", true),
                                new AddedTokenSpec(102, "<|im_end|>", true),
                                new AddedTokenSpec(103, "<think>", false),
                                new AddedTokenSpec(104, "</think>", false)),
                        "<|im_start|>assistant\n<think>\n",
                        true,
                        List.of("enabled", "disabled"),
                        true),
                new FamilySpec(
                        "nemochonk",
                        "nemochonk.jinja",
                        "<s>",
                        "</s>",
                        "</s>",
                        List.of(
                                new AddedTokenSpec(1, "<s>", true),
                                new AddedTokenSpec(2, "</s>", true),
                                new AddedTokenSpec(3, "[INST]", true),
                                new AddedTokenSpec(4, "[/INST]", true),
                                new AddedTokenSpec(5, "[MODEL_SETTINGS]", true),
                                new AddedTokenSpec(6, "[/MODEL_SETTINGS]", true)),
                        "[/INST]",
                        true,
                        List.of("low", "high", "max"),
                        false),
                new FamilySpec(
                        "lfm3",
                        "lfm3.jinja",
                        "<|startoftext|>",
                        "<|im_end|>",
                        "<|im_end|>",
                        List.of(
                                new AddedTokenSpec(100, "<|startoftext|>", true),
                                new AddedTokenSpec(101, "<|im_start|>", true),
                                new AddedTokenSpec(102, "<|im_end|>", true),
                                new AddedTokenSpec(103, "<think>", false),
                                new AddedTokenSpec(104, "</think>", false)),
                        "<|im_start|>assistant\n<think>",
                        true,
                        List.of("enabled", "disabled"),
                        true),
                new FamilySpec(
                        "gemma4",
                        "gemma4.jinja",
                        "<bos>",
                        "<eos>",
                        "<turn|>",
                        List.of(
                                new AddedTokenSpec(1, "<eos>", true),
                                new AddedTokenSpec(2, "<bos>", true),
                                new AddedTokenSpec(100, "<|turn>", true),
                                new AddedTokenSpec(101, "<turn|>", true),
                                new AddedTokenSpec(102, "<|channel>", true),
                                new AddedTokenSpec(103, "<channel|>", true)),
                        "<|turn>model\n<|channel>thought\n<channel|>",
                        false,
                        List.of("enabled", "disabled"),
                        false),
                new FamilySpec(
                        "exaone35",
                        "exaone35.jinja",
                        "[BOS]",
                        "[|endofturn|]",
                        "[|endofturn|]",
                        List.of(
                                new AddedTokenSpec(1, "[BOS]", true),
                                new AddedTokenSpec(2, "[|endofturn|]", true)),
                        "[|assistant|]",
                        false,
                        List.of(),
                        false),
                new FamilySpec(
                        "muse_glimmer_1_5",
                        "muse_glimmer_1_5.jinja",
                        "<|begin_of_text|>",
                        "<|end_of_text|>",
                        "<|eot|>",
                        List.of(
                                new AddedTokenSpec(100, "<|begin_of_text|>", true),
                                new AddedTokenSpec(101, "<|end_of_text|>", true),
                                new AddedTokenSpec(102, "<|eot|>", true),
                                new AddedTokenSpec(103, "<|start|>", true),
                                new AddedTokenSpec(104, "<|message|>", true)),
                        "<|start|>assistant",
                        true,
                        List.of("low", "medium", "high", "xhigh"),
                        false)
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("families")
    void realFamilyTemplatePassesLocalModelMetadataAndMiniJinjaContract(FamilySpec spec, @TempDir Path dir)
            throws Exception {
        String jinja = loadTemplate(spec.resourceName());
        assertFalse(jinja.isBlank(), spec.family() + ": template resource must not be empty");

        // Write HF v5 layout: tokenizer_config.json omits chat_template, sibling chat_template.jinja owns it.
        Files.writeString(dir.resolve("tokenizer.json"), buildMinimalTokenizerJson(spec.addedTokens()));
        Files.writeString(dir.resolve("tokenizer_config.json"), buildTokenizerConfigJson(spec.bosToken(), spec.eosToken()));
        Files.writeString(dir.resolve("chat_template.jinja"), jinja);

        // 1. LocalModelMetadata inspects sibling chat_template.jinja and extracts exact controls
        LocalModelMetadata.ThinkingControls controls = LocalModelMetadata.thinkingForLocation(dir);
        assertEquals(spec.expectedControlValues(), controls.values(),
                spec.family() + ": unexpected ThinkingControls values");
        assertEquals(spec.expectedDefaultThinking(), controls.defaultThinkingEnabled(),
                spec.family() + ": unexpected defaultThinkingEnabled");

        // 2. Real HuggingFaceTokenizer + native MiniJinja loads sibling chat_template.jinja
        try (HuggingFaceTokenizer tokenizer = HuggingFaceTokenizer.fromDirectory(dir.toFile())) {
            assertNotNull(tokenizer.getChatTemplate(), spec.family() + ": must load sibling chat_template.jinja");

            // 3. Default multi-turn rendering
            List<ChatTemplate.Message> turns = List.of(
                    ChatTemplate.Message.user("What is 2+2?"),
                    ChatTemplate.Message.assistant("4"),
                    ChatTemplate.Message.user("And 3+3?"));
            ChatTemplate.Request withGen = ChatTemplate.Request.builder()
                    .messages(turns)
                    .addGenerationPrompt(true)
                    .build();
            ChatTemplate.Request withoutGen = ChatTemplate.Request.builder()
                    .messages(turns)
                    .addGenerationPrompt(false)
                    .build();
            String rendered = tokenizer.applyChatTemplate(withGen, null);
            String renderedNoGen = tokenizer.applyChatTemplate(withoutGen, null);
            assertTrue(rendered.endsWith(spec.expectedDefaultSuffix()),
                    spec.family() + ": expected tail '" + spec.expectedDefaultSuffix()
                            + "' but got '" + tail(rendered, 80) + "'");

            // 4. Every control value exposed by LocalModelMetadata MUST render with zero raise_exception
            List<ChatTemplate.Message> single = List.of(ChatTemplate.Message.user("Hello"));
            for (String choice : controls.values()) {
                Map<String, Object> args = controls.templateArguments(choice);
                assertFalse(args.isEmpty(), spec.family() + ": choice '" + choice + "' must produce template args");
                ChatTemplate.Request choiceReq = ChatTemplate.Request.builder()
                        .messages(single)
                        .addGenerationPrompt(true)
                        .templateArguments(args)
                        .build();
                String choiceRendered = assertDoesNotThrow(
                        () -> tokenizer.applyChatTemplate(choiceReq, null),
                        spec.family() + ": choice='" + choice + "' args=" + args + " crashed MiniJinja");
                assertFalse(choiceRendered.isBlank(),
                        spec.family() + ": choice='" + choice + "' produced blank prompt");
            }

            // 5. Stop-token discovery resolves the expected family turn terminator
            Integer expectedStopId = tokenizer.getTokenId(spec.stopToken());
            assertNotNull(expectedStopId, spec.family() + ": stop token " + spec.stopToken() + " must resolve");
            Set<Integer> templateStops = tokenizer.getChatTemplateStopTokenIds(null);
            assertTrue(templateStops.contains(expectedStopId),
                    spec.family() + ": getChatTemplateStopTokenIds=" + templateStops
                            + " missing " + spec.stopToken() + "(" + expectedStopId + ")");

            // 6. Prefilled output-block detection matches whether the generation prefix opens <think>
            ChatTemplate parsed = new ChatTemplate(tokenizer.getChatTemplate(),
                    tokenizer.getBosToken(), tokenizer.getEosToken());
            List<ChatTemplate.OutputBlockDefinition> prefilled =
                    parsed.prefilledOutputBlocks(renderedNoGen, rendered);
            assertEquals(spec.expectsPrefilledThink(),
                    prefilled.stream().anyMatch(b -> "think".equals(b.getType())),
                    spec.family() + ": prefilledOutputBlocks=" + prefilled);

            // 7. Atomic encoding of every declared added token (both special=true and special=false)
            for (int idx = 0; idx < spec.addedTokens().size(); idx++) {
                AddedTokenSpec added = spec.addedTokens().get(idx);
                Encoding enc = tokenizer.encode(added.content(), false);
                assertEquals(1, enc.getIds().length,
                        spec.family() + ": added token " + added.content() + " (special=" + added.special()
                                + ") split into " + enc.getIds().length + " tokens");
                assertEquals(11 + idx, enc.getIds()[0],
                        spec.family() + ": added token " + added.content() + " encoded to wrong ID");
            }
        }
    }

    private static String loadTemplate(String resourceName) throws Exception {
        try (InputStream in = MultiFamilyChatTemplateContractTest.class
                .getResourceAsStream("/chat-templates/" + resourceName)) {
            assertNotNull(in, "Missing test resource /chat-templates/" + resourceName);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String buildTokenizerConfigJson(String bos, String eos) {
        List<String> fields = new ArrayList<>();
        if (bos != null) fields.add("\"bos_token\":\"" + escape(bos) + "\"");
        if (eos != null) fields.add("\"eos_token\":\"" + escape(eos) + "\"");
        return "{" + String.join(",", fields) + "}";
    }

    private static String buildMinimalTokenizerJson(List<AddedTokenSpec> addedTokens) {
        StringBuilder added = new StringBuilder();
        for (int i = 0; i < addedTokens.size(); i++) {
            AddedTokenSpec t = addedTokens.get(i);
            if (i > 0) added.append(',');
            added.append("{\"id\":").append(11 + i)
                    .append(",\"content\":\"").append(escape(t.content())).append('"')
                    .append(",\"single_word\":false,\"lstrip\":false,\"rstrip\":false,\"normalized\":false")
                    .append(",\"special\":").append(t.special()).append('}');
        }
        return "{"
                + "\"version\":\"1.0\","
                + "\"truncation\":null,"
                + "\"padding\":null,"
                + "\"added_tokens\":[" + added + "],"
                + "\"normalizer\":null,"
                + "\"pre_tokenizer\":{\"type\":\"Whitespace\"},"
                + "\"post_processor\":null,"
                + "\"decoder\":null,"
                + "\"model\":{"
                + "\"type\":\"WordLevel\","
                + "\"vocab\":{\"[UNK]\":0,\"What\":1,\"is\":2,\"2+2?\":3,\"4\":4,\"And\":5,\"3+3?\":6,\"Hello\":7,\"assistant\":8,\"user\":9,\"system\":10},"
                + "\"unk_token\":\"[UNK]\""
                + "}"
                + "}";
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String tail(String s, int max) {
        if (s == null) return "";
        String t = s.length() <= max ? s : s.substring(s.length() - max);
        return t.replace("\n", "\\n");
    }
}
