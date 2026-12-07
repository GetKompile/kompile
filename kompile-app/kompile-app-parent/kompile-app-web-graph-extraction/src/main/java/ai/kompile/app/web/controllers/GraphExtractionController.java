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

package ai.kompile.app.web.controllers;

import ai.kompile.app.services.GraphExtractionConfigService;
import ai.kompile.app.services.GraphExtractionConfigService.GraphExtractionConfig;
import ai.kompile.app.services.GraphSchemaPresetService;
import ai.kompile.core.crawl.graph.GraphExtractionValidationPolicy;
import ai.kompile.core.graphrag.model.schema.GraphSchema;
import ai.kompile.core.graphrag.model.schema.NodeType;
import ai.kompile.core.graphrag.model.schema.RelationshipType;
import ai.kompile.orchestrator.api.LlmIntegrationService;
import ai.kompile.orchestrator.api.LlmProvider;
import ai.kompile.core.graphrag.agent.ExtractionLlmServiceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * REST controller for managing graph extraction configuration.
 * Provides endpoints to get, update, and reset entity/relationship extraction settings.
 */
@RestController
@RequestMapping("/api/graph-extraction")
public class GraphExtractionController {

    private static final Logger logger = LoggerFactory.getLogger(GraphExtractionController.class);

    private final GraphExtractionConfigService configService;
    private final LlmIntegrationService llmIntegrationService;
    private final GraphSchemaPresetService schemaPresetService;

    @Autowired(required = false)
    private ExtractionLlmServiceRegistry extractionRegistry;

    public GraphExtractionController(
            GraphExtractionConfigService configService,
            @Autowired(required = false) LlmIntegrationService llmIntegrationService) {
        this(configService, llmIntegrationService, null);
    }

    @Autowired
    public GraphExtractionController(
            GraphExtractionConfigService configService,
            @Autowired(required = false) LlmIntegrationService llmIntegrationService,
            @Autowired(required = false) GraphSchemaPresetService schemaPresetService) {
        this.configService = configService;
        this.llmIntegrationService = llmIntegrationService;
        this.schemaPresetService = schemaPresetService;
    }

    /**
     * Get current graph extraction configuration.
     */
    @GetMapping("/config")
    public ResponseEntity<GraphExtractionConfig> getConfig() {
        return ResponseEntity.ok(configService.getConfig());
    }

    /**
     * Update graph extraction configuration.
     */
    @PutMapping("/config")
    public ResponseEntity<GraphExtractionConfig> updateConfig(@RequestBody GraphExtractionConfig config) {
        logger.info("Updating graph extraction config");
        GraphExtractionConfig updated = configService.updateConfig(config);
        return ResponseEntity.ok(updated);
    }

    /**
     * Partially update graph extraction configuration.
     */
    @PatchMapping("/config")
    public ResponseEntity<GraphExtractionConfig> patchConfig(@RequestBody GraphExtractionConfig config) {
        logger.info("Patching graph extraction config");
        GraphExtractionConfig updated = configService.updateConfig(config);
        return ResponseEntity.ok(updated);
    }

    /**
     * Reset configuration to defaults.
     */
    @PostMapping("/config/reset")
    public ResponseEntity<GraphExtractionConfig> resetConfig() {
        logger.info("Resetting graph extraction config to defaults");
        GraphExtractionConfig defaults = configService.resetToDefaults();
        return ResponseEntity.ok(defaults);
    }

    /**
     * Get current mandatory graph extraction status.
     */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getStatus() {
        GraphExtractionConfig config = configService.getConfig();
        return ResponseEntity.ok(Map.of(
                "enabled", true,
                "batchSize", config.batchSize != null ? config.batchSize : 10,
                "schemaEnforcement", config.schemaEnforcement != null ? config.schemaEnforcement : "LENIENT",
                "neo4jEnabled", config.neo4jEnabled != null && config.neo4jEnabled,
                "neo4jConnected", config.neo4jEnabled != null && config.neo4jEnabled
        ));
    }

    /**
     * Get available schema enforcement modes.
     */
    @GetMapping("/schema-modes")
    public ResponseEntity<List<Map<String, String>>> getSchemaModes() {
        return ResponseEntity.ok(List.of(
                Map.of("value", "NONE", "label", "None", "description", "Accept all entity/relationship types from LLM"),
                Map.of("value", "LENIENT", "label", "Lenient", "description", "Warn about unknown types but allow them"),
                Map.of("value", "STRICT", "label", "Strict", "description", "Only accept types defined in schema")
        ));
    }

    /**
     * Get suggested entity types.
     */
    @GetMapping("/suggested-entity-types")
    public ResponseEntity<List<String>> getSuggestedEntityTypes() {
        return ResponseEntity.ok(List.of(
                "PERSON",
                "ORGANIZATION",
                "LOCATION",
                "CONCEPT",
                "EVENT",
                "PRODUCT",
                "TECHNOLOGY",
                "DATE",
                "DOCUMENT",
                "PROCESS"
        ));
    }

