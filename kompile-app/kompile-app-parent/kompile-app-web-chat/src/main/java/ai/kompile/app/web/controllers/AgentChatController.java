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

package ai.kompile.app.web.controllers;

import ai.kompile.app.services.agent.AgentChatService;
import ai.kompile.app.services.agent.AgentRegistryService;
import ai.kompile.app.services.agent.ChatHarnessClient;
import ai.kompile.app.services.agent.ProductChatSessionService;
import ai.kompile.app.web.security.ProductChatHttpFilter;
import ai.kompile.app.services.agent.ChatContextBudgetService;
import ai.kompile.app.services.agent.ChatHistoryCompactor;
import ai.kompile.app.services.agent.ProvisionedAgentRuntime;
import ai.kompile.app.web.security.IntegrationControlCredentials;
import ai.kompile.channel.api.ChannelControlHeaders;
import ai.kompile.app.web.dto.AgentChatCompactRequest;
import ai.kompile.app.web.dto.AgentChatRequest;
import ai.kompile.core.agent.AgentProvider;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import jakarta.servlet.http.HttpServletRequest;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * REST controller for agent chat with streaming support.
 * <p>
 * Provides SSE streaming endpoint for real-time agent responses
 * with optional RAG context augmentation.
 */
@RestController
@RequestMapping("/api/agents/chat")
public class AgentChatController {

    private static final Logger log = LoggerFactory.getLogger(AgentChatController.class);

    // Default timeout for long-running agent tasks (5 minutes)
    private static final long DEFAULT_SSE_TIMEOUT = TimeUnit.MINUTES.toMillis(5);

    // Maximum allowed timeout to prevent indefinite waits (30 minutes)
    private static final long MAX_SSE_TIMEOUT = TimeUnit.MINUTES.toMillis(30);
    private static final int MAX_HARNESS_TIMEOUT_SECONDS = 1_800;
    private static final long HARNESS_SSE_GRACE_MS = TimeUnit.SECONDS.toMillis(30);
    /** No server-side SSE timeout: HarnessReplayBuffer's 15s heartbeat detects dead sockets. */
    private static final long MAX_HARNESS_SSE_TIMEOUT = -1L;

    private final AgentChatService chatService;
    private final AgentRegistryService agentRegistryService;
    private final IntegrationControlCredentials integrationCredentials;
    private final ChatHarnessClient harnessClient;
    private ProductChatSessionService productService;
    private ai.kompile.app.services.agent.ChatSessionLeaseRegistry leaseRegistry;

    /** Optional only for compatibility with explicit non-Spring controller construction. */
    @Autowired
    public void setProductChatSessionService(ProductChatSessionService productService) {
        this.productService = productService;
    }

    @Autowired(required = false)
    public void setChatSessionLeaseRegistry(ai.kompile.app.services.agent.ChatSessionLeaseRegistry leaseRegistry) {
        this.leaseRegistry = leaseRegistry;
    }

