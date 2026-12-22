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

import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorInputStream;
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorOutputStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/**
 * Pure-Java decoder (and test encoder) for the HuggingFace Xet XORB chunk serialization format.
 *
 * <p>Each chunk in a serialized XORB consists of an 8-byte header followed by compressed bytes:
 * {@code version(1) | compressed_size(3, LE) | compression_type(1) | uncompressed_size(3, LE)}.</p>
 *
 * <p>Supported compression types per the official Xet specification:
 * <ul>
 *   <li>{@code 0} — {@code None} (raw bytes)</li>
 *   <li>{@code 1} — {@code LZ4} (LZ4 Frame format)</li>
 *   <li>{@code 2} — {@code ByteGrouping4LZ4} (4-byte positional grouping + LZ4 Frame format)</li>
 * </ul>
 *
 * <p>Uses a zero-allocation inline LZ4 Frame decoder for standard independent-block frames
 * (reusing per-worker {@link ScratchBuffers}) and falls back to Commons Compress
 * {@link FramedLZ4CompressorInputStream} for exotic frame flags.</p>
 */
public final class XorbDecoder {

    public static final int CHUNK_HEADER_SIZE = 8;
    public static final int VERSION_0 = 0;
    public static final int COMPRESSION_NONE = 0;
    public static final int COMPRESSION_LZ4 = 1;
    public static final int COMPRESSION_BG4_LZ4 = 2;
    /** Maximum uncompressed chunk size allowed by the Xet spec (128 KiB). */
    public static final int MAX_CHUNK_BYTES = 128 * 1024;
    /** Generous upper bound for serialized compressed chunk payload (128 KiB + frame overhead). */
    public static final int MAX_COMPRESSED_CHUNK_BYTES = MAX_CHUNK_BYTES + 4096;

    private static final int LZ4_FRAME_MAGIC = 0x184D2204;

    private XorbDecoder() { }

    /**
     * Reusable per-worker scratch buffers so decoding hundreds of thousands of 64 KiB chunks
     * produces zero per-chunk heap allocations.
     */
    public static final class ScratchBuffers {
        public final byte[] lz4Out = new byte[MAX_CHUNK_BYTES];
        public final byte[] chunkOut = new byte[MAX_CHUNK_BYTES];
    }

    /** Callback receiving each decoded chunk in ascending chunk-index order. */
    @FunctionalInterface
    public interface ChunkConsumer {
        /**
         * @param chunkIndex global chunk index within the XORB
         * @param data       buffer containing the uncompressed chunk bytes (do not retain reference)
         * @param offset     start offset inside {@code data}
         * @param length     uncompressed byte length
         */
        void accept(int chunkIndex, byte[] data, int offset, int length) throws IOException;
    }

