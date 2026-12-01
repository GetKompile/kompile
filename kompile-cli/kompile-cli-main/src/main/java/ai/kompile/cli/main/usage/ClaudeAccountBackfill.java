/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.TokenUsageJournal.Detail;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * The Claude account of requests journaled before entries carried one. First from records that
 * name it exactly:
 * <ol>
 *   <li>the chat's conversation ledger ({@code <session>.context/journal.jsonl}) records, at the end
 *       of every turn, which Claude Code session ({@code native} binding, {@code claude-cli}) held the
 *       conversation; a request belongs to the turn whose binding is the first at or after it;</li>
 *   <li>that Claude Code session's own log names the organization each turn ran on
 *       ({@code credential_org}); its {@code session-owner} lines pair organizations with accounts.
 *       Owner lines are repeated on every resumed turn but keep naming the login the session was
 *       created on, so they decide the organization only until the log's first {@code credential_org}.
 *       An organization the log never pairs is looked up in every other log's first owner line
 *       ({@link ClaudeOrgs}).</li>
 * </ol>
 *
 * <p>Claude Code wrote neither line before mid-November 2026, so older logs name nobody. Such a
 * request is then <em>inferred</em>, never guessed across a known switch:
 * <ul>
 *   <li>from Claude Code's own login history ({@link ClaudeLogins}): between two {@code /login}s
 *       one login was in effect, so when every session seen in that interval ran on the same
 *       organization, the request ran on it too;</li>
 *   <li>else from its own chat — same session, same agent, the one login that chat's claude process
 *       ran on — never from other chats, which may run on another login at the same moment (Kompile
 *       pins a setup token per chat). It takes the account of the chat's exactly-known requests on
 *       both sides of it when they agree, or of the only side there is when the chat never named
 *       another account. A turn that ended on another route or an unpaired organization is evidence
 *       of a switch and is not inferred across.</li>
 * </ul>
 * A request that predates the Claude Code session its turn was bound to did not run on it: it ran on
 * Kompile's own client (the Anthropic API key route). Such requests, and requests to other vendors
 * that carry no account, take the account of the credential their chat saved for that provider
 * ({@link ChatPinnedAccounts}), counted apart as <em>pinned</em>; they are never evidence for the
 * chat's Claude Code requests.
 * Anything else stays unattributed. Nothing on disk is rewritten; files are re-read only when they grow.
 */
public final class ClaudeAccountBackfill {
    static final String TRANSPORT = "claude-cli";
    private static final int MAX_CACHED_FILES = 256;
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Map<Path, Cached<Ledger>> LEDGERS = boundedCache();
    private static final Map<Path, Cached<Owners>> OWNERS = boundedCache();

