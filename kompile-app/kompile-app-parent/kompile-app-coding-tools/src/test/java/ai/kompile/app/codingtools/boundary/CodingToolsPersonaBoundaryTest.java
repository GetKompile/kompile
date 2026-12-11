/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.codingtools.boundary;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Self-contained persona boundary test for {@code kompile-app-coding-tools} (:8084).
 *
 * <p>Deliberately avoids depending on {@code kompile-app-web-shared:test-jar} so building
 * {@code -pl :kompile-app-coding-tools -am} stays strictly inside the slim harness closure
 * with zero full-app, ND4J, Hibernate, or Anserini modules.</p>
 */
@DisplayName("kompile-app-coding-tools mounts coding-tools APIs only")
class CodingToolsPersonaBoundaryTest {

    private static final Set<String> EXPECTED_CODING_TOOLS_PATHS = Set.of(
            "/api/code-reviews",
            "/api/code-reviews/github",
            "/api/coding/builds",
            "/api/coding/code-index",
            "/api/coding/conversations",
            "/api/coding/milestones",
            "/api/coding/scripts",
            "/api/diff-index",
            "/api/drafts",
            "/api/git");

    private static final Set<String> EXPECTED_BOOTSTRAP_PATHS = Set.of(
            "/api/config",
            "/api/interop",
            "/api/service-endpoints",
            "/api/setup");

    private static SortedSet<String> mounted;

    @BeforeAll
    static void scan() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        SortedSet<String> paths = new TreeSet<>();
        for (BeanDefinition bd : scanner.findCandidateComponents("ai.kompile")) {
            Class<?> cls = Class.forName(bd.getBeanClassName());
            RequestMapping rm = AnnotatedElementUtils.findMergedAnnotation(cls, RequestMapping.class);
            if (rm != null) {
                for (String p : rm.path()) {
                    if (p != null && !p.isBlank()) {
                        paths.add(p.endsWith("/") && p.length() > 1 ? p.substring(0, p.length() - 1) : p);
                    }
                }
            }
        }
        mounted = paths;
    }

    @Test
    @DisplayName("mounts all required coding-tools API families")
    void mountsCodingToolsSurface() {
        SortedSet<String> missing = new TreeSet<>(EXPECTED_CODING_TOOLS_PATHS);
        missing.removeAll(mounted);
        assertTrue(missing.isEmpty(),
                "kompile-app-web-coding-tools is not contributing these families: " + missing);
    }

    @Test
    @DisplayName("mounts slim bootstrap endpoints (/api/config, /api/service-endpoints, /api/setup)")
    void mountsBootstrapEndpoints() {
        SortedSet<String> missing = new TreeSet<>(EXPECTED_BOOTSTRAP_PATHS);
        missing.removeAll(mounted);
        assertTrue(missing.isEmpty(),
                "kompile-app-coding-tools is missing bootstrap endpoints: " + missing);
    }

    @Test
    @DisplayName("mounts no unexpected chat, crawl, contextual-intelligence, or admin-ops APIs")
    void mountsOnlyCodingToolsAndBootstrapSurface() {
        SortedSet<String> expected = new TreeSet<>();
        expected.addAll(EXPECTED_CODING_TOOLS_PATHS);
        expected.addAll(EXPECTED_BOOTSTRAP_PATHS);
        assertEquals(expected, mounted,
                "kompile-app-coding-tools classpath leaked unexpected @RestController mappings");
    }
}
