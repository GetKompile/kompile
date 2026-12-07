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

package ai.kompile.cli.main.chat.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Read-only discovery of persistent memory files authored by third-party agent harnesses
 * ({@code hermes}, {@code claude-code}, {@code codex}, {@code agy}, {@code gemini},
 * {@code qwen}, and {@code opencode}).
 *
 * <p>Discovery inspects only explicit memory/knowledge directories and well-known
 * Markdown instruction files — never credential, auth, settings, or database files — and
 * bounds file counts per harness so scans remain fast on long-lived developer machines.</p>
 */
public final class ExternalHarnessMemoryDiscovery {

    static final int MAX_FILES_PER_HARNESS = 64;
    static final long MAX_FILE_BYTES = 200_000L;

    /** Canonical ordered list of supported third-party harness IDs. */
    public static final List<String> SUPPORTED_HARNESSES = List.of(
            "hermes", "claude-code", "codex", "agy", "gemini", "qwen", "opencode");

    private static final Set<String> EXCLUDED_DIR_NAMES = Set.of(
            ".system_generated", "scratch", "logs", "log", "cache", "tmp", ".tmp",
            "node_modules", ".git", "downloads", "shell_snapshots", "shell-snapshots",
            "sessions", "conversations", "crashes", "updater", "bin", "plugins");

    private static final Set<String> EXCLUDED_FILE_NAMES = Set.of(
            "auth.json", "credentials.json", ".credentials.json", "oauth_creds.json",
            "settings.json", "mcp_config.json", "state.json", "projects.json",
            "trustedfolders.json", "trusted_hooks.json", "version.json",
            "models_cache.json", "keybindings.json", "config.json",
            "stats-cache.json", "policy-limits.json", "remote-settings.json",
            "google_accounts.json", "daemon.status.json", "knowledge.lock");

    public record DiscoveredFile(
            String harness,
            String label,
            String origin,
            Path absolutePath,
            String displayPath,
            long lastModifiedMillis,
            long sizeBytes) {}

    public record HarnessSummary(
            String harness,
            String label,
            List<Path> detectedRoots,
            List<DiscoveredFile> files) {}

    private final Path userHome;
    private final Path claudeHomeOverride;
    private final Map<String, String> env;

    public ExternalHarnessMemoryDiscovery() {
        this(Paths.get(System.getProperty("user.home", ".")), null, System.getenv());
    }

    /** Creates a discovery instance rooted at {@code userHome} with the given environment map. */
    public static ExternalHarnessMemoryDiscovery forUserHome(Path userHome, Map<String, String> env) {
        return new ExternalHarnessMemoryDiscovery(userHome, null, env);
    }

    /** Test seam matching {@code MemoryTool(Path claudeHome)}. */
    ExternalHarnessMemoryDiscovery(Path userHome, Path claudeHomeOverride, Map<String, String> env) {
        this.userHome = (userHome == null ? Paths.get(System.getProperty("user.home", ".")) : userHome)
                .toAbsolutePath().normalize();
        this.claudeHomeOverride = claudeHomeOverride == null ? null : claudeHomeOverride.toAbsolutePath().normalize();
        this.env = env == null ? Map.of() : env;
    }

    /**
     * Normalizes user-supplied harness names/aliases into canonical harness IDs:
     * {@code claude} -> {@code claude-code}, {@code antigravity} -> {@code agy}, etc.
     */
    public static String normalizeHarness(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        return switch (s) {
            case "claude", "claude_code", "claudecode" -> "claude-code";
            case "hermes-agent", "hermes_agent" -> "hermes";
            case "openai-codex", "openai_codex" -> "codex";
            case "antigravity", "antigravity-cli", "antigravity_cli" -> "agy";
            case "gemini-cli", "gemini_cli" -> "gemini";
            case "qwen-code", "qwen_code" -> "qwen";
            default -> s;
        };
    }

    public static boolean isKnownHarness(String raw) {
        String norm = normalizeHarness(raw);
        return !norm.isEmpty() && SUPPORTED_HARNESSES.contains(norm);
    }

    public static String labelFor(String harness) {
        return switch (normalizeHarness(harness)) {
            case "hermes" -> "Hermes Agent";
            case "claude-code" -> "Claude Code";
            case "codex" -> "Codex";
            case "agy" -> "Antigravity (agy)";
            case "gemini" -> "Gemini CLI";
            case "qwen" -> "Qwen Code";
            case "opencode" -> "OpenCode";
            default -> harness;
        };
    }

    // ── Root resolution ─────────────────────────────────────────────────────

