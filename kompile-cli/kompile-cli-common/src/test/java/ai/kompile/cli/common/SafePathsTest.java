/*
 * Copyright 2026 Kompile Inc.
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
package ai.kompile.cli.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SafePathsTest {

    @TempDir
    Path temp;

    @Test
    void allowsTrustedOsMountSymlinkAncestorLikeBazziteHome() throws Exception {
        Path varHome = Files.createDirectories(temp.resolve("var/home"));
        Path bazziteHome = Files.createDirectories(varHome.resolve("bazzite/.kompile"));
        Path homeMount = Files.createSymbolicLink(temp.resolve("home"), varHome);

        // Non-existent target under a trusted OS mount symlink (first run before extensions/ exists).
        Path extensions = homeMount.resolve("bazzite/.kompile/extensions");
        Path resolved = SafePaths.requireNoUntrustedSymlinks(
                extensions, "Symlink is not allowed", homeMount::equals);
        assertEquals(bazziteHome.toRealPath().resolve("extensions"), resolved);

        // Existing target under a trusted OS mount symlink.
        Files.createDirectories(bazziteHome.resolve("extensions"));
        Path installedJson = extensions.resolve("installed.json");
        Path resolvedFile = SafePaths.requireNoUntrustedSymlinks(
                installedJson, "Symlink is not allowed", homeMount::equals);
        assertEquals(bazziteHome.toRealPath().resolve("extensions/installed.json"), resolvedFile);
    }

    @Test
    void stillRejectsUserControlledSymlinksUnderTrustedOsMount() throws Exception {
        Path varHome = Files.createDirectories(temp.resolve("var/home"));
        Path bazzite = Files.createDirectories(varHome.resolve("bazzite"));
        Path outside = Files.createDirectories(temp.resolve("outside"));
        Path homeMount = Files.createSymbolicLink(temp.resolve("home"), varHome);

        // Attacker symlinks ~/.kompile -> outside; even with /home trusted, ~/.kompile must fail.
        Files.createSymbolicLink(bazzite.resolve(".kompile"), outside);
        Path extensions = homeMount.resolve("bazzite/.kompile/extensions");
        IOException failure = assertThrows(IOException.class,
                () -> SafePaths.requireNoUntrustedSymlinks(extensions, "Symlink is not allowed", homeMount::equals));
        assertTrue(failure.getMessage().contains(".kompile"), failure.getMessage());
    }

    @Test
    void rejectsLeafSymlinkEvenIfMatchedByTrustedPredicate() throws Exception {
        Path varHome = Files.createDirectories(temp.resolve("var/home"));
        Path homeMount = Files.createSymbolicLink(temp.resolve("home"), varHome);

        assertThrows(IOException.class,
                () -> SafePaths.requireNoUntrustedSymlinks(homeMount, "Symlink is not allowed", homeMount::equals));
    }

    @Test
    void defaultPolicyRejectsUserOwnedSymlinksInTempDir() throws Exception {
        Path target = Files.createDirectories(temp.resolve("real"));
        Path link = Files.createSymbolicLink(temp.resolve("linked"), target);
        assertFalse(SafePaths.isTrustedOsMountSymlink(link));

        assertThrows(IOException.class,
                () -> SafePaths.requireNoUntrustedSymlinks(link.resolve("nested"), "Symlink is not allowed"));
    }

    @Test
    void resolveTrustedPrefixPreservesUntrustedSymlinksForDownstreamChecks() throws Exception {
        Path varHome = Files.createDirectories(temp.resolve("var/home"));
        Path bazzite = Files.createDirectories(varHome.resolve("bazzite"));
        Path outside = Files.createDirectories(temp.resolve("outside"));
        Path homeMount = Files.createSymbolicLink(temp.resolve("home"), varHome);
        Files.createSymbolicLink(bazzite.resolve(".kompile"), outside);

        Path resolved = SafePaths.resolveTrustedPrefix(
                homeMount.resolve("bazzite/.kompile/extensions"), homeMount::equals);
        assertEquals(bazzite.toRealPath().resolve(".kompile/extensions"), resolved);
        assertTrue(Files.isSymbolicLink(resolved.getParent()));
    }
}
