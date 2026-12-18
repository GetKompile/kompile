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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Lightweight WordPiece tokenizer for BERT/MiniLM/BGE SameDiff models.
 * Supports single-sequence encoding (embeddings) and pair encoding
 * ({@code [CLS] textA [SEP] textB [SEP]}) for cross-encoder NLI models.
 */
public final class WordPieceTokenizer {

    public record Encoding(int[] inputIds, int[] attentionMask, int[] tokenTypeIds) {
    }

    private final Map<String, Integer> vocab;
    private final int clsId;
    private final int sepId;
    private final int unkId;
    private final int padId;
    private final boolean doLowerCase;
    private final int maxSeqLength;

    public WordPieceTokenizer(Path vocabFile, boolean doLowerCase, int maxSeqLength) throws IOException {
        this(loadVocab(vocabFile), doLowerCase, maxSeqLength);
    }

    public WordPieceTokenizer(Map<String, Integer> vocab, boolean doLowerCase, int maxSeqLength) {
        this.vocab = Map.copyOf(vocab);
        this.doLowerCase = doLowerCase;
        this.maxSeqLength = Math.max(8, maxSeqLength);
        this.clsId = this.vocab.getOrDefault("[CLS]", this.vocab.getOrDefault("<s>", 101));
        this.sepId = this.vocab.getOrDefault("[SEP]", this.vocab.getOrDefault("</s>", 102));
        this.unkId = this.vocab.getOrDefault("[UNK]", this.vocab.getOrDefault("<unk>", 100));
        this.padId = this.vocab.getOrDefault("[PAD]", this.vocab.getOrDefault("<pad>", 0));
    }

    public static Map<String, Integer> loadVocab(Path vocabFile) throws IOException {
        List<String> lines = Files.readAllLines(vocabFile, StandardCharsets.UTF_8);
        Map<String, Integer> map = new HashMap<>(lines.size() * 2);
        for (int i = 0; i < lines.size(); i++) {
            String token = lines.get(i).trim();
            if (!token.isEmpty()) {
                map.putIfAbsent(token, i);
            }
        }
        return map;
    }

    public Encoding encodeSingle(String text) {
        List<Integer> tokens = tokenize(text);
        int maxTokens = maxSeqLength - 2;
        if (tokens.size() > maxTokens) {
            tokens = tokens.subList(0, maxTokens);
        }
        int len = tokens.size() + 2;
        int[] ids = new int[len];
        int[] mask = new int[len];
        int[] types = new int[len];
        ids[0] = clsId;
        mask[0] = 1;
        for (int i = 0; i < tokens.size(); i++) {
            ids[i + 1] = tokens.get(i);
            mask[i + 1] = 1;
        }
        ids[len - 1] = sepId;
        mask[len - 1] = 1;
        return new Encoding(ids, mask, types);
    }

    public Encoding encodePair(String textA, String textB) {
        List<Integer> a = new ArrayList<>(tokenize(textA));
        List<Integer> b = new ArrayList<>(tokenize(textB));
        int budget = maxSeqLength - 3;
        while (a.size() + b.size() > budget) {
            if (a.size() >= b.size() && !a.isEmpty()) {
                a.remove(a.size() - 1);
            } else if (!b.isEmpty()) {
                b.remove(b.size() - 1);
            } else {
                break;
            }
        }
        int len = a.size() + b.size() + 3;
        int[] ids = new int[len];
        int[] mask = new int[len];
        int[] types = new int[len];
        int pos = 0;
        ids[pos] = clsId;
        mask[pos] = 1;
        types[pos++] = 0;
        for (int id : a) {
            ids[pos] = id;
            mask[pos] = 1;
            types[pos++] = 0;
        }
        ids[pos] = sepId;
        mask[pos] = 1;
        types[pos++] = 0;
        for (int id : b) {
            ids[pos] = id;
            mask[pos] = 1;
            types[pos++] = 1;
        }
        ids[pos] = sepId;
        mask[pos] = 1;
        types[pos] = 1;
        return new Encoding(ids, mask, types);
    }

    public int padId() {
        return padId;
    }

    List<Integer> tokenize(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String normalized = doLowerCase ? text.toLowerCase(Locale.ROOT) : text;
        List<String> basic = basicTokenize(normalized);
        List<Integer> out = new ArrayList<>(basic.size());
        for (String word : basic) {
            if (word.length() > 100) {
                out.add(unkId);
                continue;
            }
            int start = 0;
            boolean bad = false;
            List<Integer> subIds = new ArrayList<>();
            while (start < word.length()) {
                int end = word.length();
                Integer matched = null;
                while (start < end) {
                    String piece = word.substring(start, end);
                    if (start > 0) {
                        piece = "##" + piece;
                    }
                    Integer id = vocab.get(piece);
                    if (id != null) {
                        matched = id;
                        break;
                    }
                    end--;
                }
                if (matched == null) {
                    bad = true;
                    break;
                }
                subIds.add(matched);
                start = end;
            }
            if (bad) {
                out.add(unkId);
            } else {
                out.addAll(subIds);
            }
        }
        return out;
    }

    private static List<String> basicTokenize(String text) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                if (!current.isEmpty()) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
            } else if (isPunctuation(c)) {
                if (!current.isEmpty()) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
                tokens.add(String.valueOf(c));
            } else {
                current.append(c);
            }
        }
        if (!current.isEmpty()) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    private static boolean isPunctuation(char c) {
        int type = Character.getType(c);
        return type == Character.CONNECTOR_PUNCTUATION
                || type == Character.DASH_PUNCTUATION
                || type == Character.START_PUNCTUATION
                || type == Character.END_PUNCTUATION
                || type == Character.OTHER_PUNCTUATION
                || type == Character.MATH_SYMBOL
                || type == Character.CURRENCY_SYMBOL;
    }
}
