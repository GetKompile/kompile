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

package ai.kompile.cli.main.chat.scripts;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Round-trip tests for the registered-script component store: manifests + source under
 * kompile configuration, project scope winning over user scope.
 */
class ScriptRegistryTest {

    @TempDir
    Path project;

    @TempDir
    Path userHome;

    private ScriptRegistry registry() {
        return new ScriptRegistry(project, userHome.resolve("scripts"));
    }

    @Test
    void createPersistsManifestAndSourceInUserScopeByDefault() throws IOException {
        ScriptRegistry registry = registry();
        ScriptRegistry.ScriptRef ref = registry.create(
                new ScriptConfig("poll-build", "Watch a build", "python3", 30),
                "print('polling')", false);

        assertFalse(ref.projectScope());
        assertTrue(Files.isRegularFile(userHome.resolve("scripts/poll-build/manifest.json")));
        assertEquals("script.py", ref.scriptFile().getFileName().toString());
        assertEquals("print('polling')", Files.readString(ref.scriptFile()));
        assertEquals(30, ref.config().effectiveTimeoutSeconds());
    }

    @Test
    void projectScopeOverridesUserScopeOnResolveAndWinsListOrder() throws IOException {
        ScriptRegistry registry = registry();
        registry.create(new ScriptConfig("helper", "user version", "bash", null), "echo user", false);
        registry.create(new ScriptConfig("helper", "project version", "bash", null), "echo project", true);

        ScriptRegistry.ScriptRef resolved = registry.resolve("helper").orElseThrow();
        assertTrue(resolved.projectScope());
        assertEquals("echo project", Files.readString(resolved.scriptFile()));

        List<ScriptRegistry.ScriptRef> all = registry.list();
        assertEquals(2, all.size());
        assertTrue(all.get(0).projectScope(), "project scope should be listed first");
    }

    @Test
    void updateModifiesOnlyTheScopeWhereTheScriptLives() throws IOException {
        ScriptRegistry registry = registry();
        registry.create(new ScriptConfig("notes", "old description", "node", null), "console.log(1)", true);

        ScriptRegistry.ScriptRef updated = registry.update("notes",
                new ScriptConfig("notes", "new description", null, 45), null);

        assertEquals("new description", updated.config().description());
        assertEquals("node", updated.config().interpreter());
        assertEquals(45, updated.config().effectiveTimeoutSeconds());
        assertEquals("console.log(1)", Files.readString(updated.scriptFile()));
    }

    @Test
    void deleteRemovesTheBackingDirectory() throws IOException {
        ScriptRegistry registry = registry();
        registry.create(new ScriptConfig("temp", "temporary", "bash", null), "echo hi", true);
        assertTrue(registry.delete("temp"));
        assertFalse(Files.exists(project.resolve(".kompile/scripts/temp")));
        assertFalse(registry.delete("temp"));
    }

    @Test
    void invalidNamesAndInterpretersAreRejected() {
        ScriptRegistry registry = registry();
        assertThrows(IllegalArgumentException.class, () -> registry.create(
                new ScriptConfig("../escape", "bad", "bash", null), "x", true));
        assertThrows(IllegalArgumentException.class, () -> registry.create(
                new ScriptConfig("okname", "desc", "python4", null), "x", true));
        assertThrows(IllegalArgumentException.class, () -> registry.create(
                new ScriptConfig("okname", "", "bash", null), "x", true));
        // An interpreter that is not a bare supported token can never smuggle shell syntax
        // through the script tool: "bash -c evil" is not in SUPPORTED_INTERPRETERS.
        assertThrows(IllegalArgumentException.class, () -> registry.create(
                new ScriptConfig("okname", "desc", "bash -c rm", null), "x", true));
    }

    @Test
    void resolveToleratesMissingAndInvalidNames() throws IOException {
        ScriptRegistry registry = registry();
        registry.create(new ScriptConfig("real", "exists", "sh", null), "echo ok", true);
        assertTrue(registry.resolve("missing").isEmpty());
        assertTrue(registry.resolve("../escape").isEmpty());
        assertTrue(registry.resolve(null).isEmpty());
        assertTrue(registry.resolve("").isEmpty());
    }
}
