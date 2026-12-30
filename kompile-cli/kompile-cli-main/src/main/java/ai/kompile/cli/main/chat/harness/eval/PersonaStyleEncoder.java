/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.harness.eval;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java contrastive speaker-style encoder inspired by <b>PersonaCLR</b>
 * ({@code 1never/PersonaCLR}).
 *
 * <p>Builds L2-normalized linguistic style representations from character n-grams,
 * IDF-weighted word unigrams/bigrams, syntactic cadence cues (sentence length, dashes,
 * semicolons, contractions, exclamations), and persona signature lexicon cues. Because
 * prototypes are derived dynamically from each persona's {@code anchorUtterances} and
 * {@code signatureLexicon}, the encoder generalizes directly to unseen custom personas
 * supplied via {@code --personas} without retraining.</p>
 */
public final class PersonaStyleEncoder {

    private static final Pattern WORD_PATTERN = Pattern.compile("[a-z0-9']+");
    private static final Pattern SENTENCE_SPLIT = Pattern.compile("[.!?]+");
    private static final Set<String> STOP_WORDS = Set.of(
            "the", "a", "an", "and", "or", "but", "to", "of", "in", "on", "at", "for",
            "with", "is", "are", "was", "were", "be", "been", "being", "it", "this",
            "that", "these", "those", "i", "you", "he", "she", "we", "they", "my",
            "your", "our", "their", "as", "by", "from", "into", "about", "not", "no"
    );

    public record PersonaAnchor(
            String id,
            List<String> anchorUtterances,
            List<String> signatureLexicon
    ) {}

    public record StyleScore(
            double styleIntensity,
            double targetSimilarity,
            double maxDistractorSimilarity,
            double contrastiveMargin,
            double lexiconHitRate,
            String nearestPersonaId,
            boolean nearestMatchesTarget
    ) {}

    private final Map<String, Map<String, Double>> centroids;
    private final Map<String, Double> idfWeights;
    private final Map<String, List<String>> lexicons;

    private PersonaStyleEncoder(
            Map<String, Map<String, Double>> centroids,
            Map<String, Double> idfWeights,
            Map<String, List<String>> lexicons) {
        this.centroids = centroids;
        this.idfWeights = idfWeights;
        this.lexicons = lexicons;
    }

    /**
     * Fits IDF weights and persona style prototypes across all registered personas
     * (including any unseen custom personas loaded at runtime).
     */
    public static PersonaStyleEncoder fit(Collection<PersonaAnchor> personas) {
        Map<String, Integer> docFreq = new HashMap<>();
        int totalDocs = 0;

        Map<String, List<Map<String, Double>>> rawByPersona = new LinkedHashMap<>();
        Map<String, List<String>> lexicons = new LinkedHashMap<>();

        for (PersonaAnchor p : personas) {
            if (p == null || p.id() == null || p.id().isBlank()) {
                continue;
            }
            List<String> lex = p.signatureLexicon() == null ? List.of()
                    : p.signatureLexicon().stream()
                    .filter(s -> s != null && !s.isBlank())
                    .map(s -> s.toLowerCase(Locale.ROOT).trim())
                    .toList();
            lexicons.put(p.id(), lex);

            List<Map<String, Double>> docs = new ArrayList<>();
            List<String> anchors = p.anchorUtterances() == null ? List.of() : p.anchorUtterances();
            for (String utt : anchors) {
                if (utt == null || utt.isBlank()) {
                    continue;
                }
                Map<String, Double> tf = extractRawFeatures(utt);
                docs.add(tf);
                totalDocs++;
                for (String feat : tf.keySet()) {
                    docFreq.merge(feat, 1, Integer::sum);
                }
            }
            if (!lex.isEmpty()) {
                Map<String, Double> lexDoc = extractRawFeatures(String.join(" ", lex));
                docs.add(lexDoc);
                totalDocs++;
                for (String feat : lexDoc.keySet()) {
                    docFreq.merge(feat, 1, Integer::sum);
                }
            }
            rawByPersona.put(p.id(), docs);
        }

        int nDocs = Math.max(1, totalDocs);
        Map<String, Double> idf = new HashMap<>();
        for (var e : docFreq.entrySet()) {
            double weight = Math.log((1.0 + nDocs) / (1.0 + e.getValue())) + 1.0;
            idf.put(e.getKey(), weight);
        }

        Map<String, Map<String, Double>> centroids = new LinkedHashMap<>();
        for (var e : rawByPersona.entrySet()) {
            Map<String, Double> sum = new HashMap<>();
            List<Map<String, Double>> docs = e.getValue();
            for (Map<String, Double> tf : docs) {
                Map<String, Double> vec = applyIdfAndNormalize(tf, idf);
                for (var fv : vec.entrySet()) {
                    sum.merge(fv.getKey(), fv.getValue(), Double::sum);
                }
            }
            centroids.put(e.getKey(), l2Normalize(sum));
        }

        return new PersonaStyleEncoder(centroids, idf, lexicons);
    }

