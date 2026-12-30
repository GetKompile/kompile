/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools.grounding;

import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Training-free Temporal Query Rebasing (TQR) helper for long-horizon memory and
 * knowledge-graph retrieval, inspired by <em>After the Lookup: Temporal Query Rebasing
 * for Long-Horizon Memory</em> (arXiv:2612.45998).
 *
 * <p>When a question specifies a relative temporal offset against an anchor event
 * (e.g., "2 commits before release-v3", "the previous revision before Q4-audit",
 * "3 days before 2026-12-20"), resolving the anchor and computing the temporal step
 * deterministically lets downstream models (especially small/medium local models)
 * read the resolved target state directly instead of redoing multi-hop temporal arithmetic.</p>
 */
public final class TemporalQueryRebaser {

    private static final List<String> TIMESTAMP_ATTRIBUTE_KEYS = List.of(
            "occurredAt", "timestamp", "validFrom", "date", "createdAt", "updatedAt", "eventTime");

    private static final Map<String, Integer> WORD_NUMBERS = Map.ofEntries(
            Map.entry("one", 1),
            Map.entry("a", 1),
            Map.entry("an", 1),
            Map.entry("two", 2),
            Map.entry("three", 3),
            Map.entry("four", 4),
            Map.entry("five", 5),
            Map.entry("six", 6),
            Map.entry("seven", 7),
            Map.entry("eight", 8),
            Map.entry("nine", 9),
            Map.entry("ten", 10),
            Map.entry("eleven", 11),
            Map.entry("twelve", 12)
    );

    /** Matches: "2 commits before release-v3", "two revisions prior to v4", "3 days after 2026-12-10" */
    private static final Pattern COUNTED_OFFSET_PATTERN = Pattern.compile(
            "(?i)\\b(\\d+|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve)\\s+"
                    + "(commits?|revisions?|versions?|steps?|entries|entry|events?|turns?|snapshots?|releases?|"
                    + "hours?|days?|weeks?|months?|years?)\\s+"
                    + "(before|prior\\s+to|earlier\\s+than|preceding|after|following|later\\s+than)\\s+"
                    + "([^?.!,;]+)");

    /** Matches: "previous commit before v3", "prior revision before Q4", "next event after kickoff" */
    private static final Pattern RELATIVE_SINGLE_PATTERN = Pattern.compile(
            "(?i)\\b(previous|prior|preceding|last|earlier|next|following|subsequent)\\s+"
                    + "(?:(commit|revision|version|step|entry|event|turn|snapshot|release|state)\\s+)?"
                    + "(?:(before|prior\\s+to|preceding|to|of|after|following)\\s+)?"
                    + "([^?.!,;]+)");

    /** Matches: "latest/most recent ... before <anchor/date>" */
    private static final Pattern LATEST_BEFORE_PATTERN = Pattern.compile(
            "(?i)\\b(?:latest|most\\s+recent|last)\\b[^?.!,;]*?\\b(before|prior\\s+to|up\\s+to|until)\\s+([^?.!,;]+)");

    private static final Pattern ISO_DATE_PATTERN = Pattern.compile("\\b(\\d{4}-\\d{2}-\\d{2}(?:T[0-9:.+-]+Z?)?)\\b");

    private TemporalQueryRebaser() {
    }

    /** Single chronological event extracted from a knowledge graph or memory timeline. */
    public record TimelineEvent(
            String id,
            String label,
            Instant timestamp,
            int ordinal,
            Map<String, String> attributes) {

        public ObjectNode toJson(ObjectMapper mapper) {
            ObjectNode node = mapper.createObjectNode();
            node.put("id", id == null ? "" : id);
            node.put("label", label == null ? "" : label);
            if (timestamp != null) {
                node.put("timestamp", timestamp.toString());
            } else {
                node.putNull("timestamp");
            }
            node.put("ordinal", ordinal);
            if (attributes != null && !attributes.isEmpty()) {
                ObjectNode attrs = node.putObject("attributes");
                attributes.forEach(attrs::put);
            }
            return node;
        }
    }

