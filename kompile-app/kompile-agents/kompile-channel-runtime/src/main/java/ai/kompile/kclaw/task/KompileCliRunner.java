/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.kclaw.task;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JavaRuntimeLocator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Runs the kompile CLI's own agent via {@code kompile exec --json} as a subprocess and
 * collects its streamed JSONL output ({@code {type: session|text|tool|result|error}}).
 *
 * <p>The kompile launcher is resolved from (in order): the configured path (native binary or jar),
 * {@code PATH}, {@code ~/.kompile/bin/kompile}, installed {@code kompile-cli.jar} /
 * {@code kompile-cli-harness.jar} under {@code ~/.kompile/lib} or {@code ~/.kompile/components},
 * and dev targets. If none is found, runs fail gracefully with a clear message rather than throwing.
 */
@Slf4j
public class KompileCliRunner {

    private final ObjectMapper mapper;
    private final String configuredBinary;
    private final long timeoutMs;
    private final File workingDirectory;

    public KompileCliRunner(ObjectMapper mapper, String configuredBinary, File workingDirectory) {
        this(mapper, configuredBinary, 0L, workingDirectory);
    }

    public KompileCliRunner(ObjectMapper mapper, String configuredBinary, long timeoutMs) {
        this(mapper, configuredBinary, timeoutMs, new File(System.getProperty("user.dir", ".")));
    }

    public KompileCliRunner(
            ObjectMapper mapper,
            String configuredBinary,
            long timeoutMs,
            File workingDirectory) {
        this.mapper = mapper;
        this.configuredBinary = configuredBinary;
        // 0 (default) means unlimited — work takes time and should finish naturally unless a caller opts into a cap.
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : 0L;
        this.workingDirectory = workingDirectory != null && workingDirectory.isDirectory()
                ? workingDirectory : new File(System.getProperty("user.dir", "."));
    }

    /** Outcome of a kompile exec run. */
    public record Result(boolean success, String output, String error) {}

    /** Options forwarded to {@code kompile exec --json}. */
    public record RunOptions(
            String model,
            String agentName,
            String sessionId,
            boolean resume,
            File workingDirectory) {

        public static RunOptions ofModel(String model) {
            return new RunOptions(model, null, null, false, null);
        }
    }

    public boolean isAvailable() {
        return !resolveLauncherCommand().isEmpty();
    }

    public Result run(String task, String model) {
        return runWithOptions(task, RunOptions.ofModel(model));
    }

