/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.chat.harness.HarnessChannelConfiguration.HarnessChannelControlToken;
import ai.kompile.channel.api.ChannelBrowserLoginView;
import ai.kompile.channel.api.ChannelConnectionRequest;
import ai.kompile.channel.api.ChannelConnectionUpdate;
import ai.kompile.channel.api.ChannelConnectionView;
import ai.kompile.channel.api.ChannelControlHeaders;
import ai.kompile.channel.api.ChannelEngineDescriptor;
import ai.kompile.channel.api.ChannelProviderAuthView;
import ai.kompile.channel.api.ChannelProviderDescriptor;
import ai.kompile.channel.api.ChannelTestRequest;
import ai.kompile.channel.api.ChannelTestResult;
import ai.kompile.channel.api.TelegramDiagnosticsView;
import ai.kompile.channel.api.TelegramPairingApprovalRequest;
import ai.kompile.channel.api.TelegramPairingStartView;
import ai.kompile.channel.api.TelegramPairingView;
import ai.kompile.channel.api.TelegramWebhookInfoView;
import ai.kompile.channel.runtime.HarnessChannelService;
import ai.kompile.channel.runtime.HarnessChannelService.ChannelConnectionConflictException;
import ai.kompile.channel.runtime.HarnessChannelService.ChannelConnectionNotFoundException;
import ai.kompile.channel.runtime.HarnessChannelService.WebhookDispatchOutcome;
import ai.kompile.gateway.core.gateway.channel.ChannelManager;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.util.List;

/**
 * Slim Web Harness control plane for Discord, WhatsApp, Slack, Telegram, and Email channels
 * ({@code /api/channel-integrations/**}) plus Meta WhatsApp webhook ingress
 * ({@code /api/kclaw/channels/webhook/whatsapp}).
 */
@RestController
public class HarnessChannelController {

    private static final String WHATSAPP_SIGNATURE = "X-Hub-Signature-256";

    private final HarnessChannelService service;
    private final HarnessChannelControlToken controlToken;

    public HarnessChannelController(
            HarnessChannelService service,
            HarnessChannelControlToken controlToken) {
        this.service = service;
        this.controlToken = controlToken;
    }

    @GetMapping("/api/channel-integrations/providers")
    public List<ChannelProviderDescriptor> providers(HttpServletRequest req) {
        requireAuthorized(req, false);
        return service.providers();
    }

    @GetMapping("/api/channel-integrations/providers/{providerId}/auth")
    public ChannelProviderAuthView providerAuth(@PathVariable String providerId, HttpServletRequest req) {
        requireAuthorized(req, false);
        return service.providerAuth(providerId);
    }

    @GetMapping("/api/channel-integrations/engines")
    public List<ChannelEngineDescriptor> engines(HttpServletRequest req) {
        requireAuthorized(req, false);
        return service.engines();
    }

    @GetMapping("/api/channel-integrations/sessions")
    public List<HarnessChannelService.ChatSessionOption> sessions(HttpServletRequest req) {
        requireAuthorized(req, false);
        return service.listAvailableChatSessions();
    }

    @PostMapping("/api/channel-integrations/browser-sessions")
    public ChannelBrowserLoginView browserSessionLogin(HttpServletRequest req) {
        requireAuthorized(req, true);
        byte[] random = new byte[18];
        new java.security.SecureRandom().nextBytes(random);
        String code = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        return new ChannelBrowserLoginView(code, java.time.Instant.now().plusSeconds(300));
    }

    @GetMapping("/api/channel-integrations/connections")
    public List<ChannelConnectionView> connections(HttpServletRequest req) {
        requireAuthorized(req, false);
        return service.list();
    }

    @PostMapping("/api/channel-integrations/connections")
    public ResponseEntity<ChannelConnectionView> create(
            @RequestBody ChannelConnectionRequest request,
            HttpServletRequest req) {
        requireAuthorized(req, true);
        ChannelConnectionView created = service.create(request);
        return ResponseEntity.created(
                URI.create("/api/channel-integrations/connections/" + created.name()))
                .body(created);
    }

    @GetMapping("/api/channel-integrations/connections/{name}")
    public ChannelConnectionView get(@PathVariable String name, HttpServletRequest req) {
        requireAuthorized(req, false);
        return service.get(name);
    }

    @PutMapping("/api/channel-integrations/connections/{name}")
    public ChannelConnectionView update(
            @PathVariable String name,
            @RequestBody ChannelConnectionUpdate update,
            HttpServletRequest req) {
        requireAuthorized(req, true);
        return service.update(name, update);
    }

    @PostMapping("/api/channel-integrations/connections/{name}/enable")
    public ChannelConnectionView enable(@PathVariable String name, HttpServletRequest req) {
        requireAuthorized(req, true);
        return service.enable(name);
    }

    @PostMapping("/api/channel-integrations/connections/{name}/disable")
    public ChannelConnectionView disable(@PathVariable String name, HttpServletRequest req) {
        requireAuthorized(req, true);
        return service.disable(name);
    }

    @PostMapping("/api/channel-integrations/connections/{name}/test")
    public ChannelTestResult test(
            @PathVariable String name,
            @RequestBody ChannelTestRequest request,
            HttpServletRequest req) {
        requireAuthorized(req, true);
        return service.test(name, request);
    }

    @PostMapping("/api/channel-integrations/connections/{name}/deliver")
    public ChannelTestResult deliver(
            @PathVariable String name,
            @RequestBody ChannelTestRequest request,
            HttpServletRequest req) {
        requireAuthorized(req, true);
        return service.deliver(name, request);
    }

