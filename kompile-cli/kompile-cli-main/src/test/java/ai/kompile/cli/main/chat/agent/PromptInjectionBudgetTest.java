/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.exec.ExecJsonEvents;
import ai.kompile.cli.main.chat.exec.HeadlessRunEvent;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.core.llm.ModelContextWindows;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
class PromptInjectionBudgetTest {

    @TempDir
    Path workingDirectory;

    @Test
    void detectsParameterScaleContextWindowAndPolicies() {
        assertEquals(1.2d, PromptInjectionBudget.parseParameterBillions("lfm2.5-1.2b-instruct").orElseThrow(), 1e-6);
        assertEquals(0.8d, PromptInjectionBudget.parseParameterBillions("qwen3.5-0.8b").orElseThrow(), 1e-6);
        assertEquals(8.0d, PromptInjectionBudget.parseParameterBillions("llama-3.1-8b-instant").orElseThrow(), 1e-6);
        assertTrue(PromptInjectionBudget.parseParameterBillions("claude-sonnet-4").isEmpty());

        assertFalse(ModelContextWindows.isKnown("lfm2.5-1.2b-instruct"),
                "Local model context windows must be probed from the model artifact, not hardcoded in ModelContextWindows");

        PromptInjectionBudget.Policy small = PromptInjectionBudget.resolvePolicy(true, "lfm2.5-1.2b-instruct", 32_768);
        assertEquals(PromptInjectionBudget.Profile.COMPACT_SMALL, small.profile());
        assertTrue(small.useCompactCoderPrompt());
        assertEquals(0, small.maxProjectContextChars());
        assertEquals(PromptInjectionBudget.SMALL_LOCAL_MEMORY_CONTEXT_CHARS, small.maxMemoryContextChars());

        PromptInjectionBudget.Policy medium = PromptInjectionBudget.resolvePolicy(true, "qwen2.5-coder-7b", 32_768);
        assertEquals(PromptInjectionBudget.Profile.COMPACT_MEDIUM, medium.profile());
        assertFalse(medium.useCompactCoderPrompt());
        assertEquals(PromptInjectionBudget.MEDIUM_LOCAL_PROJECT_CONTEXT_CHARS, medium.maxProjectContextChars());

        PromptInjectionBudget.Policy cloud = PromptInjectionBudget.resolvePolicy(false, "claude-sonnet-4", 200_000);
        assertEquals(PromptInjectionBudget.Profile.STANDARD, cloud.profile());
        assertEquals(Integer.MAX_VALUE, cloud.maxProjectContextChars());
    }

    @Test
    void smallLocalModelRightSizesCoderPromptAndEmitsPromptContextNotice() throws Exception {
        // Install a real SameDiff .sdz model under temporary ~/.kompile/models/llm/<id>/
        // with embedded FlatGraph metadata (no config.json, no GGUF, no hardcoded catalog entry)
        // so ModelContextResolver probes 32,768 directly from the SameDiff artifact itself.
        Path modelDir = Path.of(System.getProperty("user.home"))
                .resolve(".kompile").resolve("models").resolve("llm").resolve("lfm2.5-1.2b-instruct");
        Files.createDirectories(modelDir);
        Files.writeString(modelDir.resolve("tokenizer.json"), "{\"type\":\"BPE\"}", StandardCharsets.UTF_8);
        writeMinimalSdz(modelDir.resolve("model.sdz"), Map.of(
                "general.architecture", "lfm2",
                "lfm2.context_length", "32768"));

        Files.writeString(workingDirectory.resolve("AGENTS.md"),
                "# Project Rules\n" + "Detailed repo architecture rule line.\n".repeat(200),
                StandardCharsets.UTF_8);

        ObjectMapper mapper = JsonUtils.standardMapper();
        AtomicReference<String> observedSystemPrompt = new AtomicReference<>();
        DirectLlmClient localClient = new DirectLlmClient(
                new ChatConfig("kompile-local", null, "lfm2.5-1.2b-instruct", "http://127.0.0.1:18099"),
                mapper) {
            @Override
            public StreamResult streamChat(
                    String userMessage,
                    String systemPrompt,
                    ArrayNode toolDefs,
                    List<ToolCallResultInput> toolResults,
                    String modelOverride,
                    List<AttachmentInput> attachments) {
                observedSystemPrompt.set(systemPrompt);
                StreamResult out = new StreamResult();
                out.text = "Ready!";
                out.inputTokens = 120;
                out.outputTokens = 4;
                return out;
            }
        };

        List<PromptInjectionBudget.Report> emitted = new ArrayList<>();
        AgenticChatLoop loop = new AgenticChatLoop(
                null, mapper, new ToolRegistry(mapper), new PermissionService(),
                new AgentRegistry(), workingDirectory, localClient, null);
        loop.setMemoryMandateAllowed(false);
        loop.setPromptContextListener(emitted::add);

        String reply = loop.chat(
                "<memory_context>\n[Persistent memory]\n- short rule\n</memory_context>\n\ntest",
                "prompt-budget-" + UUID.randomUUID(),
                "coder",
                "default",
                false);

        assertEquals("Ready!", reply);
        assertNotNull(observedSystemPrompt.get());
        assertTrue(observedSystemPrompt.get().contains(PromptInjectionBudget.COMPACT_LOCAL_CODER_PROMPT),
                "1.2B local model should receive compact coding prompt");
        assertFalse(observedSystemPrompt.get().contains("Progress Reports:"),
                "1.2B local model must not receive full multi-section coder essay");
        assertFalse(observedSystemPrompt.get().contains("Detailed repo architecture rule line"),
                "1.2B local model must omit large AGENTS.md instead of flooding Turn 1");

        assertEquals(1, emitted.size(), "prompt context report should be emitted once on Turn 1");
        PromptInjectionBudget.Report report = emitted.get(0);
        assertEquals("lfm2.5-1.2b-instruct", report.model());
        assertEquals(32_768, report.contextWindow());
        assertEquals(PromptInjectionBudget.Profile.COMPACT_SMALL, report.profile());
        assertTrue(report.projectContextOmittedTokens() > 1000);
        assertTrue(report.memoryTokens() > 0);
        assertTrue(report.adjustments().stream().anyMatch(a -> a.contains("compact coding prompt")),
                report.adjustments().toString());
        assertTrue(report.adjustments().stream().anyMatch(a -> a.contains("omitted AGENTS.md/skills")),
                report.adjustments().toString());

        // Verify JSONL wire serialization matches HeadlessRunEvent.PROMPT_CONTEXT contract
        String jsonLine = ExecJsonEvents.event(mapper,
                HeadlessRunEvent.promptContext("sess-1", report.toJson(mapper)));
        JsonNode parsed = mapper.readTree(jsonLine);
        assertEquals("prompt_context", parsed.path("type").asText());
        assertEquals("lfm2.5-1.2b-instruct", parsed.path("data").path("model").asText());
        assertEquals(32_768, parsed.path("data").path("contextWindow").asInt());
        assertTrue(parsed.path("data").path("summary").asText().contains("32k ctx"));
    }

