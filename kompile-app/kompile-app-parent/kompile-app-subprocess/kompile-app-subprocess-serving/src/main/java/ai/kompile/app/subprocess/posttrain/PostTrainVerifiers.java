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

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pluggable verifiable reward functions for online RLVR (GRPO / DrGRPO / DAPO / PPO)
 * and held-out verifiable generation evaluation.
 */
public final class PostTrainVerifiers {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern BOXED = Pattern.compile("\\\\boxed\\{([^{}]+)\\}");
    private static final Pattern GSM_HASH = Pattern.compile("####\\s*([-+]?[0-9][0-9,]*(?:\\.[0-9]+)?)");
    private static final Pattern LAST_NUMBER = Pattern.compile("([-+]?[0-9][0-9,]*(?:\\.[0-9]+)?)");
    private static final Pattern TOOL_CALL_BLOCK = Pattern.compile("<tool_call>\\s*(\\{[\\s\\S]*?\\}|\\[[\\s\\S]*?\\])\\s*</tool_call>");
    private static final Pattern CODE_FENCE_JSON = Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)```");

    private PostTrainVerifiers() {
    }

    public record VerificationResult(double score, boolean passed, String verifierUsed, String detail) {
    }

    /**
     * Scores a generated completion against a verifiable RLVR example.
     * Returns reward in {@code [0.0, 1.0]} (plus small format shaping where applicable).
     */
    public static VerificationResult verify(PostTrainData.RlvrExample example, String completion) {
        String text = completion != null ? completion.trim() : "";
        String requested = example.verifierType() != null
                ? example.verifierType().trim().toUpperCase(Locale.ROOT).replace('-', '_')
                : "AUTO";

        String resolved = resolveVerifier(requested, example);
        return switch (resolved) {
            case "MATH" -> verifyMath(text, example.expected());
            case "EXACT" -> verifyExact(text, example.expected());
            case "CONTAINS" -> verifyContains(text, example.expected());
            case "REGEX" -> verifyRegex(text, example.verifierPattern() != null ? example.verifierPattern() : example.expected());
            case "JSON" -> verifyJson(text, example.requiredJsonKeys());
            case "TOOL_CALL" -> verifyToolCall(text, example.expected());
            case "COMMAND" -> verifyCommand(text, example.verifierCommand(), example.promptText(), example.expected());
            default -> verifyHeuristicQuality(text, example.expected());
        };
    }

    private static String resolveVerifier(String requested, PostTrainData.RlvrExample ex) {
        if (!"AUTO".equals(requested) && !requested.isBlank()) {
            return requested;
        }
        if (ex.verifierCommand() != null && !ex.verifierCommand().isBlank()) return "COMMAND";
        if (ex.verifierPattern() != null && !ex.verifierPattern().isBlank()) return "REGEX";
        if (ex.requiredJsonKeys() != null && !ex.requiredJsonKeys().isEmpty()) return "JSON";
        if (ex.expected() != null && !ex.expected().isBlank()) {
            String exp = ex.expected().trim();
            if (exp.startsWith("{") || exp.startsWith("[")) return "JSON";
            if (parseNumericAnswer(exp) != null && exp.length() <= 32) return "MATH";
            return "CONTAINS";
        }
        return "FORMAT";
    }

    public static VerificationResult verifyMath(String completion, String expected) {
        if (expected == null || expected.isBlank()) {
            return new VerificationResult(0.0, false, "MATH", "missing expected answer");
        }
        Double expNum = parseNumericAnswer(expected);
        Double gotNum = extractMathAnswer(completion);
        double formatBonus = (completion.contains("<think>") && completion.contains("</think>")) ? 0.1 : 0.0;
        if (expNum != null && gotNum != null) {
            boolean match = Math.abs(expNum - gotNum) <= Math.max(1e-6, Math.abs(expNum) * 1e-5);
            if (match) {
                return new VerificationResult(1.0, true, "MATH", "matched numeric " + gotNum);
            }
            return new VerificationResult(formatBonus, false, "MATH", "expected " + expNum + " got " + gotNum);
        }
        boolean strMatch = normalize(completion).contains(normalize(expected));
        return new VerificationResult(strMatch ? 1.0 : formatBonus, strMatch, "MATH",
                strMatch ? "matched normalized answer" : "answer mismatch");
    }

    public static VerificationResult verifyExact(String completion, String expected) {
        if (expected == null || expected.isBlank()) {
            return new VerificationResult(0.0, false, "EXACT", "missing expected");
        }
        boolean match = normalize(completion).equals(normalize(expected));
        return new VerificationResult(match ? 1.0 : 0.0, match, "EXACT", match ? "exact match" : "mismatch");
    }

    public static VerificationResult verifyContains(String completion, String expected) {
        if (expected == null || expected.isBlank()) {
            return new VerificationResult(completion.isBlank() ? 0.0 : 0.5, !completion.isBlank(), "CONTAINS", "non-empty");
        }
        String normComp = normalize(completion);
        String normExp = normalize(expected);
        if (normComp.contains(normExp)) {
            return new VerificationResult(1.0, true, "CONTAINS", "contains target");
        }
        // Partial token-overlap shaping so GRPO gets non-zero group variance early in training
        String[] expWords = normExp.split("\\s+");
        int hits = 0;
        for (String w : expWords) {
            if (w.length() >= 3 && normComp.contains(w)) hits++;
        }
        double partial = expWords.length > 0 ? 0.5 * ((double) hits / expWords.length) : 0.0;
        return new VerificationResult(partial, false, "CONTAINS",
                String.format(Locale.ROOT, "partial overlap %.2f", partial));
    }

    public static VerificationResult verifyRegex(String completion, String patternStr) {
        if (patternStr == null || patternStr.isBlank()) {
            return new VerificationResult(0.0, false, "REGEX", "missing regex pattern");
        }
        try {
            Pattern p = Pattern.compile(patternStr, Pattern.MULTILINE | Pattern.DOTALL);
            boolean matched = p.matcher(completion).find();
            return new VerificationResult(matched ? 1.0 : 0.0, matched, "REGEX",
                    matched ? "regex matched" : "regex did not match");
        } catch (Exception e) {
            return new VerificationResult(0.0, false, "REGEX", "invalid regex: " + e.getMessage());
        }
    }

    public static VerificationResult verifyJson(String completion, List<String> requiredKeys) {
        String candidate = extractJsonPayload(completion);
        try {
            JsonNode parsed = MAPPER.readTree(candidate);
            if (parsed == null || (!parsed.isObject() && !parsed.isArray())) {
                return new VerificationResult(0.0, false, "JSON", "not a JSON object or array");
            }
            if (requiredKeys == null || requiredKeys.isEmpty()) {
                return new VerificationResult(1.0, true, "JSON", "valid JSON");
            }
            int present = 0;
            for (String k : requiredKeys) {
                if (parsed.has(k) && !parsed.get(k).isNull()) present++;
            }
            boolean all = present == requiredKeys.size();
            double score = all ? 1.0 : 0.3 + 0.5 * ((double) present / requiredKeys.size());
            return new VerificationResult(score, all, "JSON",
                    present + "/" + requiredKeys.size() + " required keys");
        } catch (Exception e) {
            return new VerificationResult(0.0, false, "JSON", "invalid JSON: " + e.getMessage());
        }
    }

    public static VerificationResult verifyToolCall(String completion, String expectedToolName) {
        Matcher m = TOOL_CALL_BLOCK.matcher(completion);
        String payload = m.find() ? m.group(1) : extractJsonPayload(completion);
        try {
            JsonNode node = MAPPER.readTree(payload);
            JsonNode first = node.isArray() && !node.isEmpty() ? node.get(0) : node;
            String name = first.path("name").asText(first.path("function").path("name").asText(""));
            if (name.isBlank()) {
                return new VerificationResult(0.2, false, "TOOL_CALL", "valid JSON but missing tool name");
            }
            if (expectedToolName == null || expectedToolName.isBlank()) {
                return new VerificationResult(1.0, true, "TOOL_CALL", "valid tool call: " + name);
            }
            boolean match = name.equalsIgnoreCase(expectedToolName.trim());
            return new VerificationResult(match ? 1.0 : 0.4, match, "TOOL_CALL",
                    match ? "matched tool " + name : "expected " + expectedToolName + " got " + name);
        } catch (Exception e) {
            return new VerificationResult(0.0, false, "TOOL_CALL", "invalid tool call JSON");
        }
    }

    public static VerificationResult verifyCommand(String completion, String command, String prompt, String expected) {
        if (command == null || command.isBlank()) {
            return new VerificationResult(0.0, false, "COMMAND", "missing verifier command");
        }
        try {
            ProcessBuilder pb = new ProcessBuilder("bash", "-lc", command);
            pb.environment().put("KOMPILE_COMPLETION", completion);
            if (prompt != null) pb.environment().put("KOMPILE_PROMPT", prompt);
            if (expected != null) pb.environment().put("KOMPILE_EXPECTED", expected);
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            try (OutputStream os = proc.getOutputStream()) {
                os.write(completion.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
            boolean finished = proc.waitFor(10, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                return new VerificationResult(0.0, false, "COMMAND", "verifier command timed out");
            }
            int code = proc.exitValue();
            return new VerificationResult(code == 0 ? 1.0 : 0.0, code == 0, "COMMAND", "exit=" + code);
        } catch (Exception e) {
            return new VerificationResult(0.0, false, "COMMAND", "command error: " + e.getMessage());
        }
    }

    private static VerificationResult verifyHeuristicQuality(String completion, String expected) {
        if (expected != null && !expected.isBlank()) {
            return verifyContains(completion, expected);
        }
        boolean ok = completion.length() >= 8;
        double score = Math.min(1.0, completion.length() / 64.0);
        return new VerificationResult(score, ok, "FORMAT", "len=" + completion.length());
    }

    private static Double extractMathAnswer(String text) {
        if (text == null || text.isBlank()) return null;
        Matcher boxed = BOXED.matcher(text);
        String lastBoxed = null;
        while (boxed.find()) lastBoxed = boxed.group(1);
        if (lastBoxed != null) {
            Double v = parseNumericAnswer(lastBoxed);
            if (v != null) return v;
        }
        Matcher hash = GSM_HASH.matcher(text);
        String lastHash = null;
        while (hash.find()) lastHash = hash.group(1);
        if (lastHash != null) {
            Double v = parseNumericAnswer(lastHash);
            if (v != null) return v;
        }
        Matcher num = LAST_NUMBER.matcher(text);
        String last = null;
        while (num.find()) last = num.group(1);
        return last != null ? parseNumericAnswer(last) : null;
    }

    private static Double parseNumericAnswer(String raw) {
        if (raw == null) return null;
        String clean = raw.trim().replace(",", "").replace("$", "").replace("%", "");
        try {
            return Double.parseDouble(clean);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String extractJsonPayload(String text) {
        Matcher fence = CODE_FENCE_JSON.matcher(text);
        if (fence.find()) {
            return fence.group(1).trim();
        }
        int objStart = text.indexOf('{');
        int objEnd = text.lastIndexOf('}');
        if (objStart >= 0 && objEnd > objStart) {
            return text.substring(objStart, objEnd + 1);
        }
        int arrStart = text.indexOf('[');
        int arrEnd = text.lastIndexOf(']');
        if (arrStart >= 0 && arrEnd > arrStart) {
            return text.substring(arrStart, arrEnd + 1);
        }
        return text;
    }

    private static String normalize(String s) {
        if (s == null) return "";
        return s.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }
}