    /**
     * Scores how strongly {@code utterance} expresses {@code targetPersonaId}'s linguistic
     * style relative to all distractor personas in the pool.
     */
    public StyleScore score(String utterance, String targetPersonaId) {
        if (utterance == null || utterance.isBlank() || targetPersonaId == null || !centroids.containsKey(targetPersonaId)) {
            return new StyleScore(0.0, 0.0, 0.0, 0.0, 0.0, "", false);
        }
        Map<String, Double> vec = applyIdfAndNormalize(extractRawFeatures(utterance), idfWeights);
        if (vec.isEmpty()) {
            return new StyleScore(0.0, 0.0, 0.0, 0.0, 0.0, "", false);
        }

        double targetSim = cosine(vec, centroids.get(targetPersonaId));
        double maxDistractor = 0.0;
        String bestId = targetPersonaId;
        double bestSim = targetSim;

        for (var e : centroids.entrySet()) {
            if (e.getKey().equals(targetPersonaId)) {
                continue;
            }
            double sim = cosine(vec, e.getValue());
            if (sim > maxDistractor) {
                maxDistractor = sim;
            }
            if (sim > bestSim) {
                bestSim = sim;
                bestId = e.getKey();
            }
        }

        double margin = targetSim - maxDistractor;
        double lexHitRate = computeLexiconHitRate(utterance, lexicons.getOrDefault(targetPersonaId, List.of()));

        // Contrastive logistic score: positive margin separates target persona from distractors;
        // blended with absolute target similarity & signature lexicon presence so flat generic
        // text cannot score artificially high merely from low distractor overlap.
        double marginSigmoid = 1.0 / (1.0 + Math.exp(-12.0 * margin));
        double targetSignal = Math.min(1.0, targetSim * 3.0);
        double lexSignal = Math.min(1.0, lexHitRate * 2.5);
        double intensity = clamp01(0.45 * marginSigmoid + 0.30 * targetSignal + 0.25 * lexSignal);

        // If utterance has zero target similarity and zero signature lexicon hits, cap low.
        if (targetSim < 0.02 && lexHitRate == 0.0) {
            intensity = Math.min(intensity, 0.20);
        }

        return new StyleScore(
                intensity,
                targetSim,
                maxDistractor,
                margin,
                lexHitRate,
                bestId,
                bestId.equals(targetPersonaId) && targetSim > maxDistractor
        );
    }

    private static double computeLexiconHitRate(String utterance, List<String> lexicon) {
        if (lexicon == null || lexicon.isEmpty() || utterance == null || utterance.isBlank()) {
            return 0.0;
        }
        String lower = utterance.toLowerCase(Locale.ROOT);
        int hits = 0;
        for (String term : lexicon) {
            if (term != null && !term.isBlank() && lower.contains(term)) {
                hits++;
            }
        }
        // Normalize against a target of 3 distinct signature markers per turn so rich
        // persona utterances saturate cleanly without requiring every word in the dictionary.
        double denom = Math.min(4.0, Math.max(1.0, lexicon.size() * 0.4));
        return Math.min(1.0, hits / denom);
    }

