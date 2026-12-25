/*
 *   Copyright 2026 Kompile Inc.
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

package ai.kompile.cli.main.chat.context;

import ai.kompile.cli.common.chat.vcc.VccRecord;
import ai.kompile.cli.common.chat.vcc.ViewOrientedConversationCompiler;
import ai.kompile.cli.main.chat.render.CompactionService;
import ai.kompile.cli.main.chat.tools.DurableToolResultStore;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bridges Kompile's CLI and Web harness compaction pipeline with the View-oriented
 * Conversation Compiler (VCC, arXiv:2603.29678).
 * <p>
 * During compaction:
 * <ol>
 *   <li>Converts the prefix {@link CompactionService.ConversationEntry} sequence into
 *       {@link VccRecord}s (preserving any prior continuation summary separately so multi-epoch
 *       compactions never lose earlier state).</li>
 *   <li>Compiles the trace once to produce the lossless Full View ({@code V_full}) and assigns
 *       deterministic 1-based line numbers before any lowering.</li>
 *   <li>Archives {@code V_full} in {@link DurableToolResultStore} so every cross-view pointer
 *       {@code (handle:start-end)} emitted in the UI View ({@code V_ui}) resolves directly via
 *       {@code fetch_result(result_id=handle, offset=start, limit=end-start+1)}.</li>
 *   <li>Supplies the compact {@code V_ui} to the LLM summarizer (reducing reflector token cost
 *       and improving focus) and to deterministic fallback digests, and attaches a compact
 *       {@code <kompile_vcc_trace>} recovery pointer block to the committed checkpoint.</li>
 * </ol>
 */
public final class VccCompactionSupport {

    public static final String VCC_TRACE_OPEN_TAG = "<kompile_vcc_trace";
    private static final int DEFAULT_DIGEST_MAX_CHARS = 8_000;

    private VccCompactionSupport() {
    }

