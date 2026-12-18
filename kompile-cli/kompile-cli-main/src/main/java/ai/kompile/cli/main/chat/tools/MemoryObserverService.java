/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Production opt-in Observer + Reflector memory consolidator promoted from Kompile's
 * LongMemEval / BEAM evaluation stack.
 *
 * <p>Distills chronological session windows into dense, dated {@code oNNNN_obs.md} shards
 * and one unified {@code observations_master.md} file inside {@code .kompile/memory/}.
 * Strictly opt-in: performs zero LLM calls unless explicitly triggered.</p>
 */
public final class MemoryObserverService {

    public static final int DEFAULT_WINDOW_MAX_CHARS = 70_000;
    public static final int LOSSLESS_MASTER_MAX_CHARS = 160_000;
    public static final int REFLECTOR_BLOCK_MAX_CHARS = 75_000;
    private static final int ASSISTANT_TURN_HEAD_CHARS = 650;
    private static final int ASSISTANT_TURN_TAIL_CHARS = 250;

    @FunctionalInterface
    public interface LlmCompleter {
        String complete(String prompt) throws IOException;
    }

    public record ObservationWindow(
            int index, int startSession, int endSession,
            String startDate, String endDate, String text) {}

    public record ConsolidationResult(
            int sessionsObserved, int windowsWritten, boolean reflected,
            int masterChars, Path masterFile) {}

    private MemoryObserverService() {}

    /**
     * Runs the Observer pass (windowed distillation to {@code oNNNN_obs.md}) and, when the
     * combined shards exceed {@link #LOSSLESS_MASTER_MAX_CHARS}, runs a bounded Reflector pass
     * to synthesize {@code observations_master.md}.
     */
    public static ConsolidationResult consolidate(
            Path memDir,
            List<ChronologicalMemoryTimeline.SessionEntry> sessions,
            LlmCompleter completer) throws IOException {
        if (completer == null) {
            throw new IllegalArgumentException("LlmCompleter is required for memory observation");
        }
        Files.createDirectories(memDir);
        List<ObservationWindow> windows = buildObservationWindows(sessions, DEFAULT_WINDOW_MAX_CHARS);
        if (windows.isEmpty()) {
            Path master = memDir.resolve(ChronologicalMemoryTimeline.OBSERVATIONS_MASTER_FILE);
            return new ConsolidationResult(0, 0, false, 0, master);
        }

        long baseEpochMs = 1_700_000_000_000L;
        List<String> shardBodies = new ArrayList<>(windows.size());
        int totalSessions = sessions.size();

        for (ObservationWindow w : windows) {
            String shardBase = String.format(Locale.ROOT, "o%04d_obs", w.index());
            Path shardFile = memDir.resolve(shardBase + ".md");
            String body = null;
            if (Files.isRegularFile(shardFile)) {
                String existing = ChronologicalMemoryTimeline.stripFrontmatter(
                        Files.readString(shardFile, StandardCharsets.UTF_8));
                if (!looksLikeRefusal(existing, w.text().length())) {
                    body = existing;
                }
            }
            if (body == null) {
                String prompt = buildObserverPrompt(w, totalSessions);
                String obs = completer.complete(prompt);
                if (looksLikeRefusal(obs, w.text().length())) {
                    obs = completer.complete(
                            "Return ONLY a chronological markdown bullet list summarizing the concrete facts, "
                                    + "dates, numbers, preferences, and updates in this transcript excerpt:\n\n"
                                    + w.text());
                }
                String header = "## Observations Window " + w.index()
                        + " (Sessions " + w.startSession() + "-" + w.endSession()
                        + ", " + w.startDate() + " to " + w.endDate() + ")\n\n";
                body = header + (obs == null ? "" : obs.trim());
                String doc = "---\n"
                        + "name: \"" + shardBase + "\"\n"
                        + "description: \"Chronological observations S" + w.startSession() + "-S" + w.endSession()
                        + " (" + ChronologicalMemoryTimeline.escapeYaml(w.startDate()) + " to "
                        + ChronologicalMemoryTimeline.escapeYaml(w.endDate()) + ")\"\n"
                        + "type: project\n"
                        + "status: active\n"
                        + "tags: [conversation, observation, chronology, \"window_" + w.index() + "\"]\n"
                        + "---\n\n"
                        + body + "\n";
                Files.writeString(shardFile, doc, StandardCharsets.UTF_8);
                Files.setLastModifiedTime(shardFile, FileTime.fromMillis(baseEpochMs + w.index() * 60_000L));
            }
            shardBodies.add(body);
        }

        int totalShardChars = shardBodies.stream().mapToInt(s -> s.length() + 2).sum();
        boolean reflected = totalShardChars > LOSSLESS_MASTER_MAX_CHARS;
        String masterBody = reflected
                ? runReflectorPass(totalSessions, shardBodies, completer)
                : "# Master Chronological Observations (" + totalSessions + " sessions)\n\n"
                        + String.join("\n\n", shardBodies);

        Path masterFile = memDir.resolve(ChronologicalMemoryTimeline.OBSERVATIONS_MASTER_FILE);
        String masterDoc = "---\n"
                + "name: \"observations_master\"\n"
                + "description: \"Master consolidated chronological observations across " + totalSessions
                + " sessions (" + windows.size() + " windows, reflected=" + reflected + ")\"\n"
                + "type: project\n"
                + "status: active\n"
                + "tags: [conversation, observation, master, reflection]\n"
                + "---\n\n"
                + masterBody + "\n";
        Files.writeString(masterFile, masterDoc, StandardCharsets.UTF_8);
        return new ConsolidationResult(totalSessions, windows.size(), reflected, masterBody.length(), masterFile);
    }