    /** Deterministic output of Temporal Query Rebasing over a retrieved timeline. */
    public record RebasedQuery(
            String originalQuery,
            boolean temporalOffsetDetected,
            String direction,
            int requestedSteps,
            String unit,
            String anchorQuery,
            TimelineEvent resolvedAnchor,
            TimelineEvent resolvedTarget,
            int remainingSteps,
            boolean resolvedCompletely,
            String rebasedQuestion,
            String guidance,
            int timelineSize) {

        public ObjectNode toJson(ObjectMapper mapper) {
            ObjectNode node = mapper.createObjectNode();
            node.put("originalQuery", originalQuery == null ? "" : originalQuery);
            node.put("temporalOffsetDetected", temporalOffsetDetected);
            node.put("direction", direction == null ? "NONE" : direction);
            node.put("requestedSteps", requestedSteps);
            node.put("unit", unit == null ? "" : unit);
            node.put("anchorQuery", anchorQuery == null ? "" : anchorQuery);
            if (resolvedAnchor != null) {
                node.set("resolvedAnchor", resolvedAnchor.toJson(mapper));
            } else {
                node.putNull("resolvedAnchor");
            }
            if (resolvedTarget != null) {
                node.set("resolvedTarget", resolvedTarget.toJson(mapper));
            } else {
                node.putNull("resolvedTarget");
            }
            node.put("remainingSteps", remainingSteps);
            node.put("resolvedCompletely", resolvedCompletely);
            node.put("rebasedQuestion", rebasedQuestion == null ? "" : rebasedQuestion);
            node.put("guidance", guidance == null ? "" : guidance);
            node.put("timelineSize", timelineSize);
            return node;
        }

        public String formatMarkdown() {
            if (!temporalOffsetDetected) {
                return "Temporal Query Rebasing: no relative temporal offset detected.";
            }
            StringBuilder sb = new StringBuilder();
            sb.append("Temporal Query Rebasing: ")
                    .append(resolvedCompletely ? "RESOLVED" : "PARTIAL")
                    .append(" (direction=").append(direction)
                    .append(", offset=").append(requestedSteps).append(' ').append(unit)
                    .append(", remaining=").append(remainingSteps).append(")\n");
            if (resolvedAnchor != null) {
                sb.append("  Anchor: ").append(resolvedAnchor.label())
                        .append(resolvedAnchor.timestamp() != null ? " [" + resolvedAnchor.timestamp() + "]" : "")
                        .append(" (ordinal=").append(resolvedAnchor.ordinal()).append(")\n");
            }
            if (resolvedTarget != null) {
                sb.append("  Rebased target: ").append(resolvedTarget.label())
                        .append(resolvedTarget.timestamp() != null ? " [" + resolvedTarget.timestamp() + "]" : "")
                        .append(" (ordinal=").append(resolvedTarget.ordinal()).append(")\n");
            }
            sb.append("  Rebased question: ").append(rebasedQuestion);
            return sb.toString();
        }
    }

    /**
     * Extract a chronologically ordered timeline from a {@link UnifiedGraph}, combining
     * timestamped entities and relations (normalized via {@code timestamp()} or common
     * temporal attributes such as {@code occurredAt}, {@code validFrom}, {@code date}).
     */
    public static List<TimelineEvent> extractTimelineFromGraph(UnifiedGraph graph) {
        if (graph == null) {
            return List.of();
        }
        List<TimelineEvent> raw = new ArrayList<>();
        for (GraphEntity entity : graph.entities()) {
            String type = entity.type() == null ? "" : entity.type();
            if ("CHUNK".equalsIgnoreCase(type) || "DOCUMENT_CHUNK".equalsIgnoreCase(type)) {
                continue;
            }
            Instant ts = entity.timestamp();
            if (ts == null) {
                ts = extractTimestampFromAttributes(entity.attributes());
            }
            if (ts == null) {
                ts = extractIsoDateFromText(entity.label());
            }
            if (ts != null) {
                Map<String, String> attrs = new LinkedHashMap<>();
                if (!type.isEmpty()) attrs.put("entityType", type);
                copyStringAttrs(entity.attributes(), attrs);
                String label = (entity.label() == null || entity.label().isBlank())
                        ? entity.id() : entity.label().trim();
                raw.add(new TimelineEvent(entity.id(), label, ts, 0, attrs));
            }
        }
        for (GraphRelation rel : graph.relations()) {
            Instant ts = rel.timestamp();
            if (ts == null) {
                ts = extractTimestampFromAttributes(rel.attributes());
            }
            if (ts != null) {
                String srcLabel = graph.entity(rel.sourceId())
                        .map(e -> e.label() != null && !e.label().isBlank() ? e.label() : e.id())
                        .orElse(rel.sourceId());
                String dstLabel = graph.entity(rel.targetId())
                        .map(e -> e.label() != null && !e.label().isBlank() ? e.label() : e.id())
                        .orElse(rel.targetId());
                String label = rel.type() + "(" + srcLabel + ", " + dstLabel + ")";
                Map<String, String> attrs = new LinkedHashMap<>();
                attrs.put("relationType", rel.type());
                attrs.put("sourceId", rel.sourceId());
                attrs.put("targetId", rel.targetId());
                copyStringAttrs(rel.attributes(), attrs);
                raw.add(new TimelineEvent(rel.id(), label, ts, 0, attrs));
            }
        }
        return sortAndIndex(raw);
    }

