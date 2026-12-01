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

package ai.kompile.cli.main.chat.enforcer;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.main.chat.tools.BashTool;
import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic ban on writing to the operating-system temp directory ({@code /tmp},
 * {@code /private/tmp}, {@code java.io.tmpdir}). Scratch files belong in the Kompile tmp
 * directory, which Kompile exports as {@code $TMPDIR} to every tool and agent process it
 * launches ({@link SessionTmpPaths#applyTmpEnvironment}).
 *
 * <p>Kompile's own {@code write}/{@code bash} tools already redirect {@code /tmp} paths into the
 * session scratch dir, but provider-native tools (Claude Code's Write/Edit/Bash, ...) never pass
 * through that code: this policy is the gate for them, reached through
 * {@link ShellMandatePolicy} on every lane (provider PreToolUse hook, MCP guard, inline judge
 * and keyword enforcer).</p>
 *
 * <p>Allowed: paths inside the working directory (a project, or a JUnit {@code @TempDir}, may
 * itself live under {@code /tmp}), the Kompile home and the user home; shell commands the risk
 * classifier proves read-only; and removals ({@code rm}/{@code rmdir}/{@code unlink}), which
 * clean temp up rather than fill it. {@code ${TMPDIR:-/tmp}} fallbacks are not flagged: with
 * {@code TMPDIR} exported they never reach {@code /tmp}.</p>
 */
public final class OsTmpWritePolicy {

    private OsTmpWritePolicy() {
    }

    /** File-mutation argument fields that name a target path. */
    private static final List<String> PATH_FIELDS = List.of("file_path", "path", "file", "notebook_path");

    /** Removing temp files is the cleanup this ban wants, never a new artifact. */
    private static final Set<String> REMOVAL_HEADS = Set.of("rm", "rmdir", "unlink");

    /** Moving into a temp dir makes every later relative write land there. */
    private static final Set<String> CHDIR_HEADS = Set.of("cd", "pushd");

    /**
     * An OS-temp path in command text: {@code /tmp} or {@code /private/tmp}, alone or with a
     * subpath, not inside a larger word or path ({@code /var/tmp}, {@code my/tmp},
     * {@code /tmpfs}) and not a {@code ${VAR:-/tmp}} default.
     */
    private static final Pattern TMP_REFERENCE = Pattern.compile(
            "(?<![A-Za-z0-9_.\\-/~$])((?:/private)?/tmp)"
                    + "(?=$|[/\\s\"'`;&|<>(){}\\[\\],:=])"
                    + "(/[^\\s\"'`&|;<>(){}\\[\\]\\\\]*)?");

    /**
     * Fix-it text shared by every violation.
     */
    static String guidance() {
        String tmpdir = System.getenv("TMPDIR");
        String current = tmpdir != null && !tmpdir.isBlank() && !SessionTmpPaths.isOsTmpPath(Path.of(tmpdir))
                ? " (here: " + tmpdir + ")" : "";
        return "write scratch files to the Kompile tmp directory instead: `$TMPDIR`" + current
                + ", which Kompile sets to ~/.kompile/conversations/<session>/tmp for every tool and"
                + " agent it launches, or a path inside the project. Read files already in /tmp"
                + " with the `read`/`grep` tools";
    }

    /**
     * The first OS-temp target of a file-mutation tool call ({@code write}, {@code edit},
     * {@code edit_batch}, ...), or {@code null}. Only target fields are inspected, never content.
     */
    public static String mutationTarget(JsonNode args, Path workingDirectory) {
        if (args == null || !args.isObject()) return null;
        for (String field : PATH_FIELDS) {
            JsonNode value = args.get(field);
            if (value == null || !value.isTextual() || value.asText().isBlank()) continue;
            String target = value.asText();
            if (isBannedTarget(resolve(target, workingDirectory), workingDirectory)) return target;
        }
        for (String field : List.of("edits", "patches")) {
            JsonNode entries = args.path(field);
            if (!entries.isArray()) continue;
            for (JsonNode entry : entries) {
                String target = mutationTarget(entry, workingDirectory);
                if (target != null) return target;
            }
        }
        return null;
    }

    /** Violation text for a file-mutation tool call, or {@code null}. */
    public static String mutationViolation(JsonNode args, Path workingDirectory) {
        String target = mutationTarget(args, workingDirectory);
        return target == null ? null
                : "Writing to the system temp directory is banned (" + target + ") — " + guidance();
    }

    /**
     * Violation for one shell pipeline segment, or {@code null}. {@code head} is the resolved
     * command name and {@code segmentText} the segment as written.
     */
    public static String shellViolation(String head, String segmentText, Path workingDirectory) {
        if (segmentText == null || segmentText.isBlank()) return null;
        if (head != null && REMOVAL_HEADS.contains(head)) return null;
        List<String> targets = shellTargets(segmentText, workingDirectory);
        if (targets.isEmpty()) return null;
        boolean chdir = head != null && CHDIR_HEADS.contains(head);
        if (!chdir && BashTool.isReadOnlyCommand(segmentText)) return null;
        return (chdir ? "Changing into the system temp directory is banned" : "Writing to the system temp directory is banned")
                + " (" + String.join(", ", targets) + ") — " + guidance();
    }

    /** OS-temp paths a command names outside the allowed roots, in order, without duplicates. */
    static List<String> shellTargets(String text, Path workingDirectory) {
        Set<String> targets = new LinkedHashSet<>();
        Matcher matcher = TMP_REFERENCE.matcher(text);
        while (matcher.find()) {
            String token = matcher.group(1) + (matcher.group(2) == null ? "" : matcher.group(2));
            Path path;
            try {
                path = Path.of(token).toAbsolutePath().normalize();
            } catch (InvalidPathException e) {
                path = Path.of(matcher.group(1));
            }
            if (isBannedTarget(path, workingDirectory)) targets.add(token);
        }
        return new ArrayList<>(targets);
    }

    private static Path resolve(String target, Path workingDirectory) {
        String expanded = target.startsWith("~/") ? System.getProperty("user.home") + target.substring(1) : target;
        Path base = workingDirectory != null ? workingDirectory : Path.of(System.getProperty("user.dir"));
        try {
            return base.resolve(expanded).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private static boolean isBannedTarget(Path path, Path workingDirectory) {
        if (path == null || !SessionTmpPaths.isOsTmpPath(path)) return false;
        for (Path allowed : allowedRoots(workingDirectory)) {
            if (path.startsWith(allowed)) return false;
        }
        return true;
    }

    /** Roots that stay writable even when they physically sit under an OS temp directory. */
    private static List<Path> allowedRoots(Path workingDirectory) {
        List<Path> roots = new ArrayList<>();
        Path project = workingDirectory != null ? workingDirectory : Path.of(System.getProperty("user.dir"));
        roots.add(project.toAbsolutePath().normalize());
        roots.add(KompileHome.homeDirectory().toPath().toAbsolutePath().normalize());
        String home = System.getProperty("user.home");
        if (home != null && !home.isBlank()) roots.add(Path.of(home).toAbsolutePath().normalize());
        // A project rooted AT /tmp would otherwise allow everything; temp roots never count.
        roots.removeIf(root -> root.getNameCount() == 0 || isTmpRootItself(root));
        return roots;
    }

    private static boolean isTmpRootItself(Path root) {
        return root.equals(Path.of("/tmp")) || root.equals(Path.of("/private/tmp"))
                || root.equals(Path.of(System.getProperty("java.io.tmpdir", "/tmp")).toAbsolutePath().normalize());
    }
}