    /**
     * Compiled VCC bundle for one compaction pass.
     *
     * @param compiled       compiled VCC IR + full view with fixed 1-based line coordinates
     * @param fullViewHandle durable {@code fetch_result} handle for {@code V_full}, or {@code null}
     *                       when archival was unavailable or skipped
     * @param refLabel       pointer target embedded in {@code uiView} ({@code fullViewHandle} or {@code "vcc"})
     * @param uiView         lowered VCC UI / brief view with line-range pointers into {@code V_full}
     * @param priorSummary   extracted prior compaction summary if entry 0 carried {@link ConversationLedger#SUMMARY_MARKER}
     */
    public record CompiledBundle(
            ViewOrientedConversationCompiler.CompiledConversation compiled,
            String fullViewHandle,
            String refLabel,
            String uiView,
            String priorSummary) {

        public boolean hasArchiveHandle() {
            return fullViewHandle != null && !fullViewHandle.isBlank();
        }

        public int fullViewLines() {
            return compiled == null ? 0 : compiled.totalLines();
        }

        /**
         * Structured input for the LLM compaction summarizer: any prior continuation summary
         * followed by the VCC UI View carrying exact {@code (ref:start-end)} pointers into
         * the lossless full view.
         */
        public String summarizerTranscript() {
            StringBuilder sb = new StringBuilder();
            if (priorSummary != null && !priorSummary.isBlank()) {
                sb.append("[PRIOR CONTINUATION SUMMARY]\n")
                        .append(priorSummary.strip())
                        .append("\n\n");
            }
            String body = (uiView != null && !uiView.isBlank())
                    ? uiView
                    : (compiled != null ? compiled.fullView() : "");
            if (!body.isBlank()) {
                sb.append("[VCC UI VIEW");
                if (hasArchiveHandle()) {
                    sb.append(" — full_view_handle=").append(fullViewHandle);
                }
                if (fullViewLines() > 0) {
                    sb.append(" lines=").append(fullViewLines());
                }
                sb.append("]\n").append(body.strip());
            }
            return sb.toString().strip();
        }

        /**
         * Deterministic no-LLM continuation digest built directly from the VCC UI View
         * (with prior summary preserved when present), bounded to {@code maxChars}.
         */
        public String deterministicDigest() {
            return deterministicDigest(DEFAULT_DIGEST_MAX_CHARS);
        }

        public String deterministicDigest(int maxChars) {
            int cap = Math.max(1_024, maxChars);
            StringBuilder sb = new StringBuilder();
            if (priorSummary != null && !priorSummary.isBlank()) {
                sb.append(priorSummary.strip()).append("\n\n");
            }
            String body = (uiView != null && !uiView.isBlank())
                    ? uiView
                    : (compiled != null ? compiled.fullView() : "");
            if (!body.isBlank()) {
                sb.append(body.strip());
            }
            String text = sb.toString().strip();
            if (text.length() <= cap) {
                return text;
            }
            // Keep the newest part of the UI view when exceeding cap, preserving the prior summary header
            if (priorSummary != null && !priorSummary.isBlank() && priorSummary.length() < cap / 2) {
                String head = priorSummary.strip() + "\n\n... (earlier VCC UI view lines omitted; resolve via full view handle)\n";
                int remain = Math.max(256, cap - head.length());
                String tail = body.length() <= remain ? body : body.substring(body.length() - remain);
                return (head + tail).strip();
            }
            String prefix = "... (earlier VCC UI view lines omitted; resolve via full view handle)\n";
            int remain = Math.max(256, cap - prefix.length());
            return (prefix + text.substring(text.length() - remain)).strip();
        }

        /**
         * Compact recovery instruction block pointing post-compaction turns to the archived
         * lossless VCC Full View handle and role-aware {@code transcript_search} VCC actions.
         */
        public String recoveryBlock(String sessionId) {
            if (!hasArchiveHandle() || fullViewLines() <= 0) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            sb.append("<kompile_vcc_trace handle=\"").append(fullViewHandle)
                    .append("\" lines=\"").append(fullViewLines()).append('"');
            if (sessionId != null && !sessionId.isBlank()) {
                sb.append(" session=\"").append(sessionId.strip()).append('"');
            }
            sb.append(">\n");
            sb.append("Lossless pre-compaction trace compiled with VCC (").append(fullViewLines()).append(" lines).\n");
            sb.append("- Jump to any (").append(fullViewHandle)
                    .append(":start-end) pointer: fetch_result(result_id=\"").append(fullViewHandle)
                    .append("\", offset=<start>, limit=<end-start+1>)\n");
            if (sessionId != null && !sessionId.isBlank()) {
                sb.append("- Role-aware adaptive search: transcript_search(action=\"vcc_grep\", session_id=\"")
                        .append(sessionId.strip()).append("\", pattern=\"<regex>\")\n");
                sb.append("- Session UI overview: transcript_search(action=\"vcc_ui\", session_id=\"")
                        .append(sessionId.strip()).append("\")\n");
            }
            sb.append("</kompile_vcc_trace>");
            return sb.toString();
        }

        /** Append {@link #recoveryBlock(String)} to {@code summary} when a handle exists. */
        public String appendRecoveryBlock(String summary, String sessionId) {
            if (summary == null || summary.isBlank()) {
                return summary;
            }
            String block = recoveryBlock(sessionId);
            if (block == null || block.isBlank() || summary.contains(fullViewHandle)) {
                // Even if summary already contains pointers using the handle, include the tag once
                // unless the tag itself is already present.
                if (block == null || block.isBlank() || summary.contains(VCC_TRACE_OPEN_TAG)) {
                    return summary;
                }
            }
            return summary.stripTrailing() + "\n\n" + block;
        }
    }

    /** Compile in memory without archiving to disk (e.g. unit tests or subagents without durable store). */
    public static CompiledBundle compile(List<CompactionService.ConversationEntry> entries, ObjectMapper mapper) {
        return compileAndArchive(entries, null, null, mapper);
    }

    /**
     * Compile {@code entries} through VCC and archive the lossless Full View in {@code archive}
     * when available, wiring the live {@code fetch_result} handle into every UI View pointer.
     */
    public static CompiledBundle compileAndArchive(
            List<CompactionService.ConversationEntry> entries,
            DurableToolResultStore archive,
            String sessionId,
            ObjectMapper mapper) {
        Conversion conversion = convertEntries(entries);
        ViewOrientedConversationCompiler.CompiledConversation compiled =
                ViewOrientedConversationCompiler.compile(conversion.records(), mapper);

        String handle = null;
        if (archive != null && !compiled.isEmpty()) {
            try {
                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("format", "vcc_full_view");
                metadata.put("lines", compiled.totalLines());
                metadata.put("entries", entries == null ? 0 : entries.size());
                handle = archive.store(sessionId, "vcc_full_view", compiled.fullView(), metadata);
            } catch (Exception ignored) {
                // Archival failure must never break compaction; pointers fall back to "vcc".
                handle = null;
            }
        }

        String refLabel = (handle != null && !handle.isBlank()) ? handle : "vcc";
        String uiView = compiled.isEmpty() ? "" : compiled.uiView(refLabel);
        return new CompiledBundle(compiled, handle, refLabel, uiView, conversion.priorSummary());
    }

