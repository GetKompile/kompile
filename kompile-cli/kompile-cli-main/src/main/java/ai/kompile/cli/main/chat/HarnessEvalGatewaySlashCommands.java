/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.gateway.CliToolGatewayInterceptor;
import ai.kompile.cli.main.chat.gateway.CliToolGatewayRulesLoader;
import ai.kompile.cli.main.chat.harness.eval.BuiltinEvalCatalog;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.BuiltinEvalTool;
import ai.kompile.cli.main.chat.tools.EvalTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.mcp.stdio.CommandGuardrail;
import ai.kompile.cli.mcp.stdio.StdioHarnessTool;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Interactive chat slash-command handlers for {@code /eval}, {@code /perf}, and
 * {@code /gateway} (alias {@code /guardrails}).
 *
 * <p>Delegates directly to {@link EvalTool}, {@link StdioHarnessTool},
 * {@link CliToolGatewayInterceptor}, and {@link CommandGuardrail} so terminal chat,
 * MCP tools, and standalone CLI commands stay backed by the same code paths.</p>
 */
public final class HarnessEvalGatewaySlashCommands {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private HarnessEvalGatewaySlashCommands() { }

    public static void handleEval(String rest, Path workingDirectory, PrintStream out) {
        String trimmed = rest == null ? "" : rest.strip();
        String[] parts = trimmed.isEmpty() ? new String[0] : trimmed.split("\\s+");
        String sub = parts.length == 0 ? "list" : parts[0].toLowerCase(Locale.ROOT);

        if ("help".equals(sub) || "--help".equals(sub) || "-h".equals(sub)) {
            printEvalHelp(out);
            return;
        }

        ObjectNode params = MAPPER.createObjectNode();
        switch (sub) {
            case "list", "suites" -> params.put("action", "list_suites");
            case "report", "runs" -> {
                params.put("action", "list_runs");
                if (parts.length > 1) params.put("suite_name", remainder(trimmed, parts[0]));
            }
            case "show" -> {
                if (parts.length < 2) {
                    out.println("  Usage: /eval show <run-id>");
                    return;
                }
                params.put("action", "show_run");
                params.put("run_id", parts[1]);
            }
            case "inspect" -> {
                if (parts.length < 2) {
                    out.println("  Usage: /eval inspect <suite-file>");
                    return;
                }
                params.put("action", "inspect_suite");
                params.put("suite_file", remainder(trimmed, parts[0]));
            }
            case "create" -> {
                if (parts.length < 2) {
                    out.println("  Usage: /eval create <suite-file> [suite-name]");
                    return;
                }
                params.put("action", "create_suite");
                params.put("suite_file", parts[1]);
                if (parts.length > 2) {
                    params.put("name", trimmed.substring(trimmed.indexOf(parts[1]) + parts[1].length()).strip());
                }
            }
            case "compare" -> {
                if (parts.length < 3) {
                    out.println("  Usage: /eval compare <run-id-a> <run-id-b>");
                    return;
                }
                params.put("action", "compare_runs");
                params.put("run_id_a", parts[1]);
                params.put("run_id_b", parts[2]);
            }
            case "trend" -> {
                if (parts.length < 2) {
                    out.println("  Usage: /eval trend <suite-name>");
                    return;
                }
                params.put("action", "trend");
                params.put("suite_name", remainder(trimmed, parts[0]));
            }
            case "delete" -> {
                if (parts.length < 2) {
                    out.println("  Usage: /eval delete <run-id>");
                    return;
                }
                params.put("action", "delete_run");
                params.put("run_id", parts[1]);
            }
            case "builtin", "benchmarks", "benchmark" -> {
                handleBuiltinEval(parts.length > 1 ? remainder(trimmed, parts[0]) : "suites", workingDirectory, out);
                return;
            }
            case "jobs" -> {
                handleBuiltinEval("jobs" + (parts.length > 1 ? " " + remainder(trimmed, parts[0]) : ""), workingDirectory, out);
                return;
            }
            case "reports" -> {
                handleBuiltinEval("reports" + (parts.length > 1 ? " " + remainder(trimmed, parts[0]) : ""), workingDirectory, out);
                return;
            }
            case "status" -> {
                handleBuiltinEval("status" + (parts.length > 1 ? " " + remainder(trimmed, parts[0]) : ""), workingDirectory, out);
                return;
            }
            case "cancel" -> {
                handleBuiltinEval("cancel" + (parts.length > 1 ? " " + remainder(trimmed, parts[0]) : ""), workingDirectory, out);
                return;
            }
            case "run" -> {
                if (parts.length > 1 && BuiltinEvalCatalog.find(parts[1]).isPresent()) {
                    handleBuiltinEval("run " + remainder(trimmed, parts[0]), workingDirectory, out);
                    return;
                }
                String suiteArg = parts.length > 1 ? remainder(trimmed, parts[0]) : "<suite.yaml>";
                out.println("  Run evaluation suites from your shell or background process tool:");
                out.println("    kompile eval run " + suiteArg);
                out.println("  Or run a built-in benchmark suite directly:");
                out.println("    /eval builtin run graph --mode symbolic --in-process");
                return;
            }
            default -> {
                out.println("  Unknown /eval subcommand '" + sub + "'.");
                printEvalHelp(out);
                return;
            }
        }

        try {
            EvalTool tool = new EvalTool();
            ToolContext ctx = new ToolContext(
                    "slash-eval",
                    null,
                    new PermissionService(),
                    workingDirectory != null ? workingDirectory : Path.of("."),
                    null);
            ToolResult result = tool.execute(params, ctx);
            if (result.isError()) {
                out.println("  " + result.getOutput());
            } else {
                out.println(result.getOutput());
            }
        } catch (Exception e) {
            out.println("  /eval failed: " + e.getMessage());
        }
    }

