/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.crawl;

import ai.kompile.cli.main.chat.agent.AgentRunController;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CrawlRunStoreTest {
    @Test
    void persistsAndReloadsLatestControllerCheckpoint() throws Exception {
        String runId = "test-" + UUID.randomUUID();
        CrawlRunStore store = new CrawlRunStore(runId, new ObjectMapper());
        AgentRunController controller = new AgentRunController(
                AgentRunController.Mode.SUPERVISED);

        try {
            store.open(controller, "http://localhost:8080", "coder");
            controller.beforeStep(1);
            controller.afterStep();
            store.checkpoint(controller, "after_step");
            store.event("tool_completed", "crawl_control");

            AgentRunController.Snapshot snapshot = store.latestCheckpoint();
            assertEquals(AgentRunController.State.RUNNING, snapshot.state());
            assertEquals(1, snapshot.completedSteps());
            assertTrue(store.readEvents().stream().anyMatch(line -> line.contains("tool_completed")));
        } finally {
            Files.deleteIfExists(store.eventsFile());
            Files.deleteIfExists(store.runDirectory());
        }
    }

    @Test
    void controlsSurviveATruncatedRequestFileAndALineADeadWriterLeftUnfinished(@TempDir Path runRoot) throws Exception {
        System.setProperty("kompile.crawl.runRoot", runRoot.toString());
        CrawlRunStore store = new CrawlRunStore("run-controls", new ObjectMapper());
        AgentRunController controller = new AgentRunController(AgentRunController.Mode.AUTO);
        try {
            store.open(controller, "https://user:s3cret@crawl.example:8443/api", "crawl-worker");
            Path control = store.runDirectory().resolve("control.jsonl");
            store.requestControl("pause", "web");
            store.requestControl("resume", "web");
            store.applyRequestedControls(controller);
            assertEquals(AgentRunController.State.RUNNING, controller.state());

            // Replaced by a shorter file: its requests are read from its start, not past the old offset.
            Files.writeString(control, "");
            store.requestControl("pause", "web");
            store.applyRequestedControls(controller);
            assertEquals(AgentRunController.State.PAUSED, controller.state());

            // A writer died mid-line; the next request still applies.
            Files.writeString(control, "{\"op\":\"st", StandardOpenOption.APPEND);
            store.requestControl("resume", "web");
            store.applyRequestedControls(controller);
            assertEquals(AgentRunController.State.RUNNING, controller.state());

            String ledger = String.join("\n", store.readEvents());
            assertFalse(ledger.contains("s3cret"), "credentials in a crawl URL never reach the readable ledger");
            assertTrue(ledger.contains("https://crawl.example:8443/api"), ledger);
            assertTrue(ledger.contains("\"pid\":\"" + ProcessHandle.current().pid() + "\""), ledger);
        } finally {
            store.close();
            System.clearProperty("kompile.crawl.runRoot");
        }
    }
}
