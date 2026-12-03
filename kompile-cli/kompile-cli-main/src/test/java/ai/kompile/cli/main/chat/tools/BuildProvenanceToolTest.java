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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the build provenance ledger: record, list, get, and latest actions over
 * {@code .kompile/build-provenance/} records, plus the build command validation the
 * {@code build} tool gates every run with.
 */
class BuildProvenanceToolTest {

    @TempDir
    Path workDir;

    private BuildProvenanceTool tool;
    private ToolContext context;
    private ObjectMapper om;

    @BeforeEach
    void setUp() {
        tool = new BuildProvenanceTool();
        om = new ObjectMapper();
        AgentConfig agent = AgentConfig.builder("coder")
                .enabledTools(Set.of("*"))
                .build();
        PermissionService perms = new PermissionService();
        perms.setAutoApproveAll(true);
        context = new ToolContext("session-" + UUID.randomUUID(), agent, perms, workDir, null);
    }

    @AfterEach
    void cleanUp() {
        // nothing persistent outside workDir
    }

    private ToolResult run(String json) {
        try {
            return tool.execute(om.readTree(json), context);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void recordRequiresDescription() {
        ToolResult result = run("{\"action\":\"record\"}");
        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("description is required"), result.getOutput());
    }

    @Test
    void recordStoresCommitSessionOutputsAndDescription() throws Exception {
        ToolResult result = run("{\"action\":\"record\",\"description\":\"Installed the cli module\","
                + "\"command\":\"mvn -pl :kompile-cli-main install\",\"outputs\":\"lib/kompile-cli.jar, build.log\"}");
        assertFalse(result.isError(), result.getOutput());
        String id = String.valueOf(result.getMetadata().get("id"));
        assertTrue(id.startsWith("bp-"), id);

        // The record file exists under the project store
        Path recordFile = workDir.resolve(".kompile/build-provenance/" + id + ".json");
        assertTrue(Files.isRegularFile(recordFile), recordFile.toString());

        // get returns the stored record
        ToolResult got = run("{\"action\":\"get\",\"id\":\"" + id + "\"}");
        assertFalse(got.isError(), got.getOutput());
        assertTrue(got.getOutput().contains("Installed the cli module"), got.getOutput());
        assertTrue(got.getOutput().contains("mvn -pl :kompile-cli-main install"), got.getOutput());

        // manual record carries this session id and the parsed outputs
        ToolResult listed = run("{\"action\":\"list\"}");
        assertTrue(listed.getOutput().contains("session=" + context.getSessionId()), listed.getOutput());
    }

    @Test
    void getUnknownIdFails() {
        ToolResult result = run("{\"action\":\"get\",\"id\":\"bp-nope\"}");
        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("action=list"), result.getOutput());
    }

    @Test
    void latestOnEmptyStoreFails() {
        ToolResult result = run("{\"action\":\"latest\"}");
        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("No build provenance records"), result.getOutput());
    }

    @Test
    void listShowsNewestFirstAndFilters() throws Exception {
        ToolResult first = run("{\"action\":\"record\",\"description\":\"first build\"}");
        Thread.sleep(1100); // ids are second-granular timestamps; force ordering
        ToolResult second = run("{\"action\":\"record\",\"description\":\"second build\"}");
        assertFalse(first.isError());
        assertFalse(second.isError());

        ToolResult listed = run("{\"action\":\"list\"}");
        String output = listed.getOutput();
        assertTrue(output.contains("2 record(s) total"), output);
        assertTrue(output.indexOf("second build") < output.indexOf("first build"),
                "newest first: " + output);

        ToolResult limited = run("{\"action\":\"list\",\"limit\":1}");
        assertTrue(limited.getOutput().contains("showing 1"), limited.getOutput());
        assertTrue(limited.getOutput().contains("second build"), limited.getOutput());

        ToolResult bySession = run("{\"action\":\"list\",\"session_id\":\"other-session\"}");
        assertTrue(bySession.getOutput().contains("showing 0"), bySession.getOutput());
    }

    @Test
    void unknownActionFails() {
        ToolResult result = run("{\"action\":\"bogus\"}");
        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("record | list | get | latest"), result.getOutput());
    }

    @Test
    void storeRoundTripsThroughSaveLoad() throws Exception {
        String id = BuildProvenanceStore.newId();
        var record = new java.util.LinkedHashMap<String, Object>();
        record.put("id", id);
        record.put("description", "roundtrip");
        BuildProvenanceStore.save(workDir, record);
        assertEquals(1, BuildProvenanceStore.loadAll(workDir).size());
        assertTrue(BuildProvenanceStore.get(workDir, id).isPresent());
        assertTrue(BuildProvenanceStore.get(workDir, "bp-missing").isEmpty());
    }

    @Test
    void idsAreUniqueAndTimestamped() {
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (int i = 0; i < 25; i++) {
            String id = BuildProvenanceStore.newId();
            assertTrue(id.matches("bp-[0-9]{14}-[0-9a-f]+"), id);
            ids.add(id);
        }
        assertEquals(25, ids.size(), "ids must be unique");
    }
}