    public static void handlePerf(String rest, PrintStream out) {
        String trimmed = rest == null ? "" : rest.strip();
        String[] parts = trimmed.isEmpty() ? new String[0] : trimmed.split("\\s+");
        String sub = parts.length == 0 ? "report" : parts[0].toLowerCase(Locale.ROOT);

        if ("help".equals(sub) || "--help".equals(sub) || "-h".equals(sub)) {
            printPerfHelp(out);
            return;
        }

        Map<String, Object> args = new LinkedHashMap<>();
        switch (sub) {
            case "report", "leaderboard" -> {
                args.put("action", "report");
                if (parts.length > 1) args.put("task_type", parts[1]);
            }
            case "recommend" -> {
                args.put("action", "recommend");
                if (parts.length > 1) args.put("task_type", parts[1]);
            }
            case "config", "status" -> args.put("action", "config");
            case "stats" -> args.put("action", "stats");
            case "reset" -> {
                boolean confirmed = trimmed.contains("--yes") || trimmed.contains("-y");
                if (!confirmed) {
                    out.println("  Dry run: pass '/perf reset --yes' to clear persisted model performance records.");
                    return;
                }
                args.put("action", "reset");
            }
            default -> {
                out.println("  Unknown /perf subcommand '" + sub + "'.");
                printPerfHelp(out);
                return;
            }
        }

        try {
            StdioHarnessTool tool = new StdioHarnessTool(MAPPER);
            ToolResult result = tool.execute(args);
            out.println(result.getOutput());
        } catch (Exception e) {
            out.println("  /perf failed: " + e.getMessage());
        }
    }

    public static void handleGateway(String rest, Path workingDirectory,
                                     Supplier<CliToolGatewayInterceptor> currentGateway,
                                     Supplier<CliToolGatewayInterceptor> reloadGateway,
                                     BooleanSupplier wizardRunner,
                                     PrintStream out) {
        String trimmed = rest == null ? "" : rest.strip();
        String[] parts = trimmed.isEmpty() ? new String[0] : trimmed.split("\\s+");
        String sub = parts.length == 0 ? "status" : parts[0].toLowerCase(Locale.ROOT);

        Path wd = workingDirectory != null ? workingDirectory.toAbsolutePath().normalize() : Path.of(".").toAbsolutePath().normalize();

        switch (sub) {
            case "help", "--help", "-h" -> printGatewayHelp(out);
            case "status" -> printGatewayStatus(wd, currentGateway, out);
            case "rules" -> printGatewayRules(wd, currentGateway, out);
            case "reload" -> {
                CliToolGatewayInterceptor reloaded = reloadGateway != null ? reloadGateway.get() : CliToolGatewayInterceptor.fromConfig(MAPPER);
                out.println("  Tool Gateway reloaded (" + (reloaded != null && reloaded.isEnabled() ? "enabled" : "disabled") + ").");
                printGatewayStatus(wd, () -> reloaded, out);
            }
            case "setup", "wizard" -> {
                if (wizardRunner == null) {
                    out.println("  Run 'kompile configure gateway' from a terminal to launch the Tool Gateway wizard.");
                    return;
                }
                boolean saved = wizardRunner.getAsBoolean();
                if (saved && reloadGateway != null) {
                    reloadGateway.get();
                    out.println("  Tool Gateway configuration saved and reloaded.");
                }
            }
            default -> {
                out.println("  Unknown /gateway subcommand '" + sub + "'.");
                printGatewayHelp(out);
            }
        }
    }

