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

package ai.kompile.cli.main.chat.enforcer;

import ai.kompile.cli.main.chat.harness.HarnessConfig;
import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Draft enforcer: blocks the improvised out-of-tree draft workflow and points at the
 * version-controlled {@code draft} tool instead.
 *
 * <p>Agent swarms waiting on build windows invented their own version control: full copies of
 * repository files in {@code ~/.cache/<session>-overlay-vN/}, {@code -backup-*} trees of the
 * originals, hunks written into {@code *-draft.md} files, {@code path|base sha256|reviewed sha256}
 * manifests, and save/restore/{@code diff3} scripts that copied the overlays back. None of it was
 * versioned, attributed or visible to the diff index. This policy blocks, for native and MCP file
 * mutations and for shell commands:</p>
 * <ul>
 *   <li>writes into the managed draft repository ({@code <project>/.kompile/drafts.git});</li>
 *   <li>shadow copies — a write outside the project whose trailing path components name an
 *       existing project file (e.g. {@code ~/.cache/x/libnd4j/include/a.h}), unless the target is
 *       inside another git work tree (a real checkout, not an overlay);</li>
 *   <li>overlay/draft/backup/hunk/manifest-named paths under scratch roots ({@code ~/.cache},
 *       temp directories, session tmp);</li>
 *   <li>content written outside the project that is a base/reviewed sha256 manifest, or a
 *       scratch-root script that hashes and copies into the project (a "save script");</li>
 *   <li>shell {@code cp}/{@code rsync}/{@code install}/{@code mv}/{@code ln} copying project files
 *       out of the tree, {@code mkdir} of such paths, and {@code diff3} merges.</li>
 * </ul>
 * <p>Ordinary edits inside the project and unrelated scratch files stay allowed. Default on;
 * {@code draftEnforcerEnabled: false} in {@code ~/.kompile/harness-config.json} or
 * {@code KOMPILE_DRAFT_ENFORCER=off} disables it.</p>
 */
public final class DraftEnforcerPolicy {

    private DraftEnforcerPolicy() {}

    static final String DRAFT_REPO = ".kompile/drafts.git";

    private static final String ENV_OVERRIDE = "KOMPILE_DRAFT_ENFORCER";
    private static final long CACHE_TTL_MS = 2_000;

    /** Test seam: when non-null, wins over config and environment. */
    static volatile Boolean testOverride;
    private static volatile long cacheReadAt;
    private static volatile boolean cachedEnabled;

    /** Path components that name an improvised draft artifact. */
    private static final Pattern DRAFT_NAME = Pattern.compile(
            "(?i).*(overlay|draft|backup|hunk|manifest|stage-copy|staged-copy|_save\\.sh|-save\\.sh).*");

    /** A line of a base/reviewed hash manifest: {@code path|<sha256 or NEW>|<sha256>}. */
    private static final Pattern MANIFEST_LINE = Pattern.compile(
            "(?m)^[^|\\s]+\\|(?:[0-9a-fA-F]{64}|NEW)\\|[0-9a-fA-F]{64}(?:\\|.*)?$");

    private static final List<String> PATH_FIELDS = List.of("file_path", "path", "file", "notebook_path");
    private static final List<String> CONTENT_FIELDS = List.of("content", "new_string", "patch");
    private static final List<String> ENTRY_ARRAYS = List.of("edits", "patches", "files");

    private static final Set<String> COPY_HEADS = Set.of("cp", "rsync", "install", "mv", "ln");

    /** Correction shown with every block. */
    public static final String CORRECTION = "Use the `draft` tool instead: `draft action=create` records the change as a "
            + "version-controlled revision tied to your session, agent and model; `revise` adds revisions; `rebase` "
            + "three-way merges it onto the current project files; `apply` writes it into the project all or nothing "
            + "(audited, refuses drifted or locked files) when the build window opens; `revert` undoes an apply. "
            + "Do not keep overlay copies, backup trees, draft/hunk markdown, sha256 manifests or save scripts.";

    // ── Native / MCP file mutations ──────────────────────────────────────

    /**
     * Violation for a file-mutation tool call ({@code write}, {@code edit}, {@code edit_batch},
     * {@code edit_patch}, {@code patch}, ...), or null.
     */
    public static String mutationViolation(JsonNode args, Path workingDirectory) {
        if (args == null || !isEnabled()) return null;
        Path projectRoot = projectRoot(workingDirectory);
        List<JsonNode> nodes = new ArrayList<>();
        nodes.add(args);
        for (String array : ENTRY_ARRAYS) {
            for (JsonNode entry : args.path(array)) nodes.add(entry);
        }
        for (JsonNode node : nodes) {
            for (String field : PATH_FIELDS) {
                JsonNode value = node.get(field);
                if (value == null || !value.isTextual() || value.asText().isBlank()) continue;
                Path target = resolve(value.asText(), workingDirectory);
                if (target == null) continue;
                String violation = targetViolation(target, projectRoot);
                if (violation == null) violation = contentViolation(node, target, projectRoot);
                if (violation != null) return violation;
            }
        }
        return null;
    }

