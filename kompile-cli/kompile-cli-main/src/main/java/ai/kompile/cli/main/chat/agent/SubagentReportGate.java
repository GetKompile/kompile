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

package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.tools.ProgressTool;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.Locale;

/**
 * Exit gate shared by every task-tool subagent path (native, managed CLI, server-backed):
 * a subagent's exit is accepted only once it has posted a {@code progress} report, so its
 * summary survives even when its final message is lost. A run that ends without one is sent
 * {@link #reminder} and continued, at most {@link #MAX_REMINDERS} times; after that the exit
 * is accepted as-is so a model that cannot call the tool never blocks its parent.
 */
public final class SubagentReportGate {

    public static final int MAX_REMINDERS = 2;

    /** Standing instruction every task subagent receives with its prompt. */
    public static final String GUIDANCE = "[Progress report required] Before your final message, call the "
            + "`progress` tool with action=post, summary=<your full report: findings, changes, open items, "
            + "blockers> and agent=<your name>. Your exit is held until a report is posted.";

    private SubagentReportGate() {
    }

    /**
     * Follow-up for a run that finished without a report. {@code finalAnswer} is included
     * when the backend does not keep the run's context between turns; null otherwise.
     */
    public static String reminder(String finalAnswer) {
        String ask = "[Exit gate] You finished without posting a progress report. Call the `progress` tool "
                + "now with action=post, summary=<your full report: findings, changes, open items, blockers> "
                + "and agent=<your name>. Do not redo the task; after posting, reply with one short line.";
        if (finalAnswer == null || finalAnswer.isBlank()) return ask;
        return ask + "\n\nYour final answer was:\n" + finalAnswer.strip();
    }

    /** Whether a tool call is a {@code progress} post, under any MCP namespace prefix. */
    public static boolean isReportPost(String toolName, JsonNode arguments) {
        if (toolName == null) return false;
        String name = toolName.trim().toLowerCase(Locale.ROOT);
        int namespace = Math.max(name.lastIndexOf("__"), name.lastIndexOf('.'));
        if (namespace >= 0) name = name.substring(namespace + (name.startsWith("__", namespace) ? 2 : 1));
        return "progress".equals(name) && ProgressTool.isPost(arguments);
    }
}
