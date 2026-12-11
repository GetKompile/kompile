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
 *  limitations under the License.
 */

package ai.kompile.cli.main;

import ai.kompile.cli.common.ChatWorkspaceStore;
import ai.kompile.cli.common.gc.GcConfig;
import ai.kompile.cli.common.gc.KnownProjects;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code kompile gc}: the current project only by default, every known project with --all-projects. */
@TemporaryUserHome
class GcCommandTest {

    @Test
    void allProjectsAddsEveryRegisteredProjectToTheRunsProjectRoots(@TempDir Path work) throws Exception {
        Path current = Files.createDirectories(work.resolve("current/.kompile")).getParent().toRealPath();
        Path other = Files.createDirectories(work.resolve("other/.kompile")).getParent().toRealPath();
        Path kompileHome = Files.createDirectories(Path.of(System.getProperty("user.home"), ".kompile"));
        new ChatWorkspaceStore(kompileHome.resolve(KnownProjects.WORKSPACE_FILE)).register(other);

        GcCommand plain = new GcCommand();
        new CommandLine(plain).parseArgs("run");
        assertEquals(List.of(current), plain.buildOptions(GcConfig.load(), kompileHome, current).projectRoots());

        GcCommand all = new GcCommand();
        new CommandLine(all).parseArgs("run", "--all-projects", "--yes");
        assertEquals(List.of(current, other), all.buildOptions(GcConfig.load(), kompileHome, current).projectRoots());
    }
}
