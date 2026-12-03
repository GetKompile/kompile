/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.util.List;

/**
 * Kompile's own loop on Google Code Assist, run on the Gemini vendor's stored Google login
 * ({@code kompile auth login gemini}): the subscription a personal Google account has
 * (Google AI Pro/Ultra, or the free tier) without going through agy. OAuth only — a Gemini
 * API key belongs to the Gemini API route. It is the Gemini vendor's
 * {@link SetupWizard.AuthMethod#OAUTH_KOMPILE} method, beside agy's OAuth and the API key.
 */
public final class GeminiCodeAssistChatProvider extends StaticChatProvider {
    public GeminiCodeAssistChatProvider() {
        super(ChatConfig.GEMINI_CODE_ASSIST, "Google Gemini Code Assist (Kompile's loop on your Google login)",
                CodeAssistClient.ENDPOINT, null);
    }

    /** A Gemini route: chosen as Gemini's "Kompile's loop" login method, not a vendor of its own. */
    @Override
    public String vendorId() {
        return "gemini";
    }

    @Override
    public boolean supportsApiKey() {
        return false;
    }

    @Override
    public boolean modelDiscoveryRequiresBaseUrl() {
        return false;
    }

    /** The models the login has quota for ({@code retrieveUserQuota}), never a built-in list. */
    @Override
    public ModelDiscovery.Strategy modelDiscoveryStrategy() {
        return context -> {
            List<String> endpoints = List.of(CodeAssistClient.url("retrieveUserQuota", false));
            if (context.auth() == null || context.auth().token() == null) {
                return ModelDiscovery.Result.failure(ModelDiscovery.Status.AUTH_REQUIRED,
                        "Google Code Assist needs a stored Google login: run `kompile auth login gemini`.", endpoints);
            }
            try {
                HttpClient http = context.httpClient();
                List<String> ids = new CodeAssistClient(new ObjectMapper(), http)
                        .models(context.auth().token(), context.auth().credentialName());
                return ModelDiscovery.Result.success(CodeAssistClient.discoveryRows(ids), endpoints);
            } catch (CodeAssistClient.CodeAssistHttpException refused) {
                ModelDiscovery.Status status = refused.status == 401 ? ModelDiscovery.Status.AUTH_REQUIRED
                        : refused.status == 403 ? ModelDiscovery.Status.FORBIDDEN
                        : refused.status == 429 ? ModelDiscovery.Status.RATE_LIMITED
                        : ModelDiscovery.Status.UNAVAILABLE;
                return ModelDiscovery.Result.failure(status, refused.getMessage(), endpoints);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return ModelDiscovery.Result.failure(ModelDiscovery.Status.TIMEOUT, "Interrupted", endpoints);
            } catch (Exception failed) {
                return ModelDiscovery.Result.failure(ModelDiscovery.Status.UNAVAILABLE,
                        "Google Code Assist model list failed: " + failed.getMessage(), endpoints);
            }
        };
    }
}
