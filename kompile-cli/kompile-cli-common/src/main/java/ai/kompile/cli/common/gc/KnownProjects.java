/*
 *   Copyright 2026 Kompile Inc.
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
 *  limitations under the License.
 */

package ai.kompile.cli.common.gc;

import ai.kompile.cli.common.ChatWorkspaceStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * The project roots that keep their own {@code <project>/.kompile} store (drafts, code reviews,
 * process output, logs, caches, memory): the current project plus every project registered in
 * the chat workspace ({@code <kompile-home>/chat-workspace.json}).
 *
 * <p>Disk reporting and gc use this so project stores are visible and cleanable, not only the
 * Kompile home. Reading never creates anything when no workspace file exists.</p>
 */
public final class KnownProjects {

    public static final String WORKSPACE_FILE = "chat-workspace.json";

    private KnownProjects() {
    }

    /**
     * The current project (when it has a {@code .kompile} dir) followed by the registered
     * workspace projects. De-duplicated by real path; missing directories, roots without their
     * own {@code .kompile}, and a root whose {@code .kompile} is the Kompile home itself are skipped.
     */
    public static List<Path> roots(Path kompileHome, Path workingDirectory) {
        List<Path> candidates = new ArrayList<>();
        if (workingDirectory != null) candidates.add(workingDirectory);
        candidates.addAll(registeredRoots(kompileHome));
        Map<Path, Path> unique = new LinkedHashMap<>();
        for (Path candidate : candidates) {
            Path real = realProjectRoot(candidate, kompileHome);
            if (real != null) unique.putIfAbsent(real, real);
        }
        return List.copyOf(unique.keySet());
    }

    /** Working directories of the projects registered in the chat workspace, as recorded. */
    static List<Path> registeredRoots(Path kompileHome) {
        if (kompileHome == null) return List.of();
        Path file = kompileHome.resolve(WORKSPACE_FILE);
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return List.of();
        List<Path> out = new ArrayList<>();
        try {
            for (ChatWorkspaceStore.Project project : new ChatWorkspaceStore(file).read().projects()) {
                String dir = project.workingDirectory();
                if (dir != null && !dir.isBlank()) out.add(Path.of(dir));
            }
        } catch (IOException | RuntimeException unreadable) {
            // An unreadable workspace file hides only the registered projects; the current one still counts.
            return List.of();
        }
        return out;
    }

    /** The real path of a project root with its own {@code .kompile}, or null when it does not qualify. */
    static Path realProjectRoot(Path candidate, Path kompileHome) {
        try {
            Path real = candidate.toAbsolutePath().normalize().toRealPath();
            Path store = real.resolve(".kompile");
            if (!Files.isDirectory(store, NOFOLLOW_LINKS)) return null;
            if (kompileHome != null && Files.exists(kompileHome)
                    && store.toRealPath().equals(kompileHome.toAbsolutePath().normalize().toRealPath())) {
                return null;
            }
            return real;
        } catch (IOException | RuntimeException missing) {
            return null;
        }
    }
}
