/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.harness.eval;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * CLI subcommand tree {@code kompile eval builtin ...} for Kompile's built-in pure-Java
 * benchmark evaluations ({@code evals/run.sh} / {@code BenchmarkCli}).
 *
 * <p>Backed by {@link BuiltinEvalService} and used both directly from the terminal and as the
 * JSON bridge for the slim web harness ({@code HarnessEvalsWebService}).</p>
 */
@CommandLine.Command(
        name = "builtin",
        description = "Run and inspect Kompile's built-in pure-Java benchmark evaluations (83+ suites).",
        subcommands = {
                BuiltinEvalCommand.SuitesCmd.class,
                BuiltinEvalCommand.RunCmd.class,
                BuiltinEvalCommand.JobsCmd.class,
                BuiltinEvalCommand.StatusCmd.class,
                BuiltinEvalCommand.CancelCmd.class,
                BuiltinEvalCommand.ReportsCmd.class,
                BuiltinEvalCommand.ShowCmd.class
        },
        mixinStandardHelpOptions = true
)
public class BuiltinEvalCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    @Override
    public Integer call() {
        System.out.println("Usage: kompile eval builtin [suites|run|jobs|status|cancel|reports|show]");
        System.out.println();
        System.out.println("  suites [--family <f>] [--query <q>]   List built-in evaluation suites & presets");
        System.out.println("  run <suite> [options]                 Launch a built-in evaluation suite");
        System.out.println("  jobs [--status <s>]                   List active & recent eval runs");
        System.out.println("  status <job-id> [--tail N]            Show job status, log tail, and report summary");
        System.out.println("  cancel <job-id>                       Cancel a running eval job");
        System.out.println("  reports [--family <f>] [--query <q>]  List saved comparison reports (*-compare.json)");
        System.out.println("  show <report-id>                      Show a saved comparison report");
        return 0;
    }

    private static BuiltinEvalService service(String workingDir, String evalsDir) {
        Path wd = workingDir != null && !workingDir.isBlank() ? Path.of(workingDir) : Path.of(".");
        Path ed = evalsDir != null && !evalsDir.isBlank() ? Path.of(evalsDir) : null;
        return new BuiltinEvalService(wd, BuiltinEvalService.defaultJobsDirectory(), ed);
    }

    private static void printError(boolean json, String message) {
        if (json) {
            ObjectNode err = MAPPER.createObjectNode();
            err.put("ok", false);
            err.put("error", message == null ? "Unknown error" : message);
            try {
                System.out.println(MAPPER.writeValueAsString(err));
            } catch (Exception ignored) {
                System.err.println(message);
            }
        } else {
            System.err.println("Error: " + message);
        }
    }

    @CommandLine.Command(name = "suites", description = "List built-in evaluation suites and presets",
            mixinStandardHelpOptions = true)
    static class SuitesCmd implements Callable<Integer> {
        @CommandLine.Option(names = "--family", description = "Filter by family (core, memory, officeqa, multihop, ragbench, legal, multilingual, reading)")
        String family;
        @CommandLine.Option(names = "--query", description = "Filter suites by keyword")
        String query;
        @CommandLine.Option(names = "--working-dir", description = "Working directory for resolving evals/run.sh")
        String workingDir;
        @CommandLine.Option(names = "--evals-dir", description = "Explicit evals directory")
        String evalsDir;
        @CommandLine.Option(names = "--json", description = "Output JSON")
        boolean json;

        @Override
        public Integer call() {
            try {
                ObjectNode res = service(workingDir, evalsDir).catalog(family, query);
                if (json) {
                    System.out.println(MAPPER.writeValueAsString(res));
                } else {
                    System.out.printf("Built-in evaluation suites (%d matched / %d total)%n",
                            res.path("matchedSuites").asInt(), res.path("totalSuites").asInt());
                    System.out.println("Evals dir: " + (res.path("evalsAvailable").asBoolean()
                            ? res.path("evalsDir").asText() : "(not found — set KOMPILE_EVALS_DIR)"));
                    for (JsonNode s : res.path("suites")) {
                        System.out.printf("  %-24s [%-12s] %s%n",
                                s.path("id").asText(), s.path("family").asText(), s.path("description").asText());
                    }
                }
                return 0;
            } catch (Exception e) {
                printError(json, e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "run", description = "Launch a built-in evaluation suite",
            mixinStandardHelpOptions = true)
    static class RunCmd implements Callable<Integer> {
        @CommandLine.Parameters(index = "0", description = "Suite ID or alias (e.g. graph, qa, hotpotqa, officeqa, longmemeval)")
        String suite;
        @CommandLine.Option(names = "--arms", description = "Comma-separated arms")
        String arms;
        @CommandLine.Option(names = "--limit", description = "Case limit")
        Integer limit;
        @CommandLine.Option(names = "--top-k", description = "Top-k retrieval depth")
        Integer topK;
        @CommandLine.Option(names = "--concurrency", description = "Worker concurrency")
        Integer concurrency;
        @CommandLine.Option(names = "--provider", description = "Kompile provider")
        String provider;
        @CommandLine.Option(names = "--runner", description = "Direct runner override")
        String runner;
        @CommandLine.Option(names = "--auth", description = "Auth mode")
        String auth;
        @CommandLine.Option(names = "--credential", description = "Credential alias")
        String credential;
        @CommandLine.Option(names = "--model", description = "Model name/ID")
        String model;
        @CommandLine.Option(names = "--effort", description = "Reasoning effort")
        String effort;
        @CommandLine.Option(names = "--api-base", description = "OpenAI-compatible base URL")
        String apiBase;
        @CommandLine.Option(names = "--mode", description = "Suite mode (qa|detect|both or symbolic|grounding)")
        String mode;
        @CommandLine.Option(names = "--ragbench-domain", description = "RAGBench domain")
        String ragbenchDomain;
        @CommandLine.Option(names = "--crawl-corpus", description = "Crawl corpus into local project (true|false)")
        Boolean crawlCorpus;
        @CommandLine.Option(names = "--crawl-provider", description = "Provider for graph extraction")
        String crawlProvider;
        @CommandLine.Option(names = "--crawl-auth", description = "Auth for graph extraction")
        String crawlAuth;
        @CommandLine.Option(names = "--crawl-credential", description = "Credential for graph extraction")
        String crawlCredential;
        @CommandLine.Option(names = "--crawl-model", description = "Model for graph extraction")
        String crawlModel;
        @CommandLine.Option(names = "--project-dir", description = "Project directory for crawling")
        String projectDir;
        @CommandLine.Option(names = "--reuse-project", description = "Existing crawled project directory")
        String reuseProject;
        @CommandLine.Option(names = "--dataset", description = "Explicit dataset file")
        String dataset;
        @CommandLine.Option(names = "--dataset-dir", description = "Explicit dataset directory")
        String datasetDir;
        @CommandLine.Option(names = "--runs-dir", description = "Output runs directory")
        String runsDir;
        @CommandLine.Option(names = "--job", description = "Custom job ID")
        String jobName;
        @CommandLine.Option(names = "--baseline", description = "Baseline arm name")
        String baseline;
        @CommandLine.Option(names = "--judge-model", description = "Judge model (memory suites)")
        String judgeModel;
        @CommandLine.Option(names = "--observer-model", description = "Observer model (memory-observer)")
        String observerModel;
        @CommandLine.Option(names = "--observer-concurrency", description = "Observer concurrency")
        Integer observerConcurrency;
        @CommandLine.Option(names = "--in-process", description = "Run graph suite in-process")
        boolean inProcess;
        @CommandLine.Option(names = "--resume", description = "Resume from checkpoint")
        boolean resume;
        @CommandLine.Option(names = "--dry-run", description = "Preview command without launching")
        boolean dryRun;
        @CommandLine.Option(names = "--wait", description = "Wait synchronously for completion")
        boolean waitForCompletion;
        @CommandLine.Option(names = "--wait-timeout", description = "Sync wait timeout seconds")
        Integer waitTimeoutSeconds;
        @CommandLine.Option(names = "--extra-arg", description = "Extra raw argument passed to evals/run.sh")
        List<String> extraArgs;
        @CommandLine.Option(names = "--working-dir", description = "Working directory for resolving evals/run.sh")
        String workingDir;
        @CommandLine.Option(names = "--evals-dir", description = "Explicit evals directory")
        String evalsDir;
        @CommandLine.Option(names = "--json", description = "Output JSON")
        boolean json;

        @Override
        public Integer call() {
            try {
                List<String> armList = new ArrayList<>();
                if (arms != null && !arms.isBlank()) {
                    Arrays.stream(arms.split(","))
                            .map(String::trim)
                            .filter(s -> !s.isEmpty())
                            .forEach(armList::add);
                }
                BuiltinEvalService.RunRequest req = new BuiltinEvalService.RunRequest(
                        suite, armList, limit, topK, concurrency,
                        provider, runner, auth, credential, model, effort, apiBase,
                        mode, ragbenchDomain, crawlCorpus,
                        crawlProvider, crawlAuth, crawlCredential, crawlModel,
                        projectDir, reuseProject, dataset, datasetDir, runsDir,
                        jobName, baseline, judgeModel, observerModel, observerConcurrency,
                        inProcess ? Boolean.TRUE : null,
                        resume ? Boolean.TRUE : null,
                        dryRun ? Boolean.TRUE : null,
                        waitForCompletion ? Boolean.TRUE : null,
                        waitTimeoutSeconds,
                        extraArgs
                );
                ObjectNode res = service(workingDir, evalsDir).startRun(req);
                if (json) {
                    System.out.println(MAPPER.writeValueAsString(res));
                } else if (dryRun) {
                    System.out.println("Dry-run command:");
                    System.out.println("  " + res.path("commandLine").asText());
                } else {
                    JsonNode job = res.path("job");
                    System.out.printf("Job %s (%s) — status: %s, pid: %d%n",
                            job.path("jobId").asText(), job.path("suite").asText(),
                            job.path("status").asText(), job.path("pid").asLong());
                    System.out.println("Log: " + job.path("logFile").asText());
                }
                return 0;
            } catch (Exception e) {
                printError(json, e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "jobs", description = "List active and recent built-in eval jobs",
            mixinStandardHelpOptions = true)
    static class JobsCmd implements Callable<Integer> {
        @CommandLine.Option(names = "--status", defaultValue = "all", description = "Status filter (all, running, completed, failed, cancelled)")
        String status;
        @CommandLine.Option(names = "--working-dir")
        String workingDir;
        @CommandLine.Option(names = "--evals-dir")
        String evalsDir;
        @CommandLine.Option(names = "--json")
        boolean json;

        @Override
        public Integer call() {
            try {
                ObjectNode res = service(workingDir, evalsDir).listJobs(status);
                if (json) {
                    System.out.println(MAPPER.writeValueAsString(res));
                } else {
                    System.out.printf("Built-in eval jobs (%d total: %d running, %d completed, %d failed)%n",
                            res.path("total").asInt(), res.path("running").asInt(),
                            res.path("completed").asInt(), res.path("failed").asInt());
                    for (JsonNode j : res.path("jobs")) {
                        System.out.printf("  %-32s %-18s %-10s pid=%-8d %s%n",
                                j.path("jobId").asText(), j.path("suite").asText(),
                                j.path("status").asText(), j.path("pid").asLong(),
                                j.path("startedAt").asText(""));
                    }
                }
                return 0;
            } catch (Exception e) {
                printError(json, e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "status", description = "Show status and log tail for a built-in eval job",
            mixinStandardHelpOptions = true)
    static class StatusCmd implements Callable<Integer> {
        @CommandLine.Parameters(index = "0", description = "Job ID")
        String jobId;
        @CommandLine.Option(names = "--tail", defaultValue = "120", description = "Tail lines")
        int tail;
        @CommandLine.Option(names = "--working-dir")
        String workingDir;
        @CommandLine.Option(names = "--evals-dir")
        String evalsDir;
        @CommandLine.Option(names = "--json")
        boolean json;

        @Override
        public Integer call() {
            try {
                ObjectNode res = service(workingDir, evalsDir).jobStatus(jobId, tail);
                if (json) {
                    System.out.println(MAPPER.writeValueAsString(res));
                } else {
                    JsonNode j = res.path("job");
                    System.out.printf("Job: %s | Suite: %s | Status: %s | PID: %d%n",
                            j.path("jobId").asText(), j.path("suite").asText(),
                            j.path("status").asText(), j.path("pid").asLong());
                    String log = j.path("logTail").asText("");
                    if (!log.isEmpty()) {
                        System.out.println("--- Log Tail ---");
                        System.out.println(log);
                    }
                }
                return 0;
            } catch (Exception e) {
                printError(json, e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "cancel", description = "Cancel a running built-in eval job",
            mixinStandardHelpOptions = true)
    static class CancelCmd implements Callable<Integer> {
        @CommandLine.Parameters(index = "0", description = "Job ID")
        String jobId;
        @CommandLine.Option(names = "--working-dir")
        String workingDir;
        @CommandLine.Option(names = "--evals-dir")
        String evalsDir;
        @CommandLine.Option(names = "--json")
        boolean json;

        @Override
        public Integer call() {
            try {
                ObjectNode res = service(workingDir, evalsDir).cancelJob(jobId);
                if (json) {
                    System.out.println(MAPPER.writeValueAsString(res));
                } else {
                    System.out.println("Cancelled job: " + jobId + " (killed=" + res.path("killed").asBoolean() + ")");
                }
                return 0;
            } catch (Exception e) {
                printError(json, e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "reports", description = "List saved built-in evaluation comparison reports",
            mixinStandardHelpOptions = true)
    static class ReportsCmd implements Callable<Integer> {
        @CommandLine.Option(names = "--family", description = "Filter by family")
        String family;
        @CommandLine.Option(names = "--query", description = "Filter by keyword")
        String query;
        @CommandLine.Option(names = "--limit", defaultValue = "100", description = "Max reports")
        int limit;
        @CommandLine.Option(names = "--working-dir")
        String workingDir;
        @CommandLine.Option(names = "--evals-dir")
        String evalsDir;
        @CommandLine.Option(names = "--json")
        boolean json;

        @Override
        public Integer call() {
            try {
                ObjectNode res = service(workingDir, evalsDir).listReports(family, query, limit);
                if (json) {
                    System.out.println(MAPPER.writeValueAsString(res));
                } else {
                    System.out.printf("Saved built-in eval reports (%d)%n", res.path("total").asInt());
                    for (JsonNode r : res.path("reports")) {
                        System.out.printf("  %-44s %-18s %s=%.1f%% (cases=%d, errs=%d)%n",
                                r.path("reportId").asText(),
                                r.path("track").asText(),
                                r.path("primaryMetricName").asText("score"),
                                r.path("bestScore").asDouble(0.0) * 100.0,
                                r.path("totalCases").asInt(0),
                                r.path("totalErrors").asInt(0));
                    }
                }
                return 0;
            } catch (Exception e) {
                printError(json, e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "show", description = "Show a saved built-in evaluation comparison report",
            mixinStandardHelpOptions = true)
    static class ShowCmd implements Callable<Integer> {
        @CommandLine.Parameters(index = "0", description = "Report ID or job ID")
        String reportId;
        @CommandLine.Option(names = "--working-dir")
        String workingDir;
        @CommandLine.Option(names = "--evals-dir")
        String evalsDir;
        @CommandLine.Option(names = "--json")
        boolean json;

        @Override
        public Integer call() {
            try {
                ObjectNode res = service(workingDir, evalsDir).getReport(reportId);
                if (json) {
                    System.out.println(MAPPER.writeValueAsString(res));
                } else {
                    String md = res.path("markdown").asText("");
                    if (!md.isEmpty()) {
                        System.out.println(md);
                    } else {
                        System.out.println(MAPPER.writeValueAsString(res.path("report")));
                    }
                }
                return 0;
            } catch (Exception e) {
                printError(json, e.getMessage());
                return 1;
            }
        }
    }
}
