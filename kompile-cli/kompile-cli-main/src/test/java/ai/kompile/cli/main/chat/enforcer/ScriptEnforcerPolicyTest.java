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

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests the static script enforcer: programming-language execution through shell tools is
 * banned (default on) and routed to the registered-script path, while build/test/system
 * tooling and shell scripts stay allowed.
 */
class ScriptEnforcerPolicyTest {

    /**
     * This suite tests the script enforcer layer, which uses `mvn` chains as benign
     * baselines. The build enforcer layer is disabled here and covered by
     * BuildEnforcerPolicyTest.
     */
    @BeforeEach
    void disableBuildEnforcer() {
        BuildEnforcerPolicy.testOverride = false;
    }

    @AfterEach
    void restoreToggles() {
        ScriptEnforcerPolicy.testOverride = null;
        BuildEnforcerPolicy.testOverride = null;
        ScriptEnforcerPolicy.resetCache();
        BuildEnforcerPolicy.resetCache();
    }

    private static void assertInterpreterBlocked(String command) {
        EnforcerToolCallDecision decision = ShellMandatePolicy.evaluateCommand("bash", command);
        assertNotNull(decision, "expected BLOCK for: " + command);
        assertFalse(decision.isAllowed(), "expected BLOCK for: " + command);
        assertTrue(decision.getViolations().get(0).contains("script enforcer"),
                "violation should name the script enforcer: " + decision.getViolations().get(0));
        assertTrue(decision.getCorrectionPrompt().contains("`script` tool"),
                "correction should point at the registered-script path");
    }

    private static void assertAllowed(String command) {
        assertNull(ShellMandatePolicy.evaluateCommand("bash", command),
                "expected ALLOW for: " + command);
    }

    @Test
    void interpreterHeadsAreBannedAcrossLanguageFamilies() {
        for (String head : new String[]{
                "python3 -c 'print(1)'", "python - <<'EOF'\nprint(1)\nEOF",
                "pypy3 script.py", "node -e \"console.log(1)\"", "nodejs app.js",
                "deno run main.ts", "bun run build.ts", "tsx watch server.tsx",
                "java -jar app.jar", "javac Foo.java", "jshell -q",
                "perl -e 'print 1'", "ruby -e 'puts 1'", "php -r 'echo 1;'",
                "lua -e 'print(1)'", "Rscript plot.R", "julia -e 'println(1)'",
                "tclsh script.tcl", "dotnet script.csx"
        }) {
            assertInterpreterBlocked(head);
        }
    }

    @Test
    void wrappersDoNotHideTheInterpreter() {
        assertInterpreterBlocked("env python3 -c 'print(1)'");
        assertInterpreterBlocked("sudo node -e \"require('fs')\"");
        assertInterpreterBlocked("timeout 5 python3 compute.py");
        assertInterpreterBlocked("nice -n 5 perl -e 'print 1'");
        assertInterpreterBlocked("nohup java -jar app.jar &");
        assertInterpreterBlocked("PYTHONUNBUFFERED=1 python3 -c 'print(1)'");
        assertInterpreterBlocked("/usr/bin/python3 -c 'print(1)'");
    }

    @Test
    void chainsAndSubstitutionsStillExposeTheInterpreter() {
        assertInterpreterBlocked("mvn -q test; python3 poll.py");
        assertInterpreterBlocked("mvn test && node report.js");
        assertInterpreterBlocked("git status || ruby helper.rb");
        assertInterpreterBlocked("echo $(python3 -c 'print(1)')");
        assertInterpreterBlocked("echo `node -e 'console.log(1)'`");
        assertInterpreterBlocked("bash -c 'python3 -c \"print(1)\"'");
    }

    @Test
    void directShebangExecutionIsBanned() {
        assertInterpreterBlocked("./tools/report.py");
        assertInterpreterBlocked("scripts/poll.mjs");
        assertInterpreterBlocked("./build/gen.ts");
        assertInterpreterBlocked("env ./oneoff.pl");
    }

    @Test
    void buildTestAndSystemToolingStaysAllowed() {
        assertAllowed("mvn -pl :kompile-cli-main test");
        assertAllowed("gradle build");
        assertAllowed("npm test");
        assertAllowed("npm run build");
        assertAllowed("yarn install");
        assertAllowed("pnpm install");
        assertAllowed("pip install -r requirements.txt");
        assertAllowed("go build ./...");
        assertAllowed("cargo build --release");
        assertAllowed("bash build.sh");
        assertAllowed("sh -c 'echo ok'");
        assertAllowed("bash -c 'echo ok'");
        assertAllowed("ps aux | awk '{print $2}'");
        assertAllowed("mvn test | awk '/ERROR/'");
        assertAllowed("command -v python3");
        assertAllowed("echo python3 node java are mentioned, not executed");
        assertAllowed("jcmd 1 Thread.print");
    }

    @Test
    void npxIsBannedAsAOneOffPackageRunner() {
        assertInterpreterBlocked("npx cowsay hi");
    }

    @Test
    void disablingTheToggleRestoresInterpreterExecution() {
        ScriptEnforcerPolicy.testOverride = false;
        assertNull(ShellMandatePolicy.evaluateCommand("bash", "python3 -c 'print(1)'"));
        assertNull(ShellMandatePolicy.evaluateCommand("bash", "./tools/report.py"));
        assertTrue(ScriptEnforcerPolicy.headViolation("python3") == null);
    }

    @Test
    void processToolIsCoveredByTheSameGate() {
        EnforcerToolCallDecision decision = ShellMandatePolicy.evaluateCommand("process",
                "python3 -c 'print(1)'");
        assertNotNull(decision);
        assertFalse(decision.isAllowed());
    }

    @Test
    void nonShellToolsAreNeverEvaluated() {
        assertNull(ShellMandatePolicy.evaluateCommand("script", "python3 whatever"));
        assertNull(ShellMandatePolicy.evaluateCommand("script_manager", "python3 whatever"));
        assertNull(ShellMandatePolicy.evaluateCommand("grep", "python3"));
    }

    @Test
    void compilerRejectionGuidesToScriptManagerNotBuildTool() {
        String msg = ScriptEnforcerPolicy.headViolation("javac");
        assertNotNull(msg);
        assertTrue(msg.contains("script_manager"), msg);
        assertTrue(msg.contains("`script` tool"), msg);
        assertTrue(msg.contains("do not pass `javac` to `build`"), msg);
    }
}
