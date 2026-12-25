/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.services.agent.HarnessEvalsWebService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HarnessEvalsControllerTest {

    @Test
    void delegatesCatalogRunJobsCancelAndReportsToCliBridge() {
        List<List<String>> recorded = new ArrayList<>();
        HarnessEvalsWebService service = new HarnessEvalsWebService((args, timeout) -> {
            recorded.add(List.copyOf(args));
            if (args.contains("suites")) {
                return new HarnessEvalsWebService.CommandOutcome(0,
                        "{\"ok\":true,\"totalSuites\":83,\"evalsAvailable\":true,\"suites\":[]}", "");
            }
            if (args.contains("run")) {
                return new HarnessEvalsWebService.CommandOutcome(0,
                        "{\"ok\":true,\"dryRun\":true,\"jobId\":\"graph-1\",\"commandLine\":\"evals/run.sh graph --mode symbolic\"}", "");
            }
            if (args.contains("jobs")) {
                return new HarnessEvalsWebService.CommandOutcome(0,
                        "{\"ok\":true,\"total\":1,\"running\":1,\"jobs\":[{\"jobId\":\"graph-1\",\"status\":\"running\"}]}", "");
            }
            if (args.contains("status")) {
                return new HarnessEvalsWebService.CommandOutcome(0,
                        "{\"ok\":true,\"job\":{\"jobId\":\"graph-1\",\"status\":\"running\",\"logTail\":\"hello\"}}", "");
            }
            if (args.contains("cancel")) {
                return new HarnessEvalsWebService.CommandOutcome(0,
                        "{\"ok\":true,\"killed\":true,\"job\":{\"jobId\":\"graph-1\",\"status\":\"cancelled\"}}", "");
            }
            if (args.contains("reports")) {
                return new HarnessEvalsWebService.CommandOutcome(0,
                        "{\"ok\":true,\"total\":1,\"reports\":[{\"reportId\":\"rep-1\",\"track\":\"graph\"}]}", "");
            }
            if (args.contains("show")) {
                return new HarnessEvalsWebService.CommandOutcome(0,
                        "{\"ok\":true,\"reportId\":\"rep-1\",\"report\":{\"track\":\"graph\"}}", "");
            }
            return new HarnessEvalsWebService.CommandOutcome(1, "", "unexpected");
        });
        HarnessEvalsController controller = new HarnessEvalsController(service);

        ObjectNode cat = controller.catalog(null, "core", "graph", null);
        assertEquals(83, cat.path("totalSuites").asInt());
        assertTrue(recorded.get(0).containsAll(List.of("eval", "builtin", "suites", "--family", "core", "--query", "graph", "--json")));

        ObjectNode run = controller.startRun(new HarnessEvalsController.RunRequestBody(
                "graph", List.of("no-kb", "symbolic-kb"), 10, null, null,
                "anthropic", null, "oauth", "default", "opus", "low", null,
                "symbolic", null, null, null, null, null, null,
                null, null, null, null, null, "graph-1", null,
                null, null, null, true, false, true, List.of(), null, null));
        assertTrue(run.path("dryRun").asBoolean());
        assertTrue(recorded.get(1).containsAll(List.of("eval", "builtin", "run", "graph", "--arms", "no-kb,symbolic-kb", "--in-process", "--dry-run")));

        assertEquals(1, controller.listJobs(null, "running", null).path("running").asInt());
        assertEquals("hello", controller.getJob("graph-1", null, 50, null).path("job").path("logTail").asText());
        assertTrue(controller.cancelJob("graph-1", null, null).path("killed").asBoolean());
        assertEquals(1, controller.listReports(null, "core", null, 20, null).path("total").asInt());
        assertEquals("rep-1", controller.getReport("rep-1", null, null).path("reportId").asText());
    }

    @Test
    void rejectsInvalidJobIdsAndMissingSuite() {
        HarnessEvalsWebService service = new HarnessEvalsWebService((args, timeout) ->
                new HarnessEvalsWebService.CommandOutcome(0, "{\"ok\":true}", ""));
        HarnessEvalsController controller = new HarnessEvalsController(service);

        assertThrows(ResponseStatusException.class, () -> controller.getJob("../escape", null, 50, null));
        assertThrows(ResponseStatusException.class, () -> controller.startRun(null));
        assertThrows(ResponseStatusException.class, () -> controller.listJobs(null, "bogus", null));
    }

    @Test
    void listsSelectableLocalAndRemoteModelsWithTcoPresets() {
        HarnessEvalsWebService service = new HarnessEvalsWebService((args, timeout) -> {
            if (args.contains("status")) {
                return new HarnessEvalsWebService.CommandOutcome(0,
                        "{\"servers\":[{\"modelId\":\"qwen2.5-7b-local\",\"running\":true,\"port\":8080,\"kvCacheQuantFormat\":\"FP8_E4M3\"}]}", "");
            }
            if (args.contains("list")) {
                return new HarnessEvalsWebService.CommandOutcome(0,
                        "{\"models\":[{\"id\":\"qwen2.5-7b-local\"},{\"id\":\"llama3-8b-local\"}]}", "");
            }
            return new HarnessEvalsWebService.CommandOutcome(1, "", "unexpected");
        });
        HarnessEvalsController controller = new HarnessEvalsController(service);

        ObjectNode models = controller.models();
        assertTrue(models.path("ok").asBoolean());
        assertEquals(2, models.path("localModels").size());
        assertEquals("http://127.0.0.1:8080/v1", models.path("localModels").get(0).path("apiBase").asText());
        assertTrue(models.path("remoteModels").size() >= 5);
        assertTrue(models.path("tcoPresets").size() >= 5);
    }
}
