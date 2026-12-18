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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Observational &amp; Reflective Memory Consolidator for Kompile long-term memory projects.
 *
 * <p>Inspired by Observational Memory (Observer + Reflector) and built directly on top of
 * Kompile's native typed {@code .kompile/memory/} SQLite FTS5 store:
 * <ol>
 *   <li>Condenses raw multi-session transcripts into bounded observation windows (~48 KB each),
 *       preserving 100% of user/human turns verbatim while trimming verbose assistant boilerplate.</li>
 *   <li>Runs a fast parallel Observer LLM pass (default: Haiku via {@code kompile acp --no-tools})
 *       producing dense, dated chronological observation shards ({@code o0001_obs.md}..,
 *       {@code type: project}) stored directly in {@code .kompile/memory/} for Kompile FTS5 indexing.</li>
 *   <li>Produces {@code observations_master.md}: lossless concatenation when total observations fit
 *       under {@value #LOSSLESS_MASTER_MAX_CHARS} chars (100K/500K/LoCoMo/LongMemEval), or a
 *       hierarchical Reflector synthesis (~26 KB) for ultra-long (1M/10M) histories.</li>
 * </ol>
 * Cached permanently on disk per conversation via {@code .memory-observer-v1.ok} so repeat runs
 * with {@code --reuse-project} pay zero re-observation cost.
 */
public final class MemoryObserver {

    public static final String MASTER_FILE_NAME = "observations_master.md";
    public static final String MARKER_FILE_NAME = ".memory-observer-v2.ok";

    static final int OBSERVER_WINDOW_MAX_CHARS = 46_000;
    static final int ASSISTANT_TURN_HEAD_CHARS = 900;
    static final int ASSISTANT_TURN_TAIL_CHARS = 300;
    static final int LOSSLESS_MASTER_MAX_CHARS = 56_000;
    static final int REFLECTOR_BLOCK_MAX_CHARS = 38_000;

    private MemoryObserver() {
    }

    @FunctionalInterface
    public interface ObserverLlmSupplier {
        JudgeLlm create() throws IOException;
    }

    public record ObservationWindow(int index, int startSession, int endSession,
                                    String startDate, String endDate, String text) {
    }

    public record ConsolidationStats(int windows, int observationChars, int masterChars,
                                     boolean reflected, boolean cacheHit) {
    }

    /**
     * Consolidates a conversation into {@code oNNNN_obs.md} shards and {@code observations_master.md}
     * inside {@code convDir/.kompile/memory/}. No-ops immediately when already cached on disk.
     */
    public static ConsolidationStats consolidate(
            MemoryBenchmarkRunner.MemoryConversation conv,
            Path convDir,
            ObserverLlmSupplier llmSupplier,
            int concurrency,
            boolean reuseExisting) throws IOException {
        Path memDir = convDir.resolve(".kompile").resolve("memory");
        Path marker = convDir.resolve(MARKER_FILE_NAME);
        Path masterFile = memDir.resolve(MASTER_FILE_NAME);
        if (reuseExisting && Files.isRegularFile(marker) && Files.isRegularFile(masterFile)) {
            int masterChars = Files.readString(masterFile, StandardCharsets.UTF_8).length();
            return new ConsolidationStats(0, masterChars, masterChars, false, true);
        }
        Files.createDirectories(memDir);

        List<ObservationWindow> windows = buildObservationWindows(conv, OBSERVER_WINDOW_MAX_CHARS);
        if (windows.isEmpty()) {
            writeMasterFile(memDir, conv, "(No conversation turns to observe)", 0, false);
            Files.writeString(marker, "v1 windows=0\n", StandardCharsets.UTF_8);
            return new ConsolidationStats(0, 0, 0, false, false);
        }

        int workers = Math.max(1, Math.min(concurrency, windows.size()));
        long t0 = System.nanoTime();
        System.err.printf("[memory-observer] Observing %s (%d sessions -> %d windows, concurrency=%d)...%n",
                conv.conversationId(), conv.sessions().size(), windows.size(), workers);

        String[] shardBodies = new String[windows.size()];
        // Support partial resume per shard file if a prior observation run was interrupted,
        // automatically discarding any refused/corrupt shard or stale trailing shards.
        if (Files.isDirectory(memDir)) {
            try (var stream = Files.list(memDir)) {
                for (Path p : stream.toList()) {
                    String fn = p.getFileName().toString();
                    if (fn.matches("o\\d{4}_obs\\.md")) {
                        int idx = Integer.parseInt(fn.substring(1, 5));
                        if (idx > windows.size()) {
                            Files.deleteIfExists(p);
                        }
                    }
                }
            }
        }
        List<ObservationWindow> pending = new ArrayList<>();
        for (ObservationWindow w : windows) {
            Path shardFile = memDir.resolve(shardFileName(w.index()));
            if (reuseExisting && Files.isRegularFile(shardFile)) {
                String existing = stripFrontmatter(Files.readString(shardFile, StandardCharsets.UTF_8));
                if (!existing.isBlank() && !looksLikeRefusal(existing, w.text().length())) {
                    shardBodies[w.index() - 1] = existing;
                    continue;
                }
            }
            pending.add(w);
        }

        if (!pending.isEmpty()) {
            runObserverPass(pending, shardBodies, conv, memDir, llmSupplier, workers);
        }

        StringBuilder allObs = new StringBuilder();
        for (int i = 0; i < shardBodies.length; i++) {
            String body = shardBodies[i] == null ? "" : shardBodies[i].trim();
            if (!body.isEmpty()) {
                allObs.append(body).append("\n\n");
            }
        }
        int totalObsChars = allObs.length();
        boolean reflected = false;
        String masterBody;
        if (totalObsChars <= LOSSLESS_MASTER_MAX_CHARS) {
            masterBody = "# Consolidated Chronological Observations (" + conv.sessions().size()
                    + " sessions, lossless)\n\n" + allObs.toString().trim();
        } else {
            reflected = true;
            masterBody = runReflectorPass(conv, shardBodies, llmSupplier, workers);
        }

        writeMasterFile(memDir, conv, masterBody, windows.size(), reflected);
        Files.writeString(marker, "v1 windows=" + windows.size()
                + " obsChars=" + totalObsChars
                + " masterChars=" + masterBody.length()
                + " reflected=" + reflected + "\n", StandardCharsets.UTF_8);

        double elapsedS = (System.nanoTime() - t0) / 1e9;
        System.err.printf("[memory-observer] Consolidated %s in %.1fs: %d shards (%d chars) -> master=%d chars (reflected=%s)%n",
                conv.conversationId(), elapsedS, windows.size(), totalObsChars, masterBody.length(), reflected);
        return new ConsolidationStats(windows.size(), totalObsChars, masterBody.length(), reflected, false);
    }

    private static void runObserverPass(
            List<ObservationWindow> pending,
            String[] shardBodies,
            MemoryBenchmarkRunner.MemoryConversation conv,
            Path memDir,
            ObserverLlmSupplier llmSupplier,
            int workers) throws IOException {
        long baseEpochMs = Instant.parse("2025-06-01T00:00:00Z").toEpochMilli();
        int total = pending.size();
        AtomicInteger done = new AtomicInteger(0);
        AtomicInteger nextIdx = new AtomicInteger(0);

        if (workers == 1) {
            try (JudgeLlm llm = llmSupplier.create()) {
                for (ObservationWindow w : pending) {
                    observeWindow(w, shardBodies, conv, memDir, baseEpochMs, llm, done, total);
                }
            }
            return;
        }

        ExecutorService pool = Executors.newFixedThreadPool(workers);
        List<Future<Void>> futures = new ArrayList<>(workers);
        for (int workerId = 0; workerId < workers; workerId++) {
            Callable<Void> task = () -> {
                try (JudgeLlm llm = llmSupplier.create()) {
                    while (true) {
                        int pos = nextIdx.getAndIncrement();
                        if (pos >= pending.size()) {
                            return null;
                        }
                        ObservationWindow w = pending.get(pos);
                        observeWindow(w, shardBodies, conv, memDir, baseEpochMs, llm, done, total);
                    }
                }
            };
            futures.add(pool.submit(task));
        }
        pool.shutdown();
        try {
            for (Future<Void> f : futures) {
                f.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted during memory observation", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException ioe) {
                throw ioe;
            }
            throw new IOException("Memory observation worker failed: " + cause.getMessage(), cause);
        }
    }

    private static void observeWindow(
            ObservationWindow w,
            String[] shardBodies,
            MemoryBenchmarkRunner.MemoryConversation conv,
            Path memDir,
            long baseEpochMs,
            JudgeLlm llm,
            AtomicInteger done,
            int total) throws IOException {
        String prompt = buildObserverPrompt(w, conv.sessions().size());
        String obs = llm.complete(prompt);
        if (looksLikeRefusal(obs, w.text().length())) {
            obs = llm.complete("Summarize the factual bullet points chronologically from this transcript excerpt.\n\n" + prompt);
        }
        if (obs == null || obs.isBlank() || looksLikeRefusal(obs, w.text().length())) {
            throw new IOException("Observer LLM refused or returned invalid output for window "
                    + w.index() + " (" + conv.conversationId() + "): "
                    + (obs == null ? "null" : obs.substring(0, Math.min(200, obs.length()))));
        }
        String header = "## Observations Window " + w.index()
                + " (Sessions " + w.startSession() + "-" + w.endSession()
                + ", " + w.startDate() + " to " + w.endDate() + ")\n\n";
        String body = header + obs.trim();
        shardBodies[w.index() - 1] = body;

        String shardBase = String.format(Locale.ROOT, "o%04d_obs", w.index());
        String topic = MemoryBenchmarkRunner.summarizeChunkForDescription(obs, 220);
        String desc = "Distilled observations S" + w.startSession() + "-S" + w.endSession()
                + " (" + w.startDate() + " to " + w.endDate() + ")"
                + (topic.isEmpty() ? "" : " — " + topic);
        String doc = "---\n"
                + "name: \"" + shardBase + "\"\n"
                + "description: \"" + escapeYaml(desc) + "\"\n"
                + "type: project\n"
                + "status: active\n"
                + "tags: [conversation, observation, chronology, \"window_" + w.index() + "\"]\n"
                + "---\n\n"
                + body + "\n";
        Path shardFile = memDir.resolve(shardBase + ".md");
        Files.writeString(shardFile, doc, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(shardFile, FileTime.fromMillis(baseEpochMs + w.index() * 60_000L));

        int completed = done.incrementAndGet();
        if (completed == 1 || completed % 5 == 0 || completed == total) {
            System.err.printf("[memory-observer] %s: observed %d/%d windows (S%d-S%d -> %d chars)%n",
                    conv.conversationId(), completed, total, w.startSession(), w.endSession(), body.length());
        }
    }

    private static String runReflectorPass(
            MemoryBenchmarkRunner.MemoryConversation conv,
            String[] shardBodies,
            ObserverLlmSupplier llmSupplier,
            int workers) throws IOException {
        List<String> macroBlocks = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String shard : shardBodies) {
            if (shard == null || shard.isBlank()) {
                continue;
            }
            if (cur.length() + shard.length() + 2 > REFLECTOR_BLOCK_MAX_CHARS && cur.length() > 0) {
                macroBlocks.add(cur.toString().trim());
                cur = new StringBuilder();
            }
            cur.append(shard).append("\n\n");
        }
        if (cur.length() > 0) {
            macroBlocks.add(cur.toString().trim());
        }

        String[] reflections = new String[macroBlocks.size()];
        int reflectWorkers = Math.max(1, Math.min(workers, macroBlocks.size()));
        if (reflectWorkers == 1) {
            try (JudgeLlm llm = llmSupplier.create()) {
                for (int i = 0; i < macroBlocks.size(); i++) {
                    reflections[i] = llm.complete(buildReflectorPrompt(
                            macroBlocks.get(i), i + 1, macroBlocks.size(), conv.sessions().size())).trim();
                }
            }
        } else {
            ExecutorService pool = Executors.newFixedThreadPool(reflectWorkers);
            AtomicInteger next = new AtomicInteger(0);
            List<Future<Void>> futs = new ArrayList<>(reflectWorkers);
            for (int w = 0; w < reflectWorkers; w++) {
                futs.add(pool.submit(() -> {
                    try (JudgeLlm llm = llmSupplier.create()) {
                        while (true) {
                            int idx = next.getAndIncrement();
                            if (idx >= macroBlocks.size()) {
                                return null;
                            }
                            reflections[idx] = llm.complete(buildReflectorPrompt(
                                    macroBlocks.get(idx), idx + 1, macroBlocks.size(),
                                    conv.sessions().size())).trim();
                        }
                    }
                }));
            }
            pool.shutdown();
            try {
                for (Future<Void> f : futs) {
                    f.get();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted during memory reflection", e);
            } catch (ExecutionException e) {
                throw new IOException("Reflector worker failed: " + e.getCause().getMessage(), e.getCause());
            }
        }

        StringBuilder merged = new StringBuilder();
        merged.append("# Master Chronological Reflection (").append(conv.sessions().size())
                .append(" sessions, ").append(macroBlocks.size()).append(" epochs)\n\n");
        for (int i = 0; i < reflections.length; i++) {
            if (reflections[i] != null && !reflections[i].isBlank()) {
                merged.append("## Epoch ").append(i + 1).append('/').append(reflections.length)
                        .append("\n\n").append(reflections[i]).append("\n\n");
            }
        }
        String combined = merged.toString().trim();
        // If multi-epoch reflection is still huge (>32K chars, e.g. 10M tokens), run one final synthesis pass.
        if (combined.length() > 32_000) {
            try (JudgeLlm llm = llmSupplier.create()) {
                String finalSynth = llm.complete(buildMasterSynthesisPrompt(combined, conv.sessions().size()));
                if (finalSynth != null && !finalSynth.isBlank()) {
                    return "# Master Chronological Reflection (" + conv.sessions().size()
                            + " sessions, synthesized)\n\n" + finalSynth.trim();
                }
            }
        }
        return combined;
    }

    static boolean looksLikeRefusal(String obs, int windowChars) {
        if (obs == null || obs.isBlank()) {
            return true;
        }
        String lower = obs.toLowerCase(Locale.ROOT);
        if (lower.contains("claude.md")
                || lower.contains("system-reminder")
                || lower.contains("i can't write the requested")
                || lower.contains("i can't write the observational")
                || lower.contains("not a git repository")
                || lower.contains("didn't spawn a task")) {
            return true;
        }
        return windowChars >= 4_000 && obs.trim().length() < 160 && !obs.contains("- [");
    }

    /**
     * Packs conversation sessions into bounded observation windows while preserving 100% of
     * user/human turns verbatim and trimming oversized assistant tutorial boilerplate.
     */
    static List<ObservationWindow> buildObservationWindows(
            MemoryBenchmarkRunner.MemoryConversation conv, int maxWindowChars) {
        long rawChars = 0;
        for (MemoryBenchmarkRunner.MemorySession s : conv.sessions()) {
            for (MemoryBenchmarkRunner.Turn t : s.turns()) {
                if (t.text() != null) {
                    rawChars += t.text().length();
                }
            }
        }
        // For ultra-long (10M-token) chats, tighten assistant tutorial truncation so observation stays
        // fast (~140 windows vs 395) while still preserving 100% of user turns verbatim.
        int asstHead = rawChars > 6_000_000L ? 260 : ASSISTANT_TURN_HEAD_CHARS;
        int asstTail = rawChars > 6_000_000L ? 100 : ASSISTANT_TURN_TAIL_CHARS;

        List<ObservationWindow> windows = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int winStartSession = -1;
        int winEndSession = -1;
        String winStartDate = "";
        String winEndDate = "";

        for (MemoryBenchmarkRunner.MemorySession s : conv.sessions()) {
            String dateLabel = (s.date() == null || s.date().isBlank()) ? ("S" + s.index()) : s.date();
            String sessionHeader = "### Session " + s.index() + " (" + s.sessionId() + ") — Date: " + dateLabel + "\n";

            List<String> renderedTurns = new ArrayList<>(s.turns().size());
            for (MemoryBenchmarkRunner.Turn t : s.turns()) {
                String sp = t.speaker() == null ? "user" : t.speaker().trim();
                String text = t.text() == null ? "" : t.text().trim();
                if (text.isEmpty()) {
                    continue;
                }
                boolean isAssistant = sp.equalsIgnoreCase("assistant") || sp.equalsIgnoreCase("system");
                if (isAssistant && text.length() > asstHead + asstTail + 40) {
                    text = text.substring(0, asstHead).trim()
                            + "\n[...omitted assistant code/prose...]\n"
                            + text.substring(text.length() - asstTail).trim();
                }
                String label = isAssistant ? "Assistant" : (sp.equalsIgnoreCase("user") ? "User" : sp);
                String idPart = (t.diaId() != null && !t.diaId().isBlank()) ? ("[" + t.diaId() + "] ") : "";
                renderedTurns.add(idPart + label + ": " + text);
            }

            if (renderedTurns.isEmpty()) {
                continue;
            }

            boolean wroteSessionHeaderInCur = false;
            for (String turnLine : renderedTurns) {
                int addition = (wroteSessionHeaderInCur ? 0 : sessionHeader.length()) + turnLine.length() + 1;
                if (cur.length() + addition > maxWindowChars && cur.length() > 0) {
                    windows.add(new ObservationWindow(
                            windows.size() + 1, winStartSession, winEndSession,
                            winStartDate, winEndDate, cur.toString().trim()));
                    cur = new StringBuilder();
                    winStartSession = -1;
                    wroteSessionHeaderInCur = false;
                }
                if (winStartSession < 0) {
                    winStartSession = s.index();
                    winStartDate = dateLabel;
                }
                if (!wroteSessionHeaderInCur) {
                    cur.append(sessionHeader);
                    wroteSessionHeaderInCur = true;
                }
                cur.append(turnLine).append('\n');
                winEndSession = s.index();
                winEndDate = dateLabel;
            }
            cur.append('\n');
        }
        if (cur.length() > 0 && winStartSession >= 0) {
            windows.add(new ObservationWindow(
                    windows.size() + 1, winStartSession, winEndSession,
                    winStartDate, winEndDate, cur.toString().trim()));
        }
        return windows;
    }

    private static String buildObserverPrompt(ObservationWindow w, int totalSessions) {
        return "Please distill the following archived conversation transcript excerpt "
                + "(Sessions " + w.startSession() + "-" + w.endSession() + " of " + totalSessions
                + ", dates " + w.startDate() + " to " + w.endDate() + ") into a dense, factual, "
                + "strictly chronological bullet log.\n\n"
                + "Formatting requirements:\n"
                + "1. Prefix every bullet with `[Date | S<session> | <turnId if shown>]` in chronological order.\n"
                + "2. Preserve EVERY concrete fact with exact wording/values: dates, deadlines, sprint dates, durations, "
                + "numbers, metrics, latencies, memory/QPS/count figures, versions, ports, tools/libraries, schema tables/columns/fields, "
                + "filenames, errors, people/entities, and decisions.\n"
                + "3. Preserve EVERY progression step / aspect / milestone the user raised in exact order.\n"
                + "4. Flag updates with `[UPDATE: ...]` showing both the old and new value/date when a plan, "
                + "deadline, metric, or preference changes.\n"
                + "5. Flag standing user preferences or standing instructions with `[PREF]` or `[INSTRUCTION]`.\n"
                + "6. Flag user denials or contradictions with `[CONTRADICTION/DENIAL]`, preserving exact wording "
                + "(e.g. 'never used X' or 'never did Y') alongside any conflicting action.\n"
                + "7. Only report facts explicitly present in the transcript; omit generic assistant tutorial prose.\n"
                + "8. Output ONLY the markdown bullet list (~600-1400 words max, no preamble).\n\n"
                + "<transcript>\n"
                + w.text()
                + "\n</transcript>";
    }

    private static String buildReflectorPrompt(String block, int epoch, int totalEpochs, int totalSessions) {
        return "You are a Reflective Memory consolidator. Compress Epoch " + epoch + " of " + totalEpochs
                + " (from a " + totalSessions + "-session conversation) into a high-density chronological summary "
                + "that preserves:\n"
                + "- Exact chronological timeline of major phases, milestones, and topics discussed (with dates & session numbers)\n"
                + "- Every standing user preference and standing instruction (`[PREF]` / `[INSTRUCTION]`)\n"
                + "- Every updated deadline, metric, count, port, version, schema/column, and stack decision (`[UPDATE]`)\n"
                + "- Every user denial or contradiction (`[CONTRADICTION/DENIAL]`)\n"
                + "- Every distinct entity/component/project count or target mentioned across sessions\n"
                + "Keep it strictly grounded (never invent details) and concise (~1,200-1,800 words).\n\n"
                + "=== Epoch Observations ===\n"
                + block;
    }

    private static String buildMasterSynthesisPrompt(String epochReflections, int totalSessions) {
        return "Synthesize these chronological epoch reflections from a " + totalSessions
                + "-session conversation into ONE unified, strictly chronological Master Memory Log (~3,500-4,500 words max).\n"
                + "Preserve:\n"
                + "1. Exact chronological order of all major themes, milestones, and dated events from Session 1 to Session " + totalSessions + ".\n"
                + "2. All standing preferences (`[PREF]`) and standing instructions (`[INSTRUCTION]`) with their dates.\n"
                + "3. All knowledge updates (`[UPDATE]`) showing earliest -> latest values with exact dates.\n"
                + "4. All user contradictions / 'never' statements (`[CONTRADICTION/DENIAL]`) with dates/sessions.\n"
                + "5. All exact numbers, deadlines, versions, ports, counts, and named entities.\n"
                + "Never invent facts not present below.\n\n"
                + epochReflections;
    }

    private static void writeMasterFile(
            Path memDir, MemoryBenchmarkRunner.MemoryConversation conv,
            String body, int windows, boolean reflected) throws IOException {
        String doc = "---\n"
                + "name: \"observations_master\"\n"
                + "description: \"Master consolidated chronological observations across all "
                + conv.sessions().size() + " sessions (" + windows + " windows, reflected=" + reflected + ")\"\n"
                + "type: project\n"
                + "status: active\n"
                + "tags: [conversation, observation, master, reflection]\n"
                + "---\n\n"
                + body + "\n";
        Files.writeString(memDir.resolve(MASTER_FILE_NAME), doc, StandardCharsets.UTF_8);
    }

    static String shardFileName(int index) {
        return String.format(Locale.ROOT, "o%04d_obs.md", index);
    }

    static String stripFrontmatter(String text) {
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

    private static String escapeYaml(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
    }

    // -------------------------------------------------------------------------
    // Temporal-Range Retrieval Over Dated Observation Shards (Zero-LLM)
    // -------------------------------------------------------------------------

    private static final Pattern ISO_DATE_RE = Pattern.compile("\\b(20\\d{2})[-/](\\d{1,2})[-/](\\d{1,2})\\b");
    private static final Pattern MONTH_DAY_YEAR_RE = Pattern.compile(
            "(?i)\\b(Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|Jun(?:e)?|Jul(?:y)?|Aug(?:ust)?|Sep(?:t(?:ember)?)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)[.\\s-]+(\\d{1,2})(?:st|nd|rd|th)?,?\\s*[-\\s]?\\s*(20\\d{2})\\b");
    private static final Pattern SHARD_HEADER_DATE_RE = Pattern.compile(
            "##\\s+Observations Window\\s+\\d+\\s+\\(Sessions\\s+\\d+-\\d+,\\s*([^\\)]+?)\\s+to\\s+([^\\)]+?)\\)");

    /**
     * Parses explicit calendar dates mentioned in a query or shard header (ISO {@code YYYY-MM-DD},
     * {@code Month-DD-YYYY}, or {@code Month DD, YYYY} / {@code Mon DD, YYYY}).
     */
    static List<LocalDate> extractDates(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<LocalDate> dates = new ArrayList<>();
        Matcher iso = ISO_DATE_RE.matcher(text);
        while (iso.find()) {
            try {
                dates.add(LocalDate.of(
                        Integer.parseInt(iso.group(1)),
                        Integer.parseInt(iso.group(2)),
                        Integer.parseInt(iso.group(3))));
            } catch (Exception ignored) {
            }
        }
        Matcher md = MONTH_DAY_YEAR_RE.matcher(text);
        while (md.find()) {
            try {
                int month = parseMonth(md.group(1));
                int day = Integer.parseInt(md.group(2));
                int year = Integer.parseInt(md.group(3));
                if (month >= 1 && month <= 12) {
                    dates.add(LocalDate.of(year, month, day));
                }
            } catch (Exception ignored) {
            }
        }
        dates.sort(Comparator.naturalOrder());
        return dates;
    }

    private static int parseMonth(String raw) {
        String m = raw.toLowerCase(Locale.ROOT);
        if (m.startsWith("jan")) return 1;
        if (m.startsWith("feb")) return 2;
        if (m.startsWith("mar")) return 3;
        if (m.startsWith("apr")) return 4;
        if (m.startsWith("may")) return 5;
        if (m.startsWith("jun")) return 6;
        if (m.startsWith("jul")) return 7;
        if (m.startsWith("aug")) return 8;
        if (m.startsWith("sep")) return 9;
        if (m.startsWith("oct")) return 10;
        if (m.startsWith("nov")) return 11;
        if (m.startsWith("dec")) return 12;
        return -1;
    }

    /**
     * When a query cites one or more calendar dates (e.g. "Aug 1 to Oct 22, 2024" or "November 5, 2024"),
     * scans the conversation's dated {@code oNNNN_obs.md} shards and returns chronologically ordered
     * observation shards overlapping that temporal window (uniformly sampled within {@code maxChars}
     * if the matching window spans many shards).
     */
    public static String selectDateMatchedObservationShards(Path convDir, String query, int maxChars)
            throws IOException {
        if (convDir == null || maxChars <= 0) {
            return "";
        }
        List<LocalDate> qDates = extractDates(query);
        if (qDates.isEmpty()) {
            return "";
        }
        LocalDate qStart = qDates.size() >= 2 ? qDates.get(0).minusDays(1) : qDates.get(0).minusDays(4);
        LocalDate qEnd = qDates.size() >= 2 ? qDates.get(qDates.size() - 1).plusDays(1) : qDates.get(0).plusDays(4);

        Path memDir = convDir.resolve(".kompile").resolve("memory");
        if (!Files.isDirectory(memDir)) {
            return "";
        }
        List<Path> shardFiles;
        try (var s = Files.list(memDir)) {
            shardFiles = s.filter(p -> p.getFileName().toString().matches("o\\d{4}_obs\\.md"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        }
        if (shardFiles.isEmpty()) {
            return "";
        }

        List<String> matched = new ArrayList<>();
        for (Path p : shardFiles) {
            String raw = Files.readString(p, StandardCharsets.UTF_8);
            String body = stripFrontmatter(raw);
            Matcher hm = SHARD_HEADER_DATE_RE.matcher(body);
            if (!hm.find()) {
                continue;
            }
            List<LocalDate> sDates = extractDates(hm.group(1));
            List<LocalDate> eDates = extractDates(hm.group(2));
            if (sDates.isEmpty() && eDates.isEmpty()) {
                continue;
            }
            LocalDate shardStart = !sDates.isEmpty() ? sDates.get(0) : eDates.get(0);
            LocalDate shardEnd = !eDates.isEmpty() ? eDates.get(eDates.size() - 1) : shardStart;
            if (!shardEnd.isBefore(qStart) && !shardStart.isAfter(qEnd)) {
                matched.add(body.trim());
            }
        }
        if (matched.isEmpty()) {
            return "";
        }

        int totalLen = 0;
        for (String m : matched) {
            totalLen += m.length() + 2;
        }
        if (totalLen <= maxChars) {
            return String.join("\n\n", matched);
        }

        // Uniformly condense each matching shard proportionally so EVERY date in the window is covered.
        int perShardCap = Math.max(800, (maxChars - matched.size() * 4) / matched.size());
        StringBuilder out = new StringBuilder(maxChars);
        for (String m : matched) {
            String piece = m.length() <= perShardCap
                    ? m
                    : MemoryBenchmarkRunner.safePrefix(m, perShardCap).trim() + "\n[...window truncated...]";
            if (out.length() + piece.length() + 2 > maxChars && out.length() > 0) {
                break;
            }
            out.append(piece).append("\n\n");
        }
        return out.toString().trim();
    }
}