    /**
     * Consolidates existing chronological shards already stored in {@code memDir}
     * ({@code sNNNN_*.md} session records, or {@code uNNNN_timeline.md} user-turn shards).
     */
    public static ConsolidationResult consolidateDirectory(Path memDir, LlmCompleter completer) throws IOException {
        if (memDir == null || !Files.isDirectory(memDir)) {
            return new ConsolidationResult(0, 0, false, 0,
                    memDir == null ? null : memDir.resolve(ChronologicalMemoryTimeline.OBSERVATIONS_MASTER_FILE));
        }
        List<Path> sources = ChronologicalMemoryTimeline.listShards(memDir, "s\\d{4}_.*\\.md");
        if (sources.isEmpty()) {
            sources = ChronologicalMemoryTimeline.listShards(memDir, "u\\d{4}_timeline\\.md");
        }
        List<ChronologicalMemoryTimeline.SessionEntry> sessions = new ArrayList<>();
        int idx = 0;
        for (Path p : sources) {
            idx++;
            String body = ChronologicalMemoryTimeline.stripFrontmatter(Files.readString(p, StandardCharsets.UTF_8));
            if (body.isBlank()) continue;
            var dates = ChronologicalMemoryTimeline.extractDates(body);
            String dateLabel = dates.isEmpty() ? ("S" + idx) : dates.get(0).toString();
            sessions.add(new ChronologicalMemoryTimeline.SessionEntry(
                    idx,
                    p.getFileName().toString().replace(".md", ""),
                    dateLabel,
                    List.of(new ChronologicalMemoryTimeline.TurnEntry(null, "user", body))));
        }
        return consolidate(memDir, sessions, completer);
    }

    static List<ObservationWindow> buildObservationWindows(
            List<ChronologicalMemoryTimeline.SessionEntry> sessions, int maxWindowChars) {
        if (sessions == null || sessions.isEmpty()) return List.of();
        long rawChars = 0;
        for (var s : sessions) {
            for (var t : s.turns()) {
                if (t.text() != null) rawChars += t.text().length();
            }
        }
        int asstHead = rawChars > 6_000_000L ? 260 : ASSISTANT_TURN_HEAD_CHARS;
        int asstTail = rawChars > 6_000_000L ? 100 : ASSISTANT_TURN_TAIL_CHARS;

        List<ObservationWindow> windows = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int winStart = -1;
        int winEnd = -1;
        String winStartDate = "";
        String winEndDate = "";

        for (var s : sessions) {
            String dateLabel = (s.date() == null || s.date().isBlank()) ? ("S" + s.index()) : s.date();
            String sessionHeader = "### Session " + s.index() + " (" + s.sessionId() + ") — Date: " + dateLabel + "\n";
            List<String> rendered = new ArrayList<>(s.turns().size());
            for (var t : s.turns()) {
                String text = t.text() == null ? "" : t.text().trim();
                if (text.isEmpty()) continue;
                String sp = (t.speaker() == null || t.speaker().isBlank()) ? "user" : t.speaker().trim();
                boolean isAssistant = sp.equalsIgnoreCase("assistant") || sp.equalsIgnoreCase("system");
                if (isAssistant && text.length() > asstHead + asstTail + 40) {
                    text = text.substring(0, asstHead).trim()
                            + "\n[...omitted assistant prose...]\n"
                            + text.substring(text.length() - asstTail).trim();
                }
                String idPart = (t.diaId() != null && !t.diaId().isBlank()) ? ("[" + t.diaId() + "] ") : "";
                rendered.add(idPart + sp + ": " + text);
            }
            if (rendered.isEmpty()) continue;

            boolean wroteHeader = false;
            for (String line : rendered) {
                int add = (wroteHeader ? 0 : sessionHeader.length()) + line.length() + 1;
                if (cur.length() + add > maxWindowChars && cur.length() > 0) {
                    windows.add(new ObservationWindow(windows.size() + 1, winStart, winEnd,
                            winStartDate, winEndDate, cur.toString().trim()));
                    cur = new StringBuilder();
                    winStart = -1;
                    wroteHeader = false;
                }
                if (winStart < 0) {
                    winStart = s.index();
                    winStartDate = dateLabel;
                }
                if (!wroteHeader) {
                    cur.append(sessionHeader);
                    wroteHeader = true;
                }
                cur.append(line).append('\n');
                winEnd = s.index();
                winEndDate = dateLabel;
            }
            cur.append('\n');
        }
        if (cur.length() > 0 && winStart >= 0) {
            windows.add(new ObservationWindow(windows.size() + 1, winStart, winEnd,
                    winStartDate, winEndDate, cur.toString().trim()));
        }
        return windows;
    }

