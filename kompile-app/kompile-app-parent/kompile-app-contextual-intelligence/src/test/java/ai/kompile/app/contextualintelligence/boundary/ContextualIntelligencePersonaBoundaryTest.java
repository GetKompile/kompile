/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.app.contextualintelligence.boundary;

import ai.kompile.app.web.boundary.PersonaApiSurface;
import ai.kompile.app.web.boundary.PersonaSurfaces;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code kompile-app-contextual-intelligence} serves the contextual-intelligence persona (:8083):
 * knowledge graphs, schemas, ontologies, OWL RL reasoning/entailment traces, grounding,
 * verification, explanation, and simulation — without chat, crawl, or admin-ops APIs.
 */
@DisplayName("kompile-app-contextual-intelligence mounts graphs, ontologies, and reasoning only")
class ContextualIntelligencePersonaBoundaryTest {

    private static SortedSet<String> mounted;

    @BeforeAll
    static void scan() {
        mounted = PersonaApiSurface.mountedBasePaths();
    }

    @Test
    @DisplayName("mounts the contextual-intelligence surface (ontology, OWL, simulator, eval, weights)")
    void mountsContextualIntelligenceSurface() {
        SortedSet<String> missing = new TreeSet<>(PersonaSurfaces.CONTEXTUAL_INTELLIGENCE);
        missing.removeAll(PersonaApiSurface.matching(mounted, PersonaSurfaces.CONTEXTUAL_INTELLIGENCE));
        assertTrue(missing.isEmpty(),
                "kompile-app-web-contextual-intelligence is not contributing these families: " + missing);
    }

    @Test
    @DisplayName("mounts the reasoning and grounding surface (/api/explain, /api/kb-grounding, /api/grounding)")
    void mountsReasoningSurface() {
        SortedSet<String> missing = new TreeSet<>(PersonaSurfaces.REASONING);
        missing.removeAll(PersonaApiSurface.matching(mounted, PersonaSurfaces.REASONING));
        assertTrue(missing.isEmpty(),
                "kompile-app-web-reasoning is not contributing these families: " + missing);
    }

    @Test
    @DisplayName("mounts graph exploration (/api/graph)")
    void mountsGraphSurface() {
        SortedSet<String> missing = new TreeSet<>(PersonaSurfaces.GRAPH);
        missing.removeAll(PersonaApiSurface.matching(mounted, PersonaSurfaces.GRAPH));
        assertTrue(missing.isEmpty(),
                "kompile-app-web-graph is not contributing these families: " + missing);
    }

    @Test
    @DisplayName("mounts graph extraction controls (/api/graph-extraction, /api/graph/extraction-models)")
    void mountsGraphExtractionSurface() {
        SortedSet<String> missing = new TreeSet<>(PersonaSurfaces.GRAPH_EXTRACTION);
        missing.removeAll(PersonaApiSurface.matching(mounted, PersonaSurfaces.GRAPH_EXTRACTION));
        assertTrue(missing.isEmpty(),
                "kompile-app-web-graph-extraction is not contributing these families: " + missing);
    }

    @Test
    @DisplayName("mounts the kernel & graph-runtime surfaces (fact sheets, notes, setup status, endpoints)")
    void mountsKernelAndGraphRuntimeSurfaces() {
        SortedSet<String> expected = new TreeSet<>(PersonaSurfaces.KERNEL);
        expected.addAll(PersonaSurfaces.GRAPH_RUNTIME);
        SortedSet<String> missing = new TreeSet<>(expected);
        missing.removeAll(PersonaApiSurface.matching(mounted, expected));
        assertTrue(missing.isEmpty(),
                "kompile-app-web-kernel / web-graph-runtime are not contributing these families: " + missing);
    }

    @Test
    @DisplayName("does not mount legacy web-shared env/docs/project/channel bloat")
    void doesNotMountLegacyWebSharedBloat() {
        Set<String> legacyBloat = Set.of(
                "/api/channel-integrations/browser-sessions",
                "/api/documents",
                "/api/index-browser",
                "/api/project-store",
                "/api/projects",
                "/api/sdk",
                "/api/system",
                "/api/tables");
        SortedSet<String> leaked = PersonaApiSurface.matching(mounted, legacyBloat);
        assertTrue(leaked.isEmpty(),
                "Contextual Intelligence must stay decoupled from legacy web-shared bloat on :8083: " + leaked);
    }

    @Test
    @DisplayName("classifies every API family it mounts")
    void classifiesEverythingItMounts() {
        Set<String> classified = new TreeSet<>();
        classified.addAll(PersonaSurfaces.CONTEXTUAL_INTELLIGENCE);
        classified.addAll(PersonaSurfaces.REASONING);
        classified.addAll(PersonaSurfaces.GRAPH);
        classified.addAll(PersonaSurfaces.GRAPH_EXTRACTION);
        classified.addAll(PersonaSurfaces.KERNEL);
        classified.addAll(PersonaSurfaces.GRAPH_RUNTIME);
        classified.addAll(PersonaSurfaces.LIBRARY_UNSCOPED);
        classified.addAll(PersonaSurfaces.LIBRARY_OVERLAPS);

        SortedSet<String> unclassified = new TreeSet<>();
        for (String path : mounted) {
            if (path.startsWith("/api/") && !classified.contains(path)) {
                unclassified.add(path);
            }
        }
        assertTrue(unclassified.isEmpty(),
                "The contextual-intelligence app mounts API families that PersonaSurfaces does not classify: "
                        + unclassified);
    }

    @Test
    @DisplayName("does not mount chat or agent conversation APIs")
    void doesNotMountChatSurface() {
        Set<String> chatOnly = new TreeSet<>(PersonaSurfaces.CHAT);
        chatOnly.removeAll(PersonaSurfaces.REASONING);
        SortedSet<String> leaked = PersonaApiSurface.matching(mounted, chatOnly);
        leaked.removeAll(PersonaSurfaces.LIBRARY_OVERLAPS);
        assertTrue(leaked.isEmpty(),
                "Contextual Intelligence is serving chat-only APIs on :8083: " + leaked);
    }

    @Test
    @DisplayName("does not mount crawl-manager APIs")
    void doesNotMountCrawlSurface() {
        Set<String> crawlOnly = new TreeSet<>(PersonaSurfaces.CRAWL);
        crawlOnly.removeAll(PersonaSurfaces.GRAPH_EXTRACTION);
        SortedSet<String> leaked = PersonaApiSurface.matching(mounted, crawlOnly);
        leaked.removeAll(PersonaSurfaces.LIBRARY_OVERLAPS);
        assertTrue(leaked.isEmpty(),
                "Contextual Intelligence is serving crawl-manager APIs on :8083: " + leaked);
    }

    @Test
    @DisplayName("does not mount admin-ops APIs outside contextual intelligence")
    void doesNotMountAdminOpsSurface() {
        Set<String> adminOnly = new TreeSet<>(PersonaSurfaces.ADMIN);
        adminOnly.removeAll(PersonaSurfaces.CONTEXTUAL_INTELLIGENCE);
        SortedSet<String> leaked = PersonaApiSurface.matching(mounted, adminOnly);
        leaked.removeAll(PersonaSurfaces.LIBRARY_OVERLAPS);
        assertTrue(leaked.isEmpty(),
                "Contextual Intelligence is serving admin-ops APIs on :8083: " + leaked);
    }
}
