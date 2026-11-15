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

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.coordination.EditLockEntry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Write/create a file with the given content. Overwrites existing files.
 * Comparable to OpenCode's WriteTool.
 */
public class WriteTool implements CliTool {

    /**
     * Optional coordination manager for multi-agent edit tracking. May be null.
     * When present, a write under an agent identity is guarded before it touches the file
     * (lease renewed, lock re-verified; refused with CONFLICT on a file another live owner
     * holds); a write without identity to a file locked by ANOTHER session carries a
     * conflict warning in the result (advisory).
     */
    private final CoordinationStateManager coordinationManager;

    public WriteTool() {
        this.coordinationManager = null;
    }

    public WriteTool(CoordinationStateManager coordinationManager) {
        this.coordinationManager = coordinationManager;
    }

    @Override
    public String id() { return "write"; }

    @Override
    public String description() {
        return "Create a new file or overwrite an existing file with the given content. " +
                "Use this tool for creating new files. For modifying existing files, " +
                "prefer the edit tool which performs targeted string replacements. " +
                "Parent directories are created automatically if they don't exist. " +
                "Managed memory paths are rejected; use the memory tool instead. " +
                "Writes to /tmp are banned and redirected into this session's scratch " +
                "directory under ~/.kompile (the result reports the real path).";
    }

    @Override
    public String compactHint() {
        return "Create or OVERWRITE an entire file (no merge — provide the full final content). "
                + "Use for NEW files; prefer edit to modify existing ones. Parent dirs are "
                + "auto-created. Managed memory → memory tool. /tmp writes redirect to the "
                + "session scratch dir under ~/.kompile.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode schema = om.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        ObjectNode filePath = props.putObject("file_path");
        filePath.put("type", "string");
        filePath.put("description", "The path to the file to write (absolute or relative to working directory)");

        ObjectNode content = props.putObject("content");
        content.put("type", "string");
        content.put("description", "The content to write to the file");

        EditCoordinatorTool.addEditAgentNameProperty(props);

        schema.putArray("required").add("file_path").add("content");
        return schema;
    }

    @Override
    public String permissionKey() { return "write"; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String filePath = params.path("file_path").asText("");
        String content = params.path("content").asText("");
        // Agent identity (native subagent, or the optional agent_name); null = session semantics.
        String agent = EditCoordinatorTool.lockOwner(params, context);

        if (filePath.isEmpty()) {
            return ToolResult.error("file_path is required");
        }

        Path path = context.resolveMutationPath(filePath);
        boolean exists = Files.exists(path);

        context.checkPermission(permissionKey(),
                (exists ? "Overwrite" : "Create") + " file: " + path);
        if (exists && !context.hasFreshFileRead(path)) {
            return ToolResult.error(context.staleReadMessage(path, "overwrite"));
        }
        if (exists && context.isSupervisedChild() && content.isBlank()) {
            try {
                String deletion = EditTool.subagentDeletionError(
                        context, path, Files.readString(path), content);
                if (deletion != null) {
                    return ToolResult.error(deletion);
                }
            } catch (IOException e) {
                return ToolResult.error("Error reading file: " + e.getMessage());
            }
        }

        // Under an agent identity: renew the lease and re-verify the lock in one coordinator
        // critical section, then write — or refuse without touching the file system.
        String refused = EditCoordinatorTool.guardEditError(coordinationManager, agent, path);
        if (refused != null) {
            return ToolResult.error(refused);
        }

        try {
            // Create parent directories
            Path parent = path.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }

            Files.writeString(path, content);
            context.recordFileRead(path);
            ai.kompile.cli.main.codeindex.BackgroundIndexService.getInstance()
                    .noteFileWritten(path);

            long lines = content.lines().count();
            String relativePath;
            try {
                relativePath = context.getWorkingDirectory().toAbsolutePath().relativize(path.toAbsolutePath()).toString();
            } catch (IllegalArgumentException ex) {
                relativePath = path.toString();
            }
            String message = (exists ? "Overwrote" : "Created") + " file with " + lines + " lines";
            if (coordinationManager != null && agent == null
                    && EditCoordinatorTool.advisoryWarningsApply(coordinationManager)) {
                // Advisory mode only, and only without identity (session semantics): in
                // ENFORCE the pre-write guard already refused a live conflicting lock and
                // auto-locked a free target; a call with identity was guarded before the
                // write in every mode.
                EditLockEntry conflict = coordinationManager.findConflictingLock(
                        path.toAbsolutePath().toString());
                if (conflict != null) {
                    message += "\nWARNING: this file is locked by " + conflict.getAgentName()
                            + " (session " + conflict.getSessionId() + ") via edit_coordinator — "
                            + "coordinate before making further edits.";
                }
            }
            return ToolResult.success(relativePath, message,
                    Map.of("path", relativePath, "lines", lines, "created", !exists));
        } catch (IOException e) {
            return ToolResult.error("Error writing file: " + e.getMessage());
        }
    }
}