    private static <V> Map<Path, V> boundedCache() {
        return Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Path, V> eldest) {
                return size() > MAX_CACHED_FILES;
            }
        });
    }

    /** Release cached ledger and owner files (for example, before a restart supervisor idles). */
    public static void clearCaches() {
        LEDGERS.clear();
        OWNERS.clear();
    }

    /** Why a request was left without an account. */
    public enum Miss {
        NO_LEDGER("its chat has no conversation ledger"),
        LEDGER_UNREADABLE("its chat's ledger could not be read"),
        NO_TURN_BOUND("no turn was bound to a Claude Code session after it"),
        OTHER_ROUTE("its turn ended on another route"),
        LOG_MISSING("the Claude Code session log is gone"),
        LOG_UNREADABLE("the Claude Code session log could not be read"),
        NO_OWNER("the Claude Code session log names no login, nor does Claude Code's own login history"),
        ORG_UNKNOWN("the Claude Code session ran on an organization no log names an account for"),
        KOMPILE_CLIENT("it ran on Kompile's own client, before the Claude Code session its turn was bound to began"),
        NO_SAVED_ROUTE("it ran on Kompile's own client and its chat saved no route settings"),
        NO_PIN("it ran on Kompile's own client and its chat pins no credential for that provider"),
        PIN_GONE("the credential its chat pins is no longer stored"),
        PIN_UNREADABLE("Kompile's credential store could not be read"),
        PIN_NAMES_NO_ACCOUNT("the credential its chat pins names no account");

        private final String label;

        Miss(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** Misses that say nothing about which login the chat ran on, so its own requests may fill them. */
    private static final Set<Miss> INFERABLE = EnumSet.of(Miss.NO_LEDGER, Miss.LEDGER_UNREADABLE,
            Miss.NO_TURN_BOUND, Miss.LOG_MISSING, Miss.LOG_UNREADABLE, Miss.NO_OWNER);

    /**
     * What a set of reported requests owes the backfill: who still has no account and why, how many
     * were inferred, and how many took the credential their chat pins ({@link ChatPinnedAccounts}).
     */
    public record Tally(Map<Miss, Integer> misses, int inferred, int pinned) {
        public static final Tally NONE = new Tally(Map.of(), 0, 0);

        public Tally {
            misses = misses == null ? Map.of() : Map.copyOf(misses);
        }

        public Tally(Map<Miss, Integer> misses, int inferred) {
            this(misses, inferred, 0);
        }
    }

    private final Path conversations;
    private final Path claudeConfig;
    private final ChatPinnedAccounts pins;
    /** By identity: the entries the last {@link #attribute} call returned with their chat's pinned account. */
    private final Set<Entry> pinned = Collections.newSetFromMap(new IdentityHashMap<>());
    /** By identity: the entries the last {@link #attribute} call returned without an account, and why. */
    private final Map<Entry, Miss> missed = new IdentityHashMap<>();
    /** By identity: the entries the last {@link #attribute} call returned with an inferred account. */
    private final Set<Entry> inferred = Collections.newSetFromMap(new IdentityHashMap<>());
    /** By identity: the session logs read by the last {@link #attribute} call (their segments are login sightings). */
    private final Set<Owners> read = Collections.newSetFromMap(new IdentityHashMap<>());

    public ClaudeAccountBackfill(Path conversations, Path claudeConfig) {
        this(conversations, claudeConfig, conversations == null ? null : ChatPinnedAccounts.defaults(conversations));
    }

    ClaudeAccountBackfill(Path conversations, Path claudeConfig, ChatPinnedAccounts pins) {
        this.conversations = conversations;
        this.claudeConfig = claudeConfig;
        this.pins = pins;
    }

    /** For the default locations: Kompile's conversations and Claude Code's config directory. */
    public static ClaudeAccountBackfill defaults(Path conversations) {
        return new ClaudeAccountBackfill(conversations, ClaudeSessionOwner.defaultConfigDir());
    }

    public static List<Entry> apply(List<Entry> entries, Path conversations) {
        return defaults(conversations).attribute(entries);
    }

    /** Anthropic requests the last {@link #attribute} call left without an account, by reason. */
    public Map<Miss, Integer> misses() {
        return tally(missed.keySet()).misses();
    }

    /** Requests the last {@link #attribute} call gave an inferred account. */
    public int inferred() {
        return inferred.size();
    }

    /** The chat-pin resolver, which knows the credential behind each pinned account; null without conversations. */
    ChatPinnedAccounts pins() {
        return pins;
    }

    /** Requests the last {@link #attribute} call gave their chat's pinned account. */
    public int pinned() {
        return pinned.size();
    }

    /** The tally over {@code reported}, entries as the last {@link #attribute} call returned them (matched by identity). */
    public Tally tally(Collection<Entry> reported) {
        Map<Miss, Integer> why = new EnumMap<>(Miss.class);
        int guessed = 0;
        int fromPin = 0;
        for (Entry entry : reported) {
            Miss miss = missed.get(entry);
            if (miss != null) why.merge(miss, 1, Integer::sum);
            if (inferred.contains(entry)) guessed++;
            if (pinned.contains(entry)) fromPin++;
        }
        return new Tally(why, guessed, fromPin);
    }

    /**
     * After a step that replaced the entries the last {@link #attribute} call returned one for one, in
     * order (a model renamed to the one that served it), what this knew about each (why it has no
     * account, inferred, pinned) moves to its replacement, so {@link #tally} still counts it.
     */
    public void carry(List<Entry> before, List<Entry> after) {
        if (before == after || before.size() != after.size()) return;
        for (int i = 0; i < before.size(); i++) {
            Entry was = before.get(i);
            Entry now = after.get(i);
            if (was == now) continue;
            Miss miss = missed.remove(was);
            if (miss != null) missed.put(now, miss);
            if (inferred.remove(was)) inferred.add(now);
            if (pinned.remove(was)) pinned.add(now);
        }
    }

    /** {@code entries} with the account filled in where the records name or imply it; the same list when none changed. */
    public List<Entry> attribute(List<Entry> entries) {
        missed.clear();
        inferred.clear();
        pinned.clear();
        read.clear();
        if (entries.isEmpty() || conversations == null) return entries;
        int n = entries.size();
        boolean[] candidate = new boolean[n];
        boolean[] pin = new boolean[n];
        String[] known = new String[n];
        Miss[] miss = new Miss[n];
        for (int i = 0; i < n; i++) {
            Entry entry = entries.get(i);
            Resolution resolved = null;
            if (candidate(entry)) {
                resolved = resolve(entry);
                if (resolved.miss() == Miss.KOMPILE_CLIENT && pins != null) {
                    resolved = pins.resolve(entry);
                    pin[i] = true;
                }
            } else if (sameChatEvidence(entry)) {
                known[i] = entry.detail().account();
            } else if (pins != null && pinCandidate(entry)) {
                resolved = pins.resolve(entry);
                pin[i] = true;
            }
            if (resolved != null) {
                candidate[i] = true;
                known[i] = resolved.account();
                miss[i] = resolved.account() == null ? resolved.miss() : null;
            }
        }
        String[] ownLogin = ownLogin(entries, candidate, known, miss);
        // A pinned request ran on another route than Claude Code: never evidence for the chat's
        // Claude Code requests, and a sign the chat did not keep one login.
        String[] claudeKnown = known.clone();
        Miss[] claudeMiss = miss.clone();
        for (int i = 0; i < n; i++) {
            if (!pin[i]) continue;
            claudeKnown[i] = null;
            claudeMiss[i] = Miss.KOMPILE_CLIENT;
        }
        String[] guess = infer(entries, claudeKnown, claudeMiss);
        List<Entry> out = new ArrayList<>(n);
        boolean changed = false;
        for (int i = 0; i < n; i++) {
            Entry entry = entries.get(i);
            String account = !candidate[i] ? null
                    : known[i] != null ? known[i] : ownLogin[i] != null ? ownLogin[i] : guess[i];
            if (account == null) {
                out.add(entry);
                if (candidate[i]) missed.put(entry, miss[i]);
                continue;
            }
            Detail detail = entry.detail() != null ? entry.detail()
                    : new Detail(0, 0, null, null, null, null, null, null, null);
            Entry filled = entry.withDetail(detail.withAccount(account));
            if (pin[i]) pinned.add(filled);
            else if (known[i] == null) inferred.add(filled);
            out.add(filled);
            changed = true;
        }
        return changed ? out : entries;
    }

    /**
     * For each request whose log names no login at all: the account of Claude Code's own login at
     * its time. Between two {@code /login}s ({@link ClaudeLogins}) that login did not change, so
     * when every session seen in that interval — created on it ({@link ClaudeOrgs#creations}) or
     * reporting the organization it ran a turn on — names one organization, that is the one; any
     * other organization in the interval (a chat pinned to a setup token, say) leaves it unknown.
     */
    private String[] ownLogin(List<Entry> entries, boolean[] candidate, String[] known, Miss[] miss) {
        String[] out = new String[entries.size()];
        List<Instant> logins = null;
        List<ClaudeOrgs.Sighting> sightings = null;
        Map<String, String> byInterval = new HashMap<>();
        for (int i = 0; i < entries.size(); i++) {
            if (!candidate[i] || known[i] != null || miss[i] != Miss.NO_OWNER) continue;
            if (logins == null) {
                logins = ClaudeLogins.of(claudeConfig);
                sightings = sightings();
            }
            Instant at = entries.get(i).at();
            Instant from = null;
            Instant to = null;
            for (Instant login : logins) {
                if (!login.isAfter(at)) from = login;
                else {
                    to = login;
                    break;
                }
            }
            Instant lo = from;
            Instant hi = to;
            List<ClaudeOrgs.Sighting> all = sightings;
            out[i] = byInterval.computeIfAbsent(lo + "/" + hi, k -> {
                Set<String> orgs = new HashSet<>();
                for (ClaudeOrgs.Sighting seen : all) {
                    if ((lo == null || !seen.at().isBefore(lo)) && (hi == null || seen.at().isBefore(hi))) orgs.add(seen.org());
                }
                String account = orgs.size() == 1 ? orgAccount(orgs.iterator().next()) : null;
                return account == null ? "" : account;
            });
            if (out[i].isEmpty()) out[i] = null;
        }
        return out;
    }

    /** Every session creation and every organization a read log ran a turn on, with its time. */
    private List<ClaudeOrgs.Sighting> sightings() {
        List<ClaudeOrgs.Sighting> all = new ArrayList<>(
                claudeConfig == null ? List.of() : ClaudeOrgs.of(claudeConfig).creations());
        for (Owners log : read) {
            for (Segment segment : log.segments()) {
                if (segment.start() != null) all.add(new ClaudeOrgs.Sighting(segment.start(), segment.org()));
            }
        }
        return all;
    }

    /** The account {@code org} belongs to, as any session log names it; null when unknown or shared. */
    private String orgAccount(String org) {
        return claudeConfig == null ? null : ClaudeOrgs.accountOf(claudeConfig, org);
    }

    /** An Anthropic request that already carries its account: evidence for the rest of its chat. */
    private static boolean sameChatEvidence(Entry entry) {
        return entry.detail() != null && entry.detail().account() != null
                && "anthropic".equalsIgnoreCase(entry.provider()) && entry.sessionId() != null;
    }

    /**
     * For each request whose miss is {@link #INFERABLE}: the account its own chat (session + agent)
     * names on both sides of it when the two agree, or on its only side when the chat never named
     * another; null otherwise. {@code known} holds the exactly-known accounts.
     */
    static String[] infer(List<Entry> entries, String[] known, Miss[] miss) {
        String[] guess = new String[entries.size()];
        Map<String, List<Integer>> chats = new LinkedHashMap<>();
        Set<String> switched = new HashSet<>();
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            if (entry.sessionId() == null || !"anthropic".equalsIgnoreCase(entry.provider())) continue;
            String chat = entry.sessionId() + '\u0000' + Objects.toString(entry.agent(), "");
            if (known[i] == null && (miss[i] == null || !INFERABLE.contains(miss[i]))) {
                // An unnamed login switch, or a turn on another route: this chat did not keep one login.
                if (miss[i] != null) switched.add(chat);
                continue;
            }
            chats.computeIfAbsent(chat, k -> new ArrayList<>()).add(i);
        }
        for (Map.Entry<String, List<Integer>> group : chats.entrySet()) {
            List<Integer> chat = group.getValue();
            chat.sort(Comparator.comparing((Integer i) -> entries.get(i).at()));
            Set<String> named = new HashSet<>();
            for (int i : chat) if (known[i] != null) named.add(known[i]);
            if (named.isEmpty()) continue;
            String only = named.size() == 1 && !switched.contains(group.getKey()) ? named.iterator().next() : null;
            int size = chat.size();
            String[] before = new String[size];
            String[] after = new String[size];
            String last = null;
            for (int k = 0; k < size; k++) {
                before[k] = last;
                if (known[chat.get(k)] != null) last = known[chat.get(k)];
            }
            last = null;
            for (int k = size - 1; k >= 0; k--) {
                after[k] = last;
                if (known[chat.get(k)] != null) last = known[chat.get(k)];
            }
            for (int k = 0; k < size; k++) {
                int i = chat.get(k);
                if (known[i] != null) continue;
                if (before[k] != null && after[k] != null) {
                    if (before[k].equals(after[k])) guess[i] = before[k];
                } else {
                    guess[i] = only;
                }
            }
        }
        return guess;
    }

    private static boolean candidate(Entry entry) {
        return (entry.detail() == null || entry.detail().account() == null)
                && "anthropic".equalsIgnoreCase(entry.provider())
                && entry.sessionId() != null && entry.sessionId().matches("[A-Za-z0-9-]{1,128}");
    }

    /** A request to another vendor that carries no account: only its chat's saved pin can name one. */
    private static boolean pinCandidate(Entry entry) {
        return (entry.detail() == null || entry.detail().account() == null)
                && entry.provider() != null && !entry.provider().isBlank()
                && !"anthropic".equalsIgnoreCase(entry.provider())
                && entry.sessionId() != null && entry.sessionId().matches("[A-Za-z0-9_-]{1,128}");
    }

    /** The account, or why there is none. */
    record Resolution(String account, Miss miss) { }

    Resolution resolve(Entry entry) {
        Ledger ledger = ledger(conversations.resolve(entry.sessionId() + ".context").resolve("journal.jsonl"));
        if (ledger.miss() != null) return new Resolution(null, ledger.miss());
        Binding turn = null;
        for (Binding binding : ledger.bindings()) {
            if (!binding.at().isBefore(entry.at())) {
                turn = binding;
                break;
            }
        }
        if (turn == null) return new Resolution(null, Miss.NO_TURN_BOUND);
        if (turn.claudeSession() == null) return new Resolution(null, Miss.OTHER_ROUTE);
        Path log = locate(turn.claudeSession());
        if (log == null) return new Resolution(null, Miss.LOG_MISSING);
        Owners owners = owners(log);
        if (read.add(owners) && claudeConfig != null) {
            owners.pairs().forEach((org, account) -> {
                if (!account.isEmpty()) ClaudeOrgs.learn(claudeConfig, org, account);
            });
        }
        // The session did not exist yet: the request ran on Kompile's own client, its turn only
        // ended (much later) on this session.
        if (owners.first() != null && entry.at().isBefore(owners.first())) return new Resolution(null, Miss.KOMPILE_CLIENT);
        return owners.at(entry.at(), this::orgAccount);
    }

    String accountOf(Entry entry) {
        return resolve(entry).account();
    }

    /** A turn's end and the Claude Code session that held the conversation then (null: none). */
    record Binding(Instant at, String claudeSession) { }

    /** A chat ledger's bindings, oldest first; {@code miss} set when there are none to read. */
    record Ledger(List<Binding> bindings, Miss miss) { }

    /**
     * A stretch of a session log run on one organization (normalized): from {@code start}, the
     * first timestamped line after the organization took effect, to the next segment. {@code start}
     * is null only for a log with no timestamps at all, which then has one segment for the whole.
     */
    record Segment(Instant start, String org) { }

    /**
     * Which organization ran a session log when, in log order, and the accounts its owner lines
     * pair with organizations ({@code ""}: one organization named with several accounts);
     * {@code miss} set when the log names no organization at all; {@code first} the log's first
     * timestamp, when the session began (null: the log has none).
     */
    record Owners(List<Segment> segments, Map<String, String> pairs, Miss miss, Instant first) {
        /**
         * The account in effect at {@code at}: the last segment started by then (the first, before
         * any), its organization's account from this log's owner lines, else {@code orgAccount}.
         */
        Resolution at(Instant at, Function<String, String> orgAccount) {
                if (miss != null || segments.isEmpty()) return new Resolution(null, miss != null ? miss : Miss.NO_OWNER);
                Segment in = null;
                for (Segment segment : segments) {
                    if (segment.start() != null && segment.start().isAfter(at)) break;
                    in = segment;
                }
                // Before the log named any organization: Claude Code did not say which login ran it.
                if (in == null) return new Resolution(null, Miss.NO_OWNER);
            String own = pairs.get(in.org());
            String account = own == null ? orgAccount.apply(in.org()) : own.isEmpty() ? null : own;
            return new Resolution(account, account == null ? Miss.ORG_UNKNOWN : null);
        }
    }

    private record Cached<T>(long size, T value) { }

    static Ledger ledger(Path file) {
        long size = size(file);
        if (size < 0) return new Ledger(List.of(), Miss.NO_LEDGER);
        Cached<Ledger> cached = LEDGERS.get(file);
        if (cached != null && cached.size() == size) return cached.value();
        List<Binding> bindings = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.contains("\"kind\":\"native\"")) continue;
                Binding binding = binding(line);
                if (binding != null) bindings.add(binding);
            }
        } catch (IOException | RuntimeException unreadable) {
            Ledger failed = new Ledger(List.of(), Miss.LEDGER_UNREADABLE);
            LEDGERS.put(file, new Cached<>(size, failed));
            return failed;
        }
        bindings.sort((a, b) -> a.at().compareTo(b.at()));
        Ledger value = new Ledger(List.copyOf(bindings), null);
        LEDGERS.put(file, new Cached<>(size, value));
        return value;
    }

    private static Binding binding(String line) {
        try {
            JsonNode payload = MAPPER.readTree(line).path("payload");
            if (!payload.isTextual()) return null; // a forgotten binding has no time to order it by
            JsonNode state = MAPPER.readTree(payload.asText());
            if (!state.hasNonNull("updatedAt")) return null;
            Instant at = Instant.parse(state.get("updatedAt").asText());
            boolean claude = TRANSPORT.equals(state.path("transport").asText());
            String session = state.path("sessionId").asText("");
            return new Binding(at, claude && session.matches("[A-Za-z0-9-]{1,128}") ? session : null);
        } catch (Exception malformed) {
            return null;
        }
    }

    private Path locate(String session) {
        Path projects = claudeConfig == null ? null : claudeConfig.resolve("projects");
        if (projects == null || !Files.isDirectory(projects)) return null;
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(projects, Files::isDirectory)) {
            for (Path dir : dirs) {
                Path candidate = dir.resolve(session + ".jsonl");
                if (Files.isRegularFile(candidate)) return candidate;
            }
        } catch (IOException unreadable) {
            return null;
        }
        return null;
    }

    /**
     * Which organization ran the session log when. Claude Code repeats the {@code session-owner}
     * line (no timestamp) on every resumed turn, but it keeps naming the login the session was
     * <em>created</em> on, even after a {@code /login} switched accounts; the organization a turn
     * really used is its {@code credential_org} attachment. So an owner line sets the organization
     * only until the log's first {@code credential_org}; from then on each {@code credential_org}
     * does. Owner lines still pair organizations with accounts. A segment starts at the first
     * timestamped line after its organization took effect.
     */
    static Owners owners(Path log) {
        long size = size(log);
        if (size < 0) return new Owners(List.of(), Map.of(), Miss.LOG_MISSING, null);
        Cached<Owners> cached = OWNERS.get(log);
        if (cached != null && cached.size() == size) return cached.value();
        List<Segment> segments = new ArrayList<>();
        Map<String, String> pairs = new HashMap<>();
        boolean credentialSeen = false;
        String org = null;
        boolean pending = false;
        Instant first = null;
        try (BufferedReader reader = Files.newBufferedReader(log, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (first == null) first = ClaudeOrgs.timestamp(line);
                boolean owner = line.contains("\"session-owner\"");
                if (owner || line.contains("\"credential_org\"")) {
                    String next = null;
                    try {
                        JsonNode node = MAPPER.readTree(line);
                        if (owner && "session-owner".equals(node.path("type").asText())) {
                            String named = node.path("organizationUuid").asText("");
                            String account = UsageAccounts.claude(named, node.path("accountUuid").asText(""));
                            if (account != null) {
                                String key = ClaudeOrgs.normalize(named);
                                pairs.merge(key, account, (kept, seen) -> kept.equals(seen) ? kept : "");
                                if (!credentialSeen) next = key;
                            }
                        } else {
                            JsonNode attachment = node.path("attachment");
                            String credential = attachment.path("organizationUuid").asText("");
                            if ("credential_org".equals(attachment.path("type").asText()) && !credential.isBlank()) {
                                credentialSeen = true;
                                next = ClaudeOrgs.normalize(credential);
                            }
                        }
                    } catch (Exception malformed) {
                        // Not a record this reads.
                    }
                    if (next != null && !next.equals(org)) {
                        org = next;
                        pending = true;
                    }
                }
                if (pending) {
                    Instant at = ClaudeOrgs.timestamp(line);
                    if (at != null) {
                        segments.add(new Segment(at, org));
                        pending = false;
                    }
                }
            }
        } catch (IOException | RuntimeException unreadable) {
            Owners failed = new Owners(List.of(), Map.of(), Miss.LOG_UNREADABLE, null);
            OWNERS.put(log, new Cached<>(size, failed));
            return failed;
        }
        Owners value = org == null ? new Owners(List.of(), Map.copyOf(pairs), Miss.NO_OWNER, first)
                // No timestamps at all: one segment, the organization the log ended on.
                : segments.isEmpty() ? new Owners(List.of(new Segment(null, org)), Map.copyOf(pairs), null, first)
                : new Owners(List.copyOf(segments), Map.copyOf(pairs), null, first);
        OWNERS.put(log, new Cached<>(size, value));
        return value;
    }

    private static long size(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.size(file) : -1;
        } catch (IOException unreadable) {
            return -1;
        }
    }
}
