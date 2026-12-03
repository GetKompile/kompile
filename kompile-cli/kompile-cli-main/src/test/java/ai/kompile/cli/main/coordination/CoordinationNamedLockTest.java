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

package ai.kompile.cli.main.coordination;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.EditCoordinatorTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Named locks as two sessions of one project use them through {@code edit_coordinator}:
 * the queue, the handoff, and the notifications as mail in the real mailboxes.
 */
class CoordinationNamedLockTest {

    @TempDir Path project;
    @TempDir Path systemRoot;

    private final ObjectMapper mapper = JsonUtils.standardMapper();
    private final List<CoordinationStateManager> managers = new ArrayList<>();

    @AfterEach
    void tearDown() {
        managers.forEach(CoordinationStateManager::shutdown);
    }

    private CoordinationStateManager session(String sessionId) {
        CoordinationStateManager manager = new CoordinationStateManager(project, sessionId, mapper, systemRoot);
        managers.add(manager);
        return manager;
    }

    private ToolContext context(CoordinationStateManager session) {
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        return new ToolContext(session.getSessionId(), null, permissions, project, new ToolRegistry(mapper));
    }

    private ToolResult call(CoordinationStateManager session, String action, String lock, String purpose)
            throws Exception {
        ObjectNode params = mapper.createObjectNode().put("action", action);
        if (lock != null) params.put("lock_name", lock);
        if (purpose != null) params.put("purpose", purpose);
        return new EditCoordinatorTool(session).execute(params, context(session));
    }

    private static List<CoordinationMessage> lockMail(CoordinationStateManager session) {
        return session.readMessages(20).stream()
                .filter(message -> "wake.lock".equals(message.getKind())).toList();
    }

    @Test
    void aSecondSessionQueuesAndIsWokenByMailWhenTheLockIsReleased() throws Exception {
        CoordinationStateManager builder = session("session-builder");
        CoordinationStateManager tester = session("session-tester");

        ToolResult taken = call(builder, "acquire_lock", "workflow-lane", "cpu build 70");
        assertFalse(taken.isError(), taken::getOutput);
        assertEquals("ACQUIRED", taken.getMetadata().get("outcome"));

        ToolResult queued = call(tester, "acquire_lock", "workflow-lane", "cuda tests");
        assertFalse(queued.isError(), queued::getOutput);
        assertEquals("QUEUED", queued.getMetadata().get("outcome"));
        assertEquals(1, queued.getMetadata().get("position"));
        assertTrue(queued.getOutput().contains("held by session-builder")
                && queued.getOutput().contains("for: cpu build 70")
                && queued.getOutput().contains("number 1 of 1"), queued.getOutput());

        // The holder is told, as wake mail, that someone is waiting.
        List<CoordinationMessage> toHolder = lockMail(builder);
        assertEquals(1, toHolder.size());
        assertTrue(toHolder.get(0).isWake());
        assertTrue(toHolder.get(0).getMessage().contains("session-tester is waiting for lock `workflow-lane`"),
                toHolder.get(0).getMessage());
        assertTrue(lockMail(tester).isEmpty(), "nothing to tell the waiter yet");

        String listing = call(tester, "query_locks", null, null).getOutput();
        assertTrue(listing.contains("workflow-lane: held by session-builder")
                && listing.contains("1. session-tester waiting since"), listing);

        ToolResult refused = call(tester, "release_lock", "other-lock", null);
        assertTrue(refused.isError(), "releasing a lock this session has no part in is an error");

        ToolResult released = call(builder, "release_lock", "workflow-lane", null);
        assertFalse(released.isError(), released::getOutput);
        assertTrue(released.getOutput().contains("now held by session-tester"), released.getOutput());

        List<CoordinationMessage> grant = lockMail(tester);
        assertEquals(1, grant.size());
        assertEquals("session-builder", grant.get(0).getSenderSessionId());
        assertTrue(grant.get(0).getMessage().contains("Lock `workflow-lane` is now yours: session-builder released it"),
                grant.get(0).getMessage());
        assertTrue(grant.get(0).getMessage().contains("You asked for it for: cuda tests"), grant.get(0).getMessage());

        ToolResult confirmed = call(tester, "acquire_lock", "workflow-lane", null);
        assertEquals("ALREADY_HELD", confirmed.getMetadata().get("outcome"));
        assertEquals(1, lockMail(tester).size(), "asking does not mail the holder again");

        assertFalse(call(tester, "release_lock", "workflow-lane", null).isError());
        assertEquals("No coordinator locks are held or waited for.",
                call(builder, "query_locks", null, null).getOutput());
    }

    @Test
    void takingALockByForceNeedsAReasonAndTellsTheHolder() throws Exception {
        CoordinationStateManager builder = session("session-builder");
        CoordinationStateManager tester = session("session-tester");
        call(builder, "acquire_lock", "workflow-lane", null);

        ToolContext context = context(tester);
        ObjectNode force = mapper.createObjectNode().put("action", "release_lock")
                .put("lock_name", "workflow-lane").put("force", true);
        assertTrue(new EditCoordinatorTool(tester).execute(force, context).isError(), "no reason given");
        assertTrue(builder.namedLocks().holds("workflow-lane", "session-builder"));

        force.put("purpose", "the user asked: session-builder is stuck");
        ToolResult forced = new EditCoordinatorTool(tester).execute(force, context);
        assertFalse(forced.isError(), forced::getOutput);

        assertFalse(builder.namedLocks().holds("workflow-lane", "session-builder"));
        List<CoordinationMessage> toHolder = lockMail(builder);
        assertEquals(1, toHolder.size());
        assertTrue(toHolder.get(0).getMessage().contains(
                "was taken from you by session-tester: the user asked: session-builder is stuck"),
                toHolder.get(0).getMessage());
    }

    @Test
    void aBadLockNameIsRefusedWithTheRule() throws Exception {
        ToolResult refused = call(session("session-builder"), "acquire_lock", "../escape", null);
        assertTrue(refused.isError());
        assertTrue(refused.getOutput().contains("lock_name must be"), refused.getOutput());
    }
}
