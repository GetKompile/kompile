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

package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.TokenUsageJournal.Detail;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import ai.kompile.cli.main.chat.config.ClaudeProcessEnvironment;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import picocli.CommandLine;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.function.BiPredicate;

/**
 * {@code kompile usage import claude-code}: backfills Claude Code's session logs
 * ({@code ~/.claude/projects/<slug>/<session>.jsonl}, and each session's
 * {@code subagents/agent-<id>.jsonl}) into the token journal. Idempotent: a request whose
 * {@code requestId} the session's journal already holds is skipped, so importing after the live
 * OpenTelemetry receiver has recorded the same requests counts them once. Sessions Kompile
 * launched are skipped: their usage is journaled live. Only {@code *.jsonl} session logs are read.
 */
@CommandLine.Command(
        name = "import",
        description = "Backfill an outside agent harness's session logs into the token journal",
        mixinStandardHelpOptions = true
)
public class UsageImportCommand implements Callable<Integer> {

    static final String CLAUDE_CODE = "claude-code";
    static final String SOURCE = "import:" + CLAUDE_CODE;
    static final String SESSION_PREFIX = CLAUDE_CODE + "-";
    static final String PROVIDER = "anthropic";
    private static final String SYNTHETIC_MODEL = "<synthetic>";
    private static final String SUBAGENT = "subagent";
    private static final String AGENT_FILE_PREFIX = "agent-";
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @CommandLine.Parameters(index = "0", paramLabel = "<harness>", description = "Harness to import: claude-code")
    private String harness;

    @CommandLine.Option(names = "--since", defaultValue = "7d",
            description = "Import requests from this window ending now: a count with m, h, d or w")
    private String since;

    @CommandLine.Option(names = "--projects-dir",
            description = "Claude Code projects directory (default: ~/.claude/projects)")
    private String projectsDir;

    @CommandLine.Option(names = "--dry-run", description = "Count and price what would be imported; write nothing")
    private boolean dryRun;

    @CommandLine.Option(names = "--include-headless",
            description = "Also import headless (claude -p) sessions. Skipped by default: the tool that ran them"
                    + " (Kompile, here) journals their usage itself, so importing them counts it twice")
    private boolean includeHeadless;

    /**
     * One Claude Code session's outcome. {@code managed} sessions are skipped: Kompile launched them,
     * or they ran headless ({@code claude -p}) and the harness that launched them journals them;
     * {@code skipReason} says which.
     */
    public record SessionResult(String sessionId, boolean managed, long imported, long subagentImported,
                                long alreadyJournaled, long unpriced, double usd, String skipReason) { }

    static final String SKIP_KOMPILE = "launched by Kompile, journaled live";
    static final String SKIP_HEADLESS = "headless (claude -p) session; --include-headless imports it";
    /** Claude Code's {@code entrypoint} for a {@code claude -p} run. */
    static final String HEADLESS_ENTRYPOINT = "sdk-cli";

    /** The whole run: per-session outcomes plus what could not be read. */
    public record Result(List<SessionResult> sessions, int malformedLines, int unreadableFiles) { }

    /** One assistant request as a Claude Code log states it, before its duplicate lines are merged. */
    record Pending(String key, String requestId, Instant at, String cwd, String model, long input, long output,
                   long cacheRead, long cacheWrite, long cacheWrite5m, long cacheWrite1h, String agentId) { }

    /** Mutable counters for one run's reads. */
    static final class Tally {
        int malformed;
        int unreadable;
    }

    /** One session's requests, keyed by message id so repeated lines for one message merge into one request. */
    static final class Session {
        final String sessionId;
        final Map<String, Pending> byKey = new LinkedHashMap<>();
        boolean headless;

        Session(String sessionId) { this.sessionId = sessionId; }

        /** The line with the largest output for a message is the final count; the others are partial. */
        void add(Pending pending) {
            Pending kept = byKey.get(pending.key());
            if (kept == null || pending.output() > kept.output()) byKey.put(pending.key(), pending);
        }
    }

