/*
 * Copyright 2026 Kompile Inc.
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
package ai.kompile.cli.common.util;

import ai.kompile.cli.common.KompileHome;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Resolves the command that runs the installed {@code kompile} CLI, for app personas that hand
 * work to it (credential-bearing GitHub calls, sources, auth) instead of reading
 * {@code ~/.kompile/auth.json} themselves.
 *
 * <p>Order: {@code kompile.cli.binary} / {@code KOMPILE_CLI_BINARY} / {@code KOMPILE_CLI}, then
 * {@code kompile.cli.jar} / {@code KOMPILE_CLI_JAR}; then the installation's {@code bin/kompile},
 * {@code lib/kompile-cli.jar} and {@code lib/kompile-cli-harness.jar} (install root, then
 * {@code ~/.kompile}); then {@code kompile} on the {@code PATH}.</p>
 */
public final class KompileCliLauncher {

    private KompileCliLauncher() {
    }

    public static List<String> resolve() throws IOException {
        String explicitBinary = firstNonBlank(
                System.getProperty("kompile.cli.binary"),
                System.getenv("KOMPILE_CLI_BINARY"), System.getenv("KOMPILE_CLI"));
        String explicitJar = firstNonBlank(
                System.getProperty("kompile.cli.jar"), System.getenv("KOMPILE_CLI_JAR"));
        List<String> configured = resolveExplicit(explicitBinary, explicitJar);
        if (!configured.isEmpty()) return configured;

        Path install = KompileHome.installDirectory().toPath().toAbsolutePath().normalize();
        Path binary = firstExecutable(
                resolveInstalledLauncher(install),
                resolveInstalledLauncherInBin(KompileHome.binDirectory().toPath()));
        if (binary != null) return List.of(binary.toString());
        Path home = KompileHome.homeDirectory().toPath();
        Path jar = firstJar(
                install.resolve("lib/kompile-cli.jar"),
                install.resolve("lib/kompile-cli-harness.jar"),
                home.resolve("lib/kompile-cli.jar"),
                home.resolve("lib/kompile-cli-harness.jar"));
        if (jar != null) return List.of(JavaRuntimeLocator.javaExecutable(), "-jar", jar.toString());
        binary = findLauncherOnPath();
        if (binary != null) return List.of(binary.toString());
        throw new IOException("No Kompile CLI found; set KOMPILE_CLI_BINARY / KOMPILE_CLI_JAR "
                + "or install Kompile under " + install);
    }

    /** Candidate launcher filenames for the current OS, ordered by preference. */
    public static List<String> executableNames() {
        return isWindows()
                ? List.of("kompile.exe", "kompile.cmd", "kompile.bat", "kompile")
                : List.of("kompile");
    }

    /** Resolves an installed {@code bin/kompile*} launcher under {@code installDirectory}, or null. */
    public static Path resolveInstalledLauncher(Path installDirectory) {
        if (installDirectory == null) return null;
        return resolveInstalledLauncherInBin(installDirectory.resolve("bin"));
    }

    /** Resolves a {@code kompile*} launcher directly inside a {@code bin} directory, or null. */
    public static Path resolveInstalledLauncherInBin(Path binDirectory) {
        if (binDirectory == null) return null;
        for (String name : executableNames()) {
            Path candidate = binDirectory.resolve(name).toAbsolutePath().normalize();
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /** Resolves a {@code kompile*} launcher on {@code PATH}, or null. */
    public static Path findLauncherOnPath() {
        for (String name : executableNames()) {
            Path found = findOnPath(name);
            if (found != null) return found;
        }
        return null;
    }

    /** An explicitly configured binary or jar; empty when neither is configured. */
    public static List<String> resolveExplicit(String explicitBinary, String explicitJar) throws IOException {
        if (explicitBinary != null && !explicitBinary.isBlank()) {
            Path binary = executable(explicitBinary);
            if (binary == null) {
                throw new IOException("Configured Kompile CLI binary is not executable: " + explicitBinary);
            }
            return List.of(binary.toString());
        }
        if (explicitJar != null && !explicitJar.isBlank()) {
            Path jar = regularJar(explicitJar);
            if (jar == null) {
                throw new IOException("Configured Kompile CLI jar is not readable: " + explicitJar);
            }
            return List.of(JavaRuntimeLocator.javaExecutable(), "-jar", jar.toString());
        }
        return List.of();
    }

    private static Path executable(String value) {
        try {
            Path path = Path.of(value).toAbsolutePath().normalize();
            return Files.isRegularFile(path) && Files.isExecutable(path) ? path : null;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static Path firstExecutable(Path... candidates) {
        for (Path candidate : candidates) {
            if (candidate != null && Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        return null;
    }

    private static Path firstJar(Path... candidates) {
        for (Path candidate : candidates) {
            Path jar = regularJar(candidate.toString());
            if (jar != null) return jar;
        }
        return null;
    }

    private static Path regularJar(String value) {
        try {
            Path path = Path.of(value).toAbsolutePath().normalize();
            return Files.isRegularFile(path) && path.getFileName().toString().endsWith(".jar") ? path : null;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static Path findOnPath(String executable) {
        String path = System.getenv("PATH");
        if (path == null || path.isBlank()) return null;
        for (String entry : path.split(File.pathSeparator)) {
            if (entry.isBlank()) continue;
            try {
                Path candidate = Path.of(entry).resolve(executable);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return candidate.toAbsolutePath().normalize();
                }
            } catch (RuntimeException invalid) {
                // A malformed PATH entry is skipped.
            }
        }
        return null;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return "";
    }
}
