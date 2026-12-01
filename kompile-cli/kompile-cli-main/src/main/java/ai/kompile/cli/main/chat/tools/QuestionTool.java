/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Lets the agent ask the user a clarifying question mid-task and receive the
 * answer as the tool result. The tool call blocks until the user replies: the
 * question is rendered above the live input editor through the context's output
 * channel, the JLine thread routes the user's next input line here (the same
 * pending-prompt pattern as {@code PermissionService}), and the parsed answer is
 * returned to the model. A tool host with no console routes the question through
 * {@link QuestionHostBridge} to the chat it serves, which presents it and writes
 * the user's reply into a dedicated answer file. Contexts with neither a console
 * nor a bridged chat (headless runs, eval harnesses, CI) fail fast with guidance
 * instead of hanging the turn.
 */
public class QuestionTool implements CliTool {

    /** Give the user a generous but bounded window; a stranded turn is worse than an error. */
    static final long ANSWER_TIMEOUT_MILLIS = Duration.ofMinutes(15).toMillis();
    static final long POLL_MILLIS = 200;
    private static final ObjectMapper OM = JsonUtils.standardMapper();

    /**
     * Terminal input is owned by the JLine thread; it consumes the user's next line
     * and completes the oldest pending question via {@link #submitAnswer(String)}
     * instead of letting a model thread read System.in concurrently.
     */
    private static final Queue<CompletableFuture<String>> PENDING = new ConcurrentLinkedQueue<>();

    /** Test hook: the pending queue, package-visible so the REPL-routing test can inspect it. */
    static Queue<CompletableFuture<String>> pendingQuestions() {
        return PENDING;
    }

    /** Route one REPL input line to the oldest pending question. False when none is pending. */
    public static boolean submitAnswer(String line) {
        CompletableFuture<String> pending = PENDING.poll();
        if (pending == null) {
            return false;
        }
        pending.complete(line);
        return true;
    }

    public static boolean hasPendingQuestion() {
        return !PENDING.isEmpty();
    }

    /** Unblock any waiting tool threads when the REPL is shutting down. */
    public static void cancelPendingQuestions() {
        CompletableFuture<String> pending;
        while ((pending = PENDING.poll()) != null) {
            pending.complete(null);
        }
    }

    record Option(String label, String description) {}

    @Override
    public String id() { return "question"; }

    @Override
    public String description() {
        return "Ask the user a clarifying question mid-task and wait for the answer. Use when " +
                "instructions are ambiguous, when a decision changes what you build (approach, " +
                "scope, naming, destructive actions), or when guessing risks going off course. " +
                "The tool call BLOCKS until the user replies, so ask focused questions with 2-4 " +
                "concrete options (each label 1-5 words plus a short description) rather than " +
                "open-ended essays; the user can still type a custom answer. `multiple: true` " +
                "accepts several selections separated by commas. The reply comes back parsed: " +
                "selected labels and any custom text. Inside a tool host (the kompile MCP server) " +
                "the question is presented in the serving chat and the user's reply routed back " +
                "through its wake bridge; without a bridged chat or a console it returns an " +
                "error instead of waiting - proceed on best judgment and surface the open " +
                "decision in your final message. Never use this tool for " +
                "permission requests; that is the permission system's job.";
    }

    @Override
    public String compactHint() {
        return "Ask the user a question and BLOCK until they answer: question=<text> options=" +
                "[{label,description}...] multiple? - tool hosts route the question to the serving " +
                "chat; with neither a bridged chat nor a console it errors out, do not use it for " +
                "permission requests.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = OM.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("question").put("type", "string")
                .put("description", "Complete question; self-contained, no context the user has not seen.");
        props.putObject("header").put("type", "string")
                .put("description", "Very short label shown above the question (max ~30 chars).");
        // A property schema must be an object. Writing "options" as a bare JSON array made
        // the whole tool list invalid: Z.AI 400-rejects every request carrying it with a
        // generic code 1210, so activating the "other" group killed the session.
        ObjectNode options = props.putObject("options");
        options.put("type", "array");
        options.put("description", "Choices; omit for a free-text question.");
        ObjectNode item = options.putObject("items");
        item.put("type", "object");
        ObjectNode itemProps = item.putObject("properties");
        itemProps.putObject("label").put("type", "string")
                .put("description", "Display text (1-5 words, concise).");
        itemProps.putObject("description").put("type", "string")
                .put("description", "Explanation of choice.");
        item.putArray("required").add("label");
        props.putObject("multiple").put("type", "boolean")
                .put("description", "Allow selecting multiple options (comma-separated).");
        schema.putArray("required").add("question");
        return schema;
    }

    @Override
    public String permissionKey() { return "question"; }

    @Override
    public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.READ_ONLY; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String question = params.path("question").asText("").trim();
        if (question.isBlank()) {
            return ToolResult.error("question: the 'question' parameter is required and must not be blank");
        }
        String header = params.path("header").asText("").trim();
        List<Option> options = parseOptions(params.path("options"));
        boolean multiple = params.path("multiple").asBoolean(false);

