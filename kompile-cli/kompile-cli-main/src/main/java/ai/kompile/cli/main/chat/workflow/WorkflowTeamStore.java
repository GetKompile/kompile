/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package ai.kompile.cli.main.chat.workflow;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.ChatConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Persists workflow team definitions next to the project chat config as
 * {@code chat-workflows.json}. Like {@link ai.kompile.cli.main.chat.config.ChatProfiles},
 * this store never holds credentials and writes atomically via a temp file.
 */
public final class WorkflowTeamStore {

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper();

    private WorkflowTeamStore() {}

    public static Path path(Path projectRoot) {
        Path root = projectRoot != null ? projectRoot : ChatConfig.defaultProjectRoot();
        return root.toAbsolutePath().normalize().resolve(".kompile").resolve("chat-workflows.json");
    }

    public static List<WorkflowTeam> list(Path projectRoot) throws IOException {
        ObjectNode root = read(projectRoot);
        List<WorkflowTeam> result = new ArrayList<>();
        JsonNode workflows = root.path("workflows");
        List<String> names = new ArrayList<>();
        workflows.fieldNames().forEachRemaining(names::add);
        Collections.sort(names);
        for (String name : names) {
            try {
                result.add(MAPPER.treeToValue(workflows.get(name), WorkflowTeam.class));
            } catch (IOException e) {
                throw new IllegalStateException("Could not parse workflow '" + name + "': " + e.getMessage(), e);
            }
        }
        return List.copyOf(result);
    }

    public static WorkflowTeam get(Path projectRoot, String name) throws IOException {
        if (name == null || name.isBlank()) return null;
        JsonNode node = read(projectRoot).path("workflows").get(WorkflowTeam.key(name));
        return node == null ? null : MAPPER.treeToValue(node, WorkflowTeam.class);
    }

    /**
     * Returns false rather than silently replacing a same-name workflow. A
     * replacement that changes the definition (participants, models, edges,
     * gates) is stored under the next version, so sessions pinned to the old
     * definition refuse to resume under different rules; re-saving an identical
     * definition keeps the stored version. Read the stored version back with
     * {@link #get}.
     */
    public static synchronized boolean save(Path projectRoot, WorkflowTeam workflow, boolean replace)
            throws IOException {
        ObjectNode root = read(projectRoot);
        ObjectNode workflows = object(root, "workflows");
        String key = WorkflowTeam.key(workflow.name());
        JsonNode existing = workflows.get(key);
        if (existing != null && !replace) return false;
        workflows.set(key, MAPPER.valueToTree(versioned(existing, workflow)));
        write(projectRoot, root);
        return true;
    }

    private static WorkflowTeam versioned(JsonNode existing, WorkflowTeam workflow) {
        if (existing == null) return workflow;
        int storedVersion = Math.max(1, existing.path("version").asInt(1));
        try {
            WorkflowTeam stored = MAPPER.treeToValue(existing, WorkflowTeam.class);
            if (stored.equals(workflow.withVersion(stored.version()))) {
                return workflow.withVersion(stored.version());
            }
        } catch (IOException | RuntimeException unparseable) {
            // A hand-edited entry that no longer parses is replaced under a newer version.
        }
        return workflow.version() > storedVersion ? workflow : workflow.withVersion(storedVersion + 1);
    }

    public static synchronized boolean delete(Path projectRoot, String name) throws IOException {
        ObjectNode root = read(projectRoot);
        ObjectNode workflows = object(root, "workflows");
        String key = WorkflowTeam.key(name);
        if (!workflows.has(key)) return false;
        workflows.remove(key);
        write(projectRoot, root);
        return true;
    }

    private static ObjectNode object(ObjectNode parent, String field) {
        if (parent.has(field) && parent.get(field).isObject()) {
            return (ObjectNode) parent.get(field);
        }
        return parent.putObject(field);
    }

    private static ObjectNode read(Path projectRoot) throws IOException {
        Path file = path(projectRoot);
        if (!Files.exists(file)) return MAPPER.createObjectNode();
        try {
            return (ObjectNode) MAPPER.readTree(Files.readString(file));
        } catch (Exception e) {
            throw new IOException("Could not parse " + file + ": " + e.getMessage(), e);
        }
    }

    private static void write(Path projectRoot, ObjectNode root) throws IOException {
        Path file = path(projectRoot);
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.writeString(temp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
