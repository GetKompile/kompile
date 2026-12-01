/*
 *   Copyright 2025 Kompile Inc.
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package ai.kompile.cli.mcp.stdio;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The pre-dispatch gate for {@code task} and {@code multi_task} (E3 + E4):
 *
 * <ul>
 *   <li><b>Worker pool (E3)</b> — a follow-up dispatch whose task id already ran in
 *       this project on a lean session (last context &le; 120K) is denied with advice
 *       to {@code subagent_resume} that session instead; {@code fresh_session=true}
 *       is the one-shot override. A fat session (&gt; 120K) keeps the fresh dispatch
 *       but adds guidance to point the prompt at the prior report.</li>
 *   <li><b>Review cap (E4)</b> — review-marked dispatches ({@code purpose=review},
 *       {@code role=dl4j-reviewer}, or a {@code rv-}/{@code review-} name prefix)
 *       are capped per scope: rounds 1–2 pass, then only when the scope's files
 *       changed. {@code fx-} rework dispatches mirror the same ledger.</li>
 * </ul>
 *
 * <p>Both gates deny with a message, never silently; a gate failure degrades to
 * allowed so dispatch never wedges on gate infrastructure.</p>
 */
public final class DispatchGate {

    /** Deny with a message (the dispatch must not launch), or allow. */
    public record Decision(boolean allowed, String denyMessage, String promptGuidance) {
        public static Decision allow() { return new Decision(true, null, null); }
        public static Decision deny(String message) { return new Decision(false, message, null); }
        public static Decision allowWith(String guidance) { return new Decision(true, null, guidance); }
    }

    public record Dispatch(String taskKey, String role, String purpose,
                           boolean freshSession, String prompt) {}

    private DispatchGate() {}

    /** Names a review dispatch per E4.1: purpose, reviewer role, or the rv-/review- prefix. */
    public static boolean isReview(String taskKey, String role, String purpose) {
        if (purpose != null && "review".equalsIgnoreCase(purpose.trim())) return true;
        if (role != null && role.toLowerCase(Locale.ROOT).contains("review")) return true;
        String key = taskKey == null ? "" : taskKey.trim().toLowerCase(Locale.ROOT);
        return key.startsWith("rv-") || key.startsWith("review-");
    }

    /** Names a rework/fix-from-review dispatch: the fx- prefix cluster. */
    public static boolean isRework(String taskKey) {
        String key = taskKey == null ? "" : taskKey.trim().toLowerCase(Locale.ROOT);
        return key.startsWith("fx-") || key.startsWith("fix-");
    }

