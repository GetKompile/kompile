/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.pipelines.steps.samediff.media;

import ai.kompile.pipelines.framework.api.data.Data;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.autodiff.samediff.serde.SDZSerializer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

/**
 * Shared parameter and model-loading helpers for image, audio, and video
 * generation pipeline steps.
 */
final class MediaStepSupport {

    private MediaStepSupport() {
    }

    static SameDiff loadSameDiff(Path file) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            throw new IOException("Model file not found: " + file);
        }
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".sdz")) {
            return SDZSerializer.load(file.toFile(), false);
        }
        return SameDiff.load(file.toFile(), false);
    }

    static Path resolveOptionalComponent(Path baseDir, String explicitPath, String... candidateSubpaths) {
        if (explicitPath != null && !explicitPath.isBlank()) {
            Path p = Path.of(explicitPath);
            if (!p.isAbsolute() && baseDir != null) {
                p = baseDir.resolve(p);
            }
            return p.toAbsolutePath().normalize();
        }
        if (baseDir == null || !Files.isDirectory(baseDir)) {
            return null;
        }
        for (String rel : candidateSubpaths) {
            Path candidate = baseDir.resolve(rel);
            if (Files.isRegularFile(candidate)) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        return null;
    }

    static Path resolveOutputDirectory(Data input, String configuredOutputDir, String prefix) throws IOException {
        String requested = stringFromData(input, "output_dir", "outputDir");
        String target = (requested != null && !requested.isBlank()) ? requested : configuredOutputDir;
        Path dir;
        if (target != null && !target.isBlank()) {
            dir = Path.of(target).toAbsolutePath().normalize();
            Files.createDirectories(dir);
        } else {
            dir = Files.createTempDirectory("kompile-" + prefix + "-");
        }
        return dir;
    }

    static String stringParam(Map<String, Object> params, String key, String defaultValue) {
        if (params == null) return defaultValue;
        Object val = params.get(key);
        if (val == null) return defaultValue;
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? defaultValue : s;
    }

    static int intParam(Map<String, Object> params, String key, int defaultValue) {
        if (params == null) return defaultValue;
        Object val = params.get(key);
        if (val instanceof Number n) return n.intValue();
        if (val instanceof String s && !s.isBlank()) return Integer.parseInt(s.trim());
        return defaultValue;
    }

    static double doubleParam(Map<String, Object> params, String key, double defaultValue) {
        if (params == null) return defaultValue;
        Object val = params.get(key);
        if (val instanceof Number n) return n.doubleValue();
        if (val instanceof String s && !s.isBlank()) return Double.parseDouble(s.trim());
        return defaultValue;
    }

    static boolean boolParam(Map<String, Object> params, String key, boolean defaultValue) {
        if (params == null) return defaultValue;
        Object val = params.get(key);
        if (val instanceof Boolean b) return b;
        if (val instanceof String s && !s.isBlank()) return Boolean.parseBoolean(s.trim());
        return defaultValue;
    }

    static String stringFromData(Data input, String... keys) {
        if (input == null) return null;
        for (String key : keys) {
            if (input.has(key)) {
                Object val = input.get(key);
                if (val != null) {
                    String s = String.valueOf(val).trim();
                    if (!s.isEmpty()) return s;
                }
            }
        }
        return null;
    }

    static Integer intFromData(Data input, String... keys) {
        if (input == null) return null;
        for (String key : keys) {
            if (input.has(key)) {
                Object val = input.get(key);
                if (val instanceof Number n) return n.intValue();
                if (val instanceof String s && !s.isBlank()) return Integer.parseInt(s.trim());
            }
        }
        return null;
    }

    static Long longFromData(Data input, String... keys) {
        if (input == null) return null;
        for (String key : keys) {
            if (input.has(key)) {
                Object val = input.get(key);
                if (val instanceof Number n) return n.longValue();
                if (val instanceof String s && !s.isBlank()) return Long.parseLong(s.trim());
            }
        }
        return null;
    }

    static Double doubleFromData(Data input, String... keys) {
        if (input == null) return null;
        for (String key : keys) {
            if (input.has(key)) {
                Object val = input.get(key);
                if (val instanceof Number n) return n.doubleValue();
                if (val instanceof String s && !s.isBlank()) return Double.parseDouble(s.trim());
            }
        }
        return null;
    }

    static Boolean boolFromData(Data input, String... keys) {
        if (input == null) return null;
        for (String key : keys) {
            if (input.has(key)) {
                Object val = input.get(key);
                if (val instanceof Boolean b) return b;
                if (val instanceof String s && !s.isBlank()) return Boolean.parseBoolean(s.trim());
            }
        }
        return null;
    }
}
