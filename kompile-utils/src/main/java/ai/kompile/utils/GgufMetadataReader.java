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

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Minimal streaming reader for the GGUF key-value header — just enough to answer
 * "what is this model's context window?" or "what chat template does it declare?" without
 * loading the file or depending on an inference runtime.
 *
 * <p>The context window lives under the architecture-scoped key
 * {@code <arch>.context_length} (e.g. {@code llama.context_length},
 * {@code lfm2.context_length}), so matching is by the {@code .context_length} suffix.
 * Values are streamed and skipped (tokenizer vocab arrays run to megabytes); the scan
 * stops at the first match. Any structural surprise returns empty rather than throwing —
 * callers treat "unknown" as absence of metadata, never as an error.</p>
 */
public final class GgufMetadataReader {

    /** "GGUF" read as a little-endian u32; big-endian GGUF writes "FUGG". */
    private static final long GGUF_MAGIC = 0x46554747L;
    private static final long GGUF_MAGIC_BIG_ENDIAN = 0x47475546L;

    private static final String CONTEXT_LENGTH_KEY_SUFFIX = ".context_length";

    /** Sanity caps so a corrupt header cannot make the scan pathological. */
    private static final long MAX_KV_COUNT = 1_000_000L;
    private static final long MAX_TENSOR_INFO_SCAN = 100_000L;
    private static final long MAX_KEY_BYTES = 1L << 16;
    /** Largest string value returned; chat templates run to tens of kilobytes. */
    private static final long MAX_STRING_VALUE_BYTES = 16L << 20;

