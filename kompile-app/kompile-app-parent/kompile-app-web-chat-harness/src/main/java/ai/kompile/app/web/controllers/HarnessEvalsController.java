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

    @GetMapping("/categories")
    public ObjectNode categories(
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(required = false, defaultValue = "all") String peer) {
        return run(() -> evals.categories(workingDirectory, peer));
    }

    @GetMapping("/tracker")
    public ObjectNode tracker(
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(required = false, defaultValue = "all") String peer,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String family,
            @RequestParam(required = false) String suite,
            @RequestParam(required = false) String model,
            @RequestParam(required = false) String provider,
            @RequestParam(required = false) String source,
            @RequestParam(required = false) String query,
            @RequestParam(required = false) Double minScore,
            @RequestParam(required = false, defaultValue = "recent") String sortBy,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer offset) {
        return run(() -> evals.tracker(workingDirectory, peer, category, family, suite, model,
                provider, source, query, minScore, sortBy, limit, offset));
    }

    @PostMapping("/tracker")
    public ObjectNode recordEval(@RequestBody RecordEvalBody body) {
        if (body == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return run(() -> evals.recordEval(new HarnessEvalsWebService.RecordEvalRequest(
                body.category(), body.model(), body.score(), body.provider(), body.suite(),
                body.family(), body.arm(), body.metric(), body.passedCases(), body.totalCases(),
                body.errorCount(), body.latencyP50Ms(), body.tokensPerSec(), body.costPer1MTokensUsd(),
                body.localModel(), body.reportId(), body.tags(), body.workingDirectory())));
    }

    @GetMapping("/leaderboard")
    public ObjectNode leaderboard(
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(required = false) String category,
            @RequestParam(required = false, defaultValue = "all") String peer,
            @RequestParam(required = false) Integer limit) {
        return run(() -> evals.leaderboard(workingDirectory, category, peer, limit));
    }

    @GetMapping("/peers/resources")
    public ObjectNode peerResources(
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(required = false, defaultValue = "all") String peer) {
        return run(() -> evals.peerResources(workingDirectory, peer));
    }

    @GetMapping("/peers/{peer}/reports/{reportId}")
    public ObjectNode getPeerReport(
            @PathVariable String peer,
            @PathVariable String reportId,
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(required = false) String evalsDir) {
        return run(() -> evals.getPeerReport(peer, reportId, workingDirectory, evalsDir));
    }

    @PostMapping("/schedule")
    public ObjectNode scheduleTask(@RequestBody ScheduleTaskBody body) {
        if (body == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return run(() -> evals.scheduleTask(new HarnessEvalsWebService.ScheduleTaskRequest(
                body.taskType(), body.localOnly(), body.preferredModel(), body.requiredProvider(),
                body.allowedPeers(), body.excludedPeers(), body.minQualityScore(),
                body.minFreeVramMb(), body.minFreeRamMb(), body.maxCpuLoad(),
                body.weightQuality(), body.weightAvailability(), body.weightPerformance(),
                body.limit(), body.workingDirectory())));
    }

    public record RecordEvalBody(
            String category,
            String model,
            Double score,
            String provider,
            String suite,
            String family,
            String arm,
            String metric,
            Integer passedCases,
            Integer totalCases,
            Integer errorCount,
            Double latencyP50Ms,
            Double tokensPerSec,
            Double costPer1MTokensUsd,
            Boolean localModel,
            String reportId,
            List<String> tags,
            String workingDirectory) { }

    public record ScheduleTaskBody(
            String taskType,
            Boolean localOnly,
            String preferredModel,
            String requiredProvider,
            List<String> allowedPeers,
            List<String> excludedPeers,
            Double minQualityScore,
            Long minFreeVramMb,
            Long minFreeRamMb,
            Double maxCpuLoad,
            Double weightQuality,
            Double weightAvailability,
            Double weightPerformance,
            Integer limit,
            String workingDirectory) { }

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
