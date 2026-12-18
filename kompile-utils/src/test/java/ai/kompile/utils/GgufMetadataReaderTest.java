/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GgufMetadataReaderTest {

    @TempDir
    Path tempDir;

    @Test
    void readsArchScopedContextLengthPastSkippedValues() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeU32(out, 0x46554747L);          // "GGUF"
        writeU32(out, 3);                    // version
        writeU64(out, 0);                    // tensor_count
        writeU64(out, 3);                    // kv_count

        // kv1: general.architecture = "lfm2" (string — must be skipped correctly)
        writeString(out, "general.architecture");
        writeU32(out, 8);
        writeString(out, "lfm2");

        // kv2: lfm2.tokens = ["a", "bb"] (array of strings — the hard skip case)
        writeString(out, "lfm2.tokens");
        writeU32(out, 9);
        writeU32(out, 8);                    // element type: string
        writeU64(out, 2);                    // count
        writeString(out, "a");
        writeString(out, "bb");

        // kv3: lfm2.context_length = 32768 (u32)
        writeString(out, "lfm2.context_length");
        writeU32(out, 4);
        writeU32(out, 32_768);

        Path file = tempDir.resolve("model.gguf");
        Files.write(file, out.toByteArray());

        assertEquals(Optional.of(32_768), GgufMetadataReader.readContextLength(file));
    }

    @Test
    void readsStringValuePastSkippedArraysAndRejectsNonStringKeys() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeU32(out, 0x46554747L);          // "GGUF"
        writeU32(out, 3);                    // version
        writeU64(out, 0);                    // tensor_count
        writeU64(out, 3);                    // kv_count

        writeString(out, "tokenizer.ggml.tokens");
        writeU32(out, 9);
        writeU32(out, 8);                    // element type: string
        writeU64(out, 2);
        writeString(out, "a");
        writeString(out, "bb");

        writeString(out, "qwen3.context_length");
        writeU32(out, 4);
        writeU32(out, 40_960);

        String template = "{%- if enable_thinking is defined and enable_thinking is false %}é{%- endif %}";
        writeString(out, "tokenizer.chat_template");
        writeU32(out, 8);
        writeString(out, template);

        Path file = tempDir.resolve("chat.gguf");
        Files.write(file, out.toByteArray());

        assertEquals(Optional.of(template), GgufMetadataReader.readString(file, "tokenizer.chat_template"));
        assertTrue(GgufMetadataReader.readString(file, "qwen3.context_length").isEmpty(),
                "a numeric key is not returned as a string");
        assertTrue(GgufMetadataReader.readString(file, "general.missing").isEmpty());
        assertEquals(Optional.of(40_960), GgufMetadataReader.readContextLength(file));
    }

    @Test
    void nonGgufAndTruncatedFilesReturnEmpty() throws IOException {
        Path notGguf = tempDir.resolve("weights.bin");
        Files.write(notGguf, "definitely not a gguf header".getBytes(StandardCharsets.UTF_8));
        assertTrue(GgufMetadataReader.readContextLength(notGguf).isEmpty());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeU32(out, 0x46554747L);
        writeU32(out, 3);
        writeU64(out, 0);
        writeU64(out, 5);                    // claims 5 KVs, then the file ends
        Path truncated = tempDir.resolve("truncated.gguf");
        Files.write(truncated, out.toByteArray());
        assertTrue(GgufMetadataReader.readContextLength(truncated).isEmpty());
        assertTrue(GgufMetadataReader.readString(truncated, "tokenizer.chat_template").isEmpty());
        assertTrue(GgufMetadataReader.readString(notGguf, "tokenizer.chat_template").isEmpty());
        assertTrue(GgufMetadataReader.inspect(notGguf).isEmpty());
    }

    @Test
    void inspectsGgufTypeFileTypeQuantizationAndTensorHistogram() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeU32(out, 0x46554747L);          // "GGUF"
        writeU32(out, 3);                    // version
        writeU64(out, 3);                    // tensor_count
        writeU64(out, 9);                    // kv_count

        writeKvString(out, "general.type", "model");
        writeKvString(out, "general.architecture", "qwen3moe");
        writeKvString(out, "general.name", "Qwen3-30B-A3B");
        writeKvU32(out, "general.file_type", 15);               // Q4_K_M
        writeKvU32(out, "general.quantization_version", 2);
        writeKvU32(out, "qwen3moe.context_length", 32_768);
        writeKvU32(out, "qwen3moe.embedding_length", 2_048);
        writeKvU32(out, "qwen3moe.block_count", 48);
        writeKvU32(out, "qwen3moe.expert_count", 128);

        // 3 tensor infos: 2x Q4_K (12), 1x Q6_K (14)
        writeTensorInfo(out, "blk.0.attn_q.weight", new long[]{2048, 2048}, 12, 0L);
        writeTensorInfo(out, "blk.0.attn_k.weight", new long[]{2048, 512}, 12, 1024L);
        writeTensorInfo(out, "output.weight", new long[]{2048, 151936}, 14, 2048L);

        Path file = tempDir.resolve("qwen3-q4km.gguf");
        Files.write(file, out.toByteArray());

        GgufMetadataReader.GgufTypeInfo info = GgufMetadataReader.inspect(file).orElseThrow();
        assertEquals(3, info.version());
        assertEquals("model", info.generalType());
        assertEquals("qwen3moe", info.architecture());
        assertEquals("Qwen3-30B-A3B", info.modelName());
        assertEquals(15, info.fileTypeCode());
        assertEquals("Q4_K_M", info.fileTypeName());
        assertEquals(2, info.quantizationVersion());
        assertEquals(32_768, info.contextLength());
        assertEquals(2_048, info.embeddingLength());
        assertEquals(48, info.blockCount());
        assertEquals(128, info.expertCount());
        assertEquals(2, info.tensorQuantCounts().get("Q4_K"));
        assertEquals(1, info.tensorQuantCounts().get("Q6_K"));
        String summary = info.summary();
        assertTrue(summary.contains("GGUF v3 [model]"), summary);
        assertTrue(summary.contains("arch=qwen3moe"), summary);
        assertTrue(summary.contains("quant=Q4_K_M (file_type=15)"), summary);
        assertTrue(summary.contains("Q4_K:2"), summary);
        assertTrue(info.isStandaloneModel());
    }

    @Test
    void detectsSpecialCaseGgufsBigEndianSplitShardLoraAudioMmprojAndReranker() throws IOException {
        // 1. Big-endian GGUF ('FUGG')
        Path bigEndian = tempDir.resolve("be.gguf");
        Files.write(bigEndian, new byte[]{'F', 'U', 'G', 'G', 0, 0, 0, 3});
        GgufMetadataReader.GgufTypeInfo beInfo = GgufMetadataReader.inspect(bigEndian).orElseThrow();
        assertEquals("big-endian-unsupported", beInfo.generalType());
        assertTrue(!beInfo.isStandaloneModel());
        assertTrue(beInfo.summary().contains("Big-endian"), beInfo.summary());

        // 2. Non-first split shard (split.no=1, split.count=4)
        ByteArrayOutputStream shardOut = new ByteArrayOutputStream();
        writeU32(shardOut, 0x46554747L);
        writeU32(shardOut, 3);
        writeU64(shardOut, 0);
        writeU64(shardOut, 2);
        writeKvU32(shardOut, "split.no", 1);
        writeKvU32(shardOut, "split.count", 4);
        Path shard2 = tempDir.resolve("model-00002-of-00004.gguf");
        Files.write(shard2, shardOut.toByteArray());
        GgufMetadataReader.GgufTypeInfo shardInfo = GgufMetadataReader.inspect(shard2).orElseThrow();
        assertTrue(shardInfo.isNonFirstShard());
        assertTrue(!shardInfo.isStandaloneModel());
        assertTrue(shardInfo.summary().contains("non-first shard"), shardInfo.summary());

        // 3. LoRA adapter GGUF
        ByteArrayOutputStream loraOut = new ByteArrayOutputStream();
        writeU32(loraOut, 0x46554747L);
        writeU32(loraOut, 3);
        writeU64(loraOut, 0);
        writeU64(loraOut, 2);
        writeKvString(loraOut, "general.type", "adapter");
        writeKvString(loraOut, "adapter.type", "lora");
        Path loraFile = tempDir.resolve("my-lora.gguf");
        Files.write(loraFile, loraOut.toByteArray());
        GgufMetadataReader.GgufTypeInfo loraInfo = GgufMetadataReader.inspect(loraFile).orElseThrow();
        assertEquals("adapter:lora", loraInfo.generalType());
        assertTrue(!loraInfo.isStandaloneModel());

        // 4. Audio mmproj GGUF
        ByteArrayOutputStream audioOut = new ByteArrayOutputStream();
        writeU32(audioOut, 0x46554747L);
        writeU32(audioOut, 3);
        writeU64(audioOut, 0);
        writeU64(audioOut, 2);
        writeKvString(audioOut, "general.architecture", "clip");
        writeString(audioOut, "clip.has_audio_encoder");
        writeU32(audioOut, 7); // T_BOOL
        audioOut.write(1);
        Path audioFile = tempDir.resolve("mmproj-audio.gguf");
        Files.write(audioFile, audioOut.toByteArray());
        GgufMetadataReader.GgufTypeInfo audioInfo = GgufMetadataReader.inspect(audioFile).orElseThrow();
        assertEquals("mmproj-audio", audioInfo.generalType());
        assertTrue(!audioInfo.isStandaloneModel());
    }

    private static void writeKvString(ByteArrayOutputStream out, String key, String value) throws IOException {
        writeString(out, key);
        writeU32(out, 8);
        writeString(out, value);
    }

    private static void writeKvU32(ByteArrayOutputStream out, String key, long value) throws IOException {
        writeString(out, key);
        writeU32(out, 4);
        writeU32(out, value);
    }

    private static void writeTensorInfo(ByteArrayOutputStream out, String name, long[] dims, int ggmlType, long offset)
            throws IOException {
        writeString(out, name);
        writeU32(out, dims.length);
        for (long dim : dims) {
            writeU64(out, dim);
        }
        writeU32(out, ggmlType);
        writeU64(out, offset);
    }

    private static void writeU32(ByteArrayOutputStream out, long value) {
        for (int i = 0; i < 4; i++) {
            out.write((int) ((value >>> (8 * i)) & 0xFF));
        }
    }

    private static void writeU64(ByteArrayOutputStream out, long value) {
        for (int i = 0; i < 8; i++) {
            out.write((int) ((value >>> (8 * i)) & 0xFF));
        }
    }

    private static void writeString(ByteArrayOutputStream out, String s) throws IOException {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        writeU64(out, bytes.length);
        out.write(bytes);
    }
}
