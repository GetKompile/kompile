/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.subprocess.posttrain;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Composite multi-criterion rubrics, step-level reward attribution (discounted returns),
 * anti-reward-hacking penalties (overlong / repetition), and LLM-as-a-Judge grading for RLEs.
 */
public final class RlRubrics {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private static final Pattern JSON_OBJ = Pattern.compile("\\{[\\s\\S]*?\\}");

    private RlRubrics() {
    }

    public record Criterion(
            String name,
            String type,
            double weight,
            String pattern,
            String command,
            List<String> requiredKeys,
            String judgeUrl,
            String judgeModel,
            String judgePrompt,
            String apiKeyEnv,
            int maxTokensSoftLimit) {
    }

    public record RubricResult(
            double totalScore,
            boolean passed,
            Map<String, Double> criterionScores,
            String detail) {
    }

    /**
     * Parses a rubric criterion list from a generic JSON-deserialized config map.
     */
    @SuppressWarnings("unchecked")
    public static List<Criterion> parseCriteria(Object rawCriteria) {
        List<Criterion> out = new ArrayList<>();
        if (!(rawCriteria instanceof List<?> list)) {
            return out;
        }
        int idx = 0;
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) continue;
            idx++;
            String type = str(m.get("type"), "AUTO").toUpperCase(Locale.ROOT).replace('-', '_');
            String name = str(m.get("name"), type.toLowerCase(Locale.ROOT) + "_" + idx);
            double weight = dbl(m.get("weight"), 1.0);
            String pattern = str(m.get("pattern"), null);
            String command = str(m.get("command"), null);
            List<String> reqKeys = new ArrayList<>();
            if (m.get("requiredKeys") instanceof List<?> rk) {
                for (Object k : rk) {
                    if (k != null && !k.toString().isBlank()) reqKeys.add(k.toString().trim());
                }
            }
            String judgeUrl = str(m.get("judgeUrl"), null);
            String judgeModel = str(m.get("judgeModel"), "gpt-4o-mini");
            String judgePrompt = str(m.get("judgePrompt"), null);
            String apiKeyEnv = str(m.get("apiKeyEnv"), "OPENAI_API_KEY");
            int softLimit = integer(m.get("maxTokensSoftLimit"), 0);
            out.add(new Criterion(name, type, weight, pattern, command, List.copyOf(reqKeys),
                    judgeUrl, judgeModel, judgePrompt, apiKeyEnv, softLimit));
        }
        return out;
    }

    /**
     * Evaluates a composite rubric over a trajectory's final completion (and optional sandbox state).
     * If {@code criteria} is empty, falls back to {@link PostTrainVerifiers#verify}.
     */
    public static RubricResult evaluate(List<Criterion> criteria,
                                        PostTrainData.RlvrExample task,
                                        String finalCompletion,
                                        String fullTranscript,
                                        RlSandbox sandbox,
                                        int generatedTokenCount,
                                        double passThreshold) {
        if (criteria == null || criteria.isEmpty()) {
            PostTrainVerifiers.VerificationResult vr = PostTrainVerifiers.verify(task, finalCompletion);
            Map<String, Double> scores = new LinkedHashMap<>();
            scores.put(vr.verifierUsed().toLowerCase(Locale.ROOT), vr.score());
            return new RubricResult(vr.score(), vr.passed(), scores, vr.detail());
        }

        Map<String, Double> breakdown = new LinkedHashMap<>();
        List<String> details = new ArrayList<>();
        double weightedPosSum = 0.0;
        double posWeightTotal = 0.0;
        double penaltySum = 0.0;

        for (Criterion c : criteria) {
            double score = evaluateCriterion(c, task, finalCompletion, fullTranscript, sandbox, generatedTokenCount, details);
            breakdown.put(c.name(), score);
            if (c.weight() >= 0.0) {
                weightedPosSum += c.weight() * score;
                posWeightTotal += c.weight();
            } else {
                // Negative weight represents a penalty criterion (score in [0, 1] scaled by |weight|)
                penaltySum += Math.abs(c.weight()) * score;
            }
        }

        double baseScore = posWeightTotal > 1e-9 ? (weightedPosSum / posWeightTotal) : 0.0;
        double total = Math.max(0.0, Math.min(1.0, baseScore - penaltySum));
        double threshold = passThreshold > 0.0 ? passThreshold : 0.5;
        return new RubricResult(total, total >= threshold, breakdown, String.join("; ", details));
    }

    /**
     * Computes discounted per-turn returns {@code G_t = r_t + gamma * G_{t+1}} so step-level
     * environment rewards propagate back across multi-turn trajectories.
     */
    public static double[] computeDiscountedReturns(double[] turnRewards, double gamma) {
        int n = turnRewards != null ? turnRewards.length : 0;
        double[] returns = new double[n];
        double g = Math.max(0.0, Math.min(1.0, gamma));
        double running = 0.0;
        for (int i = n - 1; i >= 0; i--) {
            running = turnRewards[i] + g * running;
            returns[i] = running;
        }
        return returns;
    }

    private static double evaluateCriterion(Criterion c,
                                            PostTrainData.RlvrExample task,
                                            String finalCompletion,
                                            String fullTranscript,
                                            RlSandbox sandbox,
                                            int generatedTokenCount,
                                            List<String> details) {
        String type = c.type();
        switch (type) {
            case "MATH", "EXACT", "CONTAINS", "REGEX", "JSON", "TOOL_CALL", "AUTO" -> {
                PostTrainData.RlvrExample subTask = new PostTrainData.RlvrExample(
                        task.promptText(),
                        task.formattedPrompt(),
                        task.promptTokenIds(),
                        task.expected(),
                        type,
                        c.pattern() != null ? c.pattern() : task.verifierPattern(),
                        c.command() != null ? c.command() : task.verifierCommand(),
                        !c.requiredKeys().isEmpty() ? c.requiredKeys() : task.requiredJsonKeys());
                PostTrainVerifiers.VerificationResult vr = PostTrainVerifiers.verify(subTask, finalCompletion);
                details.add(c.name() + "=" + String.format(Locale.ROOT, "%.2f", vr.score()));
                return vr.score();
            }
            case "COMMAND", "SANDBOX_COMMAND" -> {
                String cmd = c.command() != null && !c.command().isBlank() ? c.command() : task.verifierCommand();
                if (cmd == null || cmd.isBlank()) {
                    details.add(c.name() + "=0.00(no command)");
                    return 0.0;
                }
                if (sandbox != null) {
                    Map<String, String> env = new LinkedHashMap<>();
                    env.put("KOMPILE_PROMPT", task.promptText() != null ? task.promptText() : "");
                    env.put("KOMPILE_EXPECTED", task.expected() != null ? task.expected() : "");
                    env.put("KOMPILE_COMPLETION", finalCompletion != null ? finalCompletion : "");
                    RlSandbox.ExecResult r = sandbox.execShell(cmd, env, finalCompletion);
                    double s = (!r.timedOut() && r.exitCode() == 0) ? 1.0 : 0.0;
                    details.add(c.name() + "=" + String.format(Locale.ROOT, "%.2f(exit=%d)", s, r.exitCode()));
                    return s;
                }
                PostTrainVerifiers.VerificationResult vr = PostTrainVerifiers.verifyCommand(
                        finalCompletion, cmd, task.promptText(), task.expected());
                details.add(c.name() + "=" + String.format(Locale.ROOT, "%.2f", vr.score()));
                return vr.score();
            }
            case "FORMAT" -> {
                String text = finalCompletion != null ? finalCompletion.trim() : "";
                if (text.isEmpty()) return 0.0;
                if (c.pattern() != null && !c.pattern().isBlank()) {
                    double s = Pattern.compile(c.pattern(), Pattern.DOTALL).matcher(text).find() ? 1.0 : 0.0;
                    details.add(c.name() + "=" + String.format(Locale.ROOT, "%.2f", s));
                    return s;
                }
                boolean hasThink = text.contains("<think>") && text.contains("</think>");
                boolean hasTool = text.contains("<tool_call>") && text.contains("</tool_call>");
                double s = (hasThink || hasTool) ? 1.0 : (text.length() >= 8 ? 0.5 : 0.2);
                details.add(c.name() + "=" + String.format(Locale.ROOT, "%.2f", s));
                return s;
            }
            case "NO_REPEAT", "ANTI_LOOP" -> {
                double rep = computeRepetitionPenalty(finalCompletion);
                double score = c.weight() < 0 ? rep : (1.0 - rep);
                details.add(c.name() + "=" + String.format(Locale.ROOT, "%.2f", score));
                return score;
            }
            case "OVERLONG", "LENGTH_PENALTY" -> {
                int softLimit = c.maxTokensSoftLimit() > 0 ? c.maxTokensSoftLimit() : 256;
                double excess = generatedTokenCount <= softLimit
                        ? 0.0
                        : Math.min(1.0, (double) (generatedTokenCount - softLimit) / Math.max(1.0, softLimit));
                double score = c.weight() < 0 ? excess : (1.0 - excess);
                details.add(c.name() + "=" + String.format(Locale.ROOT, "%.2f", score));
                return score;
            }
            case "LLM_JUDGE" -> {
                double s = scoreWithLlmJudge(c, task, finalCompletion, fullTranscript, details);
                return s;
            }
            default -> {
                PostTrainVerifiers.VerificationResult vr = PostTrainVerifiers.verify(task, finalCompletion);
                details.add(c.name() + "=" + String.format(Locale.ROOT, "%.2f", vr.score()));
                return vr.score();
            }
        }
    }

    /**
     * Scores a trajectory via an OpenAI-compatible chat-completions judge endpoint
     * (works with Kompile serving, Ollama, vLLM, OpenAI, Anthropic-compatible gateways).
     */
    private static double scoreWithLlmJudge(Criterion c,
                                            PostTrainData.RlvrExample task,
                                            String finalCompletion,
                                            String fullTranscript,
                                            List<String> details) {
        if (c.judgeUrl() == null || c.judgeUrl().isBlank()) {
            details.add(c.name() + "=0.00(missing judgeUrl)");
            return 0.0;
        }
        try {
            String endpoint = c.judgeUrl().trim();
            if (!endpoint.endsWith("/chat/completions") && !endpoint.endsWith("/completions")) {
                endpoint = endpoint.endsWith("/") ? endpoint + "v1/chat/completions" : endpoint + "/v1/chat/completions";
            }
            String rubricInstructions = c.judgePrompt() != null && !c.judgePrompt().isBlank()
                    ? c.judgePrompt()
                    : "Grade the assistant response from 0.0 to 1.0 for correctness, completeness, and adherence to instructions. "
                      + "Reply ONLY with JSON: {\"score\": <0.0..1.0>, \"passed\": <true|false>, \"reason\": \"...\"}.";

            String userMsg = "TASK PROMPT:\n" + safe(task.promptText())
                    + (task.expected() != null && !task.expected().isBlank() ? "\n\nREFERENCE ANSWER:\n" + task.expected() : "")
                    + "\n\nTRAJECTORY / RESPONSE:\n"
                    + safe(fullTranscript != null && !fullTranscript.isBlank() ? fullTranscript : finalCompletion);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", c.judgeModel() != null && !c.judgeModel().isBlank() ? c.judgeModel() : "gpt-4o-mini");
            body.put("temperature", 0.0);
            body.put("max_tokens", 160);
            body.put("messages", List.of(
                    Map.of("role", "system", "content", rubricInstructions),
                    Map.of("role", "user", "content", userMsg)));

            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(25))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)));
            if (c.apiKeyEnv() != null && !c.apiKeyEnv().isBlank()) {
                String apiKey = System.getenv(c.apiKeyEnv());
                if (apiKey != null && !apiKey.isBlank()) {
                    req.header("Authorization", "Bearer " + apiKey);
                }
            }

            HttpResponse<String> resp = HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                details.add(c.name() + "=0.00(judge HTTP " + resp.statusCode() + ")");
                return 0.0;
            }
            JsonNode root = MAPPER.readTree(resp.body());
            String content = root.path("choices").path(0).path("message").path("content").asText("");
            if (content.isBlank() && root.has("score")) {
                double s = clamp01(root.path("score").asDouble(0.0));
                details.add(c.name() + "=" + String.format(Locale.ROOT, "%.2f", s));
                return s;
            }
            Matcher m = JSON_OBJ.matcher(content);
            if (m.find()) {
                JsonNode parsed = MAPPER.readTree(m.group());
                double s = parsed.has("score")
                        ? clamp01(parsed.path("score").asDouble(0.0))
                        : (parsed.path("passed").asBoolean(false) ? 1.0 : 0.0);
                details.add(c.name() + "=" + String.format(Locale.ROOT, "%.2f", s));
                return s;
            }
            details.add(c.name() + "=0.00(unparseable judge reply)");
            return 0.0;
        } catch (Exception e) {
            details.add(c.name() + "=0.00(judge err)");
            return 0.0;
        }
    }

    /**
     * Returns repetition ratio in {@code [0, 1]} based on 4-gram uniqueness.
     */
    static double computeRepetitionPenalty(String text) {
        if (text == null || text.isBlank()) return 0.0;
        String[] words = text.trim().split("\\s+");
        if (words.length < 12) return 0.0;
        Set<String> unique = new HashSet<>();
        int total = words.length - 3;
        for (int i = 0; i < total; i++) {
            unique.add(words[i] + " " + words[i + 1] + " " + words[i + 2] + " " + words[i + 3]);
        }
        double uniqueRatio = (double) unique.size() / Math.max(1, total);
        return clamp01(1.0 - uniqueRatio);
    }

    private static double clamp01(double v) {
        if (!Double.isFinite(v)) return 0.0;
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static String safe(String s) {
        return s != null ? s : "";
    }

    private static String str(Object v, String def) {
        if (v == null) return def;
        String s = v.toString().trim();
        return s.isEmpty() ? def : s;
    }

    private static double dbl(Object v, double def) {
        if (v instanceof Number n) return n.doubleValue();
        if (v != null) {
            try {
                return Double.parseDouble(v.toString().trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return def;
    }

    private static int integer(Object v, int def) {
        if (v instanceof Number n) return n.intValue();
        if (v != null) {
            try {
                return Integer.parseInt(v.toString().trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return def;
    }
}