    /**
     * Deterministically rebase a natural-language temporal query against a retrieved timeline.
     */
    public static RebasedQuery rebase(String query, List<TimelineEvent> timeline) {
        String safeQuery = query == null ? "" : query.trim();
        List<TimelineEvent> ordered = sortAndIndex(timeline == null ? List.of() : timeline);
        if (safeQuery.isEmpty()) {
            return noTemporalOffset(safeQuery, ordered.size());
        }

        // 1. Counted offset: "2 commits before release-v3", "3 days after 2026-12-10"
        Matcher counted = COUNTED_OFFSET_PATTERN.matcher(safeQuery);
        if (counted.find()) {
            int steps = parseCount(counted.group(1));
            String unit = normalizeUnit(counted.group(2));
            String dirToken = counted.group(3).toLowerCase(Locale.ROOT);
            String direction = (dirToken.startsWith("before") || dirToken.startsWith("prior")
                    || dirToken.startsWith("earlier") || dirToken.startsWith("preceding"))
                    ? "BEFORE" : "AFTER";
            String anchorText = cleanAnchor(counted.group(4));
            return resolveOffset(safeQuery, ordered, direction, steps, unit, anchorText, counted.group(0));
        }

        // 2. Latest / most recent before <anchor or date>
        Matcher latestBefore = LATEST_BEFORE_PATTERN.matcher(safeQuery);
        if (latestBefore.find()) {
            String anchorText = cleanAnchor(latestBefore.group(2));
            return resolveLatestBefore(safeQuery, ordered, anchorText, latestBefore.group(0));
        }

        // 3. Single relative step: "previous revision before v3", "next event after kickoff"
        Matcher single = RELATIVE_SINGLE_PATTERN.matcher(safeQuery);
        if (single.find()) {
            String relToken = single.group(1).toLowerCase(Locale.ROOT);
            String unit = single.group(2) == null ? "step" : normalizeUnit(single.group(2));
            String prep = single.group(3) == null ? "" : single.group(3).toLowerCase(Locale.ROOT);
            String anchorText = cleanAnchor(single.group(4));
            if (anchorText.isEmpty()) {
                return noTemporalOffset(safeQuery, ordered.size());
            }
            boolean isForward = relToken.equals("next") || relToken.equals("following")
                    || relToken.equals("subsequent") || prep.startsWith("after") || prep.startsWith("following");
            String direction = isForward ? "AFTER" : "BEFORE";
            return resolveOffset(safeQuery, ordered, direction, 1, unit, anchorText, single.group(0));
        }

        return noTemporalOffset(safeQuery, ordered.size());
    }

