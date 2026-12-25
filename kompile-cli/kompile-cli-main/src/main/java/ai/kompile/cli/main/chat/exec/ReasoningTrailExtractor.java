/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Extracts and normalizes structured {@code ReasoningTrailDto}-compatible JSON payloads from
 * completed reasoning/grounding MCP tool calls so the slim chat harness can stream them to the
 * Angular {@code <app-reasoning-trail>} component without linking any local graph-reasoning jars.
 */
public final class ReasoningTrailExtractor {

    private static final Set<String> REASONING_TOOL_NAMES = Set.of(
            "ask_graph_explain",
            "ask_graph_explain_fused",
            "ask_graph_verify",
            "graph_reason",
            "ask_graph_synthesize",
            "ask_graph_claim",
            "graph_reasoning_query",
            "graph_psl",
            "graph_bayes",
            "ask_graph_mebn"
    );

    private ReasoningTrailExtractor() {
    }

    /**
     * Extract a {@code ReasoningTrailDto}-shaped {@link ObjectNode} from a completed tool result,
     * or {@code null} when the tool produced no reasoning trace.
     */
    public static ObjectNode extract(String toolName, String rawInput, ToolResult result, ObjectMapper mapper) {
        if (result == null || result.isError() || mapper == null) {
            return null;
        }
        String normalizedTool = normalizeToolName(toolName);
        Map<String, Object> metadata = result.getMetadata();
        boolean hasExplicitTrail = metadata != null && metadata.get("trail") != null;
        if (!hasExplicitTrail && !REASONING_TOOL_NAMES.contains(normalizedTool)) {
            return null;
        }
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }

        ObjectNode trailNode = mapper.createObjectNode();
        Object rawTrail = metadata.get("trail");
        if (rawTrail != null) {
            JsonNode converted = mapper.valueToTree(rawTrail);
            if (converted != null && converted.isObject()) {
                trailNode.setAll((ObjectNode) converted);
            }
        }

        // Preserve targetId / question
        String target = firstNonBlank(
                textField(trailNode, "targetId"),
                stringMeta(metadata, "target"),
                stringMeta(metadata, "atom"),
                extractInputField(rawInput, mapper, "atom", "target", "query"),
                normalizedTool);
        if (!target.isBlank()) {
            trailNode.put("targetId", target);
        }

        if (!hasNonBlankText(trailNode, "question")) {
            String verdict = stringMeta(metadata, "verdict");
            String question = buildQuestion(normalizedTool, target, verdict);
            trailNode.put("question", question);
        }

        // Confidence: prefer explicit trail.confidence, else metadata.confidence / fusedConfidence
        if (!trailNode.has("confidence") || !trailNode.get("confidence").isNumber()) {
            Double conf = numberMeta(metadata, "confidence");
            if (conf == null) {
                conf = numberMeta(metadata, "fusedConfidence");
            }
            if (conf != null) {
                trailNode.put("confidence", conf);
            } else {
                trailNode.put("confidence", 0.0);
            }
        }

        // Inference mode
        if (!hasNonBlankText(trailNode, "inferenceMode")) {
            String mode = firstNonBlank(
                    stringMeta(metadata, "inferenceMode"),
                    "ask_graph_explain_fused".equals(normalizedTool) ? "FUSED" : "",
                    "ask_graph_verify".equals(normalizedTool) ? "GROUNDING" : "",
                    "graph_psl".equals(normalizedTool) ? "PSL" : "",
                    ("ask_graph_mebn".equals(normalizedTool) || "graph_bayes".equals(normalizedTool)) ? "MEBN" : "");
            if (!mode.isBlank()) {
                trailNode.put("inferenceMode", mode);
            }
        }

        // Natural language summary
        if (!hasNonBlankText(trailNode, "naturalLanguageSummary")) {
            String summary = firstNonBlank(
                    stringMeta(metadata, "naturalLanguageSummary"),
                    stringMeta(metadata, "naturalLanguageAnswer"),
                    buildVerifySummary(normalizedTool, target, metadata));
            if (!summary.isBlank()) {
                trailNode.put("naturalLanguageSummary", summary);
            }
        }

