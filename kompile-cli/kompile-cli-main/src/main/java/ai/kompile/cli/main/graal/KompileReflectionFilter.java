/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.graal;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Pure-JDK reflection candidate filter and incomplete-classpath resolvability checker used by
 * {@link KompileJacksonReflectionFeature}.
 *
 * <p>Separated from {@link KompileJacksonReflectionFeature} so slim-classpath tests (which do not
 * depend on {@code org.graalvm.nativeimage.hosted.Feature}) can exercise the exact build-time
 * resolvability logic directly.</p>
 */
public final class KompileReflectionFilter {

    private static final String JACKSON_ANNOTATION_PREFIX = "com.fasterxml.jackson.";
    private static final String PICOCLI_COMMAND_ANNOTATION = "picocli.CommandLine$Command";

    private KompileReflectionFilter() {
    }

    /**
     * Determines whether a loaded {@code ai.kompile.*} class should be registered for reflection.
     */
    public static boolean shouldRegister(Class<?> clazz) {
        if (clazz == null || clazz.isInterface() || clazz.isAnnotation()
                || clazz.isAnonymousClass() || clazz.isLocalClass() || clazz.isSynthetic()) {
            return false;
        }
        String name = clazz.getName();
        if (!name.startsWith("ai.kompile.") || name.contains(".graal.")) {
            return false;
        }
        if (clazz.isRecord()) {
            return true;
        }
        if (hasTrackedAnnotation(clazz)) {
            return true;
        }
        for (Field field : clazz.getDeclaredFields()) {
            if (hasJacksonAnnotation(field)) {
                return true;
            }
        }
        for (Constructor<?> ctor : clazz.getDeclaredConstructors()) {
            if (hasJacksonAnnotation(ctor)) {
                return true;
            }
        }
        for (Method method : clazz.getDeclaredMethods()) {
            if (hasJacksonAnnotation(method)) {
                return true;
            }
        }
        Class<?> enclosing = clazz.getEnclosingClass();
        return enclosing != null && hasJacksonAnnotation(enclosing);
    }

