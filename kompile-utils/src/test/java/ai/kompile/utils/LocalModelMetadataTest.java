/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LocalModelMetadataTest {

    @Test
    void parsesGptOssHarmonyReasoningEffortDefault() {
        String template = """
                {%- set reasoning_effort = reasoning_effort | default('medium') -%}
                <|start|>system<|message|>Reasoning: {{ reasoning_effort }}<|end|>
                """;
        LocalModelMetadata.ThinkingControls controls = LocalModelMetadata.parseChatTemplate(template);
        assertTrue(controls.supported());
        assertEquals(List.of("low", "medium", "high"), controls.values());
        assertEquals("medium", controls.defaultValue());
        assertTrue(controls.defaultThinkingEnabled());
        assertEquals(Map.of("reasoning_effort", "high"), controls.templateArguments("high"));
    }

    @Test
    void parsesMuseGlimmerReasoningEffortMapAndXhighDefault() {
        String template = """
                {%- set reasoning_effort = reasoning_effort | default('xhigh', true) -%}
                {%- set reasoning_effort_map = {'low': 8, 'medium': 32, 'high': 256, 'xhigh': 512} -%}
                {%- if not (reasoning_effort is string and reasoning_effort in reasoning_effort_map) -%}
                    {{- raise_exception('Unsupported reasoning_effort') -}}
                {%- endif -%}
                """;
        LocalModelMetadata.ThinkingControls controls = LocalModelMetadata.parseChatTemplate(template);
        assertTrue(controls.supported());
        assertEquals("reasoning_effort", controls.effortArgument());
        assertEquals(List.of("low", "medium", "high", "xhigh"), controls.values());
        assertEquals("xhigh", controls.defaultValue());
        assertTrue(controls.defaultThinkingEnabled());
        assertEquals(Map.of("reasoning_effort", "medium"), controls.templateArguments("medium"));
    }

    @Test
    void parsesQwenEnableThinkingDefaultOn() {
        String template = """
                {%- if enable_thinking is defined and enable_thinking is false %}
                <think>
                </think>
                {%- endif %}
                """;
        LocalModelMetadata.ThinkingControls controls = LocalModelMetadata.parseChatTemplate(template);
        assertEquals(List.of("enabled", "disabled"), controls.values());
        assertEquals("enabled", controls.defaultValue());
        assertTrue(controls.defaultThinkingEnabled());
        assertEquals(Map.of("enable_thinking", false), controls.templateArguments("disabled"));
    }

    @Test
    void thinkingEnabledHandlesToggleEffortAndDefault() {
        assertTrue(LocalModelMetadata.ThinkingControls.isThinkingEnabled(Map.of("enable_thinking", true), false));
        assertFalse(LocalModelMetadata.ThinkingControls.isThinkingEnabled(Map.of("enable_thinking", false), true));
        assertTrue(LocalModelMetadata.ThinkingControls.isThinkingEnabled(Map.of("thinking", true), false));
        assertFalse(LocalModelMetadata.ThinkingControls.isThinkingEnabled(Map.of("thinking", false), true));
        assertTrue(LocalModelMetadata.ThinkingControls.isThinkingEnabled(Map.of("reasoning_effort", "high"), false));
        assertFalse(LocalModelMetadata.ThinkingControls.isThinkingEnabled(Map.of("reasoning_effort", "none"), true));
        assertTrue(LocalModelMetadata.ThinkingControls.isThinkingEnabled(Map.of(), true));
        assertFalse(LocalModelMetadata.ThinkingControls.isThinkingEnabled(Map.of(), false));
    }

    @Test
    void inspectsConfigJsonContextLengthVisionAndTokenizerTemplate(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("config.json"), """
                {
                  "model_type": "gemma4",
                  "vision_config": { "hidden_size": 1152 },
                  "text_config": { "max_position_embeddings": 131072 }
                }
                """);
        Files.writeString(dir.resolve("tokenizer_config.json"), """
                {
                  "bos_token": "<bos>",
                  "chat_template": "{% if enable_thinking is defined and enable_thinking %}think{% endif %}"
                }
                """);
        LocalModelMetadata.ModelInfo info = LocalModelMetadata.inspectLocation(dir);
        assertEquals(131072, info.contextLength());
        assertEquals(Boolean.TRUE, info.supportsImageInput());
        assertEquals(List.of("enabled", "disabled"), info.thinking().values());
        assertEquals("disabled", info.thinking().defaultValue());
        assertFalse(info.thinking().defaultThinkingEnabled());
    }

    @Test
    void extractsNamedArrayChatTemplateFromTokenizerConfig() {
        String json = """
                {
                  "chat_template": [
                    { "name": "tool_use", "template": "plain" },
                    { "name": "default", "template": "{% if thinking | default(false) %}on{% endif %}" }
                  ]
                }
                """;
        String extracted = LocalModelMetadata.extractChatTemplateFromJson(json);
        LocalModelMetadata.ThinkingControls controls = LocalModelMetadata.parseChatTemplate(extracted);
        assertEquals(List.of("enabled", "disabled"), controls.values());
        assertEquals("disabled", controls.defaultValue());
        assertEquals(Map.of("thinking", true), controls.templateArguments("enabled"));
    }

    @Test
    void readChatTemplateReadsFromTokenizerConfigAndJinjaFallback(@TempDir Path dir) throws Exception {
        Path jinja = dir.resolve("chat_template.jinja");
        Files.writeString(jinja, "{%- for m in messages %}{{ m.content }}{%- endfor %}");
        assertEquals("{%- for m in messages %}{{ m.content }}{%- endfor %}",
                LocalModelMetadata.readChatTemplate(dir));

        Files.writeString(dir.resolve("tokenizer_config.json"),
                "{\"chat_template\": \"<|im_start|>{{ messages[0].content }}\"}");
        assertEquals("<|im_start|>{{ messages[0].content }}",
                LocalModelMetadata.readChatTemplate(dir));
    }

    @Test
    void inspectsContextLengthAndTemplateDirectlyFromSameDiffSdzWithoutConfigJson(@TempDir Path dir) throws Exception {
        Path sdz = dir.resolve("lfm2.5-1.2b-instruct.sdz");
        byte[] sdnb = SameDiffMetadataReaderTest.buildSdnbBytes(Map.of(
                "general.architecture", "lfm2",
                "lfm2.context_length", "32768",
                "tokenizer.chat_template", "{% if enable_thinking is defined and enable_thinking %}think{% endif %}"),
                4096);
        SameDiffMetadataReaderTest.writeSdz(sdz, "model.sdnb", sdnb, java.util.zip.ZipEntry.STORED);

        LocalModelMetadata.ModelInfo fromFile = LocalModelMetadata.inspectLocation(sdz);
        assertEquals(32768, fromFile.contextLength());
        assertEquals(List.of("enabled", "disabled"), fromFile.thinking().values());

        LocalModelMetadata.ModelInfo fromDir = LocalModelMetadata.inspectLocation(dir);
        assertEquals(32768, fromDir.contextLength());
    }

    @Test
    void parsesQwen4TriStateEnableThinkingAndEffortWithoutConflictingOffArgs() {
        String template = """
                {%- set enable_thinking = enable_thinking | default(none) -%}
                {%- if enable_thinking is not none and enable_thinking is not boolean -%}
                    {{- raise_exception('Unexpected enable_thinking') -}}
                {%- endif -%}
                {%- set reasoning_effort = reasoning_effort | default(none) -%}
                {%- if reasoning_effort is not none and reasoning_effort not in ('xhigh', 'high', 'low', 'off') -%}
                    {{- raise_exception('Unexpected reasoning effort') -}}
                {%- endif -%}
                {%- if enable_thinking is none -%}
                    {%- set effort = reasoning_effort if reasoning_effort is not none else 'high' -%}
                {%- elif enable_thinking -%}
                    {%- if reasoning_effort == 'off' -%}
                        {{- raise_exception('Conflicting thinking settings') -}}
                    {%- endif -%}
                    {%- set effort = reasoning_effort if reasoning_effort is not none else 'high' -%}
                {%- else -%}
                    {%- set effort = 'off' -%}
                {%- endif -%}
                """;
        LocalModelMetadata.ThinkingControls controls = LocalModelMetadata.parseChatTemplate(template);
        assertTrue(controls.supported());
        assertEquals("enable_thinking", controls.toggleArgument());
        assertEquals("reasoning_effort", controls.effortArgument());
        assertEquals(List.of("xhigh", "high", "low", "off"), controls.values());
        assertEquals("high", controls.defaultValue());
        assertTrue(controls.defaultThinkingEnabled());
        assertEquals(Map.of("enable_thinking", true, "reasoning_effort", "xhigh"), controls.templateArguments("xhigh"));
        assertEquals(Map.of("enable_thinking", false, "reasoning_effort", "off"), controls.templateArguments("off"));
    }

    @Test
    void parsesNemoChonkAliasedEffortListWithoutInjectingUnsupportedMedium() {
        String template = """
                {%- set effort = reasoning_effort | default('high', true) -%}
                {%- if effort not in ['low', 'high', 'max'] -%}
                    {{- raise_exception('reasoning_effort must be low, high or max') -}}
                {%- endif -%}
                """;
        LocalModelMetadata.ThinkingControls controls = LocalModelMetadata.parseChatTemplate(template);
        assertTrue(controls.supported());
        assertNull(controls.toggleArgument());
        assertEquals("reasoning_effort", controls.effortArgument());
        assertEquals(List.of("low", "high", "max"), controls.values());
        assertEquals("high", controls.defaultValue());
        assertTrue(controls.defaultThinkingEnabled());
        assertEquals(Map.of("reasoning_effort", "max"), controls.templateArguments("max"));
        assertEquals(Map.of(), controls.templateArguments("medium"));
    }

    @Test
    void parsesQwen38FlashNextAliasedReasoningEffortAndEnableThinking() {
        String template = """
                {%- if enable_thinking is undefined or enable_thinking is true %}
                    {%- set resolved_reasoning_effort = reasoning_effort|default('xhigh') %}
                    {%- if resolved_reasoning_effort == 'high' %}
                        {%- set resolved_reasoning_effort = 'xhigh' %}
                    {%- endif %}
                    {%- if resolved_reasoning_effort not in ('xhigh', 'medium', 'low') %}
                        {{- raise_exception('Unexpected reasoning effort') }}
                    {%- endif %}
                {%- endif %}
                {%- if enable_thinking is defined and enable_thinking is false %}
                <think>\n\n</think>\n\n
                {%- endif %}
                """;
        LocalModelMetadata.ThinkingControls controls = LocalModelMetadata.parseChatTemplate(template);
        assertTrue(controls.supported());
        assertEquals("enable_thinking", controls.toggleArgument());
        assertEquals("reasoning_effort", controls.effortArgument());
        assertEquals(List.of("disabled", "xhigh", "medium", "low"), controls.values());
        assertEquals("xhigh", controls.defaultValue());
        assertTrue(controls.defaultThinkingEnabled());
        assertEquals(Map.of("enable_thinking", false), controls.templateArguments("disabled"));
        assertEquals(Map.of("enable_thinking", true, "reasoning_effort", "low"), controls.templateArguments("low"));
    }
}
