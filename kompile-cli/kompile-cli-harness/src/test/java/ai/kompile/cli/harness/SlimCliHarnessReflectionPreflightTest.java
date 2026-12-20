/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.harness;

import ai.kompile.cli.main.MainCommand;
import ai.kompile.cli.main.graal.KompileReflectionFilter;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slim-classpath preflight for GraalVM native-image reflection registration.
 *
 * <p>Scans every {@code ai.kompile.*} class in {@code kompile-cli-main} on the actual slim
 * {@code kompile-cli-harness} classpath (where optional graph/ND4J/serving jars are absent) and
 * verifies that every class accepted by {@link KompileReflectionFilter} has fully
 * resolvable enclosing hierarchies, record components, generic signatures, and transitively
 * referenced records — matching what GraalVM's {@code ReflectionDataBuilder} probes during AOT
 * analysis.</p>
 */
class SlimCliHarnessReflectionPreflightTest {

    @Test
    void everyClassRegisteredForReflectionResolvesCleanlyOnSlimClasspath() throws Exception {
        URL location = MainCommand.class.getProtectionDomain().getCodeSource().getLocation();
        Path root = Path.of(location.toURI());
        Set<String> classNames = new LinkedHashSet<>();
        collectKompileClasses(root, classNames);
        assertTrue(classNames.size() > 500, "Expected to scan kompile-cli-main classes, got " + classNames.size());

        ClassLoader loader = MainCommand.class.getClassLoader();
        List<String> failures = new ArrayList<>();
        int registered = 0;

        for (String className : classNames) {
            Class<?> clazz;
            try {
                clazz = Class.forName(className, false, loader);
                if (!KompileReflectionFilter.shouldRegister(clazz)) {
                    continue;
                }
            } catch (Throwable ignored) {
                continue;
            }
            if (!KompileReflectionFilter.isFullyResolvable(clazz)) {
                continue;
            }
            registered++;
            try {
                verifyGraalReflectionMetadata(clazz);
            } catch (Throwable t) {
                failures.add(className + " -> " + t.getClass().getName() + ": " + t.getMessage());
            }
        }

        assertTrue(registered > 100, "Expected >100 registered classes on slim classpath, got " + registered);
        assertTrue(failures.isEmpty(),
                "Classes accepted by KompileReflectionFilter failed GraalVM metadata probe on slim classpath:\n"
                        + String.join("\n", failures));
    }

    @Test
    void skipsInnerRecordsWhoseEnclosingOrReferencedTypesAreExcluded() throws Exception {
        ClassLoader loader = MainCommand.class.getClassLoader();
        Class<?> runtimeInfo = Class.forName(
                "ai.kompile.cli.main.project.LocalCrawlServingSession$RuntimeInfo", false, loader);
        assertFalse(KompileReflectionFilter.isFullyResolvable(runtimeInfo),
                "RuntimeInfo encloses LocalCrawlServingSession which implements excluded LocalServingBackend");

        Class<?> pathStep = Class.forName(
                "ai.kompile.cli.main.chat.tools.grounding.LocalGraphReasoningBridge$PathStep", false, loader);
        assertFalse(pathStep.isRecord(),
                "PathStep must not be a Java record because its GraphRelation field is excluded on slim classpath");
    }