    /**
     * Decodes {@code expectedChunks} consecutive serialized chunks starting at {@code startChunkIndex}
     * from {@code serialized[offset .. offset + length)} and emits each uncompressed chunk to {@code consumer}.
     */
    public static void decodeSerializedRange(
            byte[] serialized,
            int offset,
            int length,
            int startChunkIndex,
            int expectedChunks,
            ScratchBuffers scratch,
            ChunkConsumer consumer) throws IOException {
        int pos = offset;
        int end = offset + length;
        if (offset < 0 || length < 0 || end > serialized.length) {
            throw new IOException("Invalid serialized XORB slice bounds");
        }
        int decodedCount = 0;
        while (decodedCount < expectedChunks) {
            if (pos + CHUNK_HEADER_SIZE > end) {
                throw new IOException("Truncated XORB chunk header at chunk "
                        + (startChunkIndex + decodedCount) + " (decoded " + decodedCount
                        + " of " + expectedChunks + ")");
            }
            int version = serialized[pos] & 0xFF;
            if (version != VERSION_0) {
                throw new IOException("Unsupported XORB chunk version " + version
                        + " at chunk " + (startChunkIndex + decodedCount));
            }
            int compressedSize = readLE24(serialized, pos + 1);
            int compressionType = serialized[pos + 4] & 0xFF;
            int uncompressedSize = readLE24(serialized, pos + 5);
            pos += CHUNK_HEADER_SIZE;

            if (uncompressedSize > MAX_CHUNK_BYTES || compressedSize > MAX_COMPRESSED_CHUNK_BYTES) {
                throw new IOException("XORB chunk size exceeds spec limits at chunk "
                        + (startChunkIndex + decodedCount) + " (compressed=" + compressedSize
                        + ", uncompressed=" + uncompressedSize + ")");
            }
            if (pos + compressedSize > end) {
                throw new IOException("Truncated XORB chunk payload at chunk "
                        + (startChunkIndex + decodedCount) + " (need " + compressedSize
                        + " bytes, have " + (end - pos) + ")");
            }

            int chunkIndex = startChunkIndex + decodedCount;
            switch (compressionType) {
                case COMPRESSION_NONE -> {
                    if (compressedSize != uncompressedSize) {
                        throw new IOException("Uncompressed XORB chunk size mismatch at chunk " + chunkIndex
                                + ": compressed=" + compressedSize + ", uncompressed=" + uncompressedSize);
                    }
                    consumer.accept(chunkIndex, serialized, pos, uncompressedSize);
                }
                case COMPRESSION_LZ4 -> {
                    int actual = decodeLz4Frame(
                            serialized, pos, compressedSize, scratch.chunkOut, uncompressedSize);
                    if (actual != uncompressedSize) {
                        throw new IOException("LZ4 decoded size mismatch at chunk " + chunkIndex
                                + ": expected " + uncompressedSize + ", got " + actual);
                    }
                    consumer.accept(chunkIndex, scratch.chunkOut, 0, uncompressedSize);
                }
                case COMPRESSION_BG4_LZ4 -> {
                    int actual = decodeLz4Frame(
                            serialized, pos, compressedSize, scratch.lz4Out, uncompressedSize);
                    if (actual != uncompressedSize) {
                        throw new IOException("BG4+LZ4 decoded size mismatch at chunk " + chunkIndex
                                + ": expected " + uncompressedSize + ", got " + actual);
                    }
                    bg4Ungroup(scratch.lz4Out, 0, uncompressedSize, scratch.chunkOut, 0);
                    consumer.accept(chunkIndex, scratch.chunkOut, 0, uncompressedSize);
                }
                default -> throw new IOException("Unsupported XORB compression type " + compressionType
                        + " at chunk " + chunkIndex);
            }

            pos += compressedSize;
            decodedCount++;
        }
        if (pos != end) {
            throw new IOException("Trailing bytes after decoding " + expectedChunks
                    + " XORB chunks: " + (end - pos) + " leftover bytes");
        }
    }

    /**
     * Validates that {@code serialized} contains exactly {@code expectedChunks} complete XORB chunks
     * without decompressing them.
     */
    public static boolean isValidSerializedRange(byte[] serialized, int expectedChunks) {
        if (serialized == null || expectedChunks <= 0) {
            return false;
        }
        int pos = 0;
        int count = 0;
        while (count < expectedChunks) {
            if (pos + CHUNK_HEADER_SIZE > serialized.length) {
                return false;
            }
            if ((serialized[pos] & 0xFF) != VERSION_0) {
                return false;
            }
            int compressedSize = readLE24(serialized, pos + 1);
            int compressionType = serialized[pos + 4] & 0xFF;
            int uncompressedSize = readLE24(serialized, pos + 5);
            if (compressionType > COMPRESSION_BG4_LZ4
                    || uncompressedSize > MAX_CHUNK_BYTES
                    || compressedSize > MAX_COMPRESSED_CHUNK_BYTES) {
                return false;
            }
            pos += CHUNK_HEADER_SIZE + compressedSize;
            if (pos > serialized.length) {
                return false;
            }
            count++;
        }
        return pos == serialized.length;
    }

