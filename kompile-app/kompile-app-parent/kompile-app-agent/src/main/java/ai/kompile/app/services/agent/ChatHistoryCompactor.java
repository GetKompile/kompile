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

package ai.kompile.app.services.agent;

import ai.kompile.app.web.dto.AgentChatRequest.ChatHistoryEntry;
import ai.kompile.cli.common.chat.vcc.VccRecord;
import ai.kompile.cli.common.chat.vcc.ViewOrientedConversationCompiler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Compacts a chat window's conversation history to fit the model's context budget.
 *
 * <p>The history is split into an old head and a recent tail. The tail (sized as a
 * fraction of the input budget, never fewer than the last exchange) is preserved
 * verbatim for continuity; the head is replaced by a summary — LLM-generated through
 * the same lane the chat itself uses when a {@link Summarizer} is supplied, or a
 * deterministic role-labeled digest when summarization fails or is unavailable.</p>
 *
 * <p>The compacted history starts with a user/assistant summary exchange (mirroring the
 * CLI's {@code /compact}) so any provider — hosted API, staging's OpenAI facade, or a
 * prompt-embedded CLI agent — continues naturally from it.</p>
 */
@Service
public class ChatHistoryCompactor {

    private static final Logger log = LoggerFactory.getLogger(ChatHistoryCompactor.class);

    /** Auto-compaction fires when estimated usage crosses this share of the input budget. */
    public static final double TRIGGER_RATIO = 0.8;

    /** Marker prefix on the injected summary message — lets UIs style it distinctly. */
    public static final String SUMMARY_MARKER = "[Conversation summary — earlier messages were compacted]";

    private static final int MIN_TAIL_MESSAGES = 2;
    private static final int MAX_TAIL_TOKENS = 4_000;
    private static final int TRANSCRIPT_ENTRY_CAP_CHARS = 2_000;
    private static final int SUMMARY_CAP_CHARS = 8_000;
    private static final int DIGEST_ENTRY_CAP_CHARS = 240;
    private static final int DIGEST_CAP_CHARS = 4_000;

    /** Lane-appropriate one-shot LLM call: transcript in, summary text out. */
    @FunctionalInterface
    public interface Summarizer {
        String summarize(String transcript, String focusInstruction) throws Exception;
    }

    /**
     * @param compacted    whether anything changed; when false, {@code history} is the input list
     * @param usedFallback true when the deterministic digest replaced a failed/absent LLM summary
     * @param vccFullLines line count of the compiled VCC lossless full view for the compacted head
     */
    public record Result(boolean compacted,
                         String summary,
                         List<ChatHistoryEntry> history,
                         int tokensBefore,
                         int tokensAfter,
                         boolean usedFallback,
                         int vccFullLines) {

        public Result(boolean compacted,
                      String summary,
                      List<ChatHistoryEntry> history,
                      int tokensBefore,
                      int tokensAfter,
                      boolean usedFallback) {
            this(compacted, summary, history, tokensBefore, tokensAfter, usedFallback, 0);
        }

        static Result unchanged(List<ChatHistoryEntry> history, int tokens) {
            return new Result(false, null, history, tokens, tokens, false, 0);
        }
    }

    /**
     * Whether the history (plus the tokens of the message about to be sent) is close
     * enough to the input budget that it should be compacted before sending.
     */
    public boolean needsCompaction(List<ChatHistoryEntry> history,
                                   ChatContextBudgetService.ContextBudget budget,
                                   int upcomingPromptTokens) {
        if (history == null || history.isEmpty() || budget == null) return false;
        long estimate = ChatContextBudgetService.estimateHistoryTokens(history) + Math.max(0, upcomingPromptTokens);
        return estimate > (long) (budget.inputBudgetTokens() * TRIGGER_RATIO);
    }

    /**
     * Compact the history against the budget.
     *
     * @param force      compact even when under the trigger threshold (manual /compact)
     * @param summarizer optional LLM summarizer; null falls straight to the digest
     */
    public Result compact(List<ChatHistoryEntry> history,
                          ChatContextBudgetService.ContextBudget budget,
                          String focusInstruction,
                          boolean force,
                          Summarizer summarizer) {
        return compact(history, budget, focusInstruction, 0, force, summarizer);
    }

    public Result compact(List<ChatHistoryEntry> history,
                          ChatContextBudgetService.ContextBudget budget,
                          String focusInstruction,
                          int upcomingPromptTokens,
                          boolean force,
                          Summarizer summarizer) {
        if (history == null || history.isEmpty() || budget == null) {
            return Result.unchanged(history, 0);
        }

        int tokensBefore = ChatContextBudgetService.estimateHistoryTokens(history);
        if (!force && !needsCompaction(history, budget, upcomingPromptTokens)) {
            return Result.unchanged(history, tokensBefore);
        }

        int cutoff = tailCutoffIndex(history, budget, upcomingPromptTokens, force);
        if (cutoff <= 0) {
            // Everything already fits inside the preserved tail — nothing to summarize.
            return Result.unchanged(history, tokensBefore);
        }

        List<ChatHistoryEntry> head = history.subList(0, cutoff);
        List<ChatHistoryEntry> tail = new ArrayList<>(history.subList(cutoff, history.size()));

        ViewOrientedConversationCompiler.CompiledConversation compiled = compileHead(head);
        String transcript = renderVccTranscript(compiled, head, budget);
        String summary = null;
        boolean usedFallback = false;
        if (summarizer != null) {
            try {
                summary = summarizer.summarize(transcript, focusInstruction);
            } catch (Exception e) {
                log.warn("Chat history summarization failed, using deterministic VCC digest: {}", e.getMessage());
            }
        }
        if (summary == null || summary.isBlank()) {
            summary = renderVccDigest(compiled, head);
            usedFallback = true;
        }
        if (summary.length() > SUMMARY_CAP_CHARS) {
            summary = summary.substring(0, SUMMARY_CAP_CHARS) + "…";
        }

        List<ChatHistoryEntry> compacted = new ArrayList<>(tail.size() + 2);
        compacted.add(new ChatHistoryEntry("user", SUMMARY_MARKER + "\n\n" + summary));
        compacted.add(new ChatHistoryEntry("assistant",
                "Understood. I have the compacted summary and will continue from here."));
        compacted.addAll(tail);

        int tokensAfter = ChatContextBudgetService.estimateHistoryTokens(compacted);
        log.info("Compacted chat history for agent={} model={}: {} → {} entries, ~{} → ~{} tokens (vcc_full_lines={}){}",
                budget.agentName(), budget.model(), history.size(), compacted.size(),
                tokensBefore, tokensAfter, compiled.totalLines(), usedFallback ? " (VCC digest fallback)" : "");
        return new Result(true, summary, compacted, tokensBefore, tokensAfter, usedFallback, compiled.totalLines());
    }

    /**
     * Index where the preserved tail begins.
     *
     * <p>Auto mode: the tail holds the most recent entries up to a fraction of the
     * input budget (capped), but always at least the last {@value MIN_TAIL_MESSAGES}
     * messages so the current exchange survives verbatim.</p>
     *
     * <p>Force mode (manual compact): the user explicitly asked to shrink, so preserve
     * only from the most recent user turn onward (mirroring the CLI's /compact) even
     * when the whole history would fit the auto-mode tail.</p>
     */
    private int tailCutoffIndex(List<ChatHistoryEntry> history,
                                ChatContextBudgetService.ContextBudget budget,
                                int upcomingPromptTokens,
                                boolean force) {
        if (force) {
            for (int i = history.size() - 1; i >= 0; i--) {
                ChatHistoryEntry entry = history.get(i);
                if (entry != null && "user".equalsIgnoreCase(entry.getRole())) {
                    return i;
                }
            }
            return history.size() > MIN_TAIL_MESSAGES ? history.size() - MIN_TAIL_MESSAGES : 0;
        }

        int available = Math.max(256,
                budget.inputBudgetTokens() - Math.max(0, upcomingPromptTokens));
        int tailBudget = Math.min(MAX_TAIL_TOKENS, Math.max(256, available / 4));
        int tokens = 0;
        int cutoff = history.size();
        for (int i = history.size() - 1; i >= 0; i--) {
            ChatHistoryEntry entry = history.get(i);
            int entryTokens = ChatContextBudgetService.estimateTokens(entry != null ? entry.getContent() : null);
            if (tokens + entryTokens > tailBudget && history.size() - i > MIN_TAIL_MESSAGES) {
                break;
            }
            tokens += entryTokens;
            cutoff = i;
        }
        return cutoff;
    }

    /**
     * Compile a web chat history slice through the View-oriented Conversation Compiler
     * (VCC, arXiv:2603.29678) so full, UI, and adaptive views share one line coordinate system.
     */
    public ViewOrientedConversationCompiler.CompiledConversation compileHead(List<ChatHistoryEntry> head) {
        if (head == null || head.isEmpty()) {
            return ViewOrientedConversationCompiler.compile(List.of());
        }
        List<VccRecord> records = new ArrayList<>(head.size());
        for (ChatHistoryEntry entry : head) {
            if (entry == null || entry.getContent() == null || entry.getContent().isBlank()) continue;
            String role = entry.getRole() == null ? "user" : entry.getRole().trim().toLowerCase(Locale.ROOT);
            switch (role) {
                case "user" -> records.add(VccRecord.user(entry.getContent()));
                case "assistant" -> records.add(VccRecord.assistant(entry.getContent()));
                case "system" -> records.add(VccRecord.system(entry.getContent()));
                default -> records.add(VccRecord.user(entry.getContent()));
            }
        }
        return ViewOrientedConversationCompiler.compile(records);
    }

    /**
     * VCC UI View rendering of the compacted head, bounded to the summarizer's budget.
     * Drops earliest lines first when exceeding budget so the newest pre-tail context survives.
     */
    private String renderVccTranscript(ViewOrientedConversationCompiler.CompiledConversation compiled,
                                       List<ChatHistoryEntry> head,
                                       ChatContextBudgetService.ContextBudget budget) {
        String uiView = compiled.isEmpty() ? "" : compiled.uiView("vcc");
        if (uiView.isBlank()) {
            return renderTranscript(head, budget);
        }
        long capChars = Math.max(1_200L,
                (long) (budget.inputBudgetTokens() * ChatContextBudgetService.CHARS_PER_TOKEN * 0.6));
        String header = "[VCC UI View — full_lines=" + compiled.totalLines()
                + "; roles: User: ([user]), Assistant: ([assistant]); pointers: (vcc:start-end)]\n";
        long bodyCap = Math.max(400L, capChars - header.length());
        String body = uiView.length() <= bodyCap
                ? uiView
                : "(earlier VCC UI view lines omitted)\n"
                        + uiView.substring((int) Math.max(0L, uiView.length() - bodyCap));
        return (header + body).strip();
    }

    /**
     * Deterministic no-LLM fallback built from the VCC UI View, preserving role sections
     * and line-range pointers while staying strictly under {@value DIGEST_CAP_CHARS}.
     */
    private String renderVccDigest(ViewOrientedConversationCompiler.CompiledConversation compiled,
                                   List<ChatHistoryEntry> head) {
        String uiView = compiled.isEmpty() ? "" : compiled.uiView("vcc", 64, 96);
        if (uiView.isBlank()) {
            return renderDigest(head);
        }
        if (uiView.length() <= DIGEST_CAP_CHARS) {
            return uiView.strip();
        }
        String prefix = "(earliest VCC UI view lines omitted)\n";
        int remain = Math.max(256, DIGEST_CAP_CHARS - prefix.length());
        return (prefix + uiView.substring(uiView.length() - remain)).strip();
    }

    /**
     * Role-labeled transcript of the head, bounded so the summarization call itself
     * fits the summarizing model: per-entry clip plus an overall cap that drops the
     * OLDEST entries first (the tail already preserves recency; among the head, newer
     * context matters more).
     */
    private String renderTranscript(List<ChatHistoryEntry> head,
                                    ChatContextBudgetService.ContextBudget budget) {
        long capChars = (long) (budget.inputBudgetTokens() * ChatContextBudgetService.CHARS_PER_TOKEN * 0.6);
        List<String> lines = new ArrayList<>(head.size());
        long total = 0;
        for (int i = head.size() - 1; i >= 0; i--) {
            ChatHistoryEntry entry = head.get(i);
            if (entry == null || entry.getContent() == null || entry.getContent().isBlank()) continue;
            String line = roleLabel(entry.getRole()) + ": " + clip(entry.getContent(), TRANSCRIPT_ENTRY_CAP_CHARS);
            if (total + line.length() > capChars && !lines.isEmpty()) {
                lines.add("(earlier messages omitted)");
                break;
            }
            total += line.length();
            lines.add(line);
        }
        StringBuilder transcript = new StringBuilder();
        for (int i = lines.size() - 1; i >= 0; i--) {
            transcript.append(lines.get(i)).append('\n');
        }
        return transcript.toString().trim();
    }

    /**
     * Deterministic no-LLM fallback: clipped role-labeled digest of the head. Filled
     * newest-first so the cap drops the OLDEST head entries, then re-ordered.
     */
    private String renderDigest(List<ChatHistoryEntry> head) {
        List<String> lines = new ArrayList<>(head.size());
        long total = 0;
        for (int i = head.size() - 1; i >= 0; i--) {
            ChatHistoryEntry entry = head.get(i);
            if (entry == null || entry.getContent() == null || entry.getContent().isBlank()) continue;
            String line = roleLabel(entry.getRole()) + ": " + clip(entry.getContent(), DIGEST_ENTRY_CAP_CHARS);
            if (total + line.length() > DIGEST_CAP_CHARS && !lines.isEmpty()) {
                lines.add("(earliest messages omitted)");
                break;
            }
            total += line.length();
            lines.add(line);
        }
        StringBuilder digest = new StringBuilder();
        for (int i = lines.size() - 1; i >= 0; i--) {
            digest.append(lines.get(i)).append('\n');
        }
        return digest.toString().trim();
    }

    private static String roleLabel(String role) {
        if (role == null || role.isBlank()) return "Message";
        String normalized = role.toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "user" -> "User";
            case "assistant" -> "Assistant";
            case "system" -> "Note";
            default -> role;
        };
    }

    private static String clip(String text, int maxChars) {
        String flat = text.strip();
        return flat.length() <= maxChars ? flat : flat.substring(0, maxChars) + "…";
    }
}
