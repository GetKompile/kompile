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

import ai.kompile.process.ontology.CertificationMetadata;
import ai.kompile.process.ontology.ChangeRecord;
import ai.kompile.process.ontology.EntityTypeDefinition;
import ai.kompile.process.ontology.FieldDefinition;
import ai.kompile.process.ontology.MetricDefinition;
import ai.kompile.process.ontology.OntologySchema;
import ai.kompile.process.ontology.OntologySqlValidator;
import ai.kompile.process.ontology.RelationshipTypeDefinition;
import ai.kompile.process.service.ProcessEngineService;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

/**
 * Expert certification and governed metric management over versioned {@link OntologySchema}s.
 *
 * <p>Every certification toggle or metric mutation creates a new schema version with an audit
 * {@link ChangeRecord}, keeping human-reviewed meanings protected from automated overwrite.</p>
 */
@Service
public class OntologyGovernanceService {

    public enum TargetKind {
        ENTITY_TYPE,
        FIELD,
        RELATIONSHIP,
        METRIC
    }

    public record CertifyRequest(
            TargetKind targetKind,
            String targetName,
            String fieldName,
            Boolean certified,
            Boolean nameCertified,
            Boolean descriptionCertified,
            String certifiedBy,
            String ownerGroup,
            String note
    ) {}

    public static final class MetricValidationException extends RuntimeException {
        private final OntologySqlValidator.SqlValidationResult validationResult;

        public MetricValidationException(String message, OntologySqlValidator.SqlValidationResult validationResult) {
            super(message);
            this.validationResult = validationResult;
        }

        public OntologySqlValidator.SqlValidationResult getValidationResult() {
            return validationResult;
        }
    }

    private final ProcessEngineService processEngineService;

    public OntologyGovernanceService(ProcessEngineService processEngineService) {
        this.processEngineService = processEngineService;
    }

    public OntologySchema certify(String ontologyId, CertifyRequest request) {
        if (request == null || request.targetKind() == null || isBlank(request.targetName())) {
            throw new IllegalArgumentException("targetKind and targetName are required");
        }
        OntologySchema schema = loadLatest(ontologyId);
        Instant now = Instant.now();
        String actor = isBlank(request.certifiedBy()) ? "user" : request.certifiedBy().trim();

        switch (request.targetKind()) {
            case ENTITY_TYPE -> {
                EntityTypeDefinition entity = findEntity(schema, request.targetName());
                CertificationMetadata prev = entity.getCertification();
                CertificationMetadata updated = applyCertification(prev, request, actor, now);
                entity.setCertification(updated);
                appendChange(entity, actor, "certification_updated",
                        "Entity type '" + entity.getName() + "' certified=" + updated.isCertified(),
                        prev != null ? String.valueOf(prev.isCertified()) : "false",
                        String.valueOf(updated.isCertified()), now);
            }
            case FIELD -> {
                if (isBlank(request.fieldName())) {
                    throw new IllegalArgumentException("fieldName is required when targetKind is FIELD");
                }
                EntityTypeDefinition entity = findEntity(schema, request.targetName());
                FieldDefinition field = findField(entity, request.fieldName());
                CertificationMetadata prev = field.getCertification();
                CertificationMetadata updated = applyCertification(prev, request, actor, now);
                field.setCertification(updated);
                appendChange(entity, actor, "field_certification_updated",
                        "Field '" + entity.getName() + "." + field.getName() + "' certified=" + updated.isCertified(),
                        prev != null ? String.valueOf(prev.isCertified()) : "false",
                        String.valueOf(updated.isCertified()), now);
            }
            case RELATIONSHIP -> {
                RelationshipTypeDefinition rel = findRelationship(schema, request.targetName());
                rel.setCertification(applyCertification(rel.getCertification(), request, actor, now));
            }
            case METRIC -> {
                MetricDefinition metric = findMetric(schema, request.targetName());
                metric.setCertification(applyCertification(metric.getCertification(), request, actor, now));
            }
        }

        schema.setUpdatedBy(actor);
        return processEngineService.updateOntology(ontologyId, schema);
    }

    public List<MetricDefinition> listMetrics(String ontologyId) {
        OntologySchema schema = loadLatest(ontologyId);
        return schema.getMetrics() != null ? List.copyOf(schema.getMetrics()) : List.of();
    }

