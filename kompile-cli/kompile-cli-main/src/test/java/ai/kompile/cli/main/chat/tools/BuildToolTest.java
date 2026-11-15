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

package ai.kompile.cli.main.chat.tools;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the static command validation the {@code build} tool applies before running
 * anything: whitelisted build-tool heads only, one command per call, no shell chaining,
 * redirection, or substitution syntax.
 */
class BuildToolTest {

    private static void assertAccepted(String command, String head) {
        assertNull(BuildTool.commandViolation(command), command);
        assertEquals(head, BuildTool.buildHead(command), command);
    }

    private static void assertRejected(String command, String fragment) {
        String violation = BuildTool.commandViolation(command);
        assertNotNull(violation, "expected rejection for: " + command);
        assertTrue(violation.contains(fragment), violation);
    }

    @Test
    void plainBuildCommandsAreAccepted() {
        assertAccepted("mvn -pl :kompile-cli-main install", "mvn");
        assertAccepted("mvn test", "mvn");
        assertAccepted("gradle build", "gradle");
        assertAccepted("./gradlew installDist", "gradlew");
        assertAccepted("make -j8", "make");
        assertAccepted("cmake -B build -S .", "cmake");
        assertAccepted("npm run build", "npm");
        assertAccepted("cargo build --release", "cargo");
        assertAccepted("go build ./...", "go");
    }

    @Test
    void wrappersAndEnvAssignmentsDoNotHideTheHead() {
        assertAccepted("env mvn -q install", "mvn");
        assertAccepted("sudo make install", "make");
        assertAccepted("timeout 30 mvn test", "mvn");
        assertAccepted("MAVEN_OPTS=-Xmx1g mvn test", "mvn");
        assertAccepted("/usr/bin/mvn -q install", "mvn");
    }

    @Test
    void shellSyntaxIsRejected() {
        assertRejected("mvn test && echo done", "one build command per call");
        assertRejected("mvn test; echo done", "one build command per call");
        assertRejected("mvn test | tee build.log", "one build command per call");
        assertRejected("mvn test > build.log 2>&1", "one build command per call");
        assertRejected("echo $(mvn -v)", "one build command per call");
        assertRejected("mvn test `date`", "one build command per call");
    }

    @Test
    void nonBuildHeadsAreRejected() {
        assertRejected("git status", "Not a recognized build tool");
        assertRejected("bash build.sh", "Not a recognized build tool");
        assertRejected("pip install -r requirements.txt", "Not a recognized build tool");
        assertRejected("echo hello", "Not a recognized build tool");
    }

    @Test
    void blankCommandIsRejected() {
        assertRejected(null, "command is required");
        assertRejected("   ", "command is required");
    }
}
