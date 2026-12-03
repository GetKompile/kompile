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

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.UUID;

/**
 * Routes a {@link QuestionTool} call from a tool host to the chat it serves.
 *
 * <p>The kompile MCP stdio server has no console of its own, so a question executed
 * there can neither render nor be answered: it used to block the turn silently until
 * its timeout. When the serving chat runs the wake bridge, this bridge publishes the
 * question as {@code wake.question} mail to that chat and waits in a dedicated answer
 * file. The chat presents the question above its live input editor, routes the user's
 * next typed line into the answer file, and the tool returns it as its result.</p>
 *
 * <p>The answer file is a narrow, single-use channel keyed by a fresh question id:
 * the chat never reads the host's mailbox and the host never reads the chat's, so no
 * coordination lock is taken and no other traffic can collide with it. {@code null}
 * in the file means the chat cancelled the question (shutdown); an absent file past
 * the tool's deadline times the question out.</p>
 */
public final class QuestionHostBridge {

    private static final ObjectMapper OM = JsonUtils.standardMapper();

    private static volatile CoordinationStateManager coordinator;

    private QuestionHostBridge() {
    }

    /**
     * Install the bridge for this tool host. Called once by the MCP stdio server
     * after its coordination manager exists; installing in a process that later
     * serves no bridged chat is harmless, because every ask re-checks the bridge.
     */
    public static void install(CoordinationStateManager coordinationManager) {
        coordinator = coordinationManager;
    }

    /** True when a bridged chat can present and answer questions for this host. */
    public static boolean wakeBridgeAvailable() {
        CoordinationStateManager active = coordinator;
        return active != null && active.wakeBridgeSessionId() != null;
    }

    /**
     * Publish the question to the bridged chat and wait for the user's answer.
     *
     * @return the user's raw answer line, or null when the turn was aborted, the
     *         chat cancelled the question, or no answer arrived within the deadline
     */
    public static String awaitAnswer(ToolContext context, String question, String header,
                                     List<QuestionTool.Option> options, boolean multiple,
                                     long timeoutMillis) {
        CoordinationStateManager active = coordinator;
        if (active == null || active.wakeBridgeSessionId() == null) {
            return null;
        }
        String questionId = UUID.randomUUID().toString();
        Path answerPath = active.getProjectRoot()
                .resolve(".kompile").resolve("coordination").resolve("questions")
                .resolve(active.getSessionId())
                .resolve(questionId + ".answer.json");
        String payload = payload(questionId, question, header, options, multiple, answerPath);
        try {
            if (!active.sendWake("question", payload)) {
                return null;
            }
        } catch (RuntimeException failed) {
            return null;
        }
        return pollAnswer(context, answerPath, timeoutMillis);
    }

    private static String payload(String questionId, String question, String header,
                                  List<QuestionTool.Option> options, boolean multiple, Path answerPath) {
        ObjectNode payload = OM.createObjectNode();
        payload.put("questionId", questionId);
        payload.put("question", question);
        payload.put("header", header);
        payload.put("multiple", multiple);
        ArrayNode optionNodes = payload.putArray("options");
        for (QuestionTool.Option option : options) {
            ObjectNode optionNode = optionNodes.addObject();
            optionNode.put("label", option.label());
            optionNode.put("description", option.description());
        }
        payload.put("answerPath", answerPath.toAbsolutePath().toString());
        return payload.toString();
    }

    /**
     * Poll for the chat's answer file. An existing file with a textual {@code answer}
     * completes the question (and is consumed); {@code answer} absent or null means
     * the chat cancelled it.
     */
    private static String pollAnswer(ToolContext context, Path answerPath, long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (context.isAborted()) {
                cleanup(answerPath);
                return null;
            }
            JsonNode answer = readAnswer(answerPath);
            if (answer != null) {
                cleanup(answerPath);
                return answer.isTextual() ? answer.asText() : null;
            }
            try {
                Thread.sleep(QuestionTool.POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cleanup(answerPath);
                return null;
            }
        }
        cleanup(answerPath);
        return null;
    }

    /** The parsed answer node, or null while the file is absent, unreadable or partial. */
    private static JsonNode readAnswer(Path answerPath) {
        if (!Files.isRegularFile(answerPath)) {
            return null;
        }
        try {
            JsonNode parsed = OM.readTree(Files.readAllBytes(answerPath));
            return parsed.has("answer") ? parsed.get("answer") : null;
        } catch (IOException | RuntimeException unreadable) {
            // A concurrent partial write reads as invalid JSON; the next poll retries.
            return null;
        }
    }

    /** Best-effort removal of a consumed or abandoned answer file. */
    private static void cleanup(Path answerPath) {
        try {
            Files.deleteIfExists(answerPath);
        } catch (IOException ignored) {
            // A leftover file only risks a stale match to a future question id, which
            // the UUID makes impossible.
        }
    }

    /**
     * Write the user's answer so the waiting host reads it. The chat calls this;
     * the atomic move keeps the host's read either absent or complete.
     */
    public static void writeAnswer(Path answerPath, String answer) throws IOException {
        Path parent = answerPath.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        ObjectNode payload = OM.createObjectNode();
        payload.put("answer", answer);
        Path temp = answerPath.resolveSibling(answerPath.getFileName() + ".tmp-" + UUID.randomUUID());
        Files.writeString(temp, OM.writeValueAsString(payload), StandardCharsets.UTF_8);
        try {
            Files.move(temp, answerPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException unsupported) {
            Files.move(temp, answerPath, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