    private static void printGatewayStatus(Path wd, Supplier<CliToolGatewayInterceptor> currentGateway, PrintStream out) {
        CliToolGatewayInterceptor gw = currentGateway != null ? currentGateway.get() : CliToolGatewayInterceptor.fromConfig(MAPPER);
        boolean enabled = gw != null && gw.isEnabled();
        CliToolGatewayRulesLoader loader = gw != null && gw.getRulesLoader() != null
                ? gw.getRulesLoader() : new CliToolGatewayRulesLoader(MAPPER);
        int gatewayRules = loader.getAllRules().size();

        Path projectGuardrails = wd.resolve(".kompile").resolve("config").resolve("command-guardrails.json");
        Path globalGuardrails = Path.of(System.getProperty("user.home"), ".kompile", "config", "command-guardrails.json");
        String guardrailSource = Files.exists(projectGuardrails) ? projectGuardrails.toString()
                : (Files.exists(globalGuardrails) ? globalGuardrails.toString() : "built-in defaults");
        CommandGuardrail cmdGuardrail = CommandGuardrail.load(wd);

        out.println("  Tool Gateway & Harness Guardrails");
        out.println("  ─────────────────────────────────────────────────────");
        out.println("  LLM Tool Gateway:   " + (enabled ? "ENABLED" : "disabled")
                + (enabled ? String.format(" (failOpen=%s, dryRun=%s, timeout=%dms)",
                gw.isFailOpen(), gw.isDryRun(), gw.getEvaluationTimeoutMs()) : ""));
        out.println("  Gateway rules:      " + gatewayRules + " (~/.kompile/config/tool-gateway-rules.json)");
        out.println("  Command guardrails: " + (cmdGuardrail.isEnabled() ? "ENABLED" : "disabled")
                + " (" + cmdGuardrail.getRules().size() + " rules from " + guardrailSource + ")");
        out.println("  Tip: run '/gateway setup' (or 'kompile configure gateway') to edit Tool Gateway rules, or '/enforcer' for deterministic & judge rules.");
    }

    private static void printGatewayRules(Path wd, Supplier<CliToolGatewayInterceptor> currentGateway, PrintStream out) {
        CliToolGatewayInterceptor gw = currentGateway != null ? currentGateway.get() : null;
        CliToolGatewayRulesLoader loader = gw != null && gw.getRulesLoader() != null
                ? gw.getRulesLoader() : new CliToolGatewayRulesLoader(MAPPER);
        List<Map<String, Object>> gwRules = loader.getAllRules();
        out.println("  Tool Gateway rules (" + gwRules.size() + "):");
        if (gwRules.isEmpty()) {
            out.println("    (none configured — run '/gateway setup' or 'kompile configure gateway')");
        } else {
            for (Map<String, Object> rule : gwRules) {
                out.println("    - [" + rule.getOrDefault("action", "ALLOW") + "] "
                        + rule.getOrDefault("id", "unnamed") + ": "
                        + rule.getOrDefault("condition", ""));
            }
        }
        CommandGuardrail cmdGuardrail = CommandGuardrail.load(wd);
        out.println("  Command Guardrail rules (" + cmdGuardrail.getRules().size() + "):");
        for (CommandGuardrail.GuardrailRule rule : cmdGuardrail.getRules()) {
            out.println("    - [" + rule.getAction() + "] " + rule.getPattern()
                    + (rule.getDescription() != null && !rule.getDescription().isBlank() ? " — " + rule.getDescription() : ""));
        }
    }

