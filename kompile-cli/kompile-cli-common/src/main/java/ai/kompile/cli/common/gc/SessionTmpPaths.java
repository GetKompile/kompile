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
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.common.gc;

import ai.kompile.cli.common.KompileHome;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * Maps writes to operating-system temp directories ({@code /tmp} and friends) into a
 * per-conversation scratch directory: {@code ~/.kompile/conversations/<sessionId>/tmp}.
 *
 * <p>OS temp is banned for tool writes — agents kept scattering scratch files outside the
 * Kompile home where nothing owns, archives, or garbage-collects them. Every redirected path
 * is tied to one conversation by construction, so the session's transcript retention and the
 * {@code session-tmp} gc target own it end to end.
 */
public final class SessionTmpPaths {

    /** Directory name inside each conversation. */
    public static final String DIR_NAME = "tmp";

    /** Subdirectory inside {@link #kompileTmpRoot()} that hosts embedded Tomcat working dirs. */
    public static final String TOMCAT_DIR_NAME = "tomcat";

    /** Temp-directory variables POSIX tools, Python, Node, Go and Rust read. */
    public static final List<String> TMP_ENV_VARS = List.of("TMPDIR", "TMP", "TEMP");

    /** A session id must never be able to escape the conversations tree. */
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9_.-]*");

    /** Naming pattern for per-process Tomcat runtime dirs: {@code <app>-pid<pid>-<seq>[...]}. */
    private static final Pattern TOMCAT_PID_DIR = Pattern.compile(".*-pid([0-9]+)-[0-9]+(?:-[A-Za-z0-9_-]+)?");

    private static final AtomicLong TOMCAT_DIR_SEQUENCE = new AtomicLong(0);

    /**
     * Path-like tokens rooted at an OS temp directory, matched outside a larger word so
     * {@code /var/tmp}, {@code /tmpfs} and {@code my/tmp/x} never match.
     */
    private static final Pattern TMP_TOKEN =
            Pattern.compile("(?<![A-Za-z0-9_.\\-])((?:/private)?/tmp)(/[^\\s\"'`&|;<>()\\\\]*)");

    private SessionTmpPaths() {
    }

    /** The per-session scratch root: {@code <home>/conversations/<sessionId>/tmp}. */
    public static Path sessionTmpRoot(String sessionId) {
        return sessionTmpRoot(sessionId, KompileHome.homeDirectory().toPath().resolve("conversations"));
    }

    /** Overload with an explicit conversations root (tests, alternate homes). */
    public static Path sessionTmpRoot(String sessionId, Path conversationsRoot) {
        return conversationsRoot.resolve(sessionId).resolve(DIR_NAME);
    }

    /**
     * The OS temp root an absolute path lives under ({@code /tmp}, macOS {@code /private/tmp},
     * or {@code java.io.tmpdir}), or {@code null} when the path is not a temp write target.
     * Only strict child paths count — the root itself has nothing to redirect.
     */
    public static Path osTmpRootOf(Path absolute) {
        if (absolute == null) return null;
        Path normalized = absolute.toAbsolutePath().normalize();
        for (Path root : tmpRoots()) {
            if (normalized.startsWith(root) && normalized.getNameCount() > root.getNameCount()) {
                return root;
            }
        }
        return null;
    }

    /**
     * Redirect an OS-temp path into the given session's scratch directory, preserving the
     * subpath. Returns {@code null} when the caller has no usable session id (the caller
     * must refuse the write rather than scatter files), or when the path is not under a
     * temp root.
     */
    public static Path redirect(String sessionId, Path osTmpPath) {
        return redirect(sessionId, osTmpPath, KompileHome.homeDirectory().toPath().resolve("conversations"));
    }

    public static Path redirect(String sessionId, Path osTmpPath, Path conversationsRoot) {
        if (sessionId == null || !SAFE_ID.matcher(sessionId).matches() || sessionId.contains("..")) {
            return null;
        }
        Path root = osTmpRootOf(osTmpPath);
        if (root == null) return null;
        Path normalized = osTmpPath.toAbsolutePath().normalize();
        Path remainder = root.relativize(normalized);
        if (remainder.toString().isEmpty()) return null;
        return sessionTmpRoot(sessionId, conversationsRoot).resolve(remainder);
    }

    /** Human-readable note for one redirected write, shown in the tool result. */
    public static String redirectNote(Path from, Path to) {
        return from + " is banned for writes; redirected to " + to;
    }

    /**
     * Rewrite every OS-temp path token in a shell command to the session scratch equivalent,
     * so write-then-read scripts keep working after the ban. Tokens inside {@code workingDirectory}
     * (a project may itself live under an OS temp root) are project files and stay untouched.
     * Returns the original command (never {@code null}) when there is nothing to rewrite or
     * no session to tie to.
     */
    public static String rewriteCommand(String sessionId, String command) {
        return rewriteCommand(sessionId, command, null);
    }

    public static String rewriteCommand(String sessionId, String command, Path workingDirectory) {
        if (command == null || command.isEmpty()) return command;
        Path conversations = KompileHome.homeDirectory().toPath().resolve("conversations");
        Matcher matcher = TMP_TOKEN.matcher(command);
        if (!matcher.find()) return command;
        Path sessionTmp = sessionId == null ? null : sessionTmpRoot(sessionId, conversations);
        if (sessionTmp == null) return command;
        Path project = workingDirectory == null ? null
                : workingDirectory.toAbsolutePath().normalize();
        matcher.reset();
        StringBuilder rewritten = new StringBuilder();
        while (matcher.find()) {
            Path candidate = Path.of(matcher.group(1) + matcher.group(2)).toAbsolutePath().normalize();
            if (project != null && candidate.startsWith(project)) {
                matcher.appendReplacement(rewritten, Matcher.quoteReplacement(matcher.group()));
                continue;
            }
            Path redirected = sessionTmp.resolve(Path.of(matcher.group(2).substring(1)));
            matcher.appendReplacement(rewritten, Matcher.quoteReplacement(redirected.toString()));
        }
        matcher.appendTail(rewritten);
        return rewritten.toString();
    }

    /**
     * Creates the parent directories of every path a shell rewrite would produce, so
     * redirected destinations work for commands that do not create parents themselves
     * ({@code cp}, {@code mv}, ...). Best-effort; best matched with the same arguments
     * as the {@link #rewriteCommand(String, String, Path)} call.
     */
    public static void ensureRedirectParents(String sessionId, String command, Path workingDirectory) {
        if (command == null || command.isEmpty()) return;
        Matcher matcher = TMP_TOKEN.matcher(command);
        Path project = workingDirectory == null ? null
                : workingDirectory.toAbsolutePath().normalize();
        while (matcher.find()) {
            Path candidate = Path.of(matcher.group(1) + matcher.group(2)).toAbsolutePath().normalize();
            if (project != null && candidate.startsWith(project)) continue;
            Path redirected = redirect(sessionId, candidate);
            if (redirected == null) continue;
            Path parent = redirected.getParent();
            if (parent == null) continue;
            try {
                Files.createDirectories(parent);
            } catch (IOException ignored) {
                // The command will report its own error; do not mask it.
            }
        }
    }

    /** Whether {@code absolute} is an OS temp root itself or anything under one. */
    public static boolean isOsTmpPath(Path absolute) {
        if (absolute == null) return false;
        Path normalized = absolute.toAbsolutePath().normalize();
        for (Path root : tmpRoots()) {
            if (normalized.startsWith(root)) return true;
        }
        return false;
    }

    /** Kompile's shared scratch directory for work tied to no session: {@code <home>/tmp}. */
    public static Path kompileTmpRoot() {
        return KompileHome.homeDirectory().toPath().resolve(DIR_NAME);
    }

    /** Ensures {@link #kompileTmpRoot()} exists and returns its normalized absolute path. */
    public static Path ensureKompileTmpRoot() {
        Path root = kompileTmpRoot().toAbsolutePath().normalize();
        try {
            Files.createDirectories(root);
        } catch (IOException | RuntimeException ignored) {
            // Best effort; callers still receive the canonical Kompile tmp path.
        }
        return root;
    }

    /** JVM system property argument pinning {@code java.io.tmpdir} to {@link #kompileTmpRoot()}. */
    public static String jvmTmpDirPropertyArg() {
        return "-Djava.io.tmpdir=" + ensureKompileTmpRoot();
    }

    /** Whether a JVM argument list already specifies {@code -Djava.io.tmpdir=...}. */
    public static boolean hasJvmTmpDirArg(List<String> jvmArgs) {
        if (jvmArgs == null) return false;
        for (String arg : jvmArgs) {
            if (arg != null && arg.startsWith("-Djava.io.tmpdir=")) {
                return true;
            }
        }
        return false;
    }

    /** Root directory for embedded Tomcat base/docbase directories: {@code <home>/tmp/tomcat}. */
    public static Path kompileTomcatTmpRoot() {
        return kompileTmpRoot().resolve(TOMCAT_DIR_NAME);
    }

    /**
     * Create a process- and instance-scoped directory under {@code tomcatRoot} named
     * {@code <sanitizedAppName>-pid<pid>-<seq>}, preventing collisions across concurrent Kompile
     * servers or multiple Spring contexts inside one JVM.
     */
    public static Path createTomcatInstanceDir(Path tomcatRoot, String appName) throws IOException {
        Path root = Files.createDirectories(tomcatRoot.toAbsolutePath().normalize());
        String sanitized = sanitizeTomcatAppName(appName);
        long pid = ProcessHandle.current().pid();
        long seq = TOMCAT_DIR_SEQUENCE.incrementAndGet();
        Path dir = root.resolve(sanitized + "-pid" + pid + "-" + seq);
        return Files.createDirectories(dir);
    }

    /** Extract the owning PID from a managed Tomcat directory name, or {@code -1} if unmatched. */
    public static long parseTomcatDirPid(String entryName) {
        if (entryName == null || entryName.isEmpty()) return -1L;
        Matcher matcher = TOMCAT_PID_DIR.matcher(entryName);
        if (!matcher.matches()) return -1L;
        try {
            return Long.parseLong(matcher.group(1));
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    /** Whether {@code entryName} belongs to a currently alive process. */
    public static boolean isLiveTomcatPidDir(String entryName) {
        long pid = parseTomcatDirPid(entryName);
        if (pid <= 0L) return false;
        if (pid == ProcessHandle.current().pid()) return true;
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    /**
     * Best-effort startup cleanup of orphaned Tomcat working directories left behind by processes
     * that were killed with {@code SIGKILL} or terminated via {@code Runtime.halt}. Live PIDs and
     * symlinks are never touched.
     */
    public static int sweepDeadTomcatDirs(Path tomcatRoot) {
        if (tomcatRoot == null || !Files.isDirectory(tomcatRoot, NOFOLLOW_LINKS)) return 0;
        int removed = 0;
        try (Stream<Path> entries = Files.list(tomcatRoot)) {
            for (Path entry : entries.toList()) {
                if (Files.isSymbolicLink(entry)) continue;
                String name = entry.getFileName().toString();
                long pid = parseTomcatDirPid(name);
                if (pid <= 0L || isLiveTomcatPidDir(name)) continue;
                if (deleteRecursivelyQuietly(entry)) {
                    removed++;
                }
            }
        } catch (IOException ignored) {
            // Best effort.
        }
        return removed;
    }

    /** Recursively delete {@code root} without following symlinks; returns true when gone. */
    public static boolean deleteRecursivelyQuietly(Path root) {
        if (root == null || !Files.exists(root, NOFOLLOW_LINKS)) return true;
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
            return !Files.exists(root, NOFOLLOW_LINKS);
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    private static String sanitizeTomcatAppName(String appName) {
        if (appName == null || appName.isBlank()) return "kompile-app";
        String cleaned = appName.trim().replaceAll("[^A-Za-z0-9_.-]+", "-");
        cleaned = cleaned.replaceAll("^-+|-+$", "");
        if (cleaned.isEmpty() || cleaned.contains("..")) return "kompile-app";
        return cleaned.length() > 48 ? cleaned.substring(0, 48) : cleaned;
    }

    /** Whether {@code path} equals one of the OS temp roots (excluding Kompile's own tmp). */
    public static boolean isOsTmpRoot(Path path) {
        if (path == null) return false;
        Path normalized = path.toAbsolutePath().normalize();
        for (Path root : tmpRoots()) {
            if (normalized.equals(root)) return true;
        }
        return false;
    }

    /**
     * {@link Files#createTempFile(String, String, java.nio.file.attribute.FileAttribute[])} in
     * {@link #kompileTmpRoot()} instead of the system temp directory. Kompile's own temp files
     * (configs, spools, staged downloads, helper scripts) must never land in {@code /tmp}; the
     * {@code session-tmp} gc target sweeps what a crash leaves behind.
     */
    public static Path createTempFile(String prefix, String suffix) throws IOException {
        return Files.createTempFile(Files.createDirectories(kompileTmpRoot()), prefix, suffix);
    }

    /** {@link #createTempFile} for a directory. */
    public static Path createTempDirectory(String prefix) throws IOException {
        return Files.createTempDirectory(Files.createDirectories(kompileTmpRoot()), prefix);
    }

    /**
     * The scratch directory a launch for {@code sessionId} writes temp files to: the session's
     * own tmp when the id is usable, else {@link #kompileTmpRoot()}.
     */
    public static Path scratchRoot(String sessionId) {
        if (sessionId != null && SAFE_ID.matcher(sessionId).matches() && !sessionId.contains("..")) {
            return sessionTmpRoot(sessionId);
        }
        return kompileTmpRoot();
    }

    /**
     * Point a child process's temp-directory variables ({@link #TMP_ENV_VARS}) at the Kompile
     * scratch directory for {@code sessionId}. Without this every {@code mktemp}, Python
     * {@code tempfile}, Node {@code os.tmpdir()} and {@code ${TMPDIR:-/tmp}} script fallback in
     * a tool or agent process lands in {@code /tmp}, where no command text names it and no
     * path rewrite can see it. Returns the directory, or {@code null} (environment untouched)
     * when it cannot be created.
     */
    public static Path applyTmpEnvironment(Map<String, String> environment, String sessionId) {
        if (environment == null) return null;
        Path root = scratchRoot(sessionId).toAbsolutePath().normalize();
        try {
            Files.createDirectories(root);
        } catch (IOException | RuntimeException e) {
            return null;
        }
        for (String key : TMP_ENV_VARS) {
            environment.put(key, root.toString());
        }
        return root;
    }

    /** {@link #applyTmpEnvironment} as a fresh map, for launchers that take extra variables. */
    public static Map<String, String> tmpEnvironment(String sessionId) {
        Map<String, String> environment = new LinkedHashMap<>();
        applyTmpEnvironment(environment, sessionId);
        return environment;
    }

    /**
     * All accepted OS temp roots for this JVM. When Kompile launches itself with
     * {@code -Djava.io.tmpdir=<kompileHome>/tmp}, {@code java.io.tmpdir} points inside
     * Kompile's own home directory and must NOT be classified as a banned OS temp root.
     */
    private static List<Path> tmpRoots() {
        List<Path> roots = new ArrayList<>(List.of(Path.of("/tmp"), Path.of("/private/tmp")));
        String property = System.getProperty("java.io.tmpdir");
        if (property != null && !property.isBlank()) {
            Path propPath = Path.of(property).toAbsolutePath().normalize();
            Path kompileHome = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
            if (!propPath.startsWith(kompileHome)) {
                roots.add(propPath);
            }
        }
        return roots;
    }
}
