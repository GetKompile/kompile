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
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.KompileTranscriptFormat;
import ai.kompile.cli.main.sources.HarnessComponent;
import ai.kompile.cli.main.sources.HarnessSourceService;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Persists chat conversations as plain-text transcript files.
 * <p>
 * Each session is stored at {@code ~/.kompile/conversations/<session-id>.txt}
 * with a human-readable format:
 * <pre>
 * ──── Conversation: 123e4567-e89b-12d3-a456-426614174000 ────
 * Started: 2025-06-15 14:30:00
 * Server:  http://localhost:8080
 * Agent:   claude
 * RAG:     enabled
 *
 * ──────────────────────────────────
 *
 * > What is kompile?
 *
 * Kompile is a comprehensive AI/ML platform combining CLI tools
 * for model conversion, pipeline building, and RAG app generation.
 *   [3 docs retrieved, 245ms]
 *
 * > /rag off
 *
 * [system] RAG disabled.
 *
 * > How are you?
 *
 * I'm doing well, thank you for asking!
 *
 * </pre>
 * <p>
 * An index file at {@code ~/.kompile/conversations/index.properties} tracks
 * session metadata (id, title, timestamp) for fast listing.
 */
public class ChatHistory {

    private static final DateTimeFormatter TIMESTAMP_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                    .withZone(ZoneId.systemDefault());

    private static final DateTimeFormatter FILE_TIMESTAMP_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                    .withZone(ZoneId.systemDefault());

    private static final String SEPARATOR = "──────────────────────────────────";
    private static final String TITLE_PREFIX = "[title] ";

    private final String sessionId;
    private final Path kompileHome;
    private final Path transcriptFile;
    private final Path conversationsDir;
    private PrintWriter writer;
    private volatile String lastOffloadNotice;

    // Deferred header fields — stored on open(), written on first actual content
    private boolean opened;
    private String pendingServerUrl;
    private String pendingAgentName;
    private boolean pendingRagEnabled;
    private Path pendingWorkingDirectory;
    private boolean writeFailureReported;
    private final List<String> harvestedSourceIds = new ArrayList<>();
    private ClaudeTranscriptLink claudeTranscriptLink;
    private volatile Runnable onChatMessageAdded;

    public ChatHistory(String sessionId) {
        this(sessionId, KompileHome.homeDirectory().toPath());
    }

    public ChatHistory(String sessionId, Path kompileHome) {
        this.sessionId = sessionId;
        this.kompileHome = (kompileHome != null ? kompileHome : KompileHome.homeDirectory().toPath())
                .toAbsolutePath().normalize();
        this.conversationsDir = this.kompileHome.resolve("conversations");
        this.transcriptFile = conversationsDir.resolve(sessionId + ".txt");
    }

    /**
     * Register a callback invoked whenever a live chat message (user or assistant turn)
     * is appended to this transcript. Non-message metadata ({@code [system]}, {@code [title]},
     * {@code [resumed ...]}) and historical replay/carryover writes do not invoke it.
     */
    public void setOnChatMessageAdded(Runnable listener) {
        this.onChatMessageAdded = listener;
    }

    private void notifyChatMessageAdded() {
        Runnable listener = this.onChatMessageAdded;
        if (listener != null) {
            try {
                listener.run();
            } catch (Exception ignored) {
                // Best-effort — activity notification must never break transcript persistence.
            }
        }
    }

    public record OffloadResult(
            boolean attempted,
            boolean offloaded,
            boolean prunedLocal,
            String targetSource,
            String notice) { }

    /**
     * Marks this history as open but does NOT create the file yet.
     * The file is created lazily on the first actual content write,
     * preventing empty stub files from accumulating.
     */
    public synchronized void open(String serverUrl, String agentName, boolean ragEnabled) throws IOException {
        open(serverUrl, agentName, ragEnabled, Path.of(System.getProperty("user.dir")));
    }

    /**
     * Opens a transcript with an explicit project directory for scoped app sync.
     */
    public synchronized void open(String serverUrl, String agentName, boolean ragEnabled,
                     Path workingDirectory) throws IOException {
        this.opened = true;
        this.pendingServerUrl = serverUrl;
        this.pendingAgentName = agentName;
        this.pendingRagEnabled = ragEnabled;
        this.pendingWorkingDirectory = workingDirectory == null
                ? null : workingDirectory.toAbsolutePath().normalize();
    }

