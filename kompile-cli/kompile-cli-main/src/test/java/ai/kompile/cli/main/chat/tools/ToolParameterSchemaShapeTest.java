/*
 *   Copyright 2025 Kompile Inc.
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every registered tool's parameter schema must be structurally valid JSON Schema: each
 * subschema (a {@code properties} value, {@code items}, a combinator branch) is an object.
 *
 * <p>Tools ride every model request and compaction never touches them, so one malformed
 * schema rejects every later request of a session. Z.AI reports it only as a generic
 * 400 code 1210 "Invalid API parameter": {@link QuestionTool} once wrote {@code options}
 * as a bare JSON array, and activating the "other" group 1210'd every subsequent turn.
 */
@TemporaryUserHome
class ToolParameterSchemaShapeTest {
    private static final ObjectMapper OM = new ObjectMapper();

    @Test
    void everyRegisteredToolSchemaHasObjectSubschemasOnly(@TempDir Path tempDir) {
        CoordinationStateManager coordinator = new CoordinationStateManager(tempDir, "schema-shape", OM);
        BackgroundProcessManager processManager = new BackgroundProcessManager("schema-shape", tempDir);
        try {
            ToolRegistry registry = ToolRegistryFactory.create(
                    OM, "http://localhost:0", new AgentRegistry(), null, null,
                    processManager, null, new RoleManager(tempDir), null, tempDir, coordinator);
            List<String> defects = new ArrayList<>();
            for (String id : new TreeSet<>(registry.ids())) {
                JsonNode schema = registry.get(id).parameterSchema();
                if (schema == null || schema.isMissingNode() || schema.isNull()) {
                    continue;
                }
                inspect(id, "$", schema, defects);
            }
            assertTrue(registry.ids().contains("question"), "question must be covered by this sweep");
            assertTrue(defects.isEmpty(), "Malformed tool parameter schemas: " + defects);
        } finally {
            processManager.close();
            coordinator.shutdown();
        }
    }

    @Test
    void questionOptionsIsAnArrayOfLabelledObjects() {
        JsonNode options = new QuestionTool().parameterSchema().path("properties").path("options");
        assertTrue(options.isObject(), "options must be a schema object, not " + options.getNodeType());
        assertTrue("array".equals(options.path("type").asText()));
        JsonNode item = options.path("items");
        assertTrue("object".equals(item.path("type").asText()));
        assertTrue(item.path("properties").path("label").isObject());
        assertTrue(item.path("required").toString().contains("label"));
    }

    private static void inspect(String tool, String path, JsonNode schema, List<String> defects) {
        if (!schema.isObject()) {
            defects.add(tool + " " + path + " is a " + schema.getNodeType() + ", not a schema object");
            return;
        }
        JsonNode properties = schema.get("properties");
        if (properties != null) {
            if (!properties.isObject()) {
                defects.add(tool + " " + path + ".properties is a " + properties.getNodeType());
            } else {
                Iterator<Map.Entry<String, JsonNode>> fields = properties.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> field = fields.next();
                    inspect(tool, path + ".properties." + field.getKey(), field.getValue(), defects);
                }
            }
        }
        JsonNode items = schema.get("items");
        if (items != null) {
            inspect(tool, path + ".items", items, defects);
        }
        for (String combinator : List.of("anyOf", "oneOf", "allOf")) {
            JsonNode branches = schema.get(combinator);
            if (branches == null) {
                continue;
            }
            if (!branches.isArray()) {
                defects.add(tool + " " + path + "." + combinator + " is a " + branches.getNodeType());
                continue;
            }
            for (int i = 0; i < branches.size(); i++) {
                inspect(tool, path + "." + combinator + "[" + i + "]", branches.get(i), defects);
            }
        }
        JsonNode required = schema.get("required");
        if (required != null && !required.isArray()) {
            defects.add(tool + " " + path + ".required is a " + required.getNodeType());
        }
    }
}
