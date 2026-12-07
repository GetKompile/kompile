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

package ai.kompile.core.llm;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Lookup of model names to context window sizes (in tokens) and capability flags (vision support),
 * used to auto-detect the appropriate context window and model capabilities when the user hasn't
 * explicitly configured them.
 *
 * <p><b>Dynamic-first.</b> Every lookup consults {@link CliModelCatalog} first — the real per-model
 * metadata read live from the CLI agents' own models.dev catalogs on disk (context window, output
 * ceiling, vision, cost). The static {@link #MODEL_SPECS} table below is only a <em>last-resort
 * fallback</em> for environments where no CLI catalog file is present (offline/library boots). New
 * models, refreshed limits, and provider changes are therefore picked up automatically with no code
 * change — nothing here needs editing when a CLI ships a new model.</p>
 *
 * <p>Lives in app-core so it is reachable by every module that needs real model limits — both the
 * CLI chat layer and the crawl graph-extraction batch budgeter (which sizes per-call input from a
 * model's true context window and output ceiling, i.e. the extraction scheduler).</p>
 */
public final class ModelContextWindows {

    /** Default context window when model is unknown. */
    public static final int DEFAULT_CONTEXT_WINDOW = 128_000;

    /** Default max output tokens when model is unknown. */
    public static final int DEFAULT_MAX_OUTPUT_TOKENS = 8_192;

    private record ModelSpec(int contextWindow, int maxOutputTokens, boolean supportsVision) {}

    private static final Map<String, ModelSpec> MODEL_SPECS = Map.ofEntries(
            // Anthropic — all Claude 3+ models support vision
            entry("claude-opus-4", 200_000, 32_000, true),
            entry("claude-sonnet-4", 200_000, 16_000, true),
            entry("claude-haiku-4", 200_000, 8_192, true),
            entry("claude-3.5-sonnet", 200_000, 8_192, true),
            entry("claude-3.5-haiku", 200_000, 8_192, true),
            entry("claude-3-opus", 200_000, 4_096, true),
            entry("claude-3-sonnet", 200_000, 4_096, true),
            entry("claude-3-haiku", 200_000, 4_096, true),

            // OpenAI — GPT-4o/4.1/4-turbo and o-series support vision
            entry("gpt-4o", 128_000, 16_384, true),
            entry("gpt-4o-mini", 128_000, 16_384, true),
            entry("gpt-4.1", 1_047_576, 32_768, true),
            entry("gpt-4.1-mini", 1_047_576, 16_384, true),
            entry("gpt-4.1-nano", 1_047_576, 16_384, true),
            entry("gpt-4-turbo", 128_000, 4_096, true),
            entry("gpt-4", 8_192, 4_096, false),
            entry("gpt-3.5-turbo", 16_385, 4_096, false),
            // Current GPT-6/GPT-5 family — metadata documented by OpenAI and observed from
            // provider catalogs. Provider-specific OpenCode limits are resolved live by the CLI
            // resume path; these entries cover bare Codex/OpenAI model IDs.
            entry("gpt-6-astra", 1_050_000, 128_000, true),
            entry("gpt-5.6", 1_050_000, 128_000, true),
            entry("gpt-5.5", 1_050_000, 128_000, true),
            entry("gpt-5.4", 400_000, 128_000, true),
            entry("gpt-5.3", 400_000, 128_000, true),
            entry("gpt-5.2", 400_000, 128_000, true),
            entry("gpt-5.1", 400_000, 128_000, true),
            entry("gpt-5-codex", 400_000, 128_000, true),
            entry("gpt-5", 400_000, 128_000, true),
            entry("o4-mini", 200_000, 100_000, true),
            entry("o3", 200_000, 100_000, true),
            entry("o3-mini", 200_000, 65_536, false),
            entry("o1", 200_000, 100_000, true),
            entry("o1-mini", 128_000, 65_536, false),

            // Google Gemini — all models support vision
            entry("gemini-2.5-pro", 1_048_576, 65_536, true),
            entry("gemini-2.5-flash", 1_048_576, 65_536, true),
            entry("gemini-2.0-flash", 1_048_576, 8_192, true),
            entry("gemini-1.5-pro", 2_097_152, 8_192, true),
            entry("gemini-1.5-flash", 1_048_576, 8_192, true),

            // DeepSeek — text only
            entry("deepseek-chat", 64_000, 8_192, false),
            entry("deepseek-coder", 64_000, 8_192, false),
            entry("deepseek-reasoner", 64_000, 8_192, false),
            // DeepSeek V4 family. Provider-specific OpenCode limits are resolved live by the
            // CLI resume path; these are fallback values for bare model IDs or unavailable live
            // metadata. DeepSeek V4 flash variants expose a ~1M-token context window; do not
            // down-budget the preferred free alias to the generic remote default.
            entry("deepseek-v4-flash-free", 1_000_000, 384_000, false),
            entry("deepseek-v4-flash", 1_000_000, 384_000, false),
            entry("deepseek-v4-pro", 1_000_000, 384_000, false),
            // Prefix catch-all for any other deepseek-v4-* variant.
            entry("deepseek-v4", 1_000_000, 384_000, false),

            // Groq (hosted models) — text only
            entry("llama-3.3-70b-versatile", 128_000, 32_768, false),
            entry("mixtral-8x7b-32768", 32_768, 4_096, false),
            entry("llama-3.1-8b-instant", 131_072, 8_192, false),

            // Common local models — text only. LFM 2.5 is shipped with a 4k KV cache in
            // the CUDA test harness; keep its fallback capability aligned with that runtime
            // instead of treating an unknown local model as a 128k remote model.
            entry("lfm2.5-1.2b-instruct", 4_096, 1_536, false),
            entry("lfm2.5", 4_096, 1_536, false),
            // Common Ollama models — text only
            entry("llama3.3", 128_000, 4_096, false),
            entry("llama3.1", 128_000, 4_096, false),
            entry("llama3", 8_192, 4_096, false),
            entry("qwen2.5-coder", 131_072, 8_192, false),
            entry("codellama", 16_384, 4_096, false),
            entry("deepseek-coder-v2", 128_000, 8_192, false),
            entry("mistral", 32_768, 4_096, false),
            entry("mixtral", 32_768, 4_096, false),
            entry("phi3", 128_000, 4_096, false),
            entry("gemma2", 8_192, 4_096, false),
            entry("command-r-plus", 128_000, 4_096, false)
    );

    private ModelContextWindows() {}

    /**
     * Look up the context window size for a model. Performs prefix matching
     * so that versioned model IDs (e.g. "claude-sonnet-4-20250514") match
     * the base entry ("claude-sonnet-4").
     *
     * @return context window in tokens, or {@link #DEFAULT_CONTEXT_WINDOW} if unknown
     */
    public static int getContextWindow(String model) {
        if (model == null || model.isBlank()) return DEFAULT_CONTEXT_WINDOW;
        // DYNAMIC first: real per-model metadata from the CLI's on-disk models.dev catalog.
        Optional<Integer> dynamic = CliModelCatalog.contextWindow(model);
        if (dynamic.isPresent()) return dynamic.get();
        ModelSpec spec = resolve(model);
        return spec != null ? spec.contextWindow : DEFAULT_CONTEXT_WINDOW;
    }

    /** Provider-scoped metadata first, then static specs without any unqualified catalog retry. */
    public static int getContextWindow(String provider, String model) {
        Optional<Integer> dynamic = lookupProviderMetadata(provider, model)
                .map(CliModelCatalog.ModelSpec::contextWindow).filter(v -> v > 0);
        if (dynamic.isPresent()) return dynamic.get();
        ModelSpec spec = resolve(model);
        return spec != null ? spec.contextWindow : DEFAULT_CONTEXT_WINDOW;
    }

    /**
     * Look up the max output tokens for a model.
     *
     * @return max output tokens, or {@link #DEFAULT_MAX_OUTPUT_TOKENS} if unknown
     */
    public static int getMaxOutputTokens(String model) {
        if (model == null || model.isBlank()) return DEFAULT_MAX_OUTPUT_TOKENS;
        // DYNAMIC first: real per-model metadata from the CLI's on-disk models.dev catalog.
        Optional<Integer> dynamic = CliModelCatalog.maxOutputTokens(model);
        if (dynamic.isPresent()) return dynamic.get();
        ModelSpec spec = resolve(model);
        return spec != null ? spec.maxOutputTokens : DEFAULT_MAX_OUTPUT_TOKENS;
    }

    /** Provider-scoped output ceiling with the same static-only fallback as the context window. */
    public static int getMaxOutputTokens(String provider, String model) {
        Optional<Integer> dynamic = lookupProviderMetadata(provider, model)
                .map(CliModelCatalog.ModelSpec::maxOutputTokens).filter(v -> v > 0);
        if (dynamic.isPresent()) return dynamic.get();
        ModelSpec spec = resolve(model);
        return spec != null ? spec.maxOutputTokens : DEFAULT_MAX_OUTPUT_TOKENS;
    }

    /** True if {@code model} is a known model (in the live CLI catalog or the static fallback table). */
    public static boolean isKnown(String model) {
        if (model == null || model.isBlank()) return false;
        return CliModelCatalog.lookup(model).isPresent() || resolve(model) != null;
    }

    /** Known in the selected provider's metadata or the static fallback, not another catalog. */
    public static boolean isKnown(String provider, String model) {
        return lookupProviderMetadata(provider, model).isPresent() || resolve(model) != null;
    }

    private static Optional<CliModelCatalog.ModelSpec> lookupProviderMetadata(String provider, String model) {
        if (provider == null || provider.isBlank()) return CliModelCatalog.lookup(model);
        Optional<CliModelCatalog.ModelSpec> exact = CliModelCatalog.lookup(provider, model);
        if (exact.isPresent()) return exact;
        // Only known native provider aliases may consult their actual upstream provider. Keep
        // dedicated native metadata ahead of upstream defaults, and never guess from a model id.
        List<String> aliases = switch (provider.trim().toLowerCase(Locale.ROOT)) {
            case "openai-codex" -> List.of("codex", "openai");
            case "codex" -> List.of("openai-codex", "openai");
            case "claude" -> List.of("anthropic");
            case "gemini" -> List.of("google");
            case "gemini-code-assist", "agy" -> List.of("gemini", "google");
            default -> List.of();
        };
        for (String alias : aliases) {
            Optional<CliModelCatalog.ModelSpec> spec = CliModelCatalog.lookup(alias, model);
            if (spec.isPresent()) return spec;
        }
        return Optional.empty();
    }

    /**
     * Check if a model supports vision (image) inputs.
     * Performs the same prefix matching and OpenRouter prefix stripping
     * as the context window lookup.
     *
     * @return true if the model supports vision inputs, false if text-only or unknown
     */
    public static boolean supportsVision(String model) {
        if (model == null || model.isBlank()) return false;
        // DYNAMIC first: real per-model metadata from the CLI's on-disk models.dev catalog.
        Optional<Boolean> dynamic = CliModelCatalog.supportsVision(model);
        if (dynamic.isPresent()) return dynamic.get();
        ModelSpec spec = resolve(model);
        return spec != null && spec.supportsVision;
    }

    /**
     * Provider-scoped vision lookup: the provider's models.dev metadata wins, then
     * known native provider aliases, then the static fallback table. Unknown models
     * return empty rather than a guess, so callers can warn without blocking.
     */
    public static Optional<Boolean> supportsVision(String provider, String model) {
        if (model == null || model.isBlank()) return Optional.empty();
        Optional<Boolean> dynamic = lookupProviderMetadata(provider, model)
                .map(CliModelCatalog.ModelSpec::supportsVision);
        if (dynamic.isPresent()) return dynamic;
        ModelSpec spec = resolve(model);
        return spec != null ? Optional.of(spec.supportsVision) : Optional.empty();
    }

    /**
     * Resolve a model name to its spec.
     * Tries exact match first, then prefix matching for versioned model IDs.
     * Also strips OpenRouter-style provider prefixes (e.g. "anthropic/claude-sonnet-4").
     */
    private static ModelSpec resolve(String model) {
        if (model == null || model.isBlank()) return null;
        String normalized = model.toLowerCase(Locale.ROOT).trim();

        // Strip OpenRouter-style provider prefix
        int slash = normalized.indexOf('/');
        if (slash >= 0) {
            normalized = normalized.substring(slash + 1);
        }

        // Exact match
        if (MODEL_SPECS.containsKey(normalized)) {
            return MODEL_SPECS.get(normalized);
        }

        // Strip Ollama tag suffixes (e.g. "qwen2.5-coder:32b" -> "qwen2.5-coder")
        int colon = normalized.indexOf(':');
        if (colon >= 0) {
            String base = normalized.substring(0, colon);
            if (MODEL_SPECS.containsKey(base)) {
                return MODEL_SPECS.get(base);
            }
        }

        // Prefix match: "claude-sonnet-4-20250514" matches "claude-sonnet-4"
        // Use longest matching prefix to avoid "gpt-4" matching instead of "gpt-4o"
        String bestKey = null;
        for (String key : MODEL_SPECS.keySet()) {
            if (normalized.startsWith(key)) {
                if (bestKey == null || key.length() > bestKey.length()) {
                    bestKey = key;
                }
            }
        }
        return bestKey != null ? MODEL_SPECS.get(bestKey) : null;
    }

    private static Map.Entry<String, ModelSpec> entry(String model, int contextWindow, int maxOutput, boolean supportsVision) {
        return Map.entry(model, new ModelSpec(contextWindow, maxOutput, supportsVision));
    }
}
