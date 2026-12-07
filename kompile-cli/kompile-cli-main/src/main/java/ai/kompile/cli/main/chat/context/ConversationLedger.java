/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.context;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.chat.render.CompactionService;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.ReadOnlyFileSystemException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Durable, append-only source of truth for the context sent to chat providers.
 *
 * <p>Compaction never deletes events. A committed checkpoint changes only the
 * active projection: a portable summary represents events through
 * {@code coveredThroughSequence}, followed by all newer events verbatim. This
 * preserves the full audit trail while making compaction transactional and
 * resumable.</p>
 *
 * <p>A provider that keeps its own session (the Claude Code CLI) is recorded in a
 * journal record with the ledger version it has seen. A later process continues that
 * session only while the ledger is still at that version.</p>
 *
 * <p>Files sent with a user turn are stored once, by SHA-256, in a directory beside
 * the journal; the event records only the reference. A later process can therefore
 * resend an image from an earlier turn.</p>
 */
public final class ConversationLedger {

    public static final int SCHEMA_VERSION = 1;
    public static final String SUMMARY_MARKER = "[Compacted summary of prior conversation]\n";

    private final ObjectMapper objectMapper;
    private final List<Event> events = new ArrayList<>();
    private long version;
    private long nextSequence = 1L;
    private CompactionCheckpoint checkpoint;
    private ConversationLedgerJournal journal;
    private Path attachmentDirectory;
    private Path legacyAttachmentDirectory;
    /** Attachment bytes with no file: the ledger is unbound, or the write failed. */
    private final Map<String, byte[]> unpersistedAttachments = new HashMap<>();
    private NativeSession nativeSession;
    private String sessionId;
    /** The persist failure behind the last false return, for chaining into the surfaced error. */
    private Exception lastPersistFailure;
    private PersistenceException lastClassifiedFailure;

    public ConversationLedger(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    /** Bind this ledger to one chat session and restore its durable state. */
    public synchronized void configureSession(String requestedSessionId) {
        if (requestedSessionId == null || requestedSessionId.isBlank()) return;
        String normalized = requestedSessionId.strip();
        if (normalized.equals(sessionId)) return;
        if (sessionId != null && (!events.isEmpty() || checkpoint != null)) {
            throw new IllegalStateException("Conversation ledger is already bound to " + sessionId);
        }
        String safeFileName = safeSessionFileName(normalized);
        Path root = conversationsRoot();
        journal = new ConversationLedgerJournal(objectMapper, root, safeFileName);
        attachmentDirectory = journal.attachmentDirectory();
        legacyAttachmentDirectory = root.resolve(safeFileName + ".attachments");
        load();
        sessionId = normalized;
    }

    public synchronized boolean hasDurableState() {
        return !events.isEmpty() || checkpoint != null;
    }

    public synchronized String sessionId() {
        return sessionId;
    }

    public synchronized PersistenceException lastPersistenceFailure() {
        return lastClassifiedFailure;
    }

    public synchronized Event append(CompactionService.ConversationEntry entry) {
        Objects.requireNonNull(entry, "entry");
        Objects.requireNonNull(entry.type, "entry.type");
        Event event = new Event(
                nextSequence, entry.type, entry.role, entry.content,
                entry.toolName, entry.toolCallId, Instant.now(), entry.attachments, entry.outcome);
        if (!persist(version + 1, "event", event)) {
            throw lastClassifiedFailure != null
                    ? lastClassifiedFailure
                    : classifyFailure("Could not save conversation context", lastPersistFailure,
                            currentJournalPath(), sessionId);
        }
        events.add(event);
        version++;
        nextSequence++;
        return event;
    }

    /**
     * Re-open and replay the current session's journal from disk, clearing any stale
     * fingerprint, poisoned handle, or uncommitted EOF fragment. If the on-disk journal
     * cannot be opened (e.g. corrupt, retired, or locked), in-memory state stays untouched.
     */
    public synchronized RecoveryResult reloadFromDisk() {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalStateException("No durable conversation session is bound; nothing to reload.");
        }
        long previousVersion = version;
        boolean wasPoisoned = journal != null && journal.isPoisoned();
        String safeFileName = safeSessionFileName(sessionId);
        Path root = conversationsRoot();
        ConversationLedgerJournal candidate = new ConversationLedgerJournal(objectMapper, root, safeFileName);
        try {
            ConversationLedgerJournal.Restored restored = candidate.open();
            State state = restored.state();
            journal = candidate;
            attachmentDirectory = candidate.attachmentDirectory();
            legacyAttachmentDirectory = root.resolve(safeFileName + ".attachments");
            events.clear();
            if (state.events() != null) events.addAll(state.events());
            checkpoint = state.checkpoint();
            nativeSession = restored.nativeSession();
            version = state.version();
            nextSequence = events.size() + 1L;
            lastPersistFailure = null;
            lastClassifiedFailure = null;
            String summary = "Reloaded session " + sessionId + " from disk (version "
                    + previousVersion + " -> " + version + ", " + events.size() + " event"
                    + (events.size() == 1 ? "" : "s")
                    + (wasPoisoned ? ", cleared poisoned journal handle" : "") + ").";
            return new RecoveryResult("reload", sessionId, previousVersion, version,
                    events.size(), wasPoisoned, summary);
        } catch (IOException e) {
            throw classifyFailure("Could not recover conversation context", e,
                    candidate.journalFile(), sessionId);
        }
    }

