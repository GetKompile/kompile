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

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Pure-Java 17 runner for the three public long-term AI agent memory benchmarks:
 * <ul>
 *   <li><b>LongMemEval</b> (ICLR 2025, {@code xiaowu0162/longmemeval-cleaned} — 500 questions across
 *       6 question types + abstention)</li>
 *   <li><b>LoCoMo</b> (ACL 2024, {@code snap-research/locomo/data/locomo10.json} — 10 multi-session
 *       conversations across 5 QA categories)</li>
 *   <li><b>BEAM</b> (ICLR 2026, {@code mohammadtavakoli78/BEAM} — {@code 100K}, {@code 500K},
 *       {@code 1M}, and {@code 10M} token tiers across 10 memory abilities)</li>
 * </ul>
 *
 * <p>Exercises Kompile's real memory stack ({@code MemoryTool} SQLite FTS5 BM25 in
 * {@code .kompile/memory/}, {@code SemanticMemoryTool}, and optional {@code knowledge_search} /
 * {@code graph_search}) through {@link KompileLocalMcpClient} and persistent {@code kompile acp}
 * sessions, with strict per-conversation project isolation so conversations never contaminate each
 * other or touch the user's global {@code ~/.kompile/memory/}.</p>
 */
public final class MemoryBenchmarkRunner {

    public static final String LONGMEMEVAL_S_URL =
            "https://huggingface.co/datasets/xiaowu0162/longmemeval-cleaned/resolve/main/longmemeval_s_cleaned.json";
    public static final String LONGMEMEVAL_ORACLE_URL =
            "https://huggingface.co/datasets/xiaowu0162/longmemeval-cleaned/resolve/main/longmemeval_oracle.json";
    public static final String LONGMEMEVAL_M_URL =
            "https://huggingface.co/datasets/xiaowu0162/longmemeval-cleaned/resolve/main/longmemeval_m_cleaned.json";
    public static final String LOCOMO_URL =
            "https://raw.githubusercontent.com/snap-research/locomo/main/data/locomo10.json";
    public static final String BEAM_REPO = "https://github.com/mohammadtavakoli78/BEAM.git";
    public static final String BEAM_COMMIT = "3e12035532eb85768f1a7cd779832b650c4b2ef9";

    public static final List<String> BEAM_ABILITIES = List.of(
            "abstention",
            "contradiction_resolution",
            "event_ordering",
            "information_extraction",
            "instruction_following",
            "knowledge_update",
            "multi_session_reasoning",
            "preference_following",
            "summarization",
            "temporal_reasoning");

