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

package ai.kompile.cli.main.chat.enforcer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests the static build enforcer: build tools running through raw shell tools are banned
 * (default on) and routed to the tracked {@code build} tool, while git, shell wrappers,
 * and other system commands stay allowed. Other mandate layers (see ShellMandatePolicyTest)
 * are evaluated with the same gate.
 */
class BuildEnforcerPolicyTest {

    @BeforeEach
    void forceEnable() {
        // Hermetic: default enablement reads ~/.kompile/harness-config.json, which varies
        // per machine (buildEnforcerEnabled:false here). These tests pin the ON state.
        BuildEnforcerPolicy.testOverride = true;
        BuildEnforcerPolicy.resetCache();
    }

    @AfterEach
    void restoreToggle() {
        BuildEnforcerPolicy.testOverride = null;
        BuildEnforcerPolicy.resetCache();
    }

    private static void assertBuildBlocked(String command) {
        EnforcerToolCallDecision decision = ShellMandatePolicy.evaluateCommand("bash", command);
        assertNotNull(decision, "expected BLOCK for: " + command);
        assertFalse(decision.isAllowed(), "expected BLOCK for: " + command);
        assertTrue(decision.getViolations().get(0).contains("build enforcer"),
                "violation should name the build enforcer: " + decision.getViolations().get(0));
        assertTrue(decision.getCorrectionPrompt().contains("`build` tool"),
                "correction should point at the tracked build tool");
    }

    private static void assertAllowed(String command) {
        assertNull(ShellMandatePolicy.evaluateCommand("bash", command),
                "expected ALLOW for: " + command);
    }

    @Test
    void buildToolHeadsAreBannedAcrossEcosystems() {
        for (String head : new String[]{
                "mvn -q install", "mvnw -v", "gradle build", "gradlew assembleDebug",
                "make -j8", "cmake -B build", "ninja", "meson setup build",
                "ant jar", "bazel build //...", "buck2 build :app",
                "cargo build --release", "cargo test", "go build ./...", "go test ./...",
                "npm ci", "npm run build", "yarn install", "pnpm install",
                "poetry build", "hatch build", "mix compile", "composer install"
        }) {
            assertBuildBlocked(head);
        }
    }

    @Test
    void testsRunByABuildToolCountToo() {
        assertBuildBlocked("mvn test");
        assertBuildBlocked("mvn -pl :kompile-cli-main test");
        assertBuildBlocked("gradle test");
        assertBuildBlocked("cargo test --all");
    }

    @Test
    void wrappersDoNotHideTheBuildTool() {
        assertBuildBlocked("env mvn -q install");
        assertBuildBlocked("sudo make install");
        assertBuildBlocked("timeout 30 mvn test");
        assertBuildBlocked("nice -n 5 gradle build");
        assertBuildBlocked("nohup cargo build &");
        assertBuildBlocked("MAVEN_OPTS=-Xmx1g mvn test");
        assertBuildBlocked("/usr/bin/mvn -q install");
        assertBuildBlocked("./gradlew installDist");
    }

    @Test
    void chainsAndSubstitutionsExposeTheBuildTool() {
        assertBuildBlocked("git status && mvn install");
        assertBuildBlocked("mvn -q install; echo done");
        assertBuildBlocked("echo $(mvn -v)");
        assertBuildBlocked("bash -c 'mvn install'");
    }

    @Test
    void nonBuildWorkStaysAllowed() {
        assertAllowed("git status");
        assertAllowed("git log -5");
        assertAllowed("git commit -m 'x'");
        assertAllowed("pip install -r requirements.txt");
        assertAllowed("apt install -y jq");
        assertAllowed("bash build.sh");
        assertAllowed("sh -c 'echo ok'");
        assertAllowed("ps aux | awk '{print $2}'");
        assertAllowed("echo mvn gradle make are mentioned, not executed");
        assertAllowed("jcmd 1 Thread.print");
    }

    @Test
    void disablingTheToggleRestoresRawBuildExecution() {
        BuildEnforcerPolicy.testOverride = false;
        assertNull(ShellMandatePolicy.evaluateCommand("bash", "mvn test"));
        assertNull(ShellMandatePolicy.evaluateCommand("bash", "gradle build"));
        assertNull(BuildEnforcerPolicy.headViolation("mvn"));
    }

    @Test
    void processToolIsCoveredByTheSameGate() {
        EnforcerToolCallDecision decision = ShellMandatePolicy.evaluateCommand("process",
                "mvn -q install");
        assertNotNull(decision);
        assertFalse(decision.isAllowed());
    }

    @Test
    void nonShellToolsAreNeverEvaluated() {
        assertNull(ShellMandatePolicy.evaluateCommand("build", "mvn whatever"));
        assertNull(ShellMandatePolicy.evaluateCommand("script", "mvn whatever"));
        assertNull(ShellMandatePolicy.evaluateCommand("script_manager", "mvn whatever"));
        assertNull(ShellMandatePolicy.evaluateCommand("grep", "mvn"));
    }

    @Test
    void customRegexBansBlockBuildToolAndShellMandate() throws Exception {
        Path configFile = CommandEnforcerConfig.buildPath();
        boolean existed = Files.exists(configFile);
        byte[] previous = existed ? Files.readAllBytes(configFile) : null;
        try {
            new CommandEnforcerConfig(true, List.of("mvn.*deploy", "cargo\\s+publish"))
                    .save(configFile);
            BuildEnforcerPolicy.resetCache();

            // Pattern violation triggers directly and through serialized build tool args
            String violation = BuildEnforcerPolicy.patternViolation("mvn -Pprod deploy");
            assertNotNull(violation);
            assertTrue(violation.contains("mvn.*deploy"));

            EnforcerToolCallDecision buildToolDecision = ShellMandatePolicy.evaluateFromSerializedArgs(
                    "build", "{\"command\":\"mvn clean deploy\",\"description\":\"release\"}");
            assertNotNull(buildToolDecision);
            assertFalse(buildToolDecision.isAllowed());

            // Non-matching build command stays allowed on the build tool
            assertNull(ShellMandatePolicy.evaluateFromSerializedArgs(
                    "build", "{\"command\":\"mvn test\",\"description\":\"tests\"}"));

            // Disabling build enforcer suspends custom pattern bans too
            BuildEnforcerPolicy.testOverride = false;
            assertNull(BuildEnforcerPolicy.patternViolation("mvn -Pprod deploy"));
            assertNull(ShellMandatePolicy.evaluateFromSerializedArgs(
                    "build", "{\"command\":\"mvn clean deploy\",\"description\":\"release\"}"));
        } finally {
            if (existed) {
                Files.write(configFile, previous);
            } else {
                Files.deleteIfExists(configFile);
            }
            BuildEnforcerPolicy.resetCache();
        }
    }
}
