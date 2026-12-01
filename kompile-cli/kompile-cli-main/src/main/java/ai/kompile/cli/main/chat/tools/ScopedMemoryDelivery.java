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

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Action-time (just-in-time) delivery of path- and command-scoped typed memories.
 *
 * <p>When an agent reads/edits a file or runs a build/shell command, any active memory whose
 * frontmatter {@code paths} or {@code commands} matches the target is appended once per session
 * to the tool result. Surfacing rules at the exact point of action avoids pre-turn guessing and
 * keeps unrelated turns noise-free.</p>
 */
public final class ScopedMemoryDelivery {

    public static final String SECTION_HEADER = "[Applicable memories — auto-surfaced for this action]";
    private static final int MAX_MEMORIES_PER_CALL = 3;
    private static final int MAX_BODY_PREVIEW_CHARS = 380;
    private static final int MAX_TOTAL_CHARS = 1_400;

    private static final Set<String> FILE_TOOLS = Set.of(
            "read", "read_batch", "edit", "edit_batch", "edit_patch", "write", "patch");
    private static final Set<String> COMMAND_TOOLS = Set.of("build", "bash", "process");

    private ScopedMemoryDelivery() { }

    /**
     * Appends matching scoped memories (not yet delivered in this session) to a successful
     * tool result. Never throws and never alters error results.
     */
    public static ToolResult enrich(String toolId, JsonNode params, ToolContext context, ToolResult result) {
        if (toolId == null || params == null || context == null || result == null || result.isError()) {
            return result;
        }
        String normalizedTool = toolId.trim().toLowerCase(Locale.ROOT);
        boolean isFileTool = FILE_TOOLS.contains(normalizedTool);
        boolean isCommandTool = COMMAND_TOOLS.contains(normalizedTool);
        if (!isFileTool && !isCommandTool) return result;

        Path workDir = context.getWorkingDirectory();
        if (workDir == null) return result;

        List<String> targetPaths = isFileTool ? extractRelativePaths(normalizedTool, params, context) : List.of();
        String command = isCommandTool ? extractCommand(normalizedTool, params) : "";
        if (targetPaths.isEmpty() && command.isEmpty()) return result;

        List<ScopedMatch> matches = collectMatches(workDir, targetPaths, command, context);
        if (matches.isEmpty()) return result;

        String block = renderBlock(matches);
        String existing = result.getOutput();
        String combined = (existing == null || existing.isEmpty()) ? block : existing + "\n\n" + block;
        return new ToolResult(result.getTitle(), combined, result.getMetadata(), false);
    }

    private record ScopedMatch(String scope, Map<String, Object> row) {}

    private static List<ScopedMatch> collectMatches(Path workDir, List<String> targetPaths,
                                                    String command, ToolContext context) {
        Path projectDir = MemoryTool.memoryDirectory("project", workDir);
        Path globalDir = MemoryTool.memoryDirectory("global", workDir);
        List<Map.Entry<String, Path>> scopes = new ArrayList<>();
        if (Files.isDirectory(projectDir)) scopes.add(Map.entry("project", projectDir));
        if (Files.isDirectory(globalDir) && !globalDir.equals(projectDir)) scopes.add(Map.entry("global", globalDir));
        if (scopes.isEmpty()) return List.of();

        Map<String, ScopedMatch> selected = new LinkedHashMap<>();
        for (Map.Entry<String, Path> entry : scopes) {
            if (selected.size() >= MAX_MEMORIES_PER_CALL) break;
            String scope = entry.getKey();
            Path dir = entry.getValue();
            List<String> surfacedFiles = new ArrayList<>();
            try (MemorySearchIndex index = new MemorySearchIndex(dir)) {
                index.open();
                if (!index.hasScopedTriggers()) continue;
                List<Map<String, Object>> candidates = new ArrayList<>();
                for (String path : targetPaths) {
                    candidates.addAll(index.matchByPath(path, MAX_MEMORIES_PER_CALL));
                }
                if (!command.isEmpty()) {
                    candidates.addAll(index.matchByCommand(command, MAX_MEMORIES_PER_CALL));
                }
                for (Map<String, Object> row : candidates) {
                    if (selected.size() >= MAX_MEMORIES_PER_CALL) break;
                    String file = String.valueOf(row.getOrDefault("file", ""));
                    if (file.isEmpty()) continue;
                    String sessionKey = scope + "/" + file;
                    if (selected.containsKey(file)) continue;
                    if (!context.markScopedMemoryDelivered(sessionKey)) continue;
                    selected.put(file, new ScopedMatch(scope, row));
                    surfacedFiles.add(file);
                }
                if (!surfacedFiles.isEmpty()) {
                    index.recordSurfaced(surfacedFiles);
                }
            } catch (SQLException | IOException ignored) {
                // Best-effort — never break tool execution on memory index issues.
            }
        }
        return new ArrayList<>(selected.values());
    }

