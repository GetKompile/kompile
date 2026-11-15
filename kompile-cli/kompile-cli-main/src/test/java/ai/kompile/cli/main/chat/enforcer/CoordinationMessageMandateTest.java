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

package ai.kompile.cli.main.chat.enforcer;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoordinationMessageMandateTest {

    @TempDir
    Path tempDir;

    private final List<CoordinationStateManager> managers = new ArrayList<>();

    @AfterEach
    void tearDown() {
        managers.forEach(CoordinationStateManager::shutdown);
    }

    private CoordinationStateManager manager(String sessionId) {
        CoordinationStateManager manager = new CoordinationStateManager(
                tempDir, sessionId, JsonUtils.standardMapper());
        managers.add(manager);
        return manager;
    }

    @Test
    void peerActivityReportsNeverBlockToolCalls() throws Exception {
        CoordinationStateManager receiver = manager("receiver");
        CoordinationStateManager sender = manager("sender");
        sender.sendMessage("receiver", "activity.intent", "High-memory activity starting", null);
        sender.sendMessage("receiver", "activity.complete", "High-memory activity finished", null);

        assertNull(CoordinationMessageMandate.evaluate("bash", "{\"command\":\"git status\"}", receiver),
                "a report that asks nothing of the agent must not stop its work");

        // A peer that is waiting on this agent still stops it.
        sender.sendMessage("receiver", "activity.request", "waiting for your build", null);
        assertFalse(CoordinationMessageMandate.evaluate(
                "bash", "{\"command\":\"git status\"}", receiver).isAllowed());
    }

    @Test
    void blocksNonDrainToolCallWhileMessagesPending() throws Exception {
        CoordinationStateManager receiver = manager("receiver");
        CoordinationStateManager sender = manager("sender");
        sender.sendMessage("receiver", "message", "switch to plan B", null);

        EnforcerToolCallDecision decision = CoordinationMessageMandate.evaluate(
                "bash", "{\"command\":\"mvn test\"}", receiver);

        assertFalse(decision.isAllowed());
        assertEquals(EnforcerToolCallDecision.Action.BLOCK, decision.getAction());
        assertTrue(decision.getCorrectionPrompt().contains("action=read_messages"));
        assertTrue(decision.getCorrectionPrompt().contains("action=ack_message"));
        assertTrue(decision.getCorrectionPrompt().contains("sender"));
    }

    @Test
    void mailboxDrainCallsStayAllowedWhileMessagesPending() throws Exception {
        CoordinationStateManager receiver = manager("receiver");
        CoordinationStateManager sender = manager("sender");
        sender.sendMessage("receiver", "message", "switch to plan B", null);

        assertNull(CoordinationMessageMandate.evaluate(
                "edit_coordinator", "{\"action\":\"read_messages\"}", receiver));
        assertNull(CoordinationMessageMandate.evaluate(
                "mcp__kompile__edit_coordinator", "{\"action\":\"ack_message\",\"message_id\":\"x\"}",
                receiver));
        assertNull(CoordinationMessageMandate.evaluate(
                "edit_coordinator", "{\"action\":\"send_message\",\"target_session_id\":\"sender\","
                + "\"message\":\"on it\"}", receiver));
        assertNull(CoordinationMessageMandate.evaluate(
                "edit_coordinator", "{\"action\":\"ack_all\"}", receiver));
    }

    @Test
    void nonMessageEditCoordinatorActionsStayBlocked() throws Exception {
        CoordinationStateManager receiver = manager("receiver");
        CoordinationStateManager sender = manager("sender");
        sender.sendMessage("receiver", "message", "switch to plan B", null);

        assertFalse(CoordinationMessageMandate.evaluate(
                "edit_coordinator", "{\"action\":\"register_agent\"}", receiver).isAllowed());
        assertFalse(CoordinationMessageMandate.evaluate(
                "edit_coordinator", "{}", receiver).isAllowed());
    }

    @Test
    void emptyMailboxAndMissingCoordinatorAllowEverything() {
        CoordinationStateManager receiver = manager("receiver");

        assertNull(CoordinationMessageMandate.evaluate(
                "bash", "{\"command\":\"mvn test\"}", receiver));
        assertNull(CoordinationMessageMandate.evaluate(
                "bash", "{\"command\":\"mvn test\"}", null));
    }

    @Test
    void acknowledgedMessagesLiftTheMandate() throws Exception {
        CoordinationStateManager receiver = manager("receiver");
        CoordinationStateManager sender = manager("sender");
        var delivered = sender.sendMessage("receiver", "message", "switch to plan B", null);

        assertFalse(CoordinationMessageMandate.evaluate(
                "bash", "{}", receiver).isAllowed());
        assertTrue(receiver.acknowledgeMessage(delivered.getMessageId()));
        assertNull(CoordinationMessageMandate.evaluate("bash", "{}", receiver));
    }

    @Test
    void messageExpectingAReplyKeepsBlockingAfterItsAckUntilItIsAnswered() throws Exception {
        CoordinationStateManager receiver = manager("receiver");
        CoordinationStateManager sender = manager("sender");
        var delivered = sender.sendTrackedMessageAs("sender", "receiver", "request",
                "Is your build using the shared checkout?", null, true);

        EnforcerToolCallDecision unread = CoordinationMessageMandate.evaluate("bash", "{}", receiver);
        assertFalse(unread.isAllowed());
        assertTrue(unread.getCorrectionPrompt().contains("reply expected"), unread.getCorrectionPrompt());

        assertTrue(receiver.acknowledgeMessage(delivered.getMessageId()));
        EnforcerToolCallDecision owed = CoordinationMessageMandate.evaluate("bash", "{}", receiver);
        assertFalse(owed.isAllowed(), "an ack alone does not answer the sender");
        assertTrue(owed.getCorrectionPrompt().contains("target_session_id=sender reply_to="
                + delivered.getMessageId()), owed.getCorrectionPrompt());
        assertTrue(owed.getCorrectionPrompt().contains("Is your build using the shared checkout?"),
                "the agent is told what it is answering: " + owed.getCorrectionPrompt());
        assertNull(CoordinationMessageMandate.evaluate("edit_coordinator",
                "{\"action\":\"send_message\",\"target_session_id\":\"sender\"}", receiver),
                "the reply itself must stay possible");

        receiver.sendMessage("sender", "response", "Yes, until 10:00", delivered.getMessageId());
        assertNull(CoordinationMessageMandate.evaluate("bash", "{}", receiver),
                "the reply settles the obligation");
    }

    @Test
    void mcpHostEnforcesMailWithoutAnyJudgePolicy() throws Exception {
        CoordinationStateManager receiver = manager("receiver");
        CoordinationStateManager sender = manager("sender");
        sender.sendMessage("receiver", "message", "switch to plan B", null);
        JudgeControl control = new JudgeControl("mailbox-host", tempDir.resolve("sessions"));
        control.setEnabled(false);

        EnforcerToolCallDecision decision = EnforcerToolCallGuard.evaluateSession(null, receiver,
                "bash", Map.of("command", "git status"), control, new ObjectMapper());

        assertFalse(decision.isAllowed(),
                "with no enforcer policy and the session judge off, pending mail still stops the call");
    }
}
