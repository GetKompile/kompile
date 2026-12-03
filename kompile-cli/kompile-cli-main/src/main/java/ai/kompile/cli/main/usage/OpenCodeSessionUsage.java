/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.TokenUsageJournal.Detail;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * OpenCode's own record of the requests it ran ({@code opencode.db}; only its {@code session} and
 * {@code message} tables are read, read-only), laid over the token journal for usage reports:
 * <ul>
 *   <li>The model it ran. Kompile's OpenCode route journals the model it asked for, and until
 *       2026-11-24 asked in a shape OpenCode ignored ({@code providerID}/{@code modelID} at the top
 *       of {@code session.prompt}), so OpenCode ran its default model. A journal entry an OpenCode
 *       message matches exactly (the same cache-read tokens, or the same input when none, within
 *       {@link #MATCH_WINDOW}) takes the model OpenCode recorded; the one asked for becomes its
 *       requested model. Only exact matches: one chat can mix routes that never touch OpenCode.</li>
 *   <li>The requests of OpenCode's own sessions: an assistant message no journal entry matches, in a
 *       session Kompile did not open ({@value #KOMPILE_SESSION_TITLE}, journaled live), is a request
 *       of its own, charged to OpenCode's login for its provider.</li>
 * </ul>
 */
public final class OpenCodeSessionUsage {
    static final String HARNESS = "opencode";
    static final String SOURCE = "opencode-db";
    static final String SESSION_PREFIX = HARNESS + "-";
    /** The title Kompile's OpenCode route gives the sessions it opens. */
    static final String KOMPILE_SESSION_TITLE = "kompile-chat";
    static final Duration MATCH_WINDOW = Duration.ofMinutes(2);
    /** Providers whose models Kompile journals as {@code opencode} with an {@code <provider>/} prefix. */
    private static final List<String> OPENCODE_PROVIDERS = List.of("opencode", "opencode-go");
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    /** One assistant message: one model request, as OpenCode recorded it. */
    record Message(String id, String sessionId, String title, String directory, Instant at, String provider,
                   String model, long input, long output, long cacheRead, long cacheWrite) {
        boolean kompile() {
            return KOMPILE_SESSION_TITLE.equals(title);
        }

        /** The model as Kompile names it: {@code opencode-go/glm-5.3-flash}. */
        String qualifiedModel() {
            return provider + "/" + model;
        }

        boolean openCodeProvider() {
            return OPENCODE_PROVIDERS.contains(provider);
        }
    }

    private OpenCodeSessionUsage() { }

    /** Where OpenCode keeps its database, as OpenCode resolves its data directory; null when there is none. */
    static Path database() {
        Path home = Path.of(System.getProperty("user.home"));
        List<Path> candidates = new ArrayList<>();
        String xdg = System.getenv("XDG_DATA_HOME");
        if (xdg != null && !xdg.isBlank()) candidates.add(Path.of(xdg, "opencode", "opencode.db"));
        candidates.add(home.resolve(".local").resolve("share").resolve("opencode").resolve("opencode.db"));
        candidates.add(home.resolve("Library").resolve("Application Support").resolve("opencode").resolve("opencode.db"));
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) candidates.add(Path.of(localAppData, "opencode", "opencode.db"));
        candidates.add(home.resolve(".opencode").resolve("opencode.db"));
        return candidates.stream().filter(Files::isRegularFile).findFirst().orElse(null);
    }

    /** The journal's entries with OpenCode's record laid over them, from OpenCode's database if there is one. */
    public static List<Entry> apply(List<Entry> journal, String project, Instant from, Instant to) {
        Path db = database();
        if (db == null) return journal;
        List<Message> messages = read(db, from.minus(MATCH_WINDOW), to.plus(MATCH_WINDOW));
        if (messages.isEmpty()) return journal;
        Path auth = QuotaSampler.openCodeAuthFile();
        Map<String, String> accounts = new HashMap<>();
        return apply(journal, messages, project, from, to,
                model -> accounts.computeIfAbsent(model, m -> QuotaSampler.openCodeOwnKey(m, auth)),
                ModelPriceCatalog.shared());
    }

    /**
     * {@code journal} with matched entries renamed to the model OpenCode ran and OpenCode's own
     * sessions' unmatched requests in {@code [from, to)} added (within {@code project}, every project
     * when null); {@code accountFor} names the account of an {@code opencode*} model.
     */
    static List<Entry> apply(List<Entry> journal, List<Message> messages, String project, Instant from, Instant to,
                             Function<String, String> accountFor, ModelPriceCatalog catalog) {
        List<Entry> out = new ArrayList<>(journal);
        Map<Long, List<Integer>> byTokens = new HashMap<>();
        for (int i = 0; i < out.size(); i++) {
            Entry entry = out.get(i);
            if (!HARNESS.equalsIgnoreCase(entry.provider())) continue;
            byTokens.computeIfAbsent(key(entry.cacheRead(), entry.input()), k -> new ArrayList<>()).add(i);
        }
        boolean[] used = new boolean[out.size()];
        List<Entry> added = new ArrayList<>();
        for (Message message : messages) {
            int match = -1;
            for (int i : byTokens.getOrDefault(key(message.cacheRead(), message.input()), List.of())) {
                Entry entry = out.get(i);
                if (used[i] || entry.cacheRead() != message.cacheRead()
                        || message.cacheRead() == 0 && entry.input() != message.input()) continue;
                if (Duration.between(entry.at(), message.at()).abs().compareTo(MATCH_WINDOW) > 0) continue;
                match = i;
                break;
            }
            if (match >= 0) {
                used[match] = true;
                out.set(match, served(out.get(match), message, catalog));
                continue;
            }
            if (message.kompile() || message.at().isBefore(from) || !message.at().isBefore(to)) continue;
            Entry own = own(message, accountFor, catalog);
            if (TokenUsageJournal.inProject(own, project)) added.add(own);
        }
        if (added.isEmpty()) return out;
        out.addAll(added);
        out.sort(Comparator.comparing(Entry::at));
        return out;
    }

    /** Index key: the cache-read count, or the input when there was none (negated so the two never collide). */
    private static long key(long cacheRead, long input) {
        return cacheRead > 0 ? cacheRead : -1 - input;
    }

    /** {@code entry} named (and priced) for the model OpenCode ran, keeping the one it asked for. */
    private static Entry served(Entry entry, Message message, ModelPriceCatalog catalog) {
        String ran = message.openCodeProvider() ? message.qualifiedModel() : message.model();
        if (ran.equals(entry.model())) return entry;
        Detail detail = entry.detail() != null ? entry.detail() : Detail.of(0, 0, Detail.SOURCE_KOMPILE);
        String asked = detail.requestedModel() != null ? detail.requestedModel() : entry.model();
        Entry renamed = new Entry(entry.at(), entry.sessionId(), entry.projectDirectory(), entry.agent(), entry.provider(),
                ran, entry.input(), entry.output(), entry.cacheRead(), entry.cacheWrite(), entry.parentSessionId(),
                entry.activeMs(), detail.withRequestedModel(asked).withCost(null));
        return catalog == null ? renamed : TokenUsageJournal.priced(renamed, catalog);
    }

    /** One request of OpenCode's own session, as the journal would hold it. */
    private static Entry own(Message message, Function<String, String> accountFor, ModelPriceCatalog catalog) {
        boolean opencode = message.openCodeProvider();
        String model = opencode ? message.qualifiedModel() : message.model();
        Detail detail = new Detail(0, 0, SOURCE, message.id(), null, null, null, null, null)
                .withAccount(opencode ? accountFor.apply(model) : null);
        Entry entry = new Entry(message.at(), SESSION_PREFIX + message.sessionId(), message.directory(), HARNESS,
                opencode ? HARNESS : message.provider(), model, message.input(), message.output(), message.cacheRead(),
                message.cacheWrite(), null, 0, detail);
        return catalog == null ? entry : TokenUsageJournal.priced(entry, catalog);
    }

    /** Assistant messages with usage that OpenCode finished in {@code [from, to)}, oldest first; empty when unreadable. */
    static List<Message> read(Path db, Instant from, Instant to) {
        List<Message> out = new ArrayList<>();
        // Created before the window can still finish in it: look back one match window further.
        long since = from.minus(MATCH_WINDOW).toEpochMilli();
        String sql = "SELECT m.id, m.session_id, s.title, s.directory, m.time_created, m.data"
                + " FROM message m JOIN session s ON s.id = m.session_id WHERE m.time_created >= ? AND m.time_created < ?";
        try (Connection connection = open(db); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, since);
            statement.setLong(2, to.toEpochMilli());
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    Message message = message(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4),
                            rows.getLong(5), rows.getString(6));
                    if (message != null && !message.at().isBefore(from) && message.at().isBefore(to)) out.add(message);
                }
            }
        } catch (SQLException | RuntimeException unreadable) {
            return List.of();
        }
        out.sort(Comparator.comparing(Message::at));
        return out;
    }

    /** The request one stored message states, or null when it is not an assistant message with usage. */
    static Message message(String id, String sessionId, String title, String directory, long created, String data) {
        JsonNode node;
        try {
            node = MAPPER.readTree(data == null ? "" : data);
        } catch (Exception malformed) {
            return null;
        }
        if (node == null || !"assistant".equals(node.path("role").asText(""))) return null;
        String provider = node.path("providerID").asText("").toLowerCase(Locale.ROOT);
        String model = node.path("modelID").asText("");
        JsonNode tokens = node.path("tokens");
        long input = Math.max(0, tokens.path("input").asLong(0));
        long output = Math.max(0, tokens.path("output").asLong(0)) + Math.max(0, tokens.path("reasoning").asLong(0));
        long cacheRead = Math.max(0, tokens.path("cache").path("read").asLong(0));
        long cacheWrite = Math.max(0, tokens.path("cache").path("write").asLong(0));
        if (provider.isBlank() || model.isBlank() || input + output + cacheRead + cacheWrite == 0) return null;
        long finished = node.path("time").path("completed").asLong(0);
        Instant at = Instant.ofEpochMilli(finished > 0 ? finished : created);
        return new Message(id, sessionId, title, directory, at, provider, model, input, output, cacheRead, cacheWrite);
    }

    private static Connection open(Path db) throws SQLException {
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout = 5000");
            statement.execute("PRAGMA query_only = ON");
        } catch (SQLException failed) {
            connection.close();
            throw failed;
        }
        return connection;
    }
}
