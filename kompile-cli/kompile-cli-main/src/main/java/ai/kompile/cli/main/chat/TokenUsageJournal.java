package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import ai.kompile.cli.main.usage.UsageOtlpExporter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Append-only, per-session journal of provider-reported token usage: one line per
 * {@link ChatSessionMetrics#recordTokenUsage} call, stamped with time, model and project,
 * so usage can be charted over time across every chat of a project. Session-owned
 * ({@code <conversations>/<sessionId>.token-usage.jsonl}) so retention archives it with
 * the transcript.
 *
 * <p>This is the vendor-agnostic per-request record: Kompile's own chats and subagents write
 * it, and so do outside agent harnesses whose telemetry Kompile receives (a Claude Code
 * session's OpenTelemetry {@code api_request} events) or imports (their session logs). Token
 * fields follow Anthropic's usage block: {@code input} EXCLUDES cache reads and writes. Every
 * entry is priced when written ({@link ModelPriceCatalog}); an unpriced route has no cost,
 * never $0.</p>
 */
public final class TokenUsageJournal {
    public static final String SUFFIX = ".token-usage.jsonl";
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    /**
     * {@code model} is null when the route never reported one (e.g. emulated passthrough agents).
     * A subagent's entries live in its own session's journal and carry {@code parentSessionId}
     * (the chat that launched it) and {@code activeMs}, the model-turn time since its previous
     * entry; both are absent (null / 0) for a top-level chat.
     */
    public record Entry(Instant at, String sessionId, String projectDirectory, String agent, String provider,
                        String model, long input, long output, long cacheRead, long cacheWrite,
                        String parentSessionId, long activeMs, Detail detail) {
        public Entry(Instant at, String sessionId, String projectDirectory, String agent, String provider,
                     String model, long input, long output, long cacheRead, long cacheWrite,
                     String parentSessionId, long activeMs) {
            this(at, sessionId, projectDirectory, agent, provider, model, input, output, cacheRead, cacheWrite,
                    parentSessionId, activeMs, null);
        }
        public Entry(Instant at, String sessionId, String projectDirectory, String agent, String provider,
                     String model, long input, long output, long cacheRead, long cacheWrite) {
            this(at, sessionId, projectDirectory, agent, provider, model, input, output, cacheRead, cacheWrite, null, 0);
        }
        public long total() { return input + output + cacheRead + cacheWrite; }
        public boolean judge() { return detail != null && detail.isJudge(); }
        public boolean subagent() { return parentSessionId != null && !parentSessionId.isBlank() && !judge(); }
        /** The request's cost in USD, or null when its route is unpriced. */
        public Double costUsd() {
            return detail == null || detail.cost() == null ? null : detail.cost().totalUsd();
        }
        public Entry withDetail(Detail next) {
            return new Entry(at, sessionId, projectDirectory, agent, provider, model, input, output, cacheRead,
                    cacheWrite, parentSessionId, activeMs, next);
        }
        public Entry withModel(String next) {
            return new Entry(at, sessionId, projectDirectory, agent, provider, next, input, output, cacheRead,
                    cacheWrite, parentSessionId, activeMs, detail);
        }
    }

    /**
     * What a bare token count cannot say. {@code cacheWrite5m}/{@code cacheWrite1h} are the parts
     * of {@code cacheWrite} whose cache lifetime the provider reported (the rest is priced at the
     * source's default lifetime). {@code source} names who recorded the request: {@code kompile}
     * (Kompile's own client), or {@code otel:<harness>} / {@code import:<harness>} for an outside
     * harness. {@code requestId} is the provider's request id when known (deduplicates telemetry
     * against imports). {@code vendorCostUsd} is the harness's own estimate, kept for comparison.
     * {@code turnAt} and {@code prompt} name the user message whose turn made the request: when
     * that message arrived (unique per turn, across restarts of the chat) and its first line,
     * clipped to {@value #PROMPT_PREVIEW_CHARS} characters. The preview stays in the local journal
     * only; the usage exporter does not send it. {@code account} is the opaque key of the vendor
     * account the request was charged to ({@code UsageAccounts}), null when unknown; quota
     * readings are matched with requests by it. {@code requestedModel} is the name the request asked
     * for when the provider said another model served it (an alias such as {@code opus} or
     * {@code default}; the entry's model is the served one), null otherwise. {@code planCharge} is
     * what the provider said paid for the request and how much it counted against a plan's limits
     * (OpenCode Go), null when it said nothing.
     */
    public record Detail(long cacheWrite5m, long cacheWrite1h, String source, String requestId, String agentId,
                         String querySource, Long durationMs, Double vendorCostUsd, ModelPriceCatalog.Cost cost,
                         Instant turnAt, String prompt, String account, String requestedModel, PlanCharge planCharge,
                         List<String> tools) {
        public static final String SOURCE_KOMPILE = "kompile";
        public static final String QUERY_SOURCE_JUDGE = "judge";
        public static final int PROMPT_PREVIEW_CHARS = 80;

        public Detail {
            tools = tools == null || tools.isEmpty() ? null
                    : tools.stream().filter(t -> t != null && !t.isBlank()).map(String::strip).toList();
            if (tools != null && tools.isEmpty()) tools = null;
        }

        /** True when this request was made by a supervisory judge/enforcer/direction lane. */
        public boolean isJudge() {
            return querySource != null
                    && (QUERY_SOURCE_JUDGE.equals(querySource)
                    || querySource.startsWith(QUERY_SOURCE_JUDGE + ":"));
        }

        public Detail(long cacheWrite5m, long cacheWrite1h, String source, String requestId, String agentId,
                      String querySource, Long durationMs, Double vendorCostUsd, ModelPriceCatalog.Cost cost,
                      Instant turnAt, String prompt, String account, String requestedModel, PlanCharge planCharge) {
            this(cacheWrite5m, cacheWrite1h, source, requestId, agentId, querySource, durationMs, vendorCostUsd,
                    cost, turnAt, prompt, account, requestedModel, planCharge, null);
        }

        public Detail(long cacheWrite5m, long cacheWrite1h, String source, String requestId, String agentId,
                      String querySource, Long durationMs, Double vendorCostUsd, ModelPriceCatalog.Cost cost,
                      Instant turnAt, String prompt, String account, String requestedModel) {
            this(cacheWrite5m, cacheWrite1h, source, requestId, agentId, querySource, durationMs, vendorCostUsd,
                    cost, turnAt, prompt, account, requestedModel, null, null);
        }

        public Detail(long cacheWrite5m, long cacheWrite1h, String source, String requestId, String agentId,
                      String querySource, Long durationMs, Double vendorCostUsd, ModelPriceCatalog.Cost cost,
                      Instant turnAt, String prompt, String account) {
            this(cacheWrite5m, cacheWrite1h, source, requestId, agentId, querySource, durationMs, vendorCostUsd,
                    cost, turnAt, prompt, account, null, null, null);
        }

        public Detail(long cacheWrite5m, long cacheWrite1h, String source, String requestId, String agentId,
                      String querySource, Long durationMs, Double vendorCostUsd, ModelPriceCatalog.Cost cost) {
            this(cacheWrite5m, cacheWrite1h, source, requestId, agentId, querySource, durationMs, vendorCostUsd,
                    cost, null, null, null, null, null, null);
        }

        public static Detail of(long cacheWrite5m, long cacheWrite1h, String source) {
            return new Detail(cacheWrite5m, cacheWrite1h, source, null, null, null, null, null, null);
        }

        public Detail withCost(ModelPriceCatalog.Cost next) {
            return new Detail(cacheWrite5m, cacheWrite1h, source, requestId, agentId, querySource, durationMs,
                    vendorCostUsd, next, turnAt, prompt, account, requestedModel, planCharge, tools);
        }

        public Detail withTurn(Instant at, String message) {
            return new Detail(cacheWrite5m, cacheWrite1h, source, requestId, agentId, querySource, durationMs,
                    vendorCostUsd, cost, at, at == null ? null : promptPreview(message), account, requestedModel,
                    planCharge, tools);
        }

        public Detail withAccount(String next) {
            return new Detail(cacheWrite5m, cacheWrite1h, source, requestId, agentId, querySource, durationMs,
                    vendorCostUsd, cost, turnAt, prompt, next == null || next.isBlank() ? null : next, requestedModel,
                    planCharge, tools);
        }

        /** The name the request asked for when another model served it; blank clears it. */
        public Detail withRequestedModel(String next) {
            return new Detail(cacheWrite5m, cacheWrite1h, source, requestId, agentId, querySource, durationMs,
                    vendorCostUsd, cost, turnAt, prompt, account, next == null || next.isBlank() ? null : next,
                    planCharge, tools);
        }

        public Detail withPlanCharge(PlanCharge next) {
            return new Detail(cacheWrite5m, cacheWrite1h, source, requestId, agentId, querySource, durationMs,
                    vendorCostUsd, cost, turnAt, prompt, account, requestedModel, next, tools);
        }

        /** Tool calls that immediately preceded this model request in the same turn. */
        public Detail withTools(List<String> next) {
            return new Detail(cacheWrite5m, cacheWrite1h, source, requestId, agentId, querySource, durationMs,
                    vendorCostUsd, cost, turnAt, prompt, account, requestedModel, planCharge, next);
        }

        /** The message's first non-blank line, whitespace collapsed, clipped with an ellipsis. */
        public static String promptPreview(String message) {
            if (message == null) return null;
            String line = message.lines().map(String::strip).filter(l -> !l.isEmpty()).findFirst().orElse("");
            line = line.replaceAll("\\s+", " ");
            return line.length() <= PROMPT_PREVIEW_CHARS ? line
                    : line.substring(0, PROMPT_PREVIEW_CHARS - 1) + "…";
        }
    }

    /**
     * Who the provider said paid for a request ({@code billingSource}: OpenCode's {@code go},
     * {@code go-plus}, ... for a plan, {@code balance}, {@code free}, {@code byok}) and what it counted
     * against the plan's limits, in dollars of the plan's monthly limit ({@code allowanceUsd}; null
     * when not reported).
     */
    public record PlanCharge(String billingSource, Double allowanceUsd) {
        /** Null when the provider reported neither. */
        public static PlanCharge of(String billingSource, Double allowanceUsd) {
            String source = billingSource == null || billingSource.isBlank() ? null : billingSource.strip();
            Double allowance = allowanceUsd != null && Double.isFinite(allowanceUsd) && allowanceUsd >= 0 ? allowanceUsd : null;
            return source == null && allowance == null ? null : new PlanCharge(source, allowance);
        }
    }

    /** Entries matching a project and window plus what the scan could not use. */
    public record Scan(List<Entry> entries, int sessionFiles, int unreadableFiles, int malformedLines) { }

    private TokenUsageJournal() { }

    public static Path pathFor(Path conversationsDir, String sessionId) {
        return conversationsDir.resolve(sessionId + SUFFIX);
    }

    public static void append(Path journal, Entry entry) throws IOException {
        append(journal, entry, ModelPriceCatalog.shared());
    }

    /** The per-session judge usage journal next to the parent chat transcript. */
    public static Path judgePathFor(Path conversationsDir, String parentSessionId) {
        return conversationsDir.resolve(parentSessionId + ".judge" + SUFFIX);
    }

    /** Append one entry, pricing it with {@code catalog} unless it already carries a cost. */
    public static void append(Path journal, Entry entry, ModelPriceCatalog catalog) throws IOException {
        Entry priced = priced(entry, catalog);
        Files.createDirectories(journal.toAbsolutePath().getParent());
        Files.writeString(journal, MAPPER.writeValueAsString(toJson(priced)) + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE);
        UsageOtlpExporter.offerShared(priced);
    }

    /**
     * {@code entry} with its cost filled in from {@code catalog} when its route is priced, else
     * from the charge the provider reported for it ({@code vendorCostUsd}), else left unpriced.
     */
    public static Entry priced(Entry entry, ModelPriceCatalog catalog) {
        Detail detail = entry.detail() != null ? entry.detail() : Detail.of(0, 0, Detail.SOURCE_KOMPILE);
        if (detail.cost() != null || catalog == null) return entry.withDetail(detail);
        long split = Math.max(0, detail.cacheWrite5m()) + Math.max(0, detail.cacheWrite1h());
        Optional<ModelPriceCatalog.Cost> cost = catalog.price(entry.provider(), entry.model(), detail.source(),
                entry.input(), entry.output(), entry.cacheRead(), detail.cacheWrite5m(), detail.cacheWrite1h(),
                Math.max(0, entry.cacheWrite() - split));
        Double reported = detail.vendorCostUsd();
        if (cost.isEmpty() && reported != null && Double.isFinite(reported) && reported >= 0) {
            cost = Optional.of(ModelPriceCatalog.Cost.reported(reported));
        }
        return entry.withDetail(cost.map(detail::withCost).orElse(detail));
    }

    static ObjectNode toJson(Entry entry) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("at", entry.at().toString());
        node.put("sessionId", entry.sessionId());
        if (entry.projectDirectory() != null) node.put("projectDirectory", entry.projectDirectory());
        if (entry.agent() != null) node.put("agent", entry.agent());
        if (entry.provider() != null) node.put("provider", entry.provider());
        if (entry.model() != null) node.put("model", entry.model());
        node.put("input", entry.input());
        node.put("output", entry.output());
        node.put("cacheRead", entry.cacheRead());
        node.put("cacheWrite", entry.cacheWrite());
        if (entry.parentSessionId() != null && !entry.parentSessionId().isBlank()) {
            node.put("parentSessionId", entry.parentSessionId());
        }
        if (entry.activeMs() > 0) node.put("activeMs", entry.activeMs());
        Detail d = entry.detail();
        if (d != null) {
            if (d.cacheWrite5m() > 0) node.put("cacheWrite5m", d.cacheWrite5m());
            if (d.cacheWrite1h() > 0) node.put("cacheWrite1h", d.cacheWrite1h());
            if (d.source() != null) node.put("source", d.source());
            if (d.requestId() != null) node.put("requestId", d.requestId());
            if (d.agentId() != null) node.put("agentId", d.agentId());
            if (d.querySource() != null) node.put("querySource", d.querySource());
            if (d.durationMs() != null) node.put("durationMs", d.durationMs());
            if (d.vendorCostUsd() != null) node.put("vendorCostUsd", d.vendorCostUsd());
            if (d.turnAt() != null) node.put("turnAt", d.turnAt().toString());
            if (d.prompt() != null) node.put("prompt", d.prompt());
            if (d.account() != null) node.put("account", d.account());
            if (d.requestedModel() != null) node.put("requestedModel", d.requestedModel());
            if (d.planCharge() != null) {
                if (d.planCharge().billingSource() != null) node.put("billingSource", d.planCharge().billingSource());
                if (d.planCharge().allowanceUsd() != null) node.put("planAllowanceUsd", d.planCharge().allowanceUsd());
            }
            if (d.tools() != null && !d.tools().isEmpty()) {
                var arr = node.putArray("tools");
                d.tools().forEach(arr::add);
            }
            ModelPriceCatalog.Cost c = d.cost();
            if (c != null) {
                ObjectNode cost = node.putObject("cost");
                cost.put("usd", c.totalUsd());
                cost.put("inputUsd", c.inputUsd());
                cost.put("cacheWriteUsd", c.cacheWriteUsd());
                cost.put("cacheReadUsd", c.cacheReadUsd());
                cost.put("outputUsd", c.outputUsd());
                cost.put("rule", c.rule());
                cost.put("priceVersion", c.priceVersion());
                if (c.ttlAssumed()) cost.put("ttlAssumed", true);
                if (c.longContext()) cost.put("longContext", true);
            }
        }
        return node;
    }

    /**
     * Reads every session journal for {@code projectDirectory} (every project when null) with
     * entries in {@code [from, to)}. Journals last modified before {@code from} cannot hold
     * matching entries and are skipped without being opened. A line written before costs were
     * journaled is priced as it is read, from the current table.
     */
    public static Scan read(Path conversationsDir, String projectDirectory, Instant from, Instant to) {
        return read(conversationsDir, projectDirectory, from, to, ModelPriceCatalog.shared());
    }

    public static Scan read(Path conversationsDir, String projectDirectory, Instant from, Instant to,
                            ModelPriceCatalog catalog) {
        List<Entry> entries = new ArrayList<>();
        int files = 0, unreadable = 0, malformed = 0;
        if (conversationsDir == null || !Files.isDirectory(conversationsDir, LinkOption.NOFOLLOW_LINKS)) {
            return new Scan(List.of(), 0, 0, 0);
        }
        String project = projectDirectory == null ? null : normalize(projectDirectory);
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(conversationsDir, "*" + SUFFIX)) {
            for (Path file : stream) {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                try {
                    if (Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(from)) continue;
                } catch (IOException e) {
                    unreadable++;
                    continue;
                }
                files++;
                try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.isBlank()) continue;
                        Entry entry = parse(line);
                        if (entry == null) { malformed++; continue; }
                        if (project != null && !project.equals(normalize(entry.projectDirectory()))) continue;
                        if (entry.at().isBefore(from) || !entry.at().isBefore(to)) continue;
                        entries.add(entry.costUsd() == null && catalog != null ? priced(entry, catalog) : entry);
                    }
                } catch (IOException e) {
                    unreadable++;
                }
            }
        } catch (IOException e) {
            unreadable++;
        }
        entries.sort(Comparator.comparing(Entry::at));
        return new Scan(List.copyOf(entries), files, unreadable, malformed);
    }

    static Entry parse(String line) {
        try {
            JsonNode node = MAPPER.readTree(line);
            if (!node.hasNonNull("at") || !node.hasNonNull("sessionId")) return null;
            return new Entry(Instant.parse(node.get("at").asText()), node.get("sessionId").asText(),
                    text(node, "projectDirectory"), text(node, "agent"), text(node, "provider"), text(node, "model"),
                    Math.max(0, node.path("input").asLong(0)), Math.max(0, node.path("output").asLong(0)),
                    Math.max(0, node.path("cacheRead").asLong(0)), Math.max(0, node.path("cacheWrite").asLong(0)),
                    text(node, "parentSessionId"), Math.max(0, node.path("activeMs").asLong(0)), detail(node));
        } catch (Exception e) {
            return null;
        }
    }

    /** Null for an entry written before details existed (it reads exactly as before). */
    private static Detail detail(JsonNode node) {
        JsonNode c = node.path("cost");
        ModelPriceCatalog.Cost cost = c.isObject() && c.has("usd")
                ? new ModelPriceCatalog.Cost(c.path("usd").asDouble(), c.path("inputUsd").asDouble(),
                        c.path("cacheWriteUsd").asDouble(), c.path("cacheReadUsd").asDouble(),
                        c.path("outputUsd").asDouble(), text(c, "rule"), text(c, "priceVersion"),
                        c.path("ttlAssumed").asBoolean(false), c.path("longContext").asBoolean(false))
                : null;
        boolean any = cost != null || node.has("source") || node.has("cacheWrite5m") || node.has("cacheWrite1h")
                || node.has("requestId") || node.has("turnAt") || node.has("account") || node.has("requestedModel")
                || node.has("billingSource") || node.has("planAllowanceUsd") || node.has("tools");
        if (!any) return null;
        Instant turnAt = null;
        if (node.hasNonNull("turnAt")) {
            try {
                turnAt = Instant.parse(node.get("turnAt").asText());
            } catch (RuntimeException malformed) {
                // A hand-edited turn stamp leaves the request outside any turn; the rest still reads.
            }
        }
        List<String> tools = null;
        if (node.has("tools") && node.get("tools").isArray()) {
            List<String> parsedTools = new ArrayList<>();
            node.get("tools").forEach(t -> {
                if (t != null && t.isTextual() && !t.asText().isBlank()) parsedTools.add(t.asText().strip());
            });
            if (!parsedTools.isEmpty()) tools = List.copyOf(parsedTools);
        }
        return new Detail(Math.max(0, node.path("cacheWrite5m").asLong(0)), Math.max(0, node.path("cacheWrite1h").asLong(0)),
                text(node, "source"), text(node, "requestId"), text(node, "agentId"), text(node, "querySource"),
                node.hasNonNull("durationMs") ? node.get("durationMs").asLong() : null,
                node.hasNonNull("vendorCostUsd") ? node.get("vendorCostUsd").asDouble() : null, cost,
                turnAt, text(node, "prompt"), text(node, "account"), text(node, "requestedModel"),
                PlanCharge.of(text(node, "billingSource"),
                        node.hasNonNull("planAllowanceUsd") ? node.get("planAllowanceUsd").asDouble() : null),
                tools);
    }

    private static String text(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asText() : null;
    }

    /** Whether {@code entry} belongs to {@code projectDirectory} (every project when null), as {@link #read} decides. */
    public static boolean inProject(Entry entry, String projectDirectory) {
        return projectDirectory == null || normalize(projectDirectory).equals(normalize(entry.projectDirectory()));
    }

    static String normalize(String directory) {
        if (directory == null || directory.isBlank()) return "";
        try {
            return Path.of(directory).toAbsolutePath().normalize().toString();
        } catch (RuntimeException e) {
            return directory.strip();
        }
    }
}