    /**
     * Rescue the current in-memory conversation events, checkpoint, and readable attachments
     * into a brand-new durable session without modifying or deleting the old session's files.
     * On failure (e.g. disk still full), this ledger's in-memory state remains untouched.
     */
    public synchronized RecoveryResult forkToSession(String newSessionId) {
        if (newSessionId == null || newSessionId.isBlank()) {
            throw new IllegalArgumentException("New conversation session id must not be blank");
        }
        String normalized = newSessionId.strip();
        if (normalized.equals(sessionId)) {
            throw new IllegalArgumentException("Fork target session id must differ from current session " + sessionId);
        }
        String safeFileName = safeSessionFileName(normalized);
        Path root = conversationsRoot();
        long previousVersion = version;
        boolean wasPoisoned = journal != null && journal.isPoisoned();

        // Snapshot readable attachment bytes before opening the target journal.
        Map<String, byte[]> blobs = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> entry : unpersistedAttachments.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                blobs.put(entry.getKey(), entry.getValue().clone());
            }
        }
        for (Event event : events) {
            if (event.attachments() == null) continue;
            for (CompactionService.Attachment attachment : event.attachments()) {
                if (attachment == null || attachment.digest() == null
                        || blobs.containsKey(attachment.digest())) continue;
                byte[] bytes = readAttachment(attachment);
                if (bytes != null) blobs.put(attachment.digest(), bytes);
            }
        }

        ConversationLedgerJournal target = new ConversationLedgerJournal(objectMapper, root, safeFileName);
        try {
            ConversationLedgerJournal.Restored restored = target.open();
            State existing = restored.state();
            if (existing.version() > 0 || (existing.events() != null && !existing.events().isEmpty())
                    || existing.checkpoint() != null) {
                throw new IOException("Target session already exists on disk: " + normalized);
            }
            for (Map.Entry<String, byte[]> blob : blobs.entrySet()) {
                target.storeBlob(0L, blob.getKey(), blob.getValue());
            }
            long v = 0L;
            for (Event event : events) {
                target.append(v, v + 1L, "event", event);
                v++;
            }
            if (checkpoint != null) {
                target.append(v, v + 1L, "checkpoint", checkpoint);
                v++;
            }
            if (v == 0L) {
                // Verify the conversations root is writable even when forking an empty session.
                Files.createDirectories(root);
                Long usable = probeUsableSpace(target.journalFile());
                if (usable != null && usable <= LOW_DISK_THRESHOLD_BYTES) {
                    throw new IOException("No space left on device (" + formatBytes(usable) + " free)");
                }
            }
            sessionId = normalized;
            journal = target;
            attachmentDirectory = target.attachmentDirectory();
            legacyAttachmentDirectory = root.resolve(safeFileName + ".attachments");
            version = v;
            nextSequence = events.size() + 1L;
            nativeSession = null;
            unpersistedAttachments.clear();
            lastPersistFailure = null;
            lastClassifiedFailure = null;
            String summary = "Forked conversation into new session " + normalized
                    + " (" + events.size() + " event" + (events.size() == 1 ? "" : "s")
                    + (checkpoint != null ? " + compaction checkpoint" : "")
                    + ", version " + version + ").";
            return new RecoveryResult("fork", normalized, previousVersion, version,
                    events.size(), wasPoisoned, summary);
        } catch (IOException e) {
            throw classifyFailure("Could not fork conversation context to session " + normalized, e,
                    target.journalFile(), normalized);
        }
    }

    /** Current health snapshot for /recover status and error diagnostics. */
    public synchronized DiagnosticStatus diagnosticStatus() {
        Path path = currentJournalPath();
        boolean bound = journal != null;
        boolean poisoned = bound && journal.isPoisoned();
        boolean writable = !bound || journal.isCurrent(version);
        Long usable = probeUsableSpace(path != null ? path : conversationsRoot());
        return new DiagnosticStatus(sessionId, path, version, events.size(),
                bound, writable, poisoned, usable, lastClassifiedFailure);
    }

    public synchronized Snapshot snapshot() {
        List<Event> activeEvents = activeEvents();
        List<CompactionService.ConversationEntry> activeEntries = new ArrayList<>();
        if (checkpoint != null && checkpoint.summary() != null
                && !checkpoint.summary().isBlank()) {
            activeEntries.add(CompactionService.ConversationEntry.system(
                    SUMMARY_MARKER + checkpoint.summary()));
        }
        for (Event event : activeEvents) {
            activeEntries.add(event.toEntry());
        }
        return new Snapshot(
                version,
                List.copyOf(events),
                List.copyOf(activeEvents),
                List.copyOf(activeEntries),
                checkpoint);
    }

    /**
     * Atomically publish a new active-context checkpoint if no event changed
     * since the summarizer captured its input snapshot.
     */
    public synchronized boolean commitCompaction(
            long expectedVersion,
            long coveredThroughSequence,
            String summary,
            String strategy,
            String provider,
            String model,
            long tokensBefore,
            long tokensAfter) {
        return commitCompaction(
                expectedVersion, coveredThroughSequence, summary, strategy,
                provider, model, tokensBefore, tokensAfter, null);
    }

    public synchronized boolean commitNativeCompaction(
            long expectedVersion,
            long coveredThroughSequence,
            String portableSummary,
            String strategy,
            String provider,
            String model,
            long tokensBefore,
            long tokensAfter,
            JsonNode nativePayload) {
        return commitCompaction(
                expectedVersion, coveredThroughSequence, portableSummary, strategy,
                provider, model, tokensBefore, tokensAfter, nativePayload);
    }

    private boolean commitCompaction(
            long expectedVersion,
            long coveredThroughSequence,
            String summary,
            String strategy,
            String provider,
            String model,
            long tokensBefore,
            long tokensAfter,
            JsonNode nativePayload) {
        if (version != expectedVersion || summary == null || summary.isBlank()) {
            return false;
        }
        long priorCoverage = checkpoint == null ? 0L : checkpoint.coveredThroughSequence();
        long lastSequence = events.isEmpty() ? 0L : events.get(events.size() - 1).sequence();
        long coverage = Math.max(priorCoverage,
                Math.min(Math.max(0L, coveredThroughSequence), lastSequence));
        CompactionCheckpoint next = new CompactionCheckpoint(
                coverage,
                summary.strip(),
                strategy == null ? "generic" : strategy,
                provider,
                model,
                Math.max(0L, tokensBefore),
                Math.max(0L, tokensAfter),
                nativePayload == null ? null : nativePayload.deepCopy(),
                Instant.now());
        if (!persist(version + 1, "checkpoint", next)) return false;
        checkpoint = next;
        version++;
        return true;
    }

    /**
     * Record that a provider's own session now holds this conversation as of the
     * current version, so a later process can continue it.
     */
    public synchronized void recordNativeSession(
            String transport, String nativeSessionId, String instructionsDigest) {
        recordNativeSession(transport, nativeSessionId, instructionsDigest, null);
    }

    /** Save measured context with the same version/session receipt, never billing totals. */
    public synchronized void recordNativeSession(
            String transport, String nativeSessionId, String instructionsDigest,
            NativeContextUsage contextUsage) {
        if (transport == null || nativeSessionId == null || nativeSessionId.isBlank()) return;
        NativeSession next = new NativeSession(
                transport, nativeSessionId, version, instructionsDigest, Instant.now(), contextUsage);
        if (persist(version, "native", next)) nativeSession = next;
    }

    /**
     * The recorded session for {@code transport} if it holds exactly the current
     * conversation; null once anything changed after it (a turn on another route,
     * a compaction, a failed restore).
     */
    public synchronized NativeSession resumableNativeSession(String transport) {
        NativeSession saved = nativeSession;
        if (saved == null || !Objects.equals(saved.transport(), transport)
                || saved.sessionId() == null || saved.sessionId().isBlank()
                || version <= 0L || saved.syncedVersion() != version
                || (journal != null && !journal.isCurrent(version))) {
            return null;
        }
        return saved;
    }

    /**
     * Forget the recorded session for {@code transport}: the conversation moved to
     * a new one, so neither this process nor a later one may resume the old.
     */
    public synchronized void forgetNativeSession(String transport) {
        NativeSession saved = nativeSession;
        if (saved == null || !Objects.equals(saved.transport(), transport)) return;
        if (persist(version, "native", null)) nativeSession = null;
    }

    /**
     * Store a user-turn attachment's bytes so the turn can be resent after a restart.
     * Call before appending the event that references it. When the ledger is unbound,
     * or the write fails, the bytes stay in memory for this process.
     */
    public synchronized CompactionService.Attachment storeAttachment(
            String path, String mimeType, boolean image, byte[] data) {
        Objects.requireNonNull(data, "data");
        String digest = sha256(data);
        CompactionService.Attachment attachment = new CompactionService.Attachment(
                path, mimeType, image, digest, data.length);
        if (attachmentDirectory == null) {
            unpersistedAttachments.put(digest, data.clone());
            return attachment;
        }
        Path blob = attachmentDirectory.resolve(digest);
        // A damaged blob is rewritten: attaching the image again is what repairs it.
        if (holds(blob, digest)) return attachment;
        try {
            journal.storeBlob(version, digest, data);
            unpersistedAttachments.remove(digest);
        } catch (IOException e) {
            System.err.println("Warning: Could not save attachment " + path
                    + " for later turns: " + describe(e));
            unpersistedAttachments.put(digest, data.clone());
        }
        return attachment;
    }

    /**
     * The bytes stored for an attachment, or null when they are gone or no longer
     * match their digest.
     */
    public synchronized byte[] readAttachment(CompactionService.Attachment attachment) {
        if (attachment == null || attachment.digest() == null
                || !attachment.digest().matches("[0-9a-f]{64}")) {
            return null;
        }
        byte[] held = unpersistedAttachments.get(attachment.digest());
        if (held != null) return held.clone();
        if (attachmentDirectory == null) return null;
        try {
            Path blob = attachmentDirectory.resolve(attachment.digest());
            if (!Files.exists(blob) && legacyAttachmentDirectory != null) {
                blob = legacyAttachmentDirectory.resolve(attachment.digest());
            }
            if (Files.isSymbolicLink(blob) || Files.isSymbolicLink(blob.getParent())) return null;
            byte[] data = Files.readAllBytes(blob);
            if (sha256(data).equals(attachment.digest())) return data;
            System.err.println("Warning: Saved attachment " + attachment.path()
                    + " is damaged; it will not be resent");
        } catch (NoSuchFileException ignored) {
            // Removed outside Kompile; the caller reports it as unavailable.
        } catch (IOException e) {
            System.err.println("Warning: Could not read saved attachment "
                    + attachment.path() + ": " + describe(e));
        }
        return null;
    }

    private static boolean holds(Path blob, String digest) {
        try {
            return Files.isRegularFile(blob) && sha256(Files.readAllBytes(blob)).equals(digest);
        } catch (IOException e) {
            return false;
        }
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    /** Replace imported legacy context only when no durable ledger exists. */
    public synchronized void importLegacyTurns(
            List<ai.kompile.cli.main.chat.ChatHistory.Turn> turns) {
        if (hasDurableState() || turns == null) return;
        for (ai.kompile.cli.main.chat.ChatHistory.Turn turn : turns) {
            if (turn == null || turn.content() == null) continue;
            if ("user".equalsIgnoreCase(turn.role())) {
                append(CompactionService.ConversationEntry.user(turn.content()));
            } else if ("assistant".equalsIgnoreCase(turn.role())) {
                append(CompactionService.ConversationEntry.assistant(turn.content()));
            }
        }
    }

    private List<Event> activeEvents() {
        long covered = checkpoint == null ? 0L : checkpoint.coveredThroughSequence();
        return events.stream().filter(event -> event.sequence() > covered).toList();
    }

    private static final long LOW_DISK_THRESHOLD_BYTES = 4096L;

    private static Path conversationsRoot() {
        return KompileHome.homeDirectory().toPath().resolve("conversations");
    }

    private static String safeSessionFileName(String normalized) {
        String safeFileName = normalized.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safeFileName.isBlank() || ".".equals(safeFileName)
                || "..".equals(safeFileName)) {
            throw new IllegalArgumentException("Invalid conversation session id");
        }
        return safeFileName;
    }

    private Path currentJournalPath() {
        return journal == null ? null : journal.journalFile();
    }

    private void load() {
        try {
            ConversationLedgerJournal.Restored restored = journal.open();
            State state = restored.state();
            events.clear();
            if (state.events() != null) events.addAll(state.events());
            checkpoint = state.checkpoint();
            nativeSession = restored.nativeSession();
            version = state.version();
            nextSequence = events.size() + 1L;
            lastPersistFailure = null;
            lastClassifiedFailure = null;
        } catch (IOException e) {
            // Never reset and overwrite a corrupt source of truth.
            throw classifyFailure("Could not restore conversation context", e,
                    currentJournalPath(), sessionId);
        }
    }

    private boolean persist(long newVersion, String kind, Object payload) {
        if (journal == null) return true;
        try {
            journal.append(version, newVersion, kind, payload);
            lastPersistFailure = null;
            lastClassifiedFailure = null;
            return true;
        } catch (IOException | IllegalArgumentException e) {
            lastPersistFailure = e instanceof IOException ? e : new IOException(e.toString(), e);
            lastClassifiedFailure = classifyFailure("Could not save conversation context",
                    lastPersistFailure, currentJournalPath(), sessionId);
            System.err.println("Warning: " + lastClassifiedFailure.getMessage());
            return false;
        }
    }

    /** Never print a bare "null": interrupted and async-closed channels have no message. */
    private static String describe(Throwable failure) {
        if (failure == null) return "unknown failure";
        String message = failure.getMessage();
        return failure.getClass().getSimpleName()
                + (message == null || message.isBlank() ? "" : ": " + message);
    }

    static PersistenceException classifyFailure(
            String operationPrefix, Throwable cause, Path journalPath, String sessionId) {
        String combined = collectMessages(cause);
        String lower = combined.toLowerCase(Locale.ROOT);
        Long usableBytes = probeUsableSpace(journalPath);
        String location = journalPath == null ? "~/.kompile/conversations" : journalPath.toString();

        // Check poisoned journal first so a stale poison state explains both the original
        // cause and that /recover is required to resync even after the cause is resolved.
        if (lower.contains("journal is poisoned") || lower.contains("not writable at version")) {
            String detail = firstNonBlankMessage(cause);
            if (usableBytes != null && usableBytes <= LOW_DISK_THRESHOLD_BYTES) {
                detail = detail + " (" + formatBytes(usableBytes) + " free on " + location + ")";
            }
            return new PersistenceException(
                    operationPrefix,
                    FailureReason.JOURNAL_POISONED,
                    journalPath,
                    detail,
                    "Resolve the underlying issue, then run /recover to resync from disk or /recover fork to continue in a new session.",
                    cause);
        }

        if (isDiskFull(cause, lower)) {
            String space = usableBytes == null ? "" : formatBytes(usableBytes) + " free at ";
            String detail = space + location + " — " + firstNonBlankMessage(cause);
            return new PersistenceException(
                    operationPrefix,
                    FailureReason.DISK_FULL,
                    journalPath,
                    detail,
                    "Free disk space (or run /gc), then retry your message or run /recover.",
                    cause);
        }

        if (hasCauseType(cause, AccessDeniedException.class)
                || hasCauseType(cause, ReadOnlyFileSystemException.class)
                || lower.contains("permission denied")
                || lower.contains("read-only file system")
                || lower.contains("operation not permitted")) {
            Path targetDir = journalPath != null && journalPath.getParent() != null
                    ? journalPath.getParent() : conversationsRoot();
            return new PersistenceException(
                    operationPrefix,
                    FailureReason.PERMISSION_DENIED,
                    journalPath,
                    location + " — " + firstNonBlankMessage(cause),
                    "Fix write permissions or filesystem mount mode for " + targetDir + ", then retry or run /recover.",
                    cause);
        }

        if (lower.contains("retention is active")) {
            return new PersistenceException(
                    operationPrefix,
                    FailureReason.LOCK_CONTENTION,
                    journalPath,
                    firstNonBlankMessage(cause),
                    "Conversation retention/GC is holding the lock; wait a moment and retry your message.",
                    cause);
        }

        if (hasCauseType(cause, OverlappingFileLockException.class)
                || lower.contains("writer is active")
                || lower.contains("lease already held")) {
            String who = sessionId == null ? "this session" : "session " + sessionId;
            return new PersistenceException(
                    operationPrefix,
                    FailureReason.LOCK_CONTENTION,
                    journalPath,
                    firstNonBlankMessage(cause),
                    "Another Kompile process or tab is writing to " + who
                            + ". Close it and run /recover, or run /recover fork to continue in a new session.",
                    cause);
        }

        if (lower.contains("stale conversation ledger")) {
            return new PersistenceException(
                    operationPrefix,
                    FailureReason.STALE_LEDGER,
                    journalPath,
                    stripLeadingPrefix(firstNonBlankMessage(cause), "Stale conversation ledger:"),
                    "Another writer updated this session on disk. Run /recover to reload the latest state from disk, or /recover fork to branch your in-memory context into a new session.",
                    cause);
        }

        if (lower.contains("conversation is retired")) {
            return new PersistenceException(
                    operationPrefix,
                    FailureReason.SESSION_RETIRED,
                    journalPath,
                    firstNonBlankMessage(cause),
                    "This session was archived/retired by retention. Run /recover fork to continue in a new session, or restore the archive.",
                    cause);
        }

        if (lower.contains("corrupt conversation journal")
                || hasCauseType(cause, com.fasterxml.jackson.core.JsonProcessingException.class)) {
            return new PersistenceException(
                    operationPrefix,
                    FailureReason.JOURNAL_CORRUPT,
                    journalPath,
                    location + " — " + stripLeadingPrefix(firstNonBlankMessage(cause), "Corrupt conversation journal:"),
                    "The journal on disk was left untouched. Run /recover fork to save your current in-memory context into a new session.",
                    cause);
        }

        if (hasCauseType(cause, NoSuchFileException.class)
                || lower.contains("disappeared")
                || lower.contains("truncated conversation journal")) {
            return new PersistenceException(
                    operationPrefix,
                    FailureReason.JOURNAL_MISSING,
                    journalPath,
                    firstNonBlankMessage(cause),
                    "Run /recover fork to persist your current in-memory context into a new session.",
                    cause);
        }

        if (hasCauseType(cause, ClosedByInterruptException.class)
                || hasCauseType(cause, ClosedChannelException.class)
                || hasCauseType(cause, InterruptedIOException.class)
                || lower.contains("closedbyinterruptexception")) {
            return new PersistenceException(
                    operationPrefix,
                    FailureReason.INTERRUPTED,
                    journalPath,
                    firstNonBlankMessage(cause),
                    "The write was interrupted mid-flight. Retry your message, or run /recover if the error repeats.",
                    cause);
        }

        // Fallback: if the filesystem has effectively zero usable bytes, surface disk full.
        if (usableBytes != null && usableBytes <= LOW_DISK_THRESHOLD_BYTES) {
            return new PersistenceException(
                    operationPrefix,
                    FailureReason.DISK_FULL,
                    journalPath,
                    formatBytes(usableBytes) + " free at " + location + " — " + firstNonBlankMessage(cause),
                    "Free disk space (or run /gc), then retry your message or run /recover.",
                    cause);
        }

        String detail = firstNonBlankMessage(cause) + " (" + location
                + (usableBytes != null ? ", " + formatBytes(usableBytes) + " free" : "") + ")";
        return new PersistenceException(
                operationPrefix,
                FailureReason.IO_ERROR,
                journalPath,
                detail,
                "Retry your message, run /recover to reload from disk, or run /recover fork to continue in a new session.",
                cause);
    }

    private static boolean isDiskFull(Throwable cause, String lowerMessages) {
        return lowerMessages.contains("no space left")
                || lowerMessages.contains("enospc")
                || lowerMessages.contains("disk full")
                || lowerMessages.contains("quota exceeded")
                || lowerMessages.contains("edquot")
                || lowerMessages.contains("not enough space");
    }

    private static boolean hasCauseType(Throwable cause, Class<? extends Throwable> type) {
        Throwable cursor = cause;
        int depth = 0;
        while (cursor != null && depth++ < 16) {
            if (type.isInstance(cursor)) return true;
            for (Throwable suppressed : cursor.getSuppressed()) {
                if (type.isInstance(suppressed)) return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static String collectMessages(Throwable cause) {
        StringBuilder sb = new StringBuilder();
        Throwable cursor = cause;
        int depth = 0;
        while (cursor != null && depth++ < 16) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(describe(cursor));
            for (Throwable suppressed : cursor.getSuppressed()) {
                sb.append(" [suppressed: ").append(describe(suppressed)).append(']');
            }
            cursor = cursor.getCause();
        }
        return sb.toString();
    }

    private static String stripLeadingPrefix(String message, String prefix) {
        if (message == null) return "";
        if (message.regionMatches(true, 0, prefix, 0, prefix.length())) {
            String rest = message.substring(prefix.length()).strip();
            if (!rest.isEmpty()) return rest;
        }
        return message;
    }

    private static String firstNonBlankMessage(Throwable cause) {
        Throwable cursor = cause;
        int depth = 0;
        while (cursor != null && depth++ < 16) {
            String msg = cursor.getMessage();
            if (msg != null && !msg.isBlank()) return msg;
            cursor = cursor.getCause();
        }
        return describe(cause);
    }

    private static Long probeUsableSpace(Path path) {
        Path candidate = path == null ? conversationsRoot() : path;
        while (candidate != null && !Files.exists(candidate)) {
            candidate = candidate.getParent();
        }
        if (candidate == null) return null;
        try {
            FileStore store = Files.getFileStore(candidate);
            return store.getUsableSpace();
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024.0) return String.format(Locale.ROOT, "%.1f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024.0) return String.format(Locale.ROOT, "%.1f MB", mb);
        return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0);
    }

    public enum FailureReason {
        DISK_FULL("disk full"),
        PERMISSION_DENIED("permission denied"),
        LOCK_CONTENTION("lock contention"),
        STALE_LEDGER("stale session"),
        JOURNAL_POISONED("journal unwritable"),
        SESSION_RETIRED("session retired"),
        JOURNAL_MISSING("journal missing"),
        JOURNAL_CORRUPT("corrupt journal"),
        INTERRUPTED("interrupted I/O"),
        IO_ERROR("I/O error");

        private final String label;

        FailureReason(String label) { this.label = label; }

        public String label() { return label; }
    }

    /**
     * Structured persistence failure carrying the classified cause, journal path, and
     * concrete recovery action. Extends {@link IllegalStateException} for caller compatibility.
     */
    public static final class PersistenceException extends IllegalStateException {
        private final FailureReason reason;
        private final Path journalPath;
        private final String detail;
        private final String recoveryHint;

        PersistenceException(
                String operationPrefix,
                FailureReason reason,
                Path journalPath,
                String detail,
                String recoveryHint,
                Throwable cause) {
            super(operationPrefix + " (" + reason.label() + ": " + detail + "). " + recoveryHint, cause);
            this.reason = reason;
            this.journalPath = journalPath;
            this.detail = detail;
            this.recoveryHint = recoveryHint;
        }

        public FailureReason reason() { return reason; }
        public Path journalPath() { return journalPath; }
        public String detail() { return detail; }
        public String recoveryHint() { return recoveryHint; }
    }

    public record RecoveryResult(
            String mode,
            String sessionId,
            long previousVersion,
            long currentVersion,
            int eventCount,
            boolean clearedPoison,
            String summary) {
    }

    public record DiagnosticStatus(
            String sessionId,
            Path journalPath,
            long version,
            int eventCount,
            boolean bound,
            boolean writable,
            boolean poisoned,
            Long usableSpaceBytes,
            PersistenceException lastFailure) {

        public String format() {
            StringBuilder sb = new StringBuilder();
            sb.append("Session: ").append(sessionId == null ? "(unbound)" : sessionId).append('\n');
            sb.append("Journal: ").append(journalPath == null ? "(in-memory only)" : journalPath).append('\n');
            sb.append("State:   version ").append(version)
                    .append(", ").append(eventCount).append(" event").append(eventCount == 1 ? "" : "s")
                    .append(", ").append(poisoned ? "POISONED" : (writable ? "writable" : "stale/locked"))
                    .append('\n');
            if (usableSpaceBytes != null) {
                sb.append("Disk:    ").append(formatBytes(usableSpaceBytes)).append(" free\n");
            }
            if (lastFailure != null) {
                sb.append("Last error: [").append(lastFailure.reason().label()).append("] ")
                        .append(lastFailure.detail()).append('\n');
                sb.append("Suggested:  ").append(lastFailure.recoveryHint());
            } else if (!writable || poisoned) {
                sb.append("Suggested:  Run /recover to reload from disk, or /recover fork to continue in a new session.");
            } else {
                sb.append("Health:  OK");
            }
            return sb.toString();
        }
    }

    public record Event(
            long sequence,
            CompactionService.EntryType type,
            String role,
            String content,
            String toolName,
            String toolCallId,
            Instant createdAt,
            @JsonInclude(JsonInclude.Include.NON_EMPTY)
            List<CompactionService.Attachment> attachments,
            @JsonInclude(JsonInclude.Include.NON_NULL) CompactionService.ToolOutcome outcome) {

        public Event(long sequence, CompactionService.EntryType type, String role, String content,
                     String toolName, String toolCallId, Instant createdAt,
                     List<CompactionService.Attachment> attachments) {
            this(sequence, type, role, content, toolName, toolCallId, createdAt, attachments, null);
        }

        public Event {
            // Ledgers written before attachments were recorded have no such field.
            attachments = attachments == null ? List.of()
                    : attachments.stream().filter(Objects::nonNull).toList();
        }

        public CompactionService.ConversationEntry toEntry() {
            return new CompactionService.ConversationEntry(
                    type, role, content, toolName, toolCallId, attachments, outcome);
        }
    }

    public record CompactionCheckpoint(
            long coveredThroughSequence,
            String summary,
            String strategy,
            String provider,
            String model,
            long tokensBefore,
            long tokensAfter,
            JsonNode nativePayload,
            Instant createdAt) {
    }

    public record State(
            int schemaVersion,
            long version,
            List<Event> events,
            CompactionCheckpoint checkpoint) {
    }

    /** Last measured request input and native limits, scoped to its selected model. */
    public record NativeContextUsage(
            String model, long inputTokens, long historyTokens, int contextWindow, int maxOutputTokens) {
    }

    /** A provider's own session and the ledger version it holds. */
    public record NativeSession(
            String transport,
            String sessionId,
            long syncedVersion,
            String instructionsDigest,
            Instant updatedAt,
            NativeContextUsage contextUsage) {
        public NativeSession(String transport, String sessionId, long syncedVersion,
                             String instructionsDigest, Instant updatedAt) {
            this(transport, sessionId, syncedVersion, instructionsDigest, updatedAt, null);
        }
    }

    public record Snapshot(
            long version,
            List<Event> allEvents,
            List<Event> activeEvents,
            List<CompactionService.ConversationEntry> activeEntries,
            CompactionCheckpoint checkpoint) {

        public long coveredThroughForPrefix(int activeEndExclusive) {
            long covered = checkpoint == null ? 0L : checkpoint.coveredThroughSequence();
            int summaryOffset = checkpoint == null ? 0 : 1;
            int eventCount = Math.max(0,
                    Math.min(activeEvents.size(), activeEndExclusive - summaryOffset));
            for (int i = 0; i < eventCount; i++) {
                covered = Math.max(covered, activeEvents.get(i).sequence());
            }
            return covered;
        }
    }
}
