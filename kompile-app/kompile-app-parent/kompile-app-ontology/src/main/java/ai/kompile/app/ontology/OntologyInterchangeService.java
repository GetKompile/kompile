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

import ai.kompile.process.ontology.EntityTypeDefinition;
import ai.kompile.process.ontology.MetricDefinition;
import ai.kompile.process.ontology.OntologyInterchangeCodec;
import ai.kompile.process.ontology.OntologySchema;
import ai.kompile.process.ontology.RelationshipTypeDefinition;
import ai.kompile.process.service.ProcessEngineService;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Service layer for exporting and importing ontologies in portable standards formats
 * (Apache Ossie YAML, NVIDIA Auto-Ontology YAML, OWL 2 Turtle, and Kompile JSON) with
 * pre-write identity, path, and certification conflict detection.
 */
@Service
public class OntologyInterchangeService {

    public record ExportResult(
            String ontologyId,
            int version,
            OntologyInterchangeCodec.InterchangeFormat format,
            String contentType,
            String content
    ) {}

    public record ImportResult(
            boolean dryRun,
            OntologyInterchangeCodec.InterchangeFormat detectedFormat,
            OntologySchema schema,
            OntologyInterchangeCodec.ImportConflictReport conflictReport
    ) {}

    public static final class ImportConflictException extends RuntimeException {
        private final OntologyInterchangeCodec.ImportConflictReport report;

        public ImportConflictException(OntologyInterchangeCodec.ImportConflictReport report) {
            super(report.resolution());
            this.report = report;
        }

        public OntologyInterchangeCodec.ImportConflictReport getReport() {
            return report;
        }
    }

    private final ProcessEngineService processEngineService;

    public OntologyInterchangeService(ProcessEngineService processEngineService) {
        this.processEngineService = processEngineService;
    }

    public ExportResult exportOntology(String ontologyId, Integer version,
                                       OntologyInterchangeCodec.InterchangeFormat format) throws IOException {
        OntologySchema schema = loadSchema(ontologyId, version);
        OntologyInterchangeCodec.InterchangeFormat target =
                format != null ? format : OntologyInterchangeCodec.InterchangeFormat.OSSIE;
        String content = OntologyInterchangeCodec.exportSchema(schema, target);
        String contentType = switch (target) {
            case KOMPILE_JSON -> "application/json";
            case OWL_TURTLE -> "text/turtle";
            case OSSIE, AUTO_ONTOLOGY -> "application/x-yaml";
        };
        return new ExportResult(schema.getId(), schema.getVersion(), target, contentType, content);
    }

    public ImportResult importOntology(String payload,
                                       OntologyInterchangeCodec.InterchangeFormat format,
                                       String targetOntologyId,
                                       boolean replace,
                                       boolean dryRun,
                                       boolean allowCertifiedOverwrite) throws IOException {
        OntologyInterchangeCodec.InterchangeFormat resolved =
                format != null ? format : OntologyInterchangeCodec.detectFormat(payload);
        OntologySchema incoming = OntologyInterchangeCodec.importSchema(payload, resolved);

        String targetId = (targetOntologyId != null && !targetOntologyId.isBlank())
                ? targetOntologyId.trim()
                : incoming.getId();
        OntologySchema existing = tryLoadLatest(targetId);

        OntologyInterchangeCodec.ImportConflictReport report = OntologyInterchangeCodec.detectConflicts(
                existing, incoming, replace, allowCertifiedOverwrite);
        if (report.hasConflicts()) {
            throw new ImportConflictException(report);
        }
        if (dryRun) {
            return new ImportResult(true, resolved, incoming, report);
        }

        OntologySchema persisted;
        if (existing == null) {
            incoming.setUpdatedBy("ontology-import:" + resolved.name().toLowerCase(Locale.ROOT));
            persisted = processEngineService.createOntology(incoming);
        } else {
            OntologySchema toSave = replace ? incoming : mergeSchemas(existing, incoming);
            toSave.setId(existing.getId());
            if (toSave.getName() == null || toSave.getName().isBlank()) {
                toSave.setName(existing.getName());
            }
            toSave.setUpdatedBy("ontology-import:" + resolved.name().toLowerCase(Locale.ROOT));
            persisted = processEngineService.updateOntology(existing.getId(), toSave);
        }
        return new ImportResult(false, resolved, persisted, report);
    }