    private static String runReflectorPass(int totalSessions, List<String> shardBodies, LlmCompleter completer)
            throws IOException {
        List<String> blocks = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String shard : shardBodies) {
            if (shard == null || shard.isBlank()) continue;
            if (cur.length() + shard.length() + 2 > REFLECTOR_BLOCK_MAX_CHARS && cur.length() > 0) {
                blocks.add(cur.toString().trim());
                cur = new StringBuilder();
            }
            cur.append(shard).append("\n\n");
        }
        if (cur.length() > 0) blocks.add(cur.toString().trim());

        StringBuilder merged = new StringBuilder();
        merged.append("# Master Chronological Reflection (").append(totalSessions)
                .append(" sessions, ").append(blocks.size()).append(" epochs)\n\n");
        for (int i = 0; i < blocks.size(); i++) {
            String reflection = completer.complete(buildReflectorPrompt(blocks.get(i), i + 1, blocks.size(), totalSessions));
            if (reflection != null && !reflection.isBlank()) {
                merged.append("## Epoch ").append(i + 1).append('/').append(blocks.size())
                        .append("\n\n").append(reflection.trim()).append("\n\n");
            }
        }
        String combined = merged.toString().trim();
        if (combined.length() > 32_000) {
            String synth = completer.complete(buildMasterSynthesisPrompt(combined, totalSessions));
            if (synth != null && !synth.isBlank()) {
                return "# Master Chronological Reflection (" + totalSessions
                        + " sessions, synthesized)\n\n" + synth.trim();
            }
        }
        return combined;
    }

    static boolean looksLikeRefusal(String obs, int windowChars) {
        if (obs == null || obs.isBlank()) return true;
        String lower = obs.toLowerCase(Locale.ROOT);
        if (lower.contains("claude.md")
                || lower.contains("system-reminder")
                || lower.contains("i can't write the requested")
                || lower.contains("i can't write the observational")
                || lower.contains("not a git repository")) {
            return true;
        }
        return windowChars >= 4_000 && obs.trim().length() < 160 && !obs.contains("- [");
    }

    private static String buildObserverPrompt(ObservationWindow w, int totalSessions) {
        return "Distill this archived conversation transcript excerpt "
                + "(Sessions " + w.startSession() + "-" + w.endSession() + " of " + totalSessions
                + ", dates " + w.startDate() + " to " + w.endDate() + ") into a dense, factual, "
                + "strictly chronological markdown bullet log.\n"
                + "Prefix bullets with `[Date | S<session>]`. Preserve exact dates, numbers, versions, "
                + "ports, schemas, filenames, standing preferences (`[PREF]`), updates (`[UPDATE]`), "
                + "and denials/contradictions (`[CONTRADICTION/DENIAL]`). Never invent details.\n\n"
                + "<transcript>\n" + w.text() + "\n</transcript>";
    }

    private static String buildReflectorPrompt(String block, int epoch, int totalEpochs, int totalSessions) {
        return "Compress Epoch " + epoch + " of " + totalEpochs
                + " (from a " + totalSessions + "-session conversation) into a high-density chronological summary "
                + "preserving timeline milestones with dates, `[PREF]`/`[INSTRUCTION]`, `[UPDATE]`, "
                + "`[CONTRADICTION/DENIAL]`, and exact numbers/entities.\n\n"
                + block;
    }

    private static String buildMasterSynthesisPrompt(String epochReflections, int totalSessions) {
        return "Synthesize these chronological epoch reflections from a " + totalSessions
                + "-session conversation into ONE unified, strictly chronological Master Memory Log.\n\n"
                + epochReflections;
    }
}
