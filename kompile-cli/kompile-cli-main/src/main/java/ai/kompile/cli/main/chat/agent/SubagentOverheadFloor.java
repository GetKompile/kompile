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

package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.chat.config.ChatConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The fixed startup overhead of a subagent route: what a fresh run pays on its first model
 * request before it does any work — the system prompt, tool schemas and (on the Claude Code
 * transport) Claude Code's own prompt. Kompile cannot see all of that up front, so it is
 * measured: every fresh run records its first request's usage per route.
 *
 * <p>The first request alone is not the cost of a run that does anything: its next request
 * (a tool step, or the report) re-reads that whole context. So the next fresh dispatch on the
 * route is refused when the projection (first request plus one re-read of its context)
 * reaches the line where the harness tells the run to finalize ({@link
 * SubagentBudget#WARN_FRACTION} of its token budget), or what is left of the session total.
 * Such a run would be told to stop before doing any work.</p>
 *
 * <p>The most recent measurement wins, so the floor tracks the route as it is now (a warm
 * prompt cache makes the first request cheaper). A route never measured is admitted; its
 * first run measures it, and the in-run limits stop it.</p>
 */
public final class SubagentOverheadFloor {

    /** One route's first-request usage. */
    public record Sample(long input, long output, long cacheRead, long cacheCreation, long measuredAtMillis) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private static volatile SubagentOverheadFloor shared;

    private final Path file;
    private final Map<String, Sample> samples = new ConcurrentHashMap<>();

    SubagentOverheadFloor(Path file) {
        this.file = file;
        load();
    }

    /**
     * The store under {@code ~/.kompile/cache}, shared by every runner in this JVM. It follows
     * the Kompile home: a different home (a test's temporary one) gets its own floors.
     */
    public static SubagentOverheadFloor shared() {
        Path file = KompileHome.homeDirectory().toPath().resolve("cache").resolve("subagent-overhead-floor.json");
        SubagentOverheadFloor store = shared;
        if (store == null || !file.equals(store.file)) {
            synchronized (SubagentOverheadFloor.class) {
                store = shared;
                if (store == null || !file.equals(store.file)) {
                    store = new SubagentOverheadFloor(file);
                    shared = store;
                }
            }
        }
        return store;
    }

    /** Provider, transport and model: what decides how large a run's startup context is. */
    public static String routeKey(ChatConfig config, String model) {
        String provider = config == null || config.getProvider() == null
                ? "" : config.getProvider().trim().toLowerCase(Locale.ROOT);
        // The agent runtime: claude-code, opencode, agy, or provider (Kompile's own loop).
        String transport = WorkerAgentsMd.runtime(config);
        return provider + "|" + transport + "|" + (model == null ? "" : model.trim());
    }

    static String describeRoute(String routeKey) {
        String[] parts = routeKey.split("\\|", -1);
        if (parts.length < 3) return routeKey;
        String route = parts[2].isEmpty() ? parts[0] : parts[0] + "/" + parts[2];
        return "provider".equals(parts[1]) ? route : route + " via " + parts[1];
    }

    public Sample lookup(String routeKey) {
        return routeKey == null ? null : samples.get(routeKey);
    }

    /** A fresh run's first request settled: that is the route's floor from now on. */
    public void record(String routeKey, long input, long output, long cacheRead, long cacheCreation) {
        if (routeKey == null || input + output + cacheRead + cacheCreation <= 0) return;
        samples.put(routeKey, new Sample(Math.max(0, input), Math.max(0, output), Math.max(0, cacheRead),
                Math.max(0, cacheCreation), System.currentTimeMillis()));
        persist();
    }

    /**
     * Why a fresh run on {@code routeKey} must not start under {@code budget}, or {@code null}
     * to admit it. The floor is weighed exactly as the budget weighs usage, against the
     * tighter of the run's token budget and what is left of the session's subagent total.
     * Resumes are never checked here: a resumed run may always finalize its report.
     */
    public String refusal(String routeKey, SubagentBudget budget) {
        Sample sample = lookup(routeKey);
        if (sample == null || budget == null) return null;
        double floor = budget.billedFor(sample.input(), sample.output(), sample.cacheRead(), sample.cacheCreation());
        // Its next request re-reads everything the first one sent, at the cache-read weight.
        long context = sample.input() + sample.cacheRead() + sample.cacheCreation();
        double reread = budget.billedFor(0, 0, context, 0);
        double projected = floor + reread;
        double threshold = Double.POSITIVE_INFINITY;
        String limit = null;
        if (budget.tokenBudget() > 0) {
            threshold = budget.tokenBudget() * SubagentBudget.WARN_FRACTION - budget.billedTokens();
            limit = "the " + Math.round(SubagentBudget.WARN_FRACTION * 100) + "% finalize line of its "
                    + tokens(budget.tokenBudget()) + " token budget";
        }
        SubagentSessionTally tally = budget.sessionTally();
        if (tally != null && tally.limit() > 0) {
            double left = Math.max(0, tally.limit() - tally.billed());
            if (left < threshold) {
                threshold = left;
                limit = "the " + tokens(left) + " left of this session's subagent total";
            }
        }
        if (limit == null || projected < threshold) return null;
        return "Refused before launch: on " + describeRoute(routeKey) + " a run's first request costs about "
                + tokens(floor) + " billed-equivalent tokens before doing any work (its startup context: system"
                + " prompt and tool schemas, measured on the last run on this route), and its next request"
                + " re-reads that context for about " + tokens(reread) + " more: " + tokens(projected)
                + ", at or past " + limit + ". It would be told to stop before doing anything. A dispatch can"
                + " only lower the budget; the user raises it with /subagent-config budget <tokens> (or"
                + " session-budget <tokens>), or pick a route with a smaller startup context.";
    }

    private static String tokens(double count) {
        return count >= 1000 ? String.format(Locale.ROOT, "%.1fk", count / 1000.0) : Long.toString(Math.round(count));
    }

    private void load() {
        if (file == null || Files.notExists(file)) return;
        try {
            JsonNode root = JSON.readTree(file.toFile());
            JsonNode routes = root == null ? null : root.path("routes");
            if (routes == null || !routes.isObject()) return;
            for (Iterator<Map.Entry<String, JsonNode>> it = routes.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> entry = it.next();
                JsonNode s = entry.getValue();
                samples.put(entry.getKey(), new Sample(s.path("input").asLong(0), s.path("output").asLong(0),
                        s.path("cacheRead").asLong(0), s.path("cacheCreation").asLong(0),
                        s.path("measuredAtMillis").asLong(0)));
            }
        } catch (IOException | RuntimeException unreadable) {
            System.err.println("Warning: subagent overhead floors unreadable (" + file + "): "
                    + unreadable.getMessage());
        }
    }

    private synchronized void persist() {
        if (file == null) return;
        try {
            Files.createDirectories(file.getParent());
            ObjectNode root = JSON.createObjectNode();
            ObjectNode routes = root.putObject("routes");
            samples.forEach((key, s) -> {
                ObjectNode node = routes.putObject(key);
                node.put("input", s.input());
                node.put("output", s.output());
                node.put("cacheRead", s.cacheRead());
                node.put("cacheCreation", s.cacheCreation());
                node.put("measuredAtMillis", s.measuredAtMillis());
            });
            Path temp = Files.createTempFile(file.getParent(), "subagent-overhead-", ".tmp");
            try {
                JSON.writeValue(temp.toFile(), root);
                try {
                    Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | RuntimeException unwritable) {
            // The floor still applies in this JVM; only cross-restart persistence is lost.
            System.err.println("Warning: subagent overhead floor not saved (" + file + "): "
                    + unwritable.getMessage());
        }
    }
}