        // Parse derivationTreeJson if derivationTree object is absent
        if (!trailNode.has("derivationTree") || !trailNode.get("derivationTree").isObject()) {
            String derivationJson = stringMeta(metadata, "derivationTreeJson");
            if (!derivationJson.isBlank()) {
                try {
                    JsonNode parsedTree = mapper.readTree(derivationJson);
                    if (parsedTree != null && parsedTree.isObject()) {
                        trailNode.set("derivationTree", parsedTree);
                    }
                } catch (Exception ignored) {
                    // Leave derivationTree unset if derivationTreeJson is plain text rather than JSON
                }
            }
        }

        // Evidence list (merge metadata.evidence, counterEvidence, sourceProvenance, and fused modalities)
        if (!hasNonEmptyArray(trailNode, "evidence")) {
            ArrayNode evidence = mapper.createArrayNode();
            Set<String> seen = new LinkedHashSet<>();
            addStringArray(evidence, seen, metadata.get("evidence"), mapper, "");
            addStringArray(evidence, seen, metadata.get("sourceProvenance"), mapper, "Source: ");
            addStringArray(evidence, seen, metadata.get("counterEvidence"), mapper, "Counter-evidence: ");
            addStringArray(evidence, seen, metadata.get("nearMissSuggestions"), mapper, "Would be provable if: ");
            addFusedModalityEvidence(evidence, seen, trailNode.get("modalities"));
            if (!evidence.isEmpty()) {
                trailNode.set("evidence", evidence);
            }
        }

        // Activated rules
        if (!hasNonEmptyArray(trailNode, "activatedRules")) {
            ArrayNode rules = mapper.createArrayNode();
            Set<String> seen = new LinkedHashSet<>();
            addStringArray(rules, seen, metadata.get("activatedRules"), mapper, "");
            if (!rules.isEmpty()) {
                trailNode.set("activatedRules", rules);
            }
        }

        // Attribution index & trace gaps if returned alongside trail
        if (!hasNonEmptyArray(trailNode, "attributionIndex") && metadata.get("attributionIndex") != null) {
            JsonNode attr = mapper.valueToTree(metadata.get("attributionIndex"));
            if (attr != null && attr.isArray() && !attr.isEmpty()) {
                trailNode.set("attributionIndex", attr);
            }
        }
        if (!hasNonEmptyArray(trailNode, "traceGaps") && metadata.get("traceGaps") != null) {
            JsonNode gaps = mapper.valueToTree(metadata.get("traceGaps"));
            if (gaps != null && gaps.isArray() && !gaps.isEmpty()) {
                trailNode.set("traceGaps", gaps);
            }
        }
        if (!trailNode.has("stale") && metadata.get("stale") instanceof Boolean stale) {
            trailNode.put("stale", stale);
        }

        // Verify at least one substantive reasoning signal is present so empty/trivial results don't clutter chat
        boolean hasSignal = hasExplicitTrail
                || trailNode.has("derivationTree")
                || hasNonEmptyArray(trailNode, "entailments")
                || hasNonEmptyArray(trailNode, "evidence")
                || hasNonEmptyArray(trailNode, "activatedRules")
                || hasNonBlankText(trailNode, "naturalLanguageSummary")
                || !stringMeta(metadata, "verdict").isBlank();
        if (!hasSignal) {
            return null;
        }