    /** Convert {@link CompactionService.ConversationEntry} items into {@link VccRecord}s. */
    public static List<VccRecord> toRecords(List<CompactionService.ConversationEntry> entries) {
        return convertEntries(entries).records();
    }

    /**
     * Convert durable {@link ConversationLedger.Event} records into {@link VccRecord}s,
     * inserting a {@link VccRecord.Kind#COMPACT_BOUNDARY} after {@code checkpointCoveredThrough}
     * when positive so VCC compiles multi-epoch chains cleanly.
     */
    public static List<VccRecord> fromLedgerEvents(
            List<ConversationLedger.Event> events, long checkpointCoveredThrough) {
        if (events == null || events.isEmpty()) {
            return List.of();
        }
        List<VccRecord> records = new ArrayList<>(events.size() + 1);
        boolean boundaryEmitted = false;
        for (ConversationLedger.Event event : events) {
            if (event == null || event.type() == null) continue;
            if (!boundaryEmitted && checkpointCoveredThrough > 0L
                    && event.sequence() > checkpointCoveredThrough) {
                records.add(VccRecord.compactBoundary());
                boundaryEmitted = true;
            }
            VccRecord rec = entryToRecord(event.toEntry(), false);
            if (rec != null) {
                records.add(rec);
            }
        }
        return records;
    }

