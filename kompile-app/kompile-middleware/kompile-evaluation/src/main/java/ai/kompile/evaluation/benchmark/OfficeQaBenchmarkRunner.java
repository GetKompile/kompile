/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.evaluation.benchmark;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * Pure-Java Databricks OfficeQA Grounded Reasoning benchmark runner (zero Python, zero Docker).
 *
 * <p>Reads official OfficeQA CSV schemas ({@code officeqa_pro.csv}, {@code officeqa_full.csv},
 * {@code officeqa_pro_v2.csv}, or local Treasury-style subsets), evaluates configurable arms
 * ({@code no-kb}, {@code rag}, {@code oracle-docs}) against a corpus directory or embedded
 * {@link KompileLocalMcpClient}, and scores every answer using the exact pure-Java port of
 * {@code reward.py} ({@link OfficeQaScorer}) across 0%, 1%, and 5% tolerances.</p>
 */
public final class OfficeQaBenchmarkRunner {

    public record OfficeQaItem(
            String uid,
            String question,
            String answer,
            String sourceDocs,
            List<String> sourceFiles,
            String difficulty) {
    }

    @FunctionalInterface
    public interface OfficeQaArm {
        ArmResponse answer(OfficeQaItem item);
    }

    public record ArmResponse(String response, double latencyMs, String error) {
    }

    public static final String TATQA_DEV_URL =
            "https://raw.githubusercontent.com/NExTplusplus/TAT-QA/master/dataset_raw/tatqa_dataset_dev.json";
    public static final String FINQA_DEV_URL =
            "https://raw.githubusercontent.com/czyssrs/FinQA/main/dataset/dev.json";
    public static final String CONVFINQA_ZIP_URL =
            "https://raw.githubusercontent.com/czyssrs/ConvFinQA/main/data.zip";
    public static final String FINANCEBENCH_URL =
            "https://datasets-server.huggingface.co/rows?dataset=PatronusAI/financebench&config=default&split=train&offset=0&length=100";
    public static final String WTQ_TEST_URL =
            "https://raw.githubusercontent.com/ppasupat/WikiTableQuestions/master/data/pristine-unseen-tables.tsv";
    public static final String WTQ_RAW_BASE =
            "https://raw.githubusercontent.com/ppasupat/WikiTableQuestions/master/";
    public static final String MULTIHIERTT_VAL_URL =
            "https://datasets-server.huggingface.co/rows?dataset=yilunzhao/MultiHiertt&config=default&split=validation&offset=0&length=40";
    public static final String TABLEBENCH_URL =
            "https://huggingface.co/datasets/Multilingual-Multimodal-NLP/TableBench/resolve/main/TableBench.jsonl";
    public static final String DOCFINQA_DEV_URL =
            "https://huggingface.co/datasets/kensho/DocFinQA/resolve/main/dev.json";
    public static final String DOCMATH_TEST_URL =
            "https://huggingface.co/datasets/Tongyi-Zhiwen/docmath/resolve/main/docmath_all_test_200.jsonl";
    public static final String HITAB_TEST_URL =
            "https://raw.githubusercontent.com/microsoft/HiTab/main/data/test_samples_qualitycheck.jsonl";
    public static final String HITAB_TABLES_ZIP_URL =
            "https://raw.githubusercontent.com/microsoft/HiTab/main/data/tables.zip";
    public static final String TABMWP_TEST1K_URL =
            "https://raw.githubusercontent.com/lupantech/PromptPG/main/data/tabmwp/problems_test1k.json";
    public static final String BIZBENCH_SEC_NUM_URL =
            "https://datasets-server.huggingface.co/filter?dataset=kensho/bizbench&config=default&split=test&where=%22task%22%3D%27SEC-NUM%27&offset=0&length=60";
    public static final String OFFICEQA_HF_BASE =
            "https://huggingface.co/datasets/databricks/officeqa/resolve/main/";
    public static final String OFFICEQA_PRO_V2_HF_BASE =
            "https://huggingface.co/datasets/databricks/officeqa-pro-v2/resolve/main/";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private OfficeQaBenchmarkRunner() { }

