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
package ai.kompile.cli.main.chat.acp;

import ai.kompile.cli.common.agent.acp.AcpJsonRpcTransport;
import ai.kompile.cli.common.agent.acp.AcpProtocol;
import ai.kompile.cli.main.chat.permission.PermissionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Bridges Kompile's {@link PermissionService} interactive prompts to ACP v1
 * {@code session/request_permission} RPCs sent from the Kompile ACP agent to the client.
 */
public final class AcpPermissionBridge {

    public record ActiveToolCall(
            String toolCallId,
            String toolName,
            String title,
            String kind,
            JsonNode rawInput,
            List<String> filePaths) {}

    private static final String OPT_ALLOW_ONCE = "allow-once";
    private static final String OPT_ALLOW_ALWAYS = "allow-always";
    private static final String OPT_REJECT_ONCE = "reject-once";
    private static final String OPT_REJECT_ALWAYS = "reject-always";

    private final String sessionId;
    private final AcpJsonRpcTransport transport;
    private final ObjectMapper mapper;
    private final PermissionService permissionService;
    private final AtomicReference<ActiveToolCall> activeTool = new AtomicReference<>();
    private final AtomicReference<CompletableFuture<JsonNode>> inflightRequest = new AtomicReference<>();

    public AcpPermissionBridge(String sessionId,
                               AcpJsonRpcTransport transport,
                               ObjectMapper mapper,
                               PermissionService permissionService) {
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.permissionService = Objects.requireNonNull(permissionService, "permissionService");
    }

    public void install() {
        permissionService.setPromptListener(this::onPermissionPrompt);
    }

    public void setActiveToolCall(ActiveToolCall toolCall) {
        activeTool.set(toolCall);
    }

    public void clearActiveToolCall() {
        activeTool.set(null);
    }

    public void cancelPending() {
        CompletableFuture<JsonNode> pending = inflightRequest.getAndSet(null);
        if (pending != null) {
            pending.cancel(true);
        }
        permissionService.cancelPendingPrompts();
    }

    private void onPermissionPrompt(PermissionService.PermissionPrompt prompt) {
        ActiveToolCall current = activeTool.get();
        String callId = current != null && current.toolCallId() != null && !current.toolCallId().isBlank()
                ? current.toolCallId()
                : "perm_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String name = current != null && current.toolName() != null && !current.toolName().isBlank()
                ? current.toolName()
                : prompt.permissionKey();
        String title = prompt.description() != null && !prompt.description().isBlank()
                ? prompt.description()
                : (current != null && current.title() != null ? current.title() : "Allow " + prompt.permissionKey());
        String kind = current != null && current.kind() != null
                ? current.kind()
                : AcpProtocol.mapToolKind(name);

        ObjectNode params = mapper.createObjectNode();
        params.put("sessionId", sessionId);

        ObjectNode toolCall = params.putObject("toolCall");
        toolCall.put("toolCallId", callId);
        toolCall.put("title", title);
        toolCall.put("name", name);
        toolCall.put("kind", kind);
        toolCall.put("status", AcpProtocol.TOOL_STATUS_PENDING);
        if (current != null && current.rawInput() != null && !current.rawInput().isMissingNode()) {
            toolCall.set("rawInput", current.rawInput());
        }
        if (current != null && current.filePaths() != null && !current.filePaths().isEmpty()) {
            ArrayNode locs = toolCall.putArray("locations");
            for (String p : current.filePaths()) {
                if (p != null && !p.isBlank()) {
                    locs.addObject().put("path", p);
                }
            }
        }

        ArrayNode options = params.putArray("options");
        options.add(new AcpProtocol.PermissionOption(
                OPT_ALLOW_ONCE, "Allow once", AcpProtocol.PERM_ALLOW_ONCE).toJson(mapper));
        options.add(new AcpProtocol.PermissionOption(
                OPT_ALLOW_ALWAYS, "Always allow '" + prompt.permissionKey() + "' this session",
                AcpProtocol.PERM_ALLOW_ALWAYS).toJson(mapper));
        options.add(new AcpProtocol.PermissionOption(
                OPT_REJECT_ONCE, "Reject", AcpProtocol.PERM_REJECT_ONCE).toJson(mapper));
        options.add(new AcpProtocol.PermissionOption(
                OPT_REJECT_ALWAYS, "Never allow '" + prompt.permissionKey() + "' this session",
                AcpProtocol.PERM_REJECT_ALWAYS).toJson(mapper));

        try {
            CompletableFuture<JsonNode> future = transport.sendRequestAsync(
                    AcpProtocol.METHOD_SESSION_REQUEST_PERMISSION, params);
            inflightRequest.set(future);
            future.whenComplete((result, error) -> {
                inflightRequest.compareAndSet(future, null);
                if (error != null || result == null) {
                    permissionService.submitPromptResponse("deny-once");
                    return;
                }
                permissionService.submitPromptResponse(mapOutcome(result));
            });
        } catch (Exception e) {
            permissionService.submitPromptResponse("deny-once");
        }
    }

    static String mapOutcome(JsonNode result) {
        JsonNode outcome = result.path("outcome");
        String status = outcome.path("outcome").asText("");
        if (!"selected".equals(status)) {
            return "deny-once";
        }
        String optionId = outcome.path("optionId").asText("");
        return switch (optionId) {
            case OPT_ALLOW_ONCE -> "allow-once";
            case OPT_ALLOW_ALWAYS -> "always";
            case OPT_REJECT_ALWAYS -> "never";
            default -> "deny-once";
        };
    }
}
