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

package ai.kompile.cli.main.serve;

import ai.kompile.cli.main.MainCommand;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ServeCommandTest {

    @Test
    void serveCommandIsExposedInMainCommandHelp() {
        CommandLine root = new CommandLine(new MainCommand());
        CommandLine serve = root.getSubcommands().get("serve");
        assertNotNull(serve, "'serve' must be registered on MainCommand");
        assertFalse(serve.getCommandSpec().usageMessage().hidden(),
                "'kompile serve' must be visible in user-facing CLI help");
    }

    @Test
    void httpMcpOptionsParseAndValidate(@TempDir Path workDir) {
        CommandLine cmd = new CommandLine(new ServeCommand());
        CommandLine.ParseResult parsed = cmd.parseArgs(
                "--port", "8787",
                "--host", "127.0.0.1",
                "--work-dir", workDir.toString(),
                "--profile", "core",
                "--schema-level", "compact",
                "--token-env", "KOMPILE_TEST_TOKEN_UNSET");
        assertTrue(parsed.hasMatchedOption("--port"));
        assertTrue(parsed.hasMatchedOption("--profile"));
        assertTrue(parsed.hasMatchedOption("--token-env"));

        // Unset --token-env must fail closed with exit code 2 (never start unauthenticated).
        int exit = new CommandLine(new ServeCommand()).execute(
                "--port", "8787",
                "--work-dir", workDir.toString(),
                "--token-env", "KOMPILE_DEFINITELY_UNSET_TOKEN_ENV_VAR_12345");
        assertEquals(2, exit);
    }

    @Test
    void invalidPortIsRejectedWithExitCode2(@TempDir Path workDir) {
        int exit = new CommandLine(new ServeCommand()).execute(
                "--port", "99999",
                "--work-dir", workDir.toString());
        assertEquals(2, exit);
    }
}