    /**
     * Stream the first {@code maxRows} SEC 10-K records from Kensho DocFinQA {@code dev.json}
     * (Reddy et al., ACL 2024, MIT) without downloading the full 496 MB JSON array, and cache the
     * bounded slice locally.
     */
    public static void ensureDocFinQaDownloaded(Path destPath, int maxRows) throws IOException {
        if (Files.isRegularFile(destPath) && Files.size(destPath) > 0) {
            return;
        }
        if (destPath.getParent() != null) {
            Files.createDirectories(destPath.getParent());
        }
        int cap = Math.max(16, maxRows);
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(DOCFINQA_DEV_URL))
                .header("User-Agent", "KompileEval/1.0 (https://github.com/GetKompile/kompile)")
                .timeout(Duration.ofSeconds(120))
                .GET()
                .build();
        try {
            HttpResponse<InputStream> resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("HTTP " + resp.statusCode() + " streaming DocFinQA: " + DOCFINQA_DEV_URL);
            }
            ArrayNode slice = MAPPER.createArrayNode();
            try (InputStream in = resp.body();
                 JsonParser parser = MAPPER.getFactory().createParser(in)) {
                if (parser.nextToken() != JsonToken.START_ARRAY) {
                    throw new IOException("Expected JSON array in DocFinQA dev.json");
                }
                while (slice.size() < cap && parser.nextToken() == JsonToken.START_OBJECT) {
                    JsonNode obj = MAPPER.readTree(parser);
                    if (obj != null && obj.isObject()) {
                        slice.add(obj);
                    }
                }
            }
            if (slice.isEmpty()) {
                throw new IOException("No records read from DocFinQA stream");
            }
            Files.writeString(destPath, MAPPER.writeValueAsString(slice), StandardCharsets.UTF_8);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted streaming DocFinQA", e);
        }
    }

    /** Auto-download ungated MultiHiertt validation slice (ACL 2022 multi-hierarchical financial tables + text). */
    public static void ensureMultiHierttDownloaded(Path destPath) throws IOException {
        downloadIfMissing(MULTIHIERTT_VAL_URL, destPath);
    }

    /** Auto-download ungated TableBench.jsonl (AAAI 2025 complex numerical/aggregation table reasoning). */
    public static void ensureTableBenchDownloaded(Path destPath) throws IOException {
        downloadIfMissing(TABLEBENCH_URL, destPath);
    }

    /** Auto-download ungated Yale DocMath-Eval test set (200 multi-table financial & technical long-doc numerical QA items). */
    public static void ensureDocMathDownloaded(Path destPath) throws IOException {
        downloadIfMissing(DOCMATH_TEST_URL, destPath);
    }

    /**
     * Download an official gated Databricks OfficeQA CSV ({@code pro}, {@code full}, or {@code pro-v2})
     * and its referenced corpus files using {@code HF_TOKEN} (or {@code ~/.cache/huggingface/token}).
     * If {@code destCsv} already exists locally, only missing referenced corpus files are materialized.
     */
    public static void ensureOfficeQaHfDownloaded(
            String variant, Path destCsv, Path corpusDir, int limit) throws IOException {
        String norm = variant == null ? "pro" : variant.trim().toLowerCase(Locale.ROOT);
        boolean isV2 = norm.equals("pro-v2") || norm.equals("officeqa-pro-v2") || norm.equals("v2");
        String base = isV2 ? OFFICEQA_PRO_V2_HF_BASE : OFFICEQA_HF_BASE;
        String csvName = isV2 ? "officeqa_pro_v2.csv"
                : (norm.equals("full") || norm.equals("officeqa-full") ? "officeqa_full.csv" : "officeqa_pro.csv");
        String hfToken = resolveHfToken();
        if (!Files.isRegularFile(destCsv) || Files.size(destCsv) == 0) {
            if (hfToken.isEmpty()) {
                throw new IOException("Databricks " + csvName + " is gated on HuggingFace ("
                        + (isV2 ? "databricks/officeqa-pro-v2" : "databricks/officeqa")
                        + "). Request access on HuggingFace and set HF_TOKEN (or ~/.cache/huggingface/token), "
                        + "or pass --dataset <local-csv> --corpus-dir <local-corpus>.");
            }
            downloadIfMissingWithAuth(base + csvName, destCsv, hfToken);
        }
        Files.createDirectories(corpusDir);
        List<OfficeQaItem> items = loadCsv(destCsv);
        if (limit > 0 && limit < items.size()) {
            items = items.subList(0, limit);
        }
        Set<String> needed = new LinkedHashSet<>();
        for (OfficeQaItem item : items) {
            needed.addAll(item.sourceFiles());
        }
        if (isV2) {
            Path jsonDir = corpusDir.resolveSibling(corpusDir.getFileName() + "-jsons");
            Files.createDirectories(jsonDir);
            for (String srcFile : needed) {
                Path outTxt = corpusDir.resolve(srcFile);
                if (Files.isRegularFile(outTxt) && Files.size(outTxt) > 0) continue;
                String stem = srcFile.endsWith(".txt") ? srcFile.substring(0, srcFile.length() - 4) : srcFile;
                Path jsonPath = jsonDir.resolve(stem + ".json");
                if (!Files.isRegularFile(jsonPath) && !hfToken.isEmpty()) {
                    downloadIfMissingWithAuth(base + "parsed_corpus/jsons/" + stem + ".json", jsonPath, hfToken);
                }
                if (Files.isRegularFile(jsonPath)) {
                    Files.writeString(outTxt, renderOfficeQaParsedJson(jsonPath), StandardCharsets.UTF_8);
                }
            }
        } else {
            for (String srcFile : needed) {
                Path outTxt = corpusDir.resolve(srcFile);
                if (Files.isRegularFile(outTxt) && Files.size(outTxt) > 0) continue;
                if (!hfToken.isEmpty()) {
                    downloadIfMissingWithAuth(
                            base + "treasury_bulletins_parsed/transformed/" + srcFile, outTxt, hfToken);
                }
            }
        }
    }

    /**
     * Pure-Java port of Databricks OfficeQA Pro V2 {@code render_officeqa_json_simple.py}:
     * renders parsed JSON elements ({@code title}, {@code section_header}, {@code table}, {@code text},
     * {@code footnote}) into clean Markdown with pipe tables for BM25 and {@code LocalTableGraphExtractor}.
     */
    public static String renderOfficeQaParsedJson(Path jsonFile) throws IOException {
        JsonNode root = MAPPER.readTree(Files.readString(jsonFile, StandardCharsets.UTF_8));
        StringBuilder out = new StringBuilder();
        String docName = jsonFile.getFileName().toString().replaceFirst("\\.json$", "");
        out.append("# ").append(docName).append("\n\n");

        JsonNode elements = root.path("document").path("elements");
        if (!elements.isArray()) {
            elements = root.path("elements");
        }
        if (elements.isArray()) {
            for (JsonNode el : elements) {
                String type = el.path("type").asText("").trim().toLowerCase(Locale.ROOT);
                String content = firstTextField(el, "content", "text", "html", "markdown");
                if (content.isEmpty()) continue;
                if (type.contains("table") || content.toLowerCase(Locale.ROOT).contains("<table")) {
                    String md = htmlTableToMarkdown(content);
                    out.append(md.isEmpty() ? content : md).append("\n\n");
                } else if (type.equals("title") || type.equals("section_header") || type.equals("heading")) {
                    out.append("## ").append(content.replaceAll("\\s+", " ").trim()).append("\n\n");
                } else {
                    out.append(content.trim()).append("\n\n");
                }
            }
        } else {
            JsonNode pages = root.path("pages");
            if (pages.isArray()) {
                int pageNum = 0;
                for (JsonNode page : pages) {
                    pageNum++;
                    String text = firstTextField(page, "text", "content", "markdown");
                    if (!text.isEmpty()) {
                        out.append("## Page ").append(pageNum).append("\n\n").append(text.trim()).append("\n\n");
                    }
                }
            } else {
                String fallback = firstTextField(root, "text", "content", "markdown");
                if (!fallback.isEmpty()) {
                    out.append(fallback.trim()).append("\n");
                }
            }
        }
        return out.toString();
    }

    /** Materialize any missing {@code .txt} corpus documents from a local OfficeQA Pro V2 parsed JSON directory. */
    public static int materializeOfficeQaJsonCorpus(
            Path jsonDir, Path outTxtDir, List<OfficeQaItem> items) throws IOException {
        if (jsonDir == null || !Files.isDirectory(jsonDir)) {
            return 0;
        }
        Files.createDirectories(outTxtDir);
        Set<String> needed = new LinkedHashSet<>();
        for (OfficeQaItem item : items) {
            needed.addAll(item.sourceFiles());
        }
        int rendered = 0;
        for (String srcFile : needed) {
            Path target = outTxtDir.resolve(srcFile);
            if (Files.isRegularFile(target) && Files.size(target) > 0) continue;
            String stem = srcFile.endsWith(".txt") ? srcFile.substring(0, srcFile.length() - 4) : srcFile;
            Path jsonFile = jsonDir.resolve(stem + ".json");
            if (Files.isRegularFile(jsonFile)) {
                Files.writeString(target, renderOfficeQaParsedJson(jsonFile), StandardCharsets.UTF_8);
                rendered++;
            }
        }
        return rendered;
    }

    private static String resolveHfToken() {
        String env = System.getenv("HF_TOKEN");
        if (env != null && !env.isBlank()) return env.trim();
        Path tokenFile = Path.of(System.getProperty("user.home"), ".cache", "huggingface", "token");
        if (Files.isRegularFile(tokenFile)) {
            try {
                String t = Files.readString(tokenFile, StandardCharsets.UTF_8).trim();
                if (!t.isEmpty()) return t;
            } catch (IOException ignored) {
                // Fall through to empty token
            }
        }
        return "";
    }

    private static void downloadIfMissingWithAuth(String url, Path destPath, String bearerToken) throws IOException {
        if (Files.isRegularFile(destPath) && Files.size(destPath) > 0) {
            return;
        }
        if (destPath.toAbsolutePath().getParent() != null) {
            Files.createDirectories(destPath.toAbsolutePath().getParent());
        }
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build();
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("User-Agent", "KompileEval/1.0 (https://github.com/GetKompile/kompile)")
                .timeout(Duration.ofSeconds(120))
                .GET();
        if (bearerToken != null && !bearerToken.isBlank()) {
            reqBuilder.header("Authorization", "Bearer " + bearerToken.trim());
        }
        try {
            HttpResponse<InputStream> resp = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("Failed to download " + url + ": HTTP " + resp.statusCode());
            }
            Path tmp = destPath.resolveSibling(destPath.getFileName() + ".part");
            try (InputStream in = resp.body()) {
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(tmp, destPath, StandardCopyOption.REPLACE_EXISTING);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted downloading " + url, e);
        }
    }

    /** Auto-download ungated WikiTableQuestions pristine-unseen-tables.tsv (ACL 2015, CC-BY-SA-4.0). */
    public static void ensureWikiTableQaDownloaded(Path destPath) throws IOException {
        downloadIfMissing(WTQ_TEST_URL, destPath);
    }

    /** Auto-download ungated PatronusAI/financebench (100 SEC 10-K/10-Q/8-K filings) if not cached locally. */
    public static void ensureFinanceBenchDownloaded(Path destPath) throws IOException {
        downloadIfMissing(FINANCEBENCH_URL, destPath);
    }

    /** Auto-download ungated TAT-QA dev split (~1.6 MB, CC-BY-4.0) if not cached locally. */
    public static void ensureTatQaDownloaded(Path destPath) throws IOException {
        downloadIfMissing(TATQA_DEV_URL, destPath);
    }

    /** Auto-download ungated FinQA dev split (~10.9 MB, MIT) if not cached locally. */
    public static void ensureFinQaDownloaded(Path destPath) throws IOException {
        downloadIfMissing(FINQA_DEV_URL, destPath);
    }

    /**
     * Auto-download ungated ConvFinQA {@code data.zip} (EMNLP 2022, MIT) and extract
     * {@code dev_turn.json} in pure Java if not already cached locally.
     */
    public static void ensureConvFinQaDownloaded(Path destJsonPath) throws IOException {
        if (Files.isRegularFile(destJsonPath) && Files.size(destJsonPath) > 1024) {
            return;
        }
        Path zipPath = destJsonPath.resolveSibling("convfinqa-data.zip");
        downloadIfMissing(CONVFINQA_ZIP_URL, zipPath);
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(zipPath))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                if (!entry.isDirectory() && (name.equals("dev_turn.json") || name.endsWith("/dev_turn.json"))) {
                    Path tmp = destJsonPath.resolveSibling(destJsonPath.getFileName() + ".part");
                    Files.copy(zis, tmp, StandardCopyOption.REPLACE_EXISTING);
                    Files.move(tmp, destJsonPath, StandardCopyOption.REPLACE_EXISTING);
                    return;
                }
            }
        }
        throw new IOException("dev_turn.json not found inside " + zipPath);
    }

    private static void downloadIfMissing(String url, Path destPath) throws IOException {
        if (Files.isRegularFile(destPath) && Files.size(destPath) > 1024) {
            return;
        }
        Files.createDirectories(destPath.toAbsolutePath().getParent());
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(120))
                .GET()
                .build();
        try {
            HttpResponse<InputStream> resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("Failed to download " + url + ": HTTP " + resp.statusCode());
            }
            Path tmp = destPath.resolveSibling(destPath.getFileName() + ".part");
            try (InputStream in = resp.body()) {
                Files.copy(in, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(tmp, destPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted downloading " + url, e);
        }
    }

    /**
     * Load TAT-QA hybrid tabular+textual financial report questions and materialize each unique
     * report into {@code corpusDir} as a markdown-table + narrative {@code .txt} document.
     */
    public static List<OfficeQaItem> loadTatQa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        if (!root.isArray()) {
            return List.of();
        }
        if (corpusDir != null) {
            Files.createDirectories(corpusDir);
        }
        List<OfficeQaItem> items = new ArrayList<>();
        int docIndex = 0;
        for (JsonNode entry : root) {
            if (limit > 0 && items.size() >= limit) break;
            docIndex++;
            String tableUid = entry.path("table").path("uid").asText("tatqa-doc-" + docIndex);
            String fileName = "tatqa_" + sanitizeFileStem(tableUid) + ".txt";
            String docText = renderTatQaDocument(entry);
            boolean wroteDoc = false;

            for (JsonNode q : entry.path("questions")) {
                if (limit > 0 && items.size() >= limit) break;
                String answerType = q.path("answer_type").asText("");
                // Focus on arithmetic + single-span + count questions compatible with direct OfficeQA scoring
                if ("multi-span".equalsIgnoreCase(answerType)) continue;
                String question = q.path("question").asText("").trim();
                String formattedAnswer = formatTatQaAnswer(q.get("answer"), q.path("scale").asText(""));
                if (question.isEmpty() || formattedAnswer.isEmpty()) continue;

                if (!wroteDoc && corpusDir != null) {
                    Files.writeString(corpusDir.resolve(fileName), docText, StandardCharsets.UTF_8);
                    wroteDoc = true;
                }
                String uid = q.path("uid").asText("tatqa-" + items.size());
                String diff = "arithmetic".equalsIgnoreCase(answerType) ? "hard" : "easy";
                items.add(new OfficeQaItem(uid, question, formattedAnswer, tableUid, List.of(fileName), diff));
            }
        }
        return items;
    }

    /**
     * Load FinQA S&amp;P 500 numerical reasoning questions and materialize each unique report into
     * {@code corpusDir} as a markdown-table + pre/post narrative {@code .txt} document.
     */
    public static List<OfficeQaItem> loadFinQa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        if (!root.isArray()) {
            return List.of();
        }
        if (corpusDir != null) {
            Files.createDirectories(corpusDir);
        }
        List<OfficeQaItem> items = new ArrayList<>();
        int idx = 0;
        for (JsonNode entry : root) {
            if (limit > 0 && items.size() >= limit) break;
            idx++;
            JsonNode qa = entry.path("qa");
            String question = qa.path("question").asText("").trim();
            String answer = formatFinQaAnswer(qa.get("answer"), qa.get("exe_ans"));
            if (question.isEmpty() || answer.isEmpty()) continue;

            String id = entry.path("id").asText("finqa-" + idx);
            String fileName = "finqa_" + sanitizeFileStem(id) + ".txt";
            if (corpusDir != null) {
                Files.writeString(corpusDir.resolve(fileName), renderFinQaDocument(entry), StandardCharsets.UTF_8);
            }
            String program = qa.path("program").asText("");
            String diff = program.contains("),") ? "hard" : "easy";
            items.add(new OfficeQaItem(id, question, answer, id, List.of(fileName), diff));
        }
        return items;
    }

    /**
     * Load ConvFinQA ({@code dev_turn.json}) conversational multi-turn numerical financial QA items
     * and materialize each referenced S&amp;P 500 report into {@code corpusDir}. Prior turns from
     * {@code cur_dial} are formatted as conversation context before the target turn question.
     */
    public static List<OfficeQaItem> loadConvFinQa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        if (!root.isArray()) {
            return List.of();
        }
        if (corpusDir != null) {
            Files.createDirectories(corpusDir);
        }
        List<OfficeQaItem> items = new ArrayList<>();
        Map<String, Integer> turnsPerDoc = new LinkedHashMap<>();
        int idx = 0;
        for (JsonNode entry : root) {
            if (limit > 0 && items.size() >= limit) break;
            idx++;
            JsonNode ann = entry.path("annotation");
            JsonNode src = ann.isObject() && ann.has("cur_dial") ? ann : entry;
            JsonNode dialNode = src.path("cur_dial");
            if (!dialNode.isArray() || dialNode.isEmpty()) continue;
            List<String> turns = new ArrayList<>();
            for (JsonNode t : dialNode) {
                String txt = t.asText("").trim();
                if (!txt.isEmpty()) turns.add(txt);
            }
            if (turns.isEmpty()) continue;

            // Prefer multi-turn follow-up questions (turn_ind >= 1) and cap to 2 turns per document
            // when sampling a subset so retrieval spans diverse S&P 500 reports.
            int turnInd = src.path("turn_ind").asInt(turns.size() - 1);
            if (limit > 0 && turnInd == 0 && (idx % 4 != 0)) {
                continue;
            }
            String rawId = entry.path("id").asText("convfinqa-" + idx);
            String baseDocId = entry.path("filename").asText(rawId.replaceFirst("_\\d+$", ""));
            if (limit > 0 && turnsPerDoc.getOrDefault(baseDocId, 0) >= 2) {
                continue;
            }

            JsonNode qaNode = entry.path("qa");
            String answer = formatFinQaAnswer(src.get("cur_ans"), src.get("exe_ans"));
            if (answer.isEmpty() && qaNode.isObject()) {
                answer = formatFinQaAnswer(qaNode.get("answer"), qaNode.get("exe_ans"));
            }
            if (answer.isEmpty()) continue;

            StringBuilder question = new StringBuilder();
            if (turns.size() > 1) {
                question.append("Conversation context (earlier turns on the same financial report):\n");
                for (int i = 0; i < turns.size() - 1; i++) {
                    question.append("Turn ").append(i + 1).append(": ").append(turns.get(i)).append('\n');
                }
                question.append("Current question (Turn ").append(turns.size()).append("): ")
                        .append(turns.get(turns.size() - 1));
            } else {
                question.append(turns.get(0));
            }

            String fileName = "convfinqa_" + sanitizeFileStem(baseDocId) + ".txt";
            if (corpusDir != null) {
                Path target = corpusDir.resolve(fileName);
                if (!Files.exists(target)) {
                    Files.writeString(target, renderFinQaDocument(entry), StandardCharsets.UTF_8);
                }
            }
            turnsPerDoc.merge(baseDocId, 1, Integer::sum);
            String curType = src.path("cur_type").asText("");
            String diff = ("number selection".equalsIgnoreCase(curType) || "number_turn".equalsIgnoreCase(curType))
                    ? "easy" : "hard";
            items.add(new OfficeQaItem(rawId + "#t" + turnInd, question.toString(), answer,
                    baseDocId, List.of(fileName), diff));
        }
        return items;
    }

    private static String renderTatQaDocument(JsonNode entry) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== Financial Report Table ===\n");
        renderTable(sb, entry.path("table").path("table"));
        sb.append("\n=== Report Narrative ===\n");
        for (JsonNode p : entry.path("paragraphs")) {
            String txt = p.path("text").asText("").trim();
            if (!txt.isEmpty()) {
                sb.append(txt).append("\n\n");
            }
        }
        return sb.toString();
    }

    private static String renderFinQaDocument(JsonNode entry) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== Context Before Table ===\n");
        for (JsonNode line : entry.path("pre_text")) {
            String t = line.asText("").trim();
            if (!t.isEmpty()) sb.append(t).append("\n");
        }
        sb.append("\n=== Financial Table ===\n");
        renderTable(sb, entry.path("table"));
        sb.append("\n=== Context After Table ===\n");
        for (JsonNode line : entry.path("post_text")) {
            String t = line.asText("").trim();
            if (!t.isEmpty()) sb.append(t).append("\n");
        }
        return sb.toString();
    }

    private static void renderTable(StringBuilder sb, JsonNode rows) {
        if (rows == null || !rows.isArray()) return;
        for (int r = 0; r < rows.size(); r++) {
            JsonNode row = rows.get(r);
            if (!row.isArray()) continue;
            sb.append("| ");
            for (int c = 0; c < row.size(); c++) {
                sb.append(row.get(c).asText("").replace("\n", " ").trim()).append(" | ");
            }
            sb.append("\n");
            if (r == 0) {
                sb.append("|");
                for (int c = 0; c < row.size(); c++) sb.append("---|");
                sb.append("\n");
            }
        }
    }

    private static String formatTatQaAnswer(JsonNode ansNode, String scale) {
        if (ansNode == null || ansNode.isNull()) return "";
        String base;
        if (ansNode.isArray()) {
            if (ansNode.size() == 1) {
                base = ansNode.get(0).asText("").trim();
            } else {
                List<String> parts = new ArrayList<>();
                for (JsonNode n : ansNode) parts.add(n.asText("").trim());
                base = "[" + String.join(", ", parts) + "]";
            }
        } else {
            base = ansNode.asText("").trim();
        }
        if (base.isEmpty()) return "";
        String sc = scale == null ? "" : scale.trim().toLowerCase(Locale.ROOT);
        if (sc.isEmpty()) return base;
        if ("percent".equals(sc)) return base.endsWith("%") ? base : base + "%";
        return base + " " + sc;
    }

    private static String formatFinQaAnswer(JsonNode answerNode, JsonNode exeAnsNode) {
        String raw = answerNode != null && !answerNode.isNull() ? answerNode.asText("").trim() : "";
        if (!raw.isEmpty()) {
            return raw;
        }
        if (exeAnsNode != null && exeAnsNode.isNumber()) {
            return String.format(Locale.ROOT, "%.4f", exeAnsNode.asDouble());
        }
        return exeAnsNode == null ? "" : exeAnsNode.asText("").trim();
    }

    /**
     * Load PatronusAI FinanceBench (real SEC 10-K/10-Q/8-K financial QA) from Hugging Face
     * {@code datasets-server} {@code rows} JSON (or raw JSON array) and materialize the SEC evidence
     * pages into {@code corpusDir}.
     *
     * <p>Selects quantitative questions ({@code metrics-generated} or numeric answers) with diverse
     * company/filing coverage (one per company first, then additional filings) so retrieval must
     * discriminate across real corporate SEC filings.</p>
     */
    public static List<OfficeQaItem> loadFinanceBench(
            Path jsonPath, Path corpusDir, int limit) throws IOException {
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = new ArrayList<>();
        if (root.isArray()) {
            for (JsonNode n : root) records.add(n);
        } else if (root.isObject() && root.path("rows").isArray()) {
            for (JsonNode wrapper : root.path("rows")) {
                JsonNode row = wrapper.path("row");
                if (row.isObject()) records.add(row);
            }
        } else {
            throw new IOException("Expected JSON array or Hugging Face rows object: " + jsonPath);
        }

        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 16;

        // Prefer quantitative FinanceBench rows (metrics-generated / numeric answers) so OfficeQaScorer
        // scores exact numeric/unit/percent tolerance, diversified across unique companies first.
        List<JsonNode> quantitative = new ArrayList<>();
        for (JsonNode row : records) {
            String q = row.path("question").asText("").trim();
            String a = row.path("answer").asText("").trim();
            JsonNode ev = row.path("evidence");
            if (q.isEmpty() || a.isEmpty() || !ev.isArray() || ev.isEmpty()) continue;
            String qType = row.path("question_type").asText("").trim().toLowerCase(Locale.ROOT);
            boolean numericLike = qType.contains("metrics") || a.matches(".*\\d.*");
            if (numericLike && a.length() <= 64) {
                quantitative.add(row);
            }
        }

        List<JsonNode> selected = new ArrayList<>();
        LinkedHashSet<String> seenCompanies = new LinkedHashSet<>();
        LinkedHashSet<String> seenIds = new LinkedHashSet<>();
        for (JsonNode row : quantitative) {
            if (selected.size() >= maxItems) break;
            String company = row.path("company").asText("").trim();
            String id = row.path("financebench_id").asText("");
            if (!company.isEmpty() && seenCompanies.add(company) && seenIds.add(id)) {
                selected.add(row);
            }
        }
        for (JsonNode row : quantitative) {
            if (selected.size() >= maxItems) break;
            String id = row.path("financebench_id").asText("");
            if (seenIds.add(id)) {
                selected.add(row);
            }
        }

        List<OfficeQaItem> items = new ArrayList<>();
        for (JsonNode row : selected) {
            String id = row.path("financebench_id").asText("fb-" + (items.size() + 1));
            String company = row.path("company").asText("").trim();
            String docName = row.path("doc_name").asText(id).trim();
            String docType = row.path("doc_type").asText("").trim();
            String period = row.path("doc_period").asText("").trim();
            String sector = row.path("gics_sector").asText("").trim();
            String reasoning = row.path("question_reasoning").asText("").trim().toLowerCase(Locale.ROOT);
            String question = row.path("question").asText("").trim();
            String answer = row.path("answer").asText("").trim();

            List<String> files = new ArrayList<>();
            int pageIdx = 0;
            for (JsonNode ev : row.path("evidence")) {
                pageIdx++;
                String evDoc = ev.path("doc_name").asText(docName).trim();
                String pageNum = ev.has("evidence_page_num") && !ev.path("evidence_page_num").isNull()
                        ? ev.path("evidence_page_num").asText(String.valueOf(pageIdx))
                        : String.valueOf(pageIdx);
                String text = ev.path("evidence_text_full_page").asText("").trim();
                if (text.isEmpty()) {
                    text = ev.path("evidence_text").asText("").trim();
                }
                if (text.isEmpty()) continue;

                String fname = "fb_" + sanitizeFileStem(evDoc) + "_p" + sanitizeFileStem(pageNum) + ".txt";
                Path outFile = corpusDir.resolve(fname);
                if (!Files.isRegularFile(outFile)) {
                    StringBuilder doc = new StringBuilder();
                    doc.append("# ").append(company).append(" — ").append(evDoc)
                            .append(" (Page ").append(pageNum).append(")\n");
                    doc.append("Company: ").append(company)
                            .append(" | Filing: ").append(evDoc)
                            .append(" | Type: ").append(docType)
                            .append(" | Period: ").append(period)
                            .append(" | Sector: ").append(sector).append("\n\n");
                    doc.append(text).append("\n");
                    Files.writeString(outFile, doc.toString(), StandardCharsets.UTF_8);
                }
                if (!files.contains(fname)) {
                    files.add(fname);
                }
            }
            if (files.isEmpty()) continue;
            String difficulty = reasoning.contains("extraction") && !reasoning.contains("numerical")
                    ? "easy" : "hard";
            items.add(new OfficeQaItem(id, question, answer, docName, List.copyOf(files), difficulty));
        }

        return items;
    }

    /**
     * Load WikiTableQuestions (ACL 2015 — complex tabular aggregation, counting, comparison, and
     * date-delta QA over unseen Wikipedia tables) from {@code pristine-unseen-tables.tsv}, download
     * only the needed CSV tables into {@code tableCacheDir} (if not already cached), and materialize
     * each table as a Markdown document in {@code corpusDir}.
     */
    public static List<OfficeQaItem> loadWikiTableQa(
            Path tsvPath, Path tableCacheDir, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(tableCacheDir);
        Files.createDirectories(corpusDir);
        List<String> lines = Files.readAllLines(tsvPath, StandardCharsets.UTF_8);
        int maxItems = limit > 0 ? limit : 12;

        List<String[]> numericRows = new ArrayList<>();
        List<String[]> textRows = new ArrayList<>();
        LinkedHashSet<String> seenContexts = new LinkedHashSet<>();

        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) continue;
            String[] cols = line.split("\t", -1);
            if (cols.length < 4) continue;
            String uid = cols[0].trim();
            String utterance = cols[1].trim();
            String context = cols[2].trim();
            String target = cols[3].trim();
            if (uid.isEmpty() || utterance.isEmpty() || context.isEmpty() || target.isEmpty()) continue;
            if (!seenContexts.add(context)) continue;
            boolean isNumeric = target.matches(".*\\d.*");
            if (isNumeric) numericRows.add(cols);
            else textRows.add(cols);
        }

        List<String[]> selected = new ArrayList<>();
        int ni = 0, ti = 0;
        while (selected.size() < maxItems && (ni < numericRows.size() || ti < textRows.size())) {
            if (ni < numericRows.size() && selected.size() < maxItems) selected.add(numericRows.get(ni++));
            if (ti < textRows.size() && selected.size() < maxItems) selected.add(textRows.get(ti++));
        }

        List<OfficeQaItem> items = new ArrayList<>();
        for (String[] cols : selected) {
            String uid = cols[0].trim();
            String utterance = cols[1].trim();
            String context = cols[2].trim();
            String target = cols[3].trim();
            if (target.contains("|")) {
                target = "[" + String.join(", ", target.split("\\|")) + "]";
            }

            String safeTable = sanitizeFileStem(context.replace('/', '_'));
            Path cachedCsv = tableCacheDir.resolve(safeTable);
            if (!Files.isRegularFile(cachedCsv) || Files.size(cachedCsv) == 0) {
                downloadIfMissing(WTQ_RAW_BASE + context, cachedCsv);
            }
            List<List<String>> rows = parseWtqCsv(Files.readString(cachedCsv, StandardCharsets.UTF_8));
            if (rows.isEmpty()) continue;

            String pageTitle = resolveWtqPageTitle(context, tableCacheDir);
            String fname = "wtq_" + safeTable.replace(".csv", "") + ".txt";
            StringBuilder md = new StringBuilder();
            if (!pageTitle.isEmpty()) {
                md.append("# ").append(pageTitle).append(" (").append(context).append(")\n\n");
            } else {
                md.append("# WikiTable ").append(context).append("\n\n");
            }
            for (int r = 0; r < rows.size(); r++) {
                List<String> row = rows.get(r);
                md.append("| ");
                for (String cell : row) {
                    md.append(cell.replace("\n", " ").replace("|", "/").trim()).append(" | ");
                }
                md.append("\n");
                if (r == 0) {
                    md.append("|");
                    for (int c = 0; c < row.size(); c++) md.append("---|");
                    md.append("\n");
                }
            }
            Files.writeString(corpusDir.resolve(fname), md.toString(), StandardCharsets.UTF_8);

            String questionText = pageTitle.isEmpty()
                    ? utterance
                    : "Table: " + pageTitle + "\nQuestion: " + utterance;
            String difficulty = target.matches(".*\\d.*") ? "hard" : "easy";
            items.add(new OfficeQaItem(uid, questionText, target, context, List.of(fname), difficulty));
        }
        return items;
    }

    /**
     * Load MultiHiertt (Zhao et al., ACL 2022 — multi-hierarchical SEC financial tables + text)
     * from Hugging Face {@code datasets-server} JSON. Converts embedded HTML tables to clean
     * Markdown pipe tables so Kompile's {@code LocalTableGraphExtractor} automatically projects
     * every financial table into {@code TABLE} / {@code TABLE_ROW} entities.
     */
    public static List<OfficeQaItem> loadMultiHiertt(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = new ArrayList<>();
        if (root.isArray()) {
            root.forEach(records::add);
        } else if (root.has("rows") && root.get("rows").isArray()) {
            for (JsonNode wrapper : root.get("rows")) {
                records.add(wrapper.has("row") ? wrapper.get("row") : wrapper);
            }
        }
        int maxItems = limit > 0 ? limit : 12;
        List<OfficeQaItem> arithmetic = new ArrayList<>();
        List<OfficeQaItem> other = new ArrayList<>();
        int idx = 0;

        for (JsonNode r : records) {
            if (arithmetic.size() + other.size() >= maxItems * 2) break;
            String uid = r.path("uid").asText("mh-" + (++idx)).trim();
            JsonNode qa = r.path("qa");
            String question = qa.path("question").asText("").trim();
            JsonNode ansNode = qa.path("answer");
            String answer = ansNode.isTextual() ? ansNode.asText("").trim()
                    : ansNode.isNumber() ? ansNode.asText("").trim()
                    : ansNode.isArray() && !ansNode.isEmpty() ? ansNode.get(0).asText("").trim()
                    : "";
            String qType = qa.path("question_type").asText("arithmetic").trim().toLowerCase(Locale.ROOT);
            if (question.isEmpty() || answer.isEmpty()) continue;

            String fname = "multihiertt_" + sanitizeFileStem(uid) + ".txt";
            StringBuilder doc = new StringBuilder();
            doc.append("# MultiHiertt SEC Financial Report (").append(uid).append(")\n\n");
            JsonNode tables = r.path("tables");
            if (tables.isArray()) {
                int tNum = 0;
                for (JsonNode t : tables) {
                    String html = t.asText("").trim();
                    if (html.isEmpty()) continue;
                    String mdTable = htmlTableToMarkdown(html);
                    if (!mdTable.isEmpty()) {
                        doc.append("## Financial Table ").append(++tNum).append("\n\n")
                                .append(mdTable).append("\n\n");
                    }
                }
            }
            JsonNode paras = r.path("paragraphs");
            if (paras.isArray() && !paras.isEmpty()) {
                doc.append("## Report Disclosures\n\n");
                for (JsonNode p : paras) {
                    String text = p.asText("").trim();
                    if (!text.isEmpty()) {
                        doc.append(text).append("\n\n");
                    }
                }
            }
            Files.writeString(corpusDir.resolve(fname), doc.toString(), StandardCharsets.UTF_8);

            String difficulty = "arithmetic".equals(qType) ? "hard" : "easy";
            OfficeQaItem item = new OfficeQaItem(
                    uid,
                    "Report ID: " + uid + "\nQuestion: " + question,
                    answer,
                    "MultiHiertt:" + uid,
                    List.of(fname),
                    difficulty);
            if ("hard".equals(difficulty)) {
                arithmetic.add(item);
            } else {
                other.add(item);
            }
        }

        // Balance arithmetic (hard) and span (easy) items cleanly
        List<OfficeQaItem> selected = new ArrayList<>();
        int ai = 0, oi = 0;
        while (selected.size() < maxItems && (ai < arithmetic.size() || oi < other.size())) {
            if (ai < arithmetic.size() && selected.size() < maxItems) selected.add(arithmetic.get(ai++));
            if (oi < other.size() && selected.size() < maxItems) selected.add(other.get(oi++));
        }
        return selected;
    }

    /**
     * Load TableBench (Wu et al., AAAI 2025 — complex numerical, aggregation, ranking, comparison,
     * and fact-checking table reasoning) from {@code TableBench.jsonl}. Filters to exact-answer
     * {@code NumericalReasoning} and {@code FactChecking} tasks (excluding open-ended essay
     * {@code DataAnalysis}), balances across {@code qsubtype}, and materializes clean Markdown
     * pipe tables so {@code LocalTableGraphExtractor} + {@code graph_aggregate} activate natively.
     */
    public static List<OfficeQaItem> loadTableBench(Path jsonlPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 12;
        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        for (String line : Files.readAllLines(jsonlPath, StandardCharsets.UTF_8)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            JsonNode r = MAPPER.readTree(trimmed);
            String qtype = r.path("qtype").asText("").trim();
            if ("DataAnalysis".equalsIgnoreCase(qtype) || "Visualization".equalsIgnoreCase(qtype)) {
                continue;
            }
            String q = r.path("question").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            JsonNode table = r.path("table");
            if (q.isEmpty() || ans.isEmpty() || !table.isObject()
                    || !table.path("columns").isArray() || !table.path("data").isArray()) {
                continue;
            }
            String subtype = r.path("qsubtype").asText(qtype.isEmpty() ? "Numerical" : qtype).trim();
            buckets.computeIfAbsent(subtype, ignored -> new ArrayList<>()).add(r);
        }

        // Round-robin balance across subtypes (Aggregation, Ranking, Comparison, FactChecking, ...)
        List<JsonNode> selected = new ArrayList<>();
        Map<String, Integer> cursor = new LinkedHashMap<>();
        while (selected.size() < maxItems) {
            boolean progressed = false;
            for (Map.Entry<String, List<JsonNode>> e : buckets.entrySet()) {
                int idx = cursor.getOrDefault(e.getKey(), 0);
                if (idx < e.getValue().size() && selected.size() < maxItems) {
                    selected.add(e.getValue().get(idx));
                    cursor.put(e.getKey(), idx + 1);
                    progressed = true;
                }
            }
            if (!progressed) break;
        }

        List<OfficeQaItem> items = new ArrayList<>();
        int num = 0;
        for (JsonNode r : selected) {
            num++;
            String id = r.path("id").asText("tb-" + num).trim();
            String shortId = id.length() > 12 ? id.substring(0, 12) : id;
            String qtype = r.path("qtype").asText("NumericalReasoning").trim();
            String subtype = r.path("qsubtype").asText(qtype).trim();
            String q = r.path("question").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            JsonNode cols = r.path("table").path("columns");
            JsonNode data = r.path("table").path("data");

            String tableTitle = "TableBench " + subtype + " (" + shortId + ")";
            String fname = String.format(Locale.ROOT, "tablebench_%03d_%s.txt", num, sanitizeFileStem(shortId));
            StringBuilder md = new StringBuilder();
            md.append("# ").append(tableTitle).append("\n\n");
            int colCount = cols.size();
            md.append("|");
            for (int c = 0; c < colCount; c++) {
                String h = cols.get(c).asText("").replace("|", "/").replaceAll("\\s+", " ").trim();
                md.append(" ").append(h.isEmpty() ? "Col" + (c + 1) : h).append(" |");
            }
            md.append("\n|");
            for (int c = 0; c < colCount; c++) md.append("---|");
            md.append("\n");
            for (JsonNode row : data) {
                if (!row.isArray()) continue;
                md.append("|");
                for (int c = 0; c < colCount; c++) {
                    String cell = c < row.size()
                            ? row.get(c).asText("").replace("|", "/").replaceAll("\\s+", " ").trim()
                            : "";
                    md.append(" ").append(cell).append(" |");
                }
                md.append("\n");
            }
            Files.writeString(corpusDir.resolve(fname), md.toString(), StandardCharsets.UTF_8);

            String difficulty = "FactChecking".equalsIgnoreCase(qtype) ? "easy" : "hard";
            items.add(new OfficeQaItem(
                    "tb-" + shortId,
                    "Table: " + tableTitle + "\nQuestion: " + q,
                    ans,
                    "TableBench:" + subtype,
                    List.of(fname),
                    difficulty));
        }
        return items;
    }

    /**
     * Load Kensho DocFinQA (Reddy et al., ACL 2024, MIT) — long-document full SEC 10-K financial
     * filing numerical QA (tables + prose). Deduplicates to distinct filings and materializes each
     * filing with a unique {@code DOCFINQA-SEC-NNN} header for BM25 and {@code LocalTableGraphExtractor}.
     */
    public static List<OfficeQaItem> loadDocFinQa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        if (!root.isArray()) {
            throw new IOException("Expected JSON array in DocFinQA file: " + jsonPath);
        }
        int maxItems = limit > 0 ? limit : 12;
        List<OfficeQaItem> items = new ArrayList<>();
        Set<String> seenContexts = new LinkedHashSet<>();

        for (JsonNode r : root) {
            if (items.size() >= maxItems) break;
            String ctx = firstTextField(r, "Context", "context", "document", "text");
            String q = firstTextField(r, "Question", "question");
            String ans = firstTextField(r, "Answer", "answer");
            String prog = firstTextField(r, "Program", "program");
            if (ctx.isEmpty() || q.isEmpty() || ans.isEmpty()) continue;

            String dedupKey = ctx.length() > 300 ? ctx.substring(0, 300) : ctx;
            if (!seenContexts.add(dedupKey)) continue;

            int num = items.size() + 1;
            String docCode = String.format(Locale.ROOT, "DOCFINQA-SEC-%03d", num);
            String fname = String.format(Locale.ROOT, "docfinqa_%03d.txt", num);
            String title = "SEC 10-K Filing " + docCode;
            String cleanedCtx = cleanDocFinQaText(ctx);
            String boundedCtx = cleanedCtx.length() > 600_000 ? cleanedCtx.substring(0, 600_000) + "\n" : cleanedCtx;
            Files.writeString(corpusDir.resolve(fname),
                    "# " + title + "\n\n" + boundedCtx + "\n", StandardCharsets.UTF_8);

            boolean multiStep = prog.contains("\n") || prog.contains("/") || ans.contains("%");
            String difficulty = multiStep ? "hard" : "easy";
            items.add(new OfficeQaItem(
                    "docfinqa-" + num,
                    "Document: " + title + "\nQuestion: Based ONLY on " + title + ", " + q,
                    ans,
                    "DocFinQA:10K",
                    List.of(fname),
                    difficulty));
        }
        return items;
    }

    /**
     * Clean Kensho DocFinQA SEC 10-K text: replace literal {@code \t}/{@code \n} escapes and raw tabs
     * inside prose and Markdown pipe tables so BM25 lexical indexing and {@code LocalTableGraphExtractor}
     * tokenize every table header and cell cleanly without concatenating words.
     */
    static String cleanDocFinQaText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String[] lines = raw.split("\\R", -1);
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.startsWith("|") && trimmed.endsWith("|")) {
                line = trimmed.replace("\\t", " ").replace("\\n", " ")
                        .replace('\t', ' ').replaceAll(" {2,}", " ");
            } else {
                line = line.replace("\\t", " ").replace('\t', ' ').replaceAll(" {2,}", " ").trim();
            }
            out.append(line);
            if (i + 1 < lines.length) out.append('\n');
        }
        return out.toString();
    }

    /**
     * Load Yale DocMath-Eval ({@code Tongyi-Zhiwen/docmath}, Zhao et al. ACL 2024) — multi-table
     * long-document financial and technical numerical math reasoning (direct open-access sibling to
     * Databricks OfficeQA Pro). Stratifies evenly across length/difficulty buckets ({@code data_source}),
     * normalizes separator-less pipe tables into valid Markdown tables for {@code LocalTableGraphExtractor},
     * and extracts exact numeric ground truths for {@link OfficeQaScorer}.
     */
    public static List<OfficeQaItem> loadDocMath(Path jsonlPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        List<String> lines = Files.readAllLines(jsonlPath, StandardCharsets.UTF_8);
        int maxItems = limit > 0 ? limit : 16;

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        for (String line : lines) {
            if (line.isBlank()) continue;
            JsonNode row = MAPPER.readTree(line);
            String prompt = extractDocMathPrompt(row);
            String gt = extractDocMathGroundTruth(row);
            if (prompt.isEmpty() || gt.isEmpty()) continue;
            if (!prompt.contains("<text>") || !prompt.contains("</text>")) continue;
            String bucket = row.path("data_source").asText("docmath").trim();
            buckets.computeIfAbsent(bucket, ignored -> new ArrayList<>()).add(row);
        }

        // Round-robin stratify across all DocMath length/complexity buckets
        List<JsonNode> selected = new ArrayList<>();
        Map<String, Integer> cursor = new LinkedHashMap<>();
        while (selected.size() < maxItems) {
            boolean progressed = false;
            for (Map.Entry<String, List<JsonNode>> e : buckets.entrySet()) {
                int idx = cursor.getOrDefault(e.getKey(), 0);
                if (idx < e.getValue().size() && selected.size() < maxItems) {
                    selected.add(e.getValue().get(idx));
                    cursor.put(e.getKey(), idx + 1);
                    progressed = true;
                }
            }
            if (!progressed) break;
        }

        List<OfficeQaItem> items = new ArrayList<>();
        int num = 0;
        for (JsonNode row : selected) {
            num++;
            String prompt = extractDocMathPrompt(row);
            int start = prompt.indexOf("<text>");
            int end = prompt.indexOf("</text>", start + 6);
            if (start < 0 || end < 0) continue;
            String rawDoc = prompt.substring(start + 6, end).trim();
            String rawQuestion = prompt.substring(end + 7)
                    .replaceAll("(?i)Format your response as follows:.*", "")
                    .trim();
            if (rawDoc.isEmpty() || rawQuestion.isEmpty()) continue;

            String gt = extractDocMathGroundTruth(row);
            if (rawQuestion.toLowerCase(Locale.ROOT).contains("(in percentage)") && !gt.contains("%")) {
                gt = gt + "%";
            }
            String bucket = row.path("data_source").asText("docmath").trim();
            int origIdx = row.path("extra_info").path("index").asInt(num);
            String docCode = String.format(Locale.ROOT, "DOCMATH-DOC-%03d", num);
            String fname = String.format(Locale.ROOT, "docmath_%03d.txt", num);
            String title = "Financial Document " + docCode + " (" + bucket + ")";
            String normalizedDoc = normalizeDocMathTables(rawDoc);
            Files.writeString(corpusDir.resolve(fname),
                    "# " + title + "\n\n" + normalizedDoc + "\n", StandardCharsets.UTF_8);

            boolean isLongOrComplex = rawDoc.length() > 16_000 || bucket.contains("40000") || bucket.contains("80000")
                    || bucket.contains("comp") || bucket.contains("long");
            items.add(new OfficeQaItem(
                    "docmath-" + origIdx,
                    "Document: " + title + "\nQuestion: Based ONLY on " + title + ", " + rawQuestion,
                    gt,
                    "DocMath-Eval:" + bucket,
                    List.of(fname),
                    isLongOrComplex ? "hard" : "easy"));
        }
        return items;
    }

    private static String extractDocMathPrompt(JsonNode row) {
        JsonNode p = row.path("prompt");
        if (p.isArray()) {
            for (JsonNode msg : p) {
                String c = msg.path("content").asText("").trim();
                if (!c.isEmpty()) return c;
            }
        } else if (p.isTextual()) {
            return p.asText("").trim();
        }
        return "";
    }

    private static String extractDocMathGroundTruth(JsonNode row) {
        String raw = row.path("reward_model").path("ground_truth").asText("").trim();
        if (raw.isEmpty()) {
            raw = firstTextField(row, "ground_truth", "answer");
        }
        raw = raw.replaceFirst("(?i)^therefore,?\\s*the\\s+answer\\s+is\\s*", "").trim();
        if (raw.endsWith(".") && raw.length() > 1) {
            raw = raw.substring(0, raw.length() - 1).trim();
        }
        return raw;
    }

    /**
     * Normalize DocMath-Eval pipe tables (which often omit the Markdown {@code |---|---|} separator row
     * and include inline {@code <i>...</i>} markup) into valid Markdown pipe tables so
     * {@code LocalTableGraphExtractor} extracts structured {@code TABLE}/{@code TABLE_ROW} entities.
     */
    static String normalizeDocMathTables(String rawDoc) {
        String cleaned = rawDoc.replaceAll("(?is)</?(?:i|b|em|strong|sup|sub)>", "");
        String[] lines = cleaned.split("\\R", -1);
        StringBuilder out = new StringBuilder(cleaned.length() + 256);
        int i = 0;
        while (i < lines.length) {
            String trimmed = lines[i].trim();
            if (trimmed.startsWith("|") && trimmed.endsWith("|") && trimmed.indexOf('|', 1) > 0) {
                List<String> block = new ArrayList<>();
                while (i < lines.length) {
                    String t = lines[i].trim();
                    if (t.startsWith("|") && t.endsWith("|") && t.indexOf('|', 1) > 0) {
                        block.add(t);
                        i++;
                    } else {
                        break;
                    }
                }
                boolean hasSep = block.size() >= 2 && block.get(1).matches("^\\|[\\s|:-]+\\|$") && block.get(1).contains("-");
                if (!hasSep && block.size() >= 2) {
                    // Find first row with >= 2 non-empty cells as the column header row (skip pure banner rows)
                    int headerIdx = 0;
                    if (block.size() >= 3 && countPipeCols(block.get(0)) < countPipeCols(block.get(1))) {
                        String banner = block.get(0).replace("|", " ").replaceAll("\\s+", " ").trim();
                        if (!banner.isEmpty()) {
                            out.append("\n### ").append(banner).append("\n\n");
                        }
                        headerIdx = 1;
                    }
                    int cols = Math.max(2, countPipeCols(block.get(headerIdx)));
                    out.append(block.get(headerIdx)).append('\n');
                    out.append('|');
                    for (int c = 0; c < cols; c++) out.append("---|");
                    out.append('\n');
                    for (int r = headerIdx + 1; r < block.size(); r++) {
                        out.append(block.get(r)).append('\n');
                    }
                } else {
                    for (String b : block) out.append(b).append('\n');
                }
            } else {
                out.append(lines[i]);
                if (i + 1 < lines.length) out.append('\n');
                i++;
            }
        }
        return out.toString();
    }

    private static int countPipeCols(String pipeLine) {
        String inner = pipeLine.trim();
        if (inner.startsWith("|")) inner = inner.substring(1);
        if (inner.endsWith("|")) inner = inner.substring(0, inner.length() - 1);
        return inner.split("\\|", -1).length;
    }

    /** Auto-download Microsoft HiTab (ACL 2022) quality-checked test samples and hierarchical statistical tables zip. */
    public static void ensureHiTabDownloaded(Path jsonlPath, Path tablesZipPath) throws IOException {
        downloadIfMissing(HITAB_TEST_URL, jsonlPath);
        downloadIfMissing(HITAB_TABLES_ZIP_URL, tablesZipPath);
    }

    /**
     * Load Microsoft HiTab (Cheng et al., ACL 2022) — hierarchical statistical tables from government
     * agencies (StatCan, NSF) and Wikipedia (ToTTo), an open-access structural twin to Databricks
     * OfficeQA's hierarchical U.S. Treasury tables.
     *
     * <p>Selects distinct tables with single numeric answers, preferring multi-step aggregation
     * queries (sum/average/diff/division/proportion/argmax/argmin) from government statistical reports,
     * expands merged header cells, and emits valid Markdown pipe tables for {@code LocalTableGraphExtractor}.
     */
    public static List<OfficeQaItem> loadHiTab(Path jsonlPath, Path tablesZipPath, Path corpusDir, int limit)
            throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 16;

        Map<String, String> rawEntryById = new LinkedHashMap<>();
        Map<String, String> fallbackEntryById = new LinkedHashMap<>();
        try (ZipFile zf = new ZipFile(tablesZipPath.toFile(), StandardCharsets.UTF_8)) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry ze = entries.nextElement();
                if (ze.isDirectory() || !ze.getName().endsWith(".json")) continue;
                String name = ze.getName();
                int slash = name.lastIndexOf('/');
                String file = slash >= 0 ? name.substring(slash + 1) : name;
                String tableId = file.substring(0, file.length() - ".json".length());
                if (name.contains("/raw/") || name.startsWith("raw/")) {
                    rawEntryById.put(tableId, name);
                } else {
                    fallbackEntryById.putIfAbsent(tableId, name);
                }
            }

            List<String> lines = Files.readAllLines(jsonlPath, StandardCharsets.UTF_8);
            List<JsonNode> aggGov = new ArrayList<>();
            List<JsonNode> aggOther = new ArrayList<>();
            List<JsonNode> lookupGov = new ArrayList<>();
            List<JsonNode> lookupOther = new ArrayList<>();

            for (String line : lines) {
                if (line.isBlank()) continue;
                JsonNode row = MAPPER.readTree(line);
                String tableId = row.path("table_id").asText("").trim();
                String question = row.path("question").asText("").trim();
                JsonNode ansArr = row.path("answer");
                if (tableId.isEmpty() || question.isEmpty() || !ansArr.isArray() || ansArr.size() != 1) {
                    continue;
                }
                if (!rawEntryById.containsKey(tableId) && !fallbackEntryById.containsKey(tableId)) {
                    continue;
                }
                JsonNode a0 = ansArr.get(0);
                if (!a0.isNumber()) continue;
                String src = row.path("table_source").asText("").toLowerCase(Locale.ROOT);
                boolean isGov = !src.contains("totto");
                boolean isAgg = false;
                JsonNode aggNode = row.path("aggregation");
                if (aggNode.isArray()) {
                    for (JsonNode op : aggNode) {
                        String opStr = op.asText("").trim().toLowerCase(Locale.ROOT);
                        if (!opStr.isEmpty() && !"none".equals(opStr)) {
                            isAgg = true;
                            break;
                        }
                    }
                }
                if (isAgg && isGov) aggGov.add(row);
                else if (isAgg) aggOther.add(row);
                else if (isGov) lookupGov.add(row);
                else lookupOther.add(row);
            }

            List<JsonNode> ordered = new ArrayList<>();
            ordered.addAll(aggGov);
            ordered.addAll(lookupGov);
            ordered.addAll(aggOther);
            ordered.addAll(lookupOther);

            List<OfficeQaItem> items = new ArrayList<>();
            Set<String> seenTables = new LinkedHashSet<>();
            for (JsonNode row : ordered) {
                if (items.size() >= maxItems) break;
                String tableId = row.path("table_id").asText("").trim();
                if (!seenTables.add(tableId)) continue;
                String entryName = rawEntryById.getOrDefault(tableId, fallbackEntryById.get(tableId));
                if (entryName == null) continue;
                ZipEntry ze = zf.getEntry(entryName);
                if (ze == null) continue;
                JsonNode tableJson;
                try (InputStream in = zf.getInputStream(ze)) {
                    tableJson = MAPPER.readTree(in);
                }
                String rendered = renderHiTabTableMarkdown(tableJson);
                if (rendered.isBlank()) continue;

                int num = items.size() + 1;
                String src = row.path("table_source").asText("stat").trim();
                String tableTitle = tableJson.path("title").asText("").trim();
                String docCode = String.format(Locale.ROOT, "HITAB-%s-%03d", src.toUpperCase(Locale.ROOT), num);
                String fname = String.format(Locale.ROOT, "hitab_%03d.txt", num);
                String fullTitle = tableTitle.isEmpty() ? ("Statistical Table " + docCode) : (docCode + ": " + tableTitle);
                Files.writeString(corpusDir.resolve(fname),
                        "# " + fullTitle + "\nSource: " + src + " (table_id=" + tableId + ")\n\n" + rendered + "\n",
                        StandardCharsets.UTF_8);

                String question = row.path("question").asText("").trim();
                JsonNode ansNode = row.path("answer").get(0);
                String gt = ansNode.asText("").trim();
                List<String> ops = new ArrayList<>();
                for (JsonNode op : row.path("aggregation")) {
                    String s = op.asText("").trim();
                    if (!s.isEmpty() && !"none".equalsIgnoreCase(s)) ops.add(s);
                }
                String qLower = question.toLowerCase(Locale.ROOT);
                boolean asksPercent = qLower.contains("percent");
                boolean isDivRatio = ops.stream().anyMatch(op -> "div".equalsIgnoreCase(op));
                if (asksPercent && !gt.contains("%")) {
                    // Fix #21: HiTab stores `div` percentage answers as raw ratios (e.g. 0.876527 -> 87.65%),
                    // whereas lookup/min/sum percentage cells are already in 0..100 percentage points.
                    if (isDivRatio && ansNode.isNumber() && Math.abs(ansNode.asDouble()) <= 2.0) {
                        gt = String.format(Locale.ROOT, "%.2f%%", ansNode.asDouble() * 100.0);
                    } else {
                        gt = gt + "%";
                    }
                }
                String difficulty = ops.isEmpty() ? "easy" : "hard";
                String category = "HiTab:" + src + (ops.isEmpty() ? ":lookup" : ":" + String.join("+", ops));
                items.add(new OfficeQaItem(
                        "hitab-" + num,
                        "Document: " + fullTitle + "\nQuestion: Based ONLY on " + fullTitle + ", " + question,
                        gt,
                        category,
                        List.of(fname),
                        difficulty));
            }
            return items;
        }
    }

    /**
     * Render a Microsoft HiTab hierarchical table JSON ({@code texts}, {@code merged_regions},
     * {@code top_header_rows_num}, {@code left_header_columns_num}) into a clean Markdown pipe
     * table by propagating merged header spans and collapsing multi-row column headers into
     * hierarchical compound names ({@code "Parent / Child"}) for {@code LocalTableGraphExtractor}.
     */
    static String renderHiTabTableMarkdown(JsonNode tableJson) {
        JsonNode textsNode = tableJson.path("texts");
        if (!textsNode.isArray() || textsNode.isEmpty()) return "";
        int numRows = textsNode.size();
        int numCols = 0;
        for (JsonNode row : textsNode) {
            if (row.isArray()) numCols = Math.max(numCols, row.size());
        }
        if (numCols == 0) return "";

        String[][] grid = new String[numRows][numCols];
        for (int r = 0; r < numRows; r++) {
            JsonNode row = textsNode.get(r);
            for (int c = 0; c < numCols; c++) {
                String val = (row.isArray() && c < row.size()) ? row.get(c).asText("").trim() : "";
                grid[r][c] = val.replace("|", "/").replaceAll("\\s+", " ");
            }
        }

        int topHeaderRows = Math.max(1, Math.min(numRows - 1, tableJson.path("top_header_rows_num").asInt(1)));
        int leftHeaderCols = Math.max(1, Math.min(numCols - 1, tableJson.path("left_header_columns_num").asInt(1)));

        // Propagate merged_regions across top header rows and left header columns so hierarchical labels stay attached
        JsonNode merged = tableJson.path("merged_regions");
        if (merged.isArray()) {
            for (JsonNode region : merged) {
                int r1 = Math.max(0, region.path("first_row").asInt(0));
                int r2 = Math.min(numRows - 1, region.path("last_row").asInt(r1));
                int c1 = Math.max(0, region.path("first_column").asInt(0));
                int c2 = Math.min(numCols - 1, region.path("last_column").asInt(c1));
                String core = grid[r1][c1];
                if (core == null || core.isEmpty()) continue;
                boolean inHeader = r1 < topHeaderRows || c1 < leftHeaderCols;
                if (!inHeader) continue;
                for (int r = r1; r <= r2; r++) {
                    for (int c = c1; c <= c2; c++) {
                        if (grid[r][c].isEmpty()) {
                            grid[r][c] = core;
                        }
                    }
                }
            }
        }

        // Collapse multi-row top headers into hierarchical compound column names
        String[] headers = new String[numCols];
        for (int c = 0; c < numCols; c++) {
            List<String> parts = new ArrayList<>();
            for (int r = 0; r < topHeaderRows; r++) {
                String cell = grid[r][c];
                if (!cell.isEmpty() && (parts.isEmpty() || !parts.get(parts.size() - 1).equalsIgnoreCase(cell))) {
                    parts.add(cell);
                }
            }
            headers[c] = parts.isEmpty() ? ("Column " + (c + 1)) : String.join(" / ", parts);
        }

        StringBuilder md = new StringBuilder();
        md.append("| ");
        for (int c = 0; c < numCols; c++) {
            md.append(headers[c]).append(" | ");
        }
        md.append('\n').append('|');
        for (int c = 0; c < numCols; c++) {
            md.append("---|");
        }
        md.append('\n');

        int dataRows = 0;
        for (int r = topHeaderRows; r < numRows; r++) {
            boolean anyNonEmpty = false;
            for (int c = 0; c < numCols; c++) {
                if (!grid[r][c].isEmpty()) {
                    anyNonEmpty = true;
                    break;
                }
            }
            if (!anyNonEmpty) continue;
            md.append("| ");
            for (int c = 0; c < numCols; c++) {
                md.append(grid[r][c]).append(" | ");
            }
            md.append('\n');
            dataRows++;
        }
        return dataRows > 0 ? md.toString().trim() : "";
    }

    /** Auto-download TabMWP (Lu et al., ICLR 2023) 1K test tabular math word problems. */
    public static void ensureTabMwpDownloaded(Path jsonPath) throws IOException {
        downloadIfMissing(TABMWP_TEST1K_URL, jsonPath);
    }

    /**
     * Load TabMWP (Lu et al., ICLR 2023 — Dynamic Prompt Learning via Policy Gradient for Semi-structured
     * Mathematical Reasoning). Selects hard free-text numerical tabular math problems (preferring
     * upper-grade {@code grade >= 6} mean/median/range/rate/tax/percentage questions), converts each
     * pipe-delimited table into a valid Markdown pipe table for {@code LocalTableGraphExtractor},
     * and attaches currency/percent units cleanly for {@link OfficeQaScorer}.
     */
    public static List<OfficeQaItem> loadTabMwp(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        if (!root.isObject()) {
            throw new IOException("Expected JSON object map in TabMWP file: " + jsonPath);
        }
        int maxItems = limit > 0 ? limit : 16;

        List<Map.Entry<String, JsonNode>> upperGrade = new ArrayList<>();
        List<Map.Entry<String, JsonNode>> otherFree = new ArrayList<>();
        var fields = root.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> e = fields.next();
            JsonNode row = e.getValue();
            if (!"free_text".equalsIgnoreCase(row.path("ques_type").asText(""))) continue;
            String ansType = row.path("ans_type").asText("");
            if (!"integer_number".equals(ansType) && !"decimal_number".equals(ansType)) continue;
            String table = row.path("table").asText("").trim();
            String question = row.path("question").asText("").trim();
            String answer = row.path("answer").asText("").trim();
            if (table.isEmpty() || question.isEmpty() || answer.isEmpty()) continue;
            int grade = row.path("grade").asInt(0);
            if (grade >= 6) upperGrade.add(e);
            else otherFree.add(e);
        }

        List<Map.Entry<String, JsonNode>> ordered = new ArrayList<>();
        ordered.addAll(upperGrade);
        ordered.addAll(otherFree);

        List<OfficeQaItem> items = new ArrayList<>();
        Set<String> seenTables = new LinkedHashSet<>();
        for (Map.Entry<String, JsonNode> e : ordered) {
            if (items.size() >= maxItems) break;
            JsonNode row = e.getValue();
            String rawTable = row.path("table").asText("").trim();
            if (!seenTables.add(rawTable)) continue;

            String mdTable = renderTabMwpPipeTable(rawTable);
            if (mdTable.isBlank()) continue;

            int num = items.size() + 1;
            int grade = row.path("grade").asInt(0);
            String tableTitle = row.path("table_title").asText("").trim();
            String docCode = String.format(Locale.ROOT, "TABMWP-%03d", num);
            String fname = String.format(Locale.ROOT, "tabmwp_%03d.txt", num);
            String fullTitle = tableTitle.isEmpty() ? ("Data Table " + docCode) : (docCode + ": " + tableTitle);
            Files.writeString(corpusDir.resolve(fname),
                    "# " + fullTitle + "\n\n" + mdTable + "\n", StandardCharsets.UTF_8);

            String question = row.path("question").asText("").trim();
            String answer = row.path("answer").asText("").trim();
            String unit = row.path("unit").asText("").trim();
            String gt = answer;
            if ("%".equals(unit) && !gt.contains("%")) {
                gt = gt + "%";
            } else if ("$".equals(unit) && !gt.contains("$")) {
                gt = "$" + gt;
            }
            String unitHint = unit.isEmpty() ? "" : (" (unit: " + unit + ")");
            items.add(new OfficeQaItem(
                    "tabmwp-" + e.getKey(),
                    "Document: " + fullTitle + "\nQuestion: Based ONLY on " + fullTitle + ", " + question + unitHint,
                    gt,
                    "TabMWP:grade" + grade,
                    List.of(fname),
                    grade >= 7 ? "hard" : "easy"));
        }
        return items;
    }

    static String renderTabMwpPipeTable(String rawTable) {
        if (rawTable == null || rawTable.isBlank()) return "";
        String[] lines = rawTable.split("\\R");
        List<String[]> rows = new ArrayList<>();
        int maxCols = 0;
        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            String[] cols = t.split("\\|", -1);
            for (int i = 0; i < cols.length; i++) cols[i] = cols[i].trim();
            maxCols = Math.max(maxCols, cols.length);
            rows.add(cols);
        }
        if (rows.size() < 2 || maxCols < 2) return "";
        StringBuilder sb = new StringBuilder();
        for (int r = 0; r < rows.size(); r++) {
            String[] cols = rows.get(r);
            sb.append("| ");
            for (int c = 0; c < maxCols; c++) {
                sb.append(c < cols.length ? cols[c] : "").append(" | ");
            }
            sb.append('\n');
            if (r == 0) {
                sb.append('|');
                for (int c = 0; c < maxCols; c++) sb.append("---|");
                sb.append('\n');
            }
        }
        return sb.toString().trim();
    }

    /** Auto-download Kensho BizBench SEC-NUM test slice (Koncel-Kedziorski et al., ACL/EMNLP 2024). */
    public static void ensureBizBenchSecDownloaded(Path jsonPath) throws IOException {
        downloadIfMissing(BIZBENCH_SEC_NUM_URL, jsonPath);
    }

    /**
     * Load Kensho BizBench {@code SEC-NUM} (Koncel-Kedziorski et al., 2024) — US-GAAP XBRL financial
     * numerical extraction over multi-table SEC 10-K/10-Q footnotes. Deduplicates by footnote context,
     * cleans blank leading SEC Markdown pipe rows and split currency/percent cells so
     * {@code LocalTableGraphExtractor} extracts every footnote table cleanly into {@code .kgraph}.
     */
    public static List<OfficeQaItem> loadBizBenchSec(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        JsonNode rows = root.path("rows");
        if (!rows.isArray()) {
            throw new IOException("Expected HuggingFace rows array in BizBench SEC-NUM file: " + jsonPath);
        }
        int maxItems = limit > 0 ? limit : 16;
        List<OfficeQaItem> items = new ArrayList<>();
        Set<String> seenContexts = new LinkedHashSet<>();

        for (JsonNode entry : rows) {
            if (items.size() >= maxItems) break;
            JsonNode row = entry.path("row");
            String concept = row.path("question").asText("").trim();
            String answer = row.path("answer").asText("").trim();
            String rawCtx = row.path("context").asText("").trim();
            if (concept.isEmpty() || answer.isEmpty() || rawCtx.isEmpty()) continue;

            String dedupKey = rawCtx.length() > 240 ? rawCtx.substring(0, 240) : rawCtx;
            if (!seenContexts.add(dedupKey)) continue;

            int num = items.size() + 1;
            int rowIdx = entry.path("row_idx").asInt(num);
            String docCode = String.format(Locale.ROOT, "BIZBENCH-SEC-%03d", num);
            String fname = String.format(Locale.ROOT, "bizbench_sec_%03d.txt", num);
            String title = "SEC Filing Footnote " + docCode;
            String cleaned = cleanBizBenchSecContext(rawCtx);
            Files.writeString(corpusDir.resolve(fname),
                    "# " + title + "\n\n" + cleaned + "\n", StandardCharsets.UTF_8);

            boolean multiTable = cleaned.split("\\|---").length > 2;
            items.add(new OfficeQaItem(
                    "bizbench-sec-" + rowIdx,
                    "Document: " + title + "\nQuestion: Based ONLY on " + title
                            + ", extract the exact reported numerical value (in the table's stated reporting unit, without changing scale) for the US-GAAP financial concept: "
                            + concept,
                    answer,
                    "BizBench:SEC-NUM",
                    List.of(fname),
                    multiTable ? "hard" : "easy"));
        }
        return items;
    }

    public static final String SCITABLEQA_RAW_BASE =
            "https://huggingface.co/datasets/Kehindeajayi01/SciTableQA/raw/main/";

    /** Curated 16 arithmetic scientific tables stratified 4 per domain (CompSci, Biology, MatSci, ICDAR). */
    private static final String[][] SCITABLEQA_CURATED = {
            {"CompSci", "simple", "16031", "table-1_16031.json"},
            {"Biology", "simple", "1022005", "table-1_1022005.json"},
            {"MatSci", "simple", "test1", "table-1_test1.json"},
            {"ICDAR", "simple", "eu-006", "table-eu006-1_eu-006.json"},
            {"CompSci", "simple", "16056", "table-1_16056.json"},
            {"Biology", "simple", "ceg-12-037", "table-1_ceg-12-037.json"},
            {"MatSci", "simple", "test54", "table-1_test54.json"},
            {"ICDAR", "simple", "eu-010", "table-eu010-1_eu-010.json"},
            {"CompSci", "simple", "16065", "table-4_16065.json"},
            {"Biology", "simple", "fendo-14-1027598", "table-1_fendo-14-1027598.json"},
            {"MatSci", "simple", "test3", "table-2_test3.json"},
            {"ICDAR", "simple", "us-014", "table-us014-1_us-014.json"},
            {"CompSci", "simple", "16067", "table-6_16067.json"},
            {"Biology", "simple", "fneur-14-1135044", "table-1_fneur-14-1135044.json"},
            {"MatSci", "simple", "test75", "table-3_test75.json"},
            {"ICDAR", "simple", "us-027", "table-us027-1_us-027.json"}
    };

    /**
     * Download and cache curated SciTableQA (Ajayi et al., 2025 — Complex Scientific Table QA)
     * arithmetic QA JSONs and matching Amazon Textract CSV tables across CompSci, Biology, MatSci,
     * and ICDAR into {@code cacheDir}, emitting a manifest JSON at {@code manifestPath}.
     */
    public static void ensureSciTableQaDownloaded(Path manifestPath, Path cacheDir, int limit) throws IOException {
        Files.createDirectories(cacheDir);
        if (manifestPath.getParent() != null) {
            Files.createDirectories(manifestPath.getParent());
        }
        int target = limit > 0 ? Math.min(limit, SCITABLEQA_CURATED.length) : SCITABLEQA_CURATED.length;
        List<Map<String, String>> manifest = new ArrayList<>();
        for (int i = 0; i < target; i++) {
            String domain = SCITABLEQA_CURATED[i][0];
            String layout = SCITABLEQA_CURATED[i][1];
            String paperId = SCITABLEQA_CURATED[i][2];
            String qaFile = SCITABLEQA_CURATED[i][3];
            String localQaName = sanitizeFileStem(domain + "_" + paperId + "_" + qaFile);
            Path localQaPath = cacheDir.resolve(localQaName);
            downloadIfMissing(SCITABLEQA_RAW_BASE + "Annotated/ChatGPT/" + domain + "/" + layout + "/arithmetic/" + qaFile,
                    localQaPath);

            JsonNode qaArr = MAPPER.readTree(Files.readString(localQaPath, StandardCharsets.UTF_8));
            String tableName = "";
            if (qaArr.isArray() && !qaArr.isEmpty()) {
                tableName = qaArr.get(0).path("TableName").asText("").trim();
            }
            if (tableName.isEmpty()) continue;
            String localCsvName = sanitizeFileStem(domain + "_" + paperId + "_" + tableName);
            Path localCsvPath = cacheDir.resolve(localCsvName);
            String csvDirUrl = SCITABLEQA_RAW_BASE + "Amazon-Extracted-Tables/" + domain + "/" + layout + "/" + paperId + "/";
            try {
                downloadIfMissing(csvDirUrl + tableName, localCsvPath);
            } catch (IOException ex) {
                // ICDAR QA JSONs prefix paper codes into TableName (e.g., "table-eu006-1.csv"),
                // whereas Amazon Textract writes "table-1.csv" on disk.
                String fallbackName = tableName.replaceFirst("^table-[A-Za-z0-9]+-(\\d+\\.csv)$", "table-$1");
                if (fallbackName.equals(tableName)) {
                    fallbackName = "table-1.csv";
                }
                downloadIfMissing(csvDirUrl + fallbackName, localCsvPath);
            }

            Map<String, String> entry = new LinkedHashMap<>();
            entry.put("domain", domain);
            entry.put("paperId", paperId);
            entry.put("tableName", tableName);
            entry.put("qaFile", localQaName);
            entry.put("csvFile", localCsvName);
            manifest.add(entry);
        }
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(manifestPath.toFile(), manifest);
    }

    /**
     * Load SciTableQA (MIT/ODU 2025) from a cached manifest + CSV/JSON directory. Cleans Amazon
     * Textract CSV quirks (strips leading Excel-escape {@code '} prefixes and truncates before
     * {@code 'Confidence Scores %}), renders clean Markdown pipe tables so
     * {@code LocalTableGraphExtractor} builds typed {@code TABLE}/{@code TABLE_ROW} entities,
     * and extracts human-verified numeric answers from {@code GT} (not noisy {@code Answer}).
     */
    public static List<OfficeQaItem> loadSciTableQa(
            Path manifestPath, Path cacheDir, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode manifest = MAPPER.readTree(Files.readString(manifestPath, StandardCharsets.UTF_8));
        if (!manifest.isArray()) {
            throw new IOException("Expected JSON array in SciTableQA manifest: " + manifestPath);
        }
        int maxItems = limit > 0 ? limit : 16;
        List<OfficeQaItem> items = new ArrayList<>();
        for (JsonNode m : manifest) {
            if (items.size() >= maxItems) break;
            String domain = m.path("domain").asText("Science");
            String paperId = m.path("paperId").asText("paper");
            String tableName = m.path("tableName").asText("table.csv");
            Path qaPath = cacheDir.resolve(m.path("qaFile").asText(""));
            Path csvPath = cacheDir.resolve(m.path("csvFile").asText(""));
            if (!Files.isRegularFile(qaPath) || !Files.isRegularFile(csvPath)) continue;

            String mdTable = cleanTextractCsvToMarkdown(Files.readString(csvPath, StandardCharsets.UTF_8));
            if (mdTable.isBlank()) continue;

            JsonNode qaArr = MAPPER.readTree(Files.readString(qaPath, StandardCharsets.UTF_8));
            if (!qaArr.isArray()) continue;
            JsonNode picked = null;
            String goldNum = "";
            for (JsonNode q : qaArr) {
                String gt = q.path("GT").asText("").trim();
                String candidate = extractSciTableQaGtAnswer(gt);
                if (!candidate.isEmpty() && !q.path("Question").asText("").isBlank()) {
                    picked = q;
                    goldNum = candidate;
                    break;
                }
            }
            if (picked == null) continue;

            int num = items.size() + 1;
            String docCode = String.format(Locale.ROOT, "SCITABLEQA-%03d", num);
            String title = docCode + " [" + domain + " / " + paperId + " / " + tableName + "]";
            String fname = String.format(Locale.ROOT, "scitableqa_%03d_%s.md",
                    num, sanitizeFileStem(domain + "_" + paperId));
            Files.writeString(corpusDir.resolve(fname),
                    "# " + title + "\n\n" + mdTable + "\n", StandardCharsets.UTF_8);

            String qText = picked.path("Question").asText("").trim();
            boolean isPercent = goldNum.endsWith("%");
            String unitHint = isPercent
                    ? " Return the exact percentage (e.g. 11.57%)."
                    : " Return ONLY the single final computed number.";
            items.add(new OfficeQaItem(
                    "scitableqa-" + domain.toLowerCase(Locale.ROOT) + "-" + sanitizeFileStem(paperId) + "-" + picked.path("QuestionID").asText("Q1"),
                    "Scientific Table: " + title + "\nQuestion: Based ONLY on " + title + ", " + qText + unitHint,
                    goldNum,
                    "SciTableQA:" + domain,
                    List.of(fname),
                    "hard"));
        }
        return items;
    }

    /**
     * Convert an Amazon Textract extracted CSV table to a clean Markdown pipe table: stops before
     * the trailing {@code Confidence Scores %} section, strips leading Excel-escape apostrophes
     * ({@code '267} → {@code 267}), and trims trailing all-empty columns.
     */
    static String cleanTextractCsvToMarkdown(String rawCsv) {
        if (rawCsv == null || rawCsv.isBlank()) return "";
        StringBuilder tableOnly = new StringBuilder(rawCsv.length());
        for (String line : rawCsv.split("\\R", -1)) {
            if (line.toLowerCase(Locale.ROOT).contains("confidence scores")) {
                break;
            }
            tableOnly.append(line).append('\n');
        }
        List<List<String>> parsed = parseRfc4180Csv(tableOnly.toString());
        List<List<String>> cleanedRows = new ArrayList<>();
        int maxCol = 0;
        for (List<String> row : parsed) {
            List<String> cleanRow = new ArrayList<>(row.size());
            int lastNonEmpty = -1;
            for (int c = 0; c < row.size(); c++) {
                String cell = row.get(c).trim();
                if (cell.startsWith("'")) {
                    cell = cell.substring(1).trim();
                }
                cell = cell.replace("|", "/").replace('\r', ' ').replace('\n', ' ')
                        .replaceAll("\\s{2,}", " ").trim();
                cleanRow.add(cell);
                if (!cell.isEmpty()) {
                    lastNonEmpty = c;
                }
            }
            if (lastNonEmpty < 0) continue;
            maxCol = Math.max(maxCol, lastNonEmpty + 1);
            cleanedRows.add(cleanRow);
        }
        if (cleanedRows.size() < 2 || maxCol < 2) return "";
        StringBuilder md = new StringBuilder();
        for (int r = 0; r < cleanedRows.size(); r++) {
            List<String> row = cleanedRows.get(r);
            md.append("|");
            for (int c = 0; c < maxCol; c++) {
                String val = c < row.size() ? row.get(c) : "";
                if (r == 0 && val.isEmpty()) {
                    val = (c == 0) ? "Item" : ("Col_" + (c + 1));
                }
                md.append(' ').append(val).append(" |");
            }
            md.append('\n');
            if (r == 0) {
                md.append("|");
                for (int c = 0; c < maxCol; c++) md.append("---|");
                md.append('\n');
            }
        }
        return md.toString();
    }

    /** Extract the final verified numeric result from a SciTableQA {@code GT} string (after last {@code =}). */
    static String extractSciTableQaGtAnswer(String gt) {
        if (gt == null || gt.isBlank()) return "";
        String s = gt.trim();
        int eq = s.lastIndexOf('=');
        if (eq >= 0 && eq + 1 < s.length()) {
            s = s.substring(eq + 1).trim();
        }
        // Strip trailing parenthetical notes or trailing sentence period
        s = s.replaceAll("\\s*\\([^)]*\\)\\s*$", "").trim();
        s = s.replaceAll("[.;,]+$", "").trim();
        // Extract leading numeric token (with optional $, -, commas, decimals, %)
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([-$€£]?\\d[\\d,]*(?:\\.\\d+)?%?)").matcher(s);
        return m.find() ? m.group(1) : "";
    }

    public static final String BIZBENCH_CODETATQA_URL =
            "https://datasets-server.huggingface.co/rows?dataset=kensho/bizbench&config=default&split=test&offset=3600&length=40";

    public static void ensureBizBenchCodeTatQaDownloaded(Path jsonPath) throws IOException {
        downloadIfMissing(BIZBENCH_CODETATQA_URL, jsonPath);
    }

    /**
     * Load Kensho BizBench {@code CodeTAT-QA} (Koncel-Kedziorski et al., 2024) — JSON-encoded
     * corporate financial statement tables + multi-step numerical arithmetic QA. Renders each nested
     * JSON table ({@code rowLabel -> {col -> val}}) into a clean Markdown pipe table so
     * {@code LocalTableGraphExtractor} extracts typed {@code TABLE}/{@code TABLE_ROW} entities.
     */
    public static List<OfficeQaItem> loadBizBenchCodeTatQa(
            Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode rows = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8)).path("rows");
        if (!rows.isArray()) {
            throw new IOException("Expected HuggingFace rows array in BizBench CodeTAT-QA file: " + jsonPath);
        }
        int maxItems = limit > 0 ? limit : 16;
        List<OfficeQaItem> items = new ArrayList<>();
        Set<String> seenContexts = new LinkedHashSet<>();

        for (JsonNode entry : rows) {
            if (items.size() >= maxItems) break;
            JsonNode row = entry.path("row");
            String task = row.path("task").asText("").trim();
            if (!task.isEmpty() && !"CodeTAT-QA".equalsIgnoreCase(task)) continue;
            String q = row.path("question").asText("").trim();
            String ans = row.path("answer").asText("").trim();
            String rawCtx = row.path("context").asText("").trim();
            if (q.isEmpty() || ans.isEmpty() || rawCtx.isEmpty()) continue;

            String dedupKey = rawCtx.length() > 240 ? rawCtx.substring(0, 240) : rawCtx;
            if (!seenContexts.add(dedupKey)) continue;

            String mdTable = renderNestedJsonTableToMarkdown(rawCtx);
            if (mdTable.isBlank()) continue;

            int num = items.size() + 1;
            int rowIdx = entry.path("row_idx").asInt(num);
            String docCode = String.format(Locale.ROOT, "BIZBENCH-TAT-%03d", num);
            String title = "Financial Statement Table " + docCode;
            String fname = String.format(Locale.ROOT, "bizbench_codetatqa_%03d.md", num);
            Files.writeString(corpusDir.resolve(fname),
                    "# " + title + "\n\n" + mdTable + "\n", StandardCharsets.UTF_8);

            String program = row.path("program").asText("");
            boolean multiStep = program.contains("/") || program.contains("*") || program.split("\\n").length > 3;
            items.add(new OfficeQaItem(
                    "bizbench-codetatqa-" + rowIdx,
                    "Document: " + title + "\nQuestion: Based ONLY on " + title
                            + ", compute the exact numerical answer (keeping the table's unit scale, without converting millions/thousands): "
                            + q,
                    ans,
                    "BizBench:CodeTAT-QA",
                    List.of(fname),
                    multiStep ? "hard" : "easy"));
        }
        return items;
    }

    public static final String BIZBENCH_CODEFINQA_URL =
            "https://datasets-server.huggingface.co/rows?dataset=kensho/bizbench&config=default&split=test&offset=3950&length=60";

    public static void ensureBizBenchCodeFinQaDownloaded(Path jsonPath) throws IOException {
        downloadIfMissing(BIZBENCH_CODEFINQA_URL, jsonPath);
    }

    /**
     * Load Kensho BizBench {@code CodeFinQA} (Koncel-Kedziorski et al., 2024) — SEC 10-K financial
     * filing prose + Markdown tables + multi-step numerical arithmetic QA with Python reference
     * programs. Cleans inline HTML tags ({@code <sup>}, {@code <i>}) and SEC Unicode-escape typos
     * ({@code 2019s}, {@code 201c}/{@code 201d}, {@code 2014}) and normalizes Markdown pipe tables
     * so {@code LocalTableGraphExtractor} materializes typed entities at $0 LLM cost.
     */
    public static List<OfficeQaItem> loadBizBenchCodeFinQa(
            Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode rows = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8)).path("rows");
        if (!rows.isArray()) {
            throw new IOException("Expected HuggingFace rows array in BizBench CodeFinQA file: " + jsonPath);
        }
        int maxItems = limit > 0 ? limit : 16;
        List<OfficeQaItem> items = new ArrayList<>();
        Set<String> seenContexts = new LinkedHashSet<>();

        for (JsonNode entry : rows) {
            if (items.size() >= maxItems) break;
            JsonNode row = entry.path("row");
            String task = row.path("task").asText("").trim();
            if (!task.isEmpty() && !"CodeFinQA".equalsIgnoreCase(task)) continue;
            String q = row.path("question").asText("").trim();
            String ans = row.path("answer").asText("").trim();
            String rawCtx = row.path("context").asText("").trim();
            if (q.isEmpty() || ans.isEmpty() || rawCtx.isEmpty()) continue;

            String dedupKey = rawCtx.length() > 240 ? rawCtx.substring(0, 240) : rawCtx;
            if (!seenContexts.add(dedupKey)) continue;

            String cleanedCtx = cleanBizBenchCodeFinQaContext(rawCtx);
            if (cleanedCtx.isBlank()) continue;

            int num = items.size() + 1;
            int rowIdx = entry.path("row_idx").asInt(num);
            String docCode = String.format(Locale.ROOT, "BIZBENCH-CFQ-%03d", num);
            String title = "SEC 10-K Financial Filing " + docCode;
            String fname = String.format(Locale.ROOT, "bizbench_codefinqa_%03d.md", num);
            Files.writeString(corpusDir.resolve(fname),
                    "# " + title + "\n\n" + cleanedCtx + "\n", StandardCharsets.UTF_8);

            String program = row.path("program").asText("");
            boolean multiStep = program.contains("/") || program.contains("*") || program.split("\\n").length > 3;
            items.add(new OfficeQaItem(
                    "bizbench-codefinqa-" + rowIdx,
                    "Document: " + title + "\nQuestion: Based ONLY on " + title
                            + ", compute the exact numerical answer (keeping the filing's unit scale, and giving percentages as a number like 12.5% when asked for a percentage): "
                            + q,
                    ans,
                    "BizBench:CodeFinQA",
                    List.of(fname),
                    multiStep ? "hard" : "easy"));
        }
        return items;
    }

    /** Clean HTML formatting tags and FinQA Unicode-escape typos, then normalize Markdown pipe tables. */
    static String cleanBizBenchCodeFinQaContext(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String cleaned = raw
                .replaceFirst("(?is)^Con(?:t)?ext\\s*:\\s*", "")
                .replaceAll("(?i)</?(?:sup|sub|i|b|em|strong|span|br)[^>]*>", "")
                .replaceAll("\\s+2019s\\b", "'s")
                .replaceAll("\\s+2019\\b", "'")
                .replaceAll("\\b201c", "\"")
                .replaceAll("\\s*201d\\b", "\"")
                .replaceAll("\\s+2014\\s+", " — ");
        return cleanBizBenchSecContext(cleaned);
    }

    public static final String BIZBENCH_CONVFINQA_URL =
            "https://datasets-server.huggingface.co/rows?dataset=kensho/bizbench&config=default&split=test&offset=2240&length=60";

    public static void ensureBizBenchConvFinQaDownloaded(Path jsonPath) throws IOException {
        downloadIfMissing(BIZBENCH_CONVFINQA_URL, jsonPath);
    }

    /**
     * Load Kensho BizBench {@code ConvFinQA} Quantity Extraction (Koncel-Kedziorski et al., 2024) —
     * SEC 10-K/10-Q financial prose + Markdown tables requiring exact financial quantity extraction.
     */
    public static List<OfficeQaItem> loadBizBenchConvFinQa(
            Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode rows = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8)).path("rows");
        if (!rows.isArray()) {
            throw new IOException("Expected HuggingFace rows array in BizBench ConvFinQA file: " + jsonPath);
        }
        int maxItems = limit > 0 ? limit : 16;
        List<OfficeQaItem> items = new ArrayList<>();
        Set<String> seenContexts = new LinkedHashSet<>();

        for (JsonNode entry : rows) {
            if (items.size() >= maxItems) break;
            JsonNode row = entry.path("row");
            String task = row.path("task").asText("").trim();
            if (!task.isEmpty() && !"ConvFinQA".equalsIgnoreCase(task)) continue;
            String q = row.path("question").asText("").trim();
            String ans = row.path("answer").asText("").trim();
            String rawCtx = row.path("context").asText("").trim();
            if (q.isEmpty() || ans.isEmpty() || rawCtx.isEmpty()) continue;

            String dedupKey = rawCtx.length() > 240 ? rawCtx.substring(0, 240) : rawCtx;
            if (!seenContexts.add(dedupKey)) continue;

            String cleanedCtx = cleanBizBenchCodeFinQaContext(rawCtx);
            if (cleanedCtx.isBlank()) continue;

            int num = items.size() + 1;
            int rowIdx = entry.path("row_idx").asInt(num);
            String docCode = String.format(Locale.ROOT, "BIZBENCH-CONV-%03d", num);
            String title = "SEC Financial Filing " + docCode;
            String fname = String.format(Locale.ROOT, "bizbench_convfinqa_%03d.md", num);
            Files.writeString(corpusDir.resolve(fname),
                    "# " + title + "\n\n" + cleanedCtx + "\n", StandardCharsets.UTF_8);

            boolean isHard = q.toLowerCase(Locale.ROOT).contains("change")
                    || q.toLowerCase(Locale.ROOT).contains("percent")
                    || q.toLowerCase(Locale.ROOT).contains("total")
                    || q.toLowerCase(Locale.ROOT).contains("ratio");
            items.add(new OfficeQaItem(
                    "bizbench-convfinqa-" + rowIdx,
                    "Document: " + title + "\nQuestion: Based ONLY on " + title
                            + ", extract or compute the exact numerical value (output ONLY the bare number in the filing's stated unit scale, without appending words like million or thousand): "
                            + q,
                    ans,
                    "BizBench:ConvFinQA",
                    List.of(fname),
                    isHard ? "hard" : "easy"));
        }
        return items;
    }

    public static final String CHARTQA_HUMAN_TEST_URL =
            "https://raw.githubusercontent.com/vis-nlp/ChartQA/main/ChartQA%20Dataset/test/test_human.json";
    public static final String CHARTQA_TABLES_RAW_BASE =
            "https://raw.githubusercontent.com/vis-nlp/ChartQA/main/ChartQA%20Dataset/test/tables/";

    private static final Pattern CHARTQA_VISUAL_ONLY_RE = Pattern.compile(
            "(?i)\\b(?:color|colour|red|blue|green|yellow|orange|purple|pink|grey|gray|brown|black|cyan|magenta|teal|maroon|lightest|darkest|leftmost|rightmost|topmost|bottommost|legend|shaded|dashed|dotted|x-axis|y-axis|arrow|circle|square|thick|thin)\\b");
    private static final Pattern CHARTQA_COMPOSITIONAL_RE = Pattern.compile(
            "(?i)\\b(?:difference|average|mean|sum|total|ratio|percent|percentage|how many|more than|less than|greater|combine|combined|multiply|divide|exceed|gap|between)\\b");

    public static void ensureChartQaDownloaded(Path jsonPath, Path tableCacheDir, int limit) throws IOException {
        downloadIfMissing(CHARTQA_HUMAN_TEST_URL, jsonPath);
        Files.createDirectories(tableCacheDir);
        JsonNode arr = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        if (!arr.isArray()) return;
        int target = Math.max(limit > 0 ? limit : 16, 16) + 8;
        Set<String> downloaded = new LinkedHashSet<>();
        for (int pass = 0; pass < 2 && downloaded.size() < target; pass++) {
            boolean compositionalOnly = (pass == 0);
            for (JsonNode n : arr) {
                if (downloaded.size() >= target) break;
                String img = n.path("imgname").asText("").trim();
                String q = n.path("query").asText("").trim();
                String lbl = n.path("label").asText("").trim();
                if (img.isEmpty() || q.isEmpty() || lbl.isEmpty()) continue;
                if (CHARTQA_VISUAL_ONLY_RE.matcher(q).find()) continue;
                if (!lbl.matches("^-?\\d[\\d,]*(?:\\.\\d+)?%?$")) continue;
                if (compositionalOnly && !CHARTQA_COMPOSITIONAL_RE.matcher(q).find()) continue;
                String stem = img.replaceFirst("(?i)\\.png$", "");
                if (!downloaded.add(stem)) continue;
                Path csvPath = tableCacheDir.resolve(stem + ".csv");
                if (!Files.isRegularFile(csvPath) || Files.size(csvPath) == 0) {
                    try {
                        downloadIfMissing(CHARTQA_TABLES_RAW_BASE + URLEncoder.encode(stem + ".csv", StandardCharsets.UTF_8)
                                .replace("+", "%20"), csvPath);
                    } catch (IOException ignored) {
                        downloaded.remove(stem);
                    }
                }
            }
        }
    }

    /**
     * Load ChartQA Human-Authored Tables (Masry et al., ACL 2022 — Statista, Pew Research Center,
     * and Our World in Data CSV tables paired with compositional numerical questions). Filters out
     * color/visual-layout-only queries so every item is 100% solvable from the underlying CSV table,
     * and renders each CSV into a clean Markdown pipe table for {@code LocalTableGraphExtractor}.
     */
    public static List<OfficeQaItem> loadChartQa(
            Path jsonPath, Path tableCacheDir, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode arr = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        if (!arr.isArray()) {
            throw new IOException("Expected JSON array in ChartQA file: " + jsonPath);
        }
        int maxItems = limit > 0 ? limit : 16;
        List<OfficeQaItem> items = new ArrayList<>();
        Set<String> usedTables = new LinkedHashSet<>();

        for (int pass = 0; pass < 2 && items.size() < maxItems; pass++) {
            boolean compositionalOnly = (pass == 0);
            for (JsonNode n : arr) {
                if (items.size() >= maxItems) break;
                String img = n.path("imgname").asText("").trim();
                String q = n.path("query").asText("").trim();
                String lbl = n.path("label").asText("").trim();
                if (img.isEmpty() || q.isEmpty() || lbl.isEmpty()) continue;
                if (CHARTQA_VISUAL_ONLY_RE.matcher(q).find()) continue;
                if (!lbl.matches("^-?\\d[\\d,]*(?:\\.\\d+)?%?$")) continue;
                if (compositionalOnly && !CHARTQA_COMPOSITIONAL_RE.matcher(q).find()) continue;

                String stem = img.replaceFirst("(?i)\\.png$", "");
                if (usedTables.contains(stem)) continue;
                Path csvPath = tableCacheDir.resolve(stem + ".csv");
                if (!Files.isRegularFile(csvPath) || Files.size(csvPath) == 0) continue;

                List<List<String>> rows = parseRfc4180Csv(Files.readString(csvPath, StandardCharsets.UTF_8));
                if (rows.size() < 2) continue;
                int maxCols = 0;
                for (List<String> r : rows) maxCols = Math.max(maxCols, r.size());
                if (maxCols < 2) continue;

                usedTables.add(stem);
                int num = items.size() + 1;
                String docCode = String.format(Locale.ROOT, "CHARTQA-%03d", num);
                String title = "Statistical Data Table " + docCode + " (" + stem + ")";
                String fname = String.format(Locale.ROOT, "chartqa_%03d_%s.md", num, stem.replaceAll("[^A-Za-z0-9._-]+", "_"));

                StringBuilder md = new StringBuilder();
                md.append("# ").append(title).append("\n\n");
                for (int r = 0; r < rows.size(); r++) {
                    List<String> cells = rows.get(r);
                    md.append("| ");
                    for (int c = 0; c < maxCols; c++) {
                        String val = c < cells.size() ? cells.get(c).replace("|", "/").replaceAll("\\s+", " ").trim() : "";
                        md.append(val).append(" | ");
                    }
                    md.append('\n');
                    if (r == 0) {
                        md.append('|');
                        for (int c = 0; c < maxCols; c++) md.append("---|");
                        md.append('\n');
                    }
                }
                Files.writeString(corpusDir.resolve(fname), md.toString(), StandardCharsets.UTF_8);

                boolean isHard = CHARTQA_COMPOSITIONAL_RE.matcher(q).find();
                items.add(new OfficeQaItem(
                        "chartqa-" + stem,
                        "Document: " + title + "\nQuestion: Based ONLY on " + title
                                + ", compute the exact numerical answer: " + q,
                        lbl,
                        "ChartQA:HumanTable",
                        List.of(fname),
                        isHard ? "hard" : "easy"));
            }
        }
        return items;
    }

    /** Convert a nested JSON table ({@code {"RowLabel": {"2019": 100, "2018": 90}}}) to Markdown. */
    static String renderNestedJsonTableToMarkdown(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) return "";
        try {
            JsonNode root = MAPPER.readTree(rawJson);
            if (!root.isObject() || root.isEmpty()) return "";
            LinkedHashSet<String> cols = new LinkedHashSet<>();
            for (var it = root.fields(); it.hasNext(); ) {
                var e = it.next();
                if (e.getValue().isObject()) {
                    for (var cit = e.getValue().fields(); cit.hasNext(); ) {
                        cols.add(cit.next().getKey().trim());
                    }
                }
            }
            if (cols.isEmpty()) return "";
            List<String> colList = new ArrayList<>(cols);
            StringBuilder md = new StringBuilder();
            md.append("| Line Item |");
            for (String c : colList) {
                md.append(' ').append(c.replace("|", "/")).append(" |");
            }
            md.append("\n|---|");
            for (int i = 0; i < colList.size(); i++) md.append("---|");
            md.append('\n');

            int rowCount = 0;
            for (var it = root.fields(); it.hasNext(); ) {
                var e = it.next();
                if (!e.getValue().isObject()) continue;
                String rowLabel = e.getKey().replace("|", "/").replaceAll("\\s{2,}", " ").trim();
                if (rowLabel.isEmpty()) rowLabel = "Total";
                md.append("| ").append(rowLabel).append(" |");
                for (String c : colList) {
                    JsonNode cell = e.getValue().get(c);
                    String val = (cell == null || cell.isNull()) ? ""
                            : cell.asText("").replace("|", "/").replaceAll("\\s{2,}", " ").trim();
                    md.append(' ').append(val).append(" |");
                }
                md.append('\n');
                rowCount++;
            }
            return rowCount > 0 ? md.toString() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    /**
     * Clean SEC HTML-to-Markdown table quirks in BizBench SEC-NUM: drop empty spacer rows like
     * {@code |  |  |  |} before real headers, merge split currency/percent columns ({@code | $ | 85 |}
     * → {@code | $85 |}, {@code | 6.1 | % |} → {@code | 6.1% |}), and emit valid Markdown separator rows.
     */
    static String cleanBizBenchSecContext(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String[] lines = raw.split("\\R", -1);
        StringBuilder out = new StringBuilder(raw.length());
        int i = 0;
        while (i < lines.length) {
            String t = lines[i].trim();
            if (t.startsWith("|") && t.endsWith("|") && t.indexOf('|', 1) > 0) {
                List<List<String>> rows = new ArrayList<>();
                while (i < lines.length) {
                    String cur = lines[i].trim();
                    if (!(cur.startsWith("|") && cur.endsWith("|") && cur.indexOf('|', 1) > 0)) break;
                    i++;
                    if (cur.matches("^\\|[\\s|:-]+\\|$") && cur.contains("-")) continue;
                    String inner = cur.substring(1, cur.length() - 1);
                    String[] parts = inner.split("\\|", -1);
                    List<String> merged = new ArrayList<>();
                    for (int p = 0; p < parts.length; p++) {
                        String cell = parts[p].trim();
                        if ("$".equals(cell) && p + 1 < parts.length) {
                            String next = parts[p + 1].trim();
                            if (!next.isEmpty()) {
                                merged.add("$" + next);
                                p++;
                                continue;
                            }
                        }
                        if ("%".equals(cell) && !merged.isEmpty()) {
                            int last = merged.size() - 1;
                            if (!merged.get(last).isEmpty() && !merged.get(last).endsWith("%")) {
                                merged.set(last, merged.get(last) + "%");
                                continue;
                            }
                        }
                        merged.add(cell);
                    }
                    // Trim trailing empty cells
                    while (!merged.isEmpty() && merged.get(merged.size() - 1).isEmpty()) {
                        merged.remove(merged.size() - 1);
                    }
                    boolean anyNonEmpty = merged.stream().anyMatch(s -> !s.isEmpty());
                    if (anyNonEmpty) rows.add(merged);
                }
                if (rows.size() >= 2) {
                    int maxCols = 0;
                    for (List<String> r : rows) maxCols = Math.max(maxCols, r.size());
                    if (maxCols >= 2) {
                        for (int r = 0; r < rows.size(); r++) {
                            List<String> cells = rows.get(r);
                            out.append("| ");
                            for (int c = 0; c < maxCols; c++) {
                                out.append(c < cells.size() ? cells.get(c) : "").append(" | ");
                            }
                            out.append('\n');
                            if (r == 0) {
                                out.append('|');
                                for (int c = 0; c < maxCols; c++) out.append("---|");
                                out.append('\n');
                            }
                        }
                    }
                }
            } else {
                out.append(lines[i]);
                if (i + 1 < lines.length) out.append('\n');
                i++;
            }
        }
        return out.toString().trim();
    }

    private static String firstTextField(JsonNode node, String... names) {
        for (String name : names) {
            JsonNode v = node.path(name);
            if (!v.isMissingNode() && !v.isNull()) {
                String s = v.asText("").trim();
                if (!s.isEmpty()) return s;
            }
        }
        return "";
    }

    /** Convert an HTML {@code <table>} fragment into a clean Markdown pipe table for {@code LocalTableGraphExtractor}. */
    static String htmlTableToMarkdown(String html) {
        if (html == null || html.isBlank()) return "";
        List<List<String>> rows = new ArrayList<>();
        Matcher rowMatcher = Pattern
                .compile("(?is)<tr[^>]*>(.*?)</tr>")
                .matcher(html);
        Pattern cellPattern = Pattern
                .compile("(?is)<t[hd][^>]*>(.*?)</t[hd]>");
        int maxCols = 0;
        while (rowMatcher.find()) {
            String rowHtml = rowMatcher.group(1);
            List<String> cells = new ArrayList<>();
            Matcher cellMatcher = cellPattern.matcher(rowHtml);
            while (cellMatcher.find()) {
                String cell = cellMatcher.group(1)
                        .replaceAll("(?is)<[^>]+>", " ")
                        .replace("&nbsp;", " ")
                        .replace("&amp;", "&")
                        .replace("&lt;", "<")
                        .replace("&gt;", ">")
                        .replace("&quot;", "\"")
                        .replace("&#39;", "'")
                        .replace("|", "/")
                        .replaceAll("\\s+", " ")
                        .trim();
                cells.add(cell);
            }
            if (!cells.isEmpty() && cells.stream().anyMatch(c -> !c.isEmpty())) {
                rows.add(cells);
                maxCols = Math.max(maxCols, cells.size());
            }
        }
        if (rows.isEmpty() || maxCols < 2) return "";
        StringBuilder md = new StringBuilder();
        for (int r = 0; r < rows.size(); r++) {
            List<String> row = rows.get(r);
            md.append("|");
            for (int c = 0; c < maxCols; c++) {
                String val = c < row.size() ? row.get(c) : "";
                md.append(" ").append(val).append(" |");
            }
            md.append("\n");
            if (r == 0) {
                md.append("|");
                for (int c = 0; c < maxCols; c++) md.append("---|");
                md.append("\n");
            }
        }
        return md.toString().trim();
    }

    private static String resolveWtqPageTitle(String context, Path tableCacheDir) {
        if (context == null || !context.startsWith("csv/") || !context.endsWith(".csv")) {
            return "";
        }
        String pageRel = context.replaceFirst("^csv/", "page/")
                .replace("-csv/", "-page/")
                .replaceFirst("\\.csv$", ".json");
        Path cachedPage = tableCacheDir.resolve(sanitizeFileStem(pageRel.replace('/', '_')));
        try {
            if (!Files.isRegularFile(cachedPage) || Files.size(cachedPage) == 0) {
                downloadIfMissing(WTQ_RAW_BASE + pageRel, cachedPage);
            }
            JsonNode meta = MAPPER.readTree(Files.readString(cachedPage, StandardCharsets.UTF_8));
            return meta.path("title").asText("").trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String sanitizeFileStem(String raw) {
        return raw.replaceAll("[^A-Za-z0-9._-]+", "_");
    }

    /**
     * Load an OfficeQA CSV file ({@code uid,question,answer,source_docs,source_files[,difficulty]})
     * using an RFC-4180 compliant parser that handles quoted commas and embedded newlines.
     */
    public static List<OfficeQaItem> loadCsv(Path csvPath) throws IOException {
        String raw = Files.readString(csvPath, StandardCharsets.UTF_8);
        List<List<String>> rows = parseRfc4180Csv(raw);
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<String, Integer> col = new LinkedHashMap<>();
        List<String> header = rows.get(0);
        for (int i = 0; i < header.size(); i++) {
            col.put(header.get(i).trim().toLowerCase(Locale.ROOT), i);
        }
        int uidIdx = col.getOrDefault("uid", 0);
        int qIdx = col.getOrDefault("question", 1);
        int aIdx = col.getOrDefault("answer", 2);
        int docsIdx = col.getOrDefault("source_docs", 3);
        int filesIdx = col.getOrDefault("source_files", 4);
        int diffIdx = col.getOrDefault("difficulty", -1);

        List<OfficeQaItem> items = new ArrayList<>();
        for (int r = 1; r < rows.size(); r++) {
            List<String> row = rows.get(r);
            if (row.isEmpty() || (row.size() == 1 && row.get(0).isBlank())) continue;
            String uid = getCell(row, uidIdx, "oqa-" + r);
            String question = getCell(row, qIdx, "");
            String answer = getCell(row, aIdx, "");
            String sourceDocs = getCell(row, docsIdx, "");
            String rawFiles = getCell(row, filesIdx, "");
            List<String> sourceFiles = new ArrayList<>();
            for (String f : rawFiles.split("[;,]")) {
                String trimmed = f.trim();
                if (!trimmed.isEmpty()) {
                    sourceFiles.add(trimmed);
                }
            }
            String difficulty = diffIdx >= 0 ? getCell(row, diffIdx, "hard") : "hard";
            if (!question.isBlank() && !answer.isBlank()) {
                items.add(new OfficeQaItem(uid, question, answer, sourceDocs, List.copyOf(sourceFiles), difficulty));
            }
        }
        return items;
    }

    /** Run an A/B comparison across arms on OfficeQA items and write JSON + Markdown reports. */
    public static BenchmarkComparisonReport.ComparisonDocument run(
            List<OfficeQaItem> items,
            Map<String, OfficeQaArm> arms,
            String baselineArm,
            Path outputDir,
            String jobPrefix) throws IOException {
        List<BenchmarkComparisonReport.ArmReport> reports = new ArrayList<>();
        for (Map.Entry<String, OfficeQaArm> entry : arms.entrySet()) {
            String armName = entry.getKey();
            OfficeQaArm arm = entry.getValue();
            Map<String, Double> perCase = new LinkedHashMap<>();
            List<Double> latencies = new ArrayList<>();
            int errors = 0;
            int pass0 = 0;
            int pass1 = 0;
            int pass5 = 0;
            int easyTotal = 0;
            int easyPass1 = 0;
            int hardTotal = 0;
            int hardPass1 = 0;

            int idx = 0;
            for (OfficeQaItem item : items) {
                idx++;
                ArmResponse resp = arm.answer(item);
                boolean hadError = resp.error() != null && !resp.error().isBlank();
                latencies.add(resp.latencyMs());
                if (hadError) {
                    errors++;
                    perCase.put(item.uid(), 0.0);
                    System.err.printf(Locale.ROOT, "[officeqa] %s/%s (%d/%d): ERROR %s (%.1fs)%n",
                            armName, item.uid(), idx, items.size(), resp.error(), resp.latencyMs() / 1000.0);
                    System.err.flush();
                    continue;
                }
                OfficeQaScorer.ScoreResult s0 = OfficeQaScorer.scoreDetailed(item.answer(), resp.response(), 0.00);
                OfficeQaScorer.ScoreResult s1 = OfficeQaScorer.scoreDetailed(item.answer(), resp.response(), 0.01);
                OfficeQaScorer.ScoreResult s5 = OfficeQaScorer.scoreDetailed(item.answer(), resp.response(), 0.05);
                if (s0.correct()) pass0++;
                if (s1.correct()) pass1++;
                if (s5.correct()) pass5++;
                if ("easy".equalsIgnoreCase(item.difficulty())) {
                    easyTotal++;
                    if (s1.correct()) easyPass1++;
                } else {
                    hardTotal++;
                    if (s1.correct()) hardPass1++;
                }
                perCase.put(item.uid(), s1.score());
                System.err.printf(Locale.ROOT, "[officeqa] %s/%s (%d/%d): %s pred=%s gt=%s (%.1fs)%n",
                        armName, item.uid(), idx, items.size(),
                        s1.correct() ? "PASS" : "FAIL",
                        s1.extractedAnswer(), item.answer(), resp.latencyMs() / 1000.0);
                System.err.flush();
            }

            int n = Math.max(1, items.size());
            double acc0 = (double) pass0 / n;
            double acc1 = (double) pass1 / n;
            double acc5 = (double) pass5 / n;
            SymbolicGroundingMetrics.LatencySummary lat = SymbolicGroundingMetrics.summarizeLatency(latencies);

            Map<String, Double> metrics = new LinkedHashMap<>();
            metrics.put("Acc@1%", acc1);
            metrics.put("Acc@0%", acc0);
            metrics.put("Acc@5%", acc5);
            if (easyTotal > 0) metrics.put("Easy@1%", (double) easyPass1 / easyTotal);
            if (hardTotal > 0) metrics.put("Hard@1%", (double) hardPass1 / hardTotal);
            metrics.put("p50_ms", lat.p50Ms());
            metrics.put("p95_ms", lat.p95Ms());

            BenchmarkComparisonReport.ArmReport report = new BenchmarkComparisonReport.ArmReport(
                    armName, "officeqa", items.size(), errors, acc1, "Acc@1%", metrics, perCase);
            reports.add(report);

            if (outputDir != null) {
                String prefix = (jobPrefix == null || jobPrefix.isBlank()) ? "officeqa" : jobPrefix;
                BenchmarkComparisonReport.writeJson(report, outputDir.resolve(prefix + "-" + armName + ".json"));
            }
        }

        String base = (baselineArm != null && !baselineArm.isBlank()) ? baselineArm : reports.get(0).arm();
        BenchmarkComparisonReport.ComparisonDocument doc =
                BenchmarkComparisonReport.compare("officeqa", reports, base);
        if (outputDir != null) {
            String prefix = (jobPrefix == null || jobPrefix.isBlank()) ? "officeqa" : jobPrefix;
            BenchmarkComparisonReport.writeReports(
                    doc,
                    outputDir.resolve(prefix + "-compare.json"),
                    outputDir.resolve(prefix + "-compare.md"));
        }
        return doc;
    }

    /**
     * Build a live {@link OfficeQaArm} for {@code no-kb}, {@code rag}, or {@code oracle-docs}.
     */
    public static OfficeQaArm buildLiveArm(
            String armName,
            JudgeLlm generator,
            RetrievalBenchmarkRunner.RetrievalArm retrievalArm,
            Path corpusDir,
            int topK) {
        String lower = armName.toLowerCase(Locale.ROOT);
        int k = Math.max(1, topK);
        return item -> {
            long t0 = System.nanoTime();
            try {
                List<String> contextBlocks = new ArrayList<>();
                if (lower.equals("oracle-docs") && corpusDir != null) {
                    for (String fname : item.sourceFiles()) {
                        Path file = resolveCorpusFile(corpusDir, fname);
                        if (file != null && Files.isRegularFile(file)) {
                            String text = Files.readString(file, StandardCharsets.UTF_8);
                            if (text.length() > 200_000) {
                                text = text.substring(0, 200_000) + "\n...[truncated]";
                            }
                            contextBlocks.add("=== Document: " + fname + " ===\n" + text);
                        }
                    }
                } else if (lower.equals("rag") && retrievalArm != null) {
                    RetrievalBenchmarkRunner.RetrievalOutput ret = retrievalArm.retrieve(
                            new RetrievalBenchmarkRunner.QueryCase(item.uid(), item.question(), Set.of(), item.answer(), null),
                            k);
                    if (ret.passages() != null) {
                        contextBlocks.addAll(ret.passages());
                    }
                }

                StringBuilder prompt = new StringBuilder();
                if (lower.equals("kompile-kb-agent") || lower.equals("kb-agent")) {
                    prompt.append("You are an autonomous grounded financial knowledge-graph agent operating inside a crawled Kompile project workspace.\n")
                            .append("Retrieve ALL evidence exclusively via Kompile's knowledge_search, graph_search, and graph_aggregate tools ")
                            .append("(load them via ToolSearch if deferred). Do NOT grep or read raw corpus files on disk.\n")
                            .append("For counting, summing, averaging, min/max, or filtering across table rows, use graph_search (entity_type='TABLE') ")
                            .append("to discover the table's memberType and column keys, then call graph_aggregate (root_type, numeric_attribute, aggregation, optional filters and table_name) ")
                            .append("for exact deterministic computation, and cross-check units (thousands vs millions, accounting parentheses, restated figures) with knowledge_search.\n")
                            .append("End your final response with ONLY ONE single direct final answer inside XML tags:\n")
                            .append("<FINAL_ANSWER>answer</FINAL_ANSWER>\n")
                            .append("Match the exact units requested by the question (or the table's reported units if unspecified); do NOT include parenthetical unit conversions, extra prose, explanations, or multiple values inside <FINAL_ANSWER>.\n\n")
                            .append("Question: ").append(item.question());
                } else if (lower.equals("kompile-agent") || lower.equals("agent")) {
                    prompt.append("You are an autonomous grounded financial reasoning agent operating inside a Kompile project workspace.\n")
                            .append("Use Kompile's knowledge_search and graph_search tools (and read/grep/glob on the workspace or corpus if needed) ")
                            .append("to locate the exact figures and tables before answering. Verify every calculation carefully ")
                            .append("(units: thousands vs millions, accounting parentheses, restated figures).\n")
                            .append("End your final response with ONLY ONE single direct final answer inside XML tags:\n")
                            .append("<FINAL_ANSWER>answer</FINAL_ANSWER>\n")
                            .append("Match the exact units requested by the question (or the table's reported units if unspecified); do NOT include parenthetical unit conversions, extra prose, explanations, or multiple values inside <FINAL_ANSWER>.\n\n");
                    if (corpusDir != null) {
                        prompt.append("Corpus directory (for direct file lookup if needed): ")
                                .append(corpusDir.toAbsolutePath().normalize()).append("\n\n");
                    }
                    prompt.append("Question: ").append(item.question());
                } else {
                    prompt.append("You are answering a grounded financial/document reasoning question. ")
                            .append("Show brief step-by-step arithmetic if needed, pay careful attention to table units ")
                            .append("(thousands vs. millions), accounting parentheses for negative numbers, and revised/restated figures. ")
                            .append("End your response with ONLY ONE single direct final answer inside XML tags:\n")
                            .append("<FINAL_ANSWER>answer</FINAL_ANSWER>\n")
                            .append("Match the exact units requested by the question (or the table's reported units if unspecified); do NOT include parenthetical unit conversions, extra prose, explanations, or multiple values inside <FINAL_ANSWER>.\n\n");
                    if (!contextBlocks.isEmpty()) {
                        prompt.append("Reference Documents:\n")
                                .append(String.join("\n\n---\n\n", contextBlocks))
                                .append("\n\n");
                    }
                    prompt.append("Question: ").append(item.question());
                }

                String out = generator.complete(prompt.toString());
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new ArmResponse(out, ms, null);
            } catch (Exception e) {
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new ArmResponse("", ms, e.getMessage());
            }
        };
    }

    private static Path resolveCorpusFile(Path corpusDir, String fileName) {
        Path direct = corpusDir.resolve(fileName);
        if (Files.isRegularFile(direct)) return direct;
        Path nested = corpusDir.resolve("corpus").resolve(fileName);
        if (Files.isRegularFile(nested)) return nested;
        return direct;
    }

    private static String getCell(List<String> row, int idx, String fallback) {
        if (idx < 0 || idx >= row.size()) return fallback;
        String v = row.get(idx);
        return (v == null || v.isEmpty()) ? fallback : v;
    }

    /**
     * Parse WikiTableQuestions CSV files, which escape embedded quotes with backslashes ({@code \"})
     * inside quoted fields (e.g. {@code "5h 29' 10\""}), in addition to RFC-4180 doubled quotes.
     */
    static List<List<String>> parseWtqCsv(String content) {
        List<List<String>> rows = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        int len = content.length();

        for (int i = 0; i < len; i++) {
            char c = content.charAt(i);
            if (inQuotes) {
                if (c == '\\' && i + 1 < len && (content.charAt(i + 1) == '"' || content.charAt(i + 1) == '\\')) {
                    field.append(content.charAt(i + 1));
                    i++;
                } else if (c == '"') {
                    if (i + 1 < len && content.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(c);
                }
            } else {
                if (c == '"') {
                    inQuotes = true;
                } else if (c == ',') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                } else if (c == '\r') {
                    if (i + 1 < len && content.charAt(i + 1) == '\n') i++;
                    currentRow.add(field.toString());
                    field.setLength(0);
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                } else if (c == '\n') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                } else {
                    field.append(c);
                }
            }
        }
        if (field.length() > 0 || !currentRow.isEmpty()) {
            currentRow.add(field.toString());
            rows.add(currentRow);
        }
        return rows;
    }

    static List<List<String>> parseRfc4180Csv(String content) {
        List<List<String>> rows = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        int len = content.length();

        for (int i = 0; i < len; i++) {
            char c = content.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < len && content.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(c);
                }
            } else {
                if (c == '"') {
                    inQuotes = true;
                } else if (c == ',') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                } else if (c == '\r') {
                    if (i + 1 < len && content.charAt(i + 1) == '\n') i++;
                    currentRow.add(field.toString());
                    field.setLength(0);
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                } else if (c == '\n') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                } else {
                    field.append(c);
                }
            }
        }
        if (field.length() > 0 || !currentRow.isEmpty()) {
            currentRow.add(field.toString());
            rows.add(currentRow);
        }
        return rows;
    }
}