    @DeleteMapping("/api/channel-integrations/connections/{name}")
    public ResponseEntity<Void> disconnect(@PathVariable String name, HttpServletRequest req) {
        requireAuthorized(req, true);
        service.disconnect(name);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/channel-integrations/connections/{name}/telegram/pairings")
    public TelegramPairingStartView startTelegramPairing(@PathVariable String name, HttpServletRequest req) {
        requireAuthorized(req, true);
        return service.startTelegramPairing(name);
    }

    @GetMapping("/api/channel-integrations/connections/{name}/telegram/pairings/{pairingId}")
    public TelegramPairingView telegramPairing(
            @PathVariable String name,
            @PathVariable String pairingId,
            HttpServletRequest req) {
        requireAuthorized(req, false);
        return service.telegramPairing(name, pairingId);
    }

    @PostMapping("/api/channel-integrations/connections/{name}/telegram/pairings/{pairingId}/approve")
    public ChannelConnectionView approveTelegramPairing(
            @PathVariable String name,
            @PathVariable String pairingId,
            @RequestBody TelegramPairingApprovalRequest request,
            HttpServletRequest req) {
        requireAuthorized(req, true);
        return service.approveTelegramPairing(name, pairingId, request);
    }

    @DeleteMapping("/api/channel-integrations/connections/{name}/telegram/pairings/{pairingId}")
    public ResponseEntity<Void> cancelTelegramPairing(
            @PathVariable String name,
            @PathVariable String pairingId,
            HttpServletRequest req) {
        requireAuthorized(req, true);
        service.cancelTelegramPairing(name, pairingId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/channel-integrations/connections/{name}/telegram/diagnostics")
    public TelegramDiagnosticsView telegramDiagnostics(@PathVariable String name, HttpServletRequest req) {
        requireAuthorized(req, false);
        return service.telegramDiagnostics(name);
    }

    @GetMapping("/api/channel-integrations/connections/{name}/telegram/webhook")
    public TelegramWebhookInfoView telegramWebhook(@PathVariable String name, HttpServletRequest req) {
        requireAuthorized(req, false);
        return service.telegramWebhookInfo(name);
    }

    @DeleteMapping("/api/channel-integrations/connections/{name}/telegram/webhook")
    public TelegramWebhookInfoView deleteTelegramWebhook(
            @PathVariable String name,
            @RequestParam(defaultValue = "false") boolean dropPendingUpdates,
            HttpServletRequest req) {
        requireAuthorized(req, true);
        return service.deleteTelegramWebhook(name, dropPendingUpdates);
    }

    @GetMapping("/api/kclaw/channels")
    public List<ChannelManager.ChannelStatus> listRunningChannels(HttpServletRequest req) {
        requireAuthorized(req, false);
        return service.runtimeStatuses();
    }

    @GetMapping("/api/kclaw/channels/webhook/whatsapp")
    public ResponseEntity<String> verifyWhatsAppWebhook(
            @RequestParam("hub.mode") String mode,
            @RequestParam("hub.verify_token") String token,
            @RequestParam("hub.challenge") String challenge) {
        String verified = service.verifyWhatsAppWebhook(mode, token, challenge);
        return verified != null
                ? ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body(verified)
                : ResponseEntity.status(HttpStatus.FORBIDDEN).body("Verification failed");
    }

    @PostMapping("/api/kclaw/channels/webhook/whatsapp")
    public ResponseEntity<Void> receiveWhatsAppWebhook(
            @RequestBody byte[] payload,
            @RequestHeader(name = WHATSAPP_SIGNATURE, required = false) String signature)
            throws IOException {
        WebhookDispatchOutcome outcome = service.handleWhatsAppWebhook(payload, signature);
        return switch (outcome) {
            case ACCEPTED -> ResponseEntity.accepted().build();
            case UNAUTHORIZED -> ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
            case NOT_FOUND -> ResponseEntity.notFound().build();
        };
    }

    private void requireAuthorized(HttpServletRequest request, boolean mutation) {
        String suppliedToken = request.getHeader(ChannelControlHeaders.TOKEN_HEADER);
        if (controlToken.matches(suppliedToken)) {
            if (mutation && !"1".equals(request.getHeader(ChannelControlHeaders.REQUEST_HEADER))) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing channel mutation header");
            }
            return;
        }
        // Local Web Harness browser SPA on loopback with explicit same-origin / XHR header
        if (isLoopback(request.getRemoteAddr())) {
            String secFetchSite = request.getHeader("Sec-Fetch-Site");
            String xhr = request.getHeader(ChannelControlHeaders.REQUEST_HEADER);
            if ("same-origin".equalsIgnoreCase(secFetchSite) || "1".equals(xhr)) {
                return;
            }
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                "Channel control requires a valid " + ChannelControlHeaders.TOKEN_HEADER
                        + " header or local Web Harness session.");
    }

    private static boolean isLoopback(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank()) return false;
        try {
            return InetAddress.getByName(remoteAddr).isLoopbackAddress();
        } catch (Exception e) {
            return "127.0.0.1".equals(remoteAddr) || "::1".equals(remoteAddr) || "0:0:0:0:0:0:0:1".equals(remoteAddr);
        }
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> badRequest(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(new ApiError("invalid_channel_request", error.getMessage()));
    }

    @ExceptionHandler(ChannelConnectionNotFoundException.class)
    public ResponseEntity<ApiError> notFound(ChannelConnectionNotFoundException error) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new ApiError("channel_connection_not_found", error.getMessage()));
    }

    @ExceptionHandler(ChannelConnectionConflictException.class)
    public ResponseEntity<ApiError> duplicate(ChannelConnectionConflictException error) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new ApiError("channel_connection_conflict", error.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ApiError> conflict(IllegalStateException error) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new ApiError("channel_state_conflict", error.getMessage()));
    }

    record ApiError(String code, String message) {}
}
