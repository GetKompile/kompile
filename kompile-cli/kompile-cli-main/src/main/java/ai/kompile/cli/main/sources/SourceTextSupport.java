/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.sources;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/** Shared line-paging, text-matching, and hashing helpers for {@link HarnessSource} implementations. */
final class SourceTextSupport {

    static final int DEFAULT_READ_LIMIT = 200;
    static final int MAX_READ_LIMIT = 2000;
    static final int MAX_SNIPPET_CHARS = 320;

    private SourceTextSupport() { }

    static HarnessSource.SourceContent pageText(String sourceId,
                                                String sourceType,
                                                HarnessComponent component,
                                                String path,
                                                String text,
                                                int offset,
                                                int limit) {
        String safe = text == null ? "" : text;
        String[] lines = safe.isEmpty() ? new String[0] : safe.split("\r?\n", -1);
        int start = Math.max(1, offset);
        int cap = limit <= 0 ? DEFAULT_READ_LIMIT : Math.min(limit, MAX_READ_LIMIT);
        int fromIdx = Math.min(start - 1, lines.length);
        int toIdx = Math.min(fromIdx + cap, lines.length);

        StringBuilder out = new StringBuilder();
        for (int i = fromIdx; i < toIdx; i++) {
            if (i > fromIdx) {
                out.append('\n');
            }
            out.append(lines[i]);
        }
        int returned = toIdx - fromIdx;
        boolean truncated = toIdx < lines.length;
        return new HarnessSource.SourceContent(
                sourceId, sourceType, component, path,
                out.toString(), start, returned, lines.length, truncated);
    }

    static List<String> tokenizeQuery(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String tok : query.trim().toLowerCase(Locale.ROOT).split("\\s+")) {
            if (!tok.isBlank()) {
                out.add(tok);
            }
        }
        return out;
    }

    /** Scores and extracts the best matching line snippet from text for a tokenized query, or null if no match. */
    static Match matchText(String path, String text, String rawQuery, List<String> tokens) {
        if (text == null || tokens.isEmpty()) {
            return null;
        }
        String lowerFull = text.toLowerCase(Locale.ROOT);
        String lowerPath = path == null ? "" : path.toLowerCase(Locale.ROOT);
        int matchedTokens = 0;
        for (String tok : tokens) {
            if (lowerFull.contains(tok) || lowerPath.contains(tok)) {
                matchedTokens++;
            }
        }
        if (matchedTokens == 0) {
            return null;
        }
        String exactPhrase = rawQuery.trim().toLowerCase(Locale.ROOT);
        boolean phraseHit = !exactPhrase.isEmpty() && lowerFull.contains(exactPhrase);
        double score = (double) matchedTokens / tokens.size() + (phraseHit ? 0.5 : 0.0);
        if (lowerPath.contains(exactPhrase)) {
            score += 0.3;
        }

        String[] lines = text.split("\r?\n", -1);
        int bestLine = 1;
        String bestSnippet = "";
        int bestLineHits = -1;
        for (int i = 0; i < lines.length; i++) {
            String low = lines[i].toLowerCase(Locale.ROOT);
            int hits = 0;
            for (String tok : tokens) {
                if (low.contains(tok)) {
                    hits++;
                }
            }
            if (hits > bestLineHits) {
                bestLineHits = hits;
                bestLine = i + 1;
                bestSnippet = lines[i].trim();
                if (hits == tokens.size() && (!phraseHit || low.contains(exactPhrase))) {
                    break;
                }
            }
        }
        if (bestSnippet.isEmpty() && lines.length > 0) {
            bestSnippet = lines[0].trim();
        }
        if (bestSnippet.length() > MAX_SNIPPET_CHARS) {
            bestSnippet = bestSnippet.substring(0, MAX_SNIPPET_CHARS - 1) + "…";
        }
        String title = extractTitle(path, lines);
        return new Match(title, bestSnippet, bestLine, score);
    }

    static String extractTitle(String path, String[] lines) {
        if (lines != null) {
            for (int i = 0; i < Math.min(lines.length, 12); i++) {
                String line = lines[i].trim();
                if (line.startsWith("# ")) {
                    return line.substring(2).trim();
                }
                if (line.startsWith("name:")) {
                    String val = line.substring(5).trim();
                    if (!val.isEmpty()) return val;
                }
            }
        }
        return path;
    }

    static String sha256(String content) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest((content == null ? "" : content).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    record Match(String title, String snippet, int line, double score) { }
}