    public OntologySqlValidator.SqlValidationResult validateMetric(String ontologyId, MetricDefinition metric) {
        OntologySchema schema = loadLatest(ontologyId);
        return validateMetricAgainstSchema(schema, metric);
    }

    public OntologySqlValidator.SqlValidationResult validateSql(String ontologyId, String sql, boolean requireSelectQuery) {
        OntologySchema schema = loadLatest(ontologyId);
        return OntologySqlValidator.validate(schema, sql, requireSelectQuery);
    }

    public OntologySchema addMetric(String ontologyId, MetricDefinition metric, boolean validate) {
        if (metric == null || isBlank(metric.getName()) || isBlank(metric.getExpression())) {
            throw new IllegalArgumentException("Metric name and expression are required");
        }
        OntologySchema schema = loadLatest(ontologyId);
        if (validate) {
            OntologySqlValidator.SqlValidationResult result = validateMetricAgainstSchema(schema, metric);
            if (!result.valid()) {
                throw new MetricValidationException("Metric validation failed", result);
            }
        }
        List<MetricDefinition> metrics = schema.getMetrics() != null
                ? new ArrayList<>(schema.getMetrics()) : new ArrayList<>();
        if (isBlank(metric.getId())) {
            metric.setId("metric-" + UUID.randomUUID().toString().substring(0, 8));
        }
        if (metric.getDialect() == null) {
            metric.setDialect(MetricDefinition.MetricDialect.SQL);
        }
        if (metric.getSource() == null) {
            metric.setSource(MetricDefinition.MetricSource.MANUAL);
        }
        boolean duplicate = metrics.stream().anyMatch(m ->
                m != null && (metric.getId().equalsIgnoreCase(m.getId())
                        || metric.getName().equalsIgnoreCase(m.getName())));
        if (duplicate) {
            throw new IllegalStateException("Metric with id or name already exists: " + metric.getName());
        }
        metrics.add(metric);
        schema.setMetrics(metrics);
        schema.setUpdatedBy("ontology-governance");
        return processEngineService.updateOntology(ontologyId, schema);
    }

    public OntologySchema updateMetric(String ontologyId, String metricId, MetricDefinition metric, boolean validate) {
        if (metric == null || isBlank(metric.getName()) || isBlank(metric.getExpression())) {
            throw new IllegalArgumentException("Metric name and expression are required");
        }
        OntologySchema schema = loadLatest(ontologyId);
        if (validate) {
            OntologySqlValidator.SqlValidationResult result = validateMetricAgainstSchema(schema, metric);
            if (!result.valid()) {
                throw new MetricValidationException("Metric validation failed", result);
            }
        }
        List<MetricDefinition> metrics = schema.getMetrics() != null
                ? new ArrayList<>(schema.getMetrics()) : new ArrayList<>();
        int idx = -1;
        for (int i = 0; i < metrics.size(); i++) {
            MetricDefinition m = metrics.get(i);
            if (m != null && metricId.equalsIgnoreCase(m.getId())) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            throw new NoSuchElementException("Metric not found: " + metricId);
        }
        metric.setId(metrics.get(idx).getId());
        if (metric.getDialect() == null) {
            metric.setDialect(MetricDefinition.MetricDialect.SQL);
        }
        metrics.set(idx, metric);
        schema.setMetrics(metrics);
        schema.setUpdatedBy("ontology-governance");
        return processEngineService.updateOntology(ontologyId, schema);
    }

    public OntologySchema deleteMetric(String ontologyId, String metricId) {
        OntologySchema schema = loadLatest(ontologyId);
        List<MetricDefinition> metrics = schema.getMetrics() != null
                ? new ArrayList<>(schema.getMetrics()) : new ArrayList<>();
        boolean removed = metrics.removeIf(m -> m != null && metricId.equalsIgnoreCase(m.getId()));
        if (!removed) {
            throw new NoSuchElementException("Metric not found: " + metricId);
        }
        schema.setMetrics(metrics);
        schema.setUpdatedBy("ontology-governance");
        return processEngineService.updateOntology(ontologyId, schema);
    }