    /**
     * Ensures the file and writer exist, writing the header on first call.
     * Called lazily before any content write.
     */
    private void ensureWriter() {
        if (writer != null) return;
        if (!opened) return;
        try {
            Files.createDirectories(conversationsDir);
            if (!Files.exists(transcriptFile)) {
                hydrateFromRemoteIfConfigured();
            }
            boolean isNew = !Files.exists(transcriptFile);

            writer = new PrintWriter(new BufferedWriter(
                    new OutputStreamWriter(
                            new FileOutputStream(transcriptFile.toFile(), true),
                            StandardCharsets.UTF_8)), true);

            if (isNew) {
                writer.println("──── Conversation: " + sessionId + " ────");
                writer.println("Started: " + TIMESTAMP_FMT.format(Instant.now()));
                writer.println("Server:  " + (pendingServerUrl != null ? pendingServerUrl : ""));
                writer.println("Agent:   " + (pendingAgentName != null ? pendingAgentName : ""));
                writer.println("RAG:     " + (pendingRagEnabled ? "enabled" : "disabled"));
                writer.println("CWD:     " + (pendingWorkingDirectory != null ? pendingWorkingDirectory : ""));
                writer.println();
                writer.println(SEPARATOR);
                writer.println();

                updateIndex(sessionId, pendingServerUrl, pendingAgentName);
            } else {
                writer.println();
                writer.println("[resumed " + TIMESTAMP_FMT.format(Instant.now()) + "]");
                // Record the CURRENT agent on resume. Header readers treat every
                // "Agent:" line after a "[resumed ...]" marker as authoritative
                // (last-wins), so the resume listing and --agent auto resolution
                // track the vendor the transcript is actually continued with
                // instead of freezing on the vendor that created it.
                if (pendingAgentName != null && !pendingAgentName.isBlank()) {
                    String currentRecorded = readRecordedAgent();
                    if (!pendingAgentName.equals(currentRecorded)) {
                        writer.println("Agent:   " + pendingAgentName);
                    }
                }
                if (pendingWorkingDirectory != null) {
                    writer.println("CWD:     " + pendingWorkingDirectory);
                }
                writer.println();
            }
        } catch (IOException e) {
            if (!writeFailureReported) {
                System.err.println("Warning: Could not write chat transcript "
                        + transcriptFile + ": " + e.getMessage());
                writeFailureReported = true;
            }
        }
    }

    /**
     * Logs a live user message and notifies the chat-message activity listener.
     */
    public void logUserMessage(String message) {
        boolean written;
        synchronized (this) {
            ensureWriter();
            written = writer != null;
            if (written) {
                KompileTranscriptFormat.writeTurn(writer, "user", message);
            }
        }
        if (written) {
            notifyChatMessageAdded();
        }
    }

    /**
     * Logs a historical/carried-over user message preserving its original timestamp
     * (never fabricating {@code Instant.now()} and never firing live message activity).
     */
    public synchronized void logHistoricalUserMessage(String message, Instant timestamp) {
        ensureWriter();
        if (writer != null) {
            KompileTranscriptFormat.writeTurn(writer, "user", message, null, timestamp);
        }
    }

    /**
     * Logs a live assistant response from inline RAG chat.
     */
    public void logAssistantMessage(String answer, int docsRetrieved, long timeMs) {
        boolean written;
        synchronized (this) {
            ensureWriter();
            written = writer != null;
            if (written) {
                KompileTranscriptFormat.writeTurn(writer, "assistant", answer);
                if (docsRetrieved > 0) {
                    writer.printf("  [%d docs retrieved, %dms]%n%n", docsRetrieved, timeMs);
                }
            }
        }
        if (written) {
            notifyChatMessageAdded();
        }
    }

    /**
     * Logs a historical/carried-over assistant message preserving its original timestamp
     * (never fabricating {@code Instant.now()} and never firing live message activity).
     */
    public synchronized void logHistoricalAssistantMessage(String answer, Instant timestamp) {
        ensureWriter();
        if (writer != null) {
            KompileTranscriptFormat.writeTurn(writer, "assistant", answer, null, timestamp);
        }
    }

    /**
     * Logs a structured compaction event marker to the transcript so the web harness and transcript
     * viewers retain explicit compaction dividers across polls and reloads without injecting them
     * back into model-facing chat history.
     */
    public void logCompaction(int tokensBefore, int tokensAfter, int contextWindow,
                              String model, boolean usedFallback, String strategy, String summary) {
        boolean written;
        synchronized (this) {
            ensureWriter();
            written = writer != null;
            if (written) {
                com.fasterxml.jackson.databind.node.ObjectNode payload =
                        ai.kompile.cli.common.util.JsonUtils.standardMapper().createObjectNode();
                payload.put("tokensBefore", Math.max(0, tokensBefore));
                payload.put("tokensAfter", Math.max(0, tokensAfter));
                payload.put("contextWindow", Math.max(0, contextWindow));
                if (model != null && !model.isBlank()) {
                    payload.put("model", model);
                }
                payload.put("usedFallback", usedFallback);
                if (strategy != null && !strategy.isBlank()) {
                    payload.put("strategy", strategy);
                }
                if (summary != null && !summary.isBlank()) {
                    String bounded = summary.length() > 4000 ? summary.substring(0, 4000) + "…" : summary;
                    payload.put("summary", bounded);
                }
                KompileTranscriptFormat.writeCompaction(writer, payload.toString(), Instant.now());
            }
        }
        if (written) {
            notifyChatMessageAdded();
        }
    }