    // ── Shell commands ───────────────────────────────────────────────────

    /**
     * Violation for one shell pipeline segment, or null. {@code head} is the resolved command
     * (basename, lowercased) and {@code words} the segment's tokens.
     */
    public static String shellViolation(String head, List<String> words, Path workingDirectory) {
        if (head == null || !isEnabled()) return null;
        if (!"diff3".equals(head) && !"mkdir".equals(head) && !COPY_HEADS.contains(head)) return null;
        List<String> operands = operandsAfter(head, words);
        if ("diff3".equals(head)) {
            return "Hand merges with `diff3` are banned by the draft enforcer — keep the change in a draft and run "
                    + "`draft action=rebase`, a recorded three-way merge onto the current project files";
        }
        Path projectRoot = projectRoot(workingDirectory);
        for (String operand : operands) {
            Path target = resolve(operand, workingDirectory);
            if (target == null) continue;
            String violation = targetViolation(target, projectRoot);
            if (violation != null) return violation;
        }
        if ("mkdir".equals(head) || operands.size() < 2) return null;
        String destination = targetDirectoryOption(words);
        List<String> sources = operands;
        if (destination == null) {
            destination = operands.get(operands.size() - 1);
            sources = operands.subList(0, operands.size() - 1);
        }
        Path destinationPath = resolve(destination, workingDirectory);
        if (destinationPath == null || destinationPath.startsWith(projectRoot)) return null;
        // Copying build outputs out (jars into ~/.kompile/components, …) is legitimate; copying
        // project sources into a scratch or draft-named location is the overlay pattern.
        if (!insideScratchRoot(destinationPath) && !hasDraftName(destinationPath)) return null;
        for (String source : sources) {
            Path sourcePath = resolve(source, workingDirectory);
            if (sourcePath != null && sourcePath.startsWith(projectRoot) && !sourcePath.equals(projectRoot)
                    && !isBuildOutput(projectRoot.relativize(sourcePath))) {
                return "Copying project files out of the tree (`" + head + " " + source + " " + destination
                        + "`) creates an untracked overlay — blocked by the draft enforcer";
            }
        }
        return null;
    }

    // ── Rules ────────────────────────────────────────────────────────────

    static String targetViolation(Path target, Path projectRoot) {
        if (isUnder(target, projectRoot.resolve(DRAFT_REPO))) {
            return "The draft repository (" + DRAFT_REPO + ") is managed by the `draft` tool; it must not be "
                    + "written directly: " + target;
        }
        if (target.startsWith(projectRoot)) return null;
        if (insideScratchRoot(target) && hasDraftName(target)) {
            return "Out-of-tree draft/overlay/backup artifacts are banned by the draft enforcer: " + target;
        }
        String mirrored = mirroredProjectFile(target, projectRoot);
        if (mirrored != null) {
            return "Writing a shadow copy of project file `" + mirrored + "` outside the project (" + target
                    + ") is an untracked overlay — blocked by the draft enforcer";
        }
        return null;
    }

    private static String contentViolation(JsonNode node, Path target, Path projectRoot) {
        if (target.startsWith(projectRoot)) return null;
        for (String field : CONTENT_FIELDS) {
            JsonNode value = node.get(field);
            if (value == null || !value.isTextual()) continue;
            String content = value.asText();
            if (MANIFEST_LINE.matcher(content).find()) {
                return "Base/reviewed sha256 manifests are an improvised draft workflow, banned by the draft "
                        + "enforcer: " + target;
            }
            if (insideScratchRoot(target) && content.contains(projectRoot.toString())
                    && (content.contains("sha256sum") || content.contains("diff3"))) {
                return "Scripts that hash and copy files into the project are an improvised draft save/restore "
                        + "workflow, banned by the draft enforcer: " + target;
            }
        }
        return null;
    }

    /**
     * The project file {@code target} shadows, or null: two or more trailing path components under a
     * scratch root, three or more elsewhere (two would catch a global config file named like a project
     * one, e.g. {@code ~/.kompile/config/x.json} vs {@code <project>/config/x.json}).
     */
    private static String mirroredProjectFile(Path target, Path projectRoot) {
        if (insideGitWorkTree(target)) return null;
        int count = target.getNameCount();
        int minimum = insideScratchRoot(target) ? 2 : 3;
        for (int start = 0; start <= count - minimum; start++) {
            Path suffix = target.subpath(start, count);
            Path candidate = projectRoot.resolve(suffix.toString());
            if (Files.isRegularFile(candidate)) {
                return suffix.toString().replace('\\', '/');
            }
        }
        return null;
    }

    private static boolean hasDraftName(Path target) {
        for (Path part : target) {
            if (DRAFT_NAME.matcher(part.toString()).matches()) return true;
        }
        return false;
    }