    private static void verifyGraalReflectionMetadata(Class<?> clazz) {
        Set<Class<?>> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Class<?> declaring = clazz.getDeclaringClass();
        if (declaring != null) {
            probeHierarchy(declaring);
        }
        Class<?> enclosing = clazz.getEnclosingClass();
        if (enclosing != null) {
            probeHierarchy(enclosing);
        }
        probeHierarchy(clazz);
        clazz.getDeclaredAnnotations();
        if (clazz.isRecord()) {
            RecordComponent[] components = clazz.getRecordComponents();
            if (components != null) {
                for (RecordComponent component : components) {
                    probeType(component.getType(), visited);
                    probeType(component.getGenericType(), visited);
                }
            }
        }
        for (Field field : clazz.getDeclaredFields()) {
            probeType(field.getType(), visited);
            probeType(field.getGenericType(), visited);
        }
        for (Constructor<?> ctor : clazz.getDeclaredConstructors()) {
            for (Class<?> p : ctor.getParameterTypes()) {
                probeType(p, visited);
            }
            for (Type p : ctor.getGenericParameterTypes()) {
                probeType(p, visited);
            }
            for (Type e : ctor.getGenericExceptionTypes()) {
                probeType(e, visited);
            }
        }
        for (Method method : clazz.getDeclaredMethods()) {
            probeType(method.getReturnType(), visited);
            probeType(method.getGenericReturnType(), visited);
            for (Class<?> p : method.getParameterTypes()) {
                probeType(p, visited);
            }
            for (Type p : method.getGenericParameterTypes()) {
                probeType(p, visited);
            }
            for (Type e : method.getGenericExceptionTypes()) {
                probeType(e, visited);
            }
        }
    }

    private static void probeHierarchy(Class<?> clazz) {
        for (Class<?> cur = clazz; cur != null; cur = cur.getSuperclass()) {
            cur.getInterfaces();
            cur.getGenericSuperclass();
            cur.getGenericInterfaces();
        }
    }

    private static void probeType(Type type, Set<Class<?>> visited) {
        if (type == null) {
            return;
        }
        if (type instanceof Class<?> raw) {
            while (raw.isArray()) {
                raw = raw.getComponentType();
            }
            if (raw.isPrimitive() || !visited.add(raw)) {
                return;
            }
            probeHierarchy(raw);
            if (raw.isRecord()) {
                RecordComponent[] components = raw.getRecordComponents();
                if (components != null) {
                    for (RecordComponent rc : components) {
                        probeType(rc.getType(), visited);
                        probeType(rc.getGenericType(), visited);
                    }
                }
            }
            return;
        }
        if (type instanceof ParameterizedType pt) {
            probeType(pt.getRawType(), visited);
            probeType(pt.getOwnerType(), visited);
            for (Type arg : pt.getActualTypeArguments()) {
                probeType(arg, visited);
            }
        } else if (type instanceof GenericArrayType gat) {
            probeType(gat.getGenericComponentType(), visited);
        } else if (type instanceof WildcardType wt) {
            for (Type b : wt.getUpperBounds()) {
                probeType(b, visited);
            }
            for (Type b : wt.getLowerBounds()) {
                probeType(b, visited);
            }
        } else if (type instanceof TypeVariable<?> tv) {
            for (Type b : tv.getBounds()) {
                probeType(b, visited);
            }
        }
    }

    private static void collectKompileClasses(Path root, Set<String> out) throws Exception {
        if (Files.isDirectory(root)) {
            Path kompileDir = root.resolve("ai").resolve("kompile");
            if (Files.isDirectory(kompileDir)) {
                collectFromDir(root, kompileDir.toFile(), out);
            }
        } else if (Files.isRegularFile(root) && root.getFileName().toString().endsWith(".jar")) {
            try (ZipFile zip = new ZipFile(root.toFile())) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    String name = entries.nextElement().getName();
                    if (name.startsWith("ai/kompile/") && name.endsWith(".class")
                            && !name.endsWith("/package-info.class") && !name.endsWith("/module-info.class")) {
                        out.add(name.substring(0, name.length() - ".class".length()).replace('/', '.'));
                    }
                }
            }
        }
    }

    private static void collectFromDir(Path root, File dir, Set<String> out) {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                collectFromDir(root, child, out);
            } else {
                String rel = root.relativize(child.toPath()).toString().replace(File.separatorChar, '/');
                if (rel.startsWith("ai/kompile/") && rel.endsWith(".class")
                        && !rel.endsWith("/package-info.class") && !rel.endsWith("/module-info.class")) {
                    out.add(rel.substring(0, rel.length() - ".class".length()).replace('/', '.'));
                }
            }
        }
    }
}
