/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.oauth.OAuthClientSettings;
import ai.kompile.cli.main.auth.source.ErpConnectionCredentials;
import ai.kompile.cli.main.auth.source.ObsidianVaultRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IntegrationsToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private IntegrationsTool newTool() throws IOException {
        CredentialStore store = new CredentialStore(tempDir.resolve("auth.json"));
        OAuthClientSettings clients = new OAuthClientSettings(tempDir.resolve("oauth-clients.json"));
        ObsidianVaultRegistry vaults = new ObsidianVaultRegistry(tempDir.resolve("obsidian-vaults.json"), store);
        return new IntegrationsTool(store, clients, vaults, () -> {
            throw new IOException("crawl manager offline");
        });
    }

    @Test
    void statusReportsReadinessWithoutSecrets() throws Exception {
        CredentialStore store = new CredentialStore(tempDir.resolve("auth.json"));
        OAuthClientSettings clients = new OAuthClientSettings(tempDir.resolve("oauth-clients.json"));
        ObsidianVaultRegistry vaults = new ObsidianVaultRegistry(tempDir.resolve("obsidian-vaults.json"), store);
        clients.put("slack", new OAuthClientSettings.ClientCredentials("slack-cid-1", "slack-csec-999", null));
        store.putApiKey("discord", "main-bot", "discord-secret-abc", true);
        ErpConnectionCredentials.save(store, "ODATA", "sap-prod", "https://erp.example.com/odata", "", "svc", "erp-secret-xyz", 0L);
        vaults.save("work", tempDir.toString(), "https://127.0.0.1:27124", "obs-secret-111", true, true, 15);

        IntegrationsTool tool = new IntegrationsTool(store, clients, vaults, () -> {
            throw new IOException("offline");
        });

        ToolResult result = tool.execute(MAPPER.readTree("{\"action\":\"status\"}"), null);
        assertFalse(result.isError());
        String output = result.getOutput();
        assertFalse(output.contains("slack-csec-999"));
        assertFalse(output.contains("discord-secret-abc"));
        assertFalse(output.contains("erp-secret-xyz"));
        assertFalse(output.contains("obs-secret-111"));

        JsonNode parsed = MAPPER.readTree(output);
        assertEquals(6, parsed.path("oauthIntegrations").size());
        assertEquals(3, parsed.path("tokenIntegrations").size());
        assertEquals("github", parsed.path("tokenIntegrations").get(2).path("provider").asText());
        assertFalse(parsed.path("tokenIntegrations").get(2).path("connected").asBoolean());
        assertEquals(1, parsed.path("obsidianVaults").size());
        assertEquals(1, parsed.path("erpConnections").size());
        assertFalse(parsed.path("noteSyncServer").path("reachable").asBoolean());
    }

    @Test
    void oauthGuideReturnsRedirectUriAndSetupHint() throws Exception {
        IntegrationsTool tool = newTool();
        ToolResult result = tool.execute(MAPPER.readTree("{\"action\":\"oauth_guide\",\"provider\":\"notion\"}"), null);
        assertFalse(result.isError());
        JsonNode json = MAPPER.readTree(result.getOutput());
        assertEquals("http://127.0.0.1:1456/oauth/callback", json.path("redirectUri").asText());
        assertTrue(json.path("requiresClientSecret").asBoolean());
        assertTrue(json.path("replCommands").asText().contains("/integrations login notion"));
    }

    @Test
    void obsidianConfigureRejectsRestApiTokenViaMcpAndSupportsRoundTrip() throws Exception {
        IntegrationsTool tool = newTool();
        assertThrows(ToolExecutionException.class, () -> tool.execute(MAPPER.readTree(
                "{\"action\":\"obsidian_configure\",\"name\":\"v1\",\"vaultPath\":\"/tmp/v\",\"restApiToken\":\"secret\"}"), null));

        ToolResult saved = tool.execute(MAPPER.readTree(
                "{\"action\":\"obsidian_configure\",\"name\":\"v1\",\"vaultPath\":\""
                        + tempDir.toString().replace("\\", "\\\\") + "\",\"enabled\":true,\"autoWatch\":true,\"syncIntervalMinutes\":20}"), null);
        assertFalse(saved.isError());

        ToolResult listed = tool.execute(MAPPER.readTree("{\"action\":\"obsidian_list\"}"), null);
        JsonNode listJson = MAPPER.readTree(listed.getOutput());
        assertEquals(1, listJson.path("obsidianVaults").size());
        assertEquals("v1", listJson.path("obsidianVaults").get(0).path("name").asText());

        assertThrows(ToolExecutionException.class, () -> tool.execute(MAPPER.readTree(
                "{\"action\":\"obsidian_remove\",\"name\":\"v1\",\"confirmed\":false}"), null));

        ToolResult removed = tool.execute(MAPPER.readTree(
                "{\"action\":\"obsidian_remove\",\"name\":\"v1\",\"confirmed\":true}"), null);
        assertTrue(MAPPER.readTree(removed.getOutput()).path("removed").asBoolean());
    }

    @Test
    void parseCommandHandlesReadOnlyMutationsAndInteractiveAuth() {
        IntegrationsTool.Command status = IntegrationsTool.parseCommand("");
        assertTrue(status.runs());
        assertFalse(status.changes());
        assertEquals("status", status.params().path("action").asText());

        IntegrationsTool.Command login = IntegrationsTool.parseCommand("login reddit");
        assertTrue(login.interactiveAuth());
        assertEquals("login", login.interactiveAction());
        assertEquals("reddit", login.interactiveTarget());

        IntegrationsTool.Command obsidianSet = IntegrationsTool.parseCommand("obsidian set work path=/notes/work watch=true interval=10");
        assertTrue(obsidianSet.runs());
        assertTrue(obsidianSet.changes());
        assertEquals("obsidian_configure", obsidianSet.params().path("action").asText());
        assertEquals("/notes/work", obsidianSet.params().path("vaultPath").asText());

        IntegrationsTool.Command syncUpdate = IntegrationsTool.parseCommand("sync-config obsidian=true watch=true");
        assertTrue(syncUpdate.runs());
        assertTrue(syncUpdate.changes());
        assertTrue(syncUpdate.params().path("obsidianEnabled").asBoolean());
        assertTrue(syncUpdate.params().path("obsidianFileWatchEnabled").asBoolean());
    }
}
