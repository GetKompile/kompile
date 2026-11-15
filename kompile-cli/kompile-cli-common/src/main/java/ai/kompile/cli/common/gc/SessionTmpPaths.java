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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

    /** A session id must never be able to escape the conversations tree. */
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9_.-]*");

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

    /** All accepted OS temp roots for this JVM. */
    private static List<Path> tmpRoots() {
        List<Path> roots = new ArrayList<>(List.of(Path.of("/tmp"), Path.of("/private/tmp")));
        String property = System.getProperty("java.io.tmpdir");
        if (property != null && !property.isBlank()) {
            roots.add(Path.of(property).toAbsolutePath().normalize());
        }
        return roots;
    }
}