    /**
     * Logs an agent streaming response (from /ask).
     */
    public void logAgentResponse(String agentName, String fullResponse, long durationMs) {
        logAgentResponse(agentName, fullResponse, null, durationMs);
    }

    /**
     * Logs an agent streaming response with optional model reasoning/thinking retained per turn.
     */
    public void logAgentResponse(String agentName, String fullResponse, String thinking, long durationMs) {
        boolean written;
        synchronized (this) {
            ensureWriter();
            written = writer != null;
            if (written) {
                writer.println("[agent:" + agentName + "]");
                KompileTranscriptFormat.writeTurn(writer, "assistant", fullResponse, thinking, Instant.now());
                if (durationMs > 0) {
                    writer.printf("  [completed in %dms]%n%n", durationMs);
                }
            }
        }
        if (written) {
            notifyChatMessageAdded();
        }
    }

    /**
     * Logs a historical/replayed agent response preserving its original timestamp
     * (never fabricating {@code Instant.now()} and never firing live message activity).
     */
    public synchronized void logHistoricalAgentResponse(String agentName, String fullResponse, Instant timestamp) {
        ensureWriter();
        if (writer != null) {
            writer.println("[agent:" + agentName + "]");
            KompileTranscriptFormat.writeTurn(writer, "assistant", fullResponse, null, timestamp);
        }
    }

    /** Display metadata shares the existing assistant record and writer lock, never model history. */
    public void logProductAgentResponse(String agentName, String fullResponse, long durationMs,
            String productTurnId, List<ai.kompile.cli.common.chat.sources.ProductDisplayTurn.ToolPresentation> presentations) {
        logProductAgentResponse(agentName, fullResponse, null, durationMs, productTurnId, presentations);
    }

    /** Display metadata and optional reasoning share the assistant record and writer lock, never model history. */
    public void logProductAgentResponse(String agentName, String fullResponse, String thinking, long durationMs,
            String productTurnId, List<ai.kompile.cli.common.chat.sources.ProductDisplayTurn.ToolPresentation> presentations) {
        boolean written;
        synchronized (this) {
            ensureWriter();
            if (writer == null) return;
            // Validate before writing any metadata. A display failure cannot fail or resubmit a tool action.
            com.fasterxml.jackson.databind.node.ObjectNode display = null;
            try {
                display = ai.kompile.cli.common.chat.sources.ProductDisplayTurn.metadata(sessionId, productTurnId, presentations);
            } catch (RuntimeException ignored) { /* Text transcript remains available. */ }
            writer.println("[agent:" + agentName + "]");
            if (display != null) writer.println(KompileTranscriptFormat.PRODUCT_DISPLAY_PREFIX + display);
            KompileTranscriptFormat.writeTurn(writer, "assistant", fullResponse, thinking, Instant.now());
            if (durationMs > 0) writer.printf("  [completed in %dms]%n%n", durationMs);
            if (writer.checkError() && !writeFailureReported) {
                System.err.println("Warning: Product display transcript unavailable; do not resubmit completed actions.");
                writeFailureReported = true;
            }
            written = true;
        }
        if (written) {
            notifyChatMessageAdded();
        }
    }

    /**
     * Logs a system event (slash commands, config changes, etc.).
     */
    public synchronized void logSystem(String event) {
        ensureWriter();
        if (writer != null) {
            writer.println("[system] " + event);
            writer.println();
        }
    }

    /** Persist an explicit user-selected title as transcript metadata. */
    public synchronized void logSessionTitle(String title) {
        String normalized = ChatSessionTitle.fromPrompt(title);
        if (normalized == null) return;
        ensureWriter();
        if (writer != null) {
            writer.println(TITLE_PREFIX + normalized);
        }
    }

    public String renameSession(String title) {
        try {
            String updated = KompileTranscriptFormat.writeTitleOverride(transcriptFile, title);
            logSessionTitle(updated);
            return updated;
        } catch (IOException failed) {
            throw new IllegalStateException("Could not save session title", failed);
        }
    }

    public String readTitleOverride() {
        try { return KompileTranscriptFormat.readTitleOverride(transcriptFile); }
        catch (IOException unavailable) { return null; }
    }

