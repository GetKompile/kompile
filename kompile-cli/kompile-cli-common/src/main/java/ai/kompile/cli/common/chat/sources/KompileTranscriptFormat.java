/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package ai.kompile.cli.common.chat.sources;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Shared reader/writer for Kompile's human-readable transcript format.
 *
 * <p>Every physical message line is role-prefixed so multiline and
 * multi-paragraph content round-trips without relying on blank-line heuristics.
 * The reader remains compatible with legacy transcripts where only the first
 * user line was prefixed and assistant content was unprefixed.</p>
 */
public final class KompileTranscriptFormat {

    private static final String USER_PREFIX = "> ";
    private static final String ASSISTANT_PREFIX = "< ";
    // Existing readers already skip [tool:...] metadata. It is not a message or a ledger.
    public static final String PRODUCT_DISPLAY_PREFIX = "[tool:product-display] ";
    /** Per-turn timestamp metadata line written immediately before role-prefixed content. */
    public static final String TIME_PREFIX = "[time:";
    /** Per-turn assistant reasoning/thinking lines written immediately before answer lines. */
    public static final String THINKING_PREFIX = "[thinking] ";
    /** Structured compaction divider metadata line written for rich UI display; excluded from model history. */
    public static final String COMPACTION_PREFIX = "[compaction] ";

    private KompileTranscriptFormat() {
    }

    /**
     * Write a single-line structured compaction divider entry into the transcript so rich UI views
     * render persistent compaction boundaries across transcript polls and page reloads while
     * model-facing {@link #readTurns(Path)} ignores it.
     */
    public static void writeCompaction(PrintWriter writer, String jsonPayload, Instant timestamp) {
        if (writer == null || jsonPayload == null || jsonPayload.isBlank()) {
            return;
        }
        String singleLine = jsonPayload.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ').trim();
        if (timestamp != null) {
            writer.println(TIME_PREFIX + timestamp.truncatedTo(ChronoUnit.SECONDS) + "]");
        }
        writer.println(COMPACTION_PREFIX + singleLine);
        writer.println();
    }

    public static void writeTurn(PrintWriter writer, String role, String content) {
        writeTurn(writer, role, content, null, Instant.now());
    }

    public static void writeTurn(PrintWriter writer, String role, String content, Instant timestamp) {
        writeTurn(writer, role, content, null, timestamp);
    }

    public static void writeTurn(PrintWriter writer, String role, String content,
                                 String thinking, Instant timestamp) {
        if (writer == null) {
            return;
        }
        String normalizedRole = role == null ? "" : role.trim().toLowerCase(Locale.ROOT);
        String prefix = "user".equals(normalizedRole) ? USER_PREFIX : ASSISTANT_PREFIX;
        String normalizedContent = content == null
                ? ""
                : content.replace("\r\n", "\n").replace('\r', '\n');
        String normalizedThinking = ("assistant".equals(normalizedRole) && thinking != null && !thinking.isBlank())
                ? thinking.replace("\r\n", "\n").replace('\r', '\n').trim()
                : null;

        if (timestamp != null) {
            writer.println(TIME_PREFIX + timestamp.truncatedTo(ChronoUnit.SECONDS) + "]");
        }
        if (normalizedThinking != null) {
            for (String line : normalizedThinking.split("\n", -1)) {
                writer.println(THINKING_PREFIX + line);
            }
        }
        if (!normalizedContent.isEmpty() || normalizedThinking == null) {
            for (String line : normalizedContent.split("\n", -1)) {
                writer.println(prefix + line);
            }
        }
        writer.println();
    }

    public static List<ChatTurn> readTurns(Path file) throws IOException {
        // Display metadata, compaction dividers, and thinking blocks are never restored into model-facing ChatTurn content.
        return parseTurns(file, null).stream()
                .filter(turn -> !"compaction".equalsIgnoreCase(turn.display().role()))
                .filter(turn -> turn.display().content() != null && !turn.display().content().isBlank())
                .map(turn -> new ChatTurn(turn.display().role(), turn.display().content(), turn.timestamp()))
                .toList();
    }