    private OntologySqlValidator.SqlValidationResult validateMetricAgainstSchema(
            OntologySchema schema, MetricDefinition metric) {
        if (metric == null || isBlank(metric.getExpression())) {
            return OntologySqlValidator.validate(schema, null, true);
        }
        MetricDefinition.MetricDialect dialect = metric.getDialect() != null
                ? metric.getDialect() : MetricDefinition.MetricDialect.SQL;
        if (dialect == MetricDefinition.MetricDialect.SQL) {
            return OntologySqlValidator.validate(schema, metric.getExpression(), true);
        }
        // Non-SQL dialects (CYPHER / CEL): check non-empty & balanced parentheses
        return OntologySqlValidator.validate(schema, metric.getExpression(), false);
    }

    private OntologySchema loadLatest(String ontologyId) {
        List<OntologySchema> all = processEngineService.listOntologies();
        if (all != null) {
            for (OntologySchema s : all) {
                if (s != null && ontologyId.equals(s.getId())) {
                    return processEngineService.getOntology(ontologyId, s.getVersion());
                }
            }
        }
        return processEngineService.getOntology(ontologyId, 1);
    }

    private static CertificationMetadata applyCertification(
            CertificationMetadata prev, CertifyRequest req, String actor, Instant now) {
        CertificationMetadata base = prev != null ? prev : new CertificationMetadata();
        boolean certified = req.certified() != null ? req.certified() : base.isCertified();
        boolean nameCertified = req.nameCertified() != null
                ? req.nameCertified() : (req.certified() != null ? certified : base.isNameCertified());
        boolean descCertified = req.descriptionCertified() != null
                ? req.descriptionCertified() : (req.certified() != null ? certified : base.isDescriptionCertified());
        return CertificationMetadata.builder()
                .certified(certified || (nameCertified && descCertified))
                .nameCertified(nameCertified)
                .descriptionCertified(descCertified)
                .generationStatus(base.getGenerationStatus() != null
                        ? base.getGenerationStatus() : CertificationMetadata.GenerationStatus.MANUAL)
                .certifiedBy((certified || nameCertified || descCertified) ? actor : null)
                .certifiedAt((certified || nameCertified || descCertified) ? now : null)
                .ownerGroup(req.ownerGroup() != null ? req.ownerGroup() : base.getOwnerGroup())
                .note(req.note() != null ? req.note() : base.getNote())
                .build();
    }

    private static void appendChange(EntityTypeDefinition entity, String actor, String changeType,
                                     String description, String prev, String next, Instant now) {
        List<ChangeRecord> history = entity.getChangeHistory() != null
                ? new ArrayList<>(entity.getChangeHistory()) : new ArrayList<>();
        history.add(ChangeRecord.builder()
                .timestamp(now)
                .changedBy(actor)
                .changeType(changeType)
                .description(description)
                .previousValue(prev)
                .newValue(next)
                .build());
        entity.setChangeHistory(history);
    }

    private static EntityTypeDefinition findEntity(OntologySchema schema, String name) {
        if (schema.getEntityTypes() != null) {
            for (EntityTypeDefinition et : schema.getEntityTypes()) {
                if (et != null && name.equalsIgnoreCase(et.getName())) {
                    return et;
                }
            }
        }
        throw new NoSuchElementException("Entity type not found: " + name);
    }

    private static FieldDefinition findField(EntityTypeDefinition entity, String fieldName) {
        if (entity.getFields() != null) {
            for (FieldDefinition f : entity.getFields()) {
                if (f != null && fieldName.equalsIgnoreCase(f.getName())) {
                    return f;
                }
            }
        }
        throw new NoSuchElementException("Field not found on " + entity.getName() + ": " + fieldName);
    }

    private static RelationshipTypeDefinition findRelationship(OntologySchema schema, String relType) {
        if (schema.getRelationshipTypes() != null) {
            for (RelationshipTypeDefinition rel : schema.getRelationshipTypes()) {
                if (rel != null && relType.equalsIgnoreCase(rel.getType())) {
                    return rel;
                }
            }
        }
        throw new NoSuchElementException("Relationship type not found: " + relType);
    }

    private static MetricDefinition findMetric(OntologySchema schema, String idOrName) {
        if (schema.getMetrics() != null) {
            for (MetricDefinition m : schema.getMetrics()) {
                if (m != null && (idOrName.equalsIgnoreCase(m.getId()) || idOrName.equalsIgnoreCase(m.getName()))) {
                    return m;
                }
            }
        }
        throw new NoSuchElementException("Metric not found: " + idOrName);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