    private static RebasedQuery resolveOffset(
            String originalQuery,
            List<TimelineEvent> ordered,
            String direction,
            int steps,
            String unit,
            String anchorText,
            String matchedSpan) {
        if (ordered.isEmpty()) {
            return new RebasedQuery(
                    originalQuery, true, direction, steps, unit, anchorText,
                    null, null, steps, false, originalQuery,
                    "Temporal offset detected (" + steps + " " + unit + " " + direction.toLowerCase(Locale.ROOT)
                            + " '" + anchorText + "'), but no timestamped timeline events were retrieved.",
                    0);
        }

        if (isCalendarUnit(unit)) {
            return resolveCalendarOffset(originalQuery, ordered, direction, steps, unit, anchorText, matchedSpan);
        }

        int anchorIdx = findAnchorIndex(ordered, anchorText);
        if (anchorIdx < 0) {
            return new RebasedQuery(
                    originalQuery, true, direction, steps, unit, anchorText,
                    null, null, steps, false, originalQuery,
                    "Temporal offset detected, but anchor '" + anchorText + "' was not found in the retrieved timeline.",
                    ordered.size());
        }

        TimelineEvent anchor = ordered.get(anchorIdx);
        int rawTargetIdx = "BEFORE".equals(direction) ? anchorIdx - steps : anchorIdx + steps;
        int clampedIdx = Math.max(0, Math.min(ordered.size() - 1, rawTargetIdx));
        int remaining = Math.abs(rawTargetIdx - clampedIdx);
        TimelineEvent target = ordered.get(clampedIdx);
        boolean complete = remaining == 0;

        String targetDesc = describeEvent(target);
        String rebased = replaceSpanWithTarget(originalQuery, matchedSpan, targetDesc);
        String guidance = complete
                ? "Resolved temporal offset deterministically: " + steps + " " + unit + " "
                + direction.toLowerCase(Locale.ROOT) + " " + describeEvent(anchor) + " is " + targetDesc
                + ". Answer directly with respect to " + targetDesc + " (0 temporal hops remaining)."
                : "Retrieved timeline reached boundary at " + targetDesc + " with " + remaining + " " + unit
                + " still unresolved " + direction.toLowerCase(Locale.ROOT) + "; retrieve earlier/later history if exact target is required.";

        return new RebasedQuery(
                originalQuery, true, direction, steps, unit, anchorText,
                anchor, target, remaining, complete, rebased, guidance, ordered.size());
    }

    private static RebasedQuery resolveCalendarOffset(
            String originalQuery,
            List<TimelineEvent> ordered,
            String direction,
            int amount,
            String unit,
            String anchorText,
            String matchedSpan) {
        int anchorIdx = findAnchorIndex(ordered, anchorText);
        TimelineEvent anchorEvent = anchorIdx >= 0 ? ordered.get(anchorIdx) : null;
        Instant anchorInstant = anchorEvent != null && anchorEvent.timestamp() != null
                ? anchorEvent.timestamp()
                : parseFlexibleInstant(anchorText);
        if (anchorInstant == null) {
            return new RebasedQuery(
                    originalQuery, true, direction, amount, unit, anchorText,
                    anchorEvent, null, amount, false, originalQuery,
                    "Calendar offset detected, but anchor '" + anchorText + "' has no resolvable timestamp.",
                    ordered.size());
        }

        Duration delta = durationFor(amount, unit);
        Instant targetInstant = "BEFORE".equals(direction)
                ? anchorInstant.minus(delta)
                : anchorInstant.plus(delta);

        TimelineEvent closest = null;
        long bestDiff = Long.MAX_VALUE;
        for (TimelineEvent ev : ordered) {
            if (ev.timestamp() == null) continue;
            long diff = Math.abs(Duration.between(targetInstant, ev.timestamp()).toMillis());
            if (diff < bestDiff) {
                bestDiff = diff;
                closest = ev;
            }
        }
        String targetDesc = closest != null
                ? describeEvent(closest) + " (nearest to " + targetInstant + ")"
                : targetInstant.toString();
        String rebased = replaceSpanWithTarget(originalQuery, matchedSpan, targetDesc);
        String guidance = "Resolved calendar offset (" + amount + " " + unit + " " + direction.toLowerCase(Locale.ROOT)
                + " " + anchorInstant + ") to target instant " + targetInstant
                + (closest != null ? ", matched nearest timeline event " + describeEvent(closest) + "." : ".");

        return new RebasedQuery(
                originalQuery, true, direction, amount, unit, anchorText,
                anchorEvent, closest, 0, closest != null, rebased, guidance, ordered.size());
    }