    /**
     * Slices a sub-range {@code [wantStart, wantEnd)} out of a larger cached serialized XORB segment
     * {@code [cachedStart, cachedEnd)} by scanning 8-byte chunk headers.
     *
     * @return slice containing the exact serialized bytes for {@code [wantStart, wantEnd)}, or {@code null} if invalid
     */
    public static byte[] sliceSerializedRange(
            byte[] cachedSerialized, int cachedStart, int cachedEnd, int wantStart, int wantEnd) {
        if (cachedSerialized == null || wantStart < cachedStart || wantEnd > cachedEnd || wantStart >= wantEnd) {
            return null;
        }
        if (wantStart == cachedStart && wantEnd == cachedEnd) {
            return cachedSerialized;
        }
        int pos = 0;
        int sliceStartPos = -1;
        int sliceEndPos = -1;
        for (int idx = cachedStart; idx < cachedEnd; idx++) {
            if (idx == wantStart) {
                sliceStartPos = pos;
            }
            if (pos + CHUNK_HEADER_SIZE > cachedSerialized.length) {
                return null;
            }
            if ((cachedSerialized[pos] & 0xFF) != VERSION_0) {
                return null;
            }
            int compressedSize = readLE24(cachedSerialized, pos + 1);
            pos += CHUNK_HEADER_SIZE + compressedSize;
            if (pos > cachedSerialized.length) {
                return null;
            }
            if (idx + 1 == wantEnd) {
                sliceEndPos = pos;
                break;
            }
        }
        if (sliceStartPos < 0 || sliceEndPos < sliceStartPos) {
            return null;
        }
        return Arrays.copyOfRange(cachedSerialized, sliceStartPos, sliceEndPos);
    }

    /**
     * Reverses Xet's 4-byte positional grouping (BG4):
     * grouped {@code [A1, B1, ..., A2, B2, ..., A3, B3, ..., A4, B4, ...]}
     * back into {@code [A1, A2, A3, A4, B1, B2, B3, B4, ...]}.
     */
    public static void bg4Ungroup(byte[] src, int srcOff, int len, byte[] dst, int dstOff) {
        int fullGroups = len >>> 2;
        int rem = len & 3;
        int g0 = srcOff;
        int g1 = g0 + fullGroups + (rem >= 1 ? 1 : 0);
        int g2 = g1 + fullGroups + (rem >= 2 ? 1 : 0);
        int g3 = g2 + fullGroups + (rem >= 3 ? 1 : 0);
        int out = dstOff;
        for (int i = 0; i < fullGroups; i++) {
            dst[out]     = src[g0 + i];
            dst[out + 1] = src[g1 + i];
            dst[out + 2] = src[g2 + i];
            dst[out + 3] = src[g3 + i];
            out += 4;
        }
        if (rem >= 1) {
            dst[out] = src[g0 + fullGroups];
        }
        if (rem >= 2) {
            dst[out + 1] = src[g1 + fullGroups];
        }
        if (rem >= 3) {
            dst[out + 2] = src[g2 + fullGroups];
        }
    }

    /**
     * Applies Xet's 4-byte positional grouping (BG4). Used for testing and round-trip verification.
     */
    public static byte[] bg4Group(byte[] src, int srcOff, int len) {
        byte[] dst = new byte[len];
        int fullGroups = len >>> 2;
        int rem = len & 3;
        int g0 = 0;
        int g1 = fullGroups + (rem >= 1 ? 1 : 0);
        int g2 = g1 + fullGroups + (rem >= 2 ? 1 : 0);
        int g3 = g2 + fullGroups + (rem >= 3 ? 1 : 0);
        int in = srcOff;
        for (int i = 0; i < fullGroups; i++) {
            dst[g0 + i] = src[in];
            dst[g1 + i] = src[in + 1];
            dst[g2 + i] = src[in + 2];
            dst[g3 + i] = src[in + 3];
            in += 4;
        }
        if (rem >= 1) {
            dst[g0 + fullGroups] = src[in];
        }
        if (rem >= 2) {
            dst[g1 + fullGroups] = src[in + 1];
        }
        if (rem >= 3) {
            dst[g2 + fullGroups] = src[in + 2];
        }
        return dst;
    }

