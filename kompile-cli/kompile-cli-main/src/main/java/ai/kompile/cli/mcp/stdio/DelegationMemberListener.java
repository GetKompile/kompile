package ai.kompile.cli.mcp.stdio;

import ai.kompile.cli.main.chat.agent.SessionEnvironment;

/**
 * Observes the members of a backgrounded parallel delegation (multi_task subtasks,
 * quorum_task voters) so each one can be announced the moment it ends, not when the
 * slowest member of the batch ends.
 *
 * <p>Only a batch running as a background task has members worth announcing: a
 * synchronous call returns every result together to a parent that is still waiting
 * on it. {@link #backgroundBatchId()} tells the tools which case they are in.</p>
 */
public interface DelegationMemberListener {

    /** A member was launched; called once per member before any of them is collected. */
    void memberStarted(String batchTaskId, String tool, String member);

    /** A member ended on its own, successfully or not; {@code output} is its full result. */
    void memberFinished(String batchTaskId, String tool, String member, boolean success, String output);

    /** A member was cut short because the batch itself was cancelled. */
    void memberCancelled(String batchTaskId, String tool, String member);

    /** The background task id this thread runs as; {@code null} for a synchronous call. */
    static String backgroundBatchId() {
        String id = SessionEnvironment.current().get(TaskLineage.BACKGROUND_TASK_KEY);
        return id == null || id.isBlank() ? null : id;
    }
}