    private static boolean insideScratchRoot(Path target) {
        String home = System.getProperty("user.home");
        if (home != null && !home.isBlank()) {
            Path homeDir = Path.of(home).toAbsolutePath().normalize();
            // Inside the home directory only the cache and session tmp are scratch, even when the
            // home itself sits under a temp directory (CI, hermetic test homes).
            if (target.startsWith(homeDir)) {
                return target.startsWith(homeDir.resolve(".cache"))
                        || target.startsWith(homeDir.resolve(".kompile").resolve("conversations"));
            }
        }
        List<Path> roots = new ArrayList<>();
        roots.add(Path.of("/tmp"));
        roots.add(Path.of("/var/tmp"));
        roots.add(Path.of("/dev/shm"));
        roots.add(Path.of("/private/tmp"));
        String tmp = System.getProperty("java.io.tmpdir");
        if (tmp != null && !tmp.isBlank()) roots.add(Path.of(tmp).toAbsolutePath().normalize());
        for (Path root : roots) {
            if (target.startsWith(root)) return true;
        }
        return false;
    }

    private static boolean insideGitWorkTree(Path target) {
        for (Path dir = target.getParent(); dir != null; dir = dir.getParent()) {
            if (Files.exists(dir.resolve(".git"))) return true;
        }
        return false;
    }

    /** The project the call works in: the enclosing git work tree, else the working directory. */
    static Path projectRoot(Path workingDirectory) {
        Path working = (workingDirectory == null ? Path.of(System.getProperty("user.dir")) : workingDirectory)
                .toAbsolutePath().normalize();
        for (Path dir = working; dir != null; dir = dir.getParent()) {
            if (Files.exists(dir.resolve(".git"))) return dir;
        }
        return working;
    }

    private static boolean isUnder(Path target, Path root) {
        return target.startsWith(root);
    }

    /** Build outputs and harness state, which are not project sources. */
    private static final Set<String> NON_SOURCE_DIRS = Set.of(
            "target", "build", "blasbuild", "out", "dist", "node_modules", ".kompile", ".git");

    private static boolean isBuildOutput(Path relative) {
        for (Path part : relative) {
            if (NON_SOURCE_DIRS.contains(part.toString())) return true;
        }
        return false;
    }

    private static Path resolve(String raw, Path workingDirectory) {
        String value = stripQuotes(raw.strip());
        if (value.isEmpty() || value.startsWith("-")) return null;
        String expanded = value.startsWith("~/") ? System.getProperty("user.home") + value.substring(1)
                : value.startsWith("$HOME/") ? System.getProperty("user.home") + value.substring(5) : value;
        try {
            Path base = workingDirectory == null ? Path.of(System.getProperty("user.dir")) : workingDirectory;
            return base.resolve(expanded).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private static String stripQuotes(String value) {
        if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                || value.startsWith("'") && value.endsWith("'"))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    /** Non-option words after the head command. */
    private static List<String> operandsAfter(String head, List<String> words) {
        List<String> operands = new ArrayList<>();
        boolean seenHead = false;
        boolean skipNext = false;
        for (String word : words) {
            String bare = stripQuotes(word);
            if (!seenHead) {
                String name = bare.contains("/") ? bare.substring(bare.lastIndexOf('/') + 1) : bare;
                if (name.toLowerCase(Locale.ROOT).equals(head)) seenHead = true;
                continue;
            }
            if (skipNext) {
                skipNext = false;
                continue;
            }
            if (bare.equals("-t") || bare.equals("--target-directory") || bare.equals("-S")
                    || bare.equals("--suffix") || bare.equals("-m") || bare.equals("--mode")) {
                skipNext = true;
                continue;
            }
            if (bare.startsWith("-")) continue;
            operands.add(bare);
        }
        return operands;
    }

    /** The {@code -t DIR} / {@code --target-directory=DIR} destination, or null. */
    private static String targetDirectoryOption(List<String> words) {
        for (int i = 0; i < words.size(); i++) {
            String word = stripQuotes(words.get(i));
            if ((word.equals("-t") || word.equals("--target-directory")) && i + 1 < words.size()) {
                return stripQuotes(words.get(i + 1));
            }
            if (word.startsWith("--target-directory=")) return word.substring("--target-directory=".length());
        }
        return null;
    }

    // ── Switch ───────────────────────────────────────────────────────────

    /** True when the draft enforcer is active (default on; env/config can disable). */
    public static boolean isEnabled() {
        Boolean override = testOverride;
        if (override != null) return override;
        String env = System.getenv(ENV_OVERRIDE);
        if (env != null && !env.isBlank()) {
            String value = env.trim().toLowerCase(Locale.ROOT);
            if (Set.of("off", "false", "0", "no", "disabled").contains(value)) return false;
            if (Set.of("on", "true", "1", "yes", "enabled").contains(value)) return true;
        }
        long now = System.currentTimeMillis();
        if (now - cacheReadAt < CACHE_TTL_MS) return cachedEnabled;
        boolean enabled;
        try {
            enabled = HarnessConfig.load().isDraftEnforcerEnabled();
        } catch (RuntimeException e) {
            enabled = true; // fail closed to the default-on posture on config read failure
        }
        cachedEnabled = enabled;
        cacheReadAt = now;
        return enabled;
    }

    /** Drop the config cache so a harness-config edit is observed on the next call. */
    static void resetCache() {
        cacheReadAt = 0;
    }
}