    /**
     * Encodes one raw chunk into Xet XORB serialized format ({@code [8-byte header][payload]}).
     * Useful for tests and conformance verification.
     */
    public static byte[] encodeChunk(byte[] raw, int compressionType) throws IOException {
        if (raw.length > MAX_CHUNK_BYTES) {
            throw new IllegalArgumentException("Chunk exceeds 128 KiB limit: " + raw.length);
        }
        byte[] payload;
        switch (compressionType) {
            case COMPRESSION_NONE -> payload = raw;
            case COMPRESSION_LZ4 -> payload = encodeLz4Frame(raw);
            case COMPRESSION_BG4_LZ4 -> payload = encodeLz4Frame(bg4Group(raw, 0, raw.length));
            default -> throw new IllegalArgumentException("Unsupported compression type: " + compressionType);
        }
        byte[] out = new byte[CHUNK_HEADER_SIZE + payload.length];
        out[0] = (byte) VERSION_0;
        writeLE24(out, 1, payload.length);
        out[4] = (byte) compressionType;
        writeLE24(out, 5, raw.length);
        System.arraycopy(payload, 0, out, CHUNK_HEADER_SIZE, payload.length);
        return out;
    }

    private static byte[] encodeLz4Frame(byte[] input) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(input.length + 32);
        try (FramedLZ4CompressorOutputStream lz4 = new FramedLZ4CompressorOutputStream(baos)) {
            lz4.write(input);
        }
        return baos.toByteArray();
    }

    /**
     * Fast inline LZ4 Frame decoder for standard independent-block frames; falls back to
     * {@link FramedLZ4CompressorInputStream} for dependent blocks, preset dictionaries, or skippable frames.
     */
    static int decodeLz4Frame(byte[] src, int srcOff, int srcLen, byte[] dst, int expectedOutLen)
            throws IOException {
        int end = srcOff + srcLen;
        if (srcLen < 7) {
            throw new IOException("Truncated LZ4 frame (" + srcLen + " bytes)");
        }
        int magic = readLE32(src, srcOff);
        if (magic != LZ4_FRAME_MAGIC) {
            return decodeLz4FrameFallback(src, srcOff, srcLen, dst, expectedOutLen);
        }
        int flg = src[srcOff + 4] & 0xFF;
        int version = (flg >>> 6) & 0x03;
        boolean blockIndep = (flg & 0x20) != 0;
        boolean blockChecksum = (flg & 0x10) != 0;
        boolean hasContentSize = (flg & 0x08) != 0;
        boolean hasContentChecksum = (flg & 0x04) != 0;
        boolean hasDictId = (flg & 0x01) != 0;
        if (version != 1 || !blockIndep || hasDictId) {
            return decodeLz4FrameFallback(src, srcOff, srcLen, dst, expectedOutLen);
        }

        int pos = srcOff + 6; // magic(4) + FLG(1) + BD(1)
        if (hasContentSize) {
            pos += 8;
        }
        pos += 1; // header checksum (HC)
        if (pos > end) {
            throw new IOException("Truncated LZ4 frame header");
        }

        int outPos = 0;
        while (true) {
            if (pos + 4 > end) {
                throw new IOException("Truncated LZ4 block size header");
            }
            int rawBlockSize = readLE32(src, pos);
            pos += 4;
            if (rawBlockSize == 0) {
                if (hasContentChecksum && pos + 4 > end) {
                    throw new IOException("Truncated LZ4 content checksum");
                }
                return outPos;
            }
            boolean uncompressed = (rawBlockSize & 0x8000_0000) != 0;
            int blockSize = rawBlockSize & 0x7FFF_FFFF;
            if (pos + blockSize > end) {
                throw new IOException("Truncated LZ4 block payload (need " + blockSize + " bytes)");
            }
            if (uncompressed) {
                if (outPos + blockSize > expectedOutLen || outPos + blockSize > dst.length) {
                    throw new IOException("LZ4 uncompressed block overflows destination buffer");
                }
                System.arraycopy(src, pos, dst, outPos, blockSize);
                outPos += blockSize;
            } else {
                outPos = decodeLz4Block(src, pos, pos + blockSize, dst, outPos, Math.min(expectedOutLen, dst.length));
            }
            pos += blockSize;
            if (blockChecksum) {
                pos += 4;
                if (pos > end) {
                    throw new IOException("Truncated LZ4 block checksum");
                }
            }
        }
    }

    private static int decodeLz4Block(
            byte[] src, int sPos, int sEnd, byte[] dst, int dPos, int dLimit) throws IOException {
        int blockStartOut = dPos;
        while (sPos < sEnd) {
            int token = src[sPos++] & 0xFF;
            int litLen = token >>> 4;
            if (litLen == 15) {
                int add;
                do {
                    if (sPos >= sEnd) {
                        throw new IOException("Truncated LZ4 literal length");
                    }
                    add = src[sPos++] & 0xFF;
                    litLen += add;
                } while (add == 255);
            }
            if (sPos + litLen > sEnd || dPos + litLen > dLimit) {
                throw new IOException("LZ4 literal out of bounds");
            }
            if (litLen > 0) {
                System.arraycopy(src, sPos, dst, dPos, litLen);
                sPos += litLen;
                dPos += litLen;
            }
            if (sPos == sEnd) {
                break;
            }
            if (sPos + 2 > sEnd) {
                throw new IOException("Truncated LZ4 match offset");
            }
            int matchOffset = (src[sPos] & 0xFF) | ((src[sPos + 1] & 0xFF) << 8);
            sPos += 2;
            if (matchOffset == 0 || matchOffset > (dPos - blockStartOut)) {
                throw new IOException("Invalid LZ4 match offset " + matchOffset);
            }
            int matchLen = (token & 0x0F) + 4;
            if ((token & 0x0F) == 15) {
                int add;
                do {
                    if (sPos >= sEnd) {
                        throw new IOException("Truncated LZ4 match length");
                    }
                    add = src[sPos++] & 0xFF;
                    matchLen += add;
                } while (add == 255);
            }
            if (dPos + matchLen > dLimit) {
                throw new IOException("LZ4 match overflows destination buffer");
            }
            int matchSrc = dPos - matchOffset;
            if (matchOffset >= matchLen) {
                System.arraycopy(dst, matchSrc, dst, dPos, matchLen);
                dPos += matchLen;
            } else {
                for (int i = 0; i < matchLen; i++) {
                    dst[dPos++] = dst[matchSrc++];
                }
            }
        }
        return dPos;
    }

    private static int decodeLz4FrameFallback(
            byte[] src, int srcOff, int srcLen, byte[] dst, int expectedOutLen) throws IOException {
        int outPos = 0;
        try (InputStream in = new FramedLZ4CompressorInputStream(
                new ByteArrayInputStream(src, srcOff, srcLen), true)) {
            int n;
            while (outPos < dst.length
                    && (n = in.read(dst, outPos, Math.min(dst.length - outPos, expectedOutLen - outPos + 1))) != -1) {
                outPos += n;
                if (outPos > expectedOutLen) {
                    throw new IOException("LZ4 frame output exceeded expected uncompressed size " + expectedOutLen);
                }
            }
            if (in.read() != -1) {
                throw new IOException("LZ4 frame output exceeded expected uncompressed size " + expectedOutLen);
            }
        }
        return outPos;
    }

    private static int readLE24(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16);
    }

    private static int readLE32(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    private static void writeLE24(byte[] b, int off, int value) {
        b[off] = (byte) (value & 0xFF);
        b[off + 1] = (byte) ((value >>> 8) & 0xFF);
        b[off + 2] = (byte) ((value >>> 16) & 0xFF);
    }
}
