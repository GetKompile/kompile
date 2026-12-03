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
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.coordination.CoordinationMessage;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end over the real coordination state: a tool host publishes a question
 * wake, the serving chat drains it and writes the answer file (what ChatRepl's
 * wake sink and submitInteractiveLine do), and the host's wait returns it.
 */
class QuestionHostBridgeTest {

    @TempDir
    Path project;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @AfterEach
    void shutdownExecutor() {
        executor.shutdownNow();
    }

    @Test
    void chatAnswerReachesTheWaitingHost() throws Exception {
        CoordinationStateManager chat = coordinator("chat-1");
        chat.registerAgent("Standard chat session", null, "opencode", 0,
                ProcessHandle.current().pid());
        chat.advertiseWakeBridge(true);

        CoordinationStateManager host = coordinator("mcp-stdio-host");
        host.registerAgent("MCP stdio tool session", "chat-1", "opencode", 0,
                ProcessHandle.current().pid());
        QuestionHostBridge.install(host);
        assertTrue(QuestionHostBridge.wakeBridgeAvailable());

        ToolContext context = new ToolContext(host.getSessionId(), null,
                new PermissionService(), project, null);
        Future<String> waiting = executor.submit(() -> QuestionHostBridge.awaitAnswer(context,
                "Which approach should I take?", "Plan",
                List.of(new QuestionTool.Option("Coordinator", "route through the message bus"),
                        new QuestionTool.Option("File", "answer in a file")),
                false, 15_000));

        // The chat side: drain the wake, parse the payload, answer it.
        JsonNode payload = readQuestionWake(chat);
        assertEquals("Which approach should I take?", payload.path("question").asText());
        assertEquals("Plan", payload.path("header").asText());
        assertEquals(2, payload.path("options").size());
        assertEquals("Coordinator", payload.path("options").get(0).path("label").asText());
        QuestionHostBridge.writeAnswer(Path.of(payload.path("answerPath").asText()), "1");

        assertEquals("1", waiting.get(20, TimeUnit.SECONDS));
        // The answer file is consumed: a repeat read finds nothing.
        assertNull(QuestionHostBridge.awaitAnswer(context, "again?", "", List.of(), false, 300));
    }

    @Test
    void unanswerableQuestionTimesOutCleanly() {
        CoordinationStateManager chat = coordinator("chat-quiet");
        chat.registerAgent("Standard chat session", null, "opencode", 0,
                ProcessHandle.current().pid());
        chat.advertiseWakeBridge(true);
        CoordinationStateManager host = coordinator("mcp-stdio-host-quiet");
        host.registerAgent("MCP stdio tool session", "chat-quiet", "opencode", 0,
                ProcessHandle.current().pid());
        QuestionHostBridge.install(host);

        ToolContext context = new ToolContext(host.getSessionId(), null,
                new PermissionService(), project, null);
        long start = System.nanoTime();
        assertNull(QuestionHostBridge.awaitAnswer(context, "Anyone there?", "",
                List.of(), false, 400));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 5_000);
    }

    @Test
    void noBridgedChatFailsFast() {
        CoordinationStateManager host = coordinator("mcp-stdio-orphan");
        host.registerAgent("MCP stdio tool session", null, "opencode", 0,
                ProcessHandle.current().pid());
        QuestionHostBridge.install(host);
        ToolContext context = new ToolContext(host.getSessionId(), null,
                new PermissionService(), project, null);
        assertNull(QuestionHostBridge.awaitAnswer(context, "Hello?", "", List.of(), false, 10_000));
    }

    /** Drain the chat mailbox until the host's question wake arrives. */
    private JsonNode readQuestionWake(CoordinationStateManager chat)
            throws InterruptedException, IOException {
        for (int attempt = 0; attempt < 50; attempt++) {
            for (CoordinationMessage message : chat.readMessages(20)) {
                if (!"wake.question".equals(message.getKind())) continue;
                chat.acknowledgeMessage(message.getMessageId());
                return JsonUtils.standardMapper().readTree(message.getMessage());
            }
            Thread.sleep(100);
        }
        throw new AssertionError("No wake.question reached the chat mailbox");
    }

    private CoordinationStateManager coordinator(String sessionId) {
        return new CoordinationStateManager(project, sessionId, JsonUtils.standardMapper());
    }
}
