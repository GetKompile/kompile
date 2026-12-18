/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.utils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Pure-JDK header-only metadata reader for SameDiff model artifacts ({@code .sdz}, {@code .sdnb},
 * sharded {@code *.shard0-of-*.sdnb}, and {@code .fb}).
 *
 * <p>Reads only the {@code FlatGraph} {@code metadataKeys} / {@code metadataValues} FlatBuffer
 * vectors (vtable offsets 22 and 24) using bounded random-access seeks, never loading tensor weight
 * payloads and never initializing ND4J/native libraries. For {@code .sdz} archives written by
 * {@code SDZSerializer} (which uses {@link ZipEntry#STORED}), seeks directly into the embedded
 * {@code model.sdnb} / {@code model.shard0-of-*.sdnb} entry without inflating or copying the
 * archive. Any structural surprise or non-SameDiff file returns empty rather than throwing.</p>
 */
public final class SameDiffMetadataReader {

    /** Canonical metadata keys persisted inside {@code FlatGraph} metadata maps. */
    public static final String KEY_CONTEXT_LENGTH = "context_length";
    public static final String KEY_ARCHITECTURE = "general.architecture";
    public static final String KEY_MODEL_NAME = "general.name";
    public static final String KEY_HIDDEN_SIZE = "hidden_size";
    public static final String KEY_NUM_LAYERS = "num_layers";
    public static final String KEY_ATTENTION_HEADS = "num_attention_heads";
    public static final String KEY_KV_HEADS = "num_key_value_heads";
    public static final String KEY_VOCAB_SIZE = "vocab_size";
    public static final String KEY_CHAT_TEMPLATE = "tokenizer.chat_template";
    public static final String KEY_SOURCE_FORMAT = "kompile.source.format";

    /** Internal SameDiffSerializer keys regenerated on each save and excluded from preservation. */
    private static final Set<String> INTERNAL_SERIALIZER_KEYS = Set.of(
            "nd4j.format.version",
            "nd4j.format.type",
            "framework.version",
            "creation.time",
            "shard.index",
            "shard.type");

    private static final List<String> CONTEXT_LENGTH_KEYS = List.of(
            KEY_CONTEXT_LENGTH,
            "max_position_embeddings",
            "max_sequence_length",
            "max_seq_len",
            "seq_length",
            "n_ctx",
            "model_max_length",
            "model.context_length");

    private static final List<String> ARCHITECTURE_KEYS = List.of(
            KEY_ARCHITECTURE,
            "architecture",
            "model_type");

    private static final List<String> MODEL_NAME_KEYS = List.of(
            KEY_MODEL_NAME,
            "model_name");

    private static final List<String> HIDDEN_SIZE_KEYS = List.of(
            KEY_HIDDEN_SIZE,
            "embedding_length");

    private static final List<String> CHAT_TEMPLATE_KEYS = List.of(
            KEY_CHAT_TEMPLATE,
            "chat_template");

    private static final byte[] SDNB_MAGIC = {'S', 'D', 'N', 'B'};
    private static final long SDNB_HEADER_SIZE = 32L;

    /** FlatGraph vtable byte offsets (see {@code org.nd4j.graph.FlatGraph}). */
    private static final int VTABLE_METADATA_KEYS = 22;
    private static final int VTABLE_METADATA_VALUES = 24;

    /** Safety caps so corrupt/foreign files cannot trigger pathological allocations. */
    private static final int MAX_METADATA_ENTRIES = 16_384;
    private static final int MAX_STRING_BYTES = 16 << 20;
    private static final int MAX_DEFLATED_ENTRY_BYTES = 64 << 20;

    // ZIP signatures
    private static final int ZIP_LOCAL_FILE_HEADER_SIG = 0x04034b50;
    private static final int ZIP_CENTRAL_DIR_HEADER_SIG = 0x02014b50;
    private static final int ZIP_EOCD_SIG = 0x06054b50;
    private static final int ZIP64_EOCD_LOCATOR_SIG = 0x07064b50;
    private static final int ZIP64_EOCD_SIG = 0x06064b50;
    private static final int ZIP64_EXTRA_HEADER_ID = 0x0001;

    private SameDiffMetadataReader() {
    }

    /** True when {@code path} has a SameDiff model extension ({@code .sdz}, {@code .sdnb}, {@code .fb}). */
    public static boolean isSameDiffArtifact(Path path) {
        if (path == null || path.getFileName() == null) return false;
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".sdz") || name.endsWith(".sdnb") || name.endsWith(".fb");
    }

    /**
     * Read all {@code FlatGraph} metadata key-value pairs from a SameDiff model file or directory
     * ({@code .sdz}, {@code .sdnb}, sharded {@code *.shard0-of-*.sdnb}, or {@code .fb}), or an
     * empty map when unavailable or unreadable.
     */
    public static Map<String, String> readMetadata(Path modelLocation) {
        if (modelLocation == null) return Collections.emptyMap();
        try {
            Path target = resolveTargetFile(modelLocation);
            if (target == null || !Files.isRegularFile(target)) {
                return Collections.emptyMap();
            }
            byte[] prefix = readPrefix(target, 4);
            if (prefix.length < 4) {
                return Collections.emptyMap();
            }
            if (isZipMagic(prefix)) {
                return readFromSdz(target);
            }
            if (isSdnbMagic(prefix)) {
                return readFromSdnbFile(target);
            }
            String lower = target.getFileName().toString().toLowerCase(Locale.ROOT);
            if (lower.endsWith(".fb")) {
                return readFromRawFlatGraphFile(target);
            }
            return Collections.emptyMap();
        } catch (Exception ignored) {
            return Collections.emptyMap();
        }
    }

    /**
     * Read user/model metadata suitable for re-persisting across optimization or compilation,
     * omitting internal {@code SameDiffSerializer} keys that are regenerated on save.
     */
    public static Map<String, String> readPreservableMetadata(Path modelLocation) {
        Map<String, String> all = readMetadata(modelLocation);
        if (all.isEmpty()) return Collections.emptyMap();
        Map<String, String> filtered = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : all.entrySet()) {
            String key = entry.getKey();
            if (key != null && !key.isBlank() && !INTERNAL_SERIALIZER_KEYS.contains(key)) {
                filtered.put(key, entry.getValue() == null ? "" : entry.getValue());
            }
        }
        return filtered.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(filtered);
    }

    /** Context window declared in the SameDiff model metadata, or empty when absent. */
    public static Optional<Integer> readContextLength(Path modelLocation) {
        return extractContextLength(readMetadata(modelLocation));
    }

    /** Extract context window from an already-read SameDiff metadata map. */
    public static Optional<Integer> extractContextLength(Map<String, String> metadata) {
        if (metadata == null || metadata.isEmpty()) return Optional.empty();
        for (String key : CONTEXT_LENGTH_KEYS) {
            Optional<Integer> value = parsePositiveInt(metadata.get(key));
            if (value.isPresent()) return value;
        }
        for (Map.Entry<String, String> entry : metadata.entrySet()) {
            String key = entry.getKey();
            if (key != null && key.endsWith(".context_length")) {
                Optional<Integer> value = parsePositiveInt(entry.getValue());
                if (value.isPresent()) return value;
            }
        }
        return Optional.empty();
    }

    /** Architecture declared in the SameDiff model metadata (e.g. {@code lfm2}, {@code llama}). */
    public static Optional<String> readArchitecture(Path modelLocation) {
        return extractFirstString(readMetadata(modelLocation), ARCHITECTURE_KEYS);
    }

    /** Extract architecture from an already-read SameDiff metadata map. */
    public static Optional<String> extractArchitecture(Map<String, String> metadata) {
        return extractFirstString(metadata, ARCHITECTURE_KEYS);
    }

    /** Human-readable model name declared in the SameDiff model metadata. */
    public static Optional<String> readModelName(Path modelLocation) {
        return extractFirstString(readMetadata(modelLocation), MODEL_NAME_KEYS);
    }

    /** Extract model name from an already-read SameDiff metadata map. */
    public static Optional<String> extractModelName(Map<String, String> metadata) {
        return extractFirstString(metadata, MODEL_NAME_KEYS);
    }

    /** Hidden / embedding size declared in the SameDiff model metadata. */
    public static Optional<Integer> readHiddenSize(Path modelLocation) {
        return extractHiddenSize(readMetadata(modelLocation));
    }

    /** Extract hidden / embedding size from an already-read SameDiff metadata map. */
    public static Optional<Integer> extractHiddenSize(Map<String, String> metadata) {
        if (metadata == null || metadata.isEmpty()) return Optional.empty();
        for (String key : HIDDEN_SIZE_KEYS) {
            Optional<Integer> value = parsePositiveInt(metadata.get(key));
            if (value.isPresent()) return value;
        }
        for (Map.Entry<String, String> entry : metadata.entrySet()) {
            String key = entry.getKey();
            if (key != null && key.endsWith(".embedding_length")) {
                Optional<Integer> value = parsePositiveInt(entry.getValue());
                if (value.isPresent()) return value;
            }
        }
        return Optional.empty();
    }

    /** Chat template stored in the SameDiff model metadata, or empty when absent. */
    public static Optional<String> readChatTemplate(Path modelLocation) {
        return extractFirstString(readMetadata(modelLocation), CHAT_TEMPLATE_KEYS);
    }

    /** Extract chat template from an already-read SameDiff metadata map. */
    public static Optional<String> extractChatTemplate(Map<String, String> metadata) {
        return extractFirstString(metadata, CHAT_TEMPLATE_KEYS);
    }

    /** Resolve a file, sharded base path, or directory to the concrete primary SameDiff artifact. */
    public static Path resolveTargetFile(Path location) {
        if (location == null) return null;
        if (Files.isRegularFile(location)) {
            if (Files.exists(location)) {
                try {
                    if (Files.size(location) > 0) {
                        return location;
                    }
                } catch (IOException ignored) {
                    return location;
                }
            }
            // A 0-byte sharded marker file (e.g. model.sdnb) sits beside model.shard0-of-N.sdnb.
            Path shard0 = findShard0ForBase(location);
            if (shard0 != null) return shard0;
            return location;
        }
        if (Files.isDirectory(location)) {
            return findPrimarySameDiffInDirectory(location);
        }
        // Non-existent sharded base path like /dir/model -> /dir/model.shard0-of-N.sdnb
        return findShard0ForBase(location);
    }

    private static Path findShard0ForBase(Path basePath) {
        Path normalized = basePath.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        Path fileName = normalized.getFileName();
        if (parent == null || fileName == null || !Files.isDirectory(parent)) {
            return null;
        }
        String rawName = fileName.toString();
        String stem = rawName.toLowerCase(Locale.ROOT).endsWith(".sdnb")
                ? rawName.substring(0, rawName.length() - 5)
                : rawName;
        String prefix = stem + ".shard0-of-";
        try (Stream<Path> entries = Files.list(parent)) {
            return entries.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().startsWith(prefix))
                    .sorted()
                    .findFirst()
                    .orElse(null);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static Path findPrimarySameDiffInDirectory(Path directory) {
        List<Path> candidates;
        try (Stream<Path> entries = Files.list(directory)) {
            candidates = entries.filter(Files::isRegularFile)
                    .filter(SameDiffMetadataReader::isSameDiffArtifact)
                    .filter(p -> {
                        String lower = p.getFileName().toString().toLowerCase(Locale.ROOT);
                        return !lower.contains("vision_encoder") && !lower.contains("mmproj");
                    })
                    .sorted(Comparator.comparingInt(SameDiffMetadataReader::artifactPriority)
                            .thenComparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (IOException ignored) {
            return null;
        }
        for (Path candidate : candidates) {
            try {
                if (Files.size(candidate) > 0) {
                    return candidate;
                }
            } catch (IOException ignored) {
                // Skip unreadable
            }
        }
        return null;
    }

    private static int artifactPriority(Path path) {
        String lower = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (lower.endsWith(".sdz")) return 0;
        if (lower.contains(".shard0-of-") && lower.endsWith(".sdnb")) return 1;
        if (lower.endsWith(".sdnb") && !lower.contains(".shard")) return 2;
        if (lower.endsWith(".sdnb")) return 3;
        return 4;
    }

    private static Map<String, String> readFromSdz(Path sdzPath) throws IOException {
        String entryName;
        int method;
        long entrySize;
        try (ZipFile zip = new ZipFile(sdzPath.toFile())) {
            ZipEntry entry = selectPrimarySdnbZipEntry(zip);
            if (entry == null) {
                return Collections.emptyMap();
            }
            entryName = entry.getName();
            method = entry.getMethod();
            entrySize = entry.getSize();
            if (method != ZipEntry.STORED) {
                return readFromZipStream(zip, entry);
            }
        }

        // Fast path for STORED SDNB entries (standard SDZSerializer output): seek straight into
        // the archive at the entry's raw data offset without copying or decompressing gigabytes.
        try (FileChannel channel = FileChannel.open(sdzPath, StandardOpenOption.READ)) {
            EntryRange range = findStoredZipEntryDataRange(channel, entryName);
            if (range != null && range.length() >= SDNB_HEADER_SIZE) {
                return readSdnbFromSlice(new ChannelSlice(channel, range.offset(), range.length()));
            }
        }

        // Fallback if ZIP central directory layout had an unusual quirk.
        if (entrySize >= 0 && entrySize <= MAX_DEFLATED_ENTRY_BYTES) {
            try (ZipFile zip = new ZipFile(sdzPath.toFile())) {
                ZipEntry entry = zip.getEntry(entryName);
                if (entry != null) {
                    return readFromZipStream(zip, entry);
                }
            }
        }
        return Collections.emptyMap();
    }

    private static Map<String, String> readFromZipStream(ZipFile zip, ZipEntry entry) throws IOException {
        if (entry.getSize() > MAX_DEFLATED_ENTRY_BYTES) {
            return Collections.emptyMap();
        }
        try (InputStream in = zip.getInputStream(entry)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > MAX_DEFLATED_ENTRY_BYTES) {
                    return Collections.emptyMap();
                }
                baos.write(buf, 0, n);
            }
            byte[] data = baos.toByteArray();
            return readSdnbFromSlice(new ArraySlice(data, 0, data.length));
        }
    }

    private static ZipEntry selectPrimarySdnbZipEntry(ZipFile zip) {
        List<ZipEntry> candidates = new ArrayList<>();
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            if (entry.isDirectory()) continue;
            String name = entry.getName();
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".sdnb") || lower.equals("model") || lower.endsWith("/model")
                    || lower.contains(".shard0-of-")) {
                candidates.add(entry);
            }
        }
        if (candidates.isEmpty()) return null;
        candidates.sort(Comparator.comparingInt(SameDiffMetadataReader::zipEntryPriority)
                .thenComparing(ZipEntry::getName));
        return candidates.get(0);
    }

    private static int zipEntryPriority(ZipEntry entry) {
        String lower = entry.getName().toLowerCase(Locale.ROOT);
        if (lower.equals("model.sdnb")) return 0;
        if (lower.startsWith("model.shard0-of-") && lower.endsWith(".sdnb")) return 1;
        if (lower.contains(".shard0-of-") && lower.endsWith(".sdnb")) return 2;
        if (lower.endsWith(".sdnb") && !lower.contains(".shard")) return 3;
        if (lower.equals("model") || lower.startsWith("model.shard0-of-")) return 4;
        if (lower.endsWith(".sdnb")) return 5;
        return 6;
    }

    private static Map<String, String> readFromSdnbFile(Path sdnbPath) throws IOException {
        try (FileChannel channel = FileChannel.open(sdnbPath, StandardOpenOption.READ)) {
            return readSdnbFromSlice(new ChannelSlice(channel, 0L, channel.size()));
        }
    }

    private static Map<String, String> readFromRawFlatGraphFile(Path fbPath) throws IOException {
        try (FileChannel channel = FileChannel.open(fbPath, StandardOpenOption.READ)) {
            return parseFlatGraphMetadata(new ChannelSlice(channel, 0L, channel.size()));
        }
    }

    private static Map<String, String> readSdnbFromSlice(RandomSlice slice) throws IOException {
        if (slice.size() < SDNB_HEADER_SIZE) {
            return Collections.emptyMap();
        }
        byte[] header = slice.readBytes(0L, (int) SDNB_HEADER_SIZE);
        if (!isSdnbMagic(header)) {
            return Collections.emptyMap();
        }
        ByteBuffer hb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN);
        hb.position(4);
        int version = hb.getInt();
        long manifestOffset = hb.getLong();
        long manifestLength = hb.getLong();
        long metadataOffset = hb.getLong();
        if (version < 1 || metadataOffset < SDNB_HEADER_SIZE || metadataOffset >= slice.size()) {
            return Collections.emptyMap();
        }
        if (manifestLength < 0) {
            return Collections.emptyMap();
        }
        long fbEnd = (manifestOffset > metadataOffset && manifestOffset <= slice.size())
                ? manifestOffset
                : slice.size();
        long fbLen = fbEnd - metadataOffset;
        if (fbLen < 8L) {
            return Collections.emptyMap();
        }
        return parseFlatGraphMetadata(slice.subSlice(metadataOffset, fbLen));
    }

    /**
     * Parse {@code FlatGraph.metadataKeys} (vtable slot 22) and {@code FlatGraph.metadataValues}
     * (vtable slot 24) directly from a FlatBuffers slice.
     */
    static Map<String, String> parseFlatGraphMetadata(RandomSlice fb) throws IOException {
        long len = fb.size();
        if (len < 8L) return Collections.emptyMap();

        long rootTable = fb.readU32LE(0L);
        if (rootTable < 4L || rootTable + 4L > len) {
            return Collections.emptyMap();
        }
        int vtableRel = fb.readI32LE(rootTable);
        long vtablePos = rootTable - (long) vtableRel;
        if (vtablePos < 0L || vtablePos + 4L > len) {
            return Collections.emptyMap();
        }
        int vtableLen = fb.readU16LE(vtablePos);
        if (vtableLen < 4 || vtablePos + vtableLen > len) {
            return Collections.emptyMap();
        }

        long keysFieldPos = flatBufferFieldPos(fb, rootTable, vtablePos, vtableLen, VTABLE_METADATA_KEYS, len);
        long valsFieldPos = flatBufferFieldPos(fb, rootTable, vtablePos, vtableLen, VTABLE_METADATA_VALUES, len);
        if (keysFieldPos < 0L || valsFieldPos < 0L) {
            return Collections.emptyMap();
        }

        List<String> keys = readFlatBufferStringVector(fb, keysFieldPos, len);
        List<String> values = readFlatBufferStringVector(fb, valsFieldPos, len);
        int count = Math.min(keys.size(), values.size());
        if (count == 0) {
            return Collections.emptyMap();
        }
        Map<String, String> result = new LinkedHashMap<>(count);
        for (int i = 0; i < count; i++) {
            String key = keys.get(i);
            if (key != null && !key.isEmpty()) {
                result.put(key, values.get(i));
            }
        }
        return Collections.unmodifiableMap(result);
    }

    private static long flatBufferFieldPos(
            RandomSlice fb, long rootTable, long vtablePos, int vtableLen, int vtableSlot, long fbLen)
            throws IOException {
        if (vtableSlot + 2 > vtableLen) {
            return -1L;
        }
        int fieldOffset = fb.readU16LE(vtablePos + vtableSlot);
        if (fieldOffset == 0) {
            return -1L;
        }
        long fieldPos = rootTable + fieldOffset;
        if (fieldPos + 4L > fbLen) {
            return -1L;
        }
        return fieldPos;
    }

    private static List<String> readFlatBufferStringVector(RandomSlice fb, long fieldPos, long fbLen)
            throws IOException {
        long vecRel = fb.readU32LE(fieldPos);
        long vecHeader = fieldPos + vecRel;
        if (vecHeader < 0L || vecHeader + 4L > fbLen) {
            return Collections.emptyList();
        }
        int count = fb.readI32LE(vecHeader);
        if (count <= 0 || count > MAX_METADATA_ENTRIES) {
            return Collections.emptyList();
        }
        long elementsEnd = vecHeader + 4L + (long) count * 4L;
        if (elementsEnd > fbLen) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            long elemPos = vecHeader + 4L + (long) i * 4L;
            long strRel = fb.readU32LE(elemPos);
            long strPos = elemPos + strRel;
            if (strPos < 0L || strPos + 4L > fbLen) {
                return Collections.emptyList();
            }
            int strLen = fb.readI32LE(strPos);
            if (strLen < 0 || strLen > MAX_STRING_BYTES || strPos + 4L + strLen > fbLen) {
                return Collections.emptyList();
            }
            byte[] utf8 = strLen == 0 ? new byte[0] : fb.readBytes(strPos + 4L, strLen);
            out.add(new String(utf8, StandardCharsets.UTF_8));
        }
        return out;
    }

    private record EntryRange(long offset, long length) {
    }

    /**
     * Locate the exact raw data offset and uncompressed length of a {@link ZipEntry#STORED} entry
     * in a ZIP / ZIP64 file via its End of Central Directory and Central Directory records.
     */
    private static EntryRange findStoredZipEntryDataRange(FileChannel channel, String targetName)
            throws IOException {
        long fileSize = channel.size();
        if (fileSize < 22L) return null;

        int tailLen = (int) Math.min(fileSize, 65536L + 22L + 20L);
        long tailStart = fileSize - tailLen;
        byte[] tail = readChannelBytes(channel, tailStart, tailLen);
        ByteBuffer tb = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN);

        int eocdRel = -1;
        for (int i = tailLen - 22; i >= 0; i--) {
            if (tb.getInt(i) == ZIP_EOCD_SIG) {
                int commentLen = tb.getShort(i + 20) & 0xFFFF;
                if (i + 22 + commentLen == tailLen) {
                    eocdRel = i;
                    break;
                }
            }
        }
        if (eocdRel < 0) return null;

        long eocdFilePos = tailStart + eocdRel;
        long totalEntries = tb.getShort(eocdRel + 10) & 0xFFFFL;
        long cdSize = Integer.toUnsignedLong(tb.getInt(eocdRel + 12));
        long cdOffset = Integer.toUnsignedLong(tb.getInt(eocdRel + 16));

        // Resolve ZIP64 End of Central Directory when any classic EOCD field hits its sentinel.
        if (totalEntries == 0xFFFFL || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) {
            long locatorPos = eocdFilePos - 20L;
            if (locatorPos < 0L) return null;
            ByteBuffer loc = ByteBuffer.wrap(readChannelBytes(channel, locatorPos, 20))
                    .order(ByteOrder.LITTLE_ENDIAN);
            if (loc.getInt(0) != ZIP64_EOCD_LOCATOR_SIG) return null;
            long zip64EocdPos = loc.getLong(8);
            if (zip64EocdPos < 0L || zip64EocdPos + 56L > fileSize) return null;
            ByteBuffer z64 = ByteBuffer.wrap(readChannelBytes(channel, zip64EocdPos, 56))
                    .order(ByteOrder.LITTLE_ENDIAN);
            if (z64.getInt(0) != ZIP64_EOCD_SIG) return null;
            totalEntries = z64.getLong(32);
            cdSize = z64.getLong(40);
            cdOffset = z64.getLong(48);
        }

        if (cdOffset < 0L || cdSize < 0L || cdOffset + cdSize > fileSize) {
            return null;
        }

        long pos = cdOffset;
        long cdEnd = cdOffset + cdSize;
        for (long idx = 0; idx < totalEntries && pos + 46L <= cdEnd; idx++) {
            ByteBuffer hdr = ByteBuffer.wrap(readChannelBytes(channel, pos, 46))
                    .order(ByteOrder.LITTLE_ENDIAN);
            if (hdr.getInt(0) != ZIP_CENTRAL_DIR_HEADER_SIG) {
                return null;
            }
            int method = hdr.getShort(10) & 0xFFFF;
            long compSize = Integer.toUnsignedLong(hdr.getInt(20));
            long uncompSize = Integer.toUnsignedLong(hdr.getInt(24));
            int nameLen = hdr.getShort(28) & 0xFFFF;
            int extraLen = hdr.getShort(30) & 0xFFFF;
            int commentLen = hdr.getShort(32) & 0xFFFF;
            long localHeaderOffset = Integer.toUnsignedLong(hdr.getInt(42));

            long nextPos = pos + 46L + nameLen + extraLen + commentLen;
            if (nextPos > cdEnd) return null;

            String name = new String(readChannelBytes(channel, pos + 46L, nameLen), StandardCharsets.UTF_8);
            if (name.equals(targetName)) {
                if (method != ZipEntry.STORED) {
                    return null;
                }
                if (extraLen > 0
                        && (uncompSize == 0xFFFFFFFFL
                        || compSize == 0xFFFFFFFFL
                        || localHeaderOffset == 0xFFFFFFFFL)) {
                    byte[] extra = readChannelBytes(channel, pos + 46L + nameLen, extraLen);
                    long[] z64 = parseZip64Extra(extra, uncompSize, compSize, localHeaderOffset);
                    uncompSize = z64[0];
                    localHeaderOffset = z64[2];
                }
                if (localHeaderOffset < 0L || localHeaderOffset + 30L > fileSize) {
                    return null;
                }
                ByteBuffer lfh = ByteBuffer.wrap(readChannelBytes(channel, localHeaderOffset, 30))
                        .order(ByteOrder.LITTLE_ENDIAN);
                if (lfh.getInt(0) != ZIP_LOCAL_FILE_HEADER_SIG) {
                    return null;
                }
                int localNameLen = lfh.getShort(26) & 0xFFFF;
                int localExtraLen = lfh.getShort(28) & 0xFFFF;
                long dataOffset = localHeaderOffset + 30L + localNameLen + localExtraLen;
                if (dataOffset < 0L || uncompSize < 0L || dataOffset + uncompSize > fileSize) {
                    return null;
                }
                return new EntryRange(dataOffset, uncompSize);
            }
            pos = nextPos;
        }
        return null;
    }

    private static long[] parseZip64Extra(byte[] extra, long uncompSize, long compSize, long localHeaderOffset) {
        ByteBuffer eb = ByteBuffer.wrap(extra).order(ByteOrder.LITTLE_ENDIAN);
        int p = 0;
        while (p + 4 <= extra.length) {
            int headerId = eb.getShort(p) & 0xFFFF;
            int dataSize = eb.getShort(p + 2) & 0xFFFF;
            p += 4;
            if (p + dataSize > extra.length) break;
            if (headerId == ZIP64_EXTRA_HEADER_ID) {
                int q = p;
                int end = p + dataSize;
                if (uncompSize == 0xFFFFFFFFL && q + 8 <= end) {
                    uncompSize = eb.getLong(q);
                    q += 8;
                }
                if (compSize == 0xFFFFFFFFL && q + 8 <= end) {
                    compSize = eb.getLong(q);
                    q += 8;
                }
                if (localHeaderOffset == 0xFFFFFFFFL && q + 8 <= end) {
                    localHeaderOffset = eb.getLong(q);
                }
                break;
            }
            p += dataSize;
        }
        return new long[]{uncompSize, compSize, localHeaderOffset};
    }

    private static Optional<String> extractFirstString(Map<String, String> metadata, List<String> keys) {
        if (metadata == null || metadata.isEmpty()) return Optional.empty();
        for (String key : keys) {
            String value = metadata.get(key);
            if (value != null && !value.isBlank()) {
                return Optional.of(value.trim());
            }
        }
        return Optional.empty();
    }

    private static Optional<Integer> parsePositiveInt(String raw) {
        if (raw == null || raw.isBlank()) return Optional.empty();
        try {
            long parsed = Long.parseLong(raw.trim());
            if (parsed > 0 && parsed <= Integer.MAX_VALUE) {
                return Optional.of((int) parsed);
            }
        } catch (NumberFormatException ignored) {
            // Non-integer metadata value
        }
        return Optional.empty();
    }

    private static byte[] readPrefix(Path path, int count) throws IOException {
        try (InputStream in = Files.newInputStream(path)) {
            return in.readNBytes(count);
        }
    }

    private static boolean isSdnbMagic(byte[] bytes) {
        return bytes.length >= 4
                && bytes[0] == SDNB_MAGIC[0]
                && bytes[1] == SDNB_MAGIC[1]
                && bytes[2] == SDNB_MAGIC[2]
                && bytes[3] == SDNB_MAGIC[3];
    }

    private static boolean isZipMagic(byte[] bytes) {
        return bytes.length >= 4
                && bytes[0] == 'P'
                && bytes[1] == 'K'
                && bytes[2] == 0x03
                && bytes[3] == 0x04;
    }

    private static byte[] readChannelBytes(FileChannel channel, long offset, int length) throws IOException {
        byte[] out = new byte[length];
        ByteBuffer buf = ByteBuffer.wrap(out);
        long pos = offset;
        while (buf.hasRemaining()) {
            int n = channel.read(buf, pos);
            if (n < 0) {
                throw new IOException("Unexpected EOF at offset " + pos);
            }
            pos += n;
        }
        return out;
    }

    interface RandomSlice {
        long size();

        byte[] readBytes(long offset, int length) throws IOException;

        RandomSlice subSlice(long offset, long length);

        default int readU16LE(long offset) throws IOException {
            byte[] b = readBytes(offset, 2);
            return (b[0] & 0xFF) | ((b[1] & 0xFF) << 8);
        }

        default int readI32LE(long offset) throws IOException {
            byte[] b = readBytes(offset, 4);
            return (b[0] & 0xFF)
                    | ((b[1] & 0xFF) << 8)
                    | ((b[2] & 0xFF) << 16)
                    | ((b[3] & 0xFF) << 24);
        }

        default long readU32LE(long offset) throws IOException {
            return Integer.toUnsignedLong(readI32LE(offset));
        }
    }

    private record ChannelSlice(FileChannel channel, long baseOffset, long size) implements RandomSlice {
        @Override
        public byte[] readBytes(long offset, int length) throws IOException {
            if (offset < 0L || length < 0 || offset + length > size) {
                throw new IOException("Slice read out of bounds: offset=" + offset + ", len=" + length + ", size=" + size);
            }
            return readChannelBytes(channel, baseOffset + offset, length);
        }

        @Override
        public RandomSlice subSlice(long offset, long length) {
            return new ChannelSlice(channel, baseOffset + offset, length);
        }
    }

    private record ArraySlice(byte[] data, int baseOffset, int sizeInt) implements RandomSlice {
        @Override
        public long size() {
            return sizeInt;
        }

        @Override
        public byte[] readBytes(long offset, int length) throws IOException {
            if (offset < 0L || length < 0 || offset + length > sizeInt) {
                throw new IOException("Array slice read out of bounds");
            }
            byte[] out = new byte[length];
            System.arraycopy(data, baseOffset + (int) offset, out, 0, length);
            return out;
        }

        @Override
        public RandomSlice subSlice(long offset, long length) {
            return new ArraySlice(data, baseOffset + (int) offset, (int) length);
        }
    }
}