    private static final Map<String, String> BEAM_REFERENCE_FIELDS = Map.of(
            "abstention", "ideal_response",
            "contradiction_resolution", "ideal_answer",
            "event_ordering", "answer",
            "information_extraction", "answer",
            "instruction_following", "expected_compliance",
            "knowledge_update", "answer",
            "multi_session_reasoning", "answer",
            "preference_following", "expected_compliance",
            "summarization", "ideal_summary",
            "temporal_reasoning", "answer");

    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final ObjectMapper JSONL_MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(30))
            .build();

    private static final Pattern LOCOMO_SESSION_KEY = Pattern.compile("^session_(\\d+)$");
    private static final Pattern LOCOMO_DIA_SESSION = Pattern.compile("(?i)D(\\d+):");
    private static final Pattern MEMORY_HEADER_FILE_RE = Pattern.compile("(?m)^##\\s+([^\\n]+?)\\s+\\(([^,)]+),\\s*([^)]+)\\)");
    private static final Pattern MEMORY_NAME_SESSION_RE = Pattern.compile("s(\\d{4})_([a-z0-9_-]+?)(?:_part\\d+)?(?:\\.md)?$");
    private static final Pattern BEAM_DATE_MONTH_RE = Pattern.compile(
            "(?i)(January|February|March|April|May|June|July|August|September|October|November|December)\\s+(\\d{1,2}),?\\s+(\\d{4})");
    private static final Pattern BEAM_DATE_ISO_RE = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})");

    private static final int SESSION_PART_MAX_CHARS = 4_200;
    private static final int SESSION_PART_OVERLAP_CHARS = 350;
    private static final int MAX_PROMPT_MEMORY_CHARS = 96_000;
    private static final int TIMELINE_MAX_CHARS = 18_000;
    private static final int DESCRIPTION_TOPIC_MAX_CHARS = 220;
    private static final String TIMELINE_FILE_NAME = "session_timeline.md";

    private MemoryBenchmarkRunner() {
    }

    public record Turn(String speaker, String text, String diaId) {
    }

    public record MemorySession(String sessionId, int index, String date, List<Turn> turns) {
        public String renderTranscript() {
            StringBuilder sb = new StringBuilder();
            sb.append("# Session ").append(index).append(" (").append(sessionId).append(")");
            if (date != null && !date.isBlank()) {
                sb.append(" — Date: ").append(date);
            }
            sb.append("\n\n");
            for (Turn t : turns) {
                if (t.diaId() != null && !t.diaId().isBlank()) {
                    sb.append('[').append(t.diaId()).append("] ");
                }
                sb.append(t.speaker()).append(": ").append(t.text()).append('\n');
            }
            return sb.toString();
        }
    }

    public record MemoryConversation(
            String conversationId,
            String benchmark,
            String tier,
            List<MemorySession> sessions,
            String questionDate) {
    }

    public record MemoryQuestion(
            String questionId,
            String conversationId,
            String benchmark,
            String category,
            int locomoCategory,
            String question,
            String answer,
            boolean abstention,
            Set<String> evidenceSessionIds,
            List<String> rubric,
            String questionDate) {
    }

    public record MemoryDataset(
            String benchmark,
            String tier,
            Map<String, MemoryConversation> conversations,
            List<MemoryQuestion> questions) {
    }

    public record CaseTrace(
            String questionId,
            String conversationId,
            String category,
            String question,
            String goldAnswer,
            String prediction,
            double primaryScore,
            double secondaryScore,
            double sessionRecall,
            double sessionMrr,
            double goldSessionCov,
            List<String> retrievedSessions,
            double latencyMs,
            String error) {
    }

    public record RunOptions(
            String benchmark,
            List<String> arms,
            String baselineArm,
            int topK,
            Path projectRoot,
            boolean reuseProjects,
            boolean crawlSessions,
            String kompileBin,
            Path runsDir,
            String jobName,
            int concurrency,
            boolean resume,
            int observerConcurrency) {
        public RunOptions(
                String benchmark,
                List<String> arms,
                String baselineArm,
                int topK,
                Path projectRoot,
                boolean reuseProjects,
                boolean crawlSessions,
                String kompileBin,
                Path runsDir,
                String jobName) {
            this(benchmark, arms, baselineArm, topK, projectRoot, reuseProjects, crawlSessions,
                    kompileBin, runsDir, jobName, 1, false, 4);
        }
    }

    // -------------------------------------------------------------------------
    // 1. Dataset Downloaders & Pure-Java Loaders
    // -------------------------------------------------------------------------

    public static void ensureLongMemEvalDownloaded(Path destJson, String split) throws IOException {
        if (Files.isRegularFile(destJson) && Files.size(destJson) > 10_000) {
            return;
        }
        String s = split == null ? "s" : split.trim().toLowerCase(Locale.ROOT);
        String url = switch (s) {
            case "oracle" -> LONGMEMEVAL_ORACLE_URL;
            case "m", "m_cleaned", "medium" -> LONGMEMEVAL_M_URL;
            default -> LONGMEMEVAL_S_URL;
        };
        downloadFile(url, destJson);
    }

    public static void ensureLoCoMoDownloaded(Path destJson) throws IOException {
        if (Files.isRegularFile(destJson) && Files.size(destJson) > 10_000) {
            return;
        }
        downloadFile(LOCOMO_URL, destJson);
    }

    /**
     * Performs a sparse shallow git checkout of {@code mohammadtavakoli78/BEAM} fetching ONLY the
     * two allowed files per conversation ({@code chat.json} and
     * {@code probing_questions/probing_questions.json}) for the requested tier ({@code 100K},
     * {@code 500K}, {@code 1M}, or {@code 10M}), preventing any answer-scaffolding files from ever
     * landing on disk.
     */
    public static void ensureBeamTierDownloaded(Path beamRoot, String tier) throws IOException {
        String normalizedTier = normalizeBeamTier(tier);
        Path tierDir = beamRoot.resolve("chats").resolve(normalizedTier);
        if (Files.isDirectory(tierDir)) {
            try (Stream<Path> s = Files.list(tierDir)) {
                if (s.anyMatch(p -> Files.isDirectory(p) && Files.isRegularFile(p.resolve("chat.json")))) {
                    return;
                }
            }
        }
        Files.createDirectories(beamRoot);
        if (!Files.isDirectory(beamRoot.resolve(".git"))) {
            runGit(beamRoot, "init", "-q");
            runGit(beamRoot, "remote", "add", "origin", BEAM_REPO);
            runGit(beamRoot, "sparse-checkout", "init", "--no-cone");
        }
        // Add requested tier patterns (preserving any previously checked-out tiers).
        Set<String> patterns = new LinkedHashSet<>();
        Path sparseFile = beamRoot.resolve(".git/info/sparse-checkout");
        if (Files.isRegularFile(sparseFile)) {
            for (String line : Files.readAllLines(sparseFile, StandardCharsets.UTF_8)) {
                if (!line.isBlank()) {
                    patterns.add(line.trim());
                }
            }
        }
        patterns.add("/chats/" + normalizedTier + "/*/chat.json");
        patterns.add("/chats/" + normalizedTier + "/*/probing_questions/probing_questions.json");
        List<String> setCmd = new ArrayList<>();
        setCmd.add("sparse-checkout");
        setCmd.add("set");
        setCmd.add("--no-cone");
        setCmd.addAll(patterns);
        runGit(beamRoot, setCmd.toArray(String[]::new));
        runGit(beamRoot, "fetch", "--depth", "1", "--filter=blob:none", "origin", BEAM_COMMIT);
        runGit(beamRoot, "checkout", "-q", "FETCH_HEAD");
    }

    /**
     * Streaming loader for LongMemEval ({@code longmemeval_s_cleaned.json}, {@code longmemeval_oracle.json},
     * or {@code longmemeval_m_cleaned.json}). Stratifies deterministically across all 6 official
     * question types plus {@code _abs} abstention when {@code limit > 0}.
     */
    public static MemoryDataset loadLongMemEval(Path jsonPath, String split, int limit) throws IOException {
        // First pass: lightweight scan to stratify question indices by category (avoids holding all 500
        // multi-hundred-KB haystacks in memory simultaneously).
        List<String> allCategories = new ArrayList<>();
        JsonFactory jf = MAPPER.getFactory();
        try (InputStream is = Files.newInputStream(jsonPath);
             JsonParser p = jf.createParser(is)) {
            if (p.nextToken() != JsonToken.START_ARRAY) {
                throw new IOException("Expected JSON array in " + jsonPath);
            }
            while (p.nextToken() == JsonToken.START_OBJECT) {
                String qid = "";
                String qtype = "unknown";
                while (p.nextToken() != JsonToken.END_OBJECT) {
                    String field = p.currentName();
                    p.nextToken();
                    if ("question_id".equals(field)) {
                        qid = p.getValueAsString("");
                    } else if ("question_type".equals(field)) {
                        qtype = p.getValueAsString("unknown");
                    } else {
                        p.skipChildren();
                    }
                }
                boolean abs = qid.endsWith("_abs") || qid.contains("_abs");
                allCategories.add(abs ? "abstention" : qtype);
            }
        }

        Set<Integer> selectedIndices = selectStratifiedIndices(allCategories, limit);
        Map<String, MemoryConversation> conversations = new LinkedHashMap<>();
        List<MemoryQuestion> questions = new ArrayList<>();

        try (InputStream is = Files.newInputStream(jsonPath);
             JsonParser p = jf.createParser(is)) {
            p.nextToken(); // START_ARRAY
            int idx = 0;
            while (p.nextToken() == JsonToken.START_OBJECT) {
                if (!selectedIndices.contains(idx)) {
                    p.skipChildren();
                    idx++;
                    continue;
                }
                JsonNode node = MAPPER.readTree(p);
                idx++;
                String qid = node.path("question_id").asText("lme-" + idx);
                String qtype = node.path("question_type").asText("single-session-user");
                boolean abs = qid.endsWith("_abs") || qid.contains("_abs");
                String questionText = node.path("question").asText("");
                String answerText = node.path("answer").asText("");
                String questionDate = node.path("question_date").asText("");

                Set<String> answerSessionIds = new LinkedHashSet<>();
                JsonNode ansIdsNode = node.path("answer_session_ids");
                if (ansIdsNode.isArray()) {
                    for (JsonNode n : ansIdsNode) {
                        String id = n.asText("").trim();
                        if (!id.isEmpty()) {
                            answerSessionIds.add(id);
                        }
                    }
                }

                JsonNode haySessions = node.path("haystack_sessions");
                JsonNode hayDates = node.path("haystack_dates");
                JsonNode hayIds = node.path("haystack_session_ids");
                List<MemorySession> sessions = new ArrayList<>();
                if (haySessions.isArray()) {
                    for (int s = 0; s < haySessions.size(); s++) {
                        String sid = (hayIds.isArray() && s < hayIds.size())
                                ? hayIds.get(s).asText("session_" + (s + 1))
                                : "session_" + (s + 1);
                        String sdate = (hayDates.isArray() && s < hayDates.size())
                                ? hayDates.get(s).asText("")
                                : "";
                        List<Turn> turns = new ArrayList<>();
                        JsonNode sessNode = haySessions.get(s);
                        if (sessNode.isArray()) {
                            for (JsonNode t : sessNode) {
                                String role = t.path("role").asText("user");
                                String content = t.path("content").asText("");
                                if (!content.isBlank()) {
                                    turns.add(new Turn(role, content, null));
                                }
                            }
                        }
                        if (!turns.isEmpty()) {
                            sessions.add(new MemorySession(sid, s + 1, sdate, turns));
                        }
                    }
                }

                String convId = "lme-" + qid;
                conversations.put(convId, new MemoryConversation(convId, "longmemeval", split == null ? "s" : split,
                        sessions, questionDate));
                questions.add(new MemoryQuestion(
                        qid, convId, "longmemeval", qtype, 0, questionText, answerText, abs,
                        answerSessionIds, List.of(), questionDate));
            }
        }
        return new MemoryDataset("longmemeval", split == null ? "s" : split, conversations, questions);
    }

    /**
     * Loads LoCoMo ({@code locomo10.json}, 10 conversations across 5 official QA categories).
     * Stratifies across all 5 categories and conversations when {@code limit > 0}.
     */
    public static MemoryDataset loadLoCoMo(Path jsonPath, int limit, int convLimit) throws IOException {
        JsonNode root = MAPPER.readTree(jsonPath.toFile());
        if (!root.isArray()) {
            throw new IOException("Expected JSON array in " + jsonPath);
        }
        Map<String, MemoryConversation> allConversations = new LinkedHashMap<>();
        List<MemoryQuestion> allQuestions = new ArrayList<>();

        int convCount = 0;
        for (JsonNode entry : root) {
            if (convLimit > 0 && convCount >= convLimit) {
                break;
            }
            convCount++;
            String sampleId = entry.path("sample_id").asText("locomo-" + convCount);
            JsonNode convNode = entry.path("conversation");
            TreeMap<Integer, JsonNode> orderedSessions = new TreeMap<>();
            convNode.fieldNames().forEachRemaining(name -> {
                Matcher m = LOCOMO_SESSION_KEY.matcher(name);
                if (m.matches() && convNode.get(name).isArray()) {
                    orderedSessions.put(Integer.parseInt(m.group(1)), convNode.get(name));
                }
            });

            List<MemorySession> sessions = new ArrayList<>();
            String lastDate = "";
            for (Map.Entry<Integer, JsonNode> se : orderedSessions.entrySet()) {
                int sNum = se.getKey();
                String sid = "session_" + sNum;
                String sDate = convNode.path("session_" + sNum + "_date_time").asText("");
                if (!sDate.isBlank()) {
                    lastDate = sDate;
                }
                List<Turn> turns = new ArrayList<>();
                for (JsonNode t : se.getValue()) {
                    String speaker = t.path("speaker").asText("Speaker");
                    String text = t.path("text").asText("");
                    String blip = t.path("blip_caption").asText("");
                    if (!blip.isBlank()) {
                        text = text + " [Shared image: " + blip + "]";
                    }
                    String diaId = t.path("dia_id").asText("");
                    if (!text.isBlank()) {
                        turns.add(new Turn(speaker, text, diaId));
                    }
                }
                if (!turns.isEmpty()) {
                    sessions.add(new MemorySession(sid, sNum, sDate, turns));
                }
            }
            allConversations.put(sampleId, new MemoryConversation(sampleId, "locomo", "locomo10", sessions, lastDate));

            JsonNode qaNode = entry.path("qa");
            if (qaNode.isArray()) {
                int qIdx = 0;
                for (JsonNode q : qaNode) {
                    qIdx++;
                    int cat = q.path("category").asInt(4);
                    String catName = switch (cat) {
                        case 1 -> "cat1_multihop";
                        case 2 -> "cat2_temporal";
                        case 3 -> "cat3_open_domain";
                        case 4 -> "cat4_single_hop";
                        case 5 -> "cat5_adversarial";
                        default -> "cat" + cat;
                    };
                    String questionText = q.path("question").asText("");
                    String answerText = q.hasNonNull("answer")
                            ? q.path("answer").asText("")
                            : q.path("adversarial_answer").asText("");
                    Set<String> evSessions = new LinkedHashSet<>();
                    JsonNode evNode = q.path("evidence");
                    if (evNode.isArray()) {
                        for (JsonNode e : evNode) {
                            Matcher m = LOCOMO_DIA_SESSION.matcher(e.asText(""));
                            while (m.find()) {
                                evSessions.add("session_" + m.group(1));
                            }
                        }
                    }
                    String qid = sampleId + "-q" + qIdx + "-c" + cat;
                    allQuestions.add(new MemoryQuestion(
                            qid, sampleId, "locomo", catName, cat, questionText, answerText, cat == 5,
                            evSessions, List.of(), lastDate));
                }
            }
        }

        List<String> cats = allQuestions.stream().map(MemoryQuestion::category).toList();
        Set<Integer> selected = selectStratifiedIndices(cats, limit);
        List<MemoryQuestion> filtered = new ArrayList<>(selected.size());
        Map<String, MemoryConversation> usedConvs = new LinkedHashMap<>();
        for (int i = 0; i < allQuestions.size(); i++) {
            if (selected.contains(i)) {
                MemoryQuestion mq = allQuestions.get(i);
                filtered.add(mq);
                usedConvs.put(mq.conversationId(), allConversations.get(mq.conversationId()));
            }
        }
        return new MemoryDataset("locomo", "locomo10", usedConvs, filtered);
    }

    /**
     * Loads BEAM ({@code 100K}, {@code 500K}, {@code 1M}, or {@code 10M}) using the strict 2-file
     * allowlist ({@code chat.json} and {@code probing_questions/probing_questions.json}).
     */
    public static MemoryDataset loadBeam(Path beamRoot, String tier, int limit, int convLimit) throws IOException {
        String normalizedTier = normalizeBeamTier(tier);
        Path tierDir = beamRoot.resolve("chats").resolve(normalizedTier);
        if (!Files.isDirectory(tierDir)) {
            throw new IOException("BEAM tier directory not found: " + tierDir);
        }
        List<String> chatIds = new ArrayList<>();
        try (Stream<Path> s = Files.list(tierDir)) {
            s.filter(Files::isDirectory)
                    .map(p -> p.getFileName().toString())
                    .filter(name -> Files.isRegularFile(tierDir.resolve(name).resolve("chat.json")))
                    .sorted(Comparator.comparingInt(MemoryBenchmarkRunner::parseIntOrMax))
                    .forEach(chatIds::add);
        }
        if (convLimit > 0 && chatIds.size() > convLimit) {
            chatIds = new ArrayList<>(chatIds.subList(0, convLimit));
        }

        Map<String, MemoryConversation> conversations = new LinkedHashMap<>();
        List<MemoryQuestion> allQuestions = new ArrayList<>();

        for (String chatId : chatIds) {
            Path convDir = tierDir.resolve(chatId);
            Path chatFile = convDir.resolve("chat.json");
            Path questionsFile = convDir.resolve("probing_questions").resolve("probing_questions.json");
            if (!Files.isRegularFile(chatFile) || !Files.isRegularFile(questionsFile)) {
                continue;
            }
            String convId = normalizedTier + "_" + chatId;
            List<MemorySession> sessions = parseBeamChat(chatFile);
            Map<String, String> turnIdToBatch = new HashMap<>();
            for (MemorySession s : sessions) {
                for (Turn t : s.turns()) {
                    if (t.diaId() != null && t.diaId().startsWith("T")) {
                        turnIdToBatch.put(t.diaId().substring(1), s.sessionId());
                    }
                }
            }
            String questionDate = deriveBeamQuestionDate(sessions);
            conversations.put(convId, new MemoryConversation(convId, "beam-" + normalizedTier.toLowerCase(Locale.ROOT),
                    normalizedTier, sessions, questionDate));

            JsonNode qRoot = MAPPER.readTree(questionsFile.toFile());
            for (String ability : BEAM_ABILITIES) {
                JsonNode arr = qRoot.path(ability);
                if (!arr.isArray()) {
                    continue;
                }
                String refField = BEAM_REFERENCE_FIELDS.getOrDefault(ability, "answer");
                for (int i = 0; i < arr.size(); i++) {
                    JsonNode item = arr.get(i);
                    String qText = item.path("question").asText("");
                    String refAns = item.path(refField).asText("");
                    List<String> rubric = new ArrayList<>();
                    JsonNode rNode = item.path("rubric");
                    if (rNode.isArray()) {
                        for (JsonNode r : rNode) {
                            String txt = r.asText("").trim();
                            if (!txt.isEmpty()) {
                                rubric.add(txt);
                            }
                        }
                    }
                    Set<String> evidenceIds = new LinkedHashSet<>();
                    collectBeamSourceChatIds(item.path("source_chat_ids"), turnIdToBatch, evidenceIds);
                    String qid = convId + "-" + ability + "-" + i;
                    allQuestions.add(new MemoryQuestion(
                            qid, convId, "beam-" + normalizedTier.toLowerCase(Locale.ROOT),
                            ability, 0, qText, refAns, "abstention".equals(ability),
                            evidenceIds, rubric, questionDate));
                }
            }
        }

        List<String> cats = allQuestions.stream().map(MemoryQuestion::category).toList();
        Set<Integer> selected = selectStratifiedIndices(cats, limit);
        List<MemoryQuestion> filtered = new ArrayList<>(selected.size());
        Map<String, MemoryConversation> usedConvs = new LinkedHashMap<>();
        for (int i = 0; i < allQuestions.size(); i++) {
            if (selected.contains(i)) {
                MemoryQuestion mq = allQuestions.get(i);
                filtered.add(mq);
                usedConvs.put(mq.conversationId(), conversations.get(mq.conversationId()));
            }
        }
        return new MemoryDataset("beam-" + normalizedTier.toLowerCase(Locale.ROOT), normalizedTier, usedConvs, filtered);
    }

    /**
     * Parses both standard BEAM ({@code [batch, ...]}) and 10M chained-plan
     * ({@code [{"plan-1": [batch, ...]}, ...]}) {@code chat.json} structures cleanly via streaming.
     */
    static List<MemorySession> parseBeamChat(Path chatFile) throws IOException {
        JsonNode root = MAPPER.readTree(chatFile.toFile());
        List<JsonNode> batches = new ArrayList<>();
        if (root.isArray() && !root.isEmpty()) {
            JsonNode first = root.get(0);
            if (first.isObject() && !first.has("turns")) {
                // 10M chained-plan nesting: [{"plan-1": [...batches]}, ...]
                for (JsonNode planObj : root) {
                    planObj.fields().forEachRemaining(e -> {
                        if (e.getValue().isArray()) {
                            e.getValue().forEach(batches::add);
                        }
                    });
                }
            } else {
                root.forEach(batches::add);
            }
        }
        List<MemorySession> sessions = new ArrayList<>(batches.size());
        for (int b = 0; b < batches.size(); b++) {
            JsonNode batch = batches.get(b);
            String anchor = extractBeamAnchor(batch);
            List<Turn> turns = new ArrayList<>();
            JsonNode turnsNode = batch.path("turns");
            if (turnsNode.isArray()) {
                for (JsonNode turnGroup : turnsNode) {
                    if (turnGroup.isArray()) {
                        for (JsonNode msg : turnGroup) {
                            addBeamTurn(turns, msg);
                        }
                    } else if (turnGroup.isObject()) {
                        addBeamTurn(turns, turnGroup);
                    }
                }
            }
            if (!turns.isEmpty()) {
                sessions.add(new MemorySession("batch_" + (b + 1), b + 1, anchor, turns));
            }
        }
        return sessions;
    }

    private static void collectBeamSourceChatIds(
            JsonNode srcNode, Map<String, String> turnIdToBatch, Set<String> out) {
        if (srcNode == null || srcNode.isMissingNode() || srcNode.isNull()) {
            return;
        }
        if (srcNode.isArray()) {
            for (JsonNode child : srcNode) {
                collectBeamSourceChatIds(child, turnIdToBatch, out);
            }
        } else if (srcNode.isObject()) {
            srcNode.fields().forEachRemaining(e -> collectBeamSourceChatIds(e.getValue(), turnIdToBatch, out));
        } else {
            String raw = srcNode.asText("").trim();
            if (!raw.isEmpty()) {
                out.add(turnIdToBatch.getOrDefault(raw, "batch_" + raw));
            }
        }
    }

    private static void addBeamTurn(List<Turn> turns, JsonNode msg) {
        String role = msg.path("role").asText("user");
        String content = stripBeamIndexMarker(msg.path("content").asText(""));
        if (!content.isBlank()) {
            String id = msg.hasNonNull("id") ? "T" + msg.path("id").asText().trim() : null;
            turns.add(new Turn(role, content, id));
        }
    }

    private static String extractBeamAnchor(JsonNode batch) {
        JsonNode turnsNode = batch.path("turns");
        if (turnsNode.isArray()) {
            for (JsonNode turnGroup : turnsNode) {
                if (turnGroup.isArray()) {
                    for (JsonNode msg : turnGroup) {
                        String ta = msg.path("time_anchor").asText("");
                        if (!ta.isBlank() && !"null".equalsIgnoreCase(ta)) {
                            return ta.trim();
                        }
                    }
                } else if (turnGroup.isObject()) {
                    String ta = turnGroup.path("time_anchor").asText("");
                    if (!ta.isBlank() && !"null".equalsIgnoreCase(ta)) {
                        return ta.trim();
                    }
                }
            }
        }
        String top = batch.path("time_anchor").asText("");
        return (!top.isBlank() && !"null".equalsIgnoreCase(top)) ? top.trim() : "";
    }

    /** Strips BEAM's terminal generator bookkeeping marker (e.g. {@code " ->-> 1,1"}). */
    public static String stripBeamIndexMarker(String content) {
        if (content == null) {
            return "";
        }
        int idx = content.lastIndexOf("->->");
        if (idx >= 0 && content.length() - idx <= 24) {
            return content.substring(0, idx).trim();
        }
        return content.trim();
    }

    private static String deriveBeamQuestionDate(List<MemorySession> sessions) {
        for (int i = sessions.size() - 1; i >= 0; i--) {
            String d = sessions.get(i).date();
            if (d == null || d.isBlank()) {
                continue;
            }
            Matcher iso = BEAM_DATE_ISO_RE.matcher(d);
            if (iso.find()) {
                try {
                    return LocalDate.parse(iso.group(1)).plusDays(1).toString();
                } catch (Exception ignored) {
                }
            }
            Matcher month = BEAM_DATE_MONTH_RE.matcher(d);
            if (month.find()) {
                try {
                    String clean = capitalize(month.group(1)) + " " + month.group(2) + ", " + month.group(3);
                    LocalDate parsed = LocalDate.parse(clean, DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.ENGLISH));
                    return parsed.plusDays(1).toString();
                } catch (Exception ignored) {
                }
            }
            return d;
        }
        return "";
    }

    // -------------------------------------------------------------------------
    // 2. Kompile Memory Project Materialization (Real .kompile/memory/ + FTS5)
    // -------------------------------------------------------------------------

    /**
     * Materializes a conversation's dated sessions directly into an isolated Kompile project's
     * {@code .kompile/memory/} directory with typed YAML frontmatter, chronological file
     * timestamps, and {@code MEMORY.md} index — ready for Kompile's real {@code MemoryTool}
     * (SQLite FTS5 BM25) and {@code SemanticMemoryEngine}.
     */
    public static Path materializeKompileMemoryProject(
            Path projectRoot, MemoryConversation conv, boolean reuseExisting, boolean writeSessionDocs)
            throws IOException {
        Path convDir = projectRoot.resolve("conv-" + sanitizeFilePart(conv.conversationId()));
        Path memDir = convDir.resolve(".kompile").resolve("memory");
        Path marker = convDir.resolve(".memory-ingested-v3.ok");
        if (reuseExisting && Files.isRegularFile(marker) && Files.isDirectory(memDir)) {
            return convDir;
        }
        Files.createDirectories(memDir);
        KompileLocalMcpClient.ensureIsolatedProjectBoundary(convDir);
        Path sessionsDir = convDir.resolve("sessions");
        if (writeSessionDocs) {
            Files.createDirectories(sessionsDir);
        }

        StringBuilder indexMd = new StringBuilder("# Kompile Memory Index\n\n");
        long baseEpochMs = Instant.parse("2025-01-01T00:00:00Z").toEpochMilli();
        int seq = 0;

        for (MemorySession session : conv.sessions()) {
            String fullTranscript = session.renderTranscript();
            if (writeSessionDocs) {
                String docName = String.format(Locale.ROOT, "s%04d_%s.md",
                        session.index(), sanitizeFilePart(session.sessionId()));
                Files.writeString(sessionsDir.resolve(docName), fullTranscript, StandardCharsets.UTF_8);
            }

            List<String> parts = splitSessionPreservingHeader(session, SESSION_PART_MAX_CHARS, SESSION_PART_OVERLAP_CHARS);
            for (int p = 0; p < parts.size(); p++) {
                seq++;
                String partSuffix = parts.size() > 1 ? String.format(Locale.ROOT, "_part%02d", p + 1) : "";
                String baseName = String.format(Locale.ROOT, "s%04d_%s%s",
                        session.index(), sanitizeFilePart(session.sessionId()), partSuffix);
                String fileName = baseName + ".md";
                String dateLabel = (session.date() == null || session.date().isBlank())
                        ? ("Session " + session.index())
                        : session.date();
                String topicSnippet = summarizeChunkForDescription(parts.get(p), DESCRIPTION_TOPIC_MAX_CHARS);
                String desc = "Session " + session.index() + " (" + session.sessionId() + ") on " + dateLabel
                        + (parts.size() > 1 ? " [part " + (p + 1) + "/" + parts.size() + "]" : "")
                        + (topicSnippet.isEmpty() ? "" : " — " + topicSnippet);
                String body = "---\n"
                        + "name: \"" + escapeYaml(baseName) + "\"\n"
                        + "description: \"" + escapeYaml(desc) + "\"\n"
                        + "type: reference\n"
                        + "status: active\n"
                        + "tags: [conversation, session, \"" + escapeYaml(session.sessionId()) + "\"]\n"
                        + "---\n\n"
                        + parts.get(p) + "\n";

                Path memFile = memDir.resolve(fileName);
                writeUtf8Safe(memFile, body);
                Files.setLastModifiedTime(memFile, FileTime.fromMillis(baseEpochMs + seq * 60_000L));
                indexMd.append("- [").append(baseName).append("](").append(fileName)
                        .append(") — [reference] ").append(desc).append('\n');
            }
        }

        // Write lossless chronological user-turn timeline shards (Kompile memoryType=user) so FTS5
        // can retrieve 100% of topic-relevant user turns in order without assistant essay dilution.
        List<String> userEntries = extractChronologicalUserEntries(conv, 280);
        List<String> userShards = packTimelineShards(userEntries, 3_800);
        for (int u = 0; u < userShards.size(); u++) {
            String shardBase = String.format(Locale.ROOT, "u%04d_timeline", u + 1);
            String shardFileName = shardBase + ".md";
            String shardTopic = summarizeChunkForDescription(userShards.get(u), DESCRIPTION_TOPIC_MAX_CHARS);
            String shardDesc = "Chronological user-turn timeline shard " + (u + 1) + "/" + userShards.size()
                    + (shardTopic.isEmpty() ? "" : " — " + shardTopic);
            String shardDoc = "---\n"
                    + "name: \"" + shardBase + "\"\n"
                    + "description: \"" + escapeYaml(shardDesc) + "\"\n"
                    + "type: user\n"
                    + "status: active\n"
                    + "tags: [conversation, timeline, user_turns]\n"
                    + "---\n\n"
                    + "# User-Turn Timeline Shard " + (u + 1) + "/" + userShards.size() + "\n\n"
                    + userShards.get(u) + "\n";
            Path shardFile = memDir.resolve(shardFileName);
            writeUtf8Safe(shardFile, shardDoc);
            Files.setLastModifiedTime(shardFile, FileTime.fromMillis(baseEpochMs + (seq + u + 1L) * 60_000L));
        }

        // Write compact start-to-finish chronological overview (Kompile memoryType=project).
        String timelineBody = buildChronologicalTimeline(conv, TIMELINE_MAX_CHARS);
        String timelineDoc = "---\n"
                + "name: \"session_timeline\"\n"
                + "description: \"Chronological timeline of all " + conv.sessions().size()
                + " conversation sessions and key user topics from start to finish\"\n"
                + "type: project\n"
                + "status: active\n"
                + "tags: [conversation, timeline, chronology, overview]\n"
                + "---\n\n"
                + timelineBody + "\n";
        Path timelineFile = memDir.resolve(TIMELINE_FILE_NAME);
        writeUtf8Safe(timelineFile, timelineDoc);
        Files.setLastModifiedTime(timelineFile, FileTime.fromMillis(baseEpochMs + (seq + userShards.size() + 2L) * 60_000L));
        indexMd.insert(indexMd.indexOf("\n\n") + 2,
                "- [session_timeline](" + TIMELINE_FILE_NAME
                        + ") — [project] Chronological timeline of all " + conv.sessions().size()
                        + " sessions from start to finish (" + userShards.size() + " lossless user-turn shards)\n");

        writeUtf8Safe(memDir.resolve("MEMORY.md"), indexMd.toString());
        writeUtf8Safe(marker, "v3 sessions=" + conv.sessions().size()
                + " files=" + seq + " userShards=" + userShards.size() + "\n");
        return convDir;
    }

    /**
     * Extracts a compact single-line topic summary from a memory chunk for its YAML
     * {@code description} field (which Kompile SQLite FTS5 weights 5x higher than body text).
     * Prefers user/human speaker turns over verbose assistant essays.
     */
    static String summarizeChunkForDescription(String chunkText, int maxChars) {
        if (chunkText == null || chunkText.isBlank() || maxChars <= 0) {
            return "";
        }
        List<String> preferred = new ArrayList<>();
        List<String> fallback = new ArrayList<>();
        for (String rawLine : chunkText.split("\n")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            // Strip optional [diaId] prefix
            String clean = line.replaceFirst("^\\[[^\\]]+\\]\\s*", "");
            int colon = clean.indexOf(':');
            boolean isAssistant = false;
            String text = clean;
            if (colon > 0 && colon <= 24) {
                String speaker = clean.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                isAssistant = speaker.equals("assistant") || speaker.equals("system");
                text = clean.substring(colon + 1).trim();
            }
            text = text.replaceAll("\\s+", " ").trim();
            if (text.length() < 8) {
                continue;
            }
            if (text.length() > 110) {
                text = safePrefix(text, 107).trim() + "...";
            }
            if (!isAssistant) {
                preferred.add(text);
                if (preferred.size() >= 3) {
                    break;
                }
            } else if (fallback.size() < 2) {
                fallback.add(text);
            }
        }
        List<String> chosen = preferred.isEmpty() ? fallback : preferred;
        if (chosen.isEmpty()) {
            return "";
        }
        String joined = String.join(" | ", chosen);
        return joined.length() <= maxChars ? joined : safePrefix(joined, maxChars - 3).trim() + "...";
    }

    static List<String> extractChronologicalUserEntries(MemoryConversation conv, int perTurnMaxChars) {
        List<String> entries = new ArrayList<>();
        for (MemorySession s : conv.sessions()) {
            String dateTag = (s.date() == null || s.date().isBlank()) ? ("S" + s.index()) : s.date();
            List<Turn> turns = s.turns();
            boolean addedForSession = false;
            for (Turn t : turns) {
                String sp = t.speaker() == null ? "user" : t.speaker().trim();
                if (sp.equalsIgnoreCase("assistant") || sp.equalsIgnoreCase("system")) {
                    continue;
                }
                String text = t.text() == null ? "" : t.text().replaceAll("\\s+", " ").trim();
                if (text.isEmpty()) {
                    continue;
                }
                if (text.length() > perTurnMaxChars) {
                    text = safePrefix(text, perTurnMaxChars - 3).trim() + "...";
                }
                String idPart = (t.diaId() != null && !t.diaId().isBlank()) ? (" " + t.diaId()) : "";
                entries.add("- [S" + s.index() + " | " + dateTag + idPart + "] " + sp + ": " + text);
                addedForSession = true;
            }
            if (!addedForSession && !turns.isEmpty()) {
                Turn first = turns.get(0);
                String text = first.text() == null ? "" : first.text().replaceAll("\\s+", " ").trim();
                if (text.length() > perTurnMaxChars) {
                    text = safePrefix(text, perTurnMaxChars - 3).trim() + "...";
                }
                entries.add("- [S" + s.index() + " | " + dateTag + "] " + first.speaker() + ": " + text);
            }
        }
        return entries;
    }

    static List<String> packTimelineShards(List<String> entries, int maxShardChars) {
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        List<String> shards = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String line : entries) {
            if (cur.length() + line.length() + 1 > maxShardChars && cur.length() > 0) {
                shards.add(cur.toString().trim());
                cur = new StringBuilder();
            }
            cur.append(line).append('\n');
        }
        if (cur.length() > 0) {
            shards.add(cur.toString().trim());
        }
        return shards;
    }

    /**
     * Deterministically constructs a compact chronological timeline of user/human turns across all
     * sessions at $0 ingest cost. Fits verbatim when under {@code maxChars}, or evenly stride-samples
     * across the full start-to-finish conversation span for very long (500K-10M) histories.
     */
    static String buildChronologicalTimeline(MemoryConversation conv, int maxChars) {
        StringBuilder header = new StringBuilder();
        header.append("# Chronological Conversation Timeline (")
                .append(conv.sessions().size()).append(" sessions)\n\n");

        List<String> entries = extractChronologicalUserEntries(conv, 190);

        if (entries.isEmpty()) {
            return header.append("(No turns recorded)").toString();
        }

        int totalChars = header.length();
        for (String e : entries) {
            totalChars += e.length() + 1;
        }
        if (totalChars <= maxChars) {
            StringBuilder out = new StringBuilder(totalChars + 16);
            out.append(header);
            for (String e : entries) {
                out.append(e).append('\n');
            }
            return out.toString().trim();
        }

        // Uniform chronological stride sampling across the entire conversation (preserving first + last).
        int avgLen = Math.max(60, totalChars / entries.size());
        int budget = Math.max(1_000, maxChars - header.length() - 120);
        int targetCount = Math.max(2, Math.min(entries.size(), budget / avgLen));
        StringBuilder out = new StringBuilder(maxChars);
        out.append(header);
        out.append("_(Chronologically sampled ").append(targetCount).append(" of ")
                .append(entries.size()).append(" turns evenly across all sessions)_\n\n");
        Set<Integer> picked = new LinkedHashSet<>();
        for (int k = 0; k < targetCount; k++) {
            int idx = (int) Math.round(k * (entries.size() - 1.0) / Math.max(1, targetCount - 1));
            idx = Math.max(0, Math.min(entries.size() - 1, idx));
            if (picked.add(idx)) {
                String line = entries.get(idx);
                if (out.length() + line.length() + 1 > maxChars) {
                    break;
                }
                out.append(line).append('\n');
            }
        }
        return out.toString().trim();
    }

    /**
     * Splits long sessions into overlapping dated segments so every segment stays well below
     * {@code MemoryTool.FULL_RECALL_BODY_CHARS} (8,000 chars) and carries its session ID and date.
     */
    static List<String> splitSessionPreservingHeader(MemorySession session, int maxChars, int overlapChars) {
        String header = "# Session " + session.index() + " (" + session.sessionId() + ")"
                + (session.date() != null && !session.date().isBlank() ? " — Date: " + session.date() : "")
                + "\n\n";
        List<String> lines = new ArrayList<>(session.turns().size());
        for (Turn t : session.turns()) {
            StringBuilder line = new StringBuilder();
            if (t.diaId() != null && !t.diaId().isBlank()) {
                line.append('[').append(t.diaId()).append("] ");
            }
            line.append(t.speaker()).append(": ").append(t.text());
            lines.add(line.toString());
        }

        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder(header);
        List<String> currentLines = new ArrayList<>();
        for (String line : lines) {
            if (current.length() + line.length() + 1 > maxChars && !currentLines.isEmpty()) {
                chunks.add(current.toString().trim());
                // Retain trailing overlap lines
                List<String> overlap = new ArrayList<>();
                int ovLen = 0;
                for (int i = currentLines.size() - 1; i >= 0; i--) {
                    String prev = currentLines.get(i);
                    if (ovLen + prev.length() > overlapChars && !overlap.isEmpty()) {
                        break;
                    }
                    overlap.add(0, prev);
                    ovLen += prev.length() + 1;
                }
                current = new StringBuilder(header);
                currentLines = new ArrayList<>(overlap);
                for (String ov : overlap) {
                    current.append(ov).append('\n');
                }
            }
            current.append(line).append('\n');
            currentLines.add(line);
        }
        if (!currentLines.isEmpty()) {
            chunks.add(current.toString().trim());
        }
        return chunks.isEmpty() ? List.of(header.trim()) : chunks;
    }

    // -------------------------------------------------------------------------
    // 3. Execution Engine (Paired Arms + Official Judges + Comparison Report)
    // -------------------------------------------------------------------------

    public interface ArmLlmFactory {
        JudgeLlm create(String arm, Path workDir) throws IOException;
    }

    @FunctionalInterface
    public interface JudgeLlmFactory {
        JudgeLlm create() throws IOException;
    }

    public static BenchmarkComparisonReport.ComparisonDocument run(
            MemoryDataset dataset,
            RunOptions opts,
            ArmLlmFactory actorFactory,
            JudgeLlm judgeLlm) throws IOException {
        return run(dataset, opts, actorFactory,
                judgeLlm == null ? null : () -> new NonClosingJudgeLlm(judgeLlm),
                null);
    }

    public static BenchmarkComparisonReport.ComparisonDocument run(
            MemoryDataset dataset,
            RunOptions opts,
            ArmLlmFactory actorFactory,
            JudgeLlmFactory judgeFactory,
            MemoryObserver.ObserverLlmSupplier observerLlmSupplier) throws IOException {
        Files.createDirectories(opts.projectRoot());
        Files.createDirectories(opts.runsDir());

        boolean needsMemoryIndex = opts.arms().stream().anyMatch(a ->
                a.equals("memory-fts") || a.equals("memory-timeline")
                        || a.equals("memory-observer")
                        || a.equals("memory-hybrid") || a.equals("kompile-memory-agent"));
        boolean needsObserver = opts.arms().stream().anyMatch(a -> a.equals("memory-observer"));
        boolean needsCrawl = opts.crawlSessions() && opts.arms().stream().anyMatch(a ->
                a.equals("memory-hybrid") || a.equals("kompile-memory-agent"));

        // 1. Prepare isolated Kompile memory projects per conversation.
        Map<String, Path> convDirs = new LinkedHashMap<>();
        if (needsMemoryIndex) {
            for (MemoryConversation conv : dataset.conversations().values()) {
                Path dir = materializeKompileMemoryProject(
                        opts.projectRoot(), conv, opts.reuseProjects(), needsCrawl);
                convDirs.put(conv.conversationId(), dir);
                if (needsObserver) {
                    if (observerLlmSupplier == null) {
                        throw new IllegalStateException("memory-observer arm requires an observer LLM supplier");
                    }
                    MemoryObserver.consolidate(
                            conv, dir, observerLlmSupplier, opts.observerConcurrency(), opts.reuseProjects());
                }
            }
        }

        // Group questions by conversation so we open ONE KompileLocalMcpClient per conversation
        // (and one persistent kompile acp per worker) for fast execution.
        Map<String, List<MemoryQuestion>> byConv = new LinkedHashMap<>();
        for (MemoryQuestion q : dataset.questions()) {
            byConv.computeIfAbsent(q.conversationId(), k -> new ArrayList<>()).add(q);
        }

        List<BenchmarkComparisonReport.ArmReport> armReports = new ArrayList<>();
        for (String arm : opts.arms()) {
            System.err.printf("[%s] Running arm=%s (%d questions across %d conversations, concurrency=%d, resume=%s)...%n",
                    opts.benchmark(), arm, dataset.questions().size(), byConv.size(),
                    Math.max(1, opts.concurrency()), opts.resume());
            BenchmarkComparisonReport.ArmReport report = runArm(
                    arm, dataset, byConv, convDirs, opts, actorFactory, judgeFactory);
            armReports.add(report);
        }

        BenchmarkComparisonReport.ComparisonDocument doc = BenchmarkComparisonReport.compare(
                opts.benchmark(), armReports, opts.baselineArm());
        Path mdPath = opts.runsDir().resolve(opts.jobName() + "-compare.md");
        Path jsonPath = opts.runsDir().resolve(opts.jobName() + "-compare.json");
        Files.writeString(mdPath, BenchmarkComparisonReport.renderMarkdown(doc), StandardCharsets.UTF_8);
        Files.writeString(jsonPath, MAPPER.writeValueAsString(doc) + "\n", StandardCharsets.UTF_8);
        return doc;
    }

    private record NonClosingJudgeLlm(JudgeLlm delegate) implements JudgeLlm {
        @Override
        public String complete(String prompt) throws IOException {
            return delegate.complete(prompt);
        }

        @Override
        public void close() {
            // Owned by caller
        }
    }

    private static BenchmarkComparisonReport.ArmReport runArm(
            String arm,
            MemoryDataset dataset,
            Map<String, List<MemoryQuestion>> byConv,
            Map<String, Path> convDirs,
            RunOptions opts,
            ArmLlmFactory actorFactory,
            JudgeLlmFactory judgeFactory) throws IOException {
        boolean isAgent = "kompile-memory-agent".equals(arm);
        boolean needsMcp = "memory-fts".equals(arm) || "memory-timeline".equals(arm)
                || "memory-observer".equals(arm) || "memory-hybrid".equals(arm);
        int total = dataset.questions().size();
        Path ckptPath = opts.runsDir().resolve(opts.jobName() + "-" + arm + ".ckpt.jsonl");
        Map<String, CaseTrace> completedByQid = new ConcurrentHashMap<>();
        if (opts.resume() && Files.isRegularFile(ckptPath)) {
            for (String line : Files.readAllLines(ckptPath, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                try {
                    CaseTrace ct = JSONL_MAPPER.readValue(trimmed, CaseTrace.class);
                    if (ct != null && ct.questionId() != null && ct.error() == null) {
                        completedByQid.put(ct.questionId(), ct);
                    }
                } catch (Exception ignored) {
                }
            }
            if (!completedByQid.isEmpty()) {
                System.err.printf("[%s] Resumed %d/%d completed cases for arm=%s from %s%n",
                        opts.benchmark(), completedByQid.size(), total, arm, ckptPath.getFileName());
            }
        }

        // Preserve conversation grouping order while skipping already-checkpointed cases.
        List<MemoryQuestion> pending = new ArrayList<>();
        for (List<MemoryQuestion> convQs : byConv.values()) {
            for (MemoryQuestion q : convQs) {
                if (!completedByQid.containsKey(q.questionId())) {
                    pending.add(q);
                }
            }
        }

        Object ckptLock = new Object();
        AtomicInteger doneCounter = new AtomicInteger(completedByQid.size());
        int workers = Math.max(1, Math.min(opts.concurrency(), Math.max(1, pending.size())));

        if (!pending.isEmpty()) {
            if (workers == 1) {
                executeWorkerSlice(arm, isAgent, needsMcp, dataset, convDirs, opts,
                        actorFactory, judgeFactory, pending, completedByQid, ckptPath, ckptLock, doneCounter, total);
            } else {
                // Partition conversations/questions round-robin across workers so each worker keeps
                // warm persistent ACP actor + judge + per-conversation MCP connections cleanly.
                List<List<MemoryQuestion>> slices = new ArrayList<>(workers);
                for (int w = 0; w < workers; w++) {
                    slices.add(new ArrayList<>());
                }
                if (byConv.size() >= workers) {
                    int cursor = 0;
                    for (List<MemoryQuestion> convQs : byConv.values()) {
                        List<MemoryQuestion> target = slices.get(cursor % workers);
                        for (MemoryQuestion q : convQs) {
                            if (!completedByQid.containsKey(q.questionId())) {
                                target.add(q);
                            }
                        }
                        cursor++;
                    }
                } else {
                    for (int i = 0; i < pending.size(); i++) {
                        slices.get(i % workers).add(pending.get(i));
                    }
                }

                ExecutorService pool = Executors.newFixedThreadPool(workers);
                List<Future<Void>> futures = new ArrayList<>(workers);
                for (List<MemoryQuestion> slice : slices) {
                    if (slice.isEmpty()) {
                        continue;
                    }
                    futures.add(pool.submit(() -> {
                        executeWorkerSlice(arm, isAgent, needsMcp, dataset, convDirs, opts,
                                actorFactory, judgeFactory, slice, completedByQid, ckptPath, ckptLock,
                                doneCounter, total);
                        return null;
                    }));
                }
                pool.shutdown();
                try {
                    for (Future<Void> f : futures) {
                        f.get();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted running memory benchmark arm=" + arm, e);
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof IOException ioe) {
                        throw ioe;
                    }
                    throw new IOException("Memory benchmark worker failed: " + cause.getMessage(), cause);
                }
            }
        }

        // Reassemble traces in exact dataset question order.
        List<CaseTrace> traces = new ArrayList<>(total);
        Map<String, Double> perCaseScores = new LinkedHashMap<>();
        Map<String, List<Double>> byCategory = new LinkedHashMap<>();
        List<Double> latencies = new ArrayList<>(total);
        double primarySum = 0.0;
        double secondarySum = 0.0;
        double recallSum = 0.0;
        double mrrSum = 0.0;
        double goldCovSum = 0.0;
        int recallCount = 0;
        int errors = 0;

        for (MemoryQuestion q : dataset.questions()) {
            CaseTrace ct = completedByQid.get(q.questionId());
            if (ct == null) {
                continue;
            }
            traces.add(ct);
            if (ct.error() != null) {
                errors++;
            }
            latencies.add(ct.latencyMs());
            primarySum += ct.primaryScore();
            secondarySum += ct.secondaryScore();
            perCaseScores.put(ct.questionId(), ct.primaryScore());
            byCategory.computeIfAbsent(ct.category(), k -> new ArrayList<>()).add(ct.primaryScore());
            if (Double.isFinite(ct.sessionRecall())) {
                recallSum += ct.sessionRecall();
                mrrSum += ct.sessionMrr();
                goldCovSum += ct.goldSessionCov();
                recallCount++;
            }
        }

        // Persist detailed per-arm JSON trace
        Path tracePath = opts.runsDir().resolve(opts.jobName() + "-" + arm + ".json");
        Files.writeString(tracePath, MAPPER.writeValueAsString(traces) + "\n", StandardCharsets.UTF_8);

        int n = Math.max(1, traces.size());
        double primaryMean = primarySum / n;
        double secondaryMean = secondarySum / n;
        String primaryName = opts.benchmark().startsWith("beam") ? "Partial" : "JudgeAcc";
        String secondaryName = opts.benchmark().startsWith("beam") ? "Strict" : "F1";

        Map<String, Double> metrics = new LinkedHashMap<>();
        metrics.put(primaryName, primaryMean);
        metrics.put(secondaryName, secondaryMean);
        for (Map.Entry<String, List<Double>> e : byCategory.entrySet()) {
            double avg = e.getValue().stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            metrics.put(e.getKey(), avg);
        }
        if (recallCount > 0) {
            metrics.put("SessRecall", recallSum / recallCount);
            metrics.put("SessMRR", mrrSum / recallCount);
            metrics.put("GoldSessCov", goldCovSum / recallCount);
        }
        metrics.put("p50_ms", percentile(latencies, 0.50));
        metrics.put("p95_ms", percentile(latencies, 0.95));

        return new BenchmarkComparisonReport.ArmReport(
                arm, opts.benchmark(), traces.size(), errors, primaryMean, primaryName, metrics, perCaseScores);
    }

    private static void executeWorkerSlice(
            String arm,
            boolean isAgent,
            boolean needsMcp,
            MemoryDataset dataset,
            Map<String, Path> convDirs,
            RunOptions opts,
            ArmLlmFactory actorFactory,
            JudgeLlmFactory judgeFactory,
            List<MemoryQuestion> slice,
            Map<String, CaseTrace> completedByQid,
            Path ckptPath,
            Object ckptLock,
            AtomicInteger doneCounter,
            int total) throws IOException {
        // Group slice by conversation so each worker opens only one MCP/agent handle per conversation.
        Map<String, List<MemoryQuestion>> localByConv = new LinkedHashMap<>();
        for (MemoryQuestion q : slice) {
            localByConv.computeIfAbsent(q.conversationId(), k -> new ArrayList<>()).add(q);
        }

        JudgeLlm sharedNonAgentActor = isAgent ? null : actorFactory.create(arm, null);
        JudgeLlm workerJudge = judgeFactory == null ? null : judgeFactory.create();
        try {
            for (Map.Entry<String, List<MemoryQuestion>> convEntry : localByConv.entrySet()) {
                String convId = convEntry.getKey();
                MemoryConversation conv = dataset.conversations().get(convId);
                Path convDir = convDirs.get(convId);

                KompileLocalMcpClient mcp = null;
                JudgeLlm convAgentActor = null;
                try {
                    if (needsMcp) {
                        mcp = new KompileLocalMcpClient(opts.kompileBin(), convDir);
                        if ("memory-hybrid".equals(arm) && opts.crawlSessions()) {
                            crawlSessionsIfNeeded(mcp, convDir);
                        }
                    } else if (isAgent) {
                        if (opts.crawlSessions()) {
                            try (KompileLocalMcpClient crawler = new KompileLocalMcpClient(opts.kompileBin(), convDir)) {
                                crawlSessionsIfNeeded(crawler, convDir);
                            }
                        }
                        convAgentActor = actorFactory.create(arm, convDir);
                    }

                    JudgeLlm actor = isAgent ? convAgentActor : sharedNonAgentActor;
                    for (MemoryQuestion q : convEntry.getValue()) {
                        long t0 = System.nanoTime();
                        long tAfterRecall = t0;
                        long tAfterActor = t0;
                        String prediction = "";
                        String error = null;
                        List<String> retrievedSessions = List.of();
                        double primary = 0.0;
                        double secondary = 0.0;
                        double rec = Double.NaN;
                        double mrr = Double.NaN;
                        double cov = Double.NaN;

                        try {
                            if ("no-memory".equals(arm)) {
                                tAfterRecall = System.nanoTime();
                                prediction = actor.complete(buildNoMemoryPrompt(q));
                                tAfterActor = System.nanoTime();
                            } else if ("oracle".equals(arm)) {
                                String oracleCtx = buildOracleContext(conv, q.evidenceSessionIds());
                                retrievedSessions = new ArrayList<>(q.evidenceSessionIds());
                                tAfterRecall = System.nanoTime();
                                prediction = actor.complete(buildGroundedMemoryPrompt(q, oracleCtx));
                                tAfterActor = System.nanoTime();
                            } else if ("memory-fts".equals(arm)) {
                                RecallBundle bundle = recallViaMemoryFts(mcp, q.question(), opts.topK());
                                retrievedSessions = bundle.sessionIds();
                                tAfterRecall = System.nanoTime();
                                prediction = actor.complete(buildGroundedMemoryPrompt(q, bundle.context()));
                                tAfterActor = System.nanoTime();
                            } else if ("memory-timeline".equals(arm)) {
                                RecallBundle bundle = recallViaMemoryTimeline(mcp, q.question(), opts.topK());
                                retrievedSessions = bundle.sessionIds();
                                tAfterRecall = System.nanoTime();
                                prediction = actor.complete(buildGroundedMemoryPrompt(q, bundle.context()));
                                tAfterActor = System.nanoTime();
                            } else if ("memory-observer".equals(arm)) {
                                RecallBundle bundle = recallViaMemoryObserver(mcp, convDir, q.question(), opts.topK());
                                retrievedSessions = bundle.sessionIds();
                                tAfterRecall = System.nanoTime();
                                prediction = actor.complete(buildGroundedMemoryPrompt(q, bundle.context()));
                                tAfterActor = System.nanoTime();
                            } else if ("memory-hybrid".equals(arm)) {
                                RecallBundle bundle = recallViaMemoryHybrid(
                                        mcp, q.question(), opts.topK(), opts.crawlSessions());
                                retrievedSessions = bundle.sessionIds();
                                tAfterRecall = System.nanoTime();
                                prediction = actor.complete(buildGroundedMemoryPrompt(q, bundle.context()));
                                tAfterActor = System.nanoTime();
                            } else if (isAgent) {
                                tAfterRecall = System.nanoTime();
                                prediction = actor.complete(buildMemoryAgentPrompt(q, conv));
                                tAfterActor = System.nanoTime();
                            } else {
                                throw new IllegalArgumentException("Unknown memory benchmark arm: " + arm);
                            }

                            MemoryBenchmarkScorer.SessionRetrievalScore retScore =
                                    MemoryBenchmarkScorer.scoreSessionRetrieval(retrievedSessions, q.evidenceSessionIds());
                            rec = retScore.recallAtK();
                            mrr = retScore.mrr();
                            cov = retScore.goldSessionCov();

                            if (q.benchmark().startsWith("beam")) {
                                MemoryBenchmarkScorer.BeamScore bs = MemoryBenchmarkScorer.judgeBeam(
                                        workerJudge, q.question(), q.rubric(), q.answer(), prediction);
                                primary = bs.partial();
                                secondary = bs.strict();
                            } else if ("locomo".equals(q.benchmark())) {
                                boolean ok = MemoryBenchmarkScorer.judgeLoCoMo(
                                        workerJudge, q.locomoCategory(), q.question(), q.answer(), prediction);
                                primary = ok ? 1.0 : 0.0;
                                secondary = MemoryBenchmarkScorer.scoreLoCoMoF1(
                                        q.locomoCategory(), prediction, q.answer());
                            } else {
                                boolean ok = MemoryBenchmarkScorer.judgeLongMemEval(
                                        workerJudge, q.category(), q.question(), q.answer(), prediction, q.abstention());
                                primary = ok ? 1.0 : 0.0;
                                secondary = MemoryBenchmarkScorer.locomoTokenF1(prediction, q.answer());
                            }
                        } catch (Exception e) {
                            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                        }

                        long tEnd = System.nanoTime();
                        double latencyMs = (tEnd - t0) / 1_000_000.0;
                        double recallS = (tAfterRecall - t0) / 1e9;
                        double actorS = (tAfterActor - tAfterRecall) / 1e9;
                        double judgeS = (tEnd - tAfterActor) / 1e9;
                        CaseTrace ct = new CaseTrace(
                                q.questionId(), q.conversationId(), q.category(), q.question(),
                                q.answer(), prediction, primary, secondary, rec, mrr, cov,
                                retrievedSessions, latencyMs, error);
                        completedByQid.put(q.questionId(), ct);

                        synchronized (ckptLock) {
                            Files.writeString(ckptPath, JSONL_MAPPER.writeValueAsString(ct) + "\n",
                                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                        }

                        int done = doneCounter.incrementAndGet();
                        String preview = prediction.replace('\n', ' ');
                        if (preview.length() > 70) {
                            preview = preview.substring(0, 70) + "...";
                        }
                        if (error != null) {
                            System.err.printf("[%s] %s/%s [%s] (%d/%d): ERROR %s (%.1fs)%n",
                                    opts.benchmark(), arm, q.questionId(), q.category(), done, total, error,
                                    latencyMs / 1000.0);
                        } else {
                            System.err.printf("[%s] %s/%s [%s] (%d/%d): score=%.2f sec=%.2f ret=%s pred=%s (tot=%.1fs rec=%.1fs act=%.1fs jdg=%.1fs)%n",
                                    opts.benchmark(), arm, q.questionId(), q.category(), done, total,
                                    primary, secondary,
                                    Double.isFinite(cov) ? String.format(Locale.ROOT, "%.2f", cov) : "-",
                                    preview, latencyMs / 1000.0, recallS, actorS, judgeS);
                        }
                    }
                } finally {
                    if (convAgentActor != null) {
                        convAgentActor.close();
                    }
                    if (mcp != null) {
                        mcp.close();
                    }
                }
            }
        } finally {
            if (workerJudge != null) {
                workerJudge.close();
            }
            if (sharedNonAgentActor != null) {
                sharedNonAgentActor.close();
            }
        }
    }

    // -------------------------------------------------------------------------
    // 4. Real Kompile MCP Memory Recall & Prompt Builders
    // -------------------------------------------------------------------------

    private record RecallBundle(String context, List<String> sessionIds) {
    }

    private static RecallBundle recallViaMemoryFts(KompileLocalMcpClient mcp, String query, int topK)
            throws IOException {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("action", "recall");
        args.put("scope", "project");
        args.put("memoryType", "reference");
        args.put("query", query);
        args.put("top_k", topK);
        args.put("full", true);
        KompileLocalMcpClient.ToolCallOutcome out = mcp.callTool("memory", args);
        String text = out.isError() ? "" : out.text();
        List<String> sessionIds = extractRetrievedSessionIds(text);
        String ordered = reorderMemoryBlocksChronologically(text);
        return new RecallBundle(truncate(ordered, MAX_PROMPT_MEMORY_CHARS), sessionIds);
    }

    /**
     * Combines all three native Kompile memory tiers at $0 ingest cost:
     * <ol>
     *   <li>{@code session_timeline.md} ({@code type=project}): start-to-finish conversation map</li>
     *   <li>Lossless user-turn timeline shards ({@code memoryType=user}): topic-matched chronological user turns</li>
     *   <li>Full episodic session transcripts ({@code memoryType=reference}): verbatim context + assistant replies</li>
     * </ol>
     */
    private static RecallBundle recallViaMemoryTimeline(KompileLocalMcpClient mcp, String query, int topK)
            throws IOException {
        Map<String, Object> readArgs = new LinkedHashMap<>();
        readArgs.put("action", "read");
        readArgs.put("scope", "project");
        readArgs.put("file", TIMELINE_FILE_NAME);
        KompileLocalMcpClient.ToolCallOutcome tlOut = mcp.callTool("memory", readArgs);
        String timeline = tlOut.isError() ? "" : stripYamlFrontmatter(tlOut.text());

        // Only recall separate lossless user-turn shards when session_timeline.md was stride-sampled
        // (500K/1M/10M histories); when session_timeline.md already contains 100% of user turns
        // verbatim, skipping duplicate user shards preserves ~28KB more budget for full session parts
        // (including multi-part assistant responses).
        boolean timelineSampled = timeline.contains("_(Chronologically sampled ");
        String userShards = "";
        if (timelineSampled) {
            Map<String, Object> userArgs = new LinkedHashMap<>();
            userArgs.put("action", "recall");
            userArgs.put("scope", "project");
            userArgs.put("memoryType", "user");
            userArgs.put("query", query);
            userArgs.put("top_k", Math.min(12, Math.max(6, topK)));
            userArgs.put("full", true);
            KompileLocalMcpClient.ToolCallOutcome userOut = mcp.callTool("memory", userArgs);
            userShards = userOut.isError() ? "" : reorderMemoryBlocksChronologically(userOut.text(), 22_000);
        }

        RecallBundle fts = recallViaMemoryFts(mcp, query, topK);
        StringBuilder combined = new StringBuilder();
        if (!timeline.isBlank()) {
            combined.append("=== Global Chronological Conversation Timeline (All Sessions) ===\n")
                    .append(truncate(timeline, TIMELINE_MAX_CHARS + 500)).append("\n\n");
        }
        if (!userShards.isBlank() && !userShards.toLowerCase(Locale.ROOT).contains("no matching")) {
            combined.append("=== Relevant Lossless User-Turn Timeline Shards (Chronological, Kompile memoryType=user) ===\n")
                    .append(truncate(userShards, 22_000)).append("\n\n");
        }
        int remaining = Math.max(12_000, MAX_PROMPT_MEMORY_CHARS - combined.length());
        if (!fts.context().isBlank()) {
            combined.append("=== Retrieved Full Session Excerpts (Chronological, Kompile memoryType=reference) ===\n")
                    .append(truncate(fts.context(), remaining));
        }
        return new RecallBundle(truncate(combined.toString(), MAX_PROMPT_MEMORY_CHARS), fts.sessionIds());
    }

    /**
     * Observational + Reflective Memory recall:
     * <ul>
     *   <li>Reads {@code observations_master.md} (lossless chronological observations for 100K/500K/LoCoMo/LongMemEval,
     *       or hierarchical Master Reflection for 1M/10M).</li>
     *   <li>For reflected ultra-long histories (1M/10M), additionally recalls top-12 dense observation shards
     *       ({@code oNNNN_obs.md} via Kompile FTS5 {@code memoryType=project}), sorted chronologically.</li>
     *   <li>Always appends top-K Kompile FTS5 verbatim episodic excerpts ({@code memoryType=reference}) for
     *       exact quotes, turn IDs, and assistant technical details.</li>
     * </ul>
     */
    private static RecallBundle recallViaMemoryObserver(
            KompileLocalMcpClient mcp, Path convDir, String query, int topK) throws IOException {
        Map<String, Object> readArgs = new LinkedHashMap<>();
        readArgs.put("action", "read");
        readArgs.put("scope", "project");
        readArgs.put("file", MemoryObserver.MASTER_FILE_NAME);
        KompileLocalMcpClient.ToolCallOutcome masterOut = mcp.callTool("memory", readArgs);
        String rawMaster = masterOut.isError() ? "" : masterOut.text();
        boolean isReflected = rawMaster.contains("reflected=true");
        String masterBody = stripYamlFrontmatter(rawMaster);

        String dateMatchedShards = isReflected
                ? MemoryObserver.selectDateMatchedObservationShards(convDir, query, 46_000)
                : "";
        String obsShardsText = "";
        if (isReflected) {
            Map<String, Object> obsArgs = new LinkedHashMap<>();
            obsArgs.put("action", "recall");
            obsArgs.put("scope", "project");
            obsArgs.put("memoryType", "project");
            obsArgs.put("query", query);
            obsArgs.put("top_k", Math.min(14, Math.max(8, topK)));
            obsArgs.put("full", true);
            KompileLocalMcpClient.ToolCallOutcome obsOut = mcp.callTool("memory", obsArgs);
            if (!obsOut.isError() && obsOut.text() != null && !obsOut.text().isBlank()) {
                obsShardsText = filterOnlyObservationShards(
                        reorderMemoryBlocksChronologically(obsOut.text(), dateMatchedShards.isBlank() ? 40_000 : 22_000));
            }
        }

        RecallBundle fts = recallViaMemoryFts(mcp, query, Math.min(12, Math.max(6, topK)));

        StringBuilder combined = new StringBuilder();
        if (!dateMatchedShards.isBlank()) {
            combined.append("=== Chronological Observations Matching Query Date Range ===\n")
                    .append(truncate(dateMatchedShards, 46_000)).append("\n\n");
        }
        if (!masterBody.isBlank()) {
            int masterCap = isReflected
                    ? (dateMatchedShards.isBlank() ? 26_000 : 12_000)
                    : MemoryObserver.LOSSLESS_MASTER_MAX_CHARS + 2_000;
            combined.append("=== Consolidated Chronological Observations (Kompile Observer Memory) ===\n")
                    .append(truncate(masterBody, masterCap)).append("\n\n");
        }
        if (!obsShardsText.isBlank()) {
            combined.append("=== Relevant Detailed Observation Shards (Chronological, Kompile FTS5) ===\n")
                    .append(truncate(obsShardsText, dateMatchedShards.isBlank() ? 38_000 : 22_000)).append("\n\n");
        }
        int remaining = Math.max(14_000, MAX_PROMPT_MEMORY_CHARS - combined.length());
        if (!fts.context().isBlank()) {
            combined.append("=== Retrieved Verbatim Session Excerpts (Chronological, Kompile FTS5) ===\n")
                    .append(truncate(fts.context(), remaining));
        }
        return new RecallBundle(truncate(combined.toString(), MAX_PROMPT_MEMORY_CHARS), fts.sessionIds());
    }

    private static String filterOnlyObservationShards(String rawRecallText) {
        if (rawRecallText == null || rawRecallText.isBlank() || !rawRecallText.contains("## ")) {
            return "";
        }
        String[] blocks = rawRecallText.split("(?=\\n## )");
        StringBuilder out = new StringBuilder();
        for (String b : blocks) {
            String trimmed = b.trim();
            if (trimmed.startsWith("## o") && trimmed.contains("_obs")) {
                out.append(trimmed).append("\n\n");
            }
        }
        return out.toString().trim();
    }

    private static String stripYamlFrontmatter(String text) {
        if (text == null) {
            return "";
        }
        String trimmed = text.trim();
        if (trimmed.startsWith("---")) {
            int end = trimmed.indexOf("\n---", 3);
            if (end > 0) {
                return trimmed.substring(end + 4).trim();
            }
        }
        return trimmed;
    }

    private static RecallBundle recallViaMemoryHybrid(
            KompileLocalMcpClient mcp, String query, int topK, boolean includeKnowledge) throws IOException {
        RecallBundle fts = recallViaMemoryFts(mcp, query, topK);

        Map<String, Object> semArgs = new LinkedHashMap<>();
        semArgs.put("action", "search");
        semArgs.put("query", query);
        semArgs.put("top_k", topK);
        semArgs.put("threshold", 0.05);
        KompileLocalMcpClient.ToolCallOutcome semOut = mcp.callTool("semantic_memory", semArgs);
        String semText = semOut.isError() ? "" : semOut.text();

        StringBuilder combined = new StringBuilder();
        if (!fts.context().isBlank()) {
            combined.append("=== Kompile FTS5 Memory Recall (Chronological) ===\n")
                    .append(fts.context()).append("\n\n");
        }
        if (!semText.isBlank() && !semText.toLowerCase(Locale.ROOT).contains("no matching")) {
            combined.append("=== Kompile Semantic Memory Matches ===\n")
                    .append(truncate(semText, MAX_PROMPT_MEMORY_CHARS / 3)).append("\n\n");
        }

        List<String> sessionIds = new ArrayList<>(fts.sessionIds());
        for (String s : extractRetrievedSessionIds(semText)) {
            if (!sessionIds.contains(s)) {
                sessionIds.add(s);
            }
        }

        if (includeKnowledge) {
            Map<String, Object> knArgs = new LinkedHashMap<>();
            knArgs.put("query", query);
            knArgs.put("limit", topK);
            KompileLocalMcpClient.ToolCallOutcome knOut = mcp.callTool("knowledge_search", knArgs);
            if (!knOut.isError() && knOut.text() != null && !knOut.text().isBlank()) {
                combined.append("=== Kompile BM25 Session Transcript Chunks ===\n")
                        .append(truncate(knOut.text(), MAX_PROMPT_MEMORY_CHARS / 3)).append('\n');
                for (String s : extractRetrievedSessionIds(knOut.text())) {
                    if (!sessionIds.contains(s)) {
                        sessionIds.add(s);
                    }
                }
            }
        }
        return new RecallBundle(truncate(combined.toString(), MAX_PROMPT_MEMORY_CHARS), sessionIds);
    }

    private static void crawlSessionsIfNeeded(KompileLocalMcpClient mcp, Path convDir) throws IOException {
        Path marker = convDir.resolve(".sessions-crawled.ok");
        if (Files.isRegularFile(marker)) {
            return;
        }
        Path sessionsDir = convDir.resolve("sessions");
        if (!Files.isDirectory(sessionsDir)) {
            return;
        }
        List<Path> docs;
        try (Stream<Path> s = Files.list(sessionsDir)) {
            docs = s.filter(Files::isRegularFile).sorted().toList();
        }
        List<String> steps = List.of("LOADING", "MARKDOWN_EXTRACTION", "CHUNKING", "LEXICAL_INDEX");
        for (Path doc : docs) {
            mcp.crawlFile(doc, steps, null, null);
        }
        Files.writeString(marker, "crawled=" + docs.size() + "\n", StandardCharsets.UTF_8);
    }

    static List<String> extractRetrievedSessionIds(String toolText) {
        if (toolText == null || toolText.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Matcher header = MEMORY_HEADER_FILE_RE.matcher(toolText);
        while (header.find()) {
            String candidate = header.group(1).trim();
            String lowerCand = candidate.toLowerCase(Locale.ROOT);
            if ("session_timeline".equals(lowerCand)
                    || "session_timeline.md".equals(lowerCand)
                    || "observations_master".equals(lowerCand)
                    || "observations_master.md".equals(lowerCand)
                    || lowerCand.matches("[uo]\\d{4}_(?:timeline|obs)(?:\\.md)?")) {
                continue;
            }
            Matcher m = MEMORY_NAME_SESSION_RE.matcher(lowerCand);
            String sid = m.find() ? m.group(2) : candidate;
            if (!sid.isEmpty() && seen.add(sid)) {
                out.add(sid);
            }
        }
        if (out.isEmpty()) {
            Matcher fallback = Pattern.compile("s\\d{4}_([a-zA-Z0-9_-]+?)(?:_part\\d+)?\\.md").matcher(toolText);
            while (fallback.find()) {
                String sid = fallback.group(1);
                if (seen.add(sid)) {
                    out.add(sid);
                }
            }
        }
        return out;
    }

    /**
     * Selects top-ranked memory blocks within {@code maxChars} BEFORE reordering chronologically
     * by {@code sNNNN_} session index, so the budget cap never silently chops off the newest
     * (most recently updated) sessions at the tail.
     */
    static String reorderMemoryBlocksChronologically(String rawRecallText) {
        return reorderMemoryBlocksChronologically(rawRecallText, MAX_PROMPT_MEMORY_CHARS);
    }

    static String reorderMemoryBlocksChronologically(String rawRecallText, int maxChars) {
        if (rawRecallText == null || rawRecallText.isBlank() || !rawRecallText.contains("\n## ")) {
            return truncate(rawRecallText == null ? "" : rawRecallText, maxChars);
        }
        String[] blocks = rawRecallText.split("(?=\\n## )");
        List<Map.Entry<Integer, String>> selected = new ArrayList<>();
        StringBuilder preamble = new StringBuilder();
        int usedChars = 0;
        for (String b : blocks) {
            if (!b.startsWith("\n## ") && !b.startsWith("## ")) {
                preamble.append(b);
                usedChars += b.length();
                continue;
            }
            if (usedChars + b.length() > maxChars && !selected.isEmpty()) {
                continue;
            }
            Matcher m = Pattern.compile("[suo](\\d{4})_").matcher(b);
            int seq = m.find() ? Integer.parseInt(m.group(1)) : Integer.MAX_VALUE;
            selected.add(Map.entry(seq, b));
            usedChars += b.length();
        }
        if (selected.size() <= 1) {
            return truncate(rawRecallText, maxChars);
        }
        selected.sort(Comparator.comparingInt(Map.Entry::getKey));
        StringBuilder out = new StringBuilder(preamble);
        for (Map.Entry<Integer, String> e : selected) {
            out.append(e.getValue());
        }
        return out.toString().trim();
    }

    private static String buildOracleContext(MemoryConversation conv, Set<String> evidenceSessionIds) {
        if (conv == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        Set<String> normEvidence = new LinkedHashSet<>();
        for (String id : evidenceSessionIds) {
            normEvidence.add(MemoryBenchmarkScorer.normalizeSessionKey(id));
        }
        for (MemorySession s : conv.sessions()) {
            if (normEvidence.isEmpty() || normEvidence.contains(MemoryBenchmarkScorer.normalizeSessionKey(s.sessionId()))) {
                sb.append(s.renderTranscript()).append("\n---\n");
                if (sb.length() >= MAX_PROMPT_MEMORY_CHARS) {
                    break;
                }
            }
        }
        return truncate(sb.toString(), MAX_PROMPT_MEMORY_CHARS);
    }

    private static String buildNoMemoryPrompt(MemoryQuestion q) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are answering a question about past user-assistant conversations. ");
        sb.append("You have no retrieved conversation history available. ");
        sb.append("If you cannot know the answer without the conversation history, say 'Insufficient information'.\n\n");
        if (q.questionDate() != null && !q.questionDate().isBlank()) {
            sb.append("Current Date: ").append(q.questionDate()).append('\n');
        }
        sb.append("Question: ").append(q.question()).append('\n');
        return sb.toString();
    }

    private static String buildGroundedMemoryPrompt(MemoryQuestion q, String retrievedMemory) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are answering a question using ONLY the retrieved past conversation memories below.\n");
        sb.append("Rules:\n");
        sb.append("- Pay careful attention to session dates and chronology. If a fact, preference, or plan changed over time, use the MOST RECENT updated information.\n");
        sb.append("- If the retrieved memories contain contradictory statements (e.g. the user both denied doing something and described doing it), explicitly flag the contradiction, cite both statements, and ask the user to clarify which is correct.\n");
        sb.append("- For temporal questions, calculate exact dates or durations from the session timestamps and Current Date.\n");
        sb.append("- If the retrieved memories do NOT contain the requested information (or ask about something never mentioned), state clearly and concisely that the information is not mentioned / not available in the conversation history without padding with unrelated details.\n");
        sb.append("- Be direct, accurate, and concise.\n\n");
        if (q.questionDate() != null && !q.questionDate().isBlank()) {
            sb.append("Current Date: ").append(q.questionDate()).append("\n\n");
        }
        sb.append("Retrieved Conversation Memories:\n");
        sb.append(retrievedMemory == null || retrievedMemory.isBlank() ? "(No memories retrieved)" : retrievedMemory);
        sb.append("\n\nQuestion: ").append(q.question()).append('\n');
        return sb.toString();
    }

    private static String buildMemoryAgentPrompt(MemoryQuestion q, MemoryConversation conv) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are answering a long-term memory question about a multi-session conversation stored in THIS project's Kompile memory.\n");
        sb.append("Mandatory Tool Rules:\n");
        sb.append("1. ALWAYS pass `scope=\"project\"` to Kompile's `memory` tool — NEVER read global memory or inspect repository files outside this conversation's memory.\n");
        sb.append("2. Start by reading the chronological overview `memory(action=\"read\", scope=\"project\", file=\"session_timeline.md\")` AND searching both lossless user-turn timeline shards (`memory(action=\"recall\", scope=\"project\", memoryType=\"user\", full=true, top_k=10, query=\"...\")`) and full session excerpts (`memory(action=\"recall\", scope=\"project\", memoryType=\"reference\", full=true, top_k=10, query=\"...\")`).\n");
        sb.append("3. If the first recall might miss earlier/later mentions, synonyms, or multiple subtopics (for example: relationship/single/dating/partner, counting items across sessions, ordering events, or summarizing multiple challenges), run 1-3 follow-up `memory(action=\"recall\", ...)` calls with alternate keywords or read specific session files with `memory(action=\"read\", scope=\"project\", file=\"sNNNN_....md\")`.\n");
        sb.append("4. Pay strict attention to session dates and chronology: if a fact, preference, or plan changed over time, give the MOST RECENT updated answer.\n");
        sb.append("5. If the user made contradictory statements (e.g. denied doing something yet also described doing it), explicitly flag the contradiction, cite both statements, and ask which is correct.\n");
        sb.append("6. If after checking the timeline and searching you confirm the requested detail was never mentioned, state clearly and concisely that the information is not mentioned / not available without padding with unrelated details.\n");
        sb.append("7. Return a direct, accurate final answer.\n\n");
        if (q.questionDate() != null && !q.questionDate().isBlank()) {
            sb.append("Current Date: ").append(q.questionDate()).append('\n');
        }
        if (conv != null) {
            sb.append("Total Sessions in Conversation: ").append(conv.sessions().size()).append('\n');
        }
        sb.append("Question: ").append(q.question()).append('\n');
        return sb.toString();
    }

    // -------------------------------------------------------------------------
    // 5. Helpers
    // -------------------------------------------------------------------------

    static Set<Integer> selectStratifiedIndices(List<String> categories, int limit) {
        int total = categories.size();
        Set<Integer> selected = new LinkedHashSet<>();
        if (limit <= 0 || limit >= total) {
            for (int i = 0; i < total; i++) {
                selected.add(i);
            }
            return selected;
        }
        Map<String, List<Integer>> buckets = new LinkedHashMap<>();
        for (int i = 0; i < total; i++) {
            buckets.computeIfAbsent(categories.get(i), k -> new ArrayList<>()).add(i);
        }
        Map<String, Integer> cursor = new HashMap<>();
        while (selected.size() < limit) {
            boolean progress = false;
            for (Map.Entry<String, List<Integer>> e : buckets.entrySet()) {
                if (selected.size() >= limit) {
                    break;
                }
                int pos = cursor.getOrDefault(e.getKey(), 0);
                if (pos < e.getValue().size()) {
                    selected.add(e.getValue().get(pos));
                    cursor.put(e.getKey(), pos + 1);
                    progress = true;
                }
            }
            if (!progress) {
                break;
            }
        }
        return selected;
    }

    public static String normalizeBeamTier(String tier) {
        String t = tier == null ? "100K" : tier.trim().toUpperCase(Locale.ROOT);
        if (t.startsWith("BEAM-")) {
            t = t.substring("BEAM-".length());
        } else if (t.startsWith("BEAM_")) {
            t = t.substring("BEAM_".length());
        }
        return switch (t) {
            case "100K", "500K", "1M", "10M" -> t;
            default -> throw new IllegalArgumentException(
                    "Unsupported BEAM tier '" + tier + "' (expected: 100K, 500K, 1M, or 10M)");
        };
    }

    private static void downloadFile(String url, Path dest) throws IOException {
        Files.createDirectories(dest.toAbsolutePath().getParent());
        Path tmp = dest.resolveSibling(dest.getFileName() + ".part");
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "KompileEval/1.0 (https://github.com/GetKompile/kompile)")
                .timeout(Duration.ofMinutes(10))
                .GET()
                .build();
        try {
            HttpResponse<InputStream> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("HTTP " + resp.statusCode() + " downloading " + url);
            }
            try (InputStream in = resp.body()) {
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted downloading " + url, e);
        }
    }

    private static void runGit(Path cwd, String... args) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(cwd.toFile());
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String output;
        try (InputStream is = proc.getInputStream()) {
            output = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        try {
            int code = proc.waitFor();
            if (code != 0) {
                throw new IOException("git " + String.join(" ", args) + " failed (exit " + code + "): " + output);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted running git", e);
        }
    }

    private static double percentile(List<Double> values, double q) {
        if (values.isEmpty()) {
            return 0.0;
        }
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Double::compareTo);
        int idx = (int) Math.min(sorted.size() - 1, Math.max(0, Math.round(q * (sorted.size() - 1))));
        return sorted.get(idx);
    }

    private static String sanitizeFilePart(String raw) {
        if (raw == null || raw.isBlank()) {
            return "item";
        }
        String clean = raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "_");
        clean = clean.replaceAll("^_+|_+$", "");
        return clean.isEmpty() ? "item" : (clean.length() > 48 ? clean.substring(0, 48) : clean);
    }

    private static String escapeYaml(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "'").replace('\n', ' ').replace('\r', ' ');
    }

    private static String truncate(String s, int maxChars) {
        if (s == null || s.length() <= maxChars) {
            return s == null ? "" : s;
        }
        return safePrefix(s, maxChars) + "\n... [truncated]";
    }

    /** Substring that never cuts a UTF-16 surrogate pair in half (prevents UnmappableCharacterException on UTF-8 write). */
    static String safePrefix(String s, int maxLen) {
        if (s == null || maxLen <= 0) {
            return "";
        }
        if (s.length() <= maxLen) {
            return s;
        }
        int end = maxLen;
        if (Character.isHighSurrogate(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }

    private static void writeUtf8Safe(Path path, String content) throws IOException {
        Files.write(path, (content == null ? "" : content).getBytes(StandardCharsets.UTF_8));
    }

    private static String capitalize(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return Character.toUpperCase(s.charAt(0)) + s.substring(1).toLowerCase(Locale.ROOT);
    }

    private static int parseIntOrMax(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }
}
