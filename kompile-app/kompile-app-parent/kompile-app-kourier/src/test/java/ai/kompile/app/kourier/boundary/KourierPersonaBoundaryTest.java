/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.kourier.boundary;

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

@DisplayName("kompile-app-kourier mounts kourier APIs only")
class KourierPersonaBoundaryTest {

    private static final Set<String> EXPECTED_KOURIER_PATHS = Set.of("/api/kourier");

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
    @DisplayName("mounts all required kourier API families")
    void mountsRequiredKourierEndpoints() {
        for (String path : EXPECTED_KOURIER_PATHS) {
            assertTrue(mounted.contains(path), "Missing required Kourier endpoint: " + path);
        }
    }

    @Test
    @DisplayName("mounts slim bootstrap endpoints (/api/config, /api/interop, /api/service-endpoints, /api/setup)")
    void mountsBootstrapEndpoints() {
        for (String path : EXPECTED_BOOTSTRAP_PATHS) {
            assertTrue(mounted.contains(path), "Missing bootstrap endpoint: " + path);
        }
    }

    @Test
    @DisplayName("does not leak any foreign persona endpoints onto the kourier classpath")
    void mountsNoForeignEndpoints() {
        SortedSet<String> expected = new TreeSet<>();
        expected.addAll(EXPECTED_KOURIER_PATHS);
        expected.addAll(EXPECTED_BOOTSTRAP_PATHS);
        assertEquals(expected, mounted);
    }
}
