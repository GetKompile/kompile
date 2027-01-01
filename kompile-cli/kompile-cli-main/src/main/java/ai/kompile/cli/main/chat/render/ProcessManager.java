/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.render;

import ai.kompile.cli.common.gc.SessionTmpPaths;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Proper subprocess management with process group handling, kill tree,
 * timeout management, and output buffering. Comparable to OpenCode's Shell module.
 *
 * Features:
 * - Own process group/session on Linux via setsid(1), so group signals reach the whole tree
 * - Kill tree: SIGTERM → 200ms wait → SIGKILL escalation, always followed by direct
 *   destroy of the root and every descendant — a plain ProcessBuilder child is NOT a
 *   process group leader, so a group signal alone can be a silent no-op
 * - Timeout (default 120s) bounds the WHOLE call including output draining: a detached
 *   child that inherited the output pipe must never hang the caller past its deadline
 * - Output buffering with 30KB truncation for metadata
 * - Opt-in FULL capture ({@link OutputCapture#FULL}) for long builds: nothing is discarded,
 *   so an error at the end of an 11-minute run is still readable
 * - Abort signal integration
 */
public class ProcessManager {

    private static final int DEFAULT_TIMEOUT_MS = 120_000;
    private static final int SIGKILL_TIMEOUT_MS = 200;
    private static final int MAX_OUTPUT_CHARS = 30_000;

    /**
     * How much of a process's merged stdout/stderr the caller receives.
     *
     * <ul>
     *   <li>{@code HEAD} — the first {@value #MAX_OUTPUT_CHARS} chars, everything after is
     *       discarded. Right for short shell commands whose output is read inline.</li>
     *   <li>{@code FULL} — every line is streamed to a spool file with no cap. The result's
     *       {@link ProcessResult#getOutput() getOutput()} is still the bounded inline text,
     *       but {@link ProcessResult#getFullOutputFile() getFullOutputFile()} holds the whole
     *       run. Use it when the diagnostic lives at the END of a long output (a failed build
     *       prints its error last) and HEAD would lose it irrecoverably.</li>
     * </ul>
     */
    public enum OutputCapture { HEAD, FULL }
    /** Grace period after process exit for the reader to drain straggler output. */
    private static final int OUTPUT_DRAIN_TIMEOUT_MS = 5_000;
    private static final boolean IS_UNIX = !System.getProperty("os.name", "").toLowerCase().startsWith("win");
    /** setsid(1) makes the shell its own session/group leader so {@code kill -- -pid} works; absent on macOS. */
    private static final String SETSID = detectSetsid();

    /** Active processes tracked for cleanup on shutdown. */
    private static final Set<Process> ACTIVE_PROCESSES = ConcurrentHashMap.newKeySet();

    static {
        // Shutdown hook to kill all active processes
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            for (Process p : ACTIVE_PROCESSES) {
                killTree(p);
            }
        }, "process-manager-shutdown"));
    }

    /**
     * Execute a command and return the result.
     *
     * @param command     the shell command to execute
     * @param workDir     working directory
     * @param timeoutMs   timeout in milliseconds (0 = default 120s)
     * @param abortSignal abort flag (checked while waiting for the process)
     * @return the process result
     */
    public static ProcessResult execute(String command, Path workDir, int timeoutMs, AtomicBoolean abortSignal) {
        return executeInterruptibly(command, workDir, timeoutMs,
                abortSignal == null ? null : abortSignal::get);
    }

    /** Execute while observing a composed cancellation predicate. */
    public static ProcessResult executeInterruptibly(
            String command, Path workDir, int timeoutMs, BooleanSupplier abortCheck) {
        return executeInterruptibly(command, workDir, timeoutMs, abortCheck, null);
    }

    /**
     * Execute while forwarding each merged stdout/stderr line as soon as it is
     * captured. The returned result still contains the bounded canonical output.
     */
    public static ProcessResult executeInterruptibly(
            String command, Path workDir, int timeoutMs, BooleanSupplier abortCheck,
            Consumer<String> outputConsumer) {
        return executeInterruptibly(command, workDir, timeoutMs, abortCheck, outputConsumer, Map.of());
    }

    /**
     * As above, with {@code extraEnv} laid over the inherited environment (e.g. a tool's
     * {@code TMPDIR} pointing at the Kompile session scratch dir).
     */
    public static ProcessResult executeInterruptibly(
            String command, Path workDir, int timeoutMs, BooleanSupplier abortCheck,
            Consumer<String> outputConsumer, Map<String, String> extraEnv) {
        return run(command, workDir, timeoutMs, abortCheck, outputConsumer, OutputCapture.HEAD, extraEnv);
    }

    /**
     * Execute with every output line retained. The spool file lives in Kompile's tmp
     * ({@code ~/.kompile/tmp}) and is the caller's to delete ({@link ProcessResult#discardFullOutput()}).
     * A spool that cannot be created or written degrades to HEAD capture rather than failing
     * the build — the exit code is still authoritative, and the reason is recorded.
     */
    public static ProcessResult executeCapturing(
            String command, Path workDir, int timeoutMs, BooleanSupplier abortCheck,
            Consumer<String> outputConsumer) {
        return executeCapturing(command, workDir, timeoutMs, abortCheck, outputConsumer, Map.of());
    }

    /** {@link #executeCapturing} with {@code extraEnv} laid over the inherited environment. */
    public static ProcessResult executeCapturing(
            String command, Path workDir, int timeoutMs, BooleanSupplier abortCheck,
            Consumer<String> outputConsumer, Map<String, String> extraEnv) {
        return run(command, workDir, timeoutMs, abortCheck, outputConsumer, OutputCapture.FULL, extraEnv);
    }

    private static ProcessResult run(
            String command, Path workDir, int timeoutMs, BooleanSupplier abortCheck,
            Consumer<String> outputConsumer, OutputCapture capture, Map<String, String> extraEnv) {
        if (timeoutMs <= 0) timeoutMs = DEFAULT_TIMEOUT_MS;

        long startTime = System.currentTimeMillis();
        long deadline = startTime + timeoutMs;
        Process process = null;
        OutputSpool spool = null;

        try {
            if (capture == OutputCapture.FULL) {
                spool = OutputSpool.open();
            }
            List<String> argv = new ArrayList<>();
            if (SETSID != null) {
                argv.add(SETSID);
            }
            argv.addAll(shellCommand(command));
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.directory(workDir.toFile());
            pb.redirectErrorStream(true);
            pb.redirectInput(ProcessBuilder.Redirect.from(nullInputDevice()));

            // Inherit environment
            Map<String, String> env = pb.environment();
            inheritEnv(env, "PATH", "HOME", "USER", "SHELL", "LANG", "LC_ALL",
                    "JAVA_HOME", "MAVEN_HOME", "M2_HOME", "TERM");
            if (extraEnv != null) env.putAll(extraEnv);

            if (abortCheck != null && abortCheck.getAsBoolean()) {
                return new ProcessResult("", -1,
                        System.currentTimeMillis() - startTime,
                        false, true, false);
            }

            process = pb.start();
            try { process.getOutputStream().close(); } catch (IOException ignored) { }
            ACTIVE_PROCESSES.add(process);

            // Close the small check/start race before a fast command can finish.
            if (abortCheck != null && abortCheck.getAsBoolean()) {
                killTree(process);
                return new ProcessResult("", -1,
                        System.currentTimeMillis() - startTime,
                        false, true, false);
            }

            final Process proc = process;

            // Output is read on its own thread: the pipe can outlive the process (a
            // backgrounded child that inherited stdout keeps the write end open), and a
            // read on the calling thread would block past any timeout.
            final StringBuilder output = new StringBuilder();
            final AtomicBoolean outputTruncated = new AtomicBoolean(false);
            final Object outputCallbackLock = new Object();
            final AtomicReference<Consumer<String>> liveOutput =
                    new AtomicReference<>(outputConsumer);
            final OutputSpool spoolSink = spool;
            Thread reader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (spoolSink != null) {
                            spoolSink.write(line);
                        }
                        synchronized (output) {
                            if (output.length() < MAX_OUTPUT_CHARS) {
                                output.append(line).append('\n');
                            } else {
                                outputTruncated.set(true);
                            }
                        }
                        Consumer<String> sink = liveOutput.get();
                        if (sink != null) {
                            synchronized (outputCallbackLock) {
                                sink = liveOutput.get();
                                if (sink != null) {
                                    try {
                                        sink.accept(line);
                                    } catch (RuntimeException ignored) {
                                        // Rendering failures must not terminate the command.
                                    }
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {
                    // Stream closed by a kill — nothing to report
                }
            }, "process-output-" + proc.pid());
            reader.setDaemon(true);
            reader.start();

            // Wait for exit, abort, or the deadline — whichever comes first.
            boolean timedOut = false;
            boolean aborted = false;
            while (proc.isAlive()) {
                if (abortCheck != null && abortCheck.getAsBoolean()) {
                    aborted = true;
                    break;
                }
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    timedOut = true;
                    break;
                }
                proc.waitFor(Math.min(remaining, 100), TimeUnit.MILLISECONDS);
            }

            if (timedOut || aborted) {
                killTree(proc);
            }

            // Let the reader drain the tail, then abandon it (daemon thread) — a
            // detached pipe holder must not stall the call.
            reader.join((timedOut || aborted) ? 500 : OUTPUT_DRAIN_TIMEOUT_MS);
            // A detached child may keep the pipe open after the root exits. Stop
            // display callbacks before returning even if the daemon reader remains.
            synchronized (outputCallbackLock) {
                liveOutput.set(null);
            }

            long durationMs = System.currentTimeMillis() - startTime;
            Path fullOutputFile = null;
            String captureWarning = null;
            if (spool != null) {
                spool.close();
                fullOutputFile = spool.file();
                captureWarning = spool.failure();
            }
            String outputStr;
            synchronized (output) {
                outputStr = output.toString();
            }
            boolean truncated = outputTruncated.get();
            if (truncated) {
                outputStr += "\n... (output truncated at " + MAX_OUTPUT_CHARS + " chars)";
            }

            if (timedOut) {
                return new ProcessResult(outputStr, -1, durationMs, true, false, truncated,
                        fullOutputFile, captureWarning);
            }
            if (aborted) {
                return new ProcessResult(outputStr, -1, durationMs, false, true, truncated,
                        fullOutputFile, captureWarning);
            }
            return new ProcessResult(outputStr, process.exitValue(), durationMs, false, false, truncated,
                    fullOutputFile, captureWarning);

        } catch (Exception e) {
            if (process != null) {
                killTree(process);
            }
            if (spool != null) {
                spool.close();
                spool.discard();
            }
            long durationMs = System.currentTimeMillis() - startTime;
            return new ProcessResult("Error: " + e.getMessage(), -1, durationMs, false, false, false);
        } finally {
            if (process != null) {
                ACTIVE_PROCESSES.remove(process);
            }
        }
    }

    /**
     * Kill process tree: SIGTERM → wait 200ms → SIGKILL, verified.
     * On Unix the process group is signalled first (effective when the process was
     * spawned via setsid and leads its own group), then the root and every descendant
     * are destroyed directly — the group signal alone reaches nothing when the child
     * is not a group leader.
     */
    public static void killTree(Process process) {
        if (process == null || !process.isAlive()) return;

        long pid = process.pid();
        // Snapshot before killing the root — descendants reparent once it dies.
        List<ProcessHandle> descendants = process.descendants().toList();

        if (IS_UNIX) {
            try {
                new ProcessBuilder("kill", "-TERM", "--", "-" + pid)
                        .redirectErrorStream(true).start().waitFor(1, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // fall through to direct destroy below
            }
        } else {
            // Windows: use taskkill /f /t
            try {
                new ProcessBuilder("taskkill", "/pid", String.valueOf(pid), "/f", "/t")
                        .redirectErrorStream(true).start().waitFor(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                process.destroyForcibly();
            }
        }

        // The group kill is best-effort; always destroy the root and descendants directly.
        process.destroy();
        descendants.forEach(ProcessHandle::destroy);

        try {
            if (!process.waitFor(SIGKILL_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                if (IS_UNIX) {
                    try {
                        new ProcessBuilder("kill", "-9", "--", "-" + pid)
                                .redirectErrorStream(true).start().waitFor(1, TimeUnit.SECONDS);
                    } catch (Exception ignored) {
                        // destroyForcibly below is the fallback
                    }
                }
                process.destroyForcibly();
                descendants.forEach(ProcessHandle::destroyForcibly);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            descendants.forEach(ProcessHandle::destroyForcibly);
        }
    }

    /**
     * Null device for non-interactive child stdin so commands reading stdin receive immediate EOF
     * instead of deadlocking on an open pipe.
     */
    public static File nullInputDevice() {
        return new File(IS_UNIX ? "/dev/null" : "NUL");
    }

    /**
     * Resolve the cross-platform shell argv for executing a command string.
     * On Unix, uses {@code bash -c}. On Windows, prefers native Git Bash / MSYS2 bash while
     * explicitly skipping WSL {@code System32/bash.exe} and {@code WindowsApps/bash.exe} stubs
     * (which hang or fail on Windows paths), falling back to {@code cmd.exe /c}.
     */
    public static List<String> shellCommand(String command) {
        return shellCommand(command, IS_UNIX, System.getenv(),
                path -> Files.isRegularFile(path));
    }

    static List<String> shellCommand(String command, boolean unix, Map<String, String> env,
                                     java.util.function.Predicate<Path> fileExists) {
        if (unix) {
            return List.of("bash", "-c", command);
        }
        String gitBash = findWindowsNativeBash(env, fileExists);
        if (gitBash != null) {
            return List.of(gitBash, "-c", command);
        }
        String comspec = envValueIgnoreCase(env, "COMSPEC");
        if (comspec == null || comspec.isBlank()) {
            comspec = "cmd.exe";
        }
        return List.of(comspec, "/c", command);
    }

    private static String findWindowsNativeBash(Map<String, String> env,
                                                java.util.function.Predicate<Path> fileExists) {
        List<String> candidates = new ArrayList<>();
        String programFiles = envValueIgnoreCase(env, "ProgramFiles");
        String programFilesX86 = envValueIgnoreCase(env, "ProgramFiles(x86)");
        String localAppData = envValueIgnoreCase(env, "LOCALAPPDATA");
        for (String base : new String[]{programFiles, programFilesX86}) {
            if (base != null && !base.isBlank()) {
                candidates.add(base + "\\Git\\bin\\bash.exe");
                candidates.add(base + "\\Git\\usr\\bin\\bash.exe");
            }
        }
        if (localAppData != null && !localAppData.isBlank()) {
            candidates.add(localAppData + "\\Programs\\Git\\bin\\bash.exe");
            candidates.add(localAppData + "\\Programs\\Git\\usr\\bin\\bash.exe");
        }
        for (String candidate : candidates) {
            if (isSafeWindowsBashCandidate(candidate, fileExists)) {
                return candidate;
            }
        }
        String pathEnv = envValueIgnoreCase(env, "PATH");
        if (pathEnv != null && !pathEnv.isBlank()) {
            for (String rawDir : pathEnv.split(";")) {
                String dir = rawDir.trim().replace("\"", "");
                if (dir.isEmpty()) continue;
                String candidate = dir.endsWith("\\") || dir.endsWith("/")
                        ? dir + "bash.exe" : dir + "\\bash.exe";
                if (isSafeWindowsBashCandidate(candidate, fileExists)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private static boolean isSafeWindowsBashCandidate(String rawPath,
                                                      java.util.function.Predicate<Path> fileExists) {
        String normalized = rawPath.replace('/', '\\').toLowerCase(java.util.Locale.ROOT);
        // Never select WSL / Store stubs: they hang waiting for WSL init or fail on Windows paths.
        if (normalized.contains("\\windows\\system32\\")
                || normalized.contains("\\windows\\syswow64\\")
                || normalized.contains("\\windowsapps\\")) {
            return false;
        }
        try {
            return fileExists.test(Path.of(rawPath));
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String envValueIgnoreCase(Map<String, String> env, String key) {
        if (env == null || key == null) return null;
        String exact = env.get(key);
        if (exact != null) return exact;
        for (Map.Entry<String, String> entry : env.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static String detectSetsid() {
        if (!IS_UNIX) return null;
        for (String candidate : new String[]{"/usr/bin/setsid", "/bin/setsid"}) {
            File f = new File(candidate);
            if (f.canExecute()) return candidate;
        }
        return null;
    }

    private static void inheritEnv(Map<String, String> env, String... keys) {
        for (String key : keys) {
            String val = System.getenv(key);
            if (val != null) env.put(key, val);
        }
    }

    /**
     * Result of a process execution.
     */
    public static class ProcessResult {
        private final String output;
        private final int exitCode;
        private final long durationMs;
        private final boolean timedOut;
        private final boolean aborted;
        private final boolean outputTruncated;
        private final Path fullOutputFile;
        private final String captureWarning;

        public ProcessResult(String output, int exitCode, long durationMs,
                              boolean timedOut, boolean aborted, boolean outputTruncated) {
            this(output, exitCode, durationMs, timedOut, aborted, outputTruncated, null, null);
        }

        ProcessResult(String output, int exitCode, long durationMs,
                      boolean timedOut, boolean aborted, boolean outputTruncated,
                      Path fullOutputFile, String captureWarning) {
            this.output = output;
            this.exitCode = exitCode;
            this.durationMs = durationMs;
            this.timedOut = timedOut;
            this.aborted = aborted;
            this.outputTruncated = outputTruncated;
            this.fullOutputFile = fullOutputFile;
            this.captureWarning = captureWarning;
        }

        public String getOutput() { return output; }
        public int getExitCode() { return exitCode; }
        public long getDurationMs() { return durationMs; }
        public boolean isTimedOut() { return timedOut; }
        public boolean isAborted() { return aborted; }
        public boolean isOutputTruncated() { return outputTruncated; }
        public boolean isSuccess() { return exitCode == 0 && !timedOut && !aborted; }

        /**
         * File holding every line of merged output, or {@code null} when the run used
         * {@link OutputCapture#HEAD} or the spool could not be created. The file is the
         * caller's to delete via {@link #discardFullOutput()} once it has consumed it.
         */
        public Path getFullOutputFile() { return fullOutputFile; }

        /** Why FULL capture degraded to HEAD capture, or {@code null} when it did not. */
        public String getCaptureWarning() { return captureWarning; }

        /**
         * The complete output when it was spooled (never truncated), otherwise the bounded
         * inline output. Never returns {@code null}; an unreadable spool yields the inline
         * output prefixed with the reason.
         */
        public String getFullOutput() {
            if (fullOutputFile == null) {
                return output;
            }
            try {
                return Files.readString(fullOutputFile);
            } catch (IOException | RuntimeException failure) {
                return (captureWarning == null
                        ? "Full output could not be read: " + failure.getMessage()
                        : captureWarning) + "\n" + output;
            }
        }

        /** Delete the spool file, if any. Safe to call repeatedly. */
        public void discardFullOutput() {
            if (fullOutputFile == null) return;
            try {
                Files.deleteIfExists(fullOutputFile);
            } catch (IOException ignored) {
                // A leaked temp file is harmless; nothing else to do.
            }
        }
    }

    /**
     * Append-only spool for {@link OutputCapture#FULL}. Writes are serialised by the single
     * reader thread that owns it. Any I/O failure is latched: the reader keeps draining the
     * process pipe (so the build is never blocked on a broken sink) and the result reports
     * why the full output is missing.
     */
    private static final class OutputSpool implements AutoCloseable {
        private final Path file;
        private final BufferedWriter writer;
        private volatile String failure;

        private OutputSpool(Path file, BufferedWriter writer) {
            this.file = file;
            this.writer = writer;
        }

        static OutputSpool open() {
            Path file = null;
            try {
                file = SessionTmpPaths.createTempFile("kompile-build-output-", ".log");
                return new OutputSpool(file, Files.newBufferedWriter(file, StandardCharsets.UTF_8));
            } catch (IOException e) {
                if (file != null) {
                    try {
                        Files.deleteIfExists(file);
                    } catch (IOException ignored) {
                        // Best effort cleanup.
                    }
                }
                return new OutputSpool(null, null, "Full output capture unavailable ("
                        + e.getClass().getSimpleName() + "); only the first "
                        + MAX_OUTPUT_CHARS + " chars were retained.");
            }
        }

        private OutputSpool(Path file, BufferedWriter writer, String failure) {
            this.file = file;
            this.writer = writer;
            this.failure = failure;
        }

        Path file() { return file; }
        String failure() { return failure; }

        void write(String line) {
            if (writer == null) return;
            try {
                writer.write(line);
                writer.write('\n');
            } catch (IOException e) {
                failure = "Full output capture stopped mid-run (" + e.getClass().getSimpleName()
                        + "); the spool is incomplete from that point.";
            }
        }

        @Override
        public void close() {
            if (writer == null) return;
            try {
                writer.close();
            } catch (IOException e) {
                failure = "Full output capture could not be flushed ("
                        + e.getClass().getSimpleName() + ").";
            }
        }

        void discard() {
            if (file == null) return;
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
                // Best effort cleanup.
            }
        }
    }
}