        if (System.console() == null) {
            // A tool host (the kompile MCP stdio server) has no console of its own,
            // but the chat it serves can present the question and route the user's
            // answer back through the wake bridge.
            if (QuestionHostBridge.wakeBridgeAvailable()) {
                String bridged = QuestionHostBridge.awaitAnswer(context, question, header,
                        options, multiple, ANSWER_TIMEOUT_MILLIS);
                if (bridged == null) {
                    return bridgedQuestionOutcome(context);
                }
                return ToolResult.success(describeAnswer(bridged, options, multiple));
            }
            return ToolResult.error("question: no interactive terminal is attached, so the user cannot answer here. " +
                    "Proceed with your best judgment and surface the open decision in your final message.");
        }

        render(context, question, header, options, multiple);

        CompletableFuture<String> pending = new CompletableFuture<>();
        PENDING.add(pending);
        String answer = awaitAnswer(pending, context);
        PENDING.remove(pending);

        if (answer == null) {
            return bridgedQuestionOutcome(context);
        }
        return ToolResult.success(describeAnswer(answer, options, multiple));
    }

    /** The error the tool returns when the wait ended without a user answer. */
    private ToolResult bridgedQuestionOutcome(ToolContext context) {
        if (context.isAborted()) {
            return ToolResult.error("question: the turn was aborted before the user answered");
        }
        return ToolResult.error("question: no answer within " + (ANSWER_TIMEOUT_MILLIS / 60_000)
                + " minutes; do not block the task on it - proceed on best judgment and note the open decision");
    }

    private String awaitAnswer(CompletableFuture<String> pending, ToolContext context) {
        long deadline = System.currentTimeMillis() + ANSWER_TIMEOUT_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            try {
                return pending.get(POLL_MILLIS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                if (context.isAborted()) {
                    PENDING.remove(pending);
                    return null;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                PENDING.remove(pending);
                return null;
            } catch (ExecutionException e) {
                return null;
            }
        }
        PENDING.remove(pending);
        return null;
    }

    private List<Option> parseOptions(JsonNode node) {
        List<Option> options = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(entry -> {
                if (entry.isObject()) {
                    String label = entry.path("label").asText("").trim();
                    if (!label.isBlank()) {
                        options.add(new Option(label, entry.path("description").asText("").trim()));
                    }
                } else {
                    String label = entry.asText("").trim();
                    if (!label.isBlank()) {
                        options.add(new Option(label, ""));
                    }
                }
            });
        }
        return options;
    }

    private void render(ToolContext context, String question, String header,
                        List<Option> options, boolean multiple) {
        StringBuilder sb = new StringBuilder();
        sb.append('\n');
        if (!header.isBlank()) {
            sb.append(header).append(": ");
        }
        sb.append(question).append('\n');
        for (int i = 0; i < options.size(); i++) {
            Option option = options.get(i);
            sb.append("  ").append(i + 1).append(". ").append(option.label());
            if (!option.description().isEmpty()) {
                sb.append(" - ").append(option.description());
            }
            sb.append('\n');
        }
        if (!options.isEmpty()) {
            sb.append("  Reply with ").append(multiple
                    ? "number(s) or label(s) separated by commas"
                    : "a number or label").append(", or your own answer.");
        }
        context.emitOutput(sb.toString());
    }

    String describeAnswer(String raw, List<Option> options, boolean multiple) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty()) {
            return "User answered with an empty line (skipped). Treat as no preference and proceed on best judgment.";
        }
        if (options.isEmpty()) {
            return "User answered: " + trimmed;
        }
        String[] tokens = multiple ? trimmed.split("[,;]") : new String[]{trimmed};
        Set<String> picked = new LinkedHashSet<>();
        boolean custom = false;
        for (String token : tokens) {
            String candidate = token.trim();
            if (candidate.isEmpty()) {
                continue;
            }
            String matched = matchOption(candidate, options);
            if (matched != null) {
                picked.add(matched);
            } else {
                picked.add(candidate);
                custom = true;
            }
        }
        if (picked.isEmpty()) {
            picked.add(trimmed);
            custom = true;
        }
        String joined = String.join("; ", picked);
        String answerLine = (custom ? "User answered (may include custom text): " : "User answered: ") + joined;
        if (custom) {
            answerLine += "\nRaw input: " + trimmed;
        }
        return answerLine;
    }

    private static String matchOption(String token, List<Option> options) {
        String candidate = stripWrappingQuotes(stripTrailingPunctuation(token)).toLowerCase(Locale.ROOT);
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
        for (Option option : options) {
            if (option.label().toLowerCase(Locale.ROOT).equals(candidate)) {
                return option.label();
            }
        }
        List<String> prefixMatches = options.stream()
                .filter(option -> option.label().toLowerCase(Locale.ROOT).startsWith(candidate))
                .map(Option::label)
                .toList();
        return prefixMatches.size() == 1 ? prefixMatches.get(0) : null;
    }

    private static String stripTrailingPunctuation(String token) {
        String trimmed = token.trim();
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
}
