/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.app.services.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarnessIntegrationsWebServiceTest {

    @Test
    void syncConfigListTestPullAndTriggerDelegateToAuthSourceCli() throws Exception {
        AtomicReference<List<String>> lastArgs = new AtomicReference<>();
        HarnessIntegrationsWebService service = new HarnessIntegrationsWebService((args, timeout) -> {
            lastArgs.set(args);
            if (args.contains("list")) {
                return new HarnessIntegrationsWebService.CommandOutcome(0, "[{\"id\":7,\"provider\":\"OBSIDIAN\"}]", "");
            }
            return new HarnessIntegrationsWebService.CommandOutcome(0, "{\"obsidianEnabled\":true}", "");
        });

        ObjectNode cfg = service.getSyncConfig();
        assertEquals(List.of("auth", "source", "sync-config"), lastArgs.get());
        assertTrue(cfg.path("obsidianEnabled").asBoolean());

        service.updateSyncConfig(true, true, false, true, 300000L);
        assertEquals(List.of(
                "auth", "source", "sync-config",
                "--obsidian-enabled", "true",
                "--obsidian-watch", "true",
                "--notion-enabled", "false",
                "--scheduler-enabled", "true",
                "--scheduler-interval-ms", "300000"), lastArgs.get());

        ObjectNode list = service.listSyncConnections(12L);
        assertEquals(List.of("auth", "source", "list", "--fact-sheet-id", "12", "--json"), lastArgs.get());
        assertEquals(1, list.path("items").size());

        service.testSyncConnection(7L);
        assertEquals(List.of("auth", "source", "test", "7", "--json"), lastArgs.get());

        service.pullSyncConnection(7L);
        assertEquals(List.of("auth", "source", "pull", "7", "--json"), lastArgs.get());

        service.triggerSyncConnection(7L);
        assertEquals(List.of("auth", "source", "sync", "7", "--json"), lastArgs.get());

        assertThrows(IllegalArgumentException.class, () -> service.listSyncConnections(0L));
        assertThrows(IllegalArgumentException.class, () -> service.testSyncConnection(-1L));
    }
}