    private static void writeMinimalSdz(Path sdzPath, Map<String, String> metadata) throws Exception {
        List<String> keys = new ArrayList<>(metadata.keySet());
        List<String> vals = new ArrayList<>(metadata.values());
        int n = keys.size();
        int vtablePos = 4;
        int rootTablePos = 32;
        int keysFieldPos = rootTablePos + 4;
        int valsFieldPos = rootTablePos + 8;
        int keysVecPos = rootTablePos + 12;
        int valsVecPos = keysVecPos + 4 + n * 4;
        int stringsStart = valsVecPos + 4 + n * 4;

        ByteArrayOutputStream strings = new ByteArrayOutputStream();
        int[] keyStrPos = new int[n];
        int[] valStrPos = new int[n];
        for (int i = 0; i < n; i++) {
            keyStrPos[i] = stringsStart + strings.size();
            writeFbString(strings, keys.get(i));
        }
        for (int i = 0; i < n; i++) {
            valStrPos[i] = stringsStart + strings.size();
            writeFbString(strings, vals.get(i));
        }

        ByteBuffer fb = ByteBuffer.allocate(stringsStart + strings.size()).order(ByteOrder.LITTLE_ENDIAN);
        fb.putInt(0, rootTablePos);
        fb.putShort(vtablePos, (short) 26);
        fb.putShort(vtablePos + 2, (short) 12);
        fb.putShort(vtablePos + 22, (short) 4);
        fb.putShort(vtablePos + 24, (short) 8);
        fb.putInt(rootTablePos, rootTablePos - vtablePos);
        fb.putInt(keysFieldPos, keysVecPos - keysFieldPos);
        fb.putInt(valsFieldPos, valsVecPos - valsFieldPos);
        fb.putInt(keysVecPos, n);
        for (int i = 0; i < n; i++) {
            int elemPos = keysVecPos + 4 + i * 4;
            fb.putInt(elemPos, keyStrPos[i] - elemPos);
        }
        fb.putInt(valsVecPos, n);
        for (int i = 0; i < n; i++) {
            int elemPos = valsVecPos + 4 + i * 4;
            fb.putInt(elemPos, valStrPos[i] - elemPos);
        }
        fb.position(stringsStart);
        fb.put(strings.toByteArray());
        byte[] fbBytes = fb.array();

        long manifestOffset = 32L + fbBytes.length;
        ByteBuffer sdnb = ByteBuffer.allocate((int) manifestOffset).order(ByteOrder.BIG_ENDIAN);
        sdnb.put(new byte[]{'S', 'D', 'N', 'B'});
        sdnb.putInt(1);
        sdnb.putLong(manifestOffset);
        sdnb.putLong(0L);
        sdnb.putLong(32L);
        sdnb.put(fbBytes);
        byte[] sdnbBytes = sdnb.array();

        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(sdzPath))) {
            ZipEntry entry = new ZipEntry("model.sdnb");
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(sdnbBytes.length);
            entry.setCompressedSize(sdnbBytes.length);
            CRC32 crc = new CRC32();
            crc.update(sdnbBytes);
            entry.setCrc(crc.getValue());
            zos.putNextEntry(entry);
            zos.write(sdnbBytes);
            zos.closeEntry();
        }
    }

    private static void writeFbString(ByteArrayOutputStream out, String value) {
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        ByteBuffer lenBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        lenBuf.putInt(utf8.length);
        out.writeBytes(lenBuf.array());
        out.writeBytes(utf8);
        out.write(0);
        while (out.size() % 4 != 0) {
            out.write(0);
        }
    }
}