    public Path resolveHermesHome() {
        return resolveEnvOrProp("kompile.hermes.home", "HERMES_HOME", userHome.resolve(".hermes"));
    }

    public Path resolveClaudeHome() {
        if (claudeHomeOverride != null) return claudeHomeOverride;
        return resolveEnvOrProp("kompile.claude.home", "CLAUDE_CONFIG_DIR", userHome.resolve(".claude"));
    }

    public Path resolveClaudeProjectMemoryDir(Path workDir) {
        String projectKey = workDir.toAbsolutePath().normalize().toString()
                .replaceAll("[^A-Za-z0-9]", "-");
        return resolveClaudeHome().resolve("projects").resolve(projectKey).resolve("memory").normalize();
    }

    public Path resolveCodexHome() {
        return resolveEnvOrProp("kompile.codex.home", "CODEX_HOME", userHome.resolve(".codex"));
    }

    /**
     * Resolves all Antigravity state roots ({@code AGY_HOME} if configured; otherwise both
     * CLI {@code ~/.gemini/antigravity-cli} and Desktop {@code ~/.gemini/antigravity}).
     */
    public List<Path> resolveAgyRoots() {
        String configured = envOrProp("kompile.agy.home", "AGY_HOME");
        if (configured != null && !configured.isBlank()) {
            Path p = Path.of(configured).toAbsolutePath().normalize();
            List<Path> expanded = new ArrayList<>();
            Path subCli = p.resolve("antigravity-cli");
            Path subDesktop = p.resolve("antigravity");
            if (Files.isDirectory(subCli)) expanded.add(subCli);
            if (Files.isDirectory(subDesktop)) expanded.add(subDesktop);
            if (!expanded.isEmpty()) return expanded;
            return List.of(p);
        }
        return List.of(
                userHome.resolve(".gemini").resolve("antigravity-cli").normalize(),
                userHome.resolve(".gemini").resolve("antigravity").normalize()
        );
    }

    /**
     * Lightweight directories suitable for {@link SemanticMemoryEngine} periodic watching
     * (explicit memory/knowledge directories only — excludes large conversation artifact trees).
     */
    public List<Path> semanticWatchDirs(Path workDir) {
        Set<Path> dirs = new LinkedHashSet<>();
        dirs.add(resolveClaudeProjectMemoryDir(workDir));
        Path hermesMem = resolveHermesHome().resolve("memories");
        if (Files.isDirectory(hermesMem)) dirs.add(hermesMem);
        Path codexMem = resolveCodexHome().resolve("memories");
        if (Files.isDirectory(codexMem)) dirs.add(codexMem);
        Path projectCodexMem = workDir.toAbsolutePath().normalize().resolve(".codex").resolve("memory");
        if (Files.isDirectory(projectCodexMem)) dirs.add(projectCodexMem);
        for (Path agyRoot : resolveAgyRoots()) {
            Path knowledge = agyRoot.resolve("knowledge");
            if (Files.isDirectory(knowledge)) dirs.add(knowledge);
        }
        return new ArrayList<>(dirs);
    }

    // ── Discovery API ───────────────────────────────────────────────────────

    /** Discovers all supported harnesses (or one filtered harness when {@code sourceFilter} is non-blank). */
    public List<HarnessSummary> discoverAll(Path workDir, String sourceFilter) {
        Path normalizedWorkDir = workDir.toAbsolutePath().normalize();
        String normalizedFilter = normalizeHarness(sourceFilter);
        List<HarnessSummary> out = new ArrayList<>();
        for (String harness : SUPPORTED_HARNESSES) {
            if (!normalizedFilter.isEmpty() && !harness.equals(normalizedFilter)) continue;
            out.add(discoverHarness(normalizedWorkDir, harness));
        }
        return out;
    }

    public HarnessSummary discoverHarness(Path workDir, String rawHarness) {
        String harness = normalizeHarness(rawHarness);
        Path wd = workDir.toAbsolutePath().normalize();
        String label = labelFor(harness);
        Set<Path> roots = new LinkedHashSet<>();
        Map<Path, DiscoveredFile> found = new LinkedHashMap<>();

        switch (harness) {
            case "hermes" -> collectHermes(wd, label, roots, found);
            case "claude-code" -> collectClaude(wd, label, roots, found);
            case "codex" -> collectCodex(wd, label, roots, found);
            case "agy" -> collectAgy(wd, label, roots, found);
            case "gemini" -> collectGemini(wd, label, roots, found);
            case "qwen" -> collectQwen(wd, label, roots, found);
            case "opencode" -> collectOpenCode(wd, label, roots, found);
            default -> {
                return new HarnessSummary(harness, label, List.of(), List.of());
            }
        }

        List<DiscoveredFile> sorted = new ArrayList<>(found.values());
        // Project files first, then newest modified, then deterministic path order.
        sorted.sort(Comparator
                .comparing((DiscoveredFile f) -> !"project".equals(f.origin()))
                .thenComparingLong(f -> -f.lastModifiedMillis())
                .thenComparing(DiscoveredFile::displayPath));
        if (sorted.size() > MAX_FILES_PER_HARNESS) {
            sorted = new ArrayList<>(sorted.subList(0, MAX_FILES_PER_HARNESS));
        }
        return new HarnessSummary(harness, label, new ArrayList<>(roots), sorted);
    }

