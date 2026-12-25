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

package ai.kompile.cli.main.chat.enforcer;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.chat.agent.SessionEnvironment;
import ai.kompile.cli.main.chat.agent.SubagentDelegationGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Claude Code {@code Stop} hook for {@link MemoryResponseMandate}: Claude Code runs it when its
 * agent is about to end a turn. Exit 2 refuses the stop and hands stderr to the agent, which
 * keeps working in the same turn; exit 0 lets the turn end.
 *
 * <p>Because it runs inside Claude Code, it holds the turn open for every Kompile launch of
 * Claude Code — chat provider route, emulated passthrough and raw passthrough alike.</p>
 *
 * <p>Fails OPEN (exit 0) on an unreadable event or transcript: unlike a pre-tool gate, a broken
 * stop gate would trap the agent in its turn. Subagents ({@code KOMPILE_SUBAGENT_DEPTH >= 1})
 * are exempt — they answer their parent, not the user.</p>
 */
public final class MemoryResponseHook {

    public static final String ARGUMENT = "--memory-response-hook";

    private MemoryResponseHook() { }

    public static int run(InputStream input, PrintStream error) {
        return run(input, error, SessionEnvironment.get(SubagentDelegationGuard.DEPTH_ENV),
                KompileHome.runtimeDirectory().toPath().resolve("memory-mandate"));
    }

    static int run(InputStream input, PrintStream error, String subagentDepth, Path stateDirectory) {
        try {
            JsonNode event = new ObjectMapper().readTree(input);
            if (event == null || !event.isObject()) return 0;
            Path cwd = Path.of(event.path("cwd").asText(System.getProperty("user.dir")));
            String transcript = event.path("transcript_path").asText("");
            if (transcript.isBlank() || !Files.isRegularFile(Path.of(transcript))) return 0;

            Path transcriptPath = Path.of(transcript);
            String sessionKey = event.path("session_id").asText("");
            boolean stopHookActive = event.path("stop_hook_active").asBoolean(false);

            // Failed-edit mandate: hold the turn open when any failed edit remains unapplied
            // (applies to subagents too — no agent may finish leaving a failed edit behind).
            Path failedEditCounter = stateDirectory.resolve(counterName(sessionKey + ".failed-edit"));
            java.util.List<FailedEditMandate.PendingFailure> unresolvedEdits =
                    FailedEditMandate.pendingFromClaudeTranscript(transcriptPath, cwd);
            if (unresolvedEdits.isEmpty()) {
                Files.deleteIfExists(failedEditCounter);
            } else {
                FailedEditMandate.Settings editSettings = FailedEditMandate.Settings.load(cwd);
                int editSent = stopHookActive ? readCount(failedEditCounter) : 0;
                if (editSent < editSettings.maxCorrections()) {
                    Files.createDirectories(stateDirectory);
                    Files.writeString(failedEditCounter, Integer.toString(editSent + 1), StandardCharsets.UTF_8);
                    error.println(FailedEditMandate.turnEndCorrectionPrompt(
                            unresolvedEdits, editSent + 1, editSettings.maxCorrections()));
                    return 2;
                }
                Files.deleteIfExists(failedEditCounter);
                error.println("[kompile] " + FailedEditMandate.exhaustedNotice(
                        editSettings.maxCorrections(), unresolvedEdits));
            }

            if (SubagentDelegationGuard.depth(subagentDepth) >= 1) return 0;
            MemoryResponseMandate.Settings settings = MemoryResponseMandate.Settings.load(cwd);
            if (!settings.enabled()) return 0;

            Path counter = stateDirectory.resolve(counterName(sessionKey));
            if (MemoryResponseMandate.transcriptSatisfiesMandate(transcriptPath, settings)) {
                Files.deleteIfExists(counter);
                return 0;
            }
            // stop_hook_active=false: this stop ends a turn the hook has not held yet.
            int sent = stopHookActive ? readCount(counter) : 0;
            if (sent >= settings.maxCorrections()) {
                Files.deleteIfExists(counter);
                error.println("[kompile] " + MemoryResponseMandate.exhaustedNotice(settings.maxCorrections()));
                return 0;
            }
            Files.createDirectories(stateDirectory);
            Files.writeString(counter, Integer.toString(sent + 1), StandardCharsets.UTF_8);
            error.println(MemoryResponseMandate.correctionPrompt(sent + 1, settings.maxCorrections()));
            return 2;
        } catch (IOException | RuntimeException e) {
            error.println("[kompile] memory mandate hook skipped: " + e.getMessage());
            return 0;
        }
    }

    /**
     * The pre-tool half of the mandate for Claude Code, run inside its {@code PreToolUse} hook
     * ({@link ShellMandateHook}): until the turn's transcript records a successful recall,
     * only tools on the mandate's admission allowlist may run.
     * Null when the call may run. Fails OPEN (null) on anything it cannot read — a broken
     * memory check must not lock the agent out of every tool.
     */
    static String preToolRefusal(JsonNode event, String toolName, String serializedArgs,
                                 String subagentDepth) {
        try {
            if (SubagentDelegationGuard.depth(subagentDepth) >= 1) return null;
            if (MemoryResponseMandate.passesToolGate(toolName, serializedArgs)) return null;
            // Claude Code's own subagents (Task) answer the main agent, not the user.
            if (!event.path("agent_id").asText("").isBlank()) return null;
            Path cwd = Path.of(event.path("cwd").asText(System.getProperty("user.dir")));
            MemoryResponseMandate.Settings settings = MemoryResponseMandate.Settings.load(cwd);
            if (!settings.enabled()) return null;
            String transcript = event.path("transcript_path").asText("");
            if (transcript.isBlank() || !Files.isRegularFile(Path.of(transcript))) return null;
            if (MemoryResponseMandate.transcriptSatisfiesMandate(Path.of(transcript), settings)) return null;
            return MemoryResponseMandate.toolGateRefusal(toolName);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static String counterName(String sessionId) {
        String safe = sessionId == null ? "" : sessionId.replaceAll("[^A-Za-z0-9_.-]", "_");
        return (safe.isBlank() ? "unknown" : safe) + ".count";
    }

    private static int readCount(Path counter) {
        try {
            return Integer.parseInt(Files.readString(counter, StandardCharsets.UTF_8).trim());
        } catch (IOException | NumberFormatException e) {
            return 0;
        }
    }
}