    @ExceptionHandler(ai.kompile.app.services.agent.ChatSessionLeaseRegistry.LeaseConflictException.class)
    public ResponseEntity<Map<String, Object>> handleLeaseConflict(
            ai.kompile.app.services.agent.ChatSessionLeaseRegistry.LeaseConflictException conflict) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .contentType(MediaType.APPLICATION_JSON)
                .body(conflict.responseBody());
    }

    private static HttpServletRequest currentServletRequest(HttpServletRequest explicit) {
        if (explicit != null) return explicit;
        var attrs = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        return attrs instanceof org.springframework.web.context.request.ServletRequestAttributes sra
                ? sra.getRequest() : null;
    }

    private static String requestClientId(HttpServletRequest explicit) {
        HttpServletRequest req = currentServletRequest(explicit);
        if (req == null) return null;
        String header = req.getHeader(ai.kompile.app.services.agent.ChatSessionLeaseRegistry.CLIENT_ID_HEADER);
        if (header != null && !header.isBlank()) return header.trim();
        String param = req.getParameter("clientId");
        return param != null && !param.isBlank() ? param.trim() : null;
    }

    private static String requestClientLabel(HttpServletRequest explicit) {
        HttpServletRequest req = currentServletRequest(explicit);
        if (req == null) return null;
        String header = req.getHeader(ai.kompile.app.services.agent.ChatSessionLeaseRegistry.CLIENT_LABEL_HEADER);
        return header != null && !header.isBlank() ? header.trim() : null;
    }

    private void enforceWriteLease(String workingDirectory, String sessionId, HttpServletRequest explicit) {
        if (leaseRegistry == null || sessionId == null || sessionId.isBlank()) return;
        String clientId = requestClientId(explicit);
        if (clientId == null) return;
        leaseRegistry.assertWriteAllowed(workingDirectory, sessionId, clientId, requestClientLabel(explicit));
    }

    private void enforceRunWriteLease(String processId, HttpServletRequest explicit) {
        if (leaseRegistry == null || harnessClient == null) return;
        String clientId = requestClientId(explicit);
        if (clientId == null) return;
        harnessClient.resolveRunSession(processId).ifPresent(target ->
                leaseRegistry.assertWriteAllowed(target.workingDirectory(), target.sessionId(),
                        clientId, requestClientLabel(explicit)));
    }

    private boolean productMode() { return productService != null && productService.enabled(); }

    public AgentChatController(AgentChatService chatService, AgentRegistryService agentRegistryService) {
        this(chatService, agentRegistryService, null, null);
    }

    public AgentChatController(
            AgentChatService chatService,
            AgentRegistryService agentRegistryService,
            IntegrationControlCredentials integrationCredentials) {
        this(chatService, agentRegistryService, integrationCredentials, null);
    }

    @Autowired
    public AgentChatController(
            AgentChatService chatService,
            AgentRegistryService agentRegistryService,
            IntegrationControlCredentials integrationCredentials,
            ChatHarnessClient harnessClient) {
        this.chatService = chatService;
        this.agentRegistryService = agentRegistryService;
        this.integrationCredentials = integrationCredentials;
        this.harnessClient = harnessClient;
    }

    /**
     * Stream chat response from an agent.
     * <p>
     * Supports RAG augmentation when enableRag is true.
     * Returns Server-Sent Events with the following event types:
     * - start: Process started
     * - chunk: Content chunk (text)
     * - tool_use: Agent is using a tool
     * - result: Agent result metadata
     * - complete: Process completed successfully
     * - error: Error occurred
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamChat(
            @RequestBody AgentChatRequest request,
            HttpServletRequest servletRequest) {
        if (productMode()) {
            // The legacy DTO defaults skipPermissions=true. The product filter already refused
            // explicit bypass knobs; normalize that absent DTO default only after strict raw validation.
            if (servletRequest != null && Boolean.TRUE.equals(
                    servletRequest.getAttribute(ProductChatHttpFilter.VALIDATED_TURN_ATTRIBUTE)))
                request.setSkipPermissions(false);
            return productService.stream(request);
        }
        requireProvisionedAccess(request, servletRequest);
        log.info("Received chat request for agent: {}, RAG enabled: {}, timeout: {}s, message length: {}",
                sanitizeForLog(request.getAgentName()),
                request.isEnableRag(),
                request.getTimeoutSeconds(),
                request.getMessage() != null ? request.getMessage().length() : 0);

        boolean harnessTurn = harnessClient != null && !isProvisioned(request);
        if (harnessTurn && request != null) {
            enforceWriteLease(request.getWorkingDirectory(), request.getSessionId(), servletRequest);
        }
        // A harness turn is always bounded and its SSE connection outlives the CLI's own timeout.
        // Provisioned/legacy turns retain their existing timeout contract.
        long sseTimeout;
        if (harnessTurn) {
            sseTimeout = harnessSseTimeout(request.getTimeoutSeconds());
            log.info("Using harness SSE timeout: {}ms", sseTimeout);
        } else if (request.getTimeoutSeconds() <= 0) {
            // No timeout - use a very long timeout (effectively infinite for practical purposes)
            sseTimeout = -1L; // -1 means no timeout in SseEmitter
            log.info("Using no SSE timeout (infinite)");
        } else {
            sseTimeout = Math.min(TimeUnit.SECONDS.toMillis(request.getTimeoutSeconds()), MAX_SSE_TIMEOUT);
            log.info("Using SSE timeout: {}ms", sseTimeout);
        }

        SseEmitter emitter = new SseEmitter(sseTimeout);

        // Set up error and completion handlers
        emitter.onCompletion(() -> log.debug("SSE connection completed"));
        emitter.onTimeout(() -> {
            log.warn("SSE connection timed out");
            emitter.complete();
        });
        emitter.onError(e -> {
            log.error("SSE error", e);
            emitter.completeWithError(e);
        });

        // Provisioned/channel turns retain their authenticated canonical runtime. Ordinary
        // browser turns are thin clients of the full kompile-cli-main harness.
        if (isProvisioned(request) || harnessClient == null) {
            chatService.executeChat(request, emitter);
        } else {
            String clientId = requestClientId(servletRequest);
            if (clientId == null) {
                harnessClient.executeChat(request, emitter);
            } else {
                harnessClient.executeChat(request, emitter, clientId);
            }
        }

        return emitter;
    }

    static long harnessSseTimeout(int requestedSeconds) {
        return MAX_HARNESS_SSE_TIMEOUT;
    }

    private void requireProvisionedAccess(
            AgentChatRequest request,
            HttpServletRequest servletRequest) {
        if (request.getProvisionedAgentId() == null
                || request.getProvisionedAgentId().isBlank()) {
            return;
        }
        if (integrationCredentials == null || !integrationCredentials.matches(
                servletRequest.getHeader(ChannelControlHeaders.TOKEN_HEADER))) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "A valid integration admin token is required for provisioned-agent chat");
        }
        if (!"1".equals(servletRequest.getHeader(ChannelControlHeaders.REQUEST_HEADER))) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Provisioned-agent chat requires " + ChannelControlHeaders.REQUEST_HEADER);
        }
        if (!servletRequest.isSecure()
                && !(isLoopback(servletRequest.getRemoteAddr())
                && isLoopback(servletRequest.getServerName()))) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Remote provisioned-agent chat requires HTTPS");
        }
        try {
            ProvisionedAgentRuntime.canonicalTurnId(request.getTurnId());
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage());
        }
    }

    private static boolean isProvisioned(AgentChatRequest request) {
        return request != null && request.getProvisionedAgentId() != null
                && !request.getProvisionedAgentId().isBlank();
    }

    // Ordinary web chat follows the operator's bind/proxy/access policy, just like
    // the browser UI and session APIs. Integration credentials protect provisioned
    // agents, not normal browser capabilities, turns, cancellation or context budgets.

    private static boolean isLoopback(String host) {
        if (host == null) return false;
        String normalized = host.toLowerCase(java.util.Locale.ROOT);
        return "localhost".equals(normalized)
                || "127.0.0.1".equals(normalized)
                || "::1".equals(normalized)
                || "0:0:0:0:0:0:0:1".equals(normalized);
    }

    /**
     * Cancel a running chat process.
     */
    @PostMapping("/cancel/{processId}")
    public ResponseEntity<Map<String, Object>> cancelChat(
            @PathVariable String processId,
            HttpServletRequest servletRequest) {
        if (productMode()) return ResponseEntity.ok(productService.cancel(processId));
        log.info("Cancelling chat process: {}", sanitizeForLog(processId));

        boolean harnessProcess = harnessClient != null && processId.startsWith("harness-");
        if (harnessProcess) {
            enforceRunWriteLease(processId, servletRequest);
        }
        boolean cancelled = harnessProcess
                ? harnessClient.cancel(processId) : chatService.cancelProcess(processId);

        return ResponseEntity.ok(Map.of(
                "processId", processId,
                "cancelled", cancelled
        ));
    }

    @GetMapping("/active-run")
    public Map<String, Object> activeRun(@RequestParam String sessionId,
                                          @RequestParam(required = false) String workingDirectory) {
        if (productMode()) return productService.activeRun(sessionId, workingDirectory);
        if (harnessClient == null) return Map.of();
        try { return harnessClient.activeRun(sessionId, workingDirectory); }
        catch (IllegalArgumentException invalid) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage()); }
    }

    @GetMapping(value = "/events/{processId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter reconnectChat(@PathVariable String processId,
                                   @RequestParam(defaultValue = "0") long after) {
        if (productMode()) return productService.reconnect(processId, after);
        if (harnessClient == null || !processId.startsWith("harness-"))
            throw new ResponseStatusException(HttpStatus.GONE, "Run replay unavailable");
        SseEmitter emitter = new SseEmitter(MAX_HARNESS_SSE_TIMEOUT);
        String clientId = requestClientId(null);
        try {
            if (clientId == null) harnessClient.reconnect(processId, after, emitter);
            else harnessClient.reconnect(processId, after, emitter, clientId);
        }
        catch (IllegalArgumentException invalid) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage()); }
        catch (IllegalStateException expired) { throw new ResponseStatusException(HttpStatus.GONE, expired.getMessage()); }
        return emitter;
    }

    /** Controls are addressed to a server-owned live run, never a client-supplied PID. */
    @PostMapping("/control/{processId}")
    public ResponseEntity<Map<String, Object>> controlChat(
            @PathVariable String processId, @RequestBody JsonNode frame) {
        if (productMode()) {
            Map<String, Object> result = productService.control(processId, frame);
            return ResponseEntity.status(Boolean.TRUE.equals(result.get("accepted"))
                    ? HttpStatus.ACCEPTED : HttpStatus.CONFLICT).body(result);
        }
        if (harnessClient == null || !processId.startsWith("harness-"))
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("accepted", false, "message", "Unknown harness run"));
        enforceRunWriteLease(processId, null);
        try {
            Map<String, Object> result = harnessClient.control(processId, frame);
            return ResponseEntity.status(Boolean.TRUE.equals(result.get("accepted"))
                    ? HttpStatus.ACCEPTED : HttpStatus.CONFLICT).body(result);
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(Map.of("accepted", false, "message", invalid.getMessage()));
        }
    }

    /**
     * Health check for the chat endpoint.
     */
    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        if (productMode()) return ResponseEntity.ok(Map.of("status", "ok", "service", "product-chat", "engine", "kompile-cli-main"));
        return ResponseEntity.ok(Map.of(
                "status", "ok",
                "service", "agent-chat",
                "engine", harnessClient == null ? "legacy-agent-chat" : "kompile-cli-main"
        ));
    }

    /** Authoritative non-secret harness personas and provider/model limits for the browser. */
    @GetMapping("/capabilities")
    public ResponseEntity<JsonNode> capabilities(
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(defaultValue = "false") boolean refresh,
            @RequestParam(required = false) String sessionId,
            HttpServletRequest servletRequest) {
        if (harnessClient == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Kompile CLI harness is unavailable");
        }
        return ResponseEntity.ok(sessionId == null || sessionId.isBlank()
                ? harnessClient.capabilities(workingDirectory, refresh)
                : harnessClient.capabilities(workingDirectory, refresh, sessionId));
    }

    public ResponseEntity<JsonNode> capabilities(String workingDirectory, boolean refresh,
                                                HttpServletRequest request) {
        return capabilities(workingDirectory, refresh, null, request);
    }

    /**
     * Quiet session-configuration snapshot for the config dialog: resolves the
     * model / role / fast / reminders / loops / queue menus headlessly through
     * the CLI (one short-lived process) and returns them as JSON. Sends no chat
     * messages and writes no transcript entries. Pass the browser session id —
     * the server derives the same durable harness session id the live turns
     * use, so session-scoped state matches what the live session sees.
     */
    @GetMapping("/session-config")
    public ResponseEntity<JsonNode> sessionConfig(
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(required = false) String modelVendor) {
        if (harnessClient == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Kompile CLI harness is unavailable");
        }
        return ResponseEntity.ok(
                harnessClient.configSnapshot(sessionId, workingDirectory, modelVendor));
    }

    /**
     * The CLI wizard for an existing chat: {@code catalog} returns its runtime, vendor,
     * authentication, account, endpoint, live model and effort choices seeded from the chat's
     * current route; {@code update} rewrites the route, validated as a new chat's is. A typed API
     * key travels only in this body and the CLI's stdin.
     */
    @PostMapping("/session-setup")
    public ResponseEntity<JsonNode> sessionSetup(@RequestBody SessionSetupRequest request) {
        if (harnessClient == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Kompile CLI harness is unavailable");
        }
        if (request == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a chat to configure");
        String action = request.action() == null || request.action().isBlank() ? "catalog" : request.action();
        if ("update".equals(action)) {
            enforceWriteLease(request.workingDirectory(), request.sessionId(), null);
        }
        try {
            JsonNode result = harnessClient.setupSession(request.sessionId(), request.workingDirectory(),
                    action, request.selection());
            if ("update".equals(action) && !result.path("ok").asBoolean(false)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        result.path("status").asText("Session setup failed; the chat was not changed"));
            }
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        }
    }

    public record SessionSetupRequest(String sessionId, String workingDirectory, String action, JsonNode selection) {
    }

    /**
     * The session's insights for the chat drawer: the rows the terminal's dashboard area shows
     * (judge flags, tool calls, the last test milestone, crawl progress), read through the CLI
     * by one short-lived process. Read-only: no chat message, no model work, no transcript
     * entry. {@code live} asks the drawer to refresh sooner while a crawl runs.
     */
    @GetMapping("/session-insights")
    public ResponseEntity<JsonNode> sessionInsights(
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String workingDirectory) {
        if (harnessClient == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Kompile CLI harness is unavailable");
        }
        try {
            return ResponseEntity.ok(harnessClient.insightsSnapshot(sessionId, workingDirectory));
        } catch (IllegalStateException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, unavailable.getMessage());
        }
    }

    /**
     * Follows the session's activity journal for the Tasks panel's Follow, as {@code /timeline follow}
     * does in the terminal: a {@code timeline} event per changed page, then {@code timeline_end}.
     * Between runs too. Read-only; closing the stream ends the harness that reads the journal.
     */
    @GetMapping(value = "/timeline/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter followTimeline(
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String workingDirectory) {
        if (harnessClient == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Kompile CLI harness is unavailable");
        }
        // A follow ends itself after 30 minutes; the emitter outlives it so the end event arrives.
        SseEmitter emitter = new SseEmitter(TIMELINE_FOLLOW_TIMEOUT_MS);
        String clientId = requestClientId(null);
        try {
            if (clientId == null) {
                harnessClient.followTimeline(sessionId, workingDirectory, emitter);
            } else {
                harnessClient.followTimeline(sessionId, workingDirectory, emitter, clientId);
            }
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        } catch (IllegalStateException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, unavailable.getMessage());
        }
        return emitter;
    }

    static final long TIMELINE_FOLLOW_TIMEOUT_MS = 31 * 60 * 1000L;

    /**
     * Approves a gate of the session's workflow team between runs, as {@code /workflow approve}
     * does in the terminal; a run in progress takes approvals through its live controls
     * ({@code workflow_approve}). Body: {@code sessionId}, optional {@code workingDirectory} and
     * {@code gate} (none approves the gate that blocks next). 200 with the gates approved so far;
     * 409 with the harness's reason when nothing was approved.
     */
    @PostMapping("/workflow/approve")
    public ResponseEntity<Map<String, Object>> approveWorkflowGate(@RequestBody JsonNode body) {
        if (harnessClient == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Kompile CLI harness is unavailable");
        }
        try {
            String sessionId = optionalText(body, "sessionId");
            String workingDirectory = optionalText(body, "workingDirectory");
            String gate = optionalText(body, "gate");
            enforceWriteLease(workingDirectory, sessionId, null);
            Map<String, Object> result = harnessClient.approveWorkflowGate(
                    sessionId, workingDirectory, gate);
            return ResponseEntity.status(Boolean.TRUE.equals(result.get("ok"))
                    ? HttpStatus.OK : HttpStatus.CONFLICT).body(result);
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "message",
                    invalid.getMessage() == null ? "Invalid gate approval" : invalid.getMessage()));
        } catch (IllegalStateException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, unavailable.getMessage());
        }
    }

    private static String optionalText(JsonNode body, String field) {
        if (body == null || !body.isObject()) throw new IllegalArgumentException("Expected a JSON object");
        JsonNode value = body.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new IllegalArgumentException("Invalid " + field);
        return value.textValue();
    }

    /**
     * The context budget for an agent's lane: the model's real context window
     * (staging metadata for local models, model catalogs otherwise), its output
     * reservation, and the resulting input budget. The chat window uses this to
     * show context usage and decide when to compact.
     */
    public ResponseEntity<Map<String, Object>> contextBudget(
            String agentName,
            String workingDirectory,
            HttpServletRequest servletRequest) {
        return contextBudget(agentName, workingDirectory, null, false, servletRequest);
    }

    @GetMapping("/context-budget")
    public ResponseEntity<Map<String, Object>> contextBudget(
            @RequestParam String agentName,
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false, defaultValue = "false") boolean refresh,
            HttpServletRequest servletRequest) {
        if (harnessClient != null) {
            return ResponseEntity.ok(sessionId == null || sessionId.isBlank()
                    ? harnessClient.contextBudget(agentName, workingDirectory, null, refresh)
                    : harnessClient.contextBudget(agentName, workingDirectory, sessionId, refresh));
        }
        Optional<AgentProvider> agent = agentRegistryService.getAgent(agentName);
        if (agent.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Agent not found: " + agentName));
        }
        try {
            ChatContextBudgetService.ContextBudget budget = chatService.resolveContextBudget(agent.get());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("agentName", budget.agentName());
            body.put("model", budget.model());
            body.put("contextWindow", budget.contextWindow());
            body.put("maxOutputTokens", budget.maxOutputTokens());
            body.put("inputBudgetTokens", budget.inputBudgetTokens());
            body.put("source", budget.source());
            body.put("compactTriggerRatio", ChatHistoryCompactor.TRIGGER_RATIO);
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            log.warn("Context budget resolution failed for {}: {}", sanitizeForLog(agentName), e.getMessage());
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/context-settings")
    public ResponseEntity<Map<String, Object>> updateContextSettings(
            @RequestBody(required = false) com.fasterxml.jackson.databind.JsonNode body) {
        if (harnessClient == null) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "Context settings require Kompile CLI harness"));
        }
        if (body == null || !body.isObject()) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "Settings payload is required"));
        }
        String sessionId = body.path("sessionId").isTextual() ? body.path("sessionId").asText(null) : null;
        String workingDirectory = body.path("workingDirectory").isTextual() ? body.path("workingDirectory").asText(null) : null;
        enforceWriteLease(workingDirectory, sessionId, null);
        try {
            return ResponseEntity.ok(harnessClient.updateContextSettings(sessionId, workingDirectory, body));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(Map.of(
                    "ok", false,
                    "error", invalid.getMessage() == null ? "Invalid context settings" : invalid.getMessage()));
        }
    }

    /**
     * Manually compact a chat window's history: older messages are summarized through
     * the same lane the agent chats on, recent messages are preserved verbatim, and the
     * compacted history (led by the summary exchange) is returned for the window to adopt.
     */
    @PostMapping("/compact")
    public ResponseEntity<Map<String, Object>> compact(@RequestBody AgentChatCompactRequest request) {
        if (harnessClient != null) {
            if (request != null) {
                enforceWriteLease(request.getWorkingDirectory(), request.getSessionId(), null);
            }
            return ResponseEntity.ok(harnessClient.compact(
                    request == null ? null : request.getSessionId(),
                    request == null ? null : request.getWorkingDirectory(),
                    request == null ? null : request.getFocusInstruction()));
        }
        Optional<AgentProvider> agent = agentRegistryService.getAgent(request.getAgentName());
        if (agent.isEmpty()) {
            return ResponseEntity.badRequest().body(
                    Map.of("error", "Agent not found: " + request.getAgentName()));
        }
        if (request.getChatHistory() == null || request.getChatHistory().isEmpty()) {
            return ResponseEntity.ok(Map.of("compacted", false, "reason", "history is empty"));
        }
        try {
            ChatContextBudgetService.ContextBudget budget = chatService.resolveContextBudget(agent.get());
            ChatHistoryCompactor.Result result = chatService.compactHistory(
                    agent.get(), request.getChatHistory(), request.getFocusInstruction());

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("compacted", result.compacted());
            body.put("tokensBefore", result.tokensBefore());
            body.put("tokensAfter", result.tokensAfter());
            body.put("contextWindow", budget.contextWindow());
            body.put("model", budget.model());
            body.put("summary", result.summary());
            body.put("usedFallback", result.usedFallback());
            if (result.vccFullLines() > 0) {
                body.put("vccFullLines", result.vccFullLines());
            }
            body.put("compactedHistory", result.history());
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            log.error("Chat compaction failed for {}: {}", sanitizeForLog(request.getAgentName()), e.getMessage());
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * Update the skipPermissions setting for an agent.
     */
    @PutMapping("/agents/{name}/skip-permissions")
    public ResponseEntity<Map<String, Object>> updateSkipPermissions(
            @PathVariable String name, @RequestBody Map<String, Boolean> body) {
        boolean skip = body.getOrDefault("skipPermissions", true);
        if (harnessClient == null) {
            agentRegistryService.updateAgentSkipPermissions(name, skip);
        }
        return ResponseEntity.ok(Map.of(
                "agent", name,
                "skipPermissions", skip,
                "scope", harnessClient == null ? "provider" : "request"
        ));
    }

    private static String sanitizeForLog(String value) {
        if (value == null) return null;
        return value.replace('\n', ' ').replace('\r', ' ');
    }
}
