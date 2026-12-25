/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.extensions;

import ai.kompile.cli.common.routing.CompanionModuleDetector;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Single source of truth for optional local-runtime tool ownership and actionable
 * availability messages when running in a stripped remote-only CLI harness without
 * {@code kompile-local-runtime} or a connected Kompile server.
 */
public final class OptionalToolAvailability {

    public static final String LOCAL_RUNTIME_INSTALL_HINT =
            "kompile install local-runtime (or kompile sync <peer> --artifacts local-runtime)";
    public static final String CONTEXTUAL_INTELLIGENCE_INSTALL_HINT =
            "kompile install contextual-intelligence (then launch with 'kompile web --app contextual-intelligence')";
    public static final String MODEL_SERVING_INSTALL_HINT =
            "kompile install pipeline-serving (alias: kompile install model-serving, or kompile install model-staging)";
    public static final String CRAWL_MANAGER_INSTALL_HINT =
            "kompile install crawl-manager";

    /** Extension IDs that require the heavy local runtime (ND4J / graph / crawl / loaders / pipelines). */
    public static final Set<String> LOCAL_RUNTIME_EXTENSION_IDS = Set.of(
            "builtin.knowledge",
            "builtin.graph",
            "builtin.crawl",
            "builtin.model",
            "builtin.pipeline");

    /** Optional lightweight structural code-intelligence extension ID. */
    public static final String CODE_EXTENSION_ID = "builtin.code";

    /** Optional DynamicToolManager groups that depend on local-runtime or a remote server. */
    public static final Set<String> OPTIONAL_RUNTIME_GROUPS = Set.of(
            "crawl", "graph", "graph_query", "graph_analysis", "graph_write");

    private static final Map<String, String> TOOL_TO_FAMILY = buildToolToFamily();

    private static Map<String, String> buildToolToFamily() {
        Map<String, String> m = new LinkedHashMap<>();
        // builtin.code
        for (String id : new String[]{"code_search", "code_graph", "local_code_index"}) {
            m.put(id, CODE_EXTENSION_ID);
        }
        // builtin.knowledge
        for (String id : new String[]{"knowledge_search", "knowledge_status", "rag_search", "graph_search"}) {
            m.put(id, "builtin.knowledge");
        }
        // builtin.graph
        for (String id : new String[]{
                "knowledge_graph", "ask_graph_query", "ask_graph_verify", "ask_graph_assert",
                "ask_graph_retract", "ask_graph_mebn", "ask_graph_explain", "ask_graph_explain_fused",
                "ask_graph_synthesize", "ask_graph_subscribe", "ask_graph_claim", "graph_reason",
                "graph_reasoning_query", "graph_import", "graph_export", "graph_aggregate",
                "graph_forecast", "graph_centrality", "graph_bayes", "graph_embeddings",
                "graph_psl", "graph_simulate", "graph_extraction", "process_mining"}) {
            m.put(id, "builtin.graph");
        }
        // builtin.crawl
        for (String id : new String[]{
                "crawl_source", "crawl_documents", "crawl_discover", "crawl_control", "crawl_result"}) {
            m.put(id, "builtin.crawl");
        }
        // builtin.model
        for (String id : new String[]{"model_runtime", "subprocess_watchdog", "vlm_model_definition"}) {
            m.put(id, "builtin.model");
        }
        // builtin.pipeline
        m.put("pipeline", "builtin.pipeline");
        return Map.copyOf(m);
    }

    private OptionalToolAvailability() { }

    public static boolean isKnownOptionalTool(String toolId) {
        return toolId != null && TOOL_TO_FAMILY.containsKey(toolId);
    }

    public static Optional<String> owningExtension(String toolId) {
        return Optional.ofNullable(toolId == null ? null : TOOL_TO_FAMILY.get(toolId));
    }