    @Override
    public Integer call() {
        if (!CLAUDE_CODE.equals(harness)) {
            System.err.println("kompile usage import: unsupported harness '" + harness + "' (supported: claude-code)");
            return 2;
        }
        try {
            Instant from = Instant.now().minus(UsageCostCommand.parseSince(since));
            Path projects = projectsDir == null || projectsDir.isBlank()
                    ? Path.of(System.getProperty("user.home"), ".claude", "projects")
                    : Path.of(projectsDir.strip());
            Path conversations = KompileHome.homeDirectory().toPath().resolve("conversations");
            Set<String> linked = kompileLinkedClaudeSessions(conversations);
            Result result = importClaudeCode(projects, conversations, ModelPriceCatalog.shared(), from, dryRun,
                    (h, id) -> ManagedHarnessSessions.isManaged(h, id) || linked.contains(id)
                            || Files.exists(TokenUsageJournal.pathFor(conversations, id)), includeHeadless);
            System.out.print(render(result, projects, from, dryRun));
            return 0;
        } catch (IllegalArgumentException invalid) {
            System.err.println("kompile usage import: " + invalid.getMessage());
            return 2;
        } catch (IOException failure) {
            System.err.println("kompile usage import: " + failure.getMessage());
            return 1;
        }
    }

    /**
     * Claude Code sessions a Kompile chat or worker drove before the managed-session registry
     * existed: each left a {@code conversations/<kompile-session>/claude-code/<claude-session>.path}
     * transcript link, and Kompile journaled its usage live under its own session id.
     */
    static Set<String> kompileLinkedClaudeSessions(Path conversations) {
        Set<String> ids = new HashSet<>();
        if (!Files.isDirectory(conversations)) return ids;
        try (DirectoryStream<Path> owners = Files.newDirectoryStream(conversations, Files::isDirectory)) {
            for (Path owner : owners) {
                Path links = owner.resolve(CLAUDE_CODE);
                if (!Files.isDirectory(links)) continue;
                try (DirectoryStream<Path> files = Files.newDirectoryStream(links, "*.path")) {
                    for (Path file : files) {
                        String name = file.getFileName().toString();
                        ids.add(name.substring(0, name.length() - ".path".length()));
                    }
                } catch (IOException unreadable) {
                    // One unreadable owner directory leaves the rest of the index intact.
                }
            }
        } catch (IOException unreadable) {
            // No index: only the registry and same-id journals mark a session as Kompile's.
        }
        return ids;
    }

    /**
     * Imports every Claude Code session under {@code projectsDir} with requests at or after
     * {@code since}. {@code managed} says whether Kompile launched the session (by harness and
     * session id); those are skipped.
     */
    static Result importClaudeCode(Path projectsDir, Path conversationsDir, ModelPriceCatalog catalog, Instant since,
                                   boolean dryRun, BiPredicate<String, String> managed) throws IOException {
        return importClaudeCode(projectsDir, conversationsDir, catalog, since, dryRun, managed, true);
    }

    static Result importClaudeCode(Path projectsDir, Path conversationsDir, ModelPriceCatalog catalog, Instant since,
                                   boolean dryRun, BiPredicate<String, String> managed, boolean includeHeadless)
            throws IOException {
        Tally tally = new Tally();
        Map<String, Session> sessions = new TreeMap<>();
        if (!Files.isDirectory(projectsDir, LinkOption.NOFOLLOW_LINKS)) return new Result(List.of(), 0, 0);
        try (DirectoryStream<Path> slugs = Files.newDirectoryStream(projectsDir)) {
            for (Path slug : slugs) {
                if (!Files.isDirectory(slug, LinkOption.NOFOLLOW_LINKS)) continue;
                try (DirectoryStream<Path> logs = Files.newDirectoryStream(slug, "*.jsonl")) {
                    for (Path log : logs) {
                        if (!Files.isRegularFile(log, LinkOption.NOFOLLOW_LINKS)) continue;
                        String sessionId = log.getFileName().toString().replaceFirst("\\.jsonl$", "");
                        Session session = sessions.computeIfAbsent(sessionId, Session::new);
                        readLog(log, null, since, session, tally);
                        readSubagents(slug.resolve(sessionId).resolve("subagents"), since, session, tally);
                    }
                }
            }
        }
        List<SessionResult> results = new ArrayList<>();
        for (Session session : sessions.values()) {
            SessionResult result = importSession(session, conversationsDir, catalog, dryRun, managed,
                    includeHeadless, tally);
            if (result != null) results.add(result);
        }
        return new Result(results, tally.malformed, tally.unreadable);
    }