    private static RebasedQuery resolveLatestBefore(
            String originalQuery,
            List<TimelineEvent> ordered,
            String anchorText,
            String matchedSpan) {
        if (ordered.isEmpty()) {
            return new RebasedQuery(
                    originalQuery, true, "BEFORE", 1, "event", anchorText,
                    null, null, 1, false, originalQuery,
                    "No timestamped events available to resolve latest state before '" + anchorText + "'.", 0);
        }
        int anchorIdx = findAnchorIndex(ordered, anchorText);
        TimelineEvent anchor = anchorIdx >= 0 ? ordered.get(anchorIdx) : null;
        Instant cutoff = anchor != null && anchor.timestamp() != null
                ? anchor.timestamp()
                : parseFlexibleInstant(anchorText);

        TimelineEvent target = null;
        if (anchorIdx > 0) {
            target = ordered.get(anchorIdx - 1);
        } else if (cutoff != null) {
            for (TimelineEvent ev : ordered) {
                if (ev.timestamp() != null && ev.timestamp().isBefore(cutoff)) {
                    target = ev;
                }
            }
        }

        if (target == null) {
            return new RebasedQuery(
                    originalQuery, true, "BEFORE", 1, "event", anchorText,
                    anchor, null, 1, false, originalQuery,
                    "No timeline event strictly precedes '" + anchorText + "'.", ordered.size());
        }

        String targetDesc = describeEvent(target);
        String rebased = replaceSpanWithTarget(originalQuery, matchedSpan, targetDesc);
        String guidance = "Resolved latest event before '" + anchorText + "' to " + targetDesc
                + ". Answer directly from " + targetDesc + ".";
        return new RebasedQuery(
                originalQuery, true, "BEFORE", 1, "event", anchorText,
                anchor, target, 0, true, rebased, guidance, ordered.size());
    }

    private static RebasedQuery noTemporalOffset(String query, int timelineSize) {
        return new RebasedQuery(
                query, false, "NONE", 0, "", "",
                null, null, 0, true, query,
                "No relative temporal offset detected; original query preserved.",
                timelineSize);
    }