    /**
     * Actionable message returned when a client invokes a known optional tool whose
     * owning extension is not loaded in this session.
     */
    public static Optional<String> unavailableMessage(String toolId) {
        String family = toolId == null ? null : TOOL_TO_FAMILY.get(toolId);
        if (family == null) {
            return Optional.empty();
        }
        if (CODE_EXTENSION_ID.equals(family)) {
            return Optional.of("Tool '" + toolId + "' requires the code-index extension ('" + CODE_EXTENSION_ID
                    + "'), which is not active in this CLI session.");
        }
        if ("builtin.model".equals(family)) {
            return Optional.of("Tool '" + toolId + "' requires the local model runtime ('" + family
                    + "'). Install it with '" + LOCAL_RUNTIME_INSTALL_HINT + "' or '" + MODEL_SERVING_INSTALL_HINT
                    + "', or connect to a remote Kompile server with --url <server-url>.");
        }
        if ("builtin.graph".equals(family)) {
            boolean ciInstalled = CompanionModuleDetector.detect().contextualIntelligenceInstalled();
            if (ciInstalled) {
                return Optional.of("Tool '" + toolId + "' requires a running Contextual Intelligence app or local runtime ('"
                        + family + "'). Contextual Intelligence is installed — launch it with "
                        + "'kompile web --app contextual-intelligence', set KOMPILE_CONTEXTUAL_INTELLIGENCE_URL, "
                        + "or connect with --url <server-url>.");
            }
            return Optional.of("Tool '" + toolId + "' requires the Contextual Intelligence companion or local runtime ('"
                    + family + "'). Install it with '" + CONTEXTUAL_INTELLIGENCE_INSTALL_HINT
                    + "' or '" + LOCAL_RUNTIME_INSTALL_HINT + "', or connect with --url <server-url>.");
        }
        if ("builtin.crawl".equals(family)) {
            boolean crawlInstalled = CompanionModuleDetector.detect().crawlManagerInstalled();
            if (crawlInstalled) {
                return Optional.of("Tool '" + toolId + "' requires either folder-local crawl ('"
                        + LOCAL_RUNTIME_INSTALL_HINT + "') or the running job-pool Crawl Manager ('" + family
                        + "'). Crawl Manager is installed — launch it with 'kompile web --app crawl-manager', "
                        + "set KOMPILE_CRAWL_MANAGER_URL, or connect with --url <server-url>.");
            }
            return Optional.of("Tool '" + toolId + "' requires either folder-local crawl ('"
                    + LOCAL_RUNTIME_INSTALL_HINT + "') or the job-pool Crawl Manager companion ('"
                    + CRAWL_MANAGER_INSTALL_HINT + "'), or connect with --url <server-url>.");
        }
        return Optional.of("Tool '" + toolId + "' requires the local embeddings/graph/crawl runtime ('" + family
                + "') or a connected Kompile server. Install it with '" + LOCAL_RUNTIME_INSTALL_HINT
                + "' or connect with --url <server-url>.");
    }

    /** Convenience string overload that always returns a non-null actionable message. */
    public static String unavailableOrDefault(String toolId) {
        return unavailableMessage(toolId).orElse(
                "Tool '" + toolId + "' requires the local runtime. Install it with '"
                        + LOCAL_RUNTIME_INSTALL_HINT + "' or connect with --url <server-url>.");
    }

    /**
     * Actionable guidance when a user or agent attempts to activate an optional runtime tool group
     * ({@code graph_query}, {@code graph_analysis}, {@code graph_write}, {@code crawl}) that
     * registered no tools in the current session.
     */
    public static Optional<String> unavailableGroupMessage(String groupName) {
        if (groupName == null || !OPTIONAL_RUNTIME_GROUPS.contains(groupName)) {
            return Optional.empty();
        }
        if ("graph".equals(groupName) || groupName.startsWith("graph_")) {
            boolean ciInstalled = CompanionModuleDetector.detect().contextualIntelligenceInstalled();
            if (ciInstalled) {
                return Optional.of("Tool group '" + groupName
                        + "' requires a running Contextual Intelligence app or local runtime. "
                        + "Contextual Intelligence is installed — launch it with "
                        + "'kompile web --app contextual-intelligence', set KOMPILE_CONTEXTUAL_INTELLIGENCE_URL, "
                        + "or connect with --url <server-url>.");
            }
            return Optional.of("Tool group '" + groupName
                    + "' requires the Contextual Intelligence companion or local runtime. Install it with '"
                    + CONTEXTUAL_INTELLIGENCE_INSTALL_HINT + "' or '" + LOCAL_RUNTIME_INSTALL_HINT
                    + "', or connect with --url <server-url>.");
        }
        return Optional.of("Tool group '" + groupName
                + "' requires the Crawl Manager companion, local crawl/ingest runtime, or a connected Kompile server. Install it with '"
                + CRAWL_MANAGER_INSTALL_HINT + "' or '" + LOCAL_RUNTIME_INSTALL_HINT
                + "', or connect with --url <server-url>.");
    }

    /** Summarize inactive extension families for a set of skipped optional tool IDs. */
    public static Set<String> missingFamilies(Collection<String> missingToolIds) {
        Set<String> families = new LinkedHashSet<>();
        if (missingToolIds == null) return families;
        for (String id : missingToolIds) {
            String family = TOOL_TO_FAMILY.get(id);
            if (family != null) families.add(family);
        }
        return families;
    }

    /** One-line startup notice for stderr/status when local runtime tool families are absent. */
    public static Optional<String> startupNotice(Collection<String> missingToolIds) {
        Set<String> families = missingFamilies(missingToolIds);
        if (families.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of("Optional local-runtime tool families not active (" + String.join(", ", families)
                + "). Core remote harness, logging, coordination, and TF-IDF memory remain active. "
                + "Install local capabilities with '" + LOCAL_RUNTIME_INSTALL_HINT
                + "' or connect to a server with --url <server-url>.");
    }
}
