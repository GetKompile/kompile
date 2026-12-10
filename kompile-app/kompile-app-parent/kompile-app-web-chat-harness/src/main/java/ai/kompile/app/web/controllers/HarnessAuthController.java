/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.services.agent.HarnessAuthWebService;
import ai.kompile.app.services.agent.KompileCliHarnessClient;
import ai.kompile.cli.common.ProductChatPolicy;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.NoSuchElementException;

/**
 * Browser-facing REST controller for CLI-backed provider authentication
 * ({@code kompile auth}). All credential storage and OAuth/native CLI login flows remain
 * owned by {@code kompile-cli-main}.
 */
@RestController
@RequestMapping("/api/agents/chat/auth")
public class HarnessAuthController {

    public record ApiKeyRequest(String provider, String credentialName, String apiKey, Boolean activate) { }
    public record SwitchRequest(String provider, String credentialName) { }
    public record LogoutRequest(String provider, String credentialName) { }
    public record ClientRegistrationRequest(String provider, String clientId, String clientSecret, String tenantId) { }
    public record ProviderRequest(String provider) { }
    public record ErpConnectionRequest(
            String sourceType,
            String name,
            String serviceRoot,
            String tenant,
            String username,
            String secret,
            Long expiresAt) { }
    public record ErpRemoveRequest(String sourceType, String name) { }
    public record ObsidianVaultRequest(
            String name,
            String vaultPath,
            String restApiUrl,
            String restApiToken,
            Boolean enabled,
            Boolean autoWatch,
            Integer syncIntervalMinutes) { }
    public record ObsidianRemoveRequest(String name) { }
    public record HarnessInstallRequest(String harness, Boolean force) { }
    public record HarnessActionRequest(String harness) { }
    public record VendorPathsRequest(String vendor, String dataDir, String binaryPath, Boolean reset) { }
    public record LoginStartRequest(
            String provider,
            String method,
            String credentialName,
            Boolean manual,
            String enterpriseDomain,
            String gateway,
            String scopes) { }
    public record LoginReplyRequest(String promptId, String value) { }
    public record TestIntegrationRequest(String sourceType, String locator, Integer maxDocuments) { }

    private final HarnessAuthWebService service;
    @Autowired(required = false) private KompileCliHarnessClient harnessClient;
    @Autowired(required = false) private ChatWorkspaceController workspaceController;

    public HarnessAuthController(HarnessAuthWebService service) {
        this.service = service;
    }

    private void invalidateDownstreamCaches() {
        if (harnessClient != null) {
            harnessClient.invalidateAllCaches();
        }
        if (workspaceController != null) {
            workspaceController.invalidateNativeFolderCache();
        }
    }

    @GetMapping("/status")
    public ObjectNode status(@RequestParam(name = "refresh", defaultValue = "false") boolean refresh) {
        return invoke(() -> service.status(refresh));
    }

