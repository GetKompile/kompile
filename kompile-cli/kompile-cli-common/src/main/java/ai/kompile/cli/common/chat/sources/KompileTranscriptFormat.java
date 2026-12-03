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

    private KompileTranscriptFormat() {
    }

    public static void writeTurn(PrintWriter writer, String role, String content) {
        if (writer == null) {
            return;
        }
        String normalizedRole = role == null ? "" : role.trim().toLowerCase(Locale.ROOT);
        String prefix = "user".equals(normalizedRole) ? USER_PREFIX : ASSISTANT_PREFIX;
        String normalizedContent = content == null
                ? ""
                : content.replace("\r\n", "\n").replace('\r', '\n');

        for (String line : normalizedContent.split("\n", -1)) {
            writer.println(prefix + line);
        }
        writer.println();
    }

    public static List<ChatTurn> readTurns(Path file) throws IOException {
        // Display metadata is never restored into model content or rawContentBlocks.
        return readProductDisplayTurns(file, null).stream()
                .filter(turn -> turn.content() != null && !turn.content().isBlank())
                .map(turn -> new ChatTurn(turn.role(), turn.content())).toList();
    }

    /** Uses the canonical parser; metadata is scoped to the very same assistant record. */
    public static List<ProductDisplayTurn> readProductDisplayTurns(Path file, String sessionId) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            return List.of();
        }

        List<ProductDisplayTurn> turns = new ArrayList<>();
        ParserState state = new ParserState(sessionId);
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith(PRODUCT_DISPLAY_PREFIX)) {
                    if (sessionId != null) state.displayMetadata(line.substring(PRODUCT_DISPLAY_PREFIX.length()), turns);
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
                    } else if ("assistant".equals(state.role) && state.lineCount > 0) {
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
                || line.startsWith("  [") && (line.contains("docs retrieved")
                || line.contains("completed in"));
    }

    public record Header(String started, String agent, String workingDirectory, String title) {
        public Header(String started, String agent, String workingDirectory) {
            this(started, agent, workingDirectory, "(untitled)");
        }
    }

    private static final class ParserState {
        private String role;
        private final StringBuilder content = new StringBuilder();
        private int lineCount;
        private int pendingBlankLines;
        private final String sessionId;
        private com.fasterxml.jackson.databind.JsonNode display;
        private boolean displaySeen;

        private ParserState(String sessionId) { this.sessionId = sessionId; }

        private void displayMetadata(String json, List<ProductDisplayTurn> turns) {
            if (!"assistant".equals(role)) return;
            if (lineCount > 0 && pendingBlankLines > 0) {
                flush(turns);
                role = "assistant";
            }
            if (lineCount != 0 || displaySeen) { display = null; return; }
            displaySeen = true;
            display = ai.kompile.cli.common.chat.ToolPresentationV1.parse(json, ProductDisplayTurn.MAX_METADATA_BYTES);
        }

        private void startRole(String nextRole, List<ProductDisplayTurn> turns) {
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

        private void flush(List<ProductDisplayTurn> turns) {
            if (role != null && (lineCount > 0 && !content.toString().isBlank() || display != null)) {
                turns.add(ProductDisplayTurn.project(sessionId, role, content.toString(), display));
            }
            role = null;
            content.setLength(0);
            lineCount = 0;
            pendingBlankLines = 0;
            display = null;
            displaySeen = false;
        }
    }
}
