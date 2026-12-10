/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.facts.domain.FactSheet;
import ai.kompile.app.facts.service.FactSheetService;
import ai.kompile.crawl.graph.simulation.SimulationRunService;
import ai.kompile.crawl.graph.simulation.SimulationRunService.RunSnapshot;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GraphSimulatorControllerTest {

    @Test
    void promoteClearsSimulatorMarkerAndKeepsFactSheet() {
        SimulationRunService sim = mock(SimulationRunService.class);
        FactSheetService factSheets = mock(FactSheetService.class);
        FactSheet sandbox = new FactSheet();
        sandbox.setId(42L);
        sandbox.setName("Sim: rule-world #42");
        sandbox.setDescription(GraphSimulatorController.SIM_SHEET_MARKER + " | scenario=rule-world seed=42");
        sandbox.setColor("#7c4dff");
        sandbox.setIcon("science");

        when(sim.factSheetIdOf("sim-123")).thenReturn(42L);
        when(factSheets.getSheetById(42L)).thenReturn(Optional.of(sandbox));

        GraphSimulatorController controller = new GraphSimulatorController(sim, factSheets);
        ResponseEntity<Map<String, Object>> res = controller.promote("sim-123");

        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertEquals(42L, res.getBody().get("factSheetId"));
        verify(factSheets).updateSheet(eq(42L), eq("Sim: rule-world #42"),
                argThat(desc -> desc != null && !desc.contains(GraphSimulatorController.SIM_SHEET_MARKER)),
                eq("#7c4dff"), eq("science"));
        verify(sim).dispose("sim-123");
    }

    @Test
    void disposeRefusesNonSandboxFactSheet() {
        SimulationRunService sim = mock(SimulationRunService.class);
        FactSheetService factSheets = mock(FactSheetService.class);
        FactSheet realSheet = new FactSheet();
        realSheet.setId(7L);
        realSheet.setName("Production");
        realSheet.setDescription("User fact sheet");

        when(sim.factSheetIdOf("sim-real")).thenReturn(7L);
        when(factSheets.getSheetById(7L)).thenReturn(Optional.of(realSheet));

        GraphSimulatorController controller = new GraphSimulatorController(sim, factSheets);
        ResponseEntity<?> res = controller.dispose("sim-real");

        assertEquals(HttpStatus.CONFLICT, res.getStatusCode());
        verify(factSheets, never()).deleteSheet(anyLong());
        verify(sim, never()).dispose(anyString());
    }

    @Test
    void startForkRunCreatesSandboxAndDelegatesToStartForkRun() {
        SimulationRunService sim = mock(SimulationRunService.class);
        FactSheetService factSheets = mock(FactSheetService.class);

        FactSheet source = new FactSheet();
        source.setId(5L);
        source.setName("Customer Graph");

        FactSheet sandbox = new FactSheet();
        sandbox.setId(55L);
        sandbox.setName("Sim Fork: Customer Graph");

        RunSnapshot snap = new RunSnapshot("sim-fork", 55L, SimulationRunService.SCENARIO_FORK,
                "Fork: Customer Graph", 42L, "HYDRATING", "ALL", false, 0, 1, 0, 0, 0,
                Set.of(), false, Map.of(), List.of(), null, List.of(), List.of(), null, 1L, 5L);

        when(factSheets.getSheetById(5L)).thenReturn(Optional.of(source));
        when(factSheets.createSheet(anyString(), anyString(), anyString(), anyString())).thenReturn(sandbox);
        when(sim.startForkRun(eq(55L), eq(5L), eq("Customer Graph"), any())).thenReturn(snap);

        GraphSimulatorController controller = new GraphSimulatorController(sim, factSheets);
        ResponseEntity<?> res = controller.start(new GraphSimulatorController.StartRunRequest(
                null, 5L, 42L, Map.of("ticks", 1), "ALL", 0, Set.of(), 0.4, false, null));

        assertEquals(HttpStatus.CREATED, res.getStatusCode());
        assertEquals(snap, res.getBody());
    }

    @Test
    void scoreAndEventsEndpointsWireToSimulationRunService() {
        SimulationRunService sim = mock(SimulationRunService.class);
        FactSheetService factSheets = mock(FactSheetService.class);
        when(sim.getScore("sim-1")).thenReturn(Map.of("scored", true, "macroF1", 0.85));
        when(sim.subscribe(eq("sim-1"), any())).thenReturn(() -> { });

        GraphSimulatorController controller = new GraphSimulatorController(sim, factSheets);
        ResponseEntity<Map<String, Object>> score = controller.score("sim-1");
        assertEquals(HttpStatus.OK, score.getStatusCode());
        assertEquals(0.85, score.getBody().get("macroF1"));

        SseEmitter emitter = controller.events("sim-1");
        assertNotNull(emitter);
    }
}
