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
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-request usage of a Claude Code child, so its subagent budget is charged after every
 * API request instead of once from the closing {@code result} event — by which point a fast
 * run has already finished and the limit can no longer stop anything.
 *
 * <p>Claude Code emits one {@code assistant} aggregate per content block, each repeating its
 * request's usage as known when the block ended (usually the request-start counts). Requests
 * are told apart by {@code message.id} and their counts max-merged, never summed. The closing
 * {@code result} usage covers only the turn's main-loop requests, so {@link #onResult} charges
 * just what the main-loop aggregates missed — mostly the final output count. A subagent's
 * aggregates (those carrying {@code parent_tool_use_id}) are charged too: they cost the same.</p>
 *
 * <p>Single-threaded: the runner feeds it from its one stdout parse thread.</p>
 */
final class ClaudeRequestUsageMeter {

    /** Counters to charge; {@code contextTokens} is the request's full input size, or -1. */
    record Charge(long input, long output, long cacheRead, long cacheCreation, long contextTokens) {
        static final Charge NONE = new Charge(0, 0, 0, 0, -1);

        boolean isEmpty() {
            return input == 0 && output == 0 && cacheRead == 0 && cacheCreation == 0;
        }
    }

    private static final int INPUT = 0;
    private static final int OUTPUT = 1;
    private static final int READ = 2;
    private static final int CREATION = 3;
    private static final int MAX_REQUESTS = 1024;

    private final ObjectMapper mapper = new ObjectMapper();
    /** Highest counts seen per request id (bounded; old requests never reappear). */
    private final Map<String, long[]> requests = new LinkedHashMap<>(64, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, long[]> eldest) {
            return size() > MAX_REQUESTS;
        }
    };
    /** Main-loop counts charged since the last result (what that result's usage already covers). */
    private final long[] mainCharged = new long[4];

    /** A raw stdout line; returns the newly known usage of the request it reports, if any. */
    Charge onLine(String line) {
        if (line == null || !line.contains("\"usage\"")) return Charge.NONE;
        JsonNode node;
        try {
            node = mapper.readTree(line);
        } catch (Exception notJson) {
            return Charge.NONE;
        }
        if (node == null || !"assistant".equals(node.path("type").asText())) return Charge.NONE;
        JsonNode message = node.path("message");
        JsonNode usage = message.path("usage");
        String id = message.path("id").asText("");
        // Without an id the aggregates cannot be told apart; the result settles that usage.
        if (!usage.isObject() || id.isBlank()) return Charge.NONE;

        long[] now = {
                Math.max(0, usage.path("input_tokens").asLong(0)),
                Math.max(0, usage.path("output_tokens").asLong(0)),
                Math.max(0, usage.path("cache_read_input_tokens").asLong(0)),
                Math.max(0, usage.path("cache_creation_input_tokens").asLong(0))};
        long[] seen = requests.computeIfAbsent(id, ignored -> new long[4]);
        long[] delta = new long[4];
        for (int i = 0; i < 4; i++) {
            delta[i] = Math.max(0, now[i] - seen[i]);
            seen[i] = Math.max(seen[i], now[i]);
        }
        JsonNode parent = node.path("parent_tool_use_id");
        boolean mainThread = !parent.isTextual() || parent.asText().isBlank();
        if (mainThread) {
            for (int i = 0; i < 4; i++) mainCharged[i] += delta[i];
        }
        // The API's input_tokens excludes cache reads and writes; the three add up to the request.
        long context = mainThread ? now[INPUT] + now[READ] + now[CREATION] : -1;
        return new Charge(delta[INPUT], delta[OUTPUT], delta[READ], delta[CREATION], context);
    }

    /** The turn's closing {@code result} usage; returns only what the aggregates did not already charge. */
    Charge onResult(long input, long output, long cacheRead, long cacheCreation) {
        Charge remainder = new Charge(
                Math.max(0, input - mainCharged[INPUT]),
                Math.max(0, output - mainCharged[OUTPUT]),
                Math.max(0, cacheRead - mainCharged[READ]),
                Math.max(0, cacheCreation - mainCharged[CREATION]),
                -1);
        Arrays.fill(mainCharged, 0);
        return remainder;
    }
}