    private static List<TimelineEvent> sortAndIndex(List<TimelineEvent> input) {
        List<TimelineEvent> copy = new ArrayList<>(input);
        copy.sort(Comparator
                .comparing(TimelineEvent::timestamp, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingInt(TimelineEvent::ordinal)
                .thenComparing(ev -> ev.id() == null ? "" : ev.id()));
        List<TimelineEvent> indexed = new ArrayList<>(copy.size());
        for (int i = 0; i < copy.size(); i++) {
            TimelineEvent ev = copy.get(i);
            indexed.add(new TimelineEvent(ev.id(), ev.label(), ev.timestamp(), i, ev.attributes()));
        }
        return List.copyOf(indexed);
    }

    private static int findAnchorIndex(List<TimelineEvent> ordered, String anchorText) {
        if (anchorText == null || anchorText.isBlank()) return -1;
        String needle = anchorText.trim().toLowerCase(Locale.ROOT);
        Instant needleInstant = parseFlexibleInstant(anchorText);

        // 1. Exact ID or label match
        for (int i = 0; i < ordered.size(); i++) {
            TimelineEvent ev = ordered.get(i);
            if (ev.id() != null && ev.id().equalsIgnoreCase(needle)) return i;
            if (ev.label() != null && ev.label().equalsIgnoreCase(needle)) return i;
            if (needleInstant != null && ev.timestamp() != null && ev.timestamp().equals(needleInstant)) return i;
        }
        // 2. Substring match on label or ID (prefer latest matching event)
        for (int i = ordered.size() - 1; i >= 0; i--) {
            TimelineEvent ev = ordered.get(i);
            String label = ev.label() == null ? "" : ev.label().toLowerCase(Locale.ROOT);
            String id = ev.id() == null ? "" : ev.id().toLowerCase(Locale.ROOT);
            if (label.contains(needle) || id.contains(needle)
                    || (needle.length() >= 4 && !label.isEmpty() && needle.contains(label))) {
                return i;
            }
        }
        // 3. Token overlap fallback
        String[] tokens = needle.split("[^a-z0-9]+");
        int bestIdx = -1;
        int bestScore = 0;
        for (int i = 0; i < ordered.size(); i++) {
            TimelineEvent ev = ordered.get(i);
            String hay = ((ev.label() == null ? "" : ev.label()) + " " + (ev.id() == null ? "" : ev.id()))
                    .toLowerCase(Locale.ROOT);
            int score = 0;
            for (String tok : tokens) {
                if (tok.length() >= 2 && hay.contains(tok)) score++;
            }
            if (score > bestScore) {
                bestScore = score;
                bestIdx = i;
            }
        }
        return bestScore > 0 ? bestIdx : -1;
    }

    private static int parseCount(String raw) {
        if (raw == null) return 1;
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (WORD_NUMBERS.containsKey(lower)) {
            return WORD_NUMBERS.get(lower);
        }
        try {
            return Math.max(1, Integer.parseInt(lower));
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private static String normalizeUnit(String raw) {
        if (raw == null) return "step";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (lower.endsWith("ies")) return lower.substring(0, lower.length() - 3) + "y";
        if (lower.endsWith("s") && lower.length() > 2) return lower.substring(0, lower.length() - 1);
        return lower;
    }

    private static boolean isCalendarUnit(String unit) {
        return switch (unit) {
            case "hour", "day", "week", "month", "year" -> true;
            default -> false;
        };
    }

    private static Duration durationFor(int amount, String unit) {
        return switch (unit) {
            case "hour" -> Duration.ofHours(amount);
            case "day" -> Duration.ofDays(amount);
            case "week" -> Duration.ofDays(7L * amount);
            case "month" -> Duration.ofDays(30L * amount);
            case "year" -> Duration.ofDays(365L * amount);
            default -> Duration.ofDays(amount);
        };
    }

    private static String cleanAnchor(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim();
        cleaned = cleaned.replaceAll("^(?i)(?:the\\s+|commit\\s+|revision\\s+|version\\s+|event\\s+)", "");
        cleaned = cleaned.replaceAll("[\\s\"'`]+$", "").replaceAll("^[\\s\"'`]+", "");
        return cleaned.trim();
    }

    private static String describeEvent(TimelineEvent ev) {
        if (ev == null) return "unknown";
        String ts = ev.timestamp() != null ? " (" + ev.timestamp() + ")" : "";
        return "'" + ev.label() + "'" + ts;
    }

    private static String replaceSpanWithTarget(String original, String span, String targetDesc) {
        if (span == null || span.isBlank()) {
            return original + " [at " + targetDesc + "]";
        }
        int idx = original.indexOf(span);
        if (idx < 0) {
            return original + " [at " + targetDesc + "]";
        }
        String replaced = original.substring(0, idx) + targetDesc + original.substring(idx + span.length());
        return replaced.replaceAll("\\s{2,}", " ").trim();
    }

    private static Instant extractTimestampFromAttributes(Map<String, Object> attrs) {
        if (attrs == null || attrs.isEmpty()) return null;
        for (String key : TIMESTAMP_ATTRIBUTE_KEYS) {
            Object val = attrs.get(key);
            if (val != null) {
                Instant parsed = parseFlexibleInstant(String.valueOf(val));
                if (parsed != null) return parsed;
            }
        }
        return null;
    }

    private static Instant extractIsoDateFromText(String text) {
        if (text == null || text.isBlank()) return null;
        Matcher m = ISO_DATE_PATTERN.matcher(text);
        if (m.find()) {
            return parseFlexibleInstant(m.group(1));
        }
        return null;
    }

    static Instant parseFlexibleInstant(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        try {
            return Instant.parse(trimmed);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDate.parse(trimmed).atStartOfDay(ZoneOffset.UTC).toInstant();
        } catch (DateTimeParseException ignored) {
        }
        Matcher m = ISO_DATE_PATTERN.matcher(trimmed);
        if (m.find()) {
            String candidate = m.group(1);
            if (!candidate.equals(trimmed)) {
                return parseFlexibleInstant(candidate);
            }
        }
        return null;
    }

    private static void copyStringAttrs(Map<String, Object> src, Map<String, String> dst) {
        if (src == null || src.isEmpty()) return;
        for (Map.Entry<String, Object> entry : src.entrySet()) {
            if (entry.getValue() != null && dst.size() < 8) {
                String v = String.valueOf(entry.getValue());
                if (v.length() <= 160) {
                    dst.putIfAbsent(entry.getKey(), v);
                }
            }
        }
    }
}
