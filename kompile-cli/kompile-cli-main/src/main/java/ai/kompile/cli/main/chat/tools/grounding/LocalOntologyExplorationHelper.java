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

import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local offline semantic-layer ontology actions for {@link LocalGraphEnhancedDispatcher}:
 * {@code ontology_readiness}, {@code search_terms}, {@code get_term}, {@code find_concept_path},
 * and {@code check_answerable} over a folder-local {@link UnifiedGraph} archive.
 */
final class LocalOntologyExplorationHelper {

    private static final Set<String> STOPWORDS = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "by", "can", "could", "did", "do", "does",
            "for", "from", "get", "had", "has", "have", "how", "in", "is", "it", "its", "last",
            "list", "many", "more", "most", "much", "of", "on", "or", "per", "show", "some",
            "tell", "than", "that", "the", "their", "them", "there", "these", "they", "this",
            "those", "to", "top", "total", "was", "we", "were", "what", "when", "where", "which",
            "who", "why", "will", "with", "would", "all", "any", "each", "between", "during");
    private static final Pattern WORD_TOKEN = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{2,}");

    private LocalOntologyExplorationHelper() {}

    static ToolResult readiness(UnifiedGraph graph, ObjectMapper mapper) throws Exception {
        Map<String, List<GraphEntity>> byType = indexEntitiesByType(graph);
        Set<String> relTypes = new LinkedHashSet<>();
        for (GraphRelation r : graph.relations()) {
            if (r.type() != null && !r.type().isBlank()) relTypes.add(r.type());
        }
        boolean hasEntities = !graph.entities().isEmpty();
        boolean hasTypes = !byType.isEmpty();

        ObjectNode out = mapper.createObjectNode();
        out.put("mode", "local");
        out.put("ready", hasEntities && hasTypes);
        out.put("ontologyBound", hasTypes);
        out.put("entityTypeCount", byType.size());
        out.put("relationshipTypeCount", relTypes.size());
        out.put("graphEntityCount", graph.entities().size());
        out.put("graphRelationCount", graph.relations().size());
        ArrayNode blockers = out.putArray("blockers");
        if (!hasEntities) blockers.add("Local knowledge graph has no entities yet. Crawl or import sources first.");
        if (!hasTypes) blockers.add("No entity types are declared in the local graph.");
        return ToolResult.success("ontology_readiness",
                mapper.writerWithDefaultPrettyPrinter().writeValueAsString(out),
                Map.of("ready", hasEntities && hasTypes, "entityTypeCount", byType.size()));
    }

    static ToolResult searchTerms(UnifiedGraph graph, JsonNode params, ObjectMapper mapper) throws Exception {
        String query = params.path("query").asText("").trim().toLowerCase(Locale.ROOT);
        int limit = params.path("limit").asInt(50);
        Map<String, List<GraphEntity>> byType = indexEntitiesByType(graph);

        List<Map.Entry<String, List<GraphEntity>>> matched = new ArrayList<>();
        for (Map.Entry<String, List<GraphEntity>> entry : byType.entrySet()) {
            String type = entry.getKey();
            if (query.isEmpty() || type.toLowerCase(Locale.ROOT).contains(query)) {
                matched.add(entry);
            }
        }
        matched.sort(Comparator.comparingInt((Map.Entry<String, List<GraphEntity>> e) -> e.getValue().size())
                .reversed()
                .thenComparing(Map.Entry::getKey, String.CASE_INSENSITIVE_ORDER));
        if (matched.size() > limit) {
            matched = matched.subList(0, limit);
        }

        ObjectNode out = mapper.createObjectNode();
        out.put("mode", "local");
        out.put("query", query);
        out.put("count", matched.size());
        ArrayNode terms = out.putArray("terms");
        for (Map.Entry<String, List<GraphEntity>> e : matched) {
            ObjectNode t = terms.addObject();
            t.put("name", e.getKey());
            t.put("entityCount", e.getValue().size());
            ArrayNode samples = t.putArray("sampleEntities");
            for (int i = 0; i < Math.min(5, e.getValue().size()); i++) {
                samples.add(e.getValue().get(i).label());
            }
        }
        return ToolResult.success("search_terms",
                mapper.writerWithDefaultPrettyPrinter().writeValueAsString(out),
                Map.of("count", matched.size()));
    }

    static ToolResult getTerm(UnifiedGraph graph, JsonNode params, ObjectMapper mapper) throws Exception {
        String term = params.path("name").asText(params.path("entity_name").asText("")).trim();
        if (term.isEmpty()) {
            return ToolResult.error("name is required for get_term");
        }
        Map<String, List<GraphEntity>> byType = indexEntitiesByType(graph);
        String resolved = resolveType(byType.keySet(), term);
        if (resolved == null) {
            return ToolResult.error("Ontology term not found in local graph: " + term);
        }
        List<GraphEntity> members = byType.getOrDefault(resolved, List.of());
        Set<String> memberIds = new LinkedHashSet<>();
        for (GraphEntity e : members) memberIds.add(e.id());

        Map<String, String> idToType = primaryTypeByEntityId(graph);
        Set<String> relatedSummary = new LinkedHashSet<>();
        for (GraphRelation r : graph.relations()) {
            if (memberIds.contains(r.sourceId())) {
                String tgtType = idToType.getOrDefault(r.targetId(), "Entity");
                relatedSummary.add("OUTBOUND " + r.type() + " -> " + tgtType);
            } else if (memberIds.contains(r.targetId())) {
                String srcType = idToType.getOrDefault(r.sourceId(), "Entity");
                relatedSummary.add("INBOUND " + r.type() + " <- " + srcType);
            }
        }

        ObjectNode out = mapper.createObjectNode();
        out.put("mode", "local");
        out.put("name", resolved);
        out.put("entityCount", members.size());
        ArrayNode samples = out.putArray("sampleEntities");
        for (int i = 0; i < Math.min(10, members.size()); i++) {
            samples.add(members.get(i).label());
        }
        ArrayNode rels = out.putArray("relationships");
        for (String rs : relatedSummary) rels.add(rs);
        return ToolResult.success("get_term",
                mapper.writerWithDefaultPrettyPrinter().writeValueAsString(out),
                Map.of("name", resolved, "entityCount", members.size()));
    }

    static ToolResult findConceptPath(UnifiedGraph graph, JsonNode params, ObjectMapper mapper) throws Exception {
        String from = params.path("from_node_id").asText(params.path("subject_type").asText("")).trim();
        String to = params.path("to_node_id").asText(params.path("object_type").asText("")).trim();
        if (from.isEmpty() || to.isEmpty()) {
            return ToolResult.error("from_node_id (or subject_type) and to_node_id (or object_type) are required");
        }
        Map<String, List<GraphEntity>> byType = indexEntitiesByType(graph);
        String start = resolveType(byType.keySet(), from);
        String goal = resolveType(byType.keySet(), to);
        if (start == null || goal == null) {
            return ToolResult.error("Unknown concept term(s): from=" + from + ", to=" + to);
        }

        Map<String, String> idToType = primaryTypeByEntityId(graph);
        Map<String, List<String[]>> adj = new LinkedHashMap<>();
        Set<String> dedup = new LinkedHashSet<>();
        for (GraphRelation r : graph.relations()) {
            String st = idToType.get(r.sourceId());
            String tt = idToType.get(r.targetId());
            if (st == null || tt == null || st.equalsIgnoreCase(tt)) continue;
            String fwdKey = st + "|" + r.type() + "|" + tt;
            if (dedup.add(fwdKey)) {
                adj.computeIfAbsent(st.toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                        .add(new String[]{st, tt, r.type(), "FORWARD"});
                adj.computeIfAbsent(tt.toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                        .add(new String[]{tt, st, r.type(), "REVERSE"});
            }
        }

        ObjectNode out = mapper.createObjectNode();
        out.put("mode", "local");
        out.put("fromTerm", start);
        out.put("toTerm", goal);
        if (start.equalsIgnoreCase(goal)) {
            out.put("found", true);
            out.put("hopCount", 0);
            out.putArray("hops");
            return ToolResult.success("find_concept_path",
                    mapper.writerWithDefaultPrettyPrinter().writeValueAsString(out), Map.of("found", true));
        }

        Deque<String> q = new ArrayDeque<>();
        Map<String, String[]> parent = new LinkedHashMap<>();
        Set<String> visited = new LinkedHashSet<>();
        String startKey = start.toLowerCase(Locale.ROOT);
        String goalKey = goal.toLowerCase(Locale.ROOT);
        q.add(startKey);
        visited.add(startKey);
        boolean found = false;
        while (!q.isEmpty() && !found) {
            String cur = q.poll();
            for (String[] edge : adj.getOrDefault(cur, List.of())) {
                String nxt = edge[1].toLowerCase(Locale.ROOT);
                if (!visited.add(nxt)) continue;
                parent.put(nxt, edge);
                if (nxt.equals(goalKey)) {
                    found = true;
                    break;
                }
                q.add(nxt);
            }
        }

        out.put("found", found);
        ArrayNode hopsNode = out.putArray("hops");
        if (found) {
            List<String[]> rev = new ArrayList<>();
            String cur = goalKey;
            while (!cur.equals(startKey)) {
                String[] hop = parent.get(cur);
                if (hop == null) break;
                rev.add(hop);
                cur = hop[0].toLowerCase(Locale.ROOT);
            }
            out.put("hopCount", rev.size());
            for (int i = rev.size() - 1; i >= 0; i--) {
                String[] h = rev.get(i);
                ObjectNode hn = hopsNode.addObject();
                hn.put("fromTerm", h[0]);
                hn.put("toTerm", h[1]);
                hn.put("relationshipType", h[2]);
                hn.put("direction", h[3]);
            }
        } else {
            out.put("hopCount", 0);
        }
        return ToolResult.success("find_concept_path",
                mapper.writerWithDefaultPrettyPrinter().writeValueAsString(out), Map.of("found", found));
    }

    static ToolResult checkAnswerable(UnifiedGraph graph, JsonNode params, ObjectMapper mapper) throws Exception {
        String question = params.path("query").asText(params.path("text").asText("")).trim();
        if (question.isEmpty()) {
            return ToolResult.error("query (or text) is required for check_answerable");
        }
        Map<String, List<GraphEntity>> byType = indexEntitiesByType(graph);
        Set<String> relTypes = new LinkedHashSet<>();
        for (GraphRelation r : graph.relations()) {
            if (r.type() != null && !r.type().isBlank()) relTypes.add(r.type());
        }
        Set<String> entityNames = new LinkedHashSet<>();
        for (GraphEntity e : graph.entities()) {
            if (e.label() != null && !e.label().isBlank()) entityNames.add(e.label());
        }

        Set<String> concepts = new LinkedHashSet<>();
        Matcher wm = WORD_TOKEN.matcher(question);
        while (wm.find()) {
            String tok = wm.group().toLowerCase(Locale.ROOT);
            if (!STOPWORDS.contains(tok)) concepts.add(tok);
        }

        List<String> matchedTerms = new ArrayList<>();
        List<String> uncovered = new ArrayList<>();
        int matchedCount = 0;
        for (String c : concepts) {
            String norm = normalize(c);
            String singular = singularize(norm);
            boolean hit = false;
            for (String type : byType.keySet()) {
                if (normalize(type).contains(singular)) {
                    matchedTerms.add(type);
                    hit = true;
                    break;
                }
            }
            if (!hit) {
                for (String rel : relTypes) {
                    if (normalize(rel).contains(singular)) {
                        matchedTerms.add(rel);
                        hit = true;
                        break;
                    }
                }
            }
            if (!hit) {
                for (String en : entityNames) {
                    if (normalize(en).contains(norm)) {
                        matchedTerms.add(en);
                        hit = true;
                        break;
                    }
                }
            }
            if (hit) matchedCount++;
            else uncovered.add(c);
        }

        double coverage = concepts.isEmpty() ? 0.0 : (double) matchedCount / concepts.size();
        String verdict = coverage >= 0.7 ? "ANSWERABLE"
                : (coverage >= 0.35 ? "PARTIALLY_ANSWERABLE" : "UNANSWERABLE");

        ObjectNode out = mapper.createObjectNode();
        out.put("mode", "local");
        out.put("question", question);
        out.put("verdict", verdict);
        out.put("coverageScore", Math.round(coverage * 1000.0) / 1000.0);
        ArrayNode mt = out.putArray("matchedTerms");
        new LinkedHashSet<>(matchedTerms).forEach(mt::add);
        ArrayNode uc = out.putArray("uncoveredConcepts");
        uncovered.forEach(uc::add);
        return ToolResult.success("check_answerable",
                mapper.writerWithDefaultPrettyPrinter().writeValueAsString(out),
                Map.of("verdict", verdict, "coverageScore", coverage));
    }

    private static Map<String, List<GraphEntity>> indexEntitiesByType(UnifiedGraph graph) {
        Map<String, List<GraphEntity>> byType = new LinkedHashMap<>();
        for (GraphEntity e : graph.entities()) {
            Set<String> types = e.typeMemberships();
            if (types == null || types.isEmpty()) {
                String fallback = e.type() != null && !e.type().isBlank() ? e.type() : "Entity";
                byType.computeIfAbsent(fallback, k -> new ArrayList<>()).add(e);
            } else {
                for (String t : types) {
                    if (t != null && !t.isBlank()) {
                        byType.computeIfAbsent(t, k -> new ArrayList<>()).add(e);
                    }
                }
            }
        }
        return byType;
    }

    private static Map<String, String> primaryTypeByEntityId(UnifiedGraph graph) {
        Map<String, String> out = new LinkedHashMap<>();
        for (GraphEntity e : graph.entities()) {
            if (e.type() != null && !e.type().isBlank()) {
                out.put(e.id(), e.type());
            } else if (e.typeMemberships() != null && !e.typeMemberships().isEmpty()) {
                out.put(e.id(), e.typeMemberships().iterator().next());
            }
        }
        return out;
    }

    private static String resolveType(Set<String> types, String query) {
        String norm = normalize(query);
        for (String t : types) {
            if (normalize(t).equals(norm)) return t;
        }
        return null;
    }

    private static String normalize(String s) {
        return s.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s_-]+", "");
    }

    private static String singularize(String s) {
        if (s.length() > 4 && s.endsWith("ies")) return s.substring(0, s.length() - 3) + "y";
        if (s.length() > 3 && s.endsWith("s") && !s.endsWith("ss")) return s.substring(0, s.length() - 1);
        return s;
    }
}