    /** Return the latest explicit title recorded for this transcript, if any. */
    public String readSessionTitle() {
        String override = readTitleOverride();
        if (override != null) return override;
        if (!Files.exists(transcriptFile)) return null;
        String latest = null;
        try (BufferedReader reader = Files.newBufferedReader(transcriptFile, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith(TITLE_PREFIX)) {
                    String candidate = line.substring(TITLE_PREFIX.length()).strip();
                    if (!candidate.isEmpty()) latest = candidate;
                }
            }
        } catch (IOException ignored) {
            return null;
        }
        return latest;
    }

    /**
     * Logs a tool call execution.
     */
    public synchronized void logToolCall(String toolName, boolean isError, long durationMs) {
        ensureWriter();
        if (writer != null) {
            String status = isError ? "error" : "ok";
            writer.printf("[tool:%s] %s (%dms)%n", toolName, status, durationMs);
        }
    }

    /**
     * Logs a subagent invocation.
     */
    public synchronized void logSubagent(String agentType, String description, long durationMs, boolean isError) {
        ensureWriter();
        if (writer != null) {
            String status = isError ? "error" : "complete";
            writer.printf("[subagent:%s] %s — %s (%dms)%n", agentType, description, status, durationMs);
        }
    }

    /**
     * Logs a todo task event.
     */
    public synchronized void logTodoEvent(String action, String taskId, String subject) {
        ensureWriter();
        if (writer != null) {
            writer.printf("[todo:%s] #%s %s%n", action, taskId, subject);
        }
    }

    /**
     * Records that this session harvested content from an external agent session.
     * Written as a header-level metadata line so the resume tool can deduplicate.
     */
    public synchronized void logHarvestedSource(String externalSessionId) {
        if (externalSessionId == null || externalSessionId.isEmpty()) return;
        if (harvestedSourceIds.contains(externalSessionId)) {
            if (claudeTranscriptLink != null) claudeTranscriptLink.publish(externalSessionId);
            return;
        }
        harvestedSourceIds.add(externalSessionId);
        ensureWriter();
        if (writer != null) {
            writer.println("[harvested:" + externalSessionId + "]");
        }
        if (pendingAgentName != null && pendingAgentName.toLowerCase(Locale.ROOT).contains("claude")) {
            if (claudeTranscriptLink == null) claudeTranscriptLink = new ClaudeTranscriptLink(sessionId);
            claudeTranscriptLink.publish(externalSessionId);
        }
    }

    /**
     * Reads the full transcript content for display during resume.
     * Falls back transparently to the configured remote {@code transcripts} write source
     * when the local copy was pruned after offloading.
     */
    public String readTranscript() throws IOException {
        if (Files.exists(transcriptFile)) {
            return Files.readString(transcriptFile, StandardCharsets.UTF_8);
        }
        return readFromConfiguredRemoteSource();
    }

    /**
     * Extracts the previous user messages from the transcript for server-side replay.
     * Returns list of (role, content) pairs.
     */
    public List<Turn> readTurns() throws IOException {
        List<Turn> turns = new ArrayList<>();
        if (Files.exists(transcriptFile)) {
            for (ChatTurn turn : KompileTranscriptFormat.readTurns(transcriptFile)) {
                turns.add(new Turn(turn.role(), turn.content(), null, turn.timestamp()));
            }
            return turns;
        }
        String remoteText = readFromConfiguredRemoteSource();
        if (remoteText == null || remoteText.isBlank()) {
            return turns;
        }
        Path tmp = Files.createTempFile("kompile-remote-transcript-", ".txt");
        try {
            Files.writeString(tmp, remoteText, StandardCharsets.UTF_8);
            for (ChatTurn turn : KompileTranscriptFormat.readTurns(tmp)) {
                turns.add(new Turn(turn.role(), turn.content(), null, turn.timestamp()));
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
        return turns;
    }

    /** Returns the newest non-empty assistant turn as clean transcript text. */
    public synchronized Optional<String> latestAssistantMessage() {
        if (writer != null) {
            writer.flush();
        }
        try {
            List<ChatTurn> turns = KompileTranscriptFormat.readTurns(transcriptFile);
            for (int i = turns.size() - 1; i >= 0; i--) {
                ChatTurn turn = turns.get(i);
                if ("assistant".equalsIgnoreCase(turn.role())
                        && turn.content() != null && !turn.content().isBlank()) {
                    return Optional.of(turn.content());
                }
            }
        } catch (IOException ignored) {
            // A missing or partially-written transcript simply has nothing to copy.
        }
        return Optional.empty();
    }

    public synchronized void close() {
        // A late dispatch callback must not lazily reopen the previous owner's
        // transcript after a same-terminal reset has resumed it in a new process.
        opened = false;
        if (writer != null) {
            writer.close();
            writer = null;
        }
        offloadToRemoteIfConfigured();
    }

    /**
     * When a remote source is configured as {@code defaultWriteFor: ["transcripts"]}, uploads the
     * completed local transcript buffer to that source and prunes the local copy to save disk space.
     * If the remote target is unreachable, retains the local copy for safety and surfaces clear
     * offline-storage reconfiguration guidance.
     */
    public synchronized OffloadResult offloadToRemoteIfConfigured() {
        String remoteSource = HarnessSourceService.resolveDefaultWriteSource(kompileHome, HarnessComponent.TRANSCRIPTS);
        if (remoteSource == null || !Files.isRegularFile(transcriptFile)) {
            return new OffloadResult(false, false, false, remoteSource, null);
        }
        if (writer != null) {
            writer.flush();
            writer.close();
            writer = null;
        }
        String fileName = sessionId + ".txt";
        if (!HarnessComponent.TRANSCRIPTS.isAllowedRelativePath(fileName)) {
            return new OffloadResult(false, false, false, remoteSource, null);
        }
        try {
            String content = Files.readString(transcriptFile, StandardCharsets.UTF_8);
            HarnessSourceService svc = new HarnessSourceService(kompileHome, pendingWorkingDirectory);
            svc.write(remoteSource, HarnessComponent.TRANSCRIPTS, fileName, content);
            boolean pruned = Files.deleteIfExists(transcriptFile);
            lastOffloadNotice = null;
            return new OffloadResult(true, true, pruned, remoteSource, null);
        } catch (Exception e) {
            String notice = HarnessSourceService.offlineStorageGuidance(
                    HarnessComponent.TRANSCRIPTS, remoteSource, e.getMessage())
                    + " Local transcript copy was retained at " + transcriptFile + " so no conversation history was lost.";
            lastOffloadNotice = notice;
            System.err.println("Warning: " + notice);
            return new OffloadResult(true, false, false, remoteSource, notice);
        }
    }

    /** Last offline/offload warning emitted during {@link #offloadToRemoteIfConfigured()}, if any. */
    public String getLastOffloadNotice() {
        return lastOffloadNotice;
    }

    private void hydrateFromRemoteIfConfigured() {
        String text = readFromConfiguredRemoteSource();
        if (text == null || text.isEmpty()) return;
        try {
            Files.writeString(transcriptFile, text, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (IOException ignored) {
            // Concurrent creation or read-only dir: fall back to normal open path.
        }
    }

    private String readFromConfiguredRemoteSource() {
        String remoteSource = HarnessSourceService.resolveDefaultWriteSource(kompileHome, HarnessComponent.TRANSCRIPTS);
        if (remoteSource == null) return null;
        String fileName = sessionId + ".txt";
        if (!HarnessComponent.TRANSCRIPTS.isAllowedRelativePath(fileName)) return null;
        try {
            HarnessSourceService svc = new HarnessSourceService(kompileHome, pendingWorkingDirectory);
            var resp = svc.read(remoteSource, HarnessComponent.TRANSCRIPTS, fileName, 1, 200_000);
            String content = resp.path("content").asText("");
            return content.isEmpty() ? null : content;
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Lists all saved conversations from the index.
     */
    public static List<ConversationSummary> listConversations() {
        return listConversations(true, null);
    }

    /**
     * Lists user-resumable Kompile conversations while rejecting persisted
     * multi-task/subagent transcripts before any transcript file is opened.
     */
    public static List<ConversationSummary> listResumableConversations() {
        return listConversations(false, null);
    }

    /**
     * Lists resumable conversations recorded for exactly the requested working directory.
     * Legacy transcripts without usable CWD metadata remain available through explicit IDs
     * and the unscoped listing, but cannot be assumed to belong to a local project.
     */
    public static List<ConversationSummary> listResumableConversations(Path workingDirectory) {
        Path scope = workingDirectory == null
                ? null : workingDirectory.toAbsolutePath().normalize();
        return listConversations(false, scope);
    }

    private static List<ConversationSummary> listConversations(
            boolean includeSubagents, Path workingDirectory) {
        Path dir = KompileHome.homeDirectory().toPath().resolve("conversations");
        List<ConversationSummary> results = new ArrayList<>();

        if (!Files.exists(dir)) {
            return results;
        }

        File[] candidates = dir.toFile().listFiles((d, name) ->
                name.endsWith(".txt")
                        && !name.equals("index.properties")
                        && (includeSubagents
                        || !name.toLowerCase(Locale.ROOT).contains("subagent-")));
        if (candidates == null) {
            return results;
        }

        // Read each mtime once. Calling File.lastModified() inside the sort comparator
        // turns a large transcript directory into an O(n log n) stat storm.
        List<TranscriptFile> files = Arrays.stream(candidates)
                .map(file -> new TranscriptFile(file, file.lastModified()))
                .sorted(Comparator.comparingLong(
                        TranscriptFile::lastModified).reversed())
                .toList();

        for (TranscriptFile transcript : files) {
            File file = transcript.file();
            String fileName = file.getName();
            String sid = fileName.substring(0, fileName.length() - ".txt".length());
            try {
                // One pass parses the header AND collects [harvested:] markers.
                var parsed = KompileTranscriptFormat.readHeaderAndHarvested(file.toPath());
                var header = parsed.header();
                String title = header.title();
                String started = header.started() == null ? "" : header.started();
                String agent = header.agent();
                String recordedDirectory = header.workingDirectory();

                if (workingDirectory != null
                        && !workingDirectoryMatches(recordedDirectory, workingDirectory)) {
                    continue;
                }
                // Skip empty sessions (header-only stubs with no user messages)
                if ("(untitled)".equals(title)) {
                    continue;
                }
                results.add(new ConversationSummary(
                        sid,
                        title,
                        started,
                        agent,
                        transcript.lastModified(),
                        parsed.harvested(),
                        recordedDirectory
                ));
            } catch (IOException e) {
                // Skip unreadable files
            }
        }

        return results;
    }

    private static boolean workingDirectoryMatches(String recordedDirectory, Path workingDirectory) {
        if (recordedDirectory == null || recordedDirectory.isBlank()) {
            return false;
        }
        try {
            Path recordedPath = Path.of(recordedDirectory);
            return recordedPath.isAbsolute()
                    && workingDirectory.equals(recordedPath.normalize());
        } catch (RuntimeException invalidPath) {
            return false;
        }
    }

    /**
     * Checks if a conversation transcript exists for the given session ID.
     */
    public static boolean exists(String sessionId) {
        Path dir = KompileHome.homeDirectory().toPath().resolve("conversations");
        return Files.exists(dir.resolve(sessionId + ".txt"));
    }

    /** Resolves the latest working directory recorded in a Kompile transcript. */
    public static Optional<Path> resolveWorkingDirectory(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        Path file = KompileHome.homeDirectory().toPath()
                .resolve("conversations").resolve(sessionId + ".txt");
        String recordedDirectory = KompileTranscriptFormat.readHeader(file).workingDirectory();
        if (recordedDirectory == null || recordedDirectory.isBlank()) {
            return Optional.empty();
        }
        try {
            Path path = Path.of(recordedDirectory);
            return path.isAbsolute() ? Optional.of(path.normalize()) : Optional.empty();
        } catch (RuntimeException invalidPath) {
            throw new IOException("Invalid transcript working directory: " + recordedDirectory,
                    invalidPath);
        }
    }

    /**
     * Records a native session id created while reconstructing this Kompile transcript.
     * The marker is append-only so older transcripts remain readable and the existing
     * last-marker resolution semantics continue to work after a native store rebuild.
     */
    public static synchronized void recordNativeSessionId(String sessionId, String nativeSessionId)
            throws IOException {
        if (sessionId == null || sessionId.isBlank()
                || nativeSessionId == null || nativeSessionId.isBlank()) {
            return;
        }
        Path file = KompileHome.homeDirectory().toPath()
                .resolve("conversations").resolve(sessionId + ".txt");
        if (!Files.exists(file)) {
            return;
        }
        String marker = "[harvested:" + nativeSessionId + "]";
        // Deduplicate only the latest association: A -> B -> A must append A again.
        // Stream the scan so a large transcript need not be materialized in memory.
        String latestMarker = null;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("[harvested:") && line.endsWith("]")) latestMarker = line;
            }
        }
        if (marker.equals(latestMarker)) return;
        Files.writeString(file, "\n" + marker + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.APPEND);
    }

    /**
     * Appends harness metadata to an existing transcript without opening/resuming a
     * chat or creating an orphan transcript. Safe for command completion in an MCP
     * process that does not own the chat's ChatHistory instance. Like logSystem,
     * this is transcript metadata, not a user/assistant turn or model input.
     */
    public static synchronized void recordSystemEvent(String sessionId, String event) throws IOException {
        if (sessionId == null || sessionId.isBlank() || event == null || event.isBlank()) return;
        if (!sessionId.matches("[A-Za-z0-9_-][A-Za-z0-9._-]*")) {
            throw new IOException("Invalid transcript session id");
        }
        Path root = KompileHome.homeDirectory().toPath().resolve("conversations").toAbsolutePath().normalize();
        Path file = ai.kompile.cli.main.chat.activity.ActivitySourceRef.resolve(
                root.resolve(sessionId + ".txt").toString(), root);
        if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        String line = event.replaceAll("\\R|\\p{Cntrl}", " ");
        Files.writeString(file, "\n[system] " + line + "\n\n", StandardCharsets.UTF_8,
                StandardOpenOption.APPEND, java.nio.file.LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * Resolves the real underlying agent session id for a kompile-stored session.
     * <p>
     * Passthrough/managed sessions save their transcript under a synthetic kompile id
     * (e.g. {@code passthrough-1a2b3c4d}) and record the wrapped agent's own session via
     * {@code [harvested:<id>]} markers. Native resume ({@code claude --resume},
     * {@code codex resume}, {@code opencode --session}) must use the harvested id —
     * the synthetic kompile id means nothing to the agent.
     *
     * @param sessionId kompile session id whose transcript to inspect
     * @param agent the agent that ran the session, used to normalize
     *              file-name-derived ids; may be null
     * @return the most recently harvested native session id, or null if the transcript
     *         is missing or never recorded one
     */
    public static String resolveNativeSessionId(String sessionId, String agent) {
        if (sessionId == null || sessionId.isEmpty()) return null;
        Path file = KompileHome.homeDirectory().toPath()
                .resolve("conversations").resolve(sessionId + ".txt");
        return resolveNativeSessionIdFrom(file, agent);
    }

    /**
     * Transcript-file variant of {@link #resolveNativeSessionId(String, String)}.
     * Scans the whole file and keeps the LAST marker: the underlying agent session can
     * change across resumes, and each harvest appends a fresh marker.
     */
    static String resolveNativeSessionIdFrom(Path transcriptFile, String agent) {
        if (transcriptFile == null || !Files.exists(transcriptFile)) return null;
        String lastHarvested = null;
        try (BufferedReader reader = new BufferedReader(
                new FileReader(transcriptFile.toFile(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("[harvested:") && line.endsWith("]")) {
                    lastHarvested = line.substring("[harvested:".length(), line.length() - 1);
                }
            }
        } catch (IOException e) {
            return null;
        }
        return normalizeNativeSessionId(lastHarvested, agent);
    }

    /**
     * Normalizes a harvested id to the form the agent's native resume accepts.
     * Harvested ids are usually session FILE names: codex logs are named
     * {@code rollout-<timestamp>-<uuid>.jsonl} while {@code codex resume} takes the
     * bare uuid; the other agents name the file by the session id itself.
     */
    public static String normalizeNativeSessionId(String harvestedId, String agent) {
        if (harvestedId == null || harvestedId.isEmpty()) return null;
        String lowerAgent = agent == null ? "" : agent.toLowerCase();
        if (harvestedId.startsWith("rollout-")
                && (lowerAgent.isEmpty() || lowerAgent.contains("codex"))) {
            // rollout-2025-06-27T10-30-00-<uuid> → the timestamp is 20 chars before the uuid
            String trimmed = harvestedId.substring("rollout-".length());
            return trimmed.length() > 20 ? trimmed.substring(20) : trimmed;
        }
        return harvestedId;
    }

    /**
     * Returns the agent currently recorded in this transcript's header (last
     * "Agent:" line). Mirrors the last-wins semantics of the resume listing.
     */
    private String readRecordedAgent() {
        String agent = "";
        try (BufferedReader reader = new BufferedReader(
                new FileReader(transcriptFile.toFile(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("Agent:")) {
                    agent = line.substring("Agent:".length()).trim();
                }
            }
        } catch (IOException e) {
            return "";
        }
        return agent;
    }

    /**
     * Records the agent currently running a session so resume (especially
     * {@code --agent auto}) continues with the latest vendor rather than the
     * one that created the transcript. Also refreshes the listable
     * {@code index.properties} agent entry without resetting its creation time.
     * Best effort: transcript persistence must never block a resume.
     *
     * @param sessionId the Kompile transcript id to update
     * @param agentName the current agent name (wrapper decorations preserved)
     */
    public static synchronized void recordAgent(String sessionId, String agentName) {
        if (sessionId == null || sessionId.isBlank()
                || agentName == null || agentName.isBlank()) {
            return;
        }
        try {
            Path file = KompileHome.homeDirectory().toPath()
                    .resolve("conversations").resolve(sessionId + ".txt");
            if (Files.exists(file)) {
                String existing = Files.readString(file, StandardCharsets.UTF_8);
                String lastRecorded = "";
                for (String line : existing.lines().toList()) {
                    if (line.startsWith("Agent:")) {
                        lastRecorded = line.substring("Agent:".length()).trim();
                    }
                }
                if (!agentName.equals(lastRecorded)) {
                    // The "[resumed ...]" marker re-opens the header metadata window,
                    // so the appended "Agent:" line is honored by every reader even
                    // though it lands after the transcript's last turn.
                    String prefix = existing.endsWith("\n") ? "" : "\n";
                    String resumeMarker = "[resumed " + TIMESTAMP_FMT.format(Instant.now()) + "]";
                    Files.writeString(file, prefix + resumeMarker + "\nAgent:   " + agentName + "\n",
                            StandardCharsets.UTF_8, StandardOpenOption.APPEND);
                }
            }
            Path indexFile = KompileHome.homeDirectory().toPath()
                    .resolve("conversations").resolve("index.properties");
            if (Files.exists(indexFile)) {
                updateIndexPropertiesLocked(indexFile, props -> props.setProperty(sessionId + ".agent", agentName));
            }
        } catch (IOException e) {
            // Best effort — a failed agent annotation must never break the resume.
        }
    }

    private void updateIndex(String sessionId, String serverUrl, String agentName) {
        try {
            Path indexFile = conversationsDir.resolve("index.properties");
            updateIndexPropertiesLocked(indexFile, props -> {
                props.setProperty(sessionId + ".created", TIMESTAMP_FMT.format(Instant.now()));
                props.setProperty(sessionId + ".server", serverUrl != null ? serverUrl : "local");
                props.setProperty(sessionId + ".agent", agentName != null ? agentName : "unknown");
            });
        } catch (IOException e) {
            // Best effort
        }
    }

    private static void updateIndexPropertiesLocked(Path indexFile,
                                                    java.util.function.Consumer<Properties> mutator) throws IOException {
        Path parent = indexFile.getParent();
        if (parent != null) Files.createDirectories(parent);
        Path lockFile = indexFile.resolveSibling(".index.properties.lock");
        try (java.nio.channels.FileChannel lockChannel = java.nio.channels.FileChannel.open(
                lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             java.nio.channels.FileLock ignored = lockChannel.lock()) {
            Properties props = new Properties();
            if (Files.isRegularFile(indexFile)) {
                try (Reader r = Files.newBufferedReader(indexFile, StandardCharsets.UTF_8)) {
                    props.load(r);
                }
            }
            mutator.accept(props);
            Path temp = Files.createTempFile(parent, ".index-", ".tmp");
            try {
                try (Writer w = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
                    props.store(w, "Kompile chat conversation index");
                }
                try {
                    Files.move(temp, indexFile, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                    Files.move(temp, indexFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    /**
     * Reads ahead in the transcript to find the actual user prompt inside an enforcer message.
     * The enforcer wraps the real prompt under a "## User Prompt" heading.
     */
    private static String extractEnforcerUserPrompt(BufferedReader reader) throws IOException {
        String line;
        boolean foundUserPromptHeader = false;
        while ((line = reader.readLine()) != null) {
            String contentLine = line.startsWith("> ") ? line.substring(2) : line;
            if (contentLine.startsWith("## User Prompt")) {
                foundUserPromptHeader = true;
                continue;
            }
            if (foundUserPromptHeader) {
                String trimmed = contentLine.trim();
                // Skip blank lines right after the header
                if (trimmed.isEmpty()) continue;
                // Stop at the next section header or end marker
                if (trimmed.startsWith("## ") || trimmed.startsWith("Produce the response now")) break;
                return trimmed;
            }
            // Stop scanning if we hit the end of the user message block
            if (line.isEmpty() && !foundUserPromptHeader) {
                // Blank line before finding ## User Prompt — keep scanning (enforcer messages are multi-line)
            }
        }
        return null;
    }

    public Path getTranscriptFile() {
        return transcriptFile;
    }

    private record TranscriptFile(File file, long lastModified) {
    }

    public static record Turn(String role, String content,
                              com.fasterxml.jackson.databind.node.ArrayNode rawContentBlocks,
                              Instant timestamp) {
        /** Convenience constructor for plain-text turns (no structured blocks or timestamp). */
        public Turn(String role, String content) {
            this(role, content, null, null);
        }

        /** Convenience constructor preserving structured blocks without an explicit timestamp. */
        public Turn(String role, String content, com.fasterxml.jackson.databind.node.ArrayNode rawContentBlocks) {
            this(role, content, rawContentBlocks, null);
        }
    }

    public static record ConversationSummary(
            String sessionId,
            String title,
            String started,
            String agent,
            long lastModified,
            List<String> harvestedSourceIds,
            String workingDirectory
    ) {
        public ConversationSummary(
                String sessionId, String title, String started, String agent, long lastModified) {
            this(sessionId, title, started, agent, lastModified, List.of(), null);
        }

        public ConversationSummary(
                String sessionId, String title, String started, String agent, long lastModified,
                List<String> harvestedSourceIds) {
            this(sessionId, title, started, agent, lastModified, harvestedSourceIds, null);
        }
    }
}