    /**
     * Lightweight GGUF header inspection summary returned by {@link #inspect(Path)}.
     * Captures the GGUF version, role ({@code model}, {@code mmproj}, {@code adapter}, {@code imatrix}),
     * architecture, declared file type / quantization scheme, split shard info, core structural
     * dimensions, and tensor quantization breakdown without reading any tensor weight payloads.
     */
    public record GgufTypeInfo(
            int version,
            long tensorCount,
            String generalType,
            String architecture,
            String modelName,
            Integer fileTypeCode,
            String fileTypeName,
            Integer quantizationVersion,
            Integer splitNo,
            Integer splitCount,
            Integer contextLength,
            Integer embeddingLength,
            Integer blockCount,
            Integer expertCount,
            Integer expertUsedCount,
            Map<String, Integer> tensorQuantCounts,
            Integer nextnPredictLayers,
            boolean hasNextnTensors) {

        /** Backward-compatible 16-arg constructor without MTP metadata. */
        public GgufTypeInfo(
                int version,
                long tensorCount,
                String generalType,
                String architecture,
                String modelName,
                Integer fileTypeCode,
                String fileTypeName,
                Integer quantizationVersion,
                Integer splitNo,
                Integer splitCount,
                Integer contextLength,
                Integer embeddingLength,
                Integer blockCount,
                Integer expertCount,
                Integer expertUsedCount,
                Map<String, Integer> tensorQuantCounts) {
            this(version, tensorCount, generalType, architecture, modelName,
                    fileTypeCode, fileTypeName, quantizationVersion, splitNo, splitCount,
                    contextLength, embeddingLength, blockCount, expertCount, expertUsedCount,
                    tensorQuantCounts, null, false);
        }

        /** Whether this GGUF declares or contains bundled NextN/MTP speculative predictor layers. */
        public boolean hasBundledMtp() {
            return hasNextnTensors || (nextnPredictLayers != null && nextnPredictLayers > 0);
        }

        /** Whether this file is a non-first shard of a split GGUF (metadata lives in shard 1). */
        public boolean isNonFirstShard() {
            return splitNo != null && splitNo > 0;
        }

        /** Whether this GGUF represents a standalone runnable model rather than an auxiliary/unsupported file. */
        public boolean isStandaloneModel() {
            if (isNonFirstShard()) {
                return false;
            }
            if (generalType == null || generalType.isBlank()) {
                return true;
            }
            String gt = generalType.toLowerCase(java.util.Locale.ROOT);
            return !gt.startsWith("adapter")
                    && !gt.equals("imatrix")
                    && !gt.startsWith("mmproj")
                    && !gt.startsWith("mtp")
                    && !gt.contains("unsupported");
        }

        /**
         * Concise one-line human-readable description suitable for CLI/server import logs.
         */
        public String summary() {
            StringBuilder sb = new StringBuilder();
            if ("big-endian-unsupported".equals(generalType)) {
                return "GGUF [big-endian-unsupported] Big-endian GGUF ('FUGG') is not supported";
            }
            if ("gguf-v1-unsupported".equals(generalType)) {
                return "GGUF v1 [gguf-v1-unsupported] Obsolete GGUF v1 format is not supported";
            }
            sb.append("GGUF v").append(version);
            if (generalType != null && !generalType.isBlank()) {
                sb.append(" [").append(generalType).append("]");
            }
            if (architecture != null && !architecture.isBlank()) {
                sb.append(" arch=").append(architecture);
            }
            String quantLabel = effectiveQuantizationLabel();
            if (quantLabel != null) {
                sb.append(" quant=").append(quantLabel);
                if (fileTypeCode != null) {
                    sb.append(" (file_type=").append(fileTypeCode).append(")");
                }
            }
            if (blockCount != null && blockCount > 0) {
                sb.append(" layers=").append(blockCount);
            }
            if (embeddingLength != null && embeddingLength > 0) {
                sb.append(" hidden=").append(embeddingLength);
            }
            if (expertCount != null && expertCount > 0) {
                sb.append(" experts=").append(expertCount);
                if (expertUsedCount != null && expertUsedCount > 0) {
                    sb.append("(top-").append(expertUsedCount).append(")");
                }
            }
            if (contextLength != null && contextLength > 0) {
                sb.append(" ctx=").append(contextLength);
            }
            if (hasBundledMtp()) {
                sb.append(" mtp=").append(nextnPredictLayers != null && nextnPredictLayers > 0 ? nextnPredictLayers : 1);
            }
            if (splitCount != null && splitCount > 1) {
                int shardNum = splitNo != null ? (splitNo + 1) : 1;
                sb.append(" shard=").append(shardNum).append("/").append(splitCount);
                if (isNonFirstShard()) {
                    sb.append(" (non-first shard; open shard 1/").append(splitCount).append(" for full metadata)");
                }
            }
            if (tensorQuantCounts != null && !tensorQuantCounts.isEmpty()) {
                sb.append(" tensors=").append(tensorCount).append(" {");
                int shown = 0;
                for (Map.Entry<String, Integer> entry : tensorQuantCounts.entrySet()) {
                    if (shown > 0) sb.append(", ");
                    if (shown >= 6) {
                        sb.append("...");
                        break;
                    }
                    sb.append(entry.getKey()).append(":").append(entry.getValue());
                    shown++;
                }
                sb.append("}");
            } else if (tensorCount > 0) {
                sb.append(" tensors=").append(tensorCount);
            }
            return sb.toString();
        }

        /**
         * Returns the declared file type name (e.g. {@code Q4_K_M}), or falls back to the dominant
         * quantized tensor type when {@code general.file_type} is absent or unrecognized.
         */
        public String effectiveQuantizationLabel() {
            if (fileTypeName != null && !fileTypeName.isBlank()) {
                return fileTypeName;
            }
            if (tensorQuantCounts == null || tensorQuantCounts.isEmpty()) {
                return null;
            }
            String bestQuant = null;
            int bestCount = -1;
            for (Map.Entry<String, Integer> entry : tensorQuantCounts.entrySet()) {
                String t = entry.getKey();
                if (!"F32".equals(t) && !"F16".equals(t) && !"BF16".equals(t) && entry.getValue() > bestCount) {
                    bestCount = entry.getValue();
                    bestQuant = t;
                }
            }
            if (bestQuant != null) {
                return bestQuant;
            }
            return tensorQuantCounts.entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey)
                    .orElse(null);
        }
    }

    /**
     * Maps llama.cpp's {@code general.file_type} ({@code llama_ftype}) code to its canonical short name.
     */
    public static String fileTypeName(int fileTypeCode) {
        return switch (fileTypeCode) {
            case 0 -> "F32";
            case 1 -> "F16";
            case 2 -> "Q4_0";
            case 3 -> "Q4_1";
            case 7 -> "Q8_0";
            case 8 -> "Q5_0";
            case 9 -> "Q5_1";
            case 10 -> "Q2_K";
            case 11 -> "Q3_K_S";
            case 12 -> "Q3_K_M";
            case 13 -> "Q3_K_L";
            case 14 -> "Q4_K_S";
            case 15 -> "Q4_K_M";
            case 16 -> "Q5_K_S";
            case 17 -> "Q5_K_M";
            case 18 -> "Q6_K";
            case 19 -> "IQ2_XXS";
            case 20 -> "IQ2_XS";
            case 21 -> "Q2_K_S";
            case 22 -> "IQ3_XS";
            case 23 -> "IQ3_XXS";
            case 24 -> "IQ1_S";
            case 25 -> "IQ4_NL";
            case 26 -> "IQ3_S";
            case 27 -> "IQ3_M";
            case 28 -> "IQ2_S";
            case 29 -> "IQ2_M";
            case 30 -> "IQ4_XS";
            case 31 -> "IQ1_M";
            case 32 -> "BF16";
            case 36 -> "TQ1_0";
            case 37 -> "TQ2_0";
            case 38 -> "MXFP4_MOE";
            case 39 -> "Q1_0";
            default -> "TYPE_" + fileTypeCode;
        };
    }

    /**
     * Maps upstream {@code ggml_type} tensor type IDs to short names for tensor-histogram summaries.
     */
    public static String tensorTypeName(int ggmlTypeId) {
        return switch (ggmlTypeId) {
            case 0 -> "F32";
            case 1 -> "F16";
            case 2 -> "Q4_0";
            case 3 -> "Q4_1";
            case 6 -> "Q5_0";
            case 7 -> "Q5_1";
            case 8 -> "Q8_0";
            case 9 -> "Q8_1";
            case 10 -> "Q2_K";
            case 11 -> "Q3_K";
            case 12 -> "Q4_K";
            case 13 -> "Q5_K";
            case 14 -> "Q6_K";
            case 15 -> "Q8_K";
            case 16 -> "IQ2_XXS";
            case 17 -> "IQ2_XS";
            case 18 -> "IQ3_XXS";
            case 19 -> "IQ1_S";
            case 20 -> "IQ4_NL";
            case 21 -> "IQ3_S";
            case 22 -> "IQ2_S";
            case 23 -> "IQ4_XS";
            case 24 -> "IQ1_M";
            case 25 -> "I8";
            case 26 -> "I16";
            case 27 -> "I32";
            case 28 -> "I64";
            case 29 -> "F64";
            case 30 -> "BF16";
            case 34 -> "TQ1_0";
            case 35 -> "TQ2_0";
            case 39 -> "MXFP4";
            default -> "GGML_" + ggmlTypeId;
        };
    }

    /**
     * Performs a single streaming header pass over {@code ggufFile} to detect its GGUF role,
     * architecture, quantization file type, structural dimensions, and tensor dtype histogram.
     * Never reads tensor weight payloads and returns empty for non-GGUF or corrupt files.
     */
    public static Optional<GgufTypeInfo> inspect(Path ggufFile) {
        if (ggufFile == null || !Files.isRegularFile(ggufFile)) {
            return Optional.empty();
        }
        try (InputStream raw = Files.newInputStream(ggufFile);
             BufferedInputStream in = new BufferedInputStream(raw, 1 << 16)) {
            long magic = readU32(in);
            if (magic == GGUF_MAGIC_BIG_ENDIAN) {
                return Optional.of(new GgufTypeInfo(
                        0, 0L, "big-endian-unsupported", null, null, null, null, null,
                        null, null, null, null, null, null, null, Collections.emptyMap()));
            }
            if (magic != GGUF_MAGIC) {
                return Optional.empty();
            }
            long version = readU32(in);
            if (version == 1) {
                return Optional.of(new GgufTypeInfo(
                        1, 0L, "gguf-v1-unsupported", null, null, null, null, null,
                        null, null, null, null, null, null, null, Collections.emptyMap()));
            }
            if (version < 2 || version > 3) {
                return Optional.empty();
            }
            long tensorCount = readU64(in);
            long kvCount = readU64(in);
            if (tensorCount < 0 || kvCount < 0 || kvCount > MAX_KV_COUNT) {
                return Optional.empty();
            }

            String generalType = null;
            String adapterType = null;
            String architecture = null;
            String modelName = null;
            Integer fileTypeCode = null;
            Integer quantVersion = null;
            Integer splitNo = null;
            Integer splitCount = null;
            Integer contextLength = null;
            Integer embeddingLength = null;
            Integer blockCount = null;
            Integer expertCount = null;
            Integer expertUsedCount = null;
            Integer poolingType = null;
            Integer nextnPredictLayers = null;
            boolean clipVision = false;
            boolean clipAudio = false;

            for (long i = 0; i < kvCount; i++) {
                String key = readKeyString(in);
                int type = (int) readU32(in);
                if ("general.type".equals(key) && type == T_STRING) {
                    generalType = readStringValue(in);
                } else if ("adapter.type".equals(key) && type == T_STRING) {
                    adapterType = readStringValue(in);
                } else if ("general.architecture".equals(key) && type == T_STRING) {
                    architecture = readStringValue(in);
                } else if ("general.name".equals(key) && type == T_STRING) {
                    modelName = readStringValue(in);
                } else if ("general.file_type".equals(key)) {
                    Long v = readIntegralScalar(in, type);
                    if (v != null && v >= 0 && v <= Integer.MAX_VALUE) {
                        fileTypeCode = v.intValue();
                    } else if (v == null) {
                        skipValue(in, type);
                    }
                } else if ("general.quantization_version".equals(key)) {
                    Long v = readIntegralScalar(in, type);
                    if (v != null && v >= 0 && v <= Integer.MAX_VALUE) {
                        quantVersion = v.intValue();
                    } else if (v == null) {
                        skipValue(in, type);
                    }
                } else if ("split.no".equals(key)) {
                    Long v = readIntegralScalar(in, type);
                    if (v != null && v >= 0 && v <= Integer.MAX_VALUE) {
                        splitNo = v.intValue();
                    } else if (v == null) {
                        skipValue(in, type);
                    }
                } else if ("split.count".equals(key)) {
                    Long v = readIntegralScalar(in, type);
                    if (v != null && v >= 0 && v <= Integer.MAX_VALUE) {
                        splitCount = v.intValue();
                    } else if (v == null) {
                        skipValue(in, type);
                    }
                } else if ("clip.has_vision_encoder".equals(key) && type == T_BOOL) {
                    clipVision = readByteStrict(in) != 0;
                } else if ("clip.has_audio_encoder".equals(key) && type == T_BOOL) {
                    clipAudio = readByteStrict(in) != 0;
                } else if (key.endsWith(".pooling_type")) {
                    Long v = readIntegralScalar(in, type);
                    if (v != null && v >= 0 && v <= Integer.MAX_VALUE) {
                        poolingType = v.intValue();
                    } else if (v == null) {
                        skipValue(in, type);
                    }
                } else if (key.endsWith(CONTEXT_LENGTH_KEY_SUFFIX)) {
                    Long v = readIntegralScalar(in, type);
                    if (v != null && v > 0 && v <= Integer.MAX_VALUE) {
                        contextLength = v.intValue();
                    } else if (v == null) {
                        skipValue(in, type);
                    }
                } else if (key.endsWith(".embedding_length")) {
                    Long v = readIntegralScalar(in, type);
                    if (v != null && v > 0 && v <= Integer.MAX_VALUE) {
                        embeddingLength = v.intValue();
                    } else if (v == null) {
                        skipValue(in, type);
                    }
                } else if (key.endsWith(".block_count")) {
                    Long v = readIntegralScalar(in, type);
                    if (v != null && v > 0 && v <= Integer.MAX_VALUE) {
                        blockCount = v.intValue();
                    } else if (v == null) {
                        skipValue(in, type);
                    }
                } else if (key.endsWith(".expert_count")) {
                    Long v = readIntegralScalar(in, type);
                    if (v != null && v > 0 && v <= Integer.MAX_VALUE) {
                        expertCount = v.intValue();
                    } else if (v == null) {
                        skipValue(in, type);
                    }
                } else if (key.endsWith(".expert_used_count")) {
                    Long v = readIntegralScalar(in, type);
                    if (v != null && v > 0 && v <= Integer.MAX_VALUE) {
                        expertUsedCount = v.intValue();
                    } else if (v == null) {
                        skipValue(in, type);
                    }
                } else if (key.endsWith(".nextn_predict_layers") || key.endsWith(".mtp_num_hidden_layers")) {
                    Long v = readIntegralScalar(in, type);
                    if (v != null && v > 0 && v <= Integer.MAX_VALUE) {
                        nextnPredictLayers = v.intValue();
                    } else if (v == null) {
                        skipValue(in, type);
                    }
                } else {
                    skipValue(in, type);
                }
            }

            // Optionally scan tensor-info descriptors right after KV section to report actual tensor quant mix.
            Map<String, Integer> tensorQuantCounts = new LinkedHashMap<>();
            boolean hasNextnTensors = false;
            if (tensorCount > 0 && tensorCount <= MAX_TENSOR_INFO_SCAN) {
                try {
                    for (long t = 0; t < tensorCount; t++) {
                        String tensorName = readKeyString(in); // tensor name
                        if (!hasNextnTensors && tensorName != null) {
                            String lowerTensor = tensorName.toLowerCase(java.util.Locale.ROOT);
                            if (lowerTensor.contains(".nextn.")
                                    || lowerTensor.startsWith("nextn.")
                                    || lowerTensor.startsWith("mtp.")
                                    || lowerTensor.contains(".mtp.")) {
                                hasNextnTensors = true;
                            }
                        }
                        long nDims = readU32(in);
                        if (nDims > 16) {
                            tensorQuantCounts.clear();
                            break;
                        }
                        skipStrict(in, nDims * 8L);
                        int tensorType = (int) readU32(in);
                        skipStrict(in, 8L); // offset
                        String typeName = tensorTypeName(tensorType);
                        tensorQuantCounts.merge(typeName, 1, Integer::sum);
                    }
                } catch (Exception ignored) {
                    // Truncated tensor table in minimal fixtures — keep KV metadata intact.
                }
            }

            if ("adapter".equalsIgnoreCase(generalType) || (adapterType != null && !adapterType.isBlank())) {
                generalType = (adapterType != null && !adapterType.isBlank()) ? ("adapter:" + adapterType) : "adapter";
            } else if ("imatrix".equalsIgnoreCase(generalType)) {
                generalType = "imatrix";
            } else if ("clip".equalsIgnoreCase(architecture) || clipVision || clipAudio) {
                if (clipVision && clipAudio) {
                    generalType = "mmproj-vision+audio";
                } else if (clipAudio) {
                    generalType = "mmproj-audio";
                } else if (clipVision) {
                    generalType = "mmproj-vision";
                } else {
                    generalType = "mmproj";
                }
            } else if (generalType == null || generalType.isBlank() || "model".equalsIgnoreCase(generalType)) {
                String fileNameLower = ggufFile.getFileName() == null
                        ? "" : ggufFile.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                if (fileNameLower.startsWith("mtp-") || fileNameLower.startsWith("mtp_")) {
                    generalType = "mtp-sidecar";
                } else if (poolingType != null && poolingType == 4) {
                    generalType = "reranker";
                } else if ((poolingType != null && poolingType > 0)
                        || "bert".equalsIgnoreCase(architecture)
                        || "nomic-bert".equalsIgnoreCase(architecture)
                        || "jina-bert-v2".equalsIgnoreCase(architecture)) {
                    generalType = "embedding";
                } else {
                    generalType = "model";
                }
            }
            String fileTypeName = fileTypeCode != null ? fileTypeName(fileTypeCode) : null;
            return Optional.of(new GgufTypeInfo(
                    (int) version,
                    tensorCount,
                    generalType,
                    architecture,
                    modelName,
                    fileTypeCode,
                    fileTypeName,
                    quantVersion,
                    splitNo,
                    splitCount,
                    contextLength,
                    embeddingLength,
                    blockCount,
                    expertCount,
                    expertUsedCount,
                    Collections.unmodifiableMap(tensorQuantCounts),
                    nextnPredictLayers,
                    hasNextnTensors));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private static String readStringValue(InputStream in) throws IOException {
        long length = readU64Bounded(in);
        if (length > MAX_STRING_VALUE_BYTES) {
            skipStrict(in, length);
            return null;
        }
        byte[] bytes = in.readNBytes((int) length);
        if (bytes.length != length) {
            throw new EOFException("truncated GGUF string value");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    // GGUF metadata value types.
    private static final int T_UINT8 = 0, T_INT8 = 1, T_UINT16 = 2, T_INT16 = 3,
            T_UINT32 = 4, T_INT32 = 5, T_FLOAT32 = 6, T_BOOL = 7,
            T_STRING = 8, T_ARRAY = 9, T_UINT64 = 10, T_INT64 = 11, T_FLOAT64 = 12;

    private GgufMetadataReader() {
    }

    /**
     * The model's declared context window from the GGUF header, or empty when the file is not
     * GGUF v2/v3, the key is absent, or the header is malformed.
     */
    public static Optional<Integer> readContextLength(Path ggufFile) {
        try (InputStream raw = Files.newInputStream(ggufFile);
             BufferedInputStream in = new BufferedInputStream(raw, 1 << 16)) {
            long kvCount = readKvCount(in);
            for (long i = 0; i < kvCount; i++) {
                String key = readKeyString(in);
                int type = (int) readU32(in);
                if (key.endsWith(CONTEXT_LENGTH_KEY_SUFFIX)) {
                    Long value = readIntegralScalar(in, type);
                    if (value != null && value > 0 && value <= Integer.MAX_VALUE) {
                        return Optional.of(value.intValue());
                    }
                    return Optional.empty();
                }
                skipValue(in, type);
            }
        } catch (Exception e) {
            // Malformed/truncated/foreign file — the contract is "empty means unknown", and this
            // module is dependency-free, so no logging here; callers log the resolved outcome.
        }
        return Optional.empty();
    }

    /**
     * The string value stored under {@code key} (for example {@code tokenizer.chat_template}), or
     * empty when the file is not GGUF v2/v3, the key is absent or not a string, or the header is
     * malformed.
     */
    public static Optional<String> readString(Path ggufFile, String key) {
        if (key == null || key.isEmpty()) {
            return Optional.empty();
        }
        try (InputStream raw = Files.newInputStream(ggufFile);
             BufferedInputStream in = new BufferedInputStream(raw, 1 << 16)) {
            long kvCount = readKvCount(in);
            for (long i = 0; i < kvCount; i++) {
                String name = readKeyString(in);
                int type = (int) readU32(in);
                if (name.equals(key)) {
                    if (type != T_STRING) {
                        return Optional.empty();
                    }
                    long length = readU64Bounded(in);
                    if (length > MAX_STRING_VALUE_BYTES) {
                        return Optional.empty();
                    }
                    byte[] bytes = in.readNBytes((int) length);
                    return bytes.length == length
                            ? Optional.of(new String(bytes, StandardCharsets.UTF_8))
                            : Optional.empty();
                }
                skipValue(in, type);
            }
        } catch (Exception e) {
            // Same contract as readContextLength: empty means unknown.
        }
        return Optional.empty();
    }

    /**
     * Reads the fixed header and returns the key-value count, or 0 when the stream is not a
     * GGUF v2/v3 header or the count is implausible, so callers' scan loops simply do not run.
     */
    private static long readKvCount(InputStream in) throws IOException {
        if (readU32(in) != GGUF_MAGIC) {
            return 0;
        }
        long version = readU32(in);
        if (version < 2 || version > 3) {
            // v1 used 32-bit counts and is long obsolete; anything newer is unknown layout.
            return 0;
        }
        readU64(in); // tensor_count — not needed
        long kvCount = readU64(in);
        return kvCount < 0 || kvCount > MAX_KV_COUNT ? 0 : kvCount;
    }

    /** Integral scalar value of the given GGUF type, or null for non-integral types. */
    private static Long readIntegralScalar(InputStream in, int type) throws IOException {
        return switch (type) {
            case T_UINT8, T_INT8 -> (long) readByteStrict(in);
            case T_UINT16, T_INT16 -> readLe(in, 2);
            case T_UINT32, T_INT32 -> readLe(in, 4);
            case T_UINT64, T_INT64 -> readLe(in, 8);
            default -> null;
        };
    }

    private static void skipValue(InputStream in, int type) throws IOException {
        switch (type) {
            case T_UINT8, T_INT8, T_BOOL -> skipStrict(in, 1);
            case T_UINT16, T_INT16 -> skipStrict(in, 2);
            case T_UINT32, T_INT32, T_FLOAT32 -> skipStrict(in, 4);
            case T_UINT64, T_INT64, T_FLOAT64 -> skipStrict(in, 8);
            case T_STRING -> skipStrict(in, readU64Bounded(in));
            case T_ARRAY -> {
                int elemType = (int) readU32(in);
                long count = readU64(in);
                if (count < 0) {
                    throw new IOException("negative GGUF array count");
                }
                switch (elemType) {
                    case T_UINT8, T_INT8, T_BOOL -> skipStrict(in, count);
                    case T_UINT16, T_INT16 -> skipStrict(in, Math.multiplyExact(count, 2L));
                    case T_UINT32, T_INT32, T_FLOAT32 -> skipStrict(in, Math.multiplyExact(count, 4L));
                    case T_UINT64, T_INT64, T_FLOAT64 -> skipStrict(in, Math.multiplyExact(count, 8L));
                    case T_STRING -> {
                        for (long i = 0; i < count; i++) {
                            skipStrict(in, readU64Bounded(in));
                        }
                    }
                    default -> throw new IOException("unsupported GGUF array element type " + elemType);
                }
            }
            default -> throw new IOException("unsupported GGUF value type " + type);
        }
    }

    private static String readKeyString(InputStream in) throws IOException {
        long len = readU64(in);
        if (len < 0 || len > MAX_KEY_BYTES) {
            throw new IOException("implausible GGUF key length " + len);
        }
        byte[] bytes = in.readNBytes((int) len);
        if (bytes.length != len) {
            throw new EOFException("truncated GGUF key");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static long readU32(InputStream in) throws IOException {
        return readLe(in, 4);
    }

    private static long readU64(InputStream in) throws IOException {
        return readLe(in, 8);
    }

    /** u64 used as a byte length — reject values that cannot be a sane in-file length. */
    private static long readU64Bounded(InputStream in) throws IOException {
        long v = readU64(in);
        if (v < 0) {
            throw new IOException("implausible GGUF length " + v);
        }
        return v;
    }

    private static long readLe(InputStream in, int bytes) throws IOException {
        long value = 0;
        for (int i = 0; i < bytes; i++) {
            value |= (long) readByteStrict(in) << (8 * i);
        }
        return value;
    }

    private static int readByteStrict(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) {
            throw new EOFException("truncated GGUF header");
        }
        return b;
    }

    private static void skipStrict(InputStream in, long n) throws IOException {
        if (n < 0) {
            throw new IOException("negative GGUF skip " + n);
        }
        in.skipNBytes(n);
    }
}
