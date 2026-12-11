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

package ai.kompile.process.ontology;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Portable standards interchange codec for {@link OntologySchema}:
 * <ul>
 *   <li>{@link InterchangeFormat#OSSIE} — Apache Ossie semantic model YAML;</li>
 *   <li>{@link InterchangeFormat#AUTO_ONTOLOGY} — NVIDIA Auto-Ontology {@code data_layer} /
 *       {@code semantic_layer} YAML;</li>
 *   <li>{@link InterchangeFormat#OWL_TURTLE} — OWL 2 / RDFS / SKOS Turtle;</li>
 *   <li>{@link InterchangeFormat#KOMPILE_JSON} — Kompile canonical JSON.</li>
 * </ul>
 * Also provides pre-write identity, path, and certification conflict detection so imports fail
 * closed with structured diagnostics rather than silently merging or clobbering curated edits.
 */
public final class OntologyInterchangeCodec {

    public enum InterchangeFormat {
        OSSIE,
        AUTO_ONTOLOGY,
        OWL_TURTLE,
        KOMPILE_JSON;

        public static InterchangeFormat parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            String norm = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
            return switch (norm) {
                case "OSSIE", "APACHE_OSSIE" -> OSSIE;
                case "AUTO_ONTOLOGY", "AUTOONTOLOGY", "NVIDIA" -> AUTO_ONTOLOGY;
                case "OWL_TURTLE", "TURTLE", "TTL", "OWL" -> OWL_TURTLE;
                case "KOMPILE_JSON", "JSON" -> KOMPILE_JSON;
                default -> throw new IllegalArgumentException("Unsupported ontology format: " + raw);
            };
        }
    }

    public enum ConflictKind {
        DUPLICATE_PAYLOAD_ID,
        NATURAL_NAME_CONFLICT,
        IDENTITY_PATH_MISMATCH,
        CERTIFIED_OVERWRITE
    }

    public record ImportConflict(
            ConflictKind kind,
            String entityType,
            String proposedId,
            List<String> existingIds,
            List<String> path,
            String message
    ) {}

    public record ImportDiffSummary(
            int entitiesAdded,
            int entitiesUpdated,
            int entitiesRemoved,
            int relationshipsAdded,
            int metricsAdded
    ) {}

    public record ImportConflictReport(
            String code,
            List<ImportConflict> conflicts,
            String resolution,
            ImportDiffSummary diff
    ) {
        public boolean hasConflicts() {
            return conflicts != null && !conflicts.isEmpty();
        }
    }

    private static final ObjectMapper JSON_MAPPER = configure(new ObjectMapper());
    private static final ObjectMapper YAML_MAPPER = configure(new ObjectMapper(
            new YAMLFactory().disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)));

    private static ObjectMapper configure(ObjectMapper mapper) {
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        mapper.setSerializationInclusion(JsonInclude.Include.NON_NULL);
        return mapper;
    }

    private OntologyInterchangeCodec() {}

    public static InterchangeFormat detectFormat(String payload) {
        if (payload == null || payload.isBlank()) {
            throw new IllegalArgumentException("Import payload must not be blank");
        }
        String trimmed = payload.trim();
        if (trimmed.startsWith("{")) {
            return InterchangeFormat.KOMPILE_JSON;
        }
        if (trimmed.startsWith("@prefix") || trimmed.contains("owl:Class") || trimmed.contains("owl:Ontology")) {
            return InterchangeFormat.OWL_TURTLE;
        }
        if (trimmed.contains("data_layer:") || trimmed.contains("semantic_layer:")) {
            return InterchangeFormat.AUTO_ONTOLOGY;
        }
        if (trimmed.contains("datasets:")) {
            return InterchangeFormat.OSSIE;
        }
        return InterchangeFormat.OSSIE;
    }

    public static String exportSchema(OntologySchema schema, InterchangeFormat format) throws IOException {
        Objects.requireNonNull(schema, "schema must not be null");
        InterchangeFormat target = format != null ? format : InterchangeFormat.OSSIE;
        return switch (target) {
            case KOMPILE_JSON -> JSON_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(schema);
            case OSSIE -> YAML_MAPPER.writeValueAsString(toOssieMap(schema));
            case AUTO_ONTOLOGY -> YAML_MAPPER.writeValueAsString(toAutoOntologyMap(schema));
            case OWL_TURTLE -> toOwlTurtle(schema);
        };
    }

    public static OntologySchema importSchema(String payload, InterchangeFormat format) throws IOException {
        if (payload == null || payload.isBlank()) {
            throw new IllegalArgumentException("Import payload must not be blank");
        }
        InterchangeFormat resolved = format != null ? format : detectFormat(payload);
        return switch (resolved) {
            case KOMPILE_JSON -> JSON_MAPPER.readValue(payload, OntologySchema.class);
            case OSSIE -> fromOssieMap(readYamlMap(payload));
            case AUTO_ONTOLOGY -> fromAutoOntologyMap(readYamlMap(payload));
            case OWL_TURTLE -> fromOwlTurtle(payload);
        };
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readYamlMap(String yaml) throws IOException {
        Object parsed = YAML_MAPPER.readValue(yaml, Object.class);
        if (!(parsed instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("YAML ontology payload must be a mapping document");
        }
        return (Map<String, Object>) map;
    }

    // ── Conflict detection ───────────────────────────────────────────────────────

    public static ImportConflictReport detectConflicts(
            OntologySchema existing,
            OntologySchema incoming,
            boolean replace,
            boolean allowCertifiedOverwrite) {
        List<ImportConflict> conflicts = new ArrayList<>();

        // 1. Duplicate names/IDs within incoming payload
        Set<String> seenEntities = new LinkedHashSet<>();
        if (incoming.getEntityTypes() != null) {
            for (EntityTypeDefinition et : incoming.getEntityTypes()) {
                if (et == null || isBlank(et.getName())) continue;
                String key = et.getName().trim().toLowerCase(Locale.ROOT);
                if (!seenEntities.add(key)) {
                    conflicts.add(new ImportConflict(
                            ConflictKind.DUPLICATE_PAYLOAD_ID,
                            "EntityType",
                            et.getName(),
                            List.of(et.getName()),
                            List.of("entityTypes", et.getName()),
                            "Duplicate entity type '" + et.getName() + "' inside import payload."));
                }
            }
        }
        Set<String> seenMetrics = new LinkedHashSet<>();
        if (incoming.getMetrics() != null) {
            for (MetricDefinition m : incoming.getMetrics()) {
                if (m == null || isBlank(m.getName())) continue;
                String key = m.getName().trim().toLowerCase(Locale.ROOT);
                if (!seenMetrics.add(key)) {
                    conflicts.add(new ImportConflict(
                            ConflictKind.DUPLICATE_PAYLOAD_ID,
                            "Metric",
                            m.getId() != null ? m.getId() : m.getName(),
                            List.of(m.getName()),
                            List.of("metrics", m.getName()),
                            "Duplicate metric '" + m.getName() + "' inside import payload."));
                }
            }
        }

        int added = 0;
        int updated = 0;
        int removed = 0;
        int relsAdded = 0;
        int metricsAdded = 0;

        Map<String, EntityTypeDefinition> existingByName = new LinkedHashMap<>();
        if (existing != null && existing.getEntityTypes() != null) {
            for (EntityTypeDefinition et : existing.getEntityTypes()) {
                if (et != null && !isBlank(et.getName())) {
                    existingByName.put(et.getName().trim().toLowerCase(Locale.ROOT), et);
                }
            }
        }

        Set<String> incomingNames = new LinkedHashSet<>();
        if (incoming.getEntityTypes() != null) {
            for (EntityTypeDefinition inc : incoming.getEntityTypes()) {
                if (inc == null || isBlank(inc.getName())) continue;
                String key = inc.getName().trim().toLowerCase(Locale.ROOT);
                incomingNames.add(key);
                EntityTypeDefinition cur = existingByName.get(key);
                if (cur == null) {
                    added++;
                    continue;
                }
                updated++;
                if (!isBlank(cur.getPhysicalTableRef()) && !isBlank(inc.getPhysicalTableRef())
                        && !cur.getPhysicalTableRef().equalsIgnoreCase(inc.getPhysicalTableRef())) {
                    conflicts.add(new ImportConflict(
                            ConflictKind.IDENTITY_PATH_MISMATCH,
                            "EntityType",
                            inc.getName(),
                            List.of(cur.getPhysicalTableRef()),
                            List.of("entityTypes", inc.getName(), "physicalTableRef"),
                            "Entity '" + inc.getName() + "' maps to '" + inc.getPhysicalTableRef()
                                    + "' in import, but '" + cur.getPhysicalTableRef() + "' in existing ontology."));
                }
                if (!replace && !Objects.equals(cur.getDescription(), inc.getDescription())
                        && !isBlank(cur.getDescription()) && !isBlank(inc.getDescription())) {
                    conflicts.add(new ImportConflict(
                            ConflictKind.NATURAL_NAME_CONFLICT,
                            "EntityType",
                            inc.getName(),
                            List.of(cur.getName()),
                            List.of("entityTypes", inc.getName()),
                            "Entity '" + inc.getName() + "' already exists with a different definition; set replace=true or reconcile names."));
                }
                if (!allowCertifiedOverwrite && isCertifiedEntityChanged(cur, inc)) {
                    conflicts.add(new ImportConflict(
                            ConflictKind.CERTIFIED_OVERWRITE,
                            "EntityType",
                            inc.getName(),
                            List.of(cur.getName()),
                            List.of("entityTypes", inc.getName()),
                            "Entity '" + inc.getName() + "' is expert-certified in the target ontology; pass allowCertifiedOverwrite=true after review."));
                }
            }
        }

        if (replace && existing != null && existing.getEntityTypes() != null) {
            for (EntityTypeDefinition cur : existing.getEntityTypes()) {
                if (cur == null || isBlank(cur.getName())) continue;
                if (!incomingNames.contains(cur.getName().trim().toLowerCase(Locale.ROOT))) {
                    removed++;
                    if (!allowCertifiedOverwrite && cur.getCertification() != null
                            && cur.getCertification().isProtectedFromAutomatedOverwrite()) {
                        conflicts.add(new ImportConflict(
                                ConflictKind.CERTIFIED_OVERWRITE,
                                "EntityType",
                                cur.getName(),
                                List.of(cur.getName()),
                                List.of("entityTypes", cur.getName()),
                                "Replace import would remove expert-certified entity '" + cur.getName() + "'."));
                    }
                }
            }
        }

        Set<String> existingRels = new LinkedHashSet<>();
        if (existing != null && existing.getRelationshipTypes() != null) {
            for (RelationshipTypeDefinition r : existing.getRelationshipTypes()) {
                if (r != null && !isBlank(r.getType())) {
                    existingRels.add(r.getType().trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        if (incoming.getRelationshipTypes() != null) {
            for (RelationshipTypeDefinition r : incoming.getRelationshipTypes()) {
                if (r != null && !isBlank(r.getType())
                        && !existingRels.contains(r.getType().trim().toLowerCase(Locale.ROOT))) {
                    relsAdded++;
                }
            }
        }

        Set<String> existingMetrics = new LinkedHashSet<>();
        if (existing != null && existing.getMetrics() != null) {
            for (MetricDefinition m : existing.getMetrics()) {
                if (m != null && !isBlank(m.getName())) {
                    existingMetrics.add(m.getName().trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        if (incoming.getMetrics() != null) {
            for (MetricDefinition m : incoming.getMetrics()) {
                if (m != null && !isBlank(m.getName())
                        && !existingMetrics.contains(m.getName().trim().toLowerCase(Locale.ROOT))) {
                    metricsAdded++;
                }
            }
        }

        String resolution = conflicts.isEmpty()
                ? "No conflicts detected."
                : "Export the target ontology, reconcile conflicting IDs/paths or certified definitions, "
                + "or re-run with replace=true / allowCertifiedOverwrite=true after review.";

        return new ImportConflictReport(
                "model_import_conflict",
                conflicts,
                resolution,
                new ImportDiffSummary(added, updated, removed, relsAdded, metricsAdded));
    }

    private static boolean isCertifiedEntityChanged(EntityTypeDefinition cur, EntityTypeDefinition inc) {
        if (cur.getCertification() == null || !cur.getCertification().isProtectedFromAutomatedOverwrite()) {
            return false;
        }
        if (!Objects.equals(cur.getDescription(), inc.getDescription())) return true;
        if (!Objects.equals(cur.getParentType(), inc.getParentType())) return true;
        return false;
    }

    // ── Apache Ossie YAML ────────────────────────────────────────────────────────

    private static Map<String, Object> toOssieMap(OntologySchema schema) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", "1.0");
        root.put("id", schema.getId());
        root.put("name", schema.getName() != null ? schema.getName() : "Kompile Ontology");
        if (schema.getTemplateId() != null) {
            root.put("template_id", schema.getTemplateId());
        }

        List<Map<String, Object>> datasets = new ArrayList<>();
        if (schema.getEntityTypes() != null) {
            for (EntityTypeDefinition et : schema.getEntityTypes()) {
                if (et == null) continue;
                Map<String, Object> ds = new LinkedHashMap<>();
                ds.put("name", et.getName());
                if (et.getPhysicalTableRef() != null) ds.put("source", et.getPhysicalTableRef());
                if (et.getDescription() != null) ds.put("description", et.getDescription());
                if (et.getParentType() != null) ds.put("parent_type", et.getParentType());
                if (et.getTermFamily() != null) ds.put("term_family", et.getTermFamily());
                if (et.getClassification() != null) ds.put("classification", et.getClassification().name());
                if (Boolean.TRUE.equals(et.getJunctionTable())) ds.put("junction_table", true);
                if (et.getAliases() != null && !et.getAliases().isEmpty()) ds.put("aliases", et.getAliases());
                if (et.getCertification() != null) ds.put("certification", certToMap(et.getCertification()));

                List<Map<String, Object>> fields = new ArrayList<>();
                if (et.getFields() != null) {
                    for (FieldDefinition f : et.getFields()) {
                        if (f == null) continue;
                        Map<String, Object> fm = new LinkedHashMap<>();
                        fm.put("name", f.getName());
                        if (f.getType() != null) fm.put("type", f.getType().name());
                        if (f.getDescription() != null) fm.put("description", f.getDescription());
                        if (f.isPrimaryKey()) fm.put("primary_key", true);
                        if (f.isRequired()) fm.put("required", true);
                        if (f.getFkReference() != null) fm.put("fk_reference", f.getFkReference());
                        if (f.getEnumValues() != null && !f.getEnumValues().isEmpty()) {
                            fm.put("enum_values", f.getEnumValues());
                        }
                        if (f.getCertification() != null) fm.put("certification", certToMap(f.getCertification()));
                        if (f.getProfile() != null) {
                            FieldProfile p = f.getProfile();
                            if (p.getPhysicalColumnRef() != null) fm.put("physical_column", p.getPhysicalColumnRef());
                            if (p.getDistinctRatio() != null) fm.put("distinct_ratio", p.getDistinctRatio());
                            if (p.getNullRatio() != null) fm.put("null_ratio", p.getNullRatio());
                            if (p.getUnique() != null) fm.put("unique", p.getUnique());
                            if (p.getAllNull() != null) fm.put("all_null", p.getAllNull());
                            if (p.getDetectedDateFormat() != null) fm.put("date_format", p.getDetectedDateFormat());
                            if (Boolean.TRUE.equals(p.getPii())) fm.put("pii", true);
                            if (p.getPiiCategory() != null) fm.put("pii_category", p.getPiiCategory());
                            if (p.getSampleValues() != null && !p.getSampleValues().isEmpty()) {
                                fm.put("sample_values", p.getSampleValues());
                            }
                        }
                        fields.add(fm);
                    }
                }
                ds.put("fields", fields);
                datasets.add(ds);
            }
        }
        root.put("datasets", datasets);

        List<Map<String, Object>> relationships = new ArrayList<>();
        if (schema.getRelationshipTypes() != null) {
            for (RelationshipTypeDefinition r : schema.getRelationshipTypes()) {
                if (r == null) continue;
                Map<String, Object> rm = new LinkedHashMap<>();
                rm.put("name", r.getType());
                rm.put("from", r.getSourceEntityType());
                rm.put("to", r.getTargetEntityType());
                if (r.getDescription() != null) rm.put("description", r.getDescription());
                if (r.getCardinality() != null) rm.put("cardinality", r.getCardinality().name());
                if (r.isTransitive()) rm.put("transitive", true);
                if (r.getCertification() != null) rm.put("certification", certToMap(r.getCertification()));
                if (r.getJoinEvidence() != null) {
                    JoinEvidence je = r.getJoinEvidence();
                    if (je.getMethod() != null) rm.put("method", je.getMethod().name());
                    if (je.getSourceColumn() != null) rm.put("source_column", je.getSourceColumn());
                    if (je.getTargetColumn() != null) rm.put("target_column", je.getTargetColumn());
                    if (je.getJoinVerified() != null) rm.put("join_verified", je.getJoinVerified());
                    if (je.getContainment() != null) rm.put("containment", je.getContainment());
                    if (je.getUseInJoinPaths() != null) rm.put("use_in_join_paths", je.getUseInJoinPaths());
                    if (je.getRationale() != null) rm.put("rationale", je.getRationale());
                }
                relationships.add(rm);
            }
        }
        if (!relationships.isEmpty()) {
            root.put("relationships", relationships);
        }

        List<Map<String, Object>> metrics = new ArrayList<>();
        if (schema.getMetrics() != null) {
            for (MetricDefinition m : schema.getMetrics()) {
                if (m == null) continue;
                Map<String, Object> mm = new LinkedHashMap<>();
                mm.put("id", m.getId());
                mm.put("name", m.getName());
                mm.put("dataset", m.getEntityType());
                if (m.getDescription() != null) mm.put("description", m.getDescription());
                mm.put("expression", m.getExpression());
                if (m.getDialect() != null) mm.put("dialect", m.getDialect().name());
                if (m.getUnit() != null) mm.put("unit", m.getUnit());
                if (m.getGrain() != null) mm.put("grain", m.getGrain());
                if (m.getNumerator() != null) mm.put("numerator", m.getNumerator());
                if (m.getDenominator() != null) mm.put("denominator", m.getDenominator());
                if (m.getSourceBindings() != null && !m.getSourceBindings().isEmpty()) {
                    mm.put("source_bindings", m.getSourceBindings());
                }
                if (m.getSource() != null) mm.put("source", m.getSource().name());
                if (m.getCertification() != null) mm.put("certification", certToMap(m.getCertification()));
                metrics.add(mm);
            }
        }
        if (!metrics.isEmpty()) {
            root.put("metrics", metrics);
        }
        return root;
    }

    @SuppressWarnings("unchecked")
    private static OntologySchema fromOssieMap(Map<String, Object> root) {
        List<EntityTypeDefinition> entityTypes = new ArrayList<>();
        Object dsObj = root.get("datasets");
        if (dsObj instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> raw)) continue;
                Map<String, Object> ds = (Map<String, Object>) raw;
                List<FieldDefinition> fields = new ArrayList<>();
                Object fObj = ds.get("fields");
                if (fObj instanceof List<?> flist) {
                    for (Object fi : flist) {
                        if (!(fi instanceof Map<?, ?> fraw)) continue;
                        Map<String, Object> fm = (Map<String, Object>) fraw;
                        FieldProfile profile = buildFieldProfileFromMap(fm);
                        fields.add(FieldDefinition.builder()
                                .name(str(fm.get("name")))
                                .type(parseFieldType(str(fm.get("type"))))
                                .description(str(fm.get("description")))
                                .primaryKey(bool(fm.get("primary_key")))
                                .required(bool(fm.get("required")))
                                .fkReference(str(fm.get("fk_reference")))
                                .enumValues(stringList(fm.get("enum_values")))
                                .certification(mapToCert(fm.get("certification")))
                                .profile(profile)
                                .build());
                    }
                }
                entityTypes.add(EntityTypeDefinition.builder()
                        .name(str(ds.get("name")))
                        .physicalTableRef(str(ds.get("source")))
                        .description(str(ds.get("description")))
                        .parentType(str(ds.get("parent_type")))
                        .termFamily(str(ds.get("term_family")))
                        .classification(parseClassification(str(ds.get("classification"))))
                        .junctionTable(ds.containsKey("junction_table") ? bool(ds.get("junction_table")) : null)
                        .aliases(stringList(ds.get("aliases")))
                        .certification(mapToCert(ds.get("certification")))
                        .fields(fields)
                        .build());
            }
        }

        List<RelationshipTypeDefinition> relationships = new ArrayList<>();
        Object relObj = root.get("relationships");
        if (relObj instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> raw)) continue;
                Map<String, Object> rm = (Map<String, Object>) raw;
                JoinEvidence je = buildJoinEvidenceFromMap(rm);
                relationships.add(RelationshipTypeDefinition.builder()
                        .type(str(rm.get("name")))
                        .sourceEntityType(str(rm.get("from")))
                        .targetEntityType(str(rm.get("to")))
                        .description(str(rm.get("description")))
                        .cardinality(parseCardinality(str(rm.get("cardinality"))))
                        .transitive(bool(rm.get("transitive")))
                        .certification(mapToCert(rm.get("certification")))
                        .joinEvidence(je)
                        .build());
            }
        }

        List<MetricDefinition> metrics = new ArrayList<>();
        Object metObj = root.get("metrics");
        if (metObj instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> raw)) continue;
                Map<String, Object> mm = (Map<String, Object>) raw;
                metrics.add(MetricDefinition.builder()
                        .id(str(mm.get("id")))
                        .name(str(mm.get("name")))
                        .entityType(str(mm.get("dataset")))
                        .description(str(mm.get("description")))
                        .expression(str(mm.get("expression")))
                        .dialect(parseMetricDialect(str(mm.get("dialect"))))
                        .unit(str(mm.get("unit")))
                        .grain(str(mm.get("grain")))
                        .numerator(str(mm.get("numerator")))
                        .denominator(str(mm.get("denominator")))
                        .sourceBindings(stringList(mm.get("source_bindings")))
                        .source(parseMetricSource(str(mm.get("source"))))
                        .certification(mapToCert(mm.get("certification")))
                        .build());
            }
        }

        return OntologySchema.builder()
                .id(str(root.get("id")))
                .name(str(root.get("name")))
                .templateId(str(root.get("template_id")))
                .entityTypes(entityTypes)
                .relationshipTypes(relationships)
                .metrics(metrics.isEmpty() ? null : metrics)
                .build();
    }

    // ── NVIDIA Auto-Ontology YAML ────────────────────────────────────────────────

    private static Map<String, Object> toAutoOntologyMap(OntologySchema schema) {
        Map<String, Object> root = new LinkedHashMap<>();

        List<Map<String, Object>> tables = new ArrayList<>();
        List<Map<String, Object>> terms = new ArrayList<>();
        List<Map<String, Object>> foreignKeys = new ArrayList<>();
        List<Map<String, Object>> semanticFks = new ArrayList<>();

        Map<String, String> colIdByKey = new LinkedHashMap<>();
        if (schema.getEntityTypes() != null) {
            for (EntityTypeDefinition et : schema.getEntityTypes()) {
                if (et == null || isBlank(et.getName())) continue;
                String tableId = et.getPhysicalTableRef() != null ? et.getPhysicalTableRef() : et.getName();
                String termId = "term:" + et.getName();

                List<String> pk = new ArrayList<>();
                List<Map<String, Object>> cols = new ArrayList<>();
                List<Map<String, Object>> colAttrs = new ArrayList<>();
                if (et.getFields() != null) {
                    for (FieldDefinition f : et.getFields()) {
                        if (f == null || isBlank(f.getName())) continue;
                        String colId = tableId + "." + f.getName();
                        colIdByKey.put((et.getName() + "." + f.getName()).toLowerCase(Locale.ROOT), colId);
                        if (f.isPrimaryKey()) pk.add(f.getName());

                        Map<String, Object> col = new LinkedHashMap<>();
                        col.put("id", colId);
                        col.put("name", f.getName());
                        col.put("description", f.getDescription() != null ? f.getDescription() : "");
                        col.put("type", f.getType() != null ? f.getType().name() : "STRING");
                        col.put("is_nullable", !f.isRequired());
                        boolean isUnique = f.isPrimaryKey()
                                || (f.getProfile() != null && Boolean.TRUE.equals(f.getProfile().getUnique()));
                        col.put("is_unique", isUnique);
                        if (f.getProfile() != null && f.getProfile().getSampleValues() != null) {
                            col.put("sample_values", f.getProfile().getSampleValues());
                        }
                        cols.add(col);

                        Map<String, Object> ca = new LinkedHashMap<>();
                        ca.put("id", "attr:" + colId);
                        ca.put("name", f.getName());
                        ca.put("description", f.getDescription() != null ? f.getDescription() : "");
                        ca.put("column_id", colId);
                        colAttrs.add(ca);
                    }
                }

                Map<String, Object> table = new LinkedHashMap<>();
                table.put("id", tableId);
                table.put("name", lastSegment(tableId));
                table.put("description", et.getDescription() != null ? et.getDescription() : "");
                table.put("pk", pk);
                table.put("type", Boolean.TRUE.equals(et.getJunctionTable()) ? "junction" : "table");
                table.put("columns", cols);
                tables.add(table);

                Map<String, Object> term = new LinkedHashMap<>();
                term.put("id", termId);
                term.put("name", et.getName());
                term.put("description", et.getDescription() != null ? et.getDescription() : "");
                String genStatus = (et.getCertification() != null
                        && et.getCertification().getGenerationStatus() == CertificationMetadata.GenerationStatus.FALLBACK)
                        ? "fallback" : "generated";
                term.put("generation_status", genStatus);
                term.put("represents", List.of(tableId));
                term.put("columns_attributes", colAttrs);
                terms.add(term);
            }
        }

        if (schema.getRelationshipTypes() != null) {
            for (RelationshipTypeDefinition rel : schema.getRelationshipTypes()) {
                if (rel == null) continue;
                JoinEvidence je = rel.getJoinEvidence();
                String srcCol = je != null && !isBlank(je.getSourceColumn())
                        ? je.getSourceColumn() : rel.getSourceEntityType() + ".id";
                String tgtCol = je != null && !isBlank(je.getTargetColumn())
                        ? je.getTargetColumn() : rel.getTargetEntityType() + ".id";
                if (je != null && je.getMethod() == JoinEvidence.JoinDiscoveryMethod.DECLARED) {
                    foreignKeys.add(Map.of("source_column_id", srcCol, "target_column_id", tgtCol));
                }
                Map<String, Object> sfk = new LinkedHashMap<>();
                sfk.put("column_attribute_id", "attr:" + tgtCol);
                sfk.put("column_id", srcCol);
                sfk.put("use_in_join_paths", je == null || !Boolean.FALSE.equals(je.getUseInJoinPaths()));
                sfk.put("method", je != null && je.getMethod() != null
                        ? je.getMethod().name().toLowerCase(Locale.ROOT) : "manual");
                if (je != null && je.getContainment() != null) sfk.put("containment", je.getContainment());
                if (je != null && je.getJoinVerified() != null) sfk.put("join_verified", je.getJoinVerified());
                sfk.put("rationale", je != null && je.getRationale() != null
                        ? je.getRationale() : rel.getType());
                semanticFks.add(sfk);
            }
        }

        Map<String, Object> sqlAttrs = new LinkedHashMap<>();
        List<Map<String, Object>> manual = new ArrayList<>();
        List<Map<String, Object>> tableMetrics = new ArrayList<>();
        List<Map<String, Object>> history = new ArrayList<>();
        List<Map<String, Object>> bridge = new ArrayList<>();
        if (schema.getMetrics() != null) {
            for (MetricDefinition m : schema.getMetrics()) {
                if (m == null) continue;
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("id", m.getId() != null ? m.getId() : "sql:" + m.getName());
                sm.put("name", m.getName());
                sm.put("description", m.getDescription() != null ? m.getDescription() : "");
                sm.put("sql", m.getExpression() != null ? m.getExpression() : "");
                sm.put("sql_column_is", m.getSourceBindings() != null ? m.getSourceBindings() : List.of());
                sm.put("term_id", m.getEntityType() != null ? "term:" + m.getEntityType() : "");
                MetricDefinition.MetricSource src = m.getSource() != null
                        ? m.getSource() : MetricDefinition.MetricSource.MANUAL;
                switch (src) {
                    case TABLE -> tableMetrics.add(sm);
                    case HISTORY -> history.add(sm);
                    case BRIDGE -> bridge.add(sm);
                    default -> manual.add(sm);
                }
            }
        }
        sqlAttrs.put("manual", manual);
        sqlAttrs.put("table", tableMetrics);
        sqlAttrs.put("sql", history);
        sqlAttrs.put("bridge_table", bridge);

        Map<String, Object> dbSchema = new LinkedHashMap<>();
        dbSchema.put("id", "default_schema");
        dbSchema.put("name", "public");
        dbSchema.put("database_name", schema.getName() != null ? schema.getName() : "kompile");
        dbSchema.put("tables", tables);

        Map<String, Object> db = new LinkedHashMap<>();
        db.put("id", schema.getId() != null ? schema.getId() : "default_db");
        db.put("dialect", "sql");
        db.put("schemas", List.of(dbSchema));

        Map<String, Object> dataLayer = new LinkedHashMap<>();
        dataLayer.put("databases", List.of(db));
        dataLayer.put("foreign_keys", foreignKeys);
        dataLayer.put("joins", List.of());

        Map<String, Object> semanticLayer = new LinkedHashMap<>();
        semanticLayer.put("terms", terms);
        semanticLayer.put("semantic_fks", semanticFks);
        semanticLayer.put("sql_attributes", sqlAttrs);
        semanticLayer.put("custom_analyses", List.of());

        root.put("data_layer", dataLayer);
        root.put("semantic_layer", semanticLayer);
        return root;
    }

    @SuppressWarnings("unchecked")
    private static OntologySchema fromAutoOntologyMap(Map<String, Object> root) {
        Map<String, Map<String, Object>> tableById = new LinkedHashMap<>();
        Map<String, Map<String, Object>> colById = new LinkedHashMap<>();
        String dbName = "Auto-Ontology Import";
        String dbId = null;

        Object dlObj = root.get("data_layer");
        if (dlObj instanceof Map<?, ?> dl) {
            Object dbs = dl.get("databases");
            if (dbs instanceof List<?> dbList) {
                for (Object dbItem : dbList) {
                    if (!(dbItem instanceof Map<?, ?> db)) continue;
                    if (dbId == null) dbId = str(db.get("id"));
                    Object schemas = db.get("schemas");
                    if (schemas instanceof List<?> sList) {
                        for (Object sItem : sList) {
                            if (!(sItem instanceof Map<?, ?> s)) continue;
                            if (!isBlank(str(s.get("database_name")))) {
                                dbName = str(s.get("database_name"));
                            }
                            Object tbls = s.get("tables");
                            if (tbls instanceof List<?> tList) {
                                for (Object tItem : tList) {
                                    if (!(tItem instanceof Map<?, ?> t)) continue;
                                    Map<String, Object> tm = (Map<String, Object>) t;
                                    String tid = str(tm.get("id"));
                                    if (tid != null) tableById.put(tid, tm);
                                    Object cols = tm.get("columns");
                                    if (cols instanceof List<?> cList) {
                                        for (Object cItem : cList) {
                                            if (!(cItem instanceof Map<?, ?> c)) continue;
                                            Map<String, Object> cm = (Map<String, Object>) c;
                                            String cid = str(cm.get("id"));
                                            if (cid != null) colById.put(cid, cm);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        List<EntityTypeDefinition> entityTypes = new ArrayList<>();
        Map<String, String> termNameById = new LinkedHashMap<>();
        Map<String, String> entityByColId = new LinkedHashMap<>();
        Map<String, String> entityByAttrId = new LinkedHashMap<>();

        Object slObj = root.get("semantic_layer");
        if (slObj instanceof Map<?, ?> sl) {
            Object tObj = sl.get("terms");
            if (tObj instanceof List<?> termList) {
                for (Object item : termList) {
                    if (!(item instanceof Map<?, ?> raw)) continue;
                    Map<String, Object> tm = (Map<String, Object>) raw;
                    String termId = str(tm.get("id"));
                    String termName = str(tm.get("name"));
                    if (termId != null && termName != null) {
                        termNameById.put(termId, termName);
                    }
                    List<String> represents = stringList(tm.get("represents"));
                    String tableRef = represents != null && !represents.isEmpty() ? represents.get(0) : null;
                    Map<String, Object> backingTable = tableRef != null ? tableById.get(tableRef) : null;
                    Set<String> pkCols = new LinkedHashSet<>();
                    if (backingTable != null && backingTable.get("pk") instanceof List<?> pks) {
                        for (Object p : pks) {
                            if (p != null) pkCols.add(p.toString().toLowerCase(Locale.ROOT));
                        }
                    }

                    List<FieldDefinition> fields = new ArrayList<>();
                    Object attrs = tm.get("columns_attributes");
                    if (attrs instanceof List<?> attrList) {
                        for (Object ai : attrList) {
                            if (!(ai instanceof Map<?, ?> araw)) continue;
                            Map<String, Object> am = (Map<String, Object>) araw;
                            String colId = str(am.get("column_id"));
                            String attrId = str(am.get("id"));
                            if (colId != null && termName != null) entityByColId.put(colId, termName);
                            if (attrId != null && termName != null) entityByAttrId.put(attrId, termName);
                            Map<String, Object> col = colId != null ? colById.get(colId) : null;
                            String fieldName = str(am.get("name"));
                            if (isBlank(fieldName) && col != null) fieldName = str(col.get("name"));
                            List<Object> samples = col != null && col.get("sample_values") instanceof List<?> sv
                                    ? new ArrayList<>(sv) : null;
                            FieldProfile profile = FieldProfile.builder()
                                    .physicalColumnRef(colId)
                                    .unique(col != null && col.containsKey("is_unique") ? bool(col.get("is_unique")) : null)
                                    .sampleValues(samples)
                                    .build();
                            fields.add(FieldDefinition.builder()
                                    .name(fieldName)
                                    .type(parseFieldType(col != null ? str(col.get("type")) : null))
                                    .description(str(am.get("description")))
                                    .primaryKey(fieldName != null && pkCols.contains(fieldName.toLowerCase(Locale.ROOT)))
                                    .required(col != null && col.containsKey("is_nullable") && !bool(col.get("is_nullable")))
                                    .profile(profile)
                                    .build());
                        }
                    }
                    String gen = str(tm.get("generation_status"));
                    CertificationMetadata cert = "fallback".equalsIgnoreCase(gen)
                            ? CertificationMetadata.fallback(str(tm.get("generation_note")))
                            : CertificationMetadata.generated();
                    entityTypes.add(EntityTypeDefinition.builder()
                            .name(termName)
                            .description(str(tm.get("description")))
                            .physicalTableRef(tableRef)
                            .junctionTable(backingTable != null && "junction".equalsIgnoreCase(str(backingTable.get("type"))))
                            .certification(cert)
                            .fields(fields)
                            .build());
                }
            }

            List<RelationshipTypeDefinition> relationships = new ArrayList<>();
            Object sfks = sl.get("semantic_fks");
            if (sfks instanceof List<?> sfkList) {
                for (Object item : sfkList) {
                    if (!(item instanceof Map<?, ?> raw)) continue;
                    Map<String, Object> sm = (Map<String, Object>) raw;
                    String srcCol = str(sm.get("column_id"));
                    String tgtAttr = str(sm.get("column_attribute_id"));
                    String srcEntity = srcCol != null ? entityByColId.getOrDefault(srcCol, firstSegment(srcCol)) : null;
                    String tgtEntity = tgtAttr != null ? entityByAttrId.getOrDefault(tgtAttr, stripPrefix(tgtAttr, "attr:")) : null;
                    String rationale = str(sm.get("rationale"));
                    String relName = !isBlank(rationale) && rationale.matches("[A-Za-z0-9_]+")
                            ? rationale : "REFERENCES_" + (tgtEntity != null ? tgtEntity.toUpperCase(Locale.ROOT) : "TARGET");
                    JoinEvidence je = JoinEvidence.builder()
                            .method(parseJoinMethod(str(sm.get("method"))))
                            .sourceColumn(srcCol)
                            .targetColumn(stripPrefix(tgtAttr, "attr:"))
                            .joinVerified(sm.containsKey("join_verified") ? bool(sm.get("join_verified")) : null)
                            .containment(dbl(sm.get("containment")))
                            .vectorDistance(dbl(sm.get("vector_distance")))
                            .useInJoinPaths(sm.containsKey("use_in_join_paths") ? bool(sm.get("use_in_join_paths")) : Boolean.TRUE)
                            .rationale(rationale)
                            .build();
                    relationships.add(RelationshipTypeDefinition.builder()
                            .type(relName)
                            .sourceEntityType(srcEntity)
                            .targetEntityType(tgtEntity)
                            .cardinality(Cardinality.MANY_TO_ONE)
                            .joinEvidence(je)
                            .build());
                }
            }

            List<MetricDefinition> metrics = new ArrayList<>();
            Object saObj = sl.get("sql_attributes");
            if (saObj instanceof Map<?, ?> sa) {
                readSqlAttributeBucket(sa.get("manual"), MetricDefinition.MetricSource.MANUAL, termNameById, metrics);
                readSqlAttributeBucket(sa.get("table"), MetricDefinition.MetricSource.TABLE, termNameById, metrics);
                readSqlAttributeBucket(sa.get("sql"), MetricDefinition.MetricSource.HISTORY, termNameById, metrics);
                readSqlAttributeBucket(sa.get("bridge_table"), MetricDefinition.MetricSource.BRIDGE, termNameById, metrics);
            }

            return OntologySchema.builder()
                    .id(dbId)
                    .name(dbName)
                    .entityTypes(entityTypes)
                    .relationshipTypes(relationships)
                    .metrics(metrics.isEmpty() ? null : metrics)
                    .build();
        }

        return OntologySchema.builder()
                .id(dbId)
                .name(dbName)
                .entityTypes(entityTypes)
                .build();
    }

    @SuppressWarnings("unchecked")
    private static void readSqlAttributeBucket(Object bucket, MetricDefinition.MetricSource source,
                                               Map<String, String> termNameById,
                                               List<MetricDefinition> out) {
        if (!(bucket instanceof List<?> list)) return;
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> raw)) continue;
            Map<String, Object> m = (Map<String, Object>) raw;
            String termId = str(m.get("term_id"));
            String entityType = termId != null ? termNameById.getOrDefault(termId, stripPrefix(termId, "term:")) : null;
            out.add(MetricDefinition.builder()
                    .id(str(m.get("id")))
                    .name(str(m.get("name")))
                    .entityType(entityType)
                    .description(str(m.get("description")))
                    .expression(str(m.get("sql")))
                    .dialect(MetricDefinition.MetricDialect.SQL)
                    .sourceBindings(stringList(m.get("sql_column_is")))
                    .source(source)
                    .build());
        }
    }

    // ── OWL / Turtle ─────────────────────────────────────────────────────────────

    private static String toOwlTurtle(OntologySchema schema) {
        StringBuilder sb = new StringBuilder();
        sb.append("@prefix owl: <http://www.w3.org/2002/07/owl#> .\n");
        sb.append("@prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .\n");
        sb.append("@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n");
        sb.append("@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .\n");
        sb.append("@prefix skos: <http://www.w3.org/2004/02/skos/core#> .\n");
        sb.append("@prefix kompile: <urn:kompile:ontology:> .\n\n");

        String ontIri = "kompile:" + iriLocal(schema.getId() != null ? schema.getId() : "default");
        sb.append(ontIri).append(" a owl:Ontology ;\n");
        sb.append("    rdfs:label \"").append(escapeTurtle(schema.getName() != null ? schema.getName() : "Kompile Ontology")).append("\" .\n\n");

        if (schema.getEntityTypes() != null) {
            for (EntityTypeDefinition et : schema.getEntityTypes()) {
                if (et == null || isBlank(et.getName())) continue;
                String cls = "kompile:" + iriLocal(et.getName());
                sb.append(cls).append(" a owl:Class ;\n");
                sb.append("    rdfs:label \"").append(escapeTurtle(et.getName())).append("\"");
                if (!isBlank(et.getDescription())) {
                    sb.append(" ;\n    rdfs:comment \"").append(escapeTurtle(et.getDescription())).append("\"");
                }
                if (!isBlank(et.getParentType())) {
                    sb.append(" ;\n    rdfs:subClassOf kompile:").append(iriLocal(et.getParentType()));
                }
                if (et.getAliases() != null) {
                    for (String alias : et.getAliases()) {
                        if (!isBlank(alias)) {
                            sb.append(" ;\n    skos:altLabel \"").append(escapeTurtle(alias)).append("\"");
                        }
                    }
                }
                sb.append(" .\n");
                if (et.getFields() != null) {
                    for (FieldDefinition f : et.getFields()) {
                        if (f == null || isBlank(f.getName())) continue;
                        String prop = "kompile:" + iriLocal(et.getName() + "_" + f.getName());
                        sb.append(prop).append(" a owl:DatatypeProperty ;\n");
                        sb.append("    rdfs:label \"").append(escapeTurtle(f.getName())).append("\" ;\n");
                        sb.append("    rdfs:domain ").append(cls).append(" ;\n");
                        sb.append("    rdfs:range ").append(toXsdType(f.getType()));
                        if (!isBlank(f.getDescription())) {
                            sb.append(" ;\n    rdfs:comment \"").append(escapeTurtle(f.getDescription())).append("\"");
                        }
                        sb.append(" .\n");
                    }
                }
                sb.append('\n');
            }
        }

        if (schema.getRelationshipTypes() != null) {
            for (RelationshipTypeDefinition r : schema.getRelationshipTypes()) {
                if (r == null || isBlank(r.getType())) continue;
                String prop = "kompile:" + iriLocal(r.getType());
                sb.append(prop).append(" a owl:ObjectProperty");
                if (r.isTransitive()) {
                    sb.append(", owl:TransitiveProperty");
                }
                sb.append(" ;\n    rdfs:label \"").append(escapeTurtle(r.getType())).append("\"");
                if (!isBlank(r.getSourceEntityType())) {
                    sb.append(" ;\n    rdfs:domain kompile:").append(iriLocal(r.getSourceEntityType()));
                }
                if (!isBlank(r.getTargetEntityType())) {
                    sb.append(" ;\n    rdfs:range kompile:").append(iriLocal(r.getTargetEntityType()));
                }
                if (!isBlank(r.getDescription())) {
                    sb.append(" ;\n    rdfs:comment \"").append(escapeTurtle(r.getDescription())).append("\"");
                }
                sb.append(" .\n\n");
            }
        }
        return sb.toString();
    }

    private static final Pattern TTL_BLOCK = Pattern.compile("(?m)^([A-Za-z0-9_:-]+)\\s+a\\s+([^;\\.]+)(.*?)\\.$", Pattern.DOTALL);
    private static final Pattern TTL_LABEL = Pattern.compile("rdfs:label\\s+\"([^\"]+)\"");
    private static final Pattern TTL_COMMENT = Pattern.compile("rdfs:comment\\s+\"([^\"]+)\"");
    private static final Pattern TTL_SUBCLASS = Pattern.compile("rdfs:subClassOf\\s+[A-Za-z0-9_-]+:([A-Za-z0-9_-]+)");
    private static final Pattern TTL_DOMAIN = Pattern.compile("rdfs:domain\\s+[A-Za-z0-9_-]+:([A-Za-z0-9_-]+)");
    private static final Pattern TTL_RANGE = Pattern.compile("rdfs:range\\s+([A-Za-z0-9_-]+):([A-Za-z0-9_-]+)");
    private static final Pattern TTL_ALTLABEL = Pattern.compile("skos:altLabel\\s+\"([^\"]+)\"");

    private static OntologySchema fromOwlTurtle(String ttl) {
        String name = "Imported OWL Ontology";
        Map<String, EntityTypeDefinition> entities = new LinkedHashMap<>();
        List<RelationshipTypeDefinition> rels = new ArrayList<>();

        Matcher m = TTL_BLOCK.matcher(ttl);
        while (m.find()) {
            String subject = m.group(1);
            String types = m.group(2);
            String body = m.group(3);
            String localSubject = subject.contains(":") ? subject.substring(subject.indexOf(':') + 1) : subject;
            String label = firstGroup(TTL_LABEL, body);
            String comment = firstGroup(TTL_COMMENT, body);

            if (types.contains("owl:Ontology")) {
                if (label != null) name = unescapeTurtle(label);
            } else if (types.contains("owl:Class")) {
                String clsName = label != null ? unescapeTurtle(label) : localSubject;
                String parent = firstGroup(TTL_SUBCLASS, body);
                List<String> aliases = new ArrayList<>();
                Matcher am = TTL_ALTLABEL.matcher(body);
                while (am.find()) aliases.add(unescapeTurtle(am.group(1)));
                entities.put(localSubject, EntityTypeDefinition.builder()
                        .name(clsName)
                        .description(comment != null ? unescapeTurtle(comment) : null)
                        .parentType(parent)
                        .aliases(aliases.isEmpty() ? null : aliases)
                        .fields(new ArrayList<>())
                        .build());
            } else if (types.contains("owl:DatatypeProperty")) {
                String domain = firstGroup(TTL_DOMAIN, body);
                EntityTypeDefinition owner = domain != null ? entities.get(domain) : null;
                if (owner != null) {
                    String fName = label != null ? unescapeTurtle(label) : localSubject;
                    Matcher rm = TTL_RANGE.matcher(body);
                    FieldType ft = FieldType.STRING;
                    if (rm.find()) {
                        ft = fromXsdType(rm.group(2));
                    }
                    owner.getFields().add(FieldDefinition.builder()
                            .name(fName)
                            .type(ft)
                            .description(comment != null ? unescapeTurtle(comment) : null)
                            .build());
                }
            } else if (types.contains("owl:ObjectProperty")) {
                String domain = firstGroup(TTL_DOMAIN, body);
                String range = null;
                Matcher rm = TTL_RANGE.matcher(body);
                if (rm.find()) range = rm.group(2);
                String domainName = domain != null && entities.containsKey(domain) ? entities.get(domain).getName() : domain;
                String rangeName = range != null && entities.containsKey(range) ? entities.get(range).getName() : range;
                rels.add(RelationshipTypeDefinition.builder()
                        .type(label != null ? unescapeTurtle(label) : localSubject)
                        .sourceEntityType(domainName)
                        .targetEntityType(rangeName)
                        .description(comment != null ? unescapeTurtle(comment) : null)
                        .transitive(types.contains("owl:TransitiveProperty"))
                        .build());
            }
        }
        return OntologySchema.builder()
                .name(name)
                .entityTypes(new ArrayList<>(entities.values()))
                .relationshipTypes(rels)
                .build();
    }

    // ── Helpers ──────────────────────────────────────────────────────────────────

    private static Map<String, Object> certToMap(CertificationMetadata c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("certified", c.isCertified());
        m.put("name_certified", c.isNameCertified());
        m.put("description_certified", c.isDescriptionCertified());
        if (c.getGenerationStatus() != null) m.put("generation_status", c.getGenerationStatus().name());
        if (c.getCertifiedBy() != null) m.put("certified_by", c.getCertifiedBy());
        if (c.getOwnerGroup() != null) m.put("owner_group", c.getOwnerGroup());
        if (c.getNote() != null) m.put("note", c.getNote());
        return m;
    }

    private static CertificationMetadata mapToCert(Object obj) {
        if (!(obj instanceof Map<?, ?> m)) return null;
        return CertificationMetadata.builder()
                .certified(bool(m.get("certified")))
                .nameCertified(bool(m.get("name_certified")))
                .descriptionCertified(bool(m.get("description_certified")))
                .generationStatus(parseGenStatus(str(m.get("generation_status"))))
                .certifiedBy(str(m.get("certified_by")))
                .ownerGroup(str(m.get("owner_group")))
                .note(str(m.get("note")))
                .build();
    }

    @SuppressWarnings("unchecked")
    private static FieldProfile buildFieldProfileFromMap(Map<String, Object> fm) {
        String phys = str(fm.get("physical_column"));
        Double dr = dbl(fm.get("distinct_ratio"));
        Double nr = dbl(fm.get("null_ratio"));
        Boolean uniq = fm.containsKey("unique") ? bool(fm.get("unique")) : null;
        Boolean allNull = fm.containsKey("all_null") ? bool(fm.get("all_null")) : null;
        String df = str(fm.get("date_format"));
        Boolean pii = fm.containsKey("pii") ? bool(fm.get("pii")) : null;
        String piiCat = str(fm.get("pii_category"));
        List<Object> samples = fm.get("sample_values") instanceof List<?> sv ? new ArrayList<>(sv) : null;
        if (phys == null && dr == null && nr == null && uniq == null && allNull == null
                && df == null && pii == null && piiCat == null && samples == null) {
            return null;
        }
        return FieldProfile.builder()
                .physicalColumnRef(phys)
                .distinctRatio(dr)
                .nullRatio(nr)
                .unique(uniq)
                .allNull(allNull)
                .detectedDateFormat(df)
                .pii(pii)
                .piiCategory(piiCat)
                .sampleValues(samples)
                .build();
    }

    private static JoinEvidence buildJoinEvidenceFromMap(Map<String, Object> rm) {
        String method = str(rm.get("method"));
        String sc = str(rm.get("source_column"));
        String tc = str(rm.get("target_column"));
        Boolean jv = rm.containsKey("join_verified") ? bool(rm.get("join_verified")) : null;
        Double cont = dbl(rm.get("containment"));
        Boolean use = rm.containsKey("use_in_join_paths") ? bool(rm.get("use_in_join_paths")) : null;
        String rat = str(rm.get("rationale"));
        if (method == null && sc == null && tc == null && jv == null && cont == null && use == null && rat == null) {
            return null;
        }
        return JoinEvidence.builder()
                .method(parseJoinMethod(method))
                .sourceColumn(sc)
                .targetColumn(tc)
                .joinVerified(jv)
                .containment(cont)
                .useInJoinPaths(use)
                .rationale(rat)
                .build();
    }

    private static String toXsdType(FieldType ft) {
        if (ft == null) return "xsd:string";
        return switch (ft) {
            case INTEGER -> "xsd:integer";
            case DECIMAL -> "xsd:decimal";
            case BOOLEAN -> "xsd:boolean";
            case DATE -> "xsd:date";
            case DATETIME -> "xsd:dateTime";
            default -> "xsd:string";
        };
    }

    private static FieldType fromXsdType(String xsd) {
        if (xsd == null) return FieldType.STRING;
        return switch (xsd.toLowerCase(Locale.ROOT)) {
            case "integer", "int", "long" -> FieldType.INTEGER;
            case "double", "float", "decimal" -> FieldType.DECIMAL;
            case "boolean" -> FieldType.BOOLEAN;
            case "date" -> FieldType.DATE;
            case "datetime" -> FieldType.DATETIME;
            default -> FieldType.STRING;
        };
    }

    private static String iriLocal(String raw) {
        return raw.trim().replaceAll("[^A-Za-z0-9_-]+", "_");
    }

    private static String escapeTurtle(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    private static String unescapeTurtle(String s) {
        return s.replace("\\n", "\n").replace("\\\"", "\"").replace("\\\\", "\\");
    }

    private static String firstGroup(Pattern p, String text) {
        Matcher m = p.matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static FieldType parseFieldType(String raw) {
        if (isBlank(raw)) return FieldType.STRING;
        String u = raw.trim().toUpperCase(Locale.ROOT);
        for (FieldType ft : FieldType.values()) {
            if (ft.name().equals(u)) return ft;
        }
        if (u.contains("INT")) return FieldType.INTEGER;
        if (u.contains("DEC") || u.contains("NUM") || u.contains("FLOAT") || u.contains("DOUBLE") || u.contains("REAL")) {
            return FieldType.DECIMAL;
        }
        if (u.contains("BOOL")) return FieldType.BOOLEAN;
        if (u.contains("TIMESTAMP") || u.contains("DATETIME")) return FieldType.DATETIME;
        if (u.contains("DATE")) return FieldType.DATE;
        return FieldType.STRING;
    }

    private static EntityClassification parseClassification(String raw) {
        if (isBlank(raw)) return null;
        try {
            return EntityClassification.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Cardinality parseCardinality(String raw) {
        if (isBlank(raw)) return null;
        try {
            return Cardinality.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static MetricDefinition.MetricDialect parseMetricDialect(String raw) {
        if (isBlank(raw)) return MetricDefinition.MetricDialect.SQL;
        try {
            return MetricDefinition.MetricDialect.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return MetricDefinition.MetricDialect.SQL;
        }
    }

    private static MetricDefinition.MetricSource parseMetricSource(String raw) {
        if (isBlank(raw)) return MetricDefinition.MetricSource.MANUAL;
        try {
            return MetricDefinition.MetricSource.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return MetricDefinition.MetricSource.MANUAL;
        }
    }

    private static CertificationMetadata.GenerationStatus parseGenStatus(String raw) {
        if (isBlank(raw)) return null;
        try {
            return CertificationMetadata.GenerationStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static JoinEvidence.JoinDiscoveryMethod parseJoinMethod(String raw) {
        if (isBlank(raw)) return null;
        try {
            return JoinEvidence.JoinDiscoveryMethod.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static List<String> stringList(Object obj) {
        if (!(obj instanceof List<?> list)) return null;
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            if (o != null && !o.toString().isBlank()) out.add(o.toString());
        }
        return out.isEmpty() ? null : out;
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    private static boolean bool(Object o) {
        if (o instanceof Boolean b) return b;
        return o != null && Boolean.parseBoolean(o.toString());
    }

    private static Double dbl(Object o) {
        if (o instanceof Number n) return n.doubleValue();
        if (o == null) return null;
        try {
            return Double.parseDouble(o.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String lastSegment(String ref) {
        int dot = ref.lastIndexOf('.');
        return dot >= 0 ? ref.substring(dot + 1) : ref;
    }

    private static String firstSegment(String ref) {
        int dot = ref.lastIndexOf('.');
        return dot > 0 ? ref.substring(0, dot) : ref;
    }

    private static String stripPrefix(String s, String prefix) {
        if (s == null) return null;
        return s.startsWith(prefix) ? s.substring(prefix.length()) : s;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
