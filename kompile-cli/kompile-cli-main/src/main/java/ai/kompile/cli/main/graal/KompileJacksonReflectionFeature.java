/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package ai.kompile.cli.main.graal;

import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeReflection;

import java.io.File;
import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * GraalVM native-image {@link Feature} that automatically registers Kompile's Jackson-bound
 * POJOs, Java records, and Picocli commands under {@code ai.kompile.*} for runtime reflection.
 *
 * <p>Hand-maintained {@code reflect-config.json} entries silently drift whenever a new config
 * class (such as {@code HarnessSourceConfig}) or record is added. Scanning the image's
 * application classpath at build time guarantees every Jackson-annotated type, nested config
 * DTO, and record under {@code ai.kompile.*} is registered without touching third-party jars.</p>
 *
 * <p>Wired into {@code -Pnative} via
 * {@code --features=ai.kompile.cli.main.graal.KompileJacksonReflectionFeature}.</p>
 */
public class KompileJacksonReflectionFeature implements Feature {

    private static final String KOMPILE_PREFIX = "ai/kompile/";
    private static final String JACKSON_ANNOTATION_PREFIX = "com.fasterxml.jackson.";
    private static final String PICOCLI_COMMAND_ANNOTATION = "picocli.CommandLine$Command";

    @Override
    public String getDescription() {
        return "Auto-registers ai.kompile.* Jackson POJOs, records, and Picocli commands for native-image reflection.";
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        ClassLoader loader = resolveClassLoader(access);
        Set<Path> scanRoots = collectApplicationRoots(access);
        Set<String> classNames = new LinkedHashSet<>();
        for (Path root : scanRoots) {
            collectFromPath(root, classNames);
        }

        int registered = 0;
        int skipped = 0;
        for (String className : classNames) {
            try {
                Class<?> clazz = access.findClassByName(className);
                if (clazz == null) {
                    clazz = Class.forName(className, false, loader);
                }
                if (!shouldRegister(clazz)) {
                    continue;
                }
                Constructor<?>[] constructors = clazz.getDeclaredConstructors();
                Method[] methods = clazz.getDeclaredMethods();
                Field[] fields = clazz.getDeclaredFields();
                if (!isFullyResolvable(clazz, constructors, methods, fields)) {
                    skipped++;
                    continue;
                }
                RuntimeReflection.register(clazz);
                RuntimeReflection.register(constructors);
                RuntimeReflection.register(methods);
                RuntimeReflection.register(fields);
                registered++;
            } catch (Throwable ignored) {
                // Optional classes whose transitive dependencies are excluded in slim images
                // (e.g., ND4J, POI, PDFBox in kompile-cli-harness) are safely skipped.
                skipped++;
            }
        }

        System.err.println("[KompileJacksonReflectionFeature] Registered " + registered
                + " ai.kompile.* classes for reflection (" + skipped + " skipped) from "
                + scanRoots.size() + " classpath location(s).");
    }

    /**
     * Verifies that a class's superclass, interfaces, record components, fields, constructors,
     * and methods all resolve on the current image classpath before handing the type to
     * {@link RuntimeReflection}. Slim distributions (such as {@code kompile-cli-harness})
     * deliberately exclude optional graph/ND4J/serving jars; registering a type whose record
     * components or signatures reference an excluded class causes {@code SVMHost.checkType} to
     * abort analysis with {@code NoClassDefFoundError}.
     */
    private static boolean isFullyResolvable(
            Class<?> clazz,
            Constructor<?>[] constructors,
            Method[] methods,
            Field[] fields) {
        try {
            for (Class<?> cur = clazz; cur != null; cur = cur.getSuperclass()) {
                cur.getInterfaces();
            }
            if (clazz.isRecord()) {
                clazz.getRecordComponents();
            }
            for (Field field : fields) {
                field.getType();
            }
            for (Constructor<?> ctor : constructors) {
                ctor.getParameterTypes();
            }
            for (Method method : methods) {
                method.getReturnType();
                method.getParameterTypes();
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Determines whether a loaded {@code ai.kompile.*} class should be registered for reflection.
     * Kept package-accessible/public for unit testing.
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

    private static ClassLoader resolveClassLoader(BeforeAnalysisAccess access) {
        for (String anchor : new String[]{
                "ai.kompile.cli.main.MainCommand",
                "ai.kompile.cli.main.sources.HarnessSourceConfig",
                "ai.kompile.cli.common.blob.BlobStoreConfig"}) {
            Class<?> clazz = access.findClassByName(anchor);
            if (clazz != null && clazz.getClassLoader() != null) {
                return clazz.getClassLoader();
            }
        }
        return KompileJacksonReflectionFeature.class.getClassLoader();
    }

    private static Set<Path> collectApplicationRoots(BeforeAnalysisAccess access) {
        Set<Path> roots = new LinkedHashSet<>();
        List<Path> appClasspath = access.getApplicationClassPath();
        if (appClasspath != null) {
            roots.addAll(appClasspath);
        }
        for (String anchor : new String[]{
                "ai.kompile.cli.main.MainCommand",
                "ai.kompile.cli.main.sources.HarnessSourceConfig",
                "ai.kompile.cli.common.blob.BlobStoreConfig",
                "ai.kompile.cli.plugin.api.CliExtensionDescriptor",
                "ai.kompile.core.agent.CliAgentRegistry",
                "ai.kompile.project.KompileCodingProject"}) {
            Class<?> clazz = access.findClassByName(anchor);
            URL location = clazz != null ? codeSourceLocation(clazz) : null;
            if (location != null) {
                try {
                    roots.add(Path.of(location.toURI()));
                } catch (Exception ignored) {
                    // Non-file URL
                }
            }
        }
        return roots;
    }

    private static URL codeSourceLocation(Class<?> clazz) {
        try {
            ProtectionDomain domain = clazz.getProtectionDomain();
            CodeSource source = domain != null ? domain.getCodeSource() : null;
            return source != null ? source.getLocation() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void collectFromPath(Path root, Set<String> classNames) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        if (Files.isDirectory(root)) {
            Path kompileDir = root.resolve("ai").resolve("kompile");
            if (Files.isDirectory(kompileDir)) {
                collectFromDir(root, kompileDir.toFile(), classNames);
            }
        } else if (Files.isRegularFile(root) && root.getFileName().toString().endsWith(".jar")) {
            collectFromJar(root.toFile(), classNames);
        }
    }

    private static void collectFromJar(File jar, Set<String> classNames) {
        try (ZipFile zip = new ZipFile(jar)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String entryName = entries.nextElement().getName();
                if (isKompileClassEntry(entryName)) {
                    classNames.add(entryToClassName(entryName));
                }
            }
        } catch (Throwable ignored) {
            // Skip unreadable or non-zip entries
        }
    }

    private static void collectFromDir(Path root, File dir, Set<String> classNames) {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                collectFromDir(root, child, classNames);
            } else {
                String relative = root.relativize(child.toPath()).toString().replace(File.separatorChar, '/');
                if (isKompileClassEntry(relative)) {
                    classNames.add(entryToClassName(relative));
                }
            }
        }
    }

    private static boolean isKompileClassEntry(String entryName) {
        if (!entryName.startsWith(KOMPILE_PREFIX) || !entryName.endsWith(".class")) {
            return false;
        }
        return !entryName.endsWith("/package-info.class") && !entryName.endsWith("/module-info.class");
    }

    private static String entryToClassName(String entryName) {
        return entryName.substring(0, entryName.length() - ".class".length()).replace('/', '.');
    }
}