    private static void readSubagents(Path subagentsDir, Instant since, Session session, Tally tally) throws IOException {
        if (!Files.isDirectory(subagentsDir, LinkOption.NOFOLLOW_LINKS)) return;
        try (DirectoryStream<Path> agents = Files.newDirectoryStream(subagentsDir, "*.jsonl")) {
            for (Path agent : agents) {
                String name = agent.getFileName().toString();
                if (!Files.isRegularFile(agent, LinkOption.NOFOLLOW_LINKS) || !name.startsWith(AGENT_FILE_PREFIX)) continue;
                String agentId = name.substring(AGENT_FILE_PREFIX.length()).replaceFirst("\\.jsonl$", "");
                readLog(agent, agentId, since, session, tally);
            }
        }
    }

    private static void readLog(Path log, String agentId, Instant since, Session session, Tally tally) {
        try (BufferedReader reader = Files.newBufferedReader(log, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                JsonNode node;
                try {
                    node = MAPPER.readTree(line);
                } catch (IOException malformed) {
                    tally.malformed++;
                    continue;
                }
                if (agentId == null && ClaudeProcessEnvironment.isHeadlessEntrypoint(text(node, "entrypoint"))) {
                    session.headless = true;
                }
                if (!"assistant".equals(text(node, "type"))) continue;
                Pending pending = pending(node, agentId);
                if (pending == null || pending.at().isBefore(since)) continue;
                session.add(pending);
            }
        } catch (IOException unreadable) {
            tally.unreadable++;
        }
    }

    /** The request an assistant line states, or null when it carries no usage, no id or no time. */
    static Pending pending(JsonNode node, String agentId) {
        JsonNode message = node.path("message");
        JsonNode usage = message.path("usage");
        String model = text(message, "model");
        if (!usage.isObject() || model == null || SYNTHETIC_MODEL.equals(model)) return null;
        long input = usage.path("input_tokens").asLong(0);
        long output = usage.path("output_tokens").asLong(0);
        long cacheRead = usage.path("cache_read_input_tokens").asLong(0);
        long cacheWrite = usage.path("cache_creation_input_tokens").asLong(0);
        if (input + output + cacheRead + cacheWrite <= 0) return null;
        Instant at = instant(text(node, "timestamp"));
        String messageId = text(message, "id");
        String requestId = text(node, "requestId");
        String key = messageId != null ? messageId : requestId;
        if (at == null || key == null) return null;
        JsonNode split = usage.path("cache_creation");
        return new Pending(key, requestId != null ? requestId : messageId, at, text(node, "cwd"), model, input, output,
                cacheRead, cacheWrite, split.path("ephemeral_5m_input_tokens").asLong(0),
                split.path("ephemeral_1h_input_tokens").asLong(0), agentId);
    }

    /** Writes (or, on a dry run, prices) one session's new requests; null when the session has none to report. */
    private static SessionResult importSession(Session session, Path conversationsDir, ModelPriceCatalog catalog,
                                               boolean dryRun, BiPredicate<String, String> managed,
                                               boolean includeHeadless, Tally tally)
            throws IOException {
        if (session.byKey.isEmpty()) return null;
        if (managed.test(CLAUDE_CODE, session.sessionId)) {
            return new SessionResult(session.sessionId, true, 0, 0, 0, 0, 0, SKIP_KOMPILE);
        }
        if (session.headless && !includeHeadless) {
            return new SessionResult(session.sessionId, true, 0, 0, 0, 0, 0, SKIP_HEADLESS);
        }
        Path journal = TokenUsageJournal.pathFor(conversationsDir, SESSION_PREFIX + session.sessionId);
        Set<String> journaled = journaledRequestIds(journal);
        List<Entry> toWrite = new ArrayList<>();
        long alreadyJournaled = 0, subagents = 0, unpriced = 0;
        double usd = 0;
        List<Pending> ordered = new ArrayList<>(session.byKey.values());
        ordered.sort(Comparator.comparing(Pending::at));
        for (Pending pending : ordered) {
            if (!journaled.add(pending.requestId())) {
                alreadyJournaled++;
                continue;
            }
            Entry priced = TokenUsageJournal.priced(entryFor(session.sessionId, pending), catalog);
            toWrite.add(priced);
            if (pending.agentId() != null) subagents++;
            Double cost = priced.costUsd();
            if (cost == null) unpriced++;
            else usd += cost;
        }
        if (!dryRun) {
            for (Entry entry : toWrite) TokenUsageJournal.append(journal, entry, catalog);
        }
        return new SessionResult(session.sessionId, false, toWrite.size(), subagents, alreadyJournaled, unpriced, usd,
                null);
    }

