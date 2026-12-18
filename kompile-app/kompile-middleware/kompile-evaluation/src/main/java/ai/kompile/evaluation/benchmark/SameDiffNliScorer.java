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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Local SameDiff cross-encoder NLI / hallucination scorer.
 *
 * <p>Runs any SameDiff {@code .sdz} or {@code .fb} sequence-classification model
 * (e.g. {@code nli-MiniLM2-L6-H768}, {@code roberta-base-nli}, {@code qnli-distilroberta-base})
 * directly on ND4J/SameDiff with zero Python or PyTorch dependencies. Bulk-reads output
 * logits via {@code data().asFloat()} to avoid per-element CUDA syncs.</p>
 */
public final class SameDiffNliScorer implements NliScorer {

    /** Label ordering of the cross-encoder's 3-class output head (or single-logit sigmoid). */
    public enum LabelLayout {
        /** Standard cross-encoder/nli-MiniLM2 & DeBERTa-v3 NLI: [contradiction, entailment, neutral]. */
        CONTRADICTION_ENTAILMENT_NEUTRAL,
        /** HuggingFace MNLI / RoBERTa NLI: [contradiction, neutral, entailment]. */
        CONTRADICTION_NEUTRAL_ENTAILMENT,
        /** Binary 1-logit or 2-logit entailment head (e.g. QNLI / HHEM binary). */
        BINARY_ENTAILMENT
    }

    private final SameDiff model;
    private final WordPieceTokenizer tokenizer;
    private final LabelLayout layout;
    private final String inputIdsName;
    private final String attentionMaskName;
    private final String tokenTypeIdsName;
    private final String outputName;
    private final ReentrantLock lock = new ReentrantLock();

    private SameDiffNliScorer(SameDiff model, WordPieceTokenizer tokenizer, LabelLayout layout) {
        this.model = model;
        this.tokenizer = tokenizer;
        this.layout = layout;
        List<String> inputs = model.inputs();
        this.inputIdsName = findInput(inputs, "input_ids", 0);
        this.attentionMaskName = findInput(inputs, "attention_mask", 1);
        this.tokenTypeIdsName = findOptionalInput(inputs, "token_type_ids");
        List<String> outputs = model.outputs();
        if (outputs == null || outputs.isEmpty()) {
            throw new IllegalArgumentException("SameDiff NLI model exposes no outputs");
        }
        this.outputName = outputs.get(0);
    }

    public static SameDiffNliScorer load(Path modelPath, Path vocabPath, LabelLayout layout) throws IOException {
        return load(modelPath, vocabPath, layout, true, 512);
    }

    public static SameDiffNliScorer load(
            Path modelPath,
            Path vocabPath,
            LabelLayout layout,
            boolean doLowerCase,
            int maxSeqLength) throws IOException {
        File file = modelPath.toFile();
        SameDiff sd = file.getName().endsWith(".fb")
                ? SameDiff.load(file, false)
                : SDZSerializer.load(file, true);
        if (sd == null) {
            throw new IOException("Failed to load SameDiff NLI model from " + modelPath);
        }
        WordPieceTokenizer tok = new WordPieceTokenizer(vocabPath, doLowerCase, maxSeqLength);
        return new SameDiffNliScorer(sd, tok, layout);
    }

    @Override
    public NliVerdict score(String premise, String hypothesis) {
        return scoreBatch(premise, List.of(hypothesis)).get(0);
    }

