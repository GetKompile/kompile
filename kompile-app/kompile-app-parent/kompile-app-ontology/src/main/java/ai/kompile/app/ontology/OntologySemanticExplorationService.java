/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.app.ontology;

import ai.kompile.app.web.dto.ontology.OwlReasoningResponse;
import ai.kompile.knowledgegraph.domain.GraphNode;
import ai.kompile.knowledgegraph.domain.NodeLevel;
import ai.kompile.knowledgegraph.service.KnowledgeGraphService;
import ai.kompile.process.ontology.CertificationMetadata;
import ai.kompile.process.ontology.EntityTypeDefinition;
import ai.kompile.process.ontology.FieldDefinition;
import ai.kompile.process.ontology.FieldProfile;
import ai.kompile.process.ontology.JoinEvidence;
import ai.kompile.process.ontology.MetricDefinition;
import ai.kompile.process.ontology.OntologySchema;
import ai.kompile.process.ontology.RelationshipTypeDefinition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Curated semantic-layer exploration, readiness, path discovery, and cheap answerability
 * pre-flight over a fact sheet's bound {@link OntologySchema} and knowledge graph.
 */
@Service
public class OntologySemanticExplorationService {

    private static final Set<String> STOPWORDS = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "by", "can", "could", "did", "do", "does",
            "for", "from", "get", "had", "has", "have", "how", "i", "in", "is", "it", "its",
            "last", "list", "many", "me", "more", "most", "much", "my", "of", "on", "or", "our",
            "per", "please", "show", "some", "tell", "than", "that", "the", "their", "them",
            "there", "these", "they", "this", "those", "to", "top", "total", "us", "was", "we",
            "were", "what", "when", "where", "which", "who", "why", "will", "with", "would", "year",
            "month", "week", "day", "between", "over", "under", "during", "across", "each", "all", "any"
    );

    private static final Pattern QUOTED_PHRASE = Pattern.compile("\"([^\"]+)\"|'([^']+)'");
    private static final Pattern WORD_TOKEN = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{1,}");

    public record ReadinessReport(
            long factSheetId,
            boolean ready,
            boolean ontologyBound,
            String ontologyId,
            String ontologyName,
            Integer ontologyVersion,
            int entityTypeCount,
            int relationshipTypeCount,
            int metricCount,
            int graphEntityCount,
            boolean owlConsistent,
            int owlInconsistencyCount,
            int certifiedEntityCount,
            int certifiedMetricCount,
            double certificationRatio,
            List<String> blockers,
            List<String> warnings
    ) {}

    public record TermSummary(
            String name,
            String description,
            List<String> aliases,
            String physicalTableRef,
            String termFamily,
            String parentType,
            String classification,
            boolean certified,
            String generationStatus,
            int fieldCount,
            int metricCount,
            int relationshipCount,
            double matchScore
    ) {}

    public record FieldView(
            String name,
            String type,
            String description,
            boolean primaryKey,
            boolean required,
            String fkReference,
            List<String> enumValues,
            boolean certified,
            boolean pii,
            String piiCategory,
            String physicalColumnRef,
            Boolean unique,
            Boolean allNull,
            Double distinctRatio,
            String detectedDateFormat,
            List<Object> sampleValues
    ) {}

    public record RelatedTermEdge(
            String relationshipType,
            String direction,
            String targetTerm,
            String cardinality,
            boolean transitive,
            boolean certified,
            JoinEvidence joinEvidence
    ) {}

    public record TermDetail(
            String name,
            String description,
            List<String> aliases,
            Map<String, String> localizedLabels,
            String physicalTableRef,
            String termFamily,
            String parentType,
            String classification,
            Boolean junctionTable,
            CertificationMetadata certification,
            List<FieldView> fields,
            List<MetricDefinition> metrics,
            List<RelatedTermEdge> relationships
    ) {}

    public record PathHop(
            String fromTerm,
            String toTerm,
            String relationshipType,
            String direction,
            String cardinality,
            JoinEvidence joinEvidence
    ) {}

    public record ConceptPathResult(
            long factSheetId,
            String fromTerm,
            String toTerm,
            boolean found,
            int hopCount,
            List<PathHop> hops
    ) {}

    public record ConceptMatch(
            String concept,
            String matchedKind,
            String matchedName,
            String ownerTerm,
            double score
    ) {}

    public record AnswerabilityReport(
            long factSheetId,
            String question,
            boolean ontologyBound,
            String verdict,
            double coverageScore,
            List<String> extractedConcepts,
            List<ConceptMatch> matches,
            List<String> matchedTerms,
            List<String> matchedMetrics,
            List<String> uncoveredConcepts,
            String recommendation
    ) {}

    private final GraphOntologyBindingService bindingService;
    private final KnowledgeGraphService knowledgeGraphService;
    private final OwlReasoningService owlReasoningService;

    @Autowired
    public OntologySemanticExplorationService(GraphOntologyBindingService bindingService,
                                              KnowledgeGraphService knowledgeGraphService,
                                              @Autowired(required = false) OwlReasoningService owlReasoningService) {
        this.bindingService = bindingService;
        this.knowledgeGraphService = knowledgeGraphService;
        this.owlReasoningService = owlReasoningService;
    }

    public ReadinessReport checkReadiness(long factSheetId) {
        Optional<OntologySchema> active = bindingService.resolveActiveOntology(factSheetId);
        List<String> blockers = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        List<GraphNode> entities = knowledgeGraphService != null
                ? knowledgeGraphService.getNodesByTypeInFactSheet(factSheetId, NodeLevel.ENTITY)
                : List.of();
        int graphEntityCount = entities != null ? entities.size() : 0;

        if (active.isEmpty()) {
            blockers.add("No ontology schema is bound to factSheetId=" + factSheetId + ".");
            if (graphEntityCount == 0) {
                blockers.add("Knowledge graph has no ENTITY nodes for factSheetId=" + factSheetId + ".");
            }
            return new ReadinessReport(
                    factSheetId, false, false, null, null, null,
                    0, 0, 0, graphEntityCount,
                    true, 0, 0, 0, 0.0, blockers, warnings);
        }

        OntologySchema schema = active.get();
        List<EntityTypeDefinition> entityTypes = schema.getEntityTypes() != null ? schema.getEntityTypes() : List.of();
        List<RelationshipTypeDefinition> rels = schema.getRelationshipTypes() != null ? schema.getRelationshipTypes() : List.of();
        List<MetricDefinition> metrics = schema.getMetrics() != null ? schema.getMetrics() : List.of();

        if (entityTypes.isEmpty()) {
            blockers.add("Bound ontology '" + schema.getName() + "' defines zero entity types.");
        }
        if (graphEntityCount == 0) {
            warnings.add("No graph ENTITY nodes ingested yet (catalog/schema queries still work).");
        }

        boolean owlConsistent = true;
        int owlInconsistencies = 0;
        if (owlReasoningService != null) {
            try {
                OwlReasoningResponse owl = owlReasoningService.reason(factSheetId, false);
                if (owl != null && owl.isReasonerActive()) {
                    owlConsistent = owl.isConsistent();
                    owlInconsistencies = owl.getInconsistencies() != null ? owl.getInconsistencies().size() : 0;
                    if (!owlConsistent) {
                        warnings.add("OWL reasoner detected " + owlInconsistencies + " consistency issue(s).");
                    }
                }
            } catch (Exception e) {
                warnings.add("OWL reasoning check skipped: " + e.getMessage());
            }
        }

        int certifiedEntities = (int) entityTypes.stream()
                .filter(e -> e != null && e.getCertification() != null && e.getCertification().isFullyCertified())
                .count();
        int certifiedMetrics = (int) metrics.stream()
                .filter(m -> m != null && m.getCertification() != null && m.getCertification().isFullyCertified())
                .count();
        int totalCertifiable = entityTypes.size() + metrics.size();
        double certRatio = totalCertifiable == 0
                ? 0.0 : (double) (certifiedEntities + certifiedMetrics) / totalCertifiable;
        if (totalCertifiable > 0 && certifiedEntities + certifiedMetrics == 0) {
            warnings.add("No entity types or metrics are expert-certified yet; answers rely on draft definitions.");
        }

        boolean ready = blockers.isEmpty();
        return new ReadinessReport(
                factSheetId,
                ready,
                true,
                schema.getId(),
                schema.getName(),
                schema.getVersion(),
                entityTypes.size(),
                rels.size(),
                metrics.size(),
                graphEntityCount,
                owlConsistent,
                owlInconsistencies,
                certifiedEntities,
                certifiedMetrics,
                certRatio,
                blockers,
                warnings);
    }

    public List<TermSummary> searchTerms(long factSheetId, String query, int limit) {
        OntologySchema schema = requireBoundSchema(factSheetId);
        int capped = limit <= 0 ? 50 : Math.min(limit, 500);
        String needle = query != null ? query.trim().toLowerCase(Locale.ROOT) : "";
        Set<String> tokens = tokenize(needle);

        List<TermSummary> results = new ArrayList<>();
        if (schema.getEntityTypes() == null) {
            return results;
        }
        for (EntityTypeDefinition et : schema.getEntityTypes()) {
            if (et == null || isBlank(et.getName())) continue;
            double score = needle.isEmpty() ? 1.0 : scoreEntity(et, schema, needle, tokens);
            if (score <= 0.0) continue;
            int metricCount = countMetricsFor(schema, et.getName());
            int relCount = countRelationshipsFor(schema, et.getName());
            boolean certified = et.getCertification() != null && et.getCertification().isFullyCertified();
            String genStatus = et.getCertification() != null && et.getCertification().getGenerationStatus() != null
                    ? et.getCertification().getGenerationStatus().name() : null;
            results.add(new TermSummary(
                    et.getName(),
                    et.getDescription(),
                    et.getAliases() != null ? et.getAliases() : List.of(),
                    et.getPhysicalTableRef(),
                    et.getTermFamily(),
                    et.getParentType(),
                    et.getClassification() != null ? et.getClassification().name() : null,
                    certified,
                    genStatus,
                    et.getFields() != null ? et.getFields().size() : 0,
                    metricCount,
                    relCount,
                    score));
        }

        results.sort(Comparator
                .comparingDouble(TermSummary::matchScore).reversed()
                .thenComparing(TermSummary::certified, Comparator.reverseOrder())
                .thenComparing(TermSummary::name, String.CASE_INSENSITIVE_ORDER));
        return results.size() > capped ? results.subList(0, capped) : results;
    }

    public TermDetail getTermDetail(long factSheetId, String termName) {
        OntologySchema schema = requireBoundSchema(factSheetId);
        EntityTypeDefinition et = resolveEntity(schema, termName);
        if (et == null) {
            throw new NoSuchElementException("Ontology term not found: " + termName);
        }

        List<FieldView> fieldViews = new ArrayList<>();
        if (et.getFields() != null) {
            for (FieldDefinition f : et.getFields()) {
                if (f == null) continue;
                FieldProfile p = f.getProfile();
                boolean isPii = p != null && Boolean.TRUE.equals(p.getPii());
                // Never expose sample values of PII-tagged columns through semantic exploration
                List<Object> safeSamples = (!isPii && p != null && p.getSampleValues() != null)
                        ? p.getSampleValues() : List.of();
                fieldViews.add(new FieldView(
                        f.getName(),
                        f.getType() != null ? f.getType().name() : "STRING",
                        f.getDescription(),
                        f.isPrimaryKey(),
                        f.isRequired(),
                        f.getFkReference(),
                        f.getEnumValues() != null ? f.getEnumValues() : List.of(),
                        f.getCertification() != null && f.getCertification().isFullyCertified(),
                        isPii,
                        p != null ? p.getPiiCategory() : null,
                        p != null ? p.getPhysicalColumnRef() : null,
                        p != null ? p.getUnique() : null,
                        p != null ? p.getAllNull() : null,
                        p != null ? p.getDistinctRatio() : null,
                        p != null ? p.getDetectedDateFormat() : null,
                        safeSamples));
            }
        }

        List<MetricDefinition> ownedMetrics = new ArrayList<>();
        if (schema.getMetrics() != null) {
            for (MetricDefinition m : schema.getMetrics()) {
                if (m != null && et.getName().equalsIgnoreCase(m.getEntityType())) {
                    ownedMetrics.add(m);
                }
            }
        }

        List<RelatedTermEdge> edges = new ArrayList<>();
        if (schema.getRelationshipTypes() != null) {
            for (RelationshipTypeDefinition r : schema.getRelationshipTypes()) {
                if (r == null) continue;
                if (et.getName().equalsIgnoreCase(r.getSourceEntityType())) {
                    edges.add(new RelatedTermEdge(
                            r.getType(),
                            "OUTBOUND",
                            r.getTargetEntityType(),
                            r.getCardinality() != null ? r.getCardinality().name() : null,
                            r.isTransitive(),
                            r.getCertification() != null && r.getCertification().isFullyCertified(),
                            r.getJoinEvidence()));
                } else if (et.getName().equalsIgnoreCase(r.getTargetEntityType())) {
                    edges.add(new RelatedTermEdge(
                            r.getType(),
                            "INBOUND",
                            r.getSourceEntityType(),
                            r.getCardinality() != null ? r.getCardinality().name() : null,
                            r.isTransitive(),
                            r.getCertification() != null && r.getCertification().isFullyCertified(),
                            r.getJoinEvidence()));
                }
            }
        }

        return new TermDetail(
                et.getName(),
                et.getDescription(),
                et.getAliases() != null ? et.getAliases() : List.of(),
                et.getLocalizedLabels() != null ? et.getLocalizedLabels() : Map.of(),
                et.getPhysicalTableRef(),
                et.getTermFamily(),
                et.getParentType(),
                et.getClassification() != null ? et.getClassification().name() : null,
                et.getJunctionTable(),
                et.getCertification(),
                fieldViews,
                ownedMetrics,
                edges);
    }

    public ConceptPathResult findConceptPath(long factSheetId, String fromTerm, String toTerm) {
        OntologySchema schema = requireBoundSchema(factSheetId);
        EntityTypeDefinition start = resolveEntity(schema, fromTerm);
        EntityTypeDefinition goal = resolveEntity(schema, toTerm);
        if (start == null) {
            throw new NoSuchElementException("Start term not found: " + fromTerm);
        }
        if (goal == null) {
            throw new NoSuchElementException("Target term not found: " + toTerm);
        }
        if (start.getName().equalsIgnoreCase(goal.getName())) {
            return new ConceptPathResult(factSheetId, start.getName(), goal.getName(), true, 0, List.of());
        }

        Map<String, List<PathHop>> adjacency = buildAdjacency(schema);
        Deque<String> queue = new ArrayDeque<>();
        Map<String, PathHop> parentHop = new LinkedHashMap<>();
        Set<String> visited = new LinkedHashSet<>();

        String startKey = start.getName().toLowerCase(Locale.ROOT);
        String goalKey = goal.getName().toLowerCase(Locale.ROOT);
        queue.add(startKey);
        visited.add(startKey);

        while (!queue.isEmpty()) {
            String cur = queue.poll();
            List<PathHop> neighbors = adjacency.getOrDefault(cur, List.of());
            for (PathHop hop : neighbors) {
                String nextKey = hop.toTerm().toLowerCase(Locale.ROOT);
                if (!visited.add(nextKey)) continue;
                parentHop.put(nextKey, hop);
                if (nextKey.equals(goalKey)) {
                    List<PathHop> path = reconstructPath(parentHop, startKey, goalKey);
                    return new ConceptPathResult(factSheetId, start.getName(), goal.getName(), true, path.size(), path);
                }
                queue.add(nextKey);
            }
        }
        return new ConceptPathResult(factSheetId, start.getName(), goal.getName(), false, 0, List.of());
    }

    public AnswerabilityReport checkAnswerable(long factSheetId, String question) {
        if (isBlank(question)) {
            throw new IllegalArgumentException("question is required");
        }
        Optional<OntologySchema> active = bindingService.resolveActiveOntology(factSheetId);
        if (active.isEmpty()) {
            return new AnswerabilityReport(
                    factSheetId, question, false, "UNANSWERABLE", 0.0,
                    List.of(), List.of(), List.of(), List.of(), List.of(),
                    "No ontology is bound to factSheetId=" + factSheetId + ". Bind or derive an ontology first.");
        }
        OntologySchema schema = active.get();
        List<String> concepts = extractQuestionConcepts(question);
        if (concepts.isEmpty()) {
            return new AnswerabilityReport(
                    factSheetId, question, true, "PARTIALLY_ANSWERABLE", 0.5,
                    List.of(), List.of(), List.of(), List.of(), List.of(),
                    "Question has no distinct domain terms; clarify which concepts or metrics you need.");
        }

        // Optional graph entity titles for value-level grounding
        Set<String> graphEntityTitles = new LinkedHashSet<>();
        if (knowledgeGraphService != null) {
            List<GraphNode> nodes = knowledgeGraphService.getNodesByTypeInFactSheet(factSheetId, NodeLevel.ENTITY);
            if (nodes != null) {
                int limit = Math.min(nodes.size(), 2000);
                for (int i = 0; i < limit; i++) {
                    GraphNode n = nodes.get(i);
                    if (n != null && !isBlank(n.getTitle())) {
                        graphEntityTitles.add(n.getTitle().trim());
                    }
                }
            }
        }

        List<ConceptMatch> matches = new ArrayList<>();
        Set<String> matchedTerms = new LinkedHashSet<>();
        Set<String> matchedMetrics = new LinkedHashSet<>();
        List<String> uncovered = new ArrayList<>();

        for (String concept : concepts) {
            ConceptMatch best = matchConcept(concept, schema, graphEntityTitles);
            if (best != null) {
                matches.add(best);
                if ("METRIC".equals(best.matchedKind())) {
                    matchedMetrics.add(best.matchedName());
                }
                if (!isBlank(best.ownerTerm())) {
                    matchedTerms.add(best.ownerTerm());
                }
            } else {
                uncovered.add(concept);
            }
        }

        double coverage = (double) matches.size() / concepts.size();
        String verdict;
        String recommendation;
        if (coverage >= 0.7d) {
            verdict = "ANSWERABLE";
            recommendation = "Ontology covers the question concepts; proceed with grounded query or reasoning.";
        } else if (coverage >= 0.35d) {
            verdict = "PARTIALLY_ANSWERABLE";
            recommendation = "Some concepts are uncovered (" + String.join(", ", uncovered)
                    + "). Clarify scope or map those concepts in the ontology before answering.";
        } else {
            verdict = "UNANSWERABLE";
            recommendation = "Ontology does not cover: " + String.join(", ", uncovered)
                    + ". Connect the missing data source or define these terms/metrics first.";
        }

        return new AnswerabilityReport(
                factSheetId,
                question,
                true,
                verdict,
                Math.round(coverage * 1000.0) / 1000.0,
                concepts,
                matches,
                new ArrayList<>(matchedTerms),
                new ArrayList<>(matchedMetrics),
                uncovered,
                recommendation);
    }

    // ── Internals ────────────────────────────────────────────────────────────────

    private OntologySchema requireBoundSchema(long factSheetId) {
        return bindingService.resolveActiveOntology(factSheetId)
                .orElseThrow(() -> new NoSuchElementException(
                        "No ontology is bound to factSheetId=" + factSheetId));
    }

    private EntityTypeDefinition resolveEntity(OntologySchema schema, String nameOrAlias) {
        if (schema == null || schema.getEntityTypes() == null || isBlank(nameOrAlias)) {
            return null;
        }
        String norm = normalize(nameOrAlias);
        for (EntityTypeDefinition et : schema.getEntityTypes()) {
            if (et == null || isBlank(et.getName())) continue;
            if (normalize(et.getName()).equals(norm)) return et;
            if (et.getPhysicalTableRef() != null && normalize(et.getPhysicalTableRef()).equals(norm)) return et;
            if (et.getAliases() != null) {
                for (String alias : et.getAliases()) {
                    if (alias != null && normalize(alias).equals(norm)) return et;
                }
            }
        }
        return null;
    }

    private double scoreEntity(EntityTypeDefinition et, OntologySchema schema, String needle, Set<String> tokens) {
        String nameLower = et.getName().toLowerCase(Locale.ROOT);
        if (nameLower.equals(needle)) return 1.0;
        double score = 0.0;
        if (nameLower.contains(needle)) score = Math.max(score, 0.9);
        if (et.getAliases() != null) {
            for (String a : et.getAliases()) {
                if (a != null && a.toLowerCase(Locale.ROOT).equals(needle)) score = Math.max(score, 0.95);
                else if (a != null && a.toLowerCase(Locale.ROOT).contains(needle)) score = Math.max(score, 0.8);
            }
        }
        if (et.getPhysicalTableRef() != null && et.getPhysicalTableRef().toLowerCase(Locale.ROOT).contains(needle)) {
            score = Math.max(score, 0.75);
        }
        if (et.getDescription() != null && et.getDescription().toLowerCase(Locale.ROOT).contains(needle)) {
            score = Math.max(score, 0.65);
        }
        if (et.getFields() != null) {
            for (FieldDefinition f : et.getFields()) {
                if (f != null && f.getName() != null && f.getName().toLowerCase(Locale.ROOT).contains(needle)) {
                    score = Math.max(score, 0.6);
                }
            }
        }
        if (schema.getMetrics() != null) {
            for (MetricDefinition m : schema.getMetrics()) {
                if (m != null && et.getName().equalsIgnoreCase(m.getEntityType())
                        && m.getName() != null && m.getName().toLowerCase(Locale.ROOT).contains(needle)) {
                    score = Math.max(score, 0.7);
                }
            }
        }
        if (score == 0.0 && !tokens.isEmpty()) {
            String corpus = buildEntitySearchText(et);
            int hits = 0;
            for (String t : tokens) {
                if (corpus.contains(t)) hits++;
            }
            if (hits > 0) {
                score = 0.5 * ((double) hits / tokens.size());
            }
        }
        return score;
    }

    private String buildEntitySearchText(EntityTypeDefinition et) {
        StringBuilder sb = new StringBuilder();
        if (et.getName() != null) sb.append(et.getName()).append(' ');
        if (et.getDescription() != null) sb.append(et.getDescription()).append(' ');
        if (et.getPhysicalTableRef() != null) sb.append(et.getPhysicalTableRef()).append(' ');
        if (et.getAliases() != null) {
            for (String a : et.getAliases()) sb.append(a).append(' ');
        }
        if (et.getFields() != null) {
            for (FieldDefinition f : et.getFields()) {
                if (f != null) {
                    if (f.getName() != null) sb.append(f.getName()).append(' ');
                    if (f.getDescription() != null) sb.append(f.getDescription()).append(' ');
                }
            }
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private int countMetricsFor(OntologySchema schema, String entityName) {
        if (schema.getMetrics() == null) return 0;
        int c = 0;
        for (MetricDefinition m : schema.getMetrics()) {
            if (m != null && entityName.equalsIgnoreCase(m.getEntityType())) c++;
        }
        return c;
    }

    private int countRelationshipsFor(OntologySchema schema, String entityName) {
        if (schema.getRelationshipTypes() == null) return 0;
        int c = 0;
        for (RelationshipTypeDefinition r : schema.getRelationshipTypes()) {
            if (r != null && (entityName.equalsIgnoreCase(r.getSourceEntityType())
                    || entityName.equalsIgnoreCase(r.getTargetEntityType()))) {
                c++;
            }
        }
        return c;
    }

    private Map<String, List<PathHop>> buildAdjacency(OntologySchema schema) {
        Map<String, List<PathHop>> adj = new LinkedHashMap<>();
        if (schema.getRelationshipTypes() == null) return adj;
        // Sort verified / declared relationships first so BFS prefers reliable join paths
        List<RelationshipTypeDefinition> ordered = new ArrayList<>(schema.getRelationshipTypes());
        ordered.sort(Comparator.comparingInt(OntologySemanticExplorationService::edgePriority).reversed());

        for (RelationshipTypeDefinition r : ordered) {
            if (r == null || isBlank(r.getSourceEntityType()) || isBlank(r.getTargetEntityType())) continue;
            if (r.getJoinEvidence() != null && Boolean.FALSE.equals(r.getJoinEvidence().getUseInJoinPaths())) {
                continue;
            }
            String card = r.getCardinality() != null ? r.getCardinality().name() : null;
            adj.computeIfAbsent(r.getSourceEntityType().toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                    .add(new PathHop(r.getSourceEntityType(), r.getTargetEntityType(),
                            r.getType(), "FORWARD", card, r.getJoinEvidence()));
            adj.computeIfAbsent(r.getTargetEntityType().toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                    .add(new PathHop(r.getTargetEntityType(), r.getSourceEntityType(),
                            r.getType(), "REVERSE", card, r.getJoinEvidence()));
        }
        return adj;
    }

    private static int edgePriority(RelationshipTypeDefinition r) {
        if (r == null) return 0;
        int score = 0;
        if (r.getCertification() != null && r.getCertification().isFullyCertified()) score += 4;
        if (r.getJoinEvidence() != null) {
            if (r.getJoinEvidence().getMethod() == JoinEvidence.JoinDiscoveryMethod.DECLARED) score += 3;
            if (Boolean.TRUE.equals(r.getJoinEvidence().getJoinVerified())) score += 2;
        }
        return score;
    }

    private List<PathHop> reconstructPath(Map<String, PathHop> parentHop, String startKey, String goalKey) {
        List<PathHop> reversed = new ArrayList<>();
        String cur = goalKey;
        while (!cur.equals(startKey)) {
            PathHop hop = parentHop.get(cur);
            if (hop == null) break;
            reversed.add(hop);
            cur = hop.fromTerm().toLowerCase(Locale.ROOT);
        }
        List<PathHop> forward = new ArrayList<>(reversed.size());
        for (int i = reversed.size() - 1; i >= 0; i--) {
            forward.add(reversed.get(i));
        }
        return forward;
    }

    static List<String> extractQuestionConcepts(String question) {
        Set<String> concepts = new LinkedHashSet<>();
        Matcher qm = QUOTED_PHRASE.matcher(question);
        while (qm.find()) {
            String phrase = qm.group(1) != null ? qm.group(1) : qm.group(2);
            if (!isBlank(phrase)) concepts.add(phrase.trim());
        }
        Matcher wm = WORD_TOKEN.matcher(question);
        while (wm.find()) {
            String tok = wm.group();
            String lower = tok.toLowerCase(Locale.ROOT);
            if (STOPWORDS.contains(lower) || lower.length() < 3) continue;
            concepts.add(lower);
        }
        return new ArrayList<>(concepts);
    }

    private ConceptMatch matchConcept(String concept, OntologySchema schema, Set<String> graphEntityTitles) {
        String norm = normalize(concept);
        String singular = singularize(norm);

        // 1. Metrics
        if (schema.getMetrics() != null) {
            for (MetricDefinition m : schema.getMetrics()) {
                if (m == null || isBlank(m.getName())) continue;
                String mn = normalize(m.getName());
                if (mn.equals(norm) || mn.contains(norm) || mn.contains(singular)
                        || (!isBlank(m.getDescription()) && m.getDescription().toLowerCase(Locale.ROOT).contains(concept.toLowerCase(Locale.ROOT)))) {
                    return new ConceptMatch(concept, "METRIC", m.getName(), m.getEntityType(), 1.0);
                }
            }
        }

        // 2. Entity types & aliases
        if (schema.getEntityTypes() != null) {
            for (EntityTypeDefinition et : schema.getEntityTypes()) {
                if (et == null || isBlank(et.getName())) continue;
                String en = normalize(et.getName());
                if (en.equals(norm) || en.equals(singular) || en.contains(singular)) {
                    return new ConceptMatch(concept, "TERM", et.getName(), et.getName(), 1.0);
                }
                if (et.getAliases() != null) {
                    for (String a : et.getAliases()) {
                        if (a != null && (normalize(a).equals(norm) || normalize(a).equals(singular))) {
                            return new ConceptMatch(concept, "TERM_ALIAS", a, et.getName(), 0.95);
                        }
                    }
                }
            }

            // 3. Fields, enum values, and non-PII sample values
            for (EntityTypeDefinition et : schema.getEntityTypes()) {
                if (et == null || et.getFields() == null) continue;
                for (FieldDefinition f : et.getFields()) {
                    if (f == null || isBlank(f.getName())) continue;
                    String fn = normalize(f.getName());
                    if (fn.equals(norm) || fn.equals(singular) || fn.contains(singular)) {
                        return new ConceptMatch(concept, "FIELD", f.getName(), et.getName(), 0.9);
                    }
                    FieldProfile p = f.getProfile();
                    boolean isPii = p != null && Boolean.TRUE.equals(p.getPii());
                    if (!isPii) {
                        if (f.getEnumValues() != null) {
                            for (String ev : f.getEnumValues()) {
                                if (ev != null && ev.equalsIgnoreCase(concept)) {
                                    return new ConceptMatch(concept, "ENUM_VALUE", f.getName() + "=" + ev, et.getName(), 0.85);
                                }
                            }
                        }
                        if (p != null && p.getSampleValues() != null) {
                            for (Object sv : p.getSampleValues()) {
                                if (sv != null && sv.toString().equalsIgnoreCase(concept)) {
                                    return new ConceptMatch(concept, "SAMPLE_VALUE", f.getName() + "=" + sv, et.getName(), 0.85);
                                }
                            }
                        }
                    }
                }
            }
        }

        // 4. Relationships
        if (schema.getRelationshipTypes() != null) {
            for (RelationshipTypeDefinition r : schema.getRelationshipTypes()) {
                if (r != null && !isBlank(r.getType()) && normalize(r.getType()).contains(singular)) {
                    return new ConceptMatch(concept, "RELATIONSHIP", r.getType(), r.getSourceEntityType(), 0.8);
                }
            }
        }

        // 5. Graph entity instances
        for (String title : graphEntityTitles) {
            if (title.equalsIgnoreCase(concept) || normalize(title).contains(norm)) {
                return new ConceptMatch(concept, "GRAPH_ENTITY", title, null, 0.8);
            }
        }
        return null;
    }

    private static Set<String> tokenize(String s) {
        Set<String> out = new LinkedHashSet<>();
        if (isBlank(s)) return out;
        for (String part : s.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (part.length() >= 2 && !STOPWORDS.contains(part)) {
                out.add(part);
            }
        }
        return out;
    }

    private static String normalize(String s) {
        return s.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s_-]+", "");
    }

    private static String singularize(String s) {
        if (s.length() > 4 && s.endsWith("ies")) {
            return s.substring(0, s.length() - 3) + "y";
        }
        if (s.length() > 3 && s.endsWith("s") && !s.endsWith("ss")) {
            return s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