    static Entry entryFor(String sessionId, Pending pending) {
        Detail detail = new Detail(pending.cacheWrite5m(), pending.cacheWrite1h(), SOURCE, pending.requestId(),
                pending.agentId(), pending.agentId() == null ? null : SUBAGENT, null, null, null);
        return new Entry(pending.at(), SESSION_PREFIX + sessionId, pending.cwd(), CLAUDE_CODE, PROVIDER,
                pending.model(), pending.input(), pending.output(), pending.cacheRead(), pending.cacheWrite(),
                null, 0, detail);
    }

    /** Request ids the session's journal already holds, so re-importing never counts a request twice. */
    static Set<String> journaledRequestIds(Path journal) throws IOException {
        Set<String> ids = new HashSet<>();
        if (!Files.isRegularFile(journal, LinkOption.NOFOLLOW_LINKS)) return ids;
        try (BufferedReader reader = Files.newBufferedReader(journal, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    String id = text(MAPPER.readTree(line), "requestId");
                    if (id != null) ids.add(id);
                } catch (IOException ignored) {
                    // a torn or malformed journal line holds no id to match
                }
            }
        }
        return ids;
    }

    static String render(Result result, Path projects, Instant from, boolean dryRun) {
        StringBuilder text = new StringBuilder("Claude Code history from ").append(projects)
                .append(" since ").append(from).append(dryRun ? " (dry run: nothing written)" : "").append('\n');
        long imported = 0, subagents = 0, already = 0, unpriced = 0, skipped = 0;
        double usd = 0;
        int sessions = 0;
        Map<String, Integer> skippedBy = new TreeMap<>();
        for (SessionResult session : result.sessions()) {
            if (session.managed()) {
                skipped++;
                skippedBy.merge(session.skipReason() == null ? SKIP_KOMPILE : session.skipReason(), 1, Integer::sum);
                continue;
            }
            if (session.imported() == 0 && session.alreadyJournaled() == 0) continue;
            sessions++;
            imported += session.imported();
            subagents += session.subagentImported();
            already += session.alreadyJournaled();
            unpriced += session.unpriced();
            usd += session.usd();
            text.append(String.format(Locale.ROOT, "  %-40s %,6d requests (%,d subagent) · %s · %,d unpriced · %,d already journaled\n",
                    SESSION_PREFIX + session.sessionId(), session.imported(), session.subagentImported(),
                    session.imported() == 0 ? "$0.00 (no new requests)" : UsageCostSummary.usd(session.usd()),
                    session.unpriced(), session.alreadyJournaled()));
        }
        if (sessions == 0 && skipped == 0) {
            text.append("No Claude Code session requests found in this window.\n");
        }
        text.append(String.format(Locale.ROOT,
                "%s: %,d requests across %,d sessions%s · %s (%,d unpriced, excluded from $) · %,d already journaled%s\n",
                dryRun ? "Would import" : "Imported", imported, sessions,
                subagents > 0 ? " (" + subagents + " subagent)" : "", UsageCostSummary.usd(usd), unpriced, already,
                skipped > 0 ? " · " + skipped + " session(s) skipped" : ""));
        for (Map.Entry<String, Integer> skip : skippedBy.entrySet()) {
            text.append(String.format(Locale.ROOT, "  skipped %,d: %s\n", skip.getValue(), skip.getKey()));
        }
        if (result.malformedLines() > 0) text.append("! ").append(result.malformedLines()).append(" malformed log lines skipped\n");
        if (result.unreadableFiles() > 0) text.append("! ").append(result.unreadableFiles()).append(" log files could not be read\n");
        return text.toString();
    }

    private static String text(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asText() : null;
    }

    private static Instant instant(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException notZ) {
            try {
                return OffsetDateTime.parse(value).toInstant();
            } catch (DateTimeParseException unparseable) {
                return null;
            }
        }
    }
}