    /**
     * Verifies that a class's superclass, interfaces, enclosing hierarchy, record components,
     * fields, constructors, methods, and generic type arguments all resolve on the current
     * classpath before handing the type to GraalVM {@code RuntimeReflection}.
     */
    public static boolean isFullyResolvable(Class<?> clazz) {
        if (clazz == null) {
            return false;
        }
        try {
            return isFullyResolvable(
                    clazz,
                    clazz.getDeclaredConstructors(),
                    clazz.getDeclaredMethods(),
                    clazz.getDeclaredFields());
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean isFullyResolvable(
            Class<?> clazz,
            Constructor<?>[] constructors,
            Method[] methods,
            Field[] fields) {
        return isFullyResolvable(
                clazz,
                constructors,
                methods,
                fields,
                Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static boolean isFullyResolvable(
            Class<?> clazz,
            Constructor<?>[] constructors,
            Method[] methods,
            Field[] fields,
            Set<Class<?>> visited) {
        if (clazz == null) {
            return false;
        }
        while (clazz.isArray()) {
            clazz = clazz.getComponentType();
        }
        if (clazz.isPrimitive()) {
            return true;
        }
        if (!visited.add(clazz)) {
            return true;
        }
        try {
            if (!isHierarchyResolvable(clazz, visited)) {
                return false;
            }
            if (!isEnclosingHierarchyResolvable(clazz, visited)) {
                return false;
            }
            clazz.getDeclaredAnnotations();
            if (clazz.isRecord()) {
                RecordComponent[] components = clazz.getRecordComponents();
                if (components != null) {
                    for (RecordComponent component : components) {
                        if (!isTypeResolvable(component.getType(), visited)
                                || !isTypeResolvable(component.getGenericType(), visited)) {
                            return false;
                        }
                    }
                }
            }
            for (Field field : fields) {
                if (!isTypeResolvable(field.getType(), visited)
                        || !isTypeResolvable(field.getGenericType(), visited)) {
                    return false;
                }
            }
            for (Constructor<?> ctor : constructors) {
                if (!areTypesResolvable(ctor.getParameterTypes(), visited)
                        || !areTypesResolvable(ctor.getGenericParameterTypes(), visited)
                        || !areTypesResolvable(ctor.getExceptionTypes(), visited)
                        || !areTypesResolvable(ctor.getGenericExceptionTypes(), visited)) {
                    return false;
                }
            }
            for (Method method : methods) {
                if (!isTypeResolvable(method.getReturnType(), visited)
                        || !isTypeResolvable(method.getGenericReturnType(), visited)
                        || !areTypesResolvable(method.getParameterTypes(), visited)
                        || !areTypesResolvable(method.getGenericParameterTypes(), visited)
                        || !areTypesResolvable(method.getExceptionTypes(), visited)
                        || !areTypesResolvable(method.getGenericExceptionTypes(), visited)) {
                    return false;
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isHierarchyResolvable(Class<?> clazz, Set<Class<?>> visited) {
        for (Class<?> cur = clazz; cur != null; cur = cur.getSuperclass()) {
            if (!areTypesResolvable(cur.getInterfaces(), visited)) {
                return false;
            }
            if (!isTypeResolvable(cur.getGenericSuperclass(), visited)) {
                return false;
            }
            if (!areTypesResolvable(cur.getGenericInterfaces(), visited)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isEnclosingHierarchyResolvable(Class<?> clazz, Set<Class<?>> visited) {
        Class<?> declaring = clazz.getDeclaringClass();
        if (declaring != null && !isHierarchyResolvable(declaring, visited)) {
            return false;
        }
        Class<?> enclosing = clazz.getEnclosingClass();
        if (enclosing != null && enclosing != declaring && !isHierarchyResolvable(enclosing, visited)) {
            return false;
        }
        return true;
    }

    private static boolean areTypesResolvable(Type[] types, Set<Class<?>> visited) {
        if (types == null) {
            return true;
        }
        for (Type type : types) {
            if (!isTypeResolvable(type, visited)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isTypeResolvable(Type type, Set<Class<?>> visited) {
        if (type == null) {
            return true;
        }
        if (type instanceof Class<?> raw) {
            while (raw.isArray()) {
                raw = raw.getComponentType();
            }
            if (raw.isPrimitive()) {
                return true;
            }
            if (visited.contains(raw)) {
                return true;
            }
            if (raw.isRecord()) {
                return isFullyResolvable(
                        raw,
                        raw.getDeclaredConstructors(),
                        raw.getDeclaredMethods(),
                        raw.getDeclaredFields(),
                        visited);
            }
            visited.add(raw);
            return isHierarchyResolvable(raw, visited);
        }
        if (type instanceof ParameterizedType pt) {
            return isTypeResolvable(pt.getRawType(), visited)
                    && isTypeResolvable(pt.getOwnerType(), visited)
                    && areTypesResolvable(pt.getActualTypeArguments(), visited);
        }
        if (type instanceof GenericArrayType gat) {
            return isTypeResolvable(gat.getGenericComponentType(), visited);
        }
        if (type instanceof WildcardType wt) {
            return areTypesResolvable(wt.getUpperBounds(), visited)
                    && areTypesResolvable(wt.getLowerBounds(), visited);
        }
        if (type instanceof TypeVariable<?> tv) {
            return areTypesResolvable(tv.getBounds(), visited);
        }
        return true;
    }

    private static boolean hasTrackedAnnotation(Class<?> clazz) {
        for (Annotation annotation : clazz.getDeclaredAnnotations()) {
            String annName = annotation.annotationType().getName();
            if (annName.startsWith(JACKSON_ANNOTATION_PREFIX)
                    || PICOCLI_COMMAND_ANNOTATION.equals(annName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasJacksonAnnotation(AnnotatedElement element) {
        for (Annotation annotation : element.getDeclaredAnnotations()) {
            if (annotation.annotationType().getName().startsWith(JACKSON_ANNOTATION_PREFIX)) {
                return true;
            }
        }
        return false;
    }
}