    /** The scope key: the dispatch's task-id cluster prefix (E4.2 fallback), lowercased. */
    public static String scopeKey(String taskKey) {
        if (taskKey == null || taskKey.isBlank()) return "";
        String key = taskKey.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "_");
        int dash = key.indexOf('-');
        return dash > 0 ? key.substring(0, dash) : key;
    }

    /** Run both gates for one dispatch. */
    public static Decision check(Path workDir, Dispatch dispatch) {
        Decision pool = checkPool(workDir, dispatch);
        if (pool != null) return pool;
        return checkReview(workDir, dispatch);
    }

    /** null = the pool gate has no opinion; a Decision = deny (pool-hit) or allow-with-guidance (fat). */
    private static Decision checkPool(Path workDir, Dispatch dispatch) {
        String taskKey = dispatch.taskKey();
        if (taskKey == null || taskKey.isBlank()) return null;
        WorkerPoolRegistry.Entry entry = WorkerPoolRegistry.get(workDir, taskKey);
        if (entry == null || entry.sessionId() == null || entry.sessionId().isBlank()) return null;
        boolean reusableStatus = WorkerPoolRegistry.Entry.STATUS_IDLE.equals(entry.status())
                || WorkerPoolRegistry.Entry.STATUS_EXITED.equals(entry.status());
        if (!reusableStatus) return null;
        long ctx = entry.lastCtxTok();
        if (ctx > 0 && ctx <= WorkerPoolRegistry.RESUME_CTX_LIMIT && !dispatch.freshSession()) {
            return Decision.deny("POOL: task '" + taskKey + "' already ran as session " + entry.sessionId()
                    + " (ctx " + ctx + " tok). Resume it for the follow-up via subagent_resume "
                    + "(session_id=\"" + entry.sessionId() + "\") instead of a fresh dispatch — it saves the "
                    + "new session's startup context plus re-ingest (/subagent-breakdown shows what that costs). "
                    + "Override by re-issuing with fresh_session=true.");
        }
        if (ctx > WorkerPoolRegistry.RESUME_CTX_LIMIT) {
            return Decision.allowWith("Fresh dispatch justified (pooled session " + entry.sessionId()
                    + " ctx " + ctx + " tok); point the prompt at the prior report file so this worker "
                    + "does not re-ingest what the original already had loaded.");
        }
        return null;
    }

    private static Decision checkReview(Path workDir, Dispatch dispatch) {
        boolean review = isReview(dispatch.taskKey(), dispatch.role(), dispatch.purpose());
        boolean rework = isRework(dispatch.taskKey());
        if (!review && !rework) return Decision.allow();
        String scope = scopeKey(dispatch.taskKey());
        List<String> files = currentEditFiles(workDir);
        ReviewLedger.GateDecision gate = ReviewLedger.gate(workDir, scope, review, files);
        if (gate.allowed()) return Decision.allow();
        return Decision.deny(gate.reason());
    }

    /**
     * The fileset the scope's file-hash is derived from: files currently held under
     * edit locks ({@code .kompile/coordination/edits/*.lock.json}). Worker prompts
     * carry no {@code Scope:} line (E4.2), and the persisted edit-lock store is the
     * only machine-recorded file attribution.
     */
    public static List<String> currentEditFiles(Path workDir) {
        List<String> files = new ArrayList<>();
        Path editsDir = workDir.resolve(".kompile").resolve("coordination").resolve("edits");
        if (!Files.isDirectory(editsDir)) return files;
        try (var stream = Files.list(editsDir)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".lock.json")).forEach(lock -> {
                try {
                    String json = Files.readString(lock);
                    String absolute = jsonExtract(json, "absolutePath");
                    String relative = absolute != null ? null : jsonExtract(json, "filePath");
                    String file = absolute != null ? absolute : relative;
                    if (file != null && !file.isBlank()) files.add(file.trim());
                } catch (Exception ignored) {
                    // An unreadable lock file contributes nothing to the scope.
                }
            });
        } catch (Exception ignored) {
            // No locks readable: the scope's fileset is empty (see ReviewLedger's mtime fallback).
        }
        return files;
    }

    /** Tiny extractor over the persisted lock JSON — avoids a mapper dependency in the gate path. */
    private static String jsonExtract(String json, String field) {
        String needle = "\"" + field + "\"";
        int key = json.indexOf(needle);
        if (key < 0) return null;
        int colon = json.indexOf(':', key + needle.length());
        if (colon < 0) return null;
        int quoteStart = json.indexOf('"', colon + 1);
        if (quoteStart < 0) return null;
        StringBuilder value = new StringBuilder();
        for (int i = quoteStart + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                value.append(json.charAt(++i) == 'n' ? '\n' : json.charAt(i));
                continue;
            }
            if (c == '"') break;
            value.append(c);
        }
        return value.toString();
    }

    /** True when the recorded pool entry is fresh enough to act on (grace in seconds; 0 = no grace). */
    static boolean poolEntryCurrent(WorkerPoolRegistry.Entry entry, int graceSeconds) {
        if (entry == null || entry.lastSeen() == null || graceSeconds <= 0) return true;
        try {
            return Instant.now().toEpochMilli() - Instant.parse(entry.lastSeen()).toEpochMilli()
                    <= graceSeconds * 1000L;
        } catch (RuntimeException unparseable) {
            return true;
        }
    }
}