    public Result runWithOptions(String task, RunOptions options) {
        List<String> launcher = resolveLauncherCommand();
        if (launcher.isEmpty()) {
            return new Result(false, "",
                    "kompile CLI binary or jar not found — set 'kompile.cli.binary-path', add 'kompile' to PATH, "
                            + "or install kompile-cli under ~/.kompile.");
        }

        RunOptions opts = options != null ? options : RunOptions.ofModel(null);
        File effectiveDir = opts.workingDirectory() != null && opts.workingDirectory().isDirectory()
                ? opts.workingDirectory()
                : workingDirectory;

        List<String> cmd = new ArrayList<>(launcher);
        cmd.add("exec");
        cmd.add("--json");
        if (opts.model() != null && !opts.model().isBlank()) {
            cmd.add("--model");
            cmd.add(opts.model());
        }
        if (opts.agentName() != null && !opts.agentName().isBlank()
                && !"default".equalsIgnoreCase(opts.agentName().trim())) {
            cmd.add("--agent");
            cmd.add(opts.agentName().trim());
        }
        if (opts.sessionId() != null && !opts.sessionId().isBlank()) {
            cmd.add(opts.resume() ? "--resume" : "--session-id");
            cmd.add(opts.sessionId().trim());
        }
        if (opts.workingDirectory() != null && opts.workingDirectory().isDirectory()) {
            cmd.add("-C");
            cmd.add(opts.workingDirectory().getAbsolutePath());
        }
        cmd.add("-"); // prompt is written to stdin; never expose channel content in argv

        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(effectiveDir);
            Process process = pb.start();

            // Drain both streams concurrently so verbose diagnostics cannot fill stderr and deadlock.
            List<String> lines = new CopyOnWriteArrayList<>();
            List<String> diagnostics = new CopyOnWriteArrayList<>();
            Thread reader = drain(process.getInputStream(), lines, "kompile-exec-stdout");
            Thread errorReader = drain(process.getErrorStream(), diagnostics, "kompile-exec-stderr");

            try (java.io.OutputStream stdin = process.getOutputStream()) {
                stdin.write(task.getBytes(StandardCharsets.UTF_8));
                stdin.write('\n');
                stdin.flush();
            }

            if (timeoutMs > 0) {
                boolean finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
                if (!finished) {
                    process.destroyForcibly();
                    reader.join(2000);
                    errorReader.join(2000);
                    ParsedOutput partial = parseOutput(mapper, lines);
                    return new Result(false, partial.text(), "kompile exec timed out after " + timeoutMs + "ms");
                }
            } else {
                process.waitFor();
            }
            reader.join(2000);
            errorReader.join(2000);

            int exit = process.exitValue();
            ParsedOutput parsed = parseOutput(mapper, lines);
            if (exit == 0) {
                return new Result(true, parsed.text(), null);
            }
            String err = parsed.error() != null
                    ? parsed.error()
                    : lastDiagnostic(diagnostics, "kompile exec exited with code " + exit);
            return new Result(false, parsed.text(), err);

        } catch (Exception e) {
            return new Result(false, "", "kompile exec failed: " + e.getMessage());
        }
    }

    /** Parsed view of a kompile {@code exec --json} stream. */
    record ParsedOutput(String text, String error) {}

    private static Thread drain(
            java.io.InputStream stream, List<String> destination, String name) {
        Thread reader = new Thread(() -> {
            try (BufferedReader lines = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = lines.readLine()) != null) {
                    if (destination.size() < 10_000) destination.add(line);
                }
            } catch (Exception e) {
                // The process may close a stream during timeout/cancellation.
            }
        }, name);
        reader.setDaemon(true);
        reader.start();
        return reader;
    }

    private static String lastDiagnostic(List<String> diagnostics, String fallback) {
        if (diagnostics.isEmpty()) return fallback;
        String message = diagnostics.get(diagnostics.size() - 1).trim();
        if (message.isEmpty()) return fallback;
        return message.length() <= 500 ? message : message.substring(0, 500);
    }

    /**
     * Parse {@code kompile exec --json} JSONL lines into a final text + optional error.
     * Prefers the terminal {@code result} event's full text; otherwise concatenates {@code text}
     * deltas. Pure and side-effect free so the wire contract is unit-testable.
     */
    static ParsedOutput parseOutput(ObjectMapper mapper, List<String> lines) {
        StringBuilder deltas = new StringBuilder();
        String resultText = null;
        String error = null;
        for (String raw : lines) {
            if (raw == null) {
                continue;
            }
            String line = raw.trim();
            if (line.isEmpty() || line.charAt(0) != '{') {
                continue;
            }
            try {
                JsonNode n = mapper.readTree(line);
                switch (n.path("type").asText("")) {
                    case "text" -> deltas.append(n.path("text").asText(""));
                    case "result" -> resultText = n.path("text").asText(null);
                    case "error" -> error = n.path("message").asText(null);
                    default -> { /* session, tool, unknown — ignored for the final text */ }
                }
            } catch (Exception ignored) {
                // non-JSON line — skip
            }
        }
        String text = resultText != null ? resultText : deltas.toString();
        return new ParsedOutput(text, error);
    }

    List<String> resolveLauncherCommand() {
        if (configuredBinary != null && !configuredBinary.isBlank()) {
            if (isJarFile(configuredBinary)) {
                return List.of(JavaRuntimeLocator.javaExecutable(), "-jar", configuredBinary);
            }
            if (isExecutable(configuredBinary)) {
                return List.of(configuredBinary);
            }
        }
        String onPath = whichKompile();
        if (onPath != null) {
            return List.of(onPath);
        }
        String home = System.getProperty("user.home", "");
        String userDir = System.getProperty("user.dir", ".");
        File installFile = KompileHome.installDirectory();
        Path installDir = installFile != null ? installFile.toPath() : null;
        List<String> binaryCandidates = new ArrayList<>();
        List<String> launcherNames = ai.kompile.cli.common.util.KompileCliLauncher.executableNames();
        if (installDir != null) {
            for (String name : launcherNames) {
                binaryCandidates.add(installDir.resolve("bin").resolve(name).toString());
            }
        }
        for (String name : launcherNames) {
            binaryCandidates.add(Path.of(home, ".kompile", "bin", name).toString());
        }
        binaryCandidates.add(Path.of(userDir, "kompile-cli", "kompile-cli-main", "target", "kompile-cli-main").toString());
        for (String c : binaryCandidates) {
            if (isExecutable(c)) {
                return List.of(c);
            }
        }
        Path jar = resolveCliJar(installDir, Path.of(home, ".kompile"), Path.of(userDir));
        if (jar != null) {
            return List.of(JavaRuntimeLocator.javaExecutable(), "-jar", jar.toString());
        }
        return List.of();
    }

    private static Path resolveCliJar(Path installDir, Path kompileHome, Path userDir) {
        List<Path> directCandidates = new ArrayList<>();
        if (installDir != null) {
            directCandidates.add(installDir.resolve("lib/kompile-cli.jar"));
            directCandidates.add(installDir.resolve("lib/kompile-cli-harness.jar"));
        }
        directCandidates.add(kompileHome.resolve("lib/kompile-cli.jar"));
        directCandidates.add(kompileHome.resolve("lib/kompile-cli-harness.jar"));
        for (Path candidate : directCandidates) {
            if (isJarFile(candidate.toString())) {
                return candidate;
            }
        }
        Path componentsCli = kompileHome.resolve("components/kompile-cli");
        if (Files.isDirectory(componentsCli)) {
            try (Stream<Path> walk = Files.walk(componentsCli, 3)) {
                Path found = walk
                        .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar"))
                        .max(Comparator.comparingLong(p -> p.toFile().lastModified()))
                        .orElse(null);
                if (found != null) {
                    return found;
                }
            } catch (Exception ignored) {
                // Fall through to dev target lookup.
            }
        }
        Path devTarget = userDir.resolve("kompile-cli/kompile-cli-main/target");
        if (Files.isDirectory(devTarget)) {
            try (Stream<Path> files = Files.list(devTarget)) {
                return files
                        .filter(p -> Files.isRegularFile(p)
                                && p.getFileName().toString().endsWith("-exec.jar"))
                        .max(Comparator.comparingLong(p -> p.toFile().lastModified()))
                        .orElse(null);
            } catch (Exception ignored) {
                // No dev jar available.
            }
        }
        return null;
    }

    private static boolean isJarFile(String path) {
        if (path == null || path.isBlank() || !path.endsWith(".jar")) {
            return false;
        }
        File f = new File(path);
        return f.isFile() && f.canRead();
    }

    private static boolean isExecutable(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        File f = new File(path);
        return f.isFile() && f.canExecute();
    }

    private static String whichKompile() {
        Path found = ai.kompile.cli.common.util.KompileCliLauncher.findLauncherOnPath();
        return found != null ? found.toString() : null;
    }
}
