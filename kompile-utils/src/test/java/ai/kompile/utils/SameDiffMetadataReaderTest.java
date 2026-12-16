/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class SameDiffMetadataReaderTest {

    @Test
    void readsMetadataFromStandaloneSdnbIgnoringAppendedWeights(@TempDir Path dir) throws Exception {
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("nd4j.format.version", "2");
        meta.put("creation.time", "2026-12-17T00:00:00Z");
        meta.put("general.architecture", "lfm2");
        meta.put("general.name", "LFM2.5-1.2B-Instruct");
        meta.put("lfm2.context_length", "32768");
        meta.put("hidden_size", "2048");
        meta.put("tokenizer.chat_template", "{% if enable_thinking is defined %}ok{% endif %}");

        Path sdnb = dir.resolve("model.sdnb");
        Files.write(sdnb, buildSdnbBytes(meta, 64 * 1024));

        Map<String, String> all = SameDiffMetadataReader.readMetadata(sdnb);
        assertEquals("2", all.get("nd4j.format.version"));
        assertEquals("lfm2", all.get("general.architecture"));
        assertEquals("32768", all.get("lfm2.context_length"));

        Map<String, String> preservable = SameDiffMetadataReader.readPreservableMetadata(sdnb);
        assertFalse(preservable.containsKey("nd4j.format.version"));
        assertFalse(preservable.containsKey("creation.time"));
        assertEquals("32768", preservable.get("lfm2.context_length"));

        assertEquals(Optional.of(32768), SameDiffMetadataReader.readContextLength(sdnb));
        assertEquals(Optional.of("lfm2"), SameDiffMetadataReader.readArchitecture(sdnb));
        assertEquals(Optional.of("LFM2.5-1.2B-Instruct"), SameDiffMetadataReader.readModelName(sdnb));
        assertEquals(Optional.of(2048), SameDiffMetadataReader.readHiddenSize(sdnb));
        assertTrue(SameDiffMetadataReader.readChatTemplate(sdnb).orElse("").contains("enable_thinking"));
    }

    @Test
    void readsMetadataFromStoredAndDeflatedSdzArchives(@TempDir Path dir) throws Exception {
        Map<String, String> meta = Map.of(
                "general.architecture", "qwen3",
                "context_length", "40960",
                "hidden_size", "2560");
        byte[] sdnbBytes = buildSdnbBytes(meta, 128 * 1024);

        Path storedSdz = dir.resolve("stored.sdz");
        writeSdz(storedSdz, "model.shard0-of-2.sdnb", sdnbBytes, ZipEntry.STORED);
        assertEquals(Optional.of(40960), SameDiffMetadataReader.readContextLength(storedSdz));
        assertEquals(Optional.of("qwen3"), SameDiffMetadataReader.readArchitecture(storedSdz));
        assertEquals(Optional.of(2560), SameDiffMetadataReader.readHiddenSize(storedSdz));

        Path deflatedSdz = dir.resolve("deflated.sdz");
        writeSdz(deflatedSdz, "model.sdnb", sdnbBytes, ZipEntry.DEFLATED);
        assertEquals(Optional.of(40960), SameDiffMetadataReader.readContextLength(deflatedSdz));
    }

    @Test
    void resolvesShardedMarkerAndDirectoryAndRawFlatGraph(@TempDir Path dir) throws Exception {
        Path shardedDir = dir.resolve("sharded");
        Files.createDirectories(shardedDir);
        Files.write(shardedDir.resolve("model.sdnb"), new byte[0]); // 0-byte shard marker
        Files.write(shardedDir.resolve("model.shard0-of-2.sdnb"),
                buildSdnbBytes(Map.of("context_length", "65536"), 1024));

        assertEquals(Optional.of(65536), SameDiffMetadataReader.readContextLength(shardedDir.resolve("model.sdnb")));
        assertEquals(Optional.of(65536), SameDiffMetadataReader.readContextLength(shardedDir));

        Path fbFile = dir.resolve("graph.fb");
        Files.write(fbFile, buildFlatGraphBytes(Map.of("max_position_embeddings", "16384")));
        assertEquals(Optional.of(16384), SameDiffMetadataReader.readContextLength(fbFile));
    }

    @Test
    void returnsEmptyGracefullyOnCorruptOrForeignFiles(@TempDir Path dir) throws Exception {
        Path garbage = dir.resolve("garbage.sdz");
        Files.write(garbage, "not-a-valid-zip-or-flatbuffer".getBytes(StandardCharsets.UTF_8));
        assertTrue(SameDiffMetadataReader.readMetadata(garbage).isEmpty());
        assertTrue(SameDiffMetadataReader.readContextLength(garbage).isEmpty());

        Path truncated = dir.resolve("short.sdnb");
        Files.write(truncated, new byte[]{'S', 'D', 'N', 'B', 0, 0, 0, 1});
        assertTrue(SameDiffMetadataReader.readMetadata(truncated).isEmpty());
    }

    static byte[] buildSdnbBytes(Map<String, String> metadata, int trailingWeightBytes) {
        byte[] fb = buildFlatGraphBytes(metadata);
        long metadataOffset = 32L;
        long manifestOffset = metadataOffset + fb.length + trailingWeightBytes;
        byte[] dummyManifest = new byte[]{0, 1, 2, 3};
        ByteBuffer out = ByteBuffer.allocate((int) (manifestOffset + dummyManifest.length))
                .order(ByteOrder.BIG_ENDIAN);
        out.put(new byte[]{'S', 'D', 'N', 'B'});
        out.putInt(1);
        out.putLong(manifestOffset);
        out.putLong(dummyManifest.length);
        out.putLong(metadataOffset);
        out.put(fb);
        out.position((int) manifestOffset);
        out.put(dummyManifest);
        return out.array();
    }

    static void writeSdz(Path sdzPath, String entryName, byte[] sdnbBytes, int method) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(sdzPath))) {
            ZipEntry entry = new ZipEntry(entryName);
            entry.setMethod(method);
            if (method == ZipEntry.STORED) {
                entry.setSize(sdnbBytes.length);
                entry.setCompressedSize(sdnbBytes.length);
                CRC32 crc = new CRC32();
                crc.update(sdnbBytes);
                entry.setCrc(crc.getValue());
            }
            zos.putNextEntry(entry);
            zos.write(sdnbBytes);
            zos.closeEntry();
        }
    }

    /**
     * Build a minimal valid FlatBuffers {@code FlatGraph} containing only {@code metadataKeys}
     * (vtable slot 22) and {@code metadataValues} (vtable slot 24).
     */
    static byte[] buildFlatGraphBytes(Map<String, String> metadata) {
        List<String> keys = new ArrayList<>(metadata.keySet());
        List<String> vals = new ArrayList<>(metadata.values());
        int n = keys.size();

        int vtablePos = 4;
        int vtableLen = 26; // header(4) + slots 4..24 (11 * 2)
        int rootTablePos = 32; // 4-byte aligned after vtable
        int keysFieldPos = rootTablePos + 4;
        int valsFieldPos = rootTablePos + 8;

        int keysVecPos = rootTablePos + 12;
        int valsVecPos = keysVecPos + 4 + n * 4;
        int stringsStart = valsVecPos + 4 + n * 4;

        ByteArrayOutputStream stringsBuf = new ByteArrayOutputStream();
        int[] keyStrPos = new int[n];
        int[] valStrPos = new int[n];
        for (int i = 0; i < n; i++) {
            keyStrPos[i] = stringsStart + stringsBuf.size();
            writeFbString(stringsBuf, keys.get(i));
        }
        for (int i = 0; i < n; i++) {
            valStrPos[i] = stringsStart + stringsBuf.size();
            writeFbString(stringsBuf, vals.get(i));
        }

        ByteBuffer fb = ByteBuffer.allocate(stringsStart + stringsBuf.size())
                .order(ByteOrder.LITTLE_ENDIAN);
        // Root uoffset
        fb.putInt(0, rootTablePos);
        // Vtable at offset 4
        fb.putShort(vtablePos, (short) vtableLen);
        fb.putShort(vtablePos + 2, (short) 12); // table byte size
        fb.putShort(vtablePos + 22, (short) 4); // metadataKeys field offset
        fb.putShort(vtablePos + 24, (short) 8); // metadataValues field offset
        // Root table at offset 32
        fb.putInt(rootTablePos, rootTablePos - vtablePos);
        fb.putInt(keysFieldPos, keysVecPos - keysFieldPos);
        fb.putInt(valsFieldPos, valsVecPos - valsFieldPos);
        // metadataKeys vector
        fb.putInt(keysVecPos, n);
        for (int i = 0; i < n; i++) {
            int elemPos = keysVecPos + 4 + i * 4;
            fb.putInt(elemPos, keyStrPos[i] - elemPos);
        }
        // metadataValues vector
        fb.putInt(valsVecPos, n);
        for (int i = 0; i < n; i++) {
            int elemPos = valsVecPos + 4 + i * 4;
            fb.putInt(elemPos, valStrPos[i] - elemPos);
        }
        fb.position(stringsStart);
        fb.put(stringsBuf.toByteArray());
        return fb.array();
    }

    private static void writeFbString(ByteArrayOutputStream out, String value) {
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        ByteBuffer lenBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        lenBuf.putInt(utf8.length);
        out.writeBytes(lenBuf.array());
        out.writeBytes(utf8);
        out.write(0); // NUL terminator per FlatBuffers convention
        while (out.size() % 4 != 0) {
            out.write(0);
        }
    }
}