    /**
     * Get suggested relationship types.
     */
    @GetMapping("/suggested-relationship-types")
    public ResponseEntity<List<String>> getSuggestedRelationshipTypes() {
        return ResponseEntity.ok(List.of(
                "WORKS_AT",
                "LOCATED_IN",
                "RELATED_TO",
                "PART_OF",
                "CREATED_BY",
                "OWNS",
                "MANAGES",
                "REPORTS_TO",
                "MEMBER_OF",
                "USES",
                "DEPENDS_ON",
                "MENTIONS",
                "OCCURRED_AT",
                "PRECEDED_BY",
                "FOLLOWED_BY"
        ));
    }

    /**
     * Get available model providers for entity extraction.
     * Uses the modular LlmIntegrationService to discover providers on the classpath.
     * Each provider can expose its available models via the getAvailableModels() method.
     */
    @GetMapping("/model-providers")
    public ResponseEntity<List<Map<String, Object>>> getModelProviders() {
        List<Map<String, Object>> providers = new ArrayList<>();

        // Always include the "default" option which uses the currently active LLM
        Map<String, Object> defaultProvider = new HashMap<>();
        defaultProvider.put("id", "default");
        defaultProvider.put("name", "Default (Active LLM)");
        defaultProvider.put("available", true);
        defaultProvider.put("supportsModelListing", false);
        defaultProvider.put("models", List.of());
        providers.add(defaultProvider);

        // Get providers dynamically from the modular LLM integration service
        if (llmIntegrationService != null) {
            List<LlmProvider> llmProviders = llmIntegrationService.getAllProviders();
            for (LlmProvider provider : llmProviders) {
                Map<String, Object> providerInfo = new HashMap<>();
                providerInfo.put("id", provider.getId());
                providerInfo.put("name", provider.getDisplayName());
                providerInfo.put("available", provider.isAvailable());
                providerInfo.put("supportsStreaming", provider.supportsStreaming());
                providerInfo.put("maxTokens", provider.getMaxTokens());
                providerInfo.put("priority", provider.getPriority());
                providerInfo.put("supportsModelListing", provider.supportsModelListing());

                // Get available models from the provider
                List<LlmProvider.ModelInfo> modelInfos = provider.getAvailableModels();
                List<Map<String, Object>> models = new ArrayList<>();
                for (LlmProvider.ModelInfo model : modelInfos) {
                    Map<String, Object> modelMap = new HashMap<>();
                    modelMap.put("id", model.id());
                    modelMap.put("name", model.displayName());
                    if (model.description() != null) {
                        modelMap.put("description", model.description());
                    }
                    if (model.contextWindow() > 0) {
                        modelMap.put("contextWindow", model.contextWindow());
                    }
                    modelMap.put("supportsTools", model.supportsTools());
                    models.add(modelMap);
                }
                providerInfo.put("models", models);

                providers.add(providerInfo);
            }
            logger.debug("Retrieved {} LLM providers from integration service", llmProviders.size());
        } else {
            logger.warn("LlmIntegrationService not available, returning only default provider");
        }

        // Also surface extraction LLM providers (CLI agents discovered at startup: claude-cli,
        // opencode-cli, gemini-cli, ...) from the ExtractionLlmServiceRegistry so they are
        // selectable as the extraction provider. These are NOT in the LlmProvider enum above.
        if (extractionRegistry != null) {
            java.util.Set<Object> existingIds = new java.util.HashSet<>();
            for (Map<String, Object> p : providers) {
                existingIds.add(p.get("id"));
            }
            for (ExtractionLlmServiceRegistry.ProviderInfo info : extractionRegistry.listProviders()) {
                if (existingIds.contains(info.id())) {
                    continue;
                }
                Map<String, Object> pi = new HashMap<>();
                pi.put("id", info.id());
                pi.put("name", info.description());
                pi.put("available", info.available());
                pi.put("supportsModelListing", false);
                pi.put("models", List.of());
                if (info.effectiveModel() != null) {
                    pi.put("effectiveModel", info.effectiveModel());
                }
                providers.add(pi);
            }
        }

        return ResponseEntity.ok(providers);
    }

    @GetMapping("/schema-presets")
    public ResponseEntity<?> listSchemaPresets() {
        if (schemaPresetService == null) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(schemaPresetService.listPresets());
    }

    @GetMapping("/schema-presets/{presetId}")
    public ResponseEntity<?> getSchemaPreset(@PathVariable String presetId) {
        if (schemaPresetService == null) {
            return ResponseEntity.notFound().build();
        }
        return schemaPresetService.getPreset(presetId)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PostMapping("/schema-presets/{presetId}/apply")
    public ResponseEntity<?> applySchemaPreset(@PathVariable String presetId) {
        if (schemaPresetService == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "Schema preset service is not available"));
        }
        return schemaPresetService.getSchema(presetId)
                .<ResponseEntity<?>>map(schema -> {
                    GraphExtractionConfig update = new GraphExtractionConfig();
                    update.standardizedSchema = schema;
                    update.entityTypes = canonicalEntityTypes(schema);
                    update.relationshipTypes = canonicalRelationshipTypes(schema);
                    update.activeSchemaPresetId = presetId;
                    GraphExtractionConfig existing = configService.getConfig();
                    update.validationPolicy = existing.validationPolicy == null
                            ? GraphExtractionValidationPolicy.defaults()
                            : existing.validationPolicy.copy();
                    update.validationPolicy.setRelationPatterns(
                            schema.getPatterns() == null
                                    ? List.of()
                                    : List.copyOf(schema.getPatterns()));
                    GraphExtractionConfig updated = configService.updateConfig(update);
                    return ResponseEntity.ok(Map.of(
                            "presetId", presetId,
                            "config", updated
                    ));
                })
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/fallback-config")
    public ResponseEntity<Map<String, Object>> getFallbackConfig() {
        return ResponseEntity.ok(buildFallbackResponse(configService.getConfig()));
    }

