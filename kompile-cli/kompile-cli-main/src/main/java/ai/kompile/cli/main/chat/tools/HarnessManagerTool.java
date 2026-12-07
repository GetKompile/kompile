/*
 * Copyright 2026 Kompile Inc.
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
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.onboarding.HarnessOnboardingService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Set;

/**
 * MCP & chat tool for auto-detecting installed agent harnesses (Claude Code, Codex, Gemini,
 * OpenCode, Antigravity, Pi), discovering importable harness conversation stores, and
 * downloading/installing missing harnesses via their official vendor installers.
 */
public final class HarnessManagerTool implements CliTool {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Set<String> ACTIONS = Set.of("detect", "list", "detect_conversations", "install", "update", "uninstall");

    private final CoordinationStateManager coordination;

    public HarnessManagerTool(CoordinationStateManager coordination) {
        this.coordination = coordination;
    }

    @Override
    public String id() {
        return "harness_manager";
    }

    @Override
    public String permissionKey() {
        return "webfetch";
    }

    @Override
    public String description() {
        return "Auto-detect installed external agent harnesses (Claude Code, Codex, Gemini, OpenCode, Antigravity, Pi), "
                + "discover external harness conversation stores, and download/install/update/uninstall Kompile-managed harnesses under ~/.kompile/harnesses/. "
                + "action=detect|list|detect_conversations|install|update|uninstall. "
                + "Mutating actions (install/update/uninstall) require confirmed=true and explicit operator authorization.";
    }

    @Override
    public String compactHint() {
        return "Detect/install/update/uninstall agent harnesses (claude, codex, gemini, opencode, agy, pi) under ~/.kompile/harnesses/ and detect importable conversation stores. Mutations require confirmed=true.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = MAPPER.createObjectNode().put("type", "object").put("additionalProperties", false);
        ObjectNode props = schema.putObject("properties");
        ArrayNode actions = props.putObject("action").put("type", "string").putArray("enum");
        ACTIONS.stream().sorted().forEach(actions::add);
        props.putObject("harness").put("type", "string")
                .put("description", "Harness name or command for action=install (e.g. claude, codex, gemini, opencode, agy, pi)");
        props.putObject("force").put("type", "boolean")
                .put("description", "For action=install: rerun the vendor installer even if already installed (default false)");
        props.putObject("confirmed").put("type", "boolean")
                .put("description", "Required true for action=install");
        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        if (params == null || !params.isObject()) {
            return ToolResult.error("Parameters must be a JSON object.");
        }
        String action = params.path("action").asText("").trim();
        if (!ACTIONS.contains(action)) {
            return ToolResult.error("Unknown action: " + action
                    + " (expected: detect, list, detect_conversations, install, update, uninstall)");
        }
        boolean write = "install".equals(action) || "update".equals(action) || "uninstall".equals(action);
        if (write && context.isSupervisedChild()) {
            return ToolResult.error("Delegated children cannot install, update, or remove agent harnesses.");
        }
        context.checkPermission(write ? "bash" : "webfetch", "Harness manager: " + action);

        HarnessOnboardingService svc = new HarnessOnboardingService(
                KompileHome.homeDirectory().toPath(), context.getWorkingDirectory(), coordination);
        return switch (action) {
            case "detect", "list" -> {
                ObjectNode res = MAPPER.createObjectNode().put("ok", true);
                res.set("harnesses", svc.detectHarnessesArray());
                yield ToolResult.success("harness_manager: detect", res.toPrettyString());
            }
            case "detect_conversations" -> {
                ObjectNode res = MAPPER.createObjectNode().put("ok", true);
                res.set("conversationSources", svc.detectConversationSourcesArray());
                yield ToolResult.success("harness_manager: detect_conversations", res.toPrettyString());
            }
            case "install" -> {
                if (!params.path("confirmed").asBoolean(false)) {
                    yield ToolResult.error("Installing a harness requires confirmed=true with explicit operator authorization.");
                }
                String harness = params.path("harness").asText("").trim();
                if (harness.isEmpty()) {
                    yield ToolResult.error("'harness' is required for action=install.");
                }
                ObjectNode res = svc.installHarness(harness, params.path("force").asBoolean(false), null);
                yield res.path("ok").asBoolean(false)
                        ? ToolResult.success("harness_manager: install " + harness, res.toPrettyString())
                        : ToolResult.error(res.toPrettyString());
            }
            case "update" -> {
                if (!params.path("confirmed").asBoolean(false)) {
                    yield ToolResult.error("Updating a harness requires confirmed=true with explicit operator authorization.");
                }
                String harness = params.path("harness").asText("").trim();
                if (harness.isEmpty()) {
                    yield ToolResult.error("'harness' is required for action=update.");
                }
                ObjectNode res = svc.updateHarness(harness, null);
                yield res.path("ok").asBoolean(false)
                        ? ToolResult.success("harness_manager: update " + harness, res.toPrettyString())
                        : ToolResult.error(res.toPrettyString());
            }
            case "uninstall" -> {
                if (!params.path("confirmed").asBoolean(false)) {
                    yield ToolResult.error("Uninstalling a harness requires confirmed=true with explicit operator authorization.");
                }
                String harness = params.path("harness").asText("").trim();
                if (harness.isEmpty()) {
                    yield ToolResult.error("'harness' is required for action=uninstall.");
                }
                ObjectNode res = svc.uninstallHarness(harness);
                yield res.path("ok").asBoolean(false)
                        ? ToolResult.success("harness_manager: uninstall " + harness, res.toPrettyString())
                        : ToolResult.error(res.toPrettyString());
            }
            default -> ToolResult.error("Unknown action: " + action);
        };
    }
}
