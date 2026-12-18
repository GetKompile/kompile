/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.evaluation.benchmark;

import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.autodiff.samediff.serde.SDZSerializer;
import org.nd4j.linalg.api.ndarray.INDArray;
import org.nd4j.linalg.factory.Nd4j;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Local SameDiff bi-encoder embedding scorer (e.g., BGE-base / MiniLM) for
 * semantic answer relevancy and reference similarity with zero Python dependencies.
 * Bulk-reads embeddings via {@code data().asFloat()}.
 */
public final class SameDiffEmbeddingScorer implements EmbeddingScorer {

    public enum Pooling {
        CLS,
        MEAN
    }

    private final SameDiff model;
    private final WordPieceTokenizer tokenizer;
    private final Pooling pooling;
    private final String inputIdsName;
    private final String attentionMaskName;
    private final String tokenTypeIdsName;
    private final String outputName;
    private final ReentrantLock lock = new ReentrantLock();

    private SameDiffEmbeddingScorer(SameDiff model, WordPieceTokenizer tokenizer, Pooling pooling) {
        this.model = model;
        this.tokenizer = tokenizer;
        this.pooling = pooling;
        List<String> inputs = model.inputs();
        this.inputIdsName = findInput(inputs, "input_ids", 0);
        this.attentionMaskName = findInput(inputs, "attention_mask", 1);
        this.tokenTypeIdsName = findOptionalInput(inputs, "token_type_ids");
        List<String> outputs = model.outputs();
        if (outputs == null || outputs.isEmpty()) {
            throw new IllegalArgumentException("SameDiff embedding model exposes no outputs");
        }
        this.outputName = outputs.get(0);
    }

    public static SameDiffEmbeddingScorer load(Path modelPath, Path vocabPath, Pooling pooling) throws IOException {
        return load(modelPath, vocabPath, pooling, true, 512);
    }

    public static SameDiffEmbeddingScorer load(
            Path modelPath,
            Path vocabPath,
            Pooling pooling,
            boolean doLowerCase,
            int maxSeqLength) throws IOException {
        File file = modelPath.toFile();
        SameDiff sd = file.getName().endsWith(".fb")
                ? SameDiff.load(file, false)
                : SDZSerializer.load(file, true);
        if (sd == null) {
            throw new IOException("Failed to load SameDiff embedding model from " + modelPath);
        }
        return new SameDiffEmbeddingScorer(sd, new WordPieceTokenizer(vocabPath, doLowerCase, maxSeqLength), pooling);
    }

    public float[] embed(String text) {
        lock.lock();
        try {
            WordPieceTokenizer.Encoding enc = tokenizer.encodeSingle(text);
            int seqLen = enc.inputIds().length;
            int[][] ids = new int[][]{enc.inputIds()};
            int[][] mask = new int[][]{enc.attentionMask()};
            int[][] types = new int[][]{enc.tokenTypeIds()};

            INDArray idsArr = Nd4j.createFromArray(ids);
            INDArray maskArr = Nd4j.createFromArray(mask);
            INDArray typesArr = tokenTypeIdsName != null ? Nd4j.createFromArray(types) : null;
            try {
                Map<String, INDArray> ph = new LinkedHashMap<>();
                ph.put(inputIdsName, idsArr);
                if (attentionMaskName != null) {
                    ph.put(attentionMaskName, maskArr);
                }
                if (tokenTypeIdsName != null && typesArr != null) {
                    ph.put(tokenTypeIdsName, typesArr);
                }
                Map<String, INDArray> outMap = model.output(ph, outputName);
                INDArray out = outMap.get(outputName);
                if (out == null) {
                    throw new IllegalStateException("SameDiff embedding model returned null output for " + outputName);
                }
                try {
                    long[] shape = out.shape();
                    float[] raw = out.data().asFloat();
                    return poolAndNormalize(raw, shape, enc.attentionMask(), pooling);
                } finally {
                    for (INDArray arr : outMap.values()) {
                        if (arr != null) {
                            arr.close();
                        }
                    }
                }
            } finally {
                idsArr.close();
                maskArr.close();
                if (typesArr != null) {
                    typesArr.close();
                }
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public double similarity(String textA, String textB) {
        if (textA == null || textA.isBlank() || textB == null || textB.isBlank()) {
            return 0.0;
        }
        return cosineSimilarity(embed(textA), embed(textB));
    }

    public static float[] poolAndNormalize(float[] raw, long[] shape, int[] mask, Pooling pooling) {
        if (shape.length == 2) {
            int hidden = (int) shape[1];
            float[] vec = new float[hidden];
            System.arraycopy(raw, 0, vec, 0, Math.min(hidden, raw.length));
            return l2Normalize(vec);
        }
        // Rank-3: [1, seqLen, hidden]
        int seqLen = (int) shape[1];
        int hidden = (int) shape[2];
        float[] vec = new float[hidden];
        if (pooling == Pooling.CLS) {
            System.arraycopy(raw, 0, vec, 0, Math.min(hidden, raw.length));
            return l2Normalize(vec);
        }
        int valid = 0;
        for (int t = 0; t < seqLen; t++) {
            if (mask != null && t < mask.length && mask[t] == 0) {
                continue;
            }
            int base = t * hidden;
            for (int d = 0; d < hidden; d++) {
                vec[d] += raw[base + d];
            }
            valid++;
        }
        if (valid > 0) {
            for (int d = 0; d < hidden; d++) {
                vec[d] /= valid;
            }
        }
        return l2Normalize(vec);
    }

    public static float[] l2Normalize(float[] vec) {
        double normSq = 0.0;
        for (float v : vec) {
            normSq += (double) v * v;
        }
        double norm = Math.sqrt(normSq);
        if (norm > 1e-12) {
            for (int i = 0; i < vec.length; i++) {
                vec[i] = (float) (vec[i] / norm);
            }
        }
        return vec;
    }

    public static double cosineSimilarity(float[] a, float[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) {
            return 0.0;
        }
        double dot = 0.0;
        double na = 0.0;
        double nb = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            na += (double) a[i] * a[i];
            nb += (double) b[i] * b[i];
        }
        double denom = Math.sqrt(na) * Math.sqrt(nb);
        return denom <= 1e-12 ? 0.0 : dot / denom;
    }

    private static String findInput(List<String> inputs, String preferred, int fallbackIndex) {
        for (String name : inputs) {
            if (name.equalsIgnoreCase(preferred) || name.toLowerCase().contains(preferred)) {
                return name;
            }
        }
        return fallbackIndex < inputs.size() ? inputs.get(fallbackIndex) : null;
    }

    private static String findOptionalInput(List<String> inputs, String preferred) {
        for (String name : inputs) {
            if (name.equalsIgnoreCase(preferred) || name.toLowerCase().contains(preferred)) {
                return name;
            }
        }
        return null;
    }
}