    @PostMapping("/api-key")
    public ObjectNode saveApiKey(@RequestBody ApiKeyRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> {
            ObjectNode out = service.saveApiKey(
                    request.provider(),
                    request.credentialName(),
                    request.apiKey(),
                    request.activate() == null || request.activate());
            invalidateDownstreamCaches();
            return out;
        });
    }

    @PostMapping("/switch")
    public ObjectNode switchCredential(@RequestBody SwitchRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> {
            ObjectNode out = service.switchCredential(request.provider(), request.credentialName());
            invalidateDownstreamCaches();
            return out;
        });
    }

    @PostMapping("/logout")
    public ObjectNode logout(@RequestBody LogoutRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> {
            ObjectNode out = service.logout(request.provider(), request.credentialName());
            invalidateDownstreamCaches();
            return out;
        });
    }

    @PostMapping("/client")
    public ObjectNode saveClientRegistration(@RequestBody ClientRegistrationRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> {
            ObjectNode out = service.saveClientRegistration(
                    request.provider(), request.clientId(), request.clientSecret(), request.tenantId());
            invalidateDownstreamCaches();
            return out;
        });
    }

    @PostMapping("/client/remove")
    public ObjectNode removeClientRegistration(@RequestBody ProviderRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> {
            ObjectNode out = service.removeClientRegistration(request.provider());
            invalidateDownstreamCaches();
            return out;
        });
    }

    @PostMapping("/erp")
    public ObjectNode saveErpConnection(@RequestBody ErpConnectionRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> service.saveErpConnection(
                request.sourceType(),
                request.name(),
                request.serviceRoot(),
                request.tenant(),
                request.username(),
                request.secret(),
                request.expiresAt()));
    }

    @PostMapping("/erp/remove")
    public ObjectNode removeErpConnection(@RequestBody ErpRemoveRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> service.removeErpConnection(request.sourceType(), request.name()));
    }

    @PostMapping("/obsidian")
    public ObjectNode saveObsidianVault(@RequestBody ObsidianVaultRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> service.saveObsidianVault(
                request.name(),
                request.vaultPath(),
                request.restApiUrl(),
                request.restApiToken(),
                request.enabled(),
                request.autoWatch(),
                request.syncIntervalMinutes()));
    }

    @PostMapping("/obsidian/remove")
    public ObjectNode removeObsidianVault(@RequestBody ObsidianRemoveRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> service.removeObsidianVault(request.name()));
    }

    @PostMapping("/harnesses/install")
    public ObjectNode installHarness(@RequestBody HarnessInstallRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> {
            ObjectNode out = service.installHarness(
                    request.harness(),
                    Boolean.TRUE.equals(request.force()));
            invalidateDownstreamCaches();
            return out;
        });
    }

    @PostMapping("/harnesses/update")
    public ObjectNode updateHarness(@RequestBody HarnessActionRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> {
            ObjectNode out = service.updateHarness(request.harness());
            invalidateDownstreamCaches();
            return out;
        });
    }

    @PostMapping("/harnesses/uninstall")
    public ObjectNode uninstallHarness(@RequestBody HarnessActionRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> {
            ObjectNode out = service.uninstallHarness(request.harness());
            invalidateDownstreamCaches();
            return out;
        });
    }

    @PostMapping("/harnesses/paths")
    public ObjectNode saveVendorPaths(@RequestBody VendorPathsRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> {
            ObjectNode out = service.saveVendorPaths(
                    request.vendor(),
                    request.dataDir(),
                    request.binaryPath(),
                    Boolean.TRUE.equals(request.reset()));
            invalidateDownstreamCaches();
            return out;
        });
    }

    @PostMapping("/login/start")
    public ObjectNode startLogin(@RequestBody LoginStartRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> service.startLogin(
                request.provider(),
                request.method(),
                request.credentialName(),
                request.manual(),
                request.enterpriseDomain(),
                request.gateway(),
                request.scopes()));
    }

    @PostMapping("/test-integration")
    public ObjectNode testIntegration(@RequestBody TestIntegrationRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> service.testIntegration(
                request.sourceType(),
                request.locator(),
                request.maxDocuments()));
    }

    @GetMapping("/login/{flowId}")
    public ObjectNode pollLogin(@PathVariable String flowId) {
        return invoke(() -> {
            ObjectNode out = service.pollLogin(flowId);
            if (out != null && out.path("done").asBoolean(false) && out.path("ok").asBoolean(false)) {
                invalidateDownstreamCaches();
            }
            return out;
        });
    }

    @PostMapping("/login/{flowId}/reply")
    public ObjectNode replyLogin(@PathVariable String flowId, @RequestBody LoginReplyRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Reply body is required");
        }
        return invoke(() -> service.replyLogin(flowId, request.promptId(), request.value()));
    }

    @PostMapping("/login/{flowId}/cancel")
    public ObjectNode cancelLogin(@PathVariable String flowId) {
        return invoke(() -> service.cancelLogin(flowId));
    }

    @GetMapping("/browse")
    public ChatWorkspaceController.DirectoryBrowse browse(
            @RequestParam(required = false) String path,
            @RequestParam(required = false, defaultValue = "true") boolean includeHidden) {
        if (ProductChatPolicy.configuredPath().isPresent()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Host directory browsing is disabled in product chat mode");
        }
        return ChatWorkspaceController.browseDirectory(path, includeHidden);
    }

    @FunctionalInterface
    private interface Action {
        ObjectNode run() throws IOException;
    }

    private static ObjectNode invoke(Action action) {
        try {
            return action.run();
        } catch (NoSuchElementException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, missing.getMessage(), missing);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        } catch (IllegalStateException busy) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, busy.getMessage(), busy);
        } catch (IOException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, unavailable.getMessage(), unavailable);
        }
    }
}
