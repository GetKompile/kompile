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
package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.enforcer.BuildEnforcerPolicy;
import ai.kompile.cli.main.chat.enforcer.CommandEnforcerConfig;
import ai.kompile.cli.main.chat.enforcer.ProcessEnforcerPolicy;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
class CommandEnforcerCommandsTest {

    @TempDir
    Path tempDir;

    @BeforeEach
    void clean() throws Exception {
        Files.deleteIfExists(CommandEnforcerConfig.buildPath());
        Files.deleteIfExists(CommandEnforcerConfig.processPath());
        BuildEnforcerPolicy.resetCache();
        ProcessEnforcerPolicy.resetCache();
    }

    @Test
    void buildEnforcerSubcommandsPersistAndUpdatePolicy() throws Exception {
        Path path = tempDir.resolve("build-enforcer-config.json");

        String initial = CommandEnforcerCommands.command(CommandEnforcerCommands.Kind.BUILD, path, "status");
        assertTrue(initial.contains("Build Enforcer: enabled"));
        assertTrue(initial.contains("Banned patterns (0): none"));

        String added = CommandEnforcerCommands.command(CommandEnforcerCommands.Kind.BUILD, path, "ban mvn.*deploy");
        assertTrue(added.contains("mvn.*deploy"));
        assertEquals(List.of("mvn.*deploy"), CommandEnforcerConfig.load(path).bannedPatterns());

        CommandEnforcerCommands.command(CommandEnforcerCommands.Kind.BUILD, path, "ban cargo\\s+publish");
        assertEquals(List.of("mvn.*deploy", "cargo\\s+publish"), CommandEnforcerConfig.load(path).bannedPatterns());

        // Toggle off keeps patterns intact
        String off = CommandEnforcerCommands.command(CommandEnforcerCommands.Kind.BUILD, path, "off");
        assertTrue(off.contains("Build Enforcer: disabled"));
        assertFalse(CommandEnforcerConfig.load(path).enabled());
        assertEquals(2, CommandEnforcerConfig.load(path).bannedPatterns().size());

        // Unban by 1-based index
        CommandEnforcerCommands.command(CommandEnforcerCommands.Kind.BUILD, path, "unban 1");
        assertEquals(List.of("cargo\\s+publish"), CommandEnforcerConfig.load(path).bannedPatterns());

        // Clear all bans
        CommandEnforcerCommands.command(CommandEnforcerCommands.Kind.BUILD, path, "clear-bans");
        assertTrue(CommandEnforcerConfig.load(path).bannedPatterns().isEmpty());

        // Toggle back on
        CommandEnforcerCommands.command(CommandEnforcerCommands.Kind.BUILD, path, "on");
        assertTrue(CommandEnforcerConfig.load(path).enabled());
    }

    @Test
    void processEnforcerRejectsInvalidRegexAndUnknownUnban() {
        Path path = tempDir.resolve("process-enforcer-config.json");

        IllegalArgumentException badRegex = assertThrows(IllegalArgumentException.class,
                () -> CommandEnforcerCommands.command(CommandEnforcerCommands.Kind.PROCESS, path, "ban (unclosed"));
        assertTrue(badRegex.getMessage().contains("Invalid regex pattern"));

        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> CommandEnforcerCommands.command(CommandEnforcerCommands.Kind.PROCESS, path, "unban missing"));
        assertTrue(missing.getMessage().contains("No ban pattern found"));
    }

    @Test
    void catalogAndCompleterRegisterBuildAndProcessEnforcer() {
        assertTrue(ChatCommandCatalog.isBuiltin("build-enforcer"));
        assertTrue(ChatCommandCatalog.isBuiltin("process-enforcer"));
        assertEquals(ChatCommandCatalog.WebSupport.SUPPORTED, ChatCommandCatalog.webSupport("build-enforcer"));
        assertEquals(ChatCommandCatalog.WebSupport.SUPPORTED, ChatCommandCatalog.webSupport("process-enforcer"));
    }
}