        return trailNode;
    }

    static String normalizeToolName(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return "";
        }
        String lower = toolName.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("mcp__kompile__")) {
            return lower.substring("mcp__kompile__".length());
        }
        if (lower.startsWith("mcp_kompile_")) {
            return lower.substring("mcp_kompile_".length());
        }
        if (lower.startsWith("kompile_")) {
            return lower.substring("kompile_".length());
        }
        int lastDoubleUnderscore = lower.lastIndexOf("__");
        if (lastDoubleUnderscore >= 0 && lastDoubleUnderscore + 2 < lower.length()) {
            return lower.substring(lastDoubleUnderscore + 2);
        }
        return lower;
    }

    private static String buildQuestion(String toolName, String target, String verdict) {
        String prefix = switch (toolName) {
            case "ask_graph_verify" -> "Verify claim: ";
            case "ask_graph_explain_fused" -> "Multi-modal explanation: ";
            case "graph_reason" -> "Reason about: ";
            case "ask_graph_synthesize" -> "Synthesize evidence: ";
            case "graph_psl" -> "PSL soft-logic inference: ";
            case "ask_graph_mebn", "graph_bayes" -> "MEBN / Bayesian inference: ";
            default -> "Explain: ";
        };
        if (verdict != null && !verdict.isBlank() && !"none".equalsIgnoreCase(verdict)) {
            return prefix + target + " (" + verdict + ")";
        }
        return prefix + target;
    }

    private static String buildVerifySummary(String toolName, String target, Map<String, Object> metadata) {
        if (!"ask_graph_verify".equals(toolName)) {
            return "";
        }
        String verdict = stringMeta(metadata, "verdict");
        if (verdict.isBlank()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(verdict).append(" — ").append(target);
        String band = stringMeta(metadata, "strengthBand");
        if (!band.isBlank()) {
            sb.append(" (").append(band).append(")");
        }
        String refutation = stringMeta(metadata, "refutationBasis");
        if (!refutation.isBlank()) {
            sb.append(". Refutation basis: ").append(refutation);
        }
        String unknown = stringMeta(metadata, "unknownReason");
        if (!unknown.isBlank()) {
            sb.append(". ").append(unknown);
        }
        return sb.toString();
    }

    private static void addFusedModalityEvidence(ArrayNode target, Set<String> seen, JsonNode modalities) {
        if (modalities == null || !modalities.isArray()) {
            return;
        }
        for (JsonNode modality : modalities) {
            String kind = modality.path("kind").asText("");
            String summary = modality.path("summary").asText("");
            if (!summary.isBlank()) {
                String entry = kind.isBlank() ? summary : "[" + kind + "] " + summary;
                if (seen.add(entry)) {
                    target.add(entry);
                }
            }
            JsonNode details = modality.path("details");
            if (details.isArray()) {
                int added = 0;
                for (JsonNode d : details) {
                    if (added++ >= 3) break;
                    String text = d.asText("");
                    if (!text.isBlank()) {
                        String entry = kind.isBlank() ? text : "[" + kind + "] " + text;
                        if (seen.add(entry)) {
                            target.add(entry);
                        }
                    }
                }
            }
        }
    }

    private static void addStringArray(ArrayNode target, Set<String> seen, Object value,
                                       ObjectMapper mapper, String prefix) {
        if (value == null) {
            return;
        }
        JsonNode node = mapper.valueToTree(value);
        if (node == null || !node.isArray()) {
            return;
        }
        for (JsonNode item : node) {
            String text = item.isTextual() ? item.asText() : item.toString();
            if (text != null && !text.isBlank()) {
                String entry = prefix + text.trim();
                if (seen.add(entry)) {
                    target.add(entry);
                }
            }
        }
    }

    private static String extractInputField(String rawInput, ObjectMapper mapper, String... keys) {
        if (rawInput == null || rawInput.isBlank()) {
            return "";
        }
        try {
            JsonNode parsed = mapper.readTree(rawInput);
            if (parsed != null && parsed.isObject()) {
                for (String key : keys) {
                    String val = parsed.path(key).asText("");
                    if (!val.isBlank()) {
                        return val;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static String textField(ObjectNode node, String field) {
        JsonNode child = node.get(field);
        return child != null && child.isTextual() ? child.asText("") : "";
    }

    private static boolean hasNonBlankText(ObjectNode node, String field) {
        return !textField(node, field).isBlank();
    }

    private static boolean hasNonEmptyArray(ObjectNode node, String field) {
        JsonNode child = node.get(field);
        return child != null && child.isArray() && !child.isEmpty();
    }

    private static String stringMeta(Map<String, Object> metadata, String key) {
        Object val = metadata.get(key);
        return val == null ? "" : String.valueOf(val).trim();
    }

    private static Double numberMeta(Map<String, Object> metadata, String key) {
        Object val = metadata.get(key);
        if (val instanceof Number n) {
            return n.doubleValue();
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return "";
    }
}