    static Map<String, Double> extractRawFeatures(String text) {
        Map<String, Double> tf = new HashMap<>();
        if (text == null || text.isBlank()) {
            return tf;
        }
        String lower = text.toLowerCase(Locale.ROOT).trim();

        // 1. Word unigrams and bigrams
        List<String> words = new ArrayList<>();
        Matcher m = WORD_PATTERN.matcher(lower);
        while (m.find()) {
            words.add(m.group());
        }
        for (int i = 0; i < words.size(); i++) {
            String w = words.get(i);
            if (w.length() >= 3 && !STOP_WORDS.contains(w)) {
                tf.merge("w:" + w, 2.0, Double::sum);
            }
            if (i + 1 < words.size()) {
                String w2 = words.get(i + 1);
                if (!STOP_WORDS.contains(w) || !STOP_WORDS.contains(w2)) {
                    tf.merge("b:" + w + "_" + w2, 1.5, Double::sum);
                }
            }
        }

        // 2. Character 3-grams and 4-grams over content words (captures archaic/slang/poetic morphology)
        Set<String> seenChar = new HashSet<>();
        for (String w : words) {
            if (w.length() < 4 || STOP_WORDS.contains(w)) {
                continue;
            }
            String padded = "^" + w + "$";
            for (int n = 3; n <= 4; n++) {
                for (int i = 0; i + n <= padded.length(); i++) {
                    String ng = "c" + n + ":" + padded.substring(i, i + n);
                    if (seenChar.add(ng)) {
                        tf.merge(ng, 0.45, Double::sum);
                    }
                }
            }
        }

        // 3. Cadence & punctuation markers
        String[] sentences = SENTENCE_SPLIT.split(lower);
        int sentCount = 0;
        for (String s : sentences) {
            if (!s.isBlank()) {
                sentCount++;
            }
        }
        double avgWordsPerSent = sentCount > 0 ? (double) words.size() / sentCount : words.size();
        if (avgWordsPerSent <= 10.0) {
            tf.merge("cad:clipped", 0.6, Double::sum);
        } else if (avgWordsPerSent >= 18.0) {
            tf.merge("cad:flowing", 0.6, Double::sum);
        }
        if (text.contains("—") || text.contains("--")) {
            tf.merge("cad:emdash", 0.7, Double::sum);
        }
        if (text.contains(";")) {
            tf.merge("cad:semicolon", 0.8, Double::sum);
        }
        if (text.contains("!")) {
            tf.merge("cad:exclaim", 0.5, Double::sum);
        }
        if (text.contains("?")) {
            tf.merge("cad:question", 0.4, Double::sum);
        }
        long contractions = words.stream().filter(w -> w.contains("'")).count();
        if (contractions > 0) {
            tf.merge("cad:contraction", 0.4, Double::sum);
        } else if (words.size() >= 12) {
            tf.merge("cad:formal_no_contraction", 0.5, Double::sum);
        }

        return tf;
    }

    private static Map<String, Double> applyIdfAndNormalize(Map<String, Double> tf, Map<String, Double> idf) {
        Map<String, Double> weighted = new HashMap<>(tf.size());
        for (var e : tf.entrySet()) {
            double idfW = idf.getOrDefault(e.getKey(), 1.2);
            double val = (1.0 + Math.log(Math.max(1.0, e.getValue()))) * idfW;
            weighted.put(e.getKey(), val);
        }
        return l2Normalize(weighted);
    }

    private static Map<String, Double> l2Normalize(Map<String, Double> vec) {
        double normSq = 0.0;
        for (double v : vec.values()) {
            normSq += v * v;
        }
        if (normSq <= 1e-12) {
            return Map.of();
        }
        double inv = 1.0 / Math.sqrt(normSq);
        Map<String, Double> out = new HashMap<>(vec.size());
        for (var e : vec.entrySet()) {
            out.put(e.getKey(), e.getValue() * inv);
        }
        return out;
    }

    private static double cosine(Map<String, Double> a, Map<String, Double> b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) {
            return 0.0;
        }
        Map<String, Double> small = a.size() <= b.size() ? a : b;
        Map<String, Double> large = small == a ? b : a;
        double dot = 0.0;
        for (var e : small.entrySet()) {
            Double other = large.get(e.getKey());
            if (other != null) {
                dot += e.getValue() * other;
            }
        }
        return dot;
    }

    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }
}