    /** Read turns with persisted per-turn thinking blocks and compaction dividers for rich UI display. */
    public static List<ChatSourceAdapter.RichTurn> readRichTurns(Path file) throws IOException {
        return parseTurns(file, null).stream()
                .filter(turn -> (turn.display().content() != null && !turn.display().content().isBlank())
                        || (turn.thinking() != null && !turn.thinking().isBlank()))
                .map(turn -> new ChatSourceAdapter.RichTurn(
                        turn.display().role(),
                        turn.display().content() == null ? "" : turn.display().content(),
                        turn.thinking(),
                        List.of(),
                        turn.timestamp(),
                        false))
                .toList();
    }

    /** Uses the canonical parser; metadata is scoped to the very same assistant record. */
    public static List<ProductDisplayTurn> readProductDisplayTurns(Path file, String sessionId) throws IOException {
        return parseTurns(file, sessionId).stream()
                .filter(turn -> !"compaction".equalsIgnoreCase(turn.display().role()))
                .map(ParsedTurn::display)
                .toList();
    }

    private static List<ParsedTurn> parseTurns(Path file, String sessionId) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            return List.of();
        }

        List<ParsedTurn> turns = new ArrayList<>();
        ParserState state = new ParserState(sessionId);
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith(PRODUCT_DISPLAY_PREFIX)) {
                    if (sessionId != null) state.displayMetadata(line.substring(PRODUCT_DISPLAY_PREFIX.length()), turns);
                    continue;
                }
                if (line.startsWith(TIME_PREFIX) && line.endsWith("]")) {
                    state.recordTimestamp(parseTimestamp(line), turns);
                    continue;
                }
                if (line.startsWith(COMPACTION_PREFIX)) {
                    String payload = line.substring(COMPACTION_PREFIX.length()).trim();
                    if (!payload.isEmpty()) {
                        state.startRole("compaction", turns);
                        state.appendLine(payload);
                        state.flush(turns);
                    }
                    continue;
                }
                if (isPrefixed(line, THINKING_PREFIX)) {
                    if ("assistant".equals(state.role) && state.pendingBlankLines > 0) {
                        state.flush(turns);
                    }
                    state.startRole("assistant", turns);
                    state.appendThinkingLine(unprefix(line, THINKING_PREFIX));
                    continue;
                }
                if (isNonMessageLine(line)) {
                    if (line.startsWith("[agent:")) {
                        state.startRole("assistant", turns);
                    }
                    continue;
                }

                if (isPrefixed(line, USER_PREFIX)) {
                    state.startRole("user", turns);
                    state.appendLine(unprefix(line, USER_PREFIX));
                    continue;
                }

                if (isPrefixed(line, ASSISTANT_PREFIX)) {
                    if ("assistant".equals(state.role) && state.pendingBlankLines > 0) {
                        state.flush(turns);
                    }
                    state.startRole("assistant", turns);
                    state.appendLine(unprefix(line, ASSISTANT_PREFIX));
                    continue;
                }

                if (line.isBlank()) {
                    if ("user".equals(state.role)) {
                        state.flush(turns);
                    } else if ("assistant".equals(state.role) && (state.lineCount > 0 || state.thinkingLineCount > 0)) {
                        state.pendingBlankLines++;
                    }
                    continue;
                }

                if (state.role == null) {
                    state.startRole("assistant", turns);
                }
                state.appendPendingBlankLines();
                state.appendLine(line);
            }
        }
        state.flush(turns);
        return List.copyOf(turns);
    }

    private static Instant parseTimestamp(String line) {
        String raw = line.substring(TIME_PREFIX.length(), line.length() - 1).trim();
        if (raw.isEmpty()) return null;
        try {
            return Instant.parse(raw);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static int countTurns(Path file) throws IOException {
        return readTurns(file).size();
    }

    /** The {@code [system]} event recording that a vendor session's turns were copied into a transcript. */
    public static String carriedOverEvent(String source, String nativeSessionId) {
        return "Carried over from " + source + " session " + nativeSessionId;
    }

    /** True when {@code file} already holds the turns of that vendor session. */
    public static boolean carriesOver(Path file, String source, String nativeSessionId) throws IOException {
        String marker = "[system] " + carriedOverEvent(source, nativeSessionId);
        return hasLine(file, line -> line.equals(marker));
    }

    /** True when {@code file} holds the turns of any vendor session. */
    public static boolean carriesOverAny(Path file) throws IOException {
        return hasLine(file, line -> line.startsWith("[system] Carried over from "));
    }

    private static boolean hasLine(Path file, java.util.function.Predicate<String> match) throws IOException {
        if (file == null || !Files.isRegularFile(file)) return false;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (match.test(line)) return true;
            }
        }
        return false;
    }

    /** Explicit renames live beside the transcript so a running writer is never rewritten. */
    public static String readTitleOverride(Path file) throws IOException {
        if (file == null) return null;
        Path titleFile = file.resolveSibling(file.getFileName() + ".title");
        return Files.isRegularFile(titleFile) ? normalizeTitle(Files.readString(titleFile, StandardCharsets.UTF_8)) : null;
    }

    public static String normalizeTitle(String title) {
        if (title == null) return null;
        String normalized = title.replaceAll("[\\p{Cntrl}]", " ").strip().replaceAll("\\s+", " ");
        return normalized.isEmpty() ? null : normalized;
    }

    public static String writeTitleOverride(Path file, String title) throws IOException {
        String normalized = normalizeTitle(title);
        if (normalized == null) throw new IllegalArgumentException("Session title must not be blank");
        Path destination = file.resolveSibling(file.getFileName() + ".title");
        Files.createDirectories(destination.getParent());
        Path temporary = Files.createTempFile(destination.getParent(), ".chat-title-", ".tmp");
        try {
            Files.writeString(temporary, normalized, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, destination, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { Files.deleteIfExists(temporary); }
        return normalized;
    }

    /** Header metadata plus non-blank turn count read in a single pass. */
    public record SummaryMetadata(Header header, int turnCount) { }

    /**
     * Reads header metadata and counts non-blank turns in one pass without retaining
     * full turn body strings. Matches {@link #readHeader(Path)} + {@link #countTurns(Path)}.
     */
    public static SummaryMetadata readSummaryMetadata(Path file) throws IOException {
        String started = null;
        String agent = "";
        String workingDirectory = null;
        String title = "";
        if (file == null || !Files.isRegularFile(file)) {
            String override = readTitleOverride(file);
            return new SummaryMetadata(
                    new Header(started, agent, workingDirectory, override == null ? "(untitled)" : override), 0);
        }

        int turnCount = 0;
        String role = null;
        int lineCount = 0;
        int pendingBlankLines = 0;
        boolean hasNonBlank = false;

        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            boolean metadataWindow = true;
            boolean reminders = false;
            boolean enforcer = false;
            boolean userPrompt = false;
            while ((line = reader.readLine()) != null) {
                // Header/title tracking (mirrors readHeaderAndHarvested).
                if (line.startsWith("[title] ")) {
                    String explicit = line.substring(8).strip();
                    if (!explicit.isEmpty()) title = explicit;
                } else if (line.startsWith("> ")) {
                    metadataWindow = false;
                    String candidate = line.substring(2).strip();
                    if (candidate.startsWith("<kompile_reminders>")) {
                        reminders = !candidate.contains("</kompile_reminders>");
                    } else if (reminders) {
                        if (candidate.startsWith("</kompile_reminders>")) reminders = false;
                    } else if (title.isEmpty() && !candidate.isEmpty()
                            && !candidate.startsWith("<local-command-") && !candidate.startsWith("<command-")) {
                        if (candidate.startsWith("# Enforcer-Controlled Task")) {
                            enforcer = true;
                        } else if (enforcer) {
                            if (candidate.equals("## User Prompt")) {
                                userPrompt = true;
                            } else if (userPrompt) {
                                if (candidate.startsWith("## ") || candidate.startsWith("Produce the response now")) {
                                    userPrompt = false;
                                } else {
                                    title = candidate;
                                }
                            }
                        } else {
                            title = candidate;
                        }
                    }
                } else if (line.startsWith("< ") || line.startsWith("[agent:")) {
                    metadataWindow = false;
                    reminders = false;
                    enforcer = false;
                    userPrompt = false;
                } else if (enforcer && title.isEmpty() && !line.isBlank()) {
                    String candidate = line.strip();
                    if (candidate.equals("## User Prompt")) userPrompt = true;
                    else if (candidate.startsWith("## ") || candidate.startsWith("Produce the response now")) userPrompt = false;
                    else if (userPrompt) title = candidate;
                } else if (line.startsWith("[resumed")) {
                    metadataWindow = true;
                } else if (metadataWindow && line.startsWith("Started:")) {
                    started = line.substring("Started:".length()).trim();
                } else if (metadataWindow && line.startsWith("Agent:")) {
                    agent = line.substring("Agent:".length()).trim();
                } else if (metadataWindow && line.startsWith("CWD:")) {
                    workingDirectory = line.substring("CWD:".length()).trim();
                }

                // Turn counting (mirrors parseTurns without allocating turn body strings).
                if (line.startsWith(PRODUCT_DISPLAY_PREFIX)
                        || (line.startsWith(TIME_PREFIX) && line.endsWith("]"))
                        || isPrefixed(line, THINKING_PREFIX)) {
                    continue;
                }
                if (isNonMessageLine(line)) {
                    if (line.startsWith("[agent:")) {
                        if (role != null && !"assistant".equals(role)) {
                            if (hasNonBlank) turnCount++;
                            lineCount = 0;
                            pendingBlankLines = 0;
                            hasNonBlank = false;
                        }
                        role = "assistant";
                    }
                    continue;
                }
                if (isPrefixed(line, USER_PREFIX)) {
                    if (role != null && !"user".equals(role)) {
                        if (hasNonBlank) turnCount++;
                        lineCount = 0;
                        pendingBlankLines = 0;
                        hasNonBlank = false;
                    }
                    role = "user";
                    if (!unprefix(line, USER_PREFIX).isBlank()) hasNonBlank = true;
                    lineCount++;
                    continue;
                }
                if (isPrefixed(line, ASSISTANT_PREFIX)) {
                    if ("assistant".equals(role) && pendingBlankLines > 0) {
                        if (hasNonBlank) turnCount++;
                        role = null;
                        lineCount = 0;
                        pendingBlankLines = 0;
                        hasNonBlank = false;
                    }
                    if (role != null && !"assistant".equals(role)) {
                        if (hasNonBlank) turnCount++;
                        lineCount = 0;
                        pendingBlankLines = 0;
                        hasNonBlank = false;
                    }
                    role = "assistant";
                    if (!unprefix(line, ASSISTANT_PREFIX).isBlank()) hasNonBlank = true;
                    lineCount++;
                    continue;
                }
                if (line.isBlank()) {
                    if ("user".equals(role)) {
                        if (hasNonBlank) turnCount++;
                        role = null;
                        lineCount = 0;
                        pendingBlankLines = 0;
                        hasNonBlank = false;
                    } else if ("assistant".equals(role) && lineCount > 0) {
                        pendingBlankLines++;
                    }
                    continue;
                }
                if (role == null) {
                    role = "assistant";
                }
                pendingBlankLines = 0;
                hasNonBlank = true;
                lineCount++;
            }
        }
        if (role != null && hasNonBlank) {
            turnCount++;
        }
        title = title.replace("\u001b", "").replace("\u0007", "").strip().replaceAll("\\s+", " ");
        String override = readTitleOverride(file);
        if (override != null) title = override;
        return new SummaryMetadata(
                new Header(started, agent, workingDirectory, title.isEmpty() ? "(untitled)" : title),
                turnCount);
    }

    /**
     * Summary of actual chat message turns (user/assistant messages) in a transcript,
     * excluding non-message lifecycle lines ({@code [resumed ...]}, {@code [system]},
     * {@code [title]}, headers, and tool/subagent/todo metadata).
     */
    public record ChatMessageActivity(
            int messageCount,
            Instant latestMessageTimestamp,
            boolean hasUntimestampedTrailingMessage,
            boolean hasTrailingNonMessageActivity) {
        public static final ChatMessageActivity NONE = new ChatMessageActivity(0, null, false, false);
    }

    /**
     * Scans a transcript in a single pass without retaining turn body strings and
     * reports the count and latest timestamp of actual chat messages.
     * <p>
     * Non-message writes such as {@code [resumed ...]} or {@code [system] Session ended}
     * never count as chat messages and never advance {@link ChatMessageActivity#latestMessageTimestamp()}.
     */
    public static ChatMessageActivity readChatMessageActivity(Path file) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            return ChatMessageActivity.NONE;
        }

        ActivityScanState state = new ActivityScanState();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith(PRODUCT_DISPLAY_PREFIX)) {
                    if ("assistant".equals(state.role)
                            && (state.lineCount > 0 || state.thinkingLineCount > 0)
                            && state.pendingBlankLines > 0) {
                        state.flush();
                        state.role = "assistant";
                    }
                    if ("assistant".equals(state.role) && state.lineCount == 0) {
                        state.hasProductDisplay = true;
                    }
                    continue;
                }
                if (line.startsWith(TIME_PREFIX) && line.endsWith("]")) {
                    if (state.lineCount > 0 || state.thinkingLineCount > 0) {
                        state.flush();
                    }
                    state.timestamp = parseTimestamp(line);
                    continue;
                }
                if (isPrefixed(line, THINKING_PREFIX)) {
                    if ("assistant".equals(state.role) && state.pendingBlankLines > 0) {
                        state.flush();
                    }
                    state.startRole("assistant");
                    state.thinkingLineCount++;
                    continue;
                }
                if (isNonMessageLine(line)) {
                    if (line.startsWith("[agent:")) {
                        state.startRole("assistant");
                    } else if (line.startsWith("[resumed") || line.startsWith("[system]")) {
                        state.flush();
                        if (state.messageCount > 0) {
                            state.trailingNonMessageAfterLastMessage = true;
                        }
                    }
                    continue;
                }
                if (isPrefixed(line, USER_PREFIX)) {
                    state.startRole("user");
                    if (!unprefix(line, USER_PREFIX).isBlank()) {
                        state.hasNonBlank = true;
                    }
                    state.lineCount++;
                    continue;
                }
                if (isPrefixed(line, ASSISTANT_PREFIX)) {
                    if ("assistant".equals(state.role) && state.pendingBlankLines > 0) {
                        state.flush();
                    }
                    state.startRole("assistant");
                    if (!unprefix(line, ASSISTANT_PREFIX).isBlank()) {
                        state.hasNonBlank = true;
                    }
                    state.lineCount++;
                    continue;
                }
                if (line.isBlank()) {
                    if ("user".equals(state.role)) {
                        state.flush();
                    } else if ("assistant".equals(state.role)
                            && (state.lineCount > 0 || state.thinkingLineCount > 0)) {
                        state.pendingBlankLines++;
                    }
                    continue;
                }
                if (state.role == null) {
                    state.startRole("assistant");
                }
                state.pendingBlankLines = 0;
                state.hasNonBlank = true;
                state.lineCount++;
            }
        }
        state.flush();
        return new ChatMessageActivity(
                state.messageCount,
                state.latestMessageTimestamp,
                state.messageCount > 0 && !state.lastMessageHadTimestamp,
                state.trailingNonMessageAfterLastMessage);
    }

    private static final class ActivityScanState {
        private int messageCount;
        private Instant latestMessageTimestamp;
        private boolean lastMessageHadTimestamp;
        private boolean trailingNonMessageAfterLastMessage;

        private String role;
        private int lineCount;
        private int thinkingLineCount;
        private int pendingBlankLines;
        private boolean hasNonBlank;
        private boolean hasProductDisplay;
        private Instant timestamp;

        private void startRole(String nextRole) {
            if (role != null && !role.equals(nextRole)) {
                flush();
            }
            if (role == null) {
                role = nextRole;
            }
        }

        private void flush() {
            if (role != null && (hasNonBlank || thinkingLineCount > 0 || hasProductDisplay)) {
                messageCount++;
                if (timestamp != null) {
                    if (latestMessageTimestamp == null || timestamp.isAfter(latestMessageTimestamp)) {
                        latestMessageTimestamp = timestamp;
                    }
                    lastMessageHadTimestamp = true;
                } else {
                    lastMessageHadTimestamp = false;
                }
                trailingNonMessageAfterLastMessage = false;
            }
            role = null;
            lineCount = 0;
            thinkingLineCount = 0;
            pendingBlankLines = 0;
            hasNonBlank = false;
            hasProductDisplay = false;
            timestamp = null;
        }
    }

    public static Header readHeader(Path file) throws IOException {
        return readHeaderAndHarvested(file).header();
    }

    /** Header plus every {@code [harvested:<id>]} marker collected in the same pass. */
    public record HeaderWithHarvested(Header header, List<String> harvested) { }

    /**
     * One full pass that parses the header AND collects {@code [harvested:]} markers.
     * Listing paths previously walked each transcript twice (readHeader + a separate
     * marker scan); this halves that cost with identical semantics.
     */
    public static HeaderWithHarvested readHeaderAndHarvested(Path file) throws IOException {
        List<String> harvested = new ArrayList<>();
        String started = null;
        String agent = "";
        String workingDirectory = null;
        String title = "";
        if (file == null || !Files.isRegularFile(file)) {
            String override = readTitleOverride(file);
            return new HeaderWithHarvested(
                    new Header(started, agent, workingDirectory, override == null ? "(untitled)" : override),
                    harvested);
        }

        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            boolean metadataWindow = true;
            boolean reminders = false;
            boolean enforcer = false;
            boolean userPrompt = false;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("[harvested:") && line.endsWith("]")) {
                    harvested.add(line.substring("[harvested:".length(), line.length() - 1));
                    continue;
                }
                if (line.startsWith("[title] ")) {
                    String explicit = line.substring(8).strip();
                    if (!explicit.isEmpty()) title = explicit;
                    continue;
                }
                if (line.startsWith(TIME_PREFIX) || isPrefixed(line, THINKING_PREFIX)
                        || line.startsWith(COMPACTION_PREFIX)) {
                    continue;
                }
                if (line.startsWith("> ")) {
                    metadataWindow = false;
                    String candidate = line.substring(2).strip();
                    if (candidate.startsWith("<kompile_reminders>")) {
                        reminders = !candidate.contains("</kompile_reminders>");
                        continue;
                    }
                    if (reminders) {
                        if (candidate.startsWith("</kompile_reminders>")) reminders = false;
                        continue;
                    }
                    if (!title.isEmpty() || candidate.isEmpty()
                            || candidate.startsWith("<local-command-") || candidate.startsWith("<command-")) continue;
                    if (candidate.startsWith("# Enforcer-Controlled Task")) {
                        enforcer = true;
                        continue;
                    }
                    if (enforcer) {
                        if (candidate.equals("## User Prompt")) { userPrompt = true; continue; }
                        if (!userPrompt) continue;
                        if (candidate.startsWith("## ") || candidate.startsWith("Produce the response now")) {
                            userPrompt = false;
                            continue;
                        }
                    }
                    title = candidate;
                } else if (line.startsWith("< ") || line.startsWith("[agent:")) {
                    metadataWindow = false;
                    reminders = false;
                    enforcer = false;
                    userPrompt = false;
                } else if (enforcer && title.isEmpty() && !line.isBlank()) {
                    String candidate = line.strip();
                    if (candidate.equals("## User Prompt")) userPrompt = true;
                    else if (candidate.startsWith("## ") || candidate.startsWith("Produce the response now")) userPrompt = false;
                    else if (userPrompt) title = candidate;
                } else if (line.startsWith("[resumed")) {
                    metadataWindow = true;
                } else if (metadataWindow && line.startsWith("Started:")) {
                    started = line.substring("Started:".length()).trim();
                } else if (metadataWindow && line.startsWith("Agent:")) {
                    agent = line.substring("Agent:".length()).trim();
                } else if (metadataWindow && line.startsWith("CWD:")) {
                    workingDirectory = line.substring("CWD:".length()).trim();
                }
            }
        }
        title = title.replace("\u001b", "").replace("\u0007", "").strip().replaceAll("\\s+", " ");
        String override = readTitleOverride(file);
        if (override != null) title = override;
        return new HeaderWithHarvested(
                new Header(started, agent, workingDirectory, title.isEmpty() ? "(untitled)" : title),
                harvested);
    }

    public static Optional<Path> resolveWorkingDirectory(Path file) throws IOException {
        String value = readHeader(file).workingDirectory();
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Path.of(value).toAbsolutePath().normalize());
        } catch (RuntimeException e) {
            throw new IOException("Invalid transcript working directory: " + value, e);
        }
    }

    private static boolean isPrefixed(String line, String prefix) {
        return line.startsWith(prefix) || line.equals(prefix.trim());
    }

    private static String unprefix(String line, String prefix) {
        return line.length() >= prefix.length() ? line.substring(prefix.length()) : "";
    }

    private static boolean isNonMessageLine(String line) {
        return line.startsWith("────")
                || line.startsWith("Started:")
                || line.startsWith("Server:")
                || line.startsWith("Agent:")
                || line.startsWith("RAG:")
                || line.startsWith("CWD:")
                || line.startsWith("[system]")
                || line.startsWith("[agent:")
                || line.startsWith("[resumed")
                || line.startsWith("[tool:")
                || line.startsWith("[subagent:")
                || line.startsWith("[todo:")
                || line.startsWith("[harvested:")
                || line.startsWith("[title] ")
                || line.startsWith(TIME_PREFIX)
                || isPrefixed(line, THINKING_PREFIX)
                || line.startsWith(COMPACTION_PREFIX)
                || line.startsWith("  [") && (line.contains("docs retrieved")
                || line.contains("completed in"));
    }

    private record ParsedTurn(ProductDisplayTurn display, Instant timestamp, String thinking) { }

    public record Header(String started, String agent, String workingDirectory, String title) {
        public Header(String started, String agent, String workingDirectory) {
            this(started, agent, workingDirectory, "(untitled)");
        }
    }

    private static final class ParserState {
        private String role;
        private final StringBuilder content = new StringBuilder();
        private int lineCount;
        private final StringBuilder thinking = new StringBuilder();
        private int thinkingLineCount;
        private int pendingBlankLines;
        private final String sessionId;
        private com.fasterxml.jackson.databind.JsonNode display;
        private boolean displaySeen;
        private Instant timestamp;

        private ParserState(String sessionId) { this.sessionId = sessionId; }

        private void recordTimestamp(Instant parsed, List<ParsedTurn> turns) {
            if (lineCount > 0 || thinkingLineCount > 0) {
                flush(turns);
            }
            this.timestamp = parsed;
        }

        private void displayMetadata(String json, List<ParsedTurn> turns) {
            if (!"assistant".equals(role)) return;
            if ((lineCount > 0 || thinkingLineCount > 0) && pendingBlankLines > 0) {
                flush(turns);
                role = "assistant";
            }
            if (lineCount != 0 || displaySeen) { display = null; return; }
            displaySeen = true;
            display = ai.kompile.cli.common.chat.ToolPresentationV1.parse(json, ProductDisplayTurn.MAX_METADATA_BYTES);
        }

        private void startRole(String nextRole, List<ParsedTurn> turns) {
            if (role != null && !role.equals(nextRole)) {
                flush(turns);
            }
            if (role == null) {
                role = nextRole;
            }
        }

        private void appendPendingBlankLines() {
            while (pendingBlankLines-- > 0) {
                appendLine("");
            }
            pendingBlankLines = 0;
        }

        private void appendLine(String line) {
            if (lineCount > 0) {
                content.append('\n');
            }
            content.append(line);
            lineCount++;
        }

        private void appendThinkingLine(String line) {
            if (thinkingLineCount > 0) {
                thinking.append('\n');
            }
            thinking.append(line);
            thinkingLineCount++;
        }

        private void flush(List<ParsedTurn> turns) {
            String thinkingText = thinkingLineCount > 0 ? thinking.toString().trim() : null;
            if (thinkingText != null && thinkingText.isEmpty()) {
                thinkingText = null;
            }
            if (role != null && ((lineCount > 0 && !content.toString().isBlank())
                    || display != null || thinkingText != null)) {
                turns.add(new ParsedTurn(
                        ProductDisplayTurn.project(sessionId, role, content.toString(), display),
                        timestamp,
                        thinkingText));
            }
            role = null;
            content.setLength(0);
            lineCount = 0;
            thinking.setLength(0);
            thinkingLineCount = 0;
            pendingBlankLines = 0;
            display = null;
            displaySeen = false;
            timestamp = null;
        }
    }
}