    private static String renderBlock(List<ScopedMatch> matches) {
        StringBuilder sb = new StringBuilder(SECTION_HEADER).append('\n');
        for (ScopedMatch match : matches) {
            Map<String, Object> m = match.row();
            StringBuilder entry = new StringBuilder();
            entry.append("- ").append(m.getOrDefault("name", m.get("file")))
                    .append(" (").append(m.getOrDefault("type", "project")).append(", ")
                    .append(match.scope()).append('/').append(m.get("file"));
            Object trigger = m.get("matched_trigger");
            if (trigger != null && !String.valueOf(trigger).isBlank()) {
                entry.append(", matched ").append(trigger);
            }
            entry.append(")");
            String desc = String.valueOf(m.getOrDefault("description", "")).trim();
            if (!desc.isEmpty()) entry.append(": ").append(desc);
            entry.append('\n');

            String body = String.valueOf(m.getOrDefault("body", "")).trim();
            if (!body.isEmpty()) {
                if (body.length() > MAX_BODY_PREVIEW_CHARS) {
                    body = body.substring(0, MAX_BODY_PREVIEW_CHARS).trim()
                            + "... [use memory action=read file=" + m.get("file")
                            + " scope=" + match.scope() + "]";
                }
                entry.append("  ").append(body.replace("\n", "\n  ")).append('\n');
            }
            if (sb.length() + entry.length() > MAX_TOTAL_CHARS && sb.length() > SECTION_HEADER.length() + 1) {
                break;
            }
            sb.append(entry);
        }
        return sb.toString().stripTrailing();
    }

    private static List<String> extractRelativePaths(String tool, JsonNode params, ToolContext context) {
        Set<String> rawPaths = new LinkedHashSet<>();
        addTextIfPresent(rawPaths, params.path("file_path"));
        addTextIfPresent(rawPaths, params.path("path"));
        if ("read_batch".equals(tool)) {
            JsonNode files = params.path("files");
            if (files.isArray()) {
                for (JsonNode f : files) {
                    if (f.isTextual()) addTextIfPresent(rawPaths, f);
                    else if (f.isObject()) addTextIfPresent(rawPaths, f.path("file_path"));
                }
            }
        } else if ("edit_batch".equals(tool)) {
            JsonNode edits = params.path("edits");
            if (edits.isArray()) {
                for (JsonNode e : edits) addTextIfPresent(rawPaths, e.path("file_path"));
            }
        } else if ("edit_patch".equals(tool)) {
            JsonNode patches = params.path("patches");
            if (patches.isArray()) {
                for (JsonNode p : patches) addTextIfPresent(rawPaths, p.path("file_path"));
            }
        }
        if (rawPaths.isEmpty()) return List.of();
        Path workDir = context.getWorkingDirectory().toAbsolutePath().normalize();
        List<String> relative = new ArrayList<>();
        for (String raw : rawPaths) {
            try {
                Path resolved = context.resolvePath(raw).toAbsolutePath().normalize();
                if (resolved.startsWith(workDir)) {
                    relative.add(workDir.relativize(resolved).toString().replace('\\', '/'));
                } else {
                    relative.add(raw.replace('\\', '/'));
                }
            } catch (Exception ignored) {
                relative.add(raw.replace('\\', '/'));
            }
        }
        return relative;
    }

    private static String extractCommand(String tool, JsonNode params) {
        if ("process".equals(tool) && !"launch".equalsIgnoreCase(params.path("action").asText(""))) {
            return "";
        }
        return params.path("command").asText("").trim();
    }

    private static void addTextIfPresent(Set<String> out, JsonNode node) {
        if (node != null && node.isTextual()) {
            String s = node.asText("").trim();
            if (!s.isEmpty()) out.add(s);
        }
    }
}