    // ── Per-harness collectors ──────────────────────────────────────────────

    private void collectHermes(Path wd, String label, Set<Path> roots, Map<Path, DiscoveredFile> out) {
        // Project-local Hermes memory (if present)
        addProjectRelPaths(wd, "hermes", label, List.of("HERMES.md", ".hermes/memories", ".hermes/memory"), roots, out);

        // User-level Hermes home (~/.hermes/memories/ and ~/.hermes/profiles/<profile>/memories/)
        Path hermesHome = resolveHermesHome();
        if (!Files.isDirectory(hermesHome)) return;

        Path defaultMem = hermesHome.resolve("memories");
        if (Files.isDirectory(defaultMem)) {
            roots.add(defaultMem);
            walkMemoryDir(defaultMem, hermesHome, "hermes", label, "user", 3, out);
        }

        Path profilesDir = hermesHome.resolve("profiles");
        if (Files.isDirectory(profilesDir)) {
            try (Stream<Path> profiles = Files.list(profilesDir)) {
                profiles.filter(Files::isDirectory).sorted().forEach(profileDir -> {
                    Path profMem = profileDir.resolve("memories");
                    if (Files.isDirectory(profMem)) {
                        roots.add(profMem);
                        walkMemoryDir(profMem, hermesHome, "hermes", label, "user", 3, out);
                    }
                });
            } catch (IOException ignored) {
                // Ignore unreadable profile directory.
            }
        }
    }

    private void collectClaude(Path wd, String label, Set<Path> roots, Map<Path, DiscoveredFile> out) {
        // Project-local files
        addProjectRelPaths(wd, "claude-code", label,
                List.of("CLAUDE.md", "CLAUDE.local.md", ".claude/CLAUDE.md", ".claude/memory"), roots, out);

        // Project auto-memory under ~/.claude/projects/<key>/memory/
        Path projectAutoMem = resolveClaudeProjectMemoryDir(wd);
        if (Files.isDirectory(projectAutoMem)) {
            roots.add(projectAutoMem);
            walkMemoryDir(projectAutoMem, projectAutoMem, "claude-code", label, "project", 3, out);
        }

        // User-level ~/.claude/CLAUDE.md and ~/.claude/memory/
        Path claudeHome = resolveClaudeHome();
        if (Files.isDirectory(claudeHome)) {
            Path globalClaudeMd = claudeHome.resolve("CLAUDE.md");
            if (isReadableMemoryFile(globalClaudeMd)) {
                roots.add(claudeHome);
                addFile(globalClaudeMd, claudeHome, "claude-code", label, "user", out);
            }
            Path globalMemDir = claudeHome.resolve("memory");
            if (Files.isDirectory(globalMemDir)) {
                roots.add(globalMemDir);
                walkMemoryDir(globalMemDir, claudeHome, "claude-code", label, "user", 3, out);
            }
        }
    }

    private void collectCodex(Path wd, String label, Set<Path> roots, Map<Path, DiscoveredFile> out) {
        // Project-local Codex instructions & memory
        addProjectRelPaths(wd, "codex", label,
                List.of("AGENTS.md", "AGENTS.override.md", ".codex/AGENTS.md",
                        ".codex/instructions.md", ".codex/memory", ".codex/memories"),
                roots, out);

        // User-level ~/.codex/memories/, ~/.codex/AGENTS.md, ~/.codex/instructions.md, ~/.codex/rules/
        Path codexHome = resolveCodexHome();
        if (!Files.isDirectory(codexHome)) return;

        for (String named : List.of("AGENTS.md", "AGENTS.override.md", "instructions.md")) {
            Path f = codexHome.resolve(named);
            if (isReadableMemoryFile(f)) {
                roots.add(codexHome);
                addFile(f, codexHome, "codex", label, "user", out);
            }
        }
        for (String dirName : List.of("memories", "memory", "rules")) {
            Path dir = codexHome.resolve(dirName);
            if (Files.isDirectory(dir)) {
                roots.add(dir);
                walkMemoryDir(dir, codexHome, "codex", label, "user", 3, out);
            }
        }
    }