    @PutMapping("/fallback-config")
    public ResponseEntity<Map<String, Object>> updateFallbackConfig(@RequestBody Map<String, Object> body) {
        GraphExtractionConfig patch = new GraphExtractionConfig();
        if (body != null) {
            if (body.containsKey("fallbackEnabled")) {
                patch.setAdditionalProperty("fallbackEnabled", Boolean.TRUE.equals(body.get("fallbackEnabled")));
            }
            if (body.containsKey("fallbackOnTimeouts")) {
                patch.setAdditionalProperty("fallbackOnTimeouts", Boolean.TRUE.equals(body.get("fallbackOnTimeouts")));
            }
            if (body.get("extractionTimeoutSeconds") instanceof Number num) {
                patch.setAdditionalProperty("extractionTimeoutSeconds", Math.max(5, num.intValue()));
            }
            if (body.get("providerOrder") instanceof List<?> order) {
                List<String> normalized = new ArrayList<>();
                for (Object item : order) {
                    if (item != null && !item.toString().isBlank()) {
                        normalized.add(item.toString().trim());
                    }
                }
                patch.setAdditionalProperty("providerOrder", normalized);
            }
        }
        GraphExtractionConfig updated = configService.updateConfig(patch);
        return ResponseEntity.ok(buildFallbackResponse(updated));
    }

    private Map<String, Object> buildFallbackResponse(GraphExtractionConfig cfg) {
        Map<String, Object> props = cfg != null && cfg.getAdditionalProperties() != null
                ? cfg.getAdditionalProperties() : Map.of();
        boolean fallbackEnabled = props.get("fallbackEnabled") instanceof Boolean b && b;
        boolean fallbackOnTimeouts = props.get("fallbackOnTimeouts") instanceof Boolean b ? b : true;
        int timeoutSeconds = props.get("extractionTimeoutSeconds") instanceof Number n ? n.intValue() : 120;

        List<Map<String, Object>> availableProviders = new ArrayList<>();
        List<String> defaultOrder = new ArrayList<>();
        if (extractionRegistry != null) {
            for (ExtractionLlmServiceRegistry.ProviderInfo info : extractionRegistry.listProviders()) {
                Map<String, Object> row = new HashMap<>();
                row.put("id", info.id());
                row.put("description", info.description());
                row.put("available", info.available());
                if (info.effectiveModel() != null) {
                    row.put("effectiveModel", info.effectiveModel());
                }
                availableProviders.add(row);
                defaultOrder.add(info.id());
            }
        }
        if (llmIntegrationService != null) {
            for (LlmProvider p : llmIntegrationService.getAllProviders()) {
                if (!defaultOrder.contains(p.getId())) {
                    Map<String, Object> row = new HashMap<>();
                    row.put("id", p.getId());
                    row.put("description", p.getDisplayName());
                    row.put("available", p.isAvailable());
                    availableProviders.add(row);
                    defaultOrder.add(p.getId());
                }
            }
        }

        List<String> providerOrder = new ArrayList<>();
        if (props.get("providerOrder") instanceof List<?> stored) {
            for (Object item : stored) {
                if (item != null && !item.toString().isBlank()) {
                    providerOrder.add(item.toString().trim());
                }
            }
        }
        if (providerOrder.isEmpty()) {
            providerOrder.addAll(defaultOrder);
        }

        Map<String, Object> response = new HashMap<>();
        response.put("fallbackEnabled", fallbackEnabled);
        response.put("fallbackOnTimeouts", fallbackOnTimeouts);
        response.put("extractionTimeoutSeconds", timeoutSeconds);
        response.put("providerOrder", providerOrder);
        response.put("availableProviders", availableProviders);
        return response;
    }

    private static List<String> canonicalEntityTypes(GraphSchema schema) {
        return schema.getNodeTypes() == null ? List.of() : schema.getNodeTypes().stream()
                .filter(type -> type != null && type.getLabel() != null && !type.getLabel().isBlank())
                .map(NodeType::getLabel)
                .toList();
    }

    private static List<String> canonicalRelationshipTypes(GraphSchema schema) {
        return schema.getRelationshipTypes() == null ? List.of() : schema.getRelationshipTypes().stream()
                .filter(type -> type != null && type.getType() != null && !type.getType().isBlank())
                .map(RelationshipType::getType)
                .toList();
    }
}
