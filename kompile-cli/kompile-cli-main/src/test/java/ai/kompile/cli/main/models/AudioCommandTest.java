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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AudioCommandTest {

    @Test
    void parsesWhisperTimestampedOutputIntoStructuredSegments(@TempDir Path tempDir) throws Exception {
        Path audio = tempDir.resolve("memo.wav");
        Files.write(audio, new byte[64]);
        Path workspace = tempDir.resolve("ws");
        Files.createDirectories(workspace.resolve("config"));
        Path modelFile = tempDir.resolve("whisper-base.bin");
        Files.write(modelFile, new byte[64]);
        Files.writeString(workspace.resolve("config/model-selections.json"),
                "{\"selections\":{\"speech\":\"" + modelFile.toString().replace("\\", "\\\\") + "\"}}");

        LocalModelBootstrapService bootstrap = new LocalModelBootstrapService(
                tempDir.resolve("home"), tempDir.resolve("home"), null, () -> false, null, null, null);
        AtomicReference<List<String>> capturedCmd = new AtomicReference<>();

        AudioCommand.TranscriptionResult result = AudioCommand.transcribe(
                audio,
                null,
                workspace,
                30,
                bootstrap,
                "whisper-cli",
                (cmd, timeout) -> {
                    capturedCmd.set(cmd);
                    return new AudioCommand.CommandOutcome(0, """
                            [00:00.000 --> 00:04.500] Remember to compare PostgreSQL and SQLite FTS5.
                            [00:04.500 --> 00:09.250] Follow up with @Maya next Tuesday.
                            """, "");
                });

        assertTrue(result.ok(), result.error());
        assertEquals(2, result.segments().size());
        assertEquals(0.0, result.segments().get(0).startSeconds(), 0.001);
        assertEquals(4.5, result.segments().get(0).endSeconds(), 0.001);
        assertTrue(result.text().contains("SQLite FTS5"));
        assertTrue(result.text().contains("@Maya"));
        assertTrue(capturedCmd.get().get(2).contains("--model '" + modelFile + "'"),
                "Should forward resolved local speech model path to whisper command");
    }

    @Test
    void missingSttEngineReturnsActionableRemediation(@TempDir Path tempDir) throws Exception {
        Path audio = tempDir.resolve("memo.wav");
        Files.write(audio, new byte[32]);

        AudioCommand.TranscriptionResult result = AudioCommand.transcribe(
                audio, null, tempDir, 30, null, null,
                (cmd, timeout) -> new AudioCommand.CommandOutcome(1, "", "not found"));

        assertFalse(result.ok());
        assertTrue(result.error().contains("kompile local-models bootstrap --slot speech"));
    }

    @Test
    void discoversWhisperParakeetAndZonos3TranscriptionModels(@TempDir Path tempDir) throws Exception {
        Path home = tempDir.resolve("home");
        Path sttRoot = home.resolve("models").resolve("audio-transcription");
        Path synthRoot = home.resolve("models").resolve("audio-synthesis");

        Path whisperDir = sttRoot.resolve("whisper-tiny-en");
        Files.createDirectories(whisperDir);
        Files.write(whisperDir.resolve("encoder_model.onnx"), new byte[]{1});

        Path parakeetDir = sttRoot.resolve("parakeet-tdt-0.6b-v2");
        Files.createDirectories(parakeetDir);
        Files.write(parakeetDir.resolve("encoder-model.int8.onnx"), new byte[]{2});

        Path zonosDir = synthRoot.resolve("Zyphra_ZONOS3-Small").resolve("zonos3");
        Files.createDirectories(zonosDir);
        Files.write(zonosDir.resolve("lm_dense.safetensors"), new byte[]{3});

        List<AudioCommand.ResolvedLocalTranscriptionModel> models =
                AudioCommand.listLocalTranscriptionModels(home, home);
        assertEquals(3, models.size());

        var w = AudioCommand.resolveLocalTranscriptionModel(home, home, "whisper-tiny-en");
        assertTrue(w.isPresent());
        assertEquals("whisper", w.get().engine());

        var p = AudioCommand.resolveLocalTranscriptionModel(home, home, "parakeet-tdt-0.6b-v2");
        assertTrue(p.isPresent());
        assertEquals("parakeet", p.get().engine());

        var z = AudioCommand.resolveLocalTranscriptionModel(home, home, "Zyphra/ZONOS3-Small");
        assertTrue(z.isPresent());
        assertEquals("zonos3", z.get().engine());
        assertEquals(zonosDir.toAbsolutePath().normalize(), z.get().modelPath());
    }
}