    private void collectAgy(Path wd, String label, Set<Path> roots, Map<Path, DiscoveredFile> out) {
        // Project-local Antigravity rules / memory
        addProjectRelPaths(wd, "agy", label,
                List.of(".agent/rules", ".agents/rules", ".antigravity/memory", ".antigravity/rules"),
                roots, out);

        // User-level Antigravity CLI (~/.gemini/antigravity-cli) and Desktop (~/.gemini/antigravity)
        for (Path agyRoot : resolveAgyRoots()) {
            if (!Files.isDirectory(agyRoot)) continue;
            String rootTag = agyRoot.getFileName() != null ? agyRoot.getFileName().toString() : "agy";

            Path agyGeminiMd = agyRoot.resolve("GEMINI.md");
            if (isReadableMemoryFile(agyGeminiMd)) {
                roots.add(agyRoot);
                addFileWithPrefix(agyGeminiMd, rootTag + "/GEMINI.md", "agy", label, "user", out);
            }

            // Knowledge items (<agyRoot>/knowledge/**)
            Path knowledgeDir = agyRoot.resolve("knowledge");
            if (Files.isDirectory(knowledgeDir)) {
                int before = out.size();
                walkMemoryDirWithPrefix(knowledgeDir, agyRoot, rootTag, "agy", label, "user", 4, out);
                if (out.size() > before) roots.add(knowledgeDir);
            }

            // Conversation brain markdown artifacts (<agyRoot>/brain/<conv>/*.md), excluding .system_generated & scratch
            Path brainDir = agyRoot.resolve("brain");
            if (Files.isDirectory(brainDir)) {
                int before = out.size();
                collectAgyBrainArtifacts(brainDir, agyRoot, rootTag, label, out);
                if (out.size() > before) roots.add(brainDir);
            }
        }
    }

    private void collectAgyBrainArtifacts(
            Path brainDir, Path agyRoot, String rootTag, String label, Map<Path, DiscoveredFile> out) {
        List<Path> candidates = new ArrayList<>();
        try (Stream<Path> convDirs = Files.list(brainDir)) {
            convDirs.filter(Files::isDirectory)
                    .filter(d -> !EXCLUDED_DIR_NAMES.contains(d.getFileName().toString().toLowerCase(Locale.ROOT)))
                    .forEach(convDir -> {
                        try (Stream<Path> files = Files.list(convDir)) {
                            files.filter(Files::isRegularFile)
                                    .filter(f -> f.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md"))
                                    .filter(this::isReadableMemoryFile)
                                    .forEach(candidates::add);
                        } catch (IOException ignored) {
                            // Ignore unreadable conversation dir.
                        }
                    });
        } catch (IOException ignored) {
            return;
        }
        // Keep newest artifacts first so large brain directories stay bounded.
        candidates.sort(Comparator.comparingLong(ExternalHarnessMemoryDiscovery::lastModified).reversed());
        int limit = Math.min(candidates.size(), 32);
        for (int i = 0; i < limit; i++) {
            Path file = candidates.get(i);
            String rel = rootTag + "/" + agyRoot.relativize(file).toString().replace('\\', '/');
            addFileWithPrefix(file, rel, "agy", label, "user", out);
        }
    }

    private void collectGemini(Path wd, String label, Set<Path> roots, Map<Path, DiscoveredFile> out) {
        addProjectRelPaths(wd, "gemini", label,
                List.of("GEMINI.md", ".gemini/GEMINI.md", ".gemini/memory"), roots, out);
        Path globalGemini = userHome.resolve(".gemini").resolve("GEMINI.md");
        if (isReadableMemoryFile(globalGemini)) {
            roots.add(globalGemini.getParent());
            addFile(globalGemini, userHome.resolve(".gemini"), "gemini", label, "user", out);
        }
    }

    private void collectQwen(Path wd, String label, Set<Path> roots, Map<Path, DiscoveredFile> out) {
        addProjectRelPaths(wd, "qwen", label,
                List.of("QWEN.md", ".qwen/QWEN.md", ".qwen/memory"), roots, out);
        Path globalQwen = userHome.resolve(".qwen").resolve("QWEN.md");
        if (isReadableMemoryFile(globalQwen)) {
            roots.add(globalQwen.getParent());
            addFile(globalQwen, userHome.resolve(".qwen"), "qwen", label, "user", out);
        }
    }

    private void collectOpenCode(Path wd, String label, Set<Path> roots, Map<Path, DiscoveredFile> out) {
        addProjectRelPaths(wd, "opencode", label,
                List.of(".opencode/AGENTS.md", ".opencode/memory", ".opencode/instructions.md"), roots, out);
        Path globalAgents = userHome.resolve(".config").resolve("opencode").resolve("AGENTS.md");
        if (isReadableMemoryFile(globalAgents)) {
            roots.add(globalAgents.getParent());
            addFile(globalAgents, globalAgents.getParent(), "opencode", label, "user", out);
        }
    }

    // ── File walking & filtering helpers ────────────────────────────────────

    private void addProjectRelPaths(
            Path wd, String harness, String label, List<String> relPaths,
            Set<Path> roots, Map<Path, DiscoveredFile> out) {
        for (String rel : relPaths) {
            Path candidate = wd.resolve(rel).normalize();
            if (!candidate.startsWith(wd)) continue;
            if (Files.isRegularFile(candidate) && isReadableMemoryFile(candidate)) {
                roots.add(wd);
                addFile(candidate, wd, harness, label, "project", out);
            } else if (Files.isDirectory(candidate)) {
                int before = out.size();
                walkMemoryDir(candidate, wd, harness, label, "project", 4, out);
                if (out.size() > before) roots.add(candidate);
            }
        }
    }

    private void walkMemoryDir(
            Path dir, Path baseForDisplay, String harness, String label,
            String origin, int maxDepth, Map<Path, DiscoveredFile> out) {
        walkMemoryDirWithPrefix(dir, baseForDisplay, "", harness, label, origin, maxDepth, out);
    }

    private void walkMemoryDirWithPrefix(
            Path dir, Path baseForDisplay, String prefix, String harness, String label,
            String origin, int maxDepth, Map<Path, DiscoveredFile> out) {
        try (Stream<Path> stream = Files.walk(dir, maxDepth)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> !hasExcludedDirectory(dir, p))
                    .filter(this::isReadableMemoryFile)
                    .sorted()
                    .forEach(p -> {
                        String rel = baseForDisplay.relativize(p).toString().replace('\\', '/');
                        String display = prefix.isEmpty() ? rel : prefix + "/" + rel;
                        addFileWithPrefix(p, display, harness, label, origin, out);
                    });
        } catch (IOException ignored) {
            // Ignore unreadable harness directories.
        }
    }

