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

import ai.kompile.app.services.agent.HarnessModelWorkflowsWebService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;

/**
 * Slim web-harness REST &amp; SSE API for local model workflows (fine-tuning/SFT/PEFT,
 * abliteration, RL/preference alignment, distillation, PEFT create/merge, graph
 * optimization/quantization, continued pretraining, evaluation) and local model catalog
 * registration.
 */
@RestController
@RequestMapping("/api/agents/chat/models")
public class HarnessModelWorkflowsController {

    private final HarnessModelWorkflowsWebService service;

    public HarnessModelWorkflowsController(HarnessModelWorkflowsWebService service) {
        this.service = service;
    }

    @GetMapping("/workflows/catalog")
    public ObjectNode catalog() {
        return invoke(service::catalog);
    }

    @GetMapping("/workflows/jobs")
    public ObjectNode listJobs(@RequestParam(required = false, defaultValue = "all") String status) {
        return invoke(() -> service.listJobs(status));
    }

    @GetMapping("/workflows/jobs/{jobId}")
    public ObjectNode getJob(
            @PathVariable("jobId") String jobId,
            @RequestParam(required = false, defaultValue = "100") Integer tail) {
        return invoke(() -> service.getJob(jobId, tail));
    }

    @GetMapping(value = "/workflows/jobs/{jobId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamJob(@PathVariable("jobId") String jobId) {
        try {
            return service.streamJob(jobId);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
    }

    @PostMapping("/workflows/run")
    public ObjectNode startWorkflow(@RequestBody HarnessModelWorkflowsWebService.StartWorkflowRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> service.startWorkflow(request));
    }

    @PostMapping("/workflows/jobs/{jobId}/cancel")
    public ObjectNode cancelJob(@PathVariable("jobId") String jobId) {
        return invoke(() -> service.cancelJob(jobId));
    }

    @GetMapping("/datasets")
    public ObjectNode listDatasets() {
        return invoke(service::listDatasets);
    }

    @PostMapping("/datasets/inspect")
    public ObjectNode inspectDataset(@RequestBody HarnessModelWorkflowsWebService.InspectDatasetRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> service.inspectDataset(request));
    }

    @PostMapping("/datasets/curate")
    public ObjectNode curateDataset(@RequestBody HarnessModelWorkflowsWebService.CurateDatasetRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> service.curateDataset(request));
    }

    @PostMapping("/workflows/pipeline")
    public ObjectNode startPipeline(@RequestBody com.fasterxml.jackson.databind.JsonNode pipelineSpec) {
        if (pipelineSpec == null || !pipelineSpec.isObject()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Pipeline spec is required");
        }
        return invoke(() -> service.startPipeline(pipelineSpec));
    }

    @GetMapping("/workflows/compare")
    public ObjectNode compareJobs(@RequestParam("jobIds") String jobIds) {
        java.util.List<String> ids = new java.util.ArrayList<>();
        if (jobIds != null) {
            for (String p : jobIds.split(",")) {
                if (!p.isBlank()) ids.add(p.trim());
            }
        }
        return invoke(() -> service.compareJobs(ids));
    }

    @GetMapping("/environments")
    public ObjectNode listEnvironments() {
        return invoke(service::listEnvironments);
    }

    @PostMapping("/environments")
    public ObjectNode saveEnvironment(@RequestBody com.fasterxml.jackson.databind.JsonNode spec) {
        if (spec == null || !spec.isObject()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Environment spec is required");
        }
        return invoke(() -> service.saveEnvironment(spec));
    }

    @DeleteMapping("/environments/{envId}")
    public ObjectNode deleteEnvironment(@PathVariable("envId") String envId) {
        return invoke(() -> service.deleteEnvironment(envId));
    }

    @PostMapping("/environments/test")
    public ObjectNode testEnvironment(@RequestBody com.fasterxml.jackson.databind.JsonNode req) {
        if (req == null || !req.isObject()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Test request is required");
        }
        return invoke(() -> service.testEnvironment(req));
    }

    @GetMapping("/workflows/jobs/{jobId}/trajectories")
    public ObjectNode getJobTrajectories(@PathVariable("jobId") String jobId) {
        return invoke(() -> service.getJobTrajectories(jobId));
    }

    @PostMapping("/catalog/register")
    public ObjectNode registerModel(@RequestBody HarnessModelWorkflowsWebService.RegisterModelRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> service.registerModel(request));
    }

    @FunctionalInterface
    private interface Action {
        ObjectNode run() throws IOException;
    }

    private static ObjectNode invoke(Action action) {
        try {
            return action.run();
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage(), e);
        }
    }
}
