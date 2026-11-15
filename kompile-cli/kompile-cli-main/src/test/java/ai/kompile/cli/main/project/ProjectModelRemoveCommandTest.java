/*
 * Copyright 2025 Kompile Inc.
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

package ai.kompile.cli.main.project;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.project.KompileProjectModel;
import ai.kompile.project.KompileProjectStore;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class ProjectModelRemoveCommandTest {

    @TempDir
    Path root;

    private void project() throws IOException {
        Files.writeString(root.resolve("kompile.project.json"), """
                {"id":"t","models":[
                  {"id":"gone","modelId":"gone","registryModelId":"gone"},
                  {"id":"used","modelId":"used"},
                  {"id":"keep","modelId":"keep"}],
                 "pipelines":[{"id":"p1","pipelineId":"p1","modelRefs":["used"]}]}
                """);
        Files.createDirectories(root.resolve("data/models"));
        Files.writeString(root.resolve("data/models/registry.json"), """
                {"version":"1.0","models":{
                  "gone":{"model_id":"gone","status":"staged"},
                  "keep":{"model_id":"keep","status":"active","promoted_at":"2026-09-03T19:57:26Z"},
                  "staging-only":{"model_id":"staging-only","status":"active"}},
                 "installed_archives":{}}
                """);
    }

    private int remove(String id) {
        return new CommandLine(new ProjectModelCommand.RemoveModel()).execute("--root", root.toString(), id);
    }

    private List<String> modelIds() {
        return new KompileProjectStore().load(root).getModels().stream().map(KompileProjectModel::getId).toList();
    }

    @Test
    void removesTheModelFromTheManifestAndTheStagingRegistry() throws IOException {
        project();

        assertEquals(0, remove("gone"));

        assertEquals(List.of("used", "keep"), modelIds());
        JsonNode models = JsonUtils.standardMapper()
                .readTree(root.resolve("data/models/registry.json").toFile()).path("models");
        assertFalse(models.has("gone"), models.toString());
        assertTrue(models.has("keep"), models.toString());
        assertEquals("active", models.path("staging-only").path("status").asText(), models.toString());
    }

    @Test
    void refusesAModelAPipelineUses() throws IOException {
        project();

        assertEquals(1, remove("used"));

        assertTrue(modelIds().contains("used"));
    }

    @Test
    void anUnknownModelChangesNothing() throws IOException {
        project();

        assertEquals(1, remove("missing"));

        assertEquals(List.of("gone", "used", "keep"), modelIds());
    }
}