    private OntologySchema mergeSchemas(OntologySchema existing, OntologySchema incoming) {
        Map<String, EntityTypeDefinition> mergedEntities = new LinkedHashMap<>();
        if (existing.getEntityTypes() != null) {
            for (EntityTypeDefinition e : existing.getEntityTypes()) {
                if (e != null && e.getName() != null) {
                    mergedEntities.put(e.getName().toLowerCase(Locale.ROOT), e);
                }
            }
        }
        if (incoming.getEntityTypes() != null) {
            for (EntityTypeDefinition e : incoming.getEntityTypes()) {
                if (e != null && e.getName() != null) {
                    mergedEntities.put(e.getName().toLowerCase(Locale.ROOT), e);
                }
            }
        }

        Map<String, RelationshipTypeDefinition> mergedRels = new LinkedHashMap<>();
        if (existing.getRelationshipTypes() != null) {
            for (RelationshipTypeDefinition r : existing.getRelationshipTypes()) {
                if (r != null && r.getType() != null) {
                    mergedRels.put(r.getType().toLowerCase(Locale.ROOT), r);
                }
            }
        }
        if (incoming.getRelationshipTypes() != null) {
            for (RelationshipTypeDefinition r : incoming.getRelationshipTypes()) {
                if (r != null && r.getType() != null) {
                    mergedRels.put(r.getType().toLowerCase(Locale.ROOT), r);
                }
            }
        }

        Map<String, MetricDefinition> mergedMetrics = new LinkedHashMap<>();
        if (existing.getMetrics() != null) {
            for (MetricDefinition m : existing.getMetrics()) {
                if (m != null && m.getName() != null) {
                    mergedMetrics.put(m.getName().toLowerCase(Locale.ROOT), m);
                }
            }
        }
        if (incoming.getMetrics() != null) {
            for (MetricDefinition m : incoming.getMetrics()) {
                if (m != null && m.getName() != null) {
                    mergedMetrics.put(m.getName().toLowerCase(Locale.ROOT), m);
                }
            }
        }

        return OntologySchema.builder()
                .id(existing.getId())
                .name(incoming.getName() != null && !incoming.getName().isBlank() ? incoming.getName() : existing.getName())
                .templateId(existing.getTemplateId())
                .entityTypes(new ArrayList<>(mergedEntities.values()))
                .relationshipTypes(new ArrayList<>(mergedRels.values()))
                .globalRules(existing.getGlobalRules())
                .metrics(mergedMetrics.isEmpty() ? null : new ArrayList<>(mergedMetrics.values()))
                .metadata(existing.getMetadata())
                .build();
    }

    private OntologySchema loadSchema(String ontologyId, Integer version) {
        if (version != null && version > 0) {
            return processEngineService.getOntology(ontologyId, version);
        }
        OntologySchema latest = tryLoadLatest(ontologyId);
        if (latest != null) {
            return latest;
        }
        return processEngineService.getOntology(ontologyId, 1);
    }

    private OntologySchema tryLoadLatest(String ontologyId) {
        if (ontologyId == null || ontologyId.isBlank()) {
            return null;
        }
        List<OntologySchema> all = processEngineService.listOntologies();
        if (all != null) {
            for (OntologySchema s : all) {
                if (s != null && ontologyId.equals(s.getId())) {
                    return processEngineService.getOntology(ontologyId, s.getVersion());
                }
            }
        }
        return null;
    }
}
