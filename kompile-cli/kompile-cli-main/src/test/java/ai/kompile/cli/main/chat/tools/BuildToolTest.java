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

import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    // ------------------------------------------------------------------
    // Delivery: oversized output is cached behind a fetch_result handle and a
    // failure's cause at the END of a long run is never lost (2026-11-25 CUDA build).
    // ------------------------------------------------------------------

    private static final Pattern DIGEST_LINE = Pattern.compile("(?m)^([0-9]+): foo\\.cu\\(12\\): error: THE-REAL-CAUSE$");

    private static ToolContext context(Path workDir) {
        AgentConfig agent = AgentConfig.builder("coder").enabledTools(Set.of("*")).build();
        PermissionService perms = new PermissionService();
        perms.setAutoApproveAll(true);
        return new ToolContext("session-" + UUID.randomUUID(), agent, perms, workDir, null);
    }

    private static ToolResult runMake(BuildTool tool, Path workDir, String recipe) throws Exception {
        Files.writeString(workDir.resolve("Makefile"), "all:\n\t@" + recipe + "\n");
        ObjectNode params = new ObjectMapper().createObjectNode();
        params.put("command", "make -s");
        params.put("description", "BuildToolTest delivery check");
        params.put("timeout_seconds", 60);
        return tool.execute(params, context(workDir));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void longFailingBuildKeepsItsCauseAndIsPaginatable(@TempDir Path workDir, @TempDir Path results)
            throws Exception {
        ToolResultReferenceCache cache = new ToolResultReferenceCache(10, 60_000, 4096,
                new DurableToolResultStore(results), System::currentTimeMillis);
        ToolResult result = runMake(new BuildTool(cache), workDir,
                "for i in $$(seq 1 3000); do echo \"configure line $$i padding padding padding\"; done;"
                        + " echo 'foo.cu(12): error: THE-REAL-CAUSE';"
                        + " for i in 1 2 3 4 5 6; do echo \"trailer $$i\"; done; exit 1");

        String out = result.getOutput();
        assertTrue(result.isError(), "a failed build stays an error");
        assertTrue(out.contains("[Full result cached as ref:d1."), out.substring(0, Math.min(400, out.length())));
        assertTrue(out.contains("Tool failed"), "summary must not call a failed build normal");
        assertTrue(out.contains("--- Failure digest ---"), "failure digest present");
        assertTrue(out.contains("trailer 6"), "tail inline");
        assertTrue(out.length() < 30_000, "delivery stays bounded: " + out.length());
        assertEquals(Boolean.TRUE, result.getMetadata().get("fullOutputCached"));
        assertTrue(((Number) result.getMetadata().get("outputChars")).intValue() > 100_000);

        Matcher digest = DIGEST_LINE.matcher(out);
        assertTrue(digest.find(), "digest names the error line with its line number");
        int line = Integer.parseInt(digest.group(1));

        String handle = (String) result.getMetadata().get("result_id");
        assertNotNull(handle);
        // fetch_result is 1-based and passes offset-1 to the cache: the digest number is that offset.
        ToolResult page = cache.getSlice(handle, line - 1, 1);
        assertTrue(page.getOutput().contains("foo.cu(12): error: THE-REAL-CAUSE"), page.getOutput());
        ToolResult grep = cache.getSlice(handle, 0, 10, "THE-REAL-CAUSE");
        assertTrue(grep.getOutput().contains("THE-REAL-CAUSE"), grep.getOutput());
        // A separate cache instance on the same root resolves the handle (MCP fetch_result path).
        ToolResultReferenceCache other = new ToolResultReferenceCache(10, 60_000, 4096,
                new DurableToolResultStore(results), System::currentTimeMillis);
        assertTrue(other.getSlice(handle, 0, 10, "configure line 3000 ").getOutput().contains("configure line 3000"));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void shortBuildOutputStaysInline(@TempDir Path workDir, @TempDir Path results) throws Exception {
        ToolResultReferenceCache cache = new ToolResultReferenceCache(10, 60_000, 4096,
                new DurableToolResultStore(results), System::currentTimeMillis);
        ToolResult result = runMake(new BuildTool(cache), workDir, "echo short-build-ok");
        assertFalse(result.isError());
        assertTrue(result.getOutput().contains("short-build-ok"));
        assertFalse(result.getOutput().contains("ref:"));
        assertNull(result.getMetadata().get("result_id"));
    }

    @Test
    void failureDigestIsBoundedAndNumbersLines() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 500; i++) {
            sb.append("[ERROR] noisy failure ").append(i).append('\n');
        }
        sb.append("last line");
        String digest = BuildTool.failureDigest(sb.toString());
        assertTrue(digest.contains("First " + BuildTool.DIGEST_ERROR_LINES + " of 500"), digest);
        assertTrue(digest.contains("\n1: [ERROR] noisy failure 1\n"), digest);
        assertTrue(digest.endsWith("last line"));
        assertTrue(digest.length() < BuildTool.DIGEST_ERROR_CHARS + BuildTool.DIGEST_TAIL_CHARS + 1_000,
                "digest length " + digest.length());
    }
}