    @Override
    public List<NliVerdict> scoreBatch(String premise, List<String> hypotheses) {
        if (hypotheses == null || hypotheses.isEmpty()) {
            return List.of();
        }
        lock.lock();
        try {
            int batch = hypotheses.size();
            List<WordPieceTokenizer.Encoding> encodings = new ArrayList<>(batch);
            int maxLen = 1;
            for (String h : hypotheses) {
                WordPieceTokenizer.Encoding enc = tokenizer.encodePair(premise, h);
                encodings.add(enc);
                maxLen = Math.max(maxLen, enc.inputIds().length);
            }

            int[][] ids = new int[batch][maxLen];
            int[][] mask = new int[batch][maxLen];
            int[][] types = new int[batch][maxLen];
            int pad = tokenizer.padId();
            for (int i = 0; i < batch; i++) {
                WordPieceTokenizer.Encoding enc = encodings.get(i);
                int len = enc.inputIds().length;
                System.arraycopy(enc.inputIds(), 0, ids[i], 0, len);
                System.arraycopy(enc.attentionMask(), 0, mask[i], 0, len);
                System.arraycopy(enc.tokenTypeIds(), 0, types[i], 0, len);
                if (pad != 0) {
                    for (int j = len; j < maxLen; j++) {
                        ids[i][j] = pad;
                    }
                }
            }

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
                INDArray logits = outMap.get(outputName);
                if (logits == null) {
                    throw new IllegalStateException("SameDiff NLI model returned null output for " + outputName);
                }
                try {
                    return decodeLogits(logits.data().asFloat(), batch, layout);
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

    /** Pure decoding helper (also unit-tested directly without native weights). */
    public static List<NliVerdict> decodeLogits(float[] raw, int batchSize, LabelLayout layout) {
        if (batchSize <= 0) {
            return List.of();
        }
        int cols = raw.length / batchSize;
        List<NliVerdict> verdicts = new ArrayList<>(batchSize);
        for (int i = 0; i < batchSize; i++) {
            int off = i * cols;
            if (cols == 1) {
                double p = sigmoid(raw[off]);
                verdicts.add(new NliVerdict(p, 0.0, 1.0 - p));
            } else if (cols == 2 || layout == LabelLayout.BINARY_ENTAILMENT) {
                double[] probs = softmax(raw, off, Math.min(cols, 2));
                double ent = cols >= 2 ? probs[1] : probs[0];
                double contra = 1.0 - ent;
                verdicts.add(new NliVerdict(ent, 0.0, contra));
            } else {
                double[] probs = softmax(raw, off, 3);
                if (layout == LabelLayout.CONTRADICTION_NEUTRAL_ENTAILMENT) {
                    verdicts.add(new NliVerdict(probs[2], probs[1], probs[0]));
                } else {
                    // CONTRADICTION_ENTAILMENT_NEUTRAL
                    verdicts.add(new NliVerdict(probs[1], probs[2], probs[0]));
                }
            }
        }
        return verdicts;
    }

    /**
     * Faithfulness of an answer against context using atomic sentence decomposition
     * and NLI entailment scoring (HHEM / RAGAS-style, zero LLM API calls).
     */
    public static double faithfulnessScore(NliScorer scorer, String context, String answer) {
        List<String> claims = splitAtomicClaims(answer);
        if (claims.isEmpty() || context == null || context.isBlank()) {
            return 0.0;
        }
        List<NliVerdict> verdicts = scorer.scoreBatch(context, claims);
        double sum = 0.0;
        for (NliVerdict v : verdicts) {
            sum += v.entailment();
        }
        return sum / verdicts.size();
    }

    /**
     * FActScore-style lightweight rule-based claim splitter (splits sentences and
     * compound clauses without requiring an LLM call).
     */
    public static List<String> splitAtomicClaims(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String[] sentences = text.split("(?<=[.!?])\\s+|\\r?\\n+");
        List<String> claims = new ArrayList<>();
        for (String s : sentences) {
            String trimmed = s.replaceFirst("^[-*•\\d.)\\s]+", "").trim();
            if (trimmed.length() >= 8) {
                claims.add(trimmed);
            }
        }
        return claims;
    }

    private static double sigmoid(double x) {
        return 1.0 / (1.0 + Math.exp(-x));
    }

    private static double[] softmax(float[] raw, int offset, int count) {
        double max = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < count; i++) {
            max = Math.max(max, raw[offset + i]);
        }
        double[] exps = new double[count];
        double sum = 0.0;
        for (int i = 0; i < count; i++) {
            exps[i] = Math.exp(raw[offset + i] - max);
            sum += exps[i];
        }
        for (int i = 0; i < count; i++) {
            exps[i] = sum == 0.0 ? 1.0 / count : exps[i] / sum;
        }
        return exps;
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
