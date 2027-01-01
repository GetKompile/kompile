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

package ai.kompile.cli.common.chat.sources.adapters;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention;
import ai.kompile.cli.common.chat.sources.ChatAdapterSupport;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.CliLiveEventLog;
import ai.kompile.cli.common.chat.sources.KompileTranscriptFormat;
import ai.kompile.cli.common.chat.sources.SourceInfo;

import java.io.IOException;
import java.lang.ref.SoftReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class KompileAdapter implements ChatSourceAdapter {

    public static final String ID = "kompile";
    private static final int MAX_TURNS_CACHE_ENTRIES = 16;

    private record CachedSummary(long mtimeMillis, long sizeBytes, long titleOverrideMtimeMillis,
                                 ChatSessionSummary summary) { }

    private record CachedTurns(long mtimeMillis, long sizeBytes, SoftReference<List<ChatTurn>> turnsRef) { }

    private record CachedRichTurns(long mtimeMillis, long sizeBytes, SoftReference<List<RichTurn>> turnsRef) { }

    private final Path conversationsDirectory;
    private final ConcurrentHashMap<Path, CachedSummary> summaryCache = new ConcurrentHashMap<>();
    private final Object turnsCacheLock = new Object();
    private final Map<Path, CachedTurns> turnsCache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Path, CachedTurns> eldest) {
            return size() > MAX_TURNS_CACHE_ENTRIES;
        }
    };
    private final Map<Path, CachedRichTurns> richTurnsCache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Path, CachedRichTurns> eldest) {
            return size() > MAX_TURNS_CACHE_ENTRIES;
        }
    };

    public KompileAdapter() {
        this(KompileHome.homeDirectory().toPath().resolve("conversations"));
    }

    public KompileAdapter(Path conversationsDirectory) {
        this.conversationsDirectory = conversationsDirectory.toAbsolutePath().normalize();
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "Kompile transcripts";
    }

    private Path conversationsDir() {
        return conversationsDirectory;
    }

    public Path conversationsDirectory() {
        return conversationsDirectory;
    }

    @Override
    public Optional<SessionFingerprint> sessionFingerprint(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank() || sessionId.contains("/") || sessionId.contains("\\") || sessionId.contains("..")) {
            return Optional.empty();
        }
        Path file = conversationsDirectory.resolve(sessionId + ".txt");
        String baseToken = "missing";
        long maxMtime = 0L;
        if (Files.isRegularFile(file)) {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
            long mtime = attrs.lastModifiedTime().toMillis();
            long size = attrs.size();
            baseToken = mtime + ":" + size;
            maxMtime = mtime;
        }
        Optional<SessionFingerprint> liveFp = CliLiveEventLog.fingerprint(conversationsDirectory, sessionId);
        if (liveFp.isPresent()) {
            baseToken = baseToken + "|l:" + liveFp.get().token();
            maxMtime = Math.max(maxMtime, liveFp.get().lastModifiedMillis());
        }
        return Optional.of(new SessionFingerprint(baseToken, maxMtime));
    }

    @Override
    public Optional<SessionLiveState> sessionLiveState(String sessionId) throws IOException {
        Optional<SessionFingerprint> fp = sessionFingerprint(sessionId);
        if (fp.isEmpty()) {
            return Optional.empty();
        }
        boolean liveOwner = ChatTranscriptRetention.isLiveCliSession(conversationsDirectory, sessionId);
        Optional<CliLiveEventLog.LiveTurnSnapshot> liveSnap =
                CliLiveEventLog.readSnapshot(conversationsDirectory, sessionId, liveOwner);
        boolean inProgress = liveSnap.isPresent() && liveSnap.get().inProgress();
        long lastMod = fp.get().lastModifiedMillis();
        return Optional.of(new SessionLiveState(
                fp.get().token(), lastMod, inProgress, inProgress ? "CLI responding" : null));
    }

    @Override
    public Optional<SessionMetadata> readMetadata(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank()
                || sessionId.contains("/") || sessionId.contains("\\") || sessionId.contains("..")) {
            return Optional.empty();
        }
        Path file = conversationsDirectory.resolve(sessionId + ".txt");
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        String model = null;
        String provider = null;
        String thinkingLevel = null;
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            int linesRead = 0;
            while ((line = reader.readLine()) != null && linesRead++ < 80) {
                if (line.startsWith("[model:") && line.endsWith("]")) {
                    String value = line.substring("[model:".length(), line.length() - 1).trim();
                    if (!value.isEmpty()) model = value;
                } else if (line.startsWith("[provider:") && line.endsWith("]")) {
                    String value = line.substring("[provider:".length(), line.length() - 1).trim();
                    if (!value.isEmpty()) provider = value;
                } else if (line.startsWith("[thinking:") && line.endsWith("]")) {
                    String value = line.substring("[thinking:".length(), line.length() - 1).trim();
                    if (!value.isEmpty()) thinkingLevel = value;
                }
            }
        } catch (IOException ignored) {
            return Optional.empty();
        }
        SessionMetadata meta = new SessionMetadata(model, provider, thinkingLevel, null);
        return meta.isEmpty() ? Optional.empty() : Optional.of(meta);
    }

    @Override
    public List<RichTurn> readRichTurns(String sessionId) throws IOException {
        String safe = ChatAdapterSupport.safeSessionId(sessionId)
                .orElseThrow(() -> new IOException("Invalid session id: " + sessionId));
        Path file = conversationsDir().resolve(safe + ".txt");
        List<RichTurn> displayPersisted = readCachedPersistedRichTurns(file);
        List<RichTurn> turns = new ArrayList<>(displayPersisted);
        boolean liveOwner = ChatTranscriptRetention.isLiveCliSession(conversationsDirectory, sessionId);
        Optional<CliLiveEventLog.LiveTurnSnapshot> snapOpt =
                CliLiveEventLog.readSnapshot(conversationsDirectory, sessionId, liveOwner);
        if (snapOpt.isEmpty()) {
            return turns;
        }
        CliLiveEventLog.LiveTurnSnapshot snap = snapOpt.get();
        RichTurn liveAssistant = snap.assistantTurn();
        if (snap.inProgress()) {
            // Append live user prompt if not already flushed to the .txt transcript.
            String prompt = CliLiveEventLog.stripPromptWrappers(snap.userPrompt());
            if (prompt != null && !prompt.isBlank()) {
                String lastUserContent = !turns.isEmpty()
                        && "user".equalsIgnoreCase(turns.get(turns.size() - 1).role())
                        ? CliLiveEventLog.stripPromptWrappers(turns.get(turns.size() - 1).content())
                        : null;
                boolean alreadyLastUser = lastUserContent != null
                        && (prompt.equals(lastUserContent) || lastUserContent.endsWith(prompt));
                if (!alreadyLastUser) {
                    turns.add(new RichTurn("user", prompt, null, List.of(), liveAssistant.timestamp(), false));
                }
            }
            turns.add(liveAssistant);
        } else if (!turns.isEmpty() && "assistant".equalsIgnoreCase(turns.get(turns.size() - 1).role())
                && (liveAssistant.thinking() != null || !liveAssistant.toolUses().isEmpty())) {
            // Enrich the just-completed final assistant turn with its preserved thinking & tool cards.
            RichTurn last = turns.get(turns.size() - 1);
            String thinking = (last.thinking() != null && !last.thinking().isBlank())
                    ? last.thinking()
                    : liveAssistant.thinking();
            turns.set(turns.size() - 1, new RichTurn(
                    last.role(),
                    last.content(),
                    thinking,
                    liveAssistant.toolUses(),
                    last.timestamp(),
                    false));
        }
        return turns;
    }

    private List<RichTurn> readCachedPersistedRichTurns(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            synchronized (turnsCacheLock) {
                richTurnsCache.remove(file);
            }
            return Collections.emptyList();
        }
        BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
        long mtime = attrs.lastModifiedTime().toMillis();
        long size = attrs.size();
        synchronized (turnsCacheLock) {
            CachedRichTurns cached = richTurnsCache.get(file);
            if (cached != null && cached.mtimeMillis() == mtime && cached.sizeBytes() == size) {
                List<RichTurn> turns = cached.turnsRef().get();
                if (turns != null) {
                    return turns;
                }
            }
        }
        List<RichTurn> parsed = KompileTranscriptFormat.readRichTurns(file).stream()
                .map(KompileAdapter::toDisplayRichTurn)
                .toList();
        synchronized (turnsCacheLock) {
            richTurnsCache.put(file, new CachedRichTurns(mtime, size, new SoftReference<>(parsed)));
        }
        return parsed;
    }

    private static RichTurn toDisplayRichTurn(RichTurn turn) {
        if (turn == null || !"user".equalsIgnoreCase(turn.role())) {
            return turn;
        }
        String cleaned = CliLiveEventLog.stripPromptWrappers(turn.content());
        if (cleaned == null || cleaned.equals(turn.content())) {
            return turn;
        }
        return new RichTurn(turn.role(), cleaned, turn.thinking(), turn.toolUses(), turn.timestamp(), turn.streaming());
    }

    @Override
    public SourceInfo discover() {
        Path dir = conversationsDir();
        if (!Files.isDirectory(dir)) {
            return SourceInfo.unavailable(ID, displayName(), dir.toString(), "directory missing");
        }
        int count = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.txt")) {
            for (Path ignored : stream) count++;
        } catch (IOException e) {
            return SourceInfo.unavailable(ID, displayName(), dir.toString(), e.getMessage());
        }
        return SourceInfo.available(ID, displayName(), dir.toString(), count);
    }

    @Override
    public List<ChatSessionSummary> list() throws IOException {
        Path dir = conversationsDir();
        if (!Files.isDirectory(dir)) return Collections.emptyList();
        List<ChatSessionSummary> out = new ArrayList<>();
        Set<Path> seen = new HashSet<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.txt")) {
            for (Path path : stream) {
                seen.add(path);
                String name = path.getFileName().toString();
                String id = name.substring(0, name.length() - 4);
                long mtimeMillis = 0L;
                long sizeBytes = -1L;
                try {
                    BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class);
                    mtimeMillis = attrs.lastModifiedTime().toMillis();
                    sizeBytes = attrs.size();
                } catch (IOException ignored) {
                    mtimeMillis = ChatAdapterSupport.lastModified(path);
                }
                long titleOverrideMtime = titleOverrideMtimeMillis(path);
                long liveMtime = CliLiveEventLog.fingerprint(dir, id)
                        .map(SessionFingerprint::lastModifiedMillis)
                        .orElse(0L);
                long effectiveMtimeMillis = Math.max(mtimeMillis, liveMtime);
                CachedSummary cached = summaryCache.get(path);
                if (cached != null && cached.mtimeMillis() == effectiveMtimeMillis
                        && cached.sizeBytes() == sizeBytes
                        && cached.titleOverrideMtimeMillis() == titleOverrideMtime) {
                    out.add(cached.summary());
                    continue;
                }
                KompileTranscriptFormat.SummaryMetadata meta = KompileTranscriptFormat.readSummaryMetadata(path);
                KompileTranscriptFormat.Header header = meta.header();
                ChatSessionSummary summary = new ChatSessionSummary(
                        id, ID, header.title(), header.agent(), meta.turnCount(),
                        effectiveMtimeMillis, header.workingDirectory());
                summaryCache.put(path, new CachedSummary(effectiveMtimeMillis, sizeBytes, titleOverrideMtime, summary));
                out.add(summary);
            }
        }
        summaryCache.keySet().retainAll(seen);
        out.sort((a, b) -> Long.compare(b.lastModifiedMillis(), a.lastModifiedMillis()));
        return out;
    }

    private static long titleOverrideMtimeMillis(Path transcriptFile) {
        Path titleFile = transcriptFile.resolveSibling(transcriptFile.getFileName() + ".title");
        if (!Files.isRegularFile(titleFile)) return -1L;
        try {
            return Files.getLastModifiedTime(titleFile).toMillis();
        } catch (IOException ignored) {
            return -1L;
        }
    }

    /**
     * Native transcript IDs are transport-independent. Only an existing transcript created by
     * the old browser alias scheme is translated; new sessions never receive a web prefix.
     * Existing transcripts must belong to the selected directory before a client can resume them.
     */
    public String resolveSessionId(Path workingDirectory, String sessionId) throws IOException {
        String id = ChatAdapterSupport.safeSessionId(sessionId)
                .filter(value -> value.length() <= 256 && value.matches("[A-Za-z0-9_.-]+"))
                .orElseThrow(() -> new IOException("Invalid transcript session id"));
        Path directory = workingDirectory.toRealPath();
        if (!Files.isRegularFile(conversationsDir().resolve(id + ".txt"))) {
            String legacy = legacyBrowserSessionId(directory, id);
            if (Files.isRegularFile(conversationsDir().resolve(legacy + ".txt"))) id = legacy;
        }
        if (Files.isRegularFile(conversationsDir().resolve(id + ".txt"))) {
            Path recorded = resolveWorkingDirectory(id)
                    .orElseThrow(() -> new IOException("Transcript has no recorded working directory: " + sessionId));
            if (!recorded.toRealPath().equals(directory))
                throw new IOException("Transcript belongs to a different working directory: " + sessionId);
        }
        return id;
    }

    public String readTitle(String sessionId) throws IOException {
        String safe = ChatAdapterSupport.safeSessionId(sessionId)
                .orElseThrow(() -> new IOException("Invalid session id"));
        Path file = conversationsDir().resolve(safe + ".txt");
        String override = KompileTranscriptFormat.readTitleOverride(file);
        if (override != null) {
            return override;
        }
        if (!Files.isRegularFile(file)) {
            return null;
        }
        return KompileTranscriptFormat.readHeader(file).title();
    }

    @Override
    public String resolveTitle(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank()) {
            return sessionId;
        }
        Optional<String> safe = ChatAdapterSupport.safeSessionId(sessionId);
        if (safe.isEmpty()) {
            return sessionId;
        }
        Path file = conversationsDir().resolve(safe.get() + ".txt");
        if (!Files.isRegularFile(file)) {
            return sessionId;
        }
        String title = readTitle(safe.get());
        return (title != null && !title.isBlank() && !"(untitled)".equalsIgnoreCase(title.trim()))
                ? title.trim() : sessionId;
    }

    public String rename(Path workingDirectory, String sessionId, String title) throws IOException {
        String id = resolveSessionId(workingDirectory, sessionId);
        return KompileTranscriptFormat.writeTitleOverride(conversationsDir().resolve(id + ".txt"), title);
    }

    /** Compatibility only: never use this to allocate a new transcript. */
    public static String legacyBrowserSessionId(Path directory, String browserSessionId) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            digest.update(directory.toAbsolutePath().normalize().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(browserSessionId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return "web-" + java.util.HexFormat.of().formatHex(digest.digest(), 0, 20);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    @Override
    public List<ChatTurn> readTurns(String sessionId) throws IOException {
        String safe = ChatAdapterSupport.safeSessionId(sessionId)
                .orElseThrow(() -> new IOException("Invalid session id: " + sessionId));
        Path file = conversationsDir().resolve(safe + ".txt");
        if (!Files.isRegularFile(file)) {
            synchronized (turnsCacheLock) {
                turnsCache.remove(file);
            }
            return Collections.emptyList();
        }
        BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
        long mtime = attrs.lastModifiedTime().toMillis();
        long size = attrs.size();
        synchronized (turnsCacheLock) {
            CachedTurns cached = turnsCache.get(file);
            if (cached != null && cached.mtimeMillis() == mtime && cached.sizeBytes() == size) {
                List<ChatTurn> turns = cached.turnsRef().get();
                if (turns != null) {
                    return turns;
                }
            }
        }
        List<ChatTurn> parsed = parseTranscript(file);
        synchronized (turnsCacheLock) {
            turnsCache.put(file, new CachedTurns(mtime, size, new SoftReference<>(parsed)));
        }
        return parsed;
    }

    /** Display-only projection; legacy readTurns/model restoration deliberately excludes this data. */
    public List<ai.kompile.cli.common.chat.sources.ProductDisplayTurn> readProductDisplayTurns(String sessionId) throws IOException {
        String safe = ChatAdapterSupport.safeSessionId(sessionId)
                .orElseThrow(() -> new IOException("Invalid session id: " + sessionId));
        return KompileTranscriptFormat.readProductDisplayTurns(conversationsDir().resolve(safe + ".txt"), safe);
    }

    /** True once this transcript holds the turns of the given vendor session. */
    public boolean carriesOver(String sessionId, String source, String nativeSessionId) throws IOException {
        String safe = ChatAdapterSupport.safeSessionId(sessionId)
                .orElseThrow(() -> new IOException("Invalid session id: " + sessionId));
        return KompileTranscriptFormat.carriesOver(conversationsDir().resolve(safe + ".txt"), source, nativeSessionId);
    }

    /** True once this transcript holds the turns of any vendor session. */
    public boolean carriesOverAny(String sessionId) throws IOException {
        String safe = ChatAdapterSupport.safeSessionId(sessionId)
                .orElseThrow(() -> new IOException("Invalid session id: " + sessionId));
        return KompileTranscriptFormat.carriesOverAny(conversationsDir().resolve(safe + ".txt"));
    }

    @Override
    public Optional<Path> resolveWorkingDirectory(String sessionId) throws IOException {
        String safe = ChatAdapterSupport.safeSessionId(sessionId)
                .orElseThrow(() -> new IOException("Invalid session id: " + sessionId));
        Path file = conversationsDir().resolve(safe + ".txt");
        return KompileTranscriptFormat.resolveWorkingDirectory(file);
    }

    static List<ChatTurn> parseTranscript(Path file) throws IOException {
        return KompileTranscriptFormat.readTurns(file);
    }
}