    private boolean hasExcludedDirectory(Path root, Path file) {
        Path rel = root.relativize(file);
        for (int i = 0; i < rel.getNameCount() - 1; i++) {
            String segment = rel.getName(i).toString().toLowerCase(Locale.ROOT);
            if (EXCLUDED_DIR_NAMES.contains(segment)) return true;
        }
        return false;
    }

    private boolean isReadableMemoryFile(Path file) {
        if (!Files.isRegularFile(file)) return false;
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (EXCLUDED_FILE_NAMES.contains(name)) return false;
        if (!(name.endsWith(".md") || name.endsWith(".txt") || name.endsWith(".json"))) return false;
        try {
            long size = Files.size(file);
            return size > 0 && size <= MAX_FILE_BYTES;
        } catch (IOException e) {
            return false;
        }
    }

    private void addFile(
            Path file, Path baseForDisplay, String harness, String label,
            String origin, Map<Path, DiscoveredFile> out) {
        Path norm = file.toAbsolutePath().normalize();
        Path normBase = baseForDisplay.toAbsolutePath().normalize();
        String display = norm.startsWith(normBase)
                ? normBase.relativize(norm).toString().replace('\\', '/')
                : norm.getFileName().toString();
        addFileWithPrefix(norm, display, harness, label, origin, out);
    }

    private void addFileWithPrefix(
            Path file, String displayPath, String harness, String label,
            String origin, Map<Path, DiscoveredFile> out) {
        Path norm = file.toAbsolutePath().normalize();
        if (out.containsKey(norm)) return;
        try {
            long size = Files.size(norm);
            long mtime = lastModified(norm);
            out.put(norm, new DiscoveredFile(harness, label, origin, norm, displayPath, mtime, size));
        } catch (IOException ignored) {
            // Skip unreadable file.
        }
    }

    private Path resolveEnvOrProp(String prop, String envKey, Path fallback) {
        String configured = envOrProp(prop, envKey);
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured).toAbsolutePath().normalize();
        }
        return fallback.toAbsolutePath().normalize();
    }

    private String envOrProp(String prop, String envKey) {
        String v = System.getProperty(prop);
        if (v != null && !v.isBlank()) return v.trim();
        v = env.get(envKey);
        return (v != null && !v.isBlank()) ? v.trim() : null;
    }

    private static long lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }
}
