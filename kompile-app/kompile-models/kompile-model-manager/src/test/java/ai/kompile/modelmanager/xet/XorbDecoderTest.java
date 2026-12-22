/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.modelmanager.xet;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XorbDecoderTest {

    @Test
    void bg4GroupAndUngroupRoundTripsAllLengthMod4Cases() {
        Random rng = new Random(42L);
        for (int len : new int[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 63, 64, 65, 66, 67, 65536, 65537, 65538, 65539}) {
            byte[] original = new byte[len];
            rng.nextBytes(original);
            byte[] grouped = XorbDecoder.bg4Group(original, 0, len);
            byte[] ungrouped = new byte[len];
            XorbDecoder.bg4Ungroup(grouped, 0, len, ungrouped, 0);
            assertArrayEquals(original, ungrouped, "BG4 round-trip failed for len=" + len);
        }
    }

    @Test
    void decodesMixedNoneLz4AndBg4Lz4ChunksInSingleXorb() throws Exception {
        // Chunk 0: None (raw random bytes)
        byte[] c0 = new byte[4096];
        new Random(1).nextBytes(c0);

        // Chunk 1: LZ4 (repetitive text/JSON-like)
        byte[] c1 = "transformer.layers.0.self_attn.q_proj.weight\n".repeat(400).getBytes();

        // Chunk 2: ByteGrouping4LZ4 (BF16/FP32-like structured floats with non-multiple-of-4 tail)
        ByteBuffer fb = ByteBuffer.allocate(16384 + 3).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 4096; i++) {
            fb.putFloat(1.0f + (i % 16) * 0.0001f);
        }
        fb.put((byte) 0xAA);
        fb.put((byte) 0xBB);
        fb.put((byte) 0xCC);
        byte[] c2 = fb.array();

        byte[] e0 = XorbDecoder.encodeChunk(c0, XorbDecoder.COMPRESSION_NONE);
        byte[] e1 = XorbDecoder.encodeChunk(c1, XorbDecoder.COMPRESSION_LZ4);
        byte[] e2 = XorbDecoder.encodeChunk(c2, XorbDecoder.COMPRESSION_BG4_LZ4);

        // Verify BG4+LZ4 actually compressed the structured float tensor substantially
        assertTrue(e2.length < c2.length / 2, "Expected BG4+LZ4 to compress float weights well");

        ByteArrayOutputStream xorb = new ByteArrayOutputStream();
        xorb.write(e0);
        xorb.write(e1);
        xorb.write(e2);
        byte[] serialized = xorb.toByteArray();

        assertTrue(XorbDecoder.isValidSerializedRange(serialized, 3));
        assertFalse(XorbDecoder.isValidSerializedRange(serialized, 2));

        List<byte[]> decoded = new ArrayList<>();
        List<Integer> indices = new ArrayList<>();
        XorbDecoder.decodeSerializedRange(
                serialized, 0, serialized.length, 10, 3, new XorbDecoder.ScratchBuffers(),
                (idx, data, off, len) -> {
                    indices.add(idx);
                    byte[] copy = new byte[len];
                    System.arraycopy(data, off, copy, 0, len);
                    decoded.add(copy);
                });

        assertEquals(List.of(10, 11, 12), indices);
        assertArrayEquals(c0, decoded.get(0));
        assertArrayEquals(c1, decoded.get(1));
        assertArrayEquals(c2, decoded.get(2));

        // Verify sliceSerializedRange extracts exact sub-range [11, 13) from [10, 13)
        byte[] sub = XorbDecoder.sliceSerializedRange(serialized, 10, 13, 11, 13);
        assertNotNull(sub);
        assertEquals(e1.length + e2.length, sub.length);
        List<byte[]> subDecoded = new ArrayList<>();
        XorbDecoder.decodeSerializedRange(sub, 0, sub.length, 11, 2, new XorbDecoder.ScratchBuffers(),
                (idx, data, off, len) -> {
                    byte[] copy = new byte[len];
                    System.arraycopy(data, off, copy, 0, len);
                    subDecoded.add(copy);
                });
        assertArrayEquals(c1, subDecoded.get(0));
        assertArrayEquals(c2, subDecoded.get(1));
    }

    @Test
    void rejectsTruncatedOrUnsupportedVersionHeaders() throws Exception {
        byte[] valid = XorbDecoder.encodeChunk("hello world".getBytes(), XorbDecoder.COMPRESSION_NONE);
        byte[] truncated = new byte[valid.length - 1];
        System.arraycopy(valid, 0, truncated, 0, truncated.length);
        assertThrows(IOException.class, () ->
                XorbDecoder.decodeSerializedRange(truncated, 0, truncated.length, 0, 1,
                        new XorbDecoder.ScratchBuffers(), (i, d, o, l) -> { }));

        byte[] badVersion = valid.clone();
        badVersion[0] = 9;
        assertThrows(IOException.class, () ->
                XorbDecoder.decodeSerializedRange(badVersion, 0, badVersion.length, 0, 1,
                        new XorbDecoder.ScratchBuffers(), (i, d, o, l) -> { }));
    }
}
