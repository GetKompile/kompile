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
import java.util.List;

/**
 * Slim web-harness REST API for running and inspecting Kompile's built-in pure-Java
 * benchmark evaluations ({@code evals/run.sh} / {@code BenchmarkCli}).
 */
@RestController
@RequestMapping("/api/agents/chat/evals")
public class HarnessEvalsController {

    private final HarnessEvalsWebService evals;

    public HarnessEvalsController(HarnessEvalsWebService evals) {
        this.evals = evals;
    }

    @GetMapping("/catalog")
    public ObjectNode catalog(
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(required = false) String family,
            @RequestParam(required = false) String query,
            @RequestParam(required = false) String evalsDir) {
        return run(() -> evals.catalog(workingDirectory, family, query, evalsDir));
    }

    @GetMapping("/models")
    public ObjectNode models() {
        return evals.listSelectableModels();
    }

    @GetMapping("/jobs")
    public ObjectNode listJobs(
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(required = false, defaultValue = "all") String status,
            @RequestParam(required = false) String evalsDir) {
        return run(() -> evals.listJobs(workingDirectory, status, evalsDir));
    }

    @GetMapping("/jobs/{jobId}")
    public ObjectNode getJob(
            @PathVariable String jobId,
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(required = false) Integer tail,
            @RequestParam(required = false) String evalsDir) {
        return run(() -> evals.getJob(jobId, workingDirectory, tail, evalsDir));
    }

    @PostMapping("/run")
    public ObjectNode startRun(@RequestBody RunRequestBody body) {
        if (body == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        HarnessEvalsWebService.StartRunRequest req = new HarnessEvalsWebService.StartRunRequest(
                body.suite(),
                body.arms(),
                body.limit(),
                body.topK(),
                body.concurrency(),
                body.provider(),
                body.runner(),
                body.auth(),
                body.credential(),
                body.model(),
                body.effort(),
                body.apiBase(),
                body.mode(),
                body.ragbenchDomain(),
                body.crawlCorpus(),
                body.crawlProvider(),
                body.crawlAuth(),
                body.crawlCredential(),
                body.crawlModel(),
                body.projectDir(),
                body.reuseProject(),
                body.dataset(),
                body.datasetDir(),
                body.runsDir(),
                body.jobName(),
                body.baseline(),
                body.judgeModel(),
                body.observerModel(),
                body.observerConcurrency(),
                body.inProcess(),
                body.resume(),
                body.dryRun(),
                body.extraArgs(),
                body.workingDirectory(),
                body.evalsDir()
        );
        return run(() -> evals.startRun(req));
    }

    @PostMapping("/jobs/{jobId}/cancel")
    public ObjectNode cancelJob(
            @PathVariable String jobId,
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(required = false) String evalsDir) {
        return run(() -> evals.cancelJob(jobId, workingDirectory, evalsDir));
    }

    @GetMapping("/reports")
    public ObjectNode listReports(
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(required = false) String family,
            @RequestParam(required = false) String query,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String evalsDir) {
        return run(() -> evals.listReports(workingDirectory, family, query, limit, evalsDir));
    }

    @GetMapping("/reports/{reportId}")
    public ObjectNode getReport(
            @PathVariable String reportId,
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(required = false) String evalsDir) {
        return run(() -> evals.getReport(reportId, workingDirectory, evalsDir));
    }

    public record RunRequestBody(
            String suite,
            List<String> arms,
            Integer limit,
            Integer topK,
            Integer concurrency,
            String provider,
            String runner,
            String auth,
            String credential,
            String model,
            String effort,
            String apiBase,
            String mode,
            String ragbenchDomain,
            Boolean crawlCorpus,
            String crawlProvider,
            String crawlAuth,
            String crawlCredential,
            String crawlModel,
            String projectDir,
            String reuseProject,
            String dataset,
            String datasetDir,
            String runsDir,
            String jobName,
            String baseline,
            String judgeModel,
            String observerModel,
            Integer observerConcurrency,
            Boolean inProcess,
            Boolean resume,
            Boolean dryRun,
            List<String> extraArgs,
            String workingDirectory,
            String evalsDir) { }

    @FunctionalInterface
    private interface Action {
        ObjectNode execute() throws IOException;
    }

    private static ObjectNode run(Action action) {
        try {
            return action.execute();
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage(), e);
        }
    }
}