    public static void handleBuiltinEval(String rest, Path workingDirectory, PrintStream out) {
        String trimmed = rest == null ? "" : rest.strip();
        String[] parts = trimmed.isEmpty() ? new String[0] : trimmed.split("\\s+");
        String sub = parts.length == 0 ? "suites" : parts[0].toLowerCase(Locale.ROOT);
        ObjectNode params = MAPPER.createObjectNode();

        switch (sub) {
            case "suites", "list", "catalog" -> {
                params.put("action", "list_suites");
                if (parts.length > 1) {
                    params.put("family", parts[1]);
                }
                if (parts.length > 2) {
                    params.put("query", remainder(remainder(trimmed, parts[0]), parts[1]));
                }
            }
            case "jobs" -> {
                params.put("action", "list_jobs");
                if (parts.length > 1) {
                    params.put("status", parts[1]);
                }
            }
            case "status", "logs" -> {
                if (parts.length < 2) {
                    out.println("  Usage: /eval builtin status <job-id> [tail-lines]");
                    return;
                }
                params.put("action", "status");
                params.put("job_id", parts[1]);
                if (parts.length > 2) {
                    try {
                        params.put("tail_lines", Integer.parseInt(parts[2]));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            case "cancel", "stop", "kill" -> {
                if (parts.length < 2) {
                    out.println("  Usage: /eval builtin cancel <job-id>");
                    return;
                }
                params.put("action", "cancel");
                params.put("job_id", parts[1]);
            }
            case "reports" -> {
                params.put("action", "list_reports");
                if (parts.length > 1) {
                    params.put("family", parts[1]);
                }
            }
            case "show", "report" -> {
                if (parts.length < 2) {
                    out.println("  Usage: /eval builtin show <report-id>");
                    return;
                }
                params.put("action", "show_report");
                params.put("report_id", parts[1]);
            }
            case "run" -> {
                if (parts.length < 2) {
                    out.println("  Usage: /eval builtin run <suite> [--arms a,b] [--limit N] [--provider P] [--model M] [--mode M] [--in-process] [--crawl-corpus] [--dry-run] [--wait]");
                    return;
                }
                params.put("action", "run");
                params.put("suite", parts[1]);
                for (int i = 2; i < parts.length; i++) {
                    String tok = parts[i];
                    switch (tok) {
                        case "--in-process" -> params.put("in_process", true);
                        case "--resume" -> params.put("resume", true);
                        case "--dry-run" -> params.put("dry_run", true);
                        case "--wait" -> params.put("wait", true);
                        case "--crawl-corpus" -> {
                            if (i + 1 < parts.length && ("true".equalsIgnoreCase(parts[i + 1]) || "false".equalsIgnoreCase(parts[i + 1]))) {
                                params.put("crawl_corpus", Boolean.parseBoolean(parts[++i]));
                            } else {
                                params.put("crawl_corpus", true);
                            }
                        }
                        case "--arms" -> { if (i + 1 < parts.length) params.put("arms", parts[++i]); }
                        case "--limit" -> { if (i + 1 < parts.length) params.put("limit", Integer.parseInt(parts[++i])); }
                        case "--top-k" -> { if (i + 1 < parts.length) params.put("top_k", Integer.parseInt(parts[++i])); }
                        case "--concurrency" -> { if (i + 1 < parts.length) params.put("concurrency", Integer.parseInt(parts[++i])); }
                        case "--provider" -> { if (i + 1 < parts.length) params.put("provider", parts[++i]); }
                        case "--runner" -> { if (i + 1 < parts.length) params.put("runner", parts[++i]); }
                        case "--auth" -> { if (i + 1 < parts.length) params.put("auth", parts[++i]); }
                        case "--credential" -> { if (i + 1 < parts.length) params.put("credential", parts[++i]); }
                        case "--model" -> { if (i + 1 < parts.length) params.put("model", parts[++i]); }
                        case "--effort" -> { if (i + 1 < parts.length) params.put("effort", parts[++i]); }
                        case "--api-base" -> { if (i + 1 < parts.length) params.put("api_base", parts[++i]); }
                        case "--mode" -> { if (i + 1 < parts.length) params.put("mode", parts[++i]); }
                        case "--ragbench-domain" -> { if (i + 1 < parts.length) params.put("ragbench_domain", parts[++i]); }
                        case "--project-dir" -> { if (i + 1 < parts.length) params.put("project_dir", parts[++i]); }
                        case "--reuse-project" -> { if (i + 1 < parts.length) params.put("reuse_project", parts[++i]); }
                        case "--job" -> { if (i + 1 < parts.length) params.put("job_id", parts[++i]); }
                        case "--judge-model" -> { if (i + 1 < parts.length) params.put("judge_model", parts[++i]); }
                        default -> { }
                    }
                }
            }
            default -> {
                out.println("  Unknown /eval builtin subcommand '" + sub + "'.");
                printEvalHelp(out);
                return;
            }
        }

        try {
            BuiltinEvalTool tool = new BuiltinEvalTool();
            ToolContext ctx = new ToolContext(
                    "slash-eval-builtin",
                    null,
                    new PermissionService(),
                    workingDirectory != null ? workingDirectory : Path.of("."),
                    null);
            ToolResult result = tool.execute(params, ctx);
            if (result.isError()) {
                out.println("  " + result.getOutput());
            } else {
                out.println(result.getOutput());
            }
        } catch (Exception e) {
            out.println("  /eval builtin failed: " + e.getMessage());
        }
    }

    private static void printEvalHelp(PrintStream out) {
        out.println("  Usage: /eval [list|report [suite]|show <run-id>|inspect <file>|create <file> [name]|compare <a> <b>|trend <suite>|delete <run-id>|run <file-or-builtin-suite>]");
        out.println("         /eval builtin [suites [family]|run <suite> [flags]|jobs|status <job-id>|cancel <job-id>|reports [family]|show <report-id>]");
    }

    private static void printPerfHelp(PrintStream out) {
        out.println("  Usage: /perf [report [task]|recommend [task]|config|stats|reset --yes]");
    }

    private static void printGatewayHelp(PrintStream out) {
        out.println("  Usage: /gateway [status|rules|reload|setup]   (alias: /guardrails)");
    }

    private static String remainder(String trimmed, String firstToken) {
        return trimmed.substring(firstToken.length()).strip();
    }
}
