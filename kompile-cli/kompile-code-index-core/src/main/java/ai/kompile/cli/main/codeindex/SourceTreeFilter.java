/*
 * Copyright 2025 Kompile Inc.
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

package ai.kompile.cli.main.codeindex;

import ai.kompile.cli.main.chat.tools.SearchExclusions;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * Which directories and files of a project the code index covers. The indexer's walk and the
 * file watcher share it, so the watcher never watches a tree the index skips and never starts
 * a refresh for a file the index does not read.
 */
final class SourceTreeFilter {

    static final Set<String> IGNORED_DIRS = Set.of(
            ".git", ".svn", ".hg", "node_modules", "__pycache__", ".gradle",
            "target", "build", "dist", "out", ".idea", ".vscode", ".settings",
            ".kompile", ".claude", ".codex", ".gemini", ".opencode", ".cursor",
            "vendor", "venv", ".venv", ".tox", ".mypy_cache", ".pytest_cache", ".angular",
            ".next", ".nuxt", "coverage", ".cache", "bin", "obj"
    );

    /** Kompile's own project data, relative to the root. */
    private static final List<String> DATA_DIRS = List.of(
            "data/crawls", "data/code-projects", "data/graph", "data/markdown");

    private final Path root;
    private final SearchExclusions.GitignoreTree gitignores;

    SourceTreeFilter(Path root) {
        this.root = root.toAbsolutePath().normalize();
        this.gitignores = new SearchExclusions.GitignoreTree(this.root);
    }

    /** True when neither the index nor the watcher should descend into {@code dir}. */
    boolean skipsDirectory(Path dir) {
        Path path = dir.toAbsolutePath().normalize();
        // The root is the directory asked for: its own name never prunes it.
        if (path.equals(root) || path.getFileName() == null) return false;
        if (IGNORED_DIRS.contains(path.getFileName().toString())) return true;
        if (path.startsWith(root)) {
            String relative = root.relativize(path).toString().replace('\\', '/');
            for (String data : DATA_DIRS) {
                if (relative.equals(data) || relative.startsWith(data + "/")) return true;
            }
        }
        // Project-specific git-ignored directories, including rules in nested .gitignore files.
        return gitignores.isIgnoredDir(path);
    }

    /** True when the index reads a file with this name: a known language, not the descriptor. */
    static boolean indexesFile(Path file) {
        Path name = file.getFileName();
        return name != null && !"kompile.project.json".equals(name.toString())
                && LocalCodeIndexer.languageOf(file) != null;
    }
}