    /**
     * Load a saved session's durable {@link ConversationLedger} from disk and compile its
     * chronological chains through VCC. Returns an empty list if no durable ledger exists.
     */
    public static List<ViewOrientedConversationCompiler.CompiledConversation> compileSessionLedger(
            String sessionId, ObjectMapper mapper) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        ConversationLedger ledger = new ConversationLedger(mapper != null ? mapper : new ObjectMapper());
        try {
            ledger.configureSession(sessionId);
        } catch (Exception ignored) {
            return List.of();
        }
        if (!ledger.hasDurableState()) {
            return List.of();
        }
        ConversationLedger.Snapshot snapshot = ledger.snapshot();
        long covered = snapshot.checkpoint() == null ? 0L : snapshot.checkpoint().coveredThroughSequence();
        List<VccRecord> records = fromLedgerEvents(snapshot.allEvents(), covered);
        if (records.isEmpty()) {
            return List.of();
        }
        return ViewOrientedConversationCompiler.compileChains(records, mapper);
    }

    /**
     * Fallback frontend for plain-text Kompile transcripts (when a session predates the durable
     * {@link ConversationLedger}): parses {@code USER:}/{@code ASSISTANT:}/{@code SYSTEM:} blocks
     * into {@link VccRecord}s and compiles them into one VCC chain.
     */
    public static ViewOrientedConversationCompiler.CompiledConversation compilePlainTranscript(
            String transcriptText, ObjectMapper mapper) {
        if (transcriptText == null || transcriptText.isBlank()) {
            return ViewOrientedConversationCompiler.compile(List.of(), mapper);
        }
        List<VccRecord> records = new ArrayList<>();
        String currentRole = null;
        StringBuilder currentBody = new StringBuilder();
        for (String line : transcriptText.split("\r?\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.startsWith("USER:") || trimmed.equals("[USER]") || trimmed.equals("### User")) {
                flushPlainTurn(records, currentRole, currentBody);
                currentRole = "user";
                String rest = trimmed.startsWith("USER:") ? trimmed.substring("USER:".length()).trim() : "";
                if (!rest.isEmpty()) currentBody.append(rest);
            } else if (trimmed.startsWith("ASSISTANT:") || trimmed.equals("[ASSISTANT]") || trimmed.equals("### Assistant")) {
                flushPlainTurn(records, currentRole, currentBody);
                currentRole = "assistant";
                String rest = trimmed.startsWith("ASSISTANT:") ? trimmed.substring("ASSISTANT:".length()).trim() : "";
                if (!rest.isEmpty()) currentBody.append(rest);
            } else if (trimmed.startsWith("SYSTEM:") || trimmed.equals("[SYSTEM]")) {
                flushPlainTurn(records, currentRole, currentBody);
                currentRole = "system";
                String rest = trimmed.startsWith("SYSTEM:") ? trimmed.substring("SYSTEM:".length()).trim() : "";
                if (!rest.isEmpty()) currentBody.append(rest);
            } else if (currentRole != null) {
                if (!currentBody.isEmpty()) currentBody.append('\n');
                currentBody.append(line);
            }
        }
        flushPlainTurn(records, currentRole, currentBody);
        if (records.isEmpty()) {
            records.add(VccRecord.user(transcriptText));
        }
        return ViewOrientedConversationCompiler.compile(records, mapper);
    }

    private static void flushPlainTurn(List<VccRecord> records, String role, StringBuilder body) {
        if (role == null) return;
        String text = body.toString().trim();
        body.setLength(0);
        if (text.isEmpty()) return;
        switch (role) {
            case "user" -> records.add(VccRecord.user(text));
            case "assistant" -> records.add(VccRecord.assistant(text));
            case "system" -> records.add(VccRecord.system(text));
            default -> { }
        }
    }

    private record Conversion(List<VccRecord> records, String priorSummary) {
    }

    private static Conversion convertEntries(List<CompactionService.ConversationEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return new Conversion(List.of(), null);
        }
        List<VccRecord> records = new ArrayList<>(entries.size());
        StringBuilder priorSummaries = new StringBuilder();
        for (CompactionService.ConversationEntry entry : entries) {
            if (entry == null || entry.type == null) continue;
            if (entry.type == CompactionService.EntryType.SYSTEM
                    && entry.content != null
                    && entry.content.startsWith(ConversationLedger.SUMMARY_MARKER)) {
                String prior = entry.content.substring(ConversationLedger.SUMMARY_MARKER.length()).strip();
                if (!prior.isEmpty()) {
                    if (!priorSummaries.isEmpty()) priorSummaries.append("\n\n");
                    priorSummaries.append(prior);
                }
                continue;
            }
            VccRecord rec = entryToRecord(entry, true);
            if (rec != null) {
                records.add(rec);
            }
        }
        String prior = priorSummaries.isEmpty() ? null : priorSummaries.toString();
        return new Conversion(records, prior);
    }

    private static VccRecord entryToRecord(CompactionService.ConversationEntry entry, boolean skipCompactSummaryMarker) {
        if (entry == null || entry.type == null) {
            return null;
        }
        return switch (entry.type) {
            case SYSTEM -> {
                if (entry.content == null || entry.content.isBlank()) yield null;
                if (skipCompactSummaryMarker && entry.content.startsWith(ConversationLedger.SUMMARY_MARKER)) {
                    yield null;
                }
                yield VccRecord.system(entry.content);
            }
            case USER -> {
                List<String> attachmentMarkers = formatAttachments(entry.attachments);
                String text = entry.content == null ? "" : entry.content;
                if (text.isBlank() && attachmentMarkers.isEmpty()) yield null;
                yield VccRecord.user(text, attachmentMarkers);
            }
            case ASSISTANT -> {
                if (entry.content == null || entry.content.isBlank()) yield null;
                yield VccRecord.assistant(entry.content);
            }
            case TOOL_CALL -> {
                String argsJson = entry.outcome != null && entry.outcome.executedArguments() != null
                        ? entry.outcome.executedArguments()
                        : entry.content;
                yield VccRecord.toolCall(null, entry.toolName, entry.toolCallId, argsJson, entry.content);
            }
            case TOOL_RESULT -> {
                boolean isErr = entry.outcome != null && entry.outcome.error();
                String body = entry.content == null ? "" : entry.content;
                yield VccRecord.toolResult(entry.toolName, entry.toolCallId, body, isErr);
            }
        };
    }

    private static List<String> formatAttachments(List<CompactionService.Attachment> attachments) {
        if (attachments == null || attachments.isEmpty()) {
            return List.of();
        }
        List<String> markers = new ArrayList<>(attachments.size());
        for (CompactionService.Attachment a : attachments) {
            if (a == null) continue;
            String label = a.image() ? "Attached image" : "Attached file";
            String name = (a.path() == null || a.path().isBlank()) ? "(unnamed)" : a.path();
            markers.add("[" + label + ": " + name + "]");
        }
        return markers;
    }
}
