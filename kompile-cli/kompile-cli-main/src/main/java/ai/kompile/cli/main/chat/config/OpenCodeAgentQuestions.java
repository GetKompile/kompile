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
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.config;

import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Interactive answers for questions the OpenCode agent asks through its native
 * {@code question} tool.
 *
 * <p>When the served agent calls that tool, OpenCode parks the turn until a
 * client answers it over its question API; nothing in the chat would display
 * it, so the turn used to sit blocked with no visible text. The transport now
 * publishes each ask here: the chat presents the question above its live input
 * editor and routes the user's next typed line back through
 * {@link #submitAnswer(String)}, which maps it to the asked prompts' labels
 * (numbers, label text, comma-separated picks for multi-select, or a custom
 * answer) and hands the resulting answer arrays to the transport's reply
 * callback.</p>
 *
 * <p>The registry is process-global, exactly like {@code QuestionTool}'s
 * pending queue: one interactive REPL owns the terminal, so the oldest pending
 * question consumes the next line. Headless callers that never install a
 * presenter leave questions to the transport's reject path instead.</p>
 */
public final class OpenCodeAgentQuestions {

    /** One selectable choice exactly as the agent's tool defined it. */
    public record QuestionOption(String label, String description) {}

    /** One question inside a request; the tool usually asks exactly one. */
    public record Prompt(String question, String header, List<QuestionOption> options,
                         boolean multiple, boolean custom) {}

    /** A pending ask from the served OpenCode agent. */
    public record AgentQuestion(String requestId, String sessionId, List<Prompt> prompts) {}

    /**
     * What the TUI renders next: one ask and the prompt within it the user's
     * next line answers (a multi-prompt ask walks its prompts one line each).
     */
    public record PromptView(AgentQuestion question, int promptIndex) {}

    /**
     * Renders one presented question in the chat TUI. Installed by the chat;
     * null in headless transports, whose asks are auto-rejected instead.
     */
    private static volatile Consumer<PromptView> presenter;

    private record Pending(AgentQuestion question, int nextPromptIndex,
                           List<List<String>> answersSoFar,
                           Consumer<List<List<String>>> answerSink,
                           Runnable rejectSink) {}

    private static final Deque<Pending> PENDING = new ConcurrentLinkedDeque<>();

    OpenCodeAgentQuestions() {
    }

    /** Install the TUI presenter; an interactive chat calls this once at startup. */
    public static void setPresenter(Consumer<PromptView> presenter) {
        OpenCodeAgentQuestions.presenter = presenter;
    }

    /** True while the interactive presenter can accept answers. */
    public static boolean interactive() {
        return presenter != null;
    }

    /** True while at least one question waits for the user's next line. */
    public static boolean hasPendingQuestion() {
        return !PENDING.isEmpty();
    }

    /**
     * Present one ask. When no presenter is installed the reject sink runs at
     * once so a headless turn fails the tool instead of parking it.
     */
    public static void present(AgentQuestion question,
                               Consumer<List<List<String>>> answerSink,
                               Runnable rejectSink) {
        if (!interactive() || question.prompts().isEmpty()) {
            rejectSink.run();
            return;
        }
        PENDING.add(new Pending(question, 0, new ArrayList<>(), answerSink, rejectSink));
        fire(question, 0);
    }

    /** Render the prompt at {@code promptIndex} through the installed presenter. */
    private static void fire(AgentQuestion question, int promptIndex) {
        Consumer<PromptView> target = presenter;
        if (target == null) return;
        try {
            target.accept(new PromptView(question, promptIndex));
        } catch (RuntimeException ignored) {
            // A disposed view must never break the presenting transport.
        }
    }

    /**
     * Route one typed line into the oldest pending question. Consecutive lines
     * answer a multi-prompt ask in order; the reply fires once every prompt is
     * answered. False when nothing is pending.
     */
    public static boolean submitAnswer(String line) {
        Pending pending = PENDING.peekFirst();
        if (pending == null) {
            return false;
        }
        String answer = line == null ? "" : line.strip();
        Pending current = pending;
        Prompt prompt = current.question().prompts().get(current.nextPromptIndex());
        List<List<String>> answers = new ArrayList<>(current.answersSoFar());
        answers.add(parseAnswer(answer, prompt));
        int next = current.nextPromptIndex() + 1;
        if (next < current.question().prompts().size()) {
            // More prompts in this ask: swap in the advanced state and present
            // the next prompt without re-queueing behind other questions.
            PENDING.removeFirstOccurrence(current);
            PENDING.addFirst(new Pending(current.question(), next, answers,
                    current.answerSink(), current.rejectSink()));
            fire(current.question(), next);
            return true;
        }
        PENDING.pollFirst();
        current.answerSink().accept(answers);
        return true;
    }

    /**
     * Map one raw line to one prompt's answer: numbers resolve to option
     * labels (1-based), label text matches case-insensitively with a unique
     * prefix match, multi-select splits on commas, and anything else rides as
     * the user's custom answer.
     */
    static List<String> parseAnswer(String raw, Prompt prompt) {
        String trimmed = raw == null ? "" : raw.strip();
        List<QuestionOption> options = prompt.options();
        if (trimmed.isEmpty()) {
            return List.of();
        }
        if (options.isEmpty()) {
            return List.of(trimmed);
        }
        String[] tokens = prompt.multiple() ? trimmed.split("[,;]") : new String[]{trimmed};
        Set<String> picked = new LinkedHashSet<>();
        for (String token : tokens) {
            String candidate = token.strip();
            if (candidate.isEmpty()) {
                continue;
            }
            String matched = matchOption(candidate, options);
            picked.add(matched != null ? matched : candidate);
        }
        if (picked.isEmpty()) {
            picked.add(trimmed);
        }
        return List.copyOf(picked);
    }

    private static String matchOption(String token, List<QuestionOption> options) {
        String candidate = stripWrappingQuotes(stripTrailingPunctuation(token))
                .toLowerCase(Locale.ROOT);
        if (candidate.isEmpty()) {
            return null;
        }
        if (candidate.matches("[0-9]+")) {
            int index = Integer.parseInt(candidate);
            if (index >= 1 && index <= options.size()) {
                return options.get(index - 1).label();
            }
            return null;
        }
        for (QuestionOption option : options) {
            if (option.label().toLowerCase(Locale.ROOT).equals(candidate)) {
                return option.label();
            }
        }
        List<String> prefixMatches = options.stream()
                .filter(option -> option.label().toLowerCase(Locale.ROOT).startsWith(candidate))
                .map(QuestionOption::label)
                .toList();
        return prefixMatches.size() == 1 ? prefixMatches.get(0) : null;
    }

    private static String stripTrailingPunctuation(String token) {
        String trimmed = token.strip();
        return trimmed.endsWith(".") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    private static String stripWrappingQuotes(String token) {
        if (token.length() >= 2
                && ((token.startsWith("\"") && token.endsWith("\""))
                || (token.startsWith("'") && token.endsWith("'")))) {
            return token.substring(1, token.length() - 1);
        }
        return token;
    }

    /**
     * Drop one pending ask without answering: the turn that raised it ended
     * (abort, completion, shutdown), so the tool is rejected on the server
     * instead of staying parked for its full deadline.
     */
    public static void cancel(String requestId) {
        Pending pending = removeByRequestId(requestId);
        if (pending != null) {
            pending.rejectSink().run();
        }
    }

    /**
     * Remove one pending ask without contacting the server: the request
     * already settled elsewhere (another client replied or rejected it).
     */
    public static void drop(String requestId) {
        removeByRequestId(requestId);
    }

    /** Cancel every pending ask: the chat is shutting down. */
    public static void cancelAll() {
        Pending pending;
        while ((pending = PENDING.pollFirst()) != null) {
            pending.rejectSink().run();
        }
    }

    /** Counted in tests; the live state lives in PENDING. */
    static int pendingCount() {
        return PENDING.size();
    }

    private static Pending removeByRequestId(String requestId) {
        AtomicReference<Pending> removed = new AtomicReference<>();
        PENDING.removeIf(pending -> {
            if (pending.question().requestId().equals(requestId)) {
                removed.compareAndSet(null, pending);
                return true;
            }
            return false;
        });
        return removed.get();
    }
}
