package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.agent.DirectSubagentRunner;
import ai.kompile.cli.main.chat.agent.SubagentAdmission;
import ai.kompile.cli.main.chat.agent.SubagentToolPreload;
import ai.kompile.cli.main.chat.agent.WorkerAgentsMd;
import ai.kompile.cli.main.chat.agent.WorkerVendorPrompt;
import ai.kompile.cli.main.chat.config.SubagentConfig;
import ai.kompile.cli.main.chat.config.SubagentHarnessConfig;
import ai.kompile.cli.main.chat.config.SubagentRoutes;
import ai.kompile.cli.main.chat.config.ChatProviderRegistry;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.FailoverConfigWizard;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.UserInterruptException;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;

/** Model-free settings commands and interactive-first wizard for /subagent-config. */
public final class SubagentConfigCommands {
    public static final String HELP = "Usage: /subagent-config [status|help|max <N|unlimited>|per-session <N|unlimited>|ban <glob>|unban <glob>|clear-bans|failover|budget <tokens|unlimited>|cost-budget <usd|off>|ceiling <tokens|off>|time <minutes|off>|session-budget <tokens|unlimited>|refresh <subagent-id>|autoresume <on|off>|grace <seconds>|route <spec|clear>|role-route <role> <spec|clear>|preload-tools <a,b,c|default>|agents-md <runtime> <auto|include|skip>|vendor-prompt <runtime> <replace|include>]\n"
            + "route/role-route: the login a Kompile subagent bills. spec = [provider[/model]] [auth=oauth|native|api-key|none] [credential=<name>] [thinking=<level>].\n"
            + "  A subagent never borrows the parent chat's login: a route billing a Kompile-held credential must name one (`kompile auth list <provider>`), or dispatch passes credential=<name>.\n"
            + "  Vendor CLI logins (claude/agy/opencode native) are configured in those CLIs, outside Kompile.\n"
            + "Bare /subagent-config opens the settings wizard; /subagent-config failover opens its fallback editor.\n"
            + "max: 0 disables new subagents; unlimited restores the default. The count is shared by all chats in this process.\n"
            + "per-session: same cap but per chat session — one session's fan-out cannot consume the whole budget.\n"
            + "cost-budget: dollar ceiling on priced spend per subagent session (0 or off disables it). Only requests the price catalog prices count; an unpriced route cannot be enforced.\n"
            + "Bans: case-insensitive full glob matches (* and ?) against model id or provider/model (agent/model for vendor CLIs), e.g. *haiku* or anthropic/*.\n"
            + "budget/ceiling/time: harness limits for every child — token budget, request-context ceiling, active runtime minutes\n"
            + "  (time inside model turns only; tool execution and waiting do not count). Usage and runtime carry across resumes;\n"
            + "  at a limit the child finishes its turn, writes its report, then stops (unlimited/off disables).\n"
            + "session-budget: total billed-equivalent tokens all subagents of one chat session may spend; at the total, running\n"
            + "  subagents wind down and new ones are refused (unlimited disables).\n"
            + "refresh <subagent-id>: grant that subagent a fresh token budget and runtime on its next resume (only you can do this).\n"
            + "autoresume/grace: a worker that dies without posting its report is resumed once after the grace delay.\n"
            + "preload-tools: the Kompile tools a worker has loaded from its first request when its dispatch names none\n"
            + "  (comma-separated ids, e.g. read,grep,glob,edit,write; progress is always added; default restores the built-in set).\n"
            + "  Every other Kompile tool stays behind the tool loader; workers never get a vendor runtime's own tools.\n"
            + "agents-md: whether Kompile sends a worker the project's AGENTS.md, per agent runtime (claude-code, opencode, agy, provider).\n"
            + "  auto (default) skips the files the runtime loads itself (OpenCode and agy read the project's AGENTS.md; Claude Code only\n"
            + "  through a CLAUDE.md @AGENTS.md import), so they are not paid for twice; include always sends; skip never sends.\n"
            + "vendor-prompt: whether a worker keeps its runtime's own system prompt (claude-code, opencode). replace (default) gives it\n"
            + "  Kompile's prompt instead (and turns Claude Code's auto-memory off: Kompile's memory brief covers it); include keeps the\n"
            + "  vendor's prompt, Kompile's added to it. Antigravity's own prompt cannot be replaced.\n"
            + "Settings apply to new runs, resumes and follow-ups; running children are not killed. Routes with unknown models are refused when bans exist.";
    private SubagentConfigCommands() { }

    public static String command(Path path, String arguments) throws IOException {
        String input = arguments == null ? "" : arguments.strip();
        String[] parts = input.split("\\s+", 2);
        String action = parts[0].toLowerCase(Locale.ROOT);
        String value = parts.length == 2 ? parts[1].strip() : "";
        if (action.equals("help")) return HELP;
        SubagentConfig config = SubagentConfig.load(path);
        if (input.isEmpty() || action.equals("status")) return status(path, config);
        var bans = new ArrayList<>(config.bannedModels());
        switch (action) {
            case "max" -> config = new SubagentConfig(parseMax(value), config.maxConcurrentPerSession(), bans, config.failoverEnabled(), config.failoverRungs());
            case "per-session" -> config = new SubagentConfig(config.maxConcurrent(), parseMax(value), bans, config.failoverEnabled(), config.failoverRungs());
            case "ban" -> {
                if (value.isBlank()) throw new IllegalArgumentException("Usage: /subagent-config ban <glob>");
                bans.add(value);
                config = new SubagentConfig(config.maxConcurrent(), config.maxConcurrentPerSession(), bans, config.failoverEnabled(), config.failoverRungs());
            }
            case "unban" -> {
                if (!bans.remove(value)) throw new IllegalArgumentException("No model ban pattern found: " + value);
                config = new SubagentConfig(config.maxConcurrent(), config.maxConcurrentPerSession(), bans, config.failoverEnabled(), config.failoverRungs());
            }
            case "clear-bans" -> {
                if (!value.isEmpty()) throw new IllegalArgumentException(HELP);
                config = new SubagentConfig(config.maxConcurrent(), config.maxConcurrentPerSession(), List.of(), config.failoverEnabled(), config.failoverRungs());
            }
            case "refresh" -> {
                if (value.isBlank()) throw new IllegalArgumentException("Usage: /subagent-config refresh <subagent-id>");
                boolean had = DirectSubagentRunner.grantFreshBudget(value);
                return had
                        ? "Subagent " + value + " gets a fresh token budget and runtime on its next resume."
                        : "Subagent " + value + " has no recorded usage; its next resume already starts fresh.";
            }
            case "budget", "cost-budget", "ceiling", "time", "session-budget", "autoresume", "grace" -> {
                // Harness-level limits share this file with the policy; a harness write
                // preserves every key it does not model (including this policy).
                SubagentHarnessConfig harness = applyHarness(SubagentHarnessConfig.load(path), action, value);
                harness.save(path);
                return "Subagent settings saved.\n" + status(path, config);
            }
            case "route" -> {
                SubagentRoutes.load(path).withDefault(parseRoute(value)).save(path);
                return "Subagent settings saved.\n" + status(path, config);
            }
            case "preload-tools" -> {
                SubagentToolPreload.saveDefault(path, parsePreload(value));
                return "Subagent settings saved.\n" + status(path, config);
            }
            case "agents-md" -> {
                String[] runtimeAndMode = value.split("\\s+", 2);
                if (value.isBlank() || runtimeAndMode.length < 2) {
                    throw new IllegalArgumentException("Usage: /subagent-config agents-md <"
                            + String.join("|", WorkerAgentsMd.RUNTIMES) + "> <" + String.join("|", WorkerAgentsMd.MODES) + ">");
                }
                WorkerAgentsMd.save(path, runtimeAndMode[0], runtimeAndMode[1]);
                return "Subagent settings saved.\n" + status(path, config);
            }
            case "vendor-prompt" -> {
                String[] runtimeAndMode = value.split("\\s+", 2);
                if (value.isBlank() || runtimeAndMode.length < 2) {
                    throw new IllegalArgumentException("Usage: /subagent-config vendor-prompt <"
                            + String.join("|", WorkerVendorPrompt.REPLACEABLE) + "> <"
                            + String.join("|", WorkerVendorPrompt.MODES) + ">");
                }
                WorkerVendorPrompt.save(path, runtimeAndMode[0], runtimeAndMode[1]);
                return "Subagent settings saved.\n" + status(path, config);
            }
            case "role-route" -> {
                String[] roleAndSpec = value.split("\\s+", 2);
                if (value.isBlank() || roleAndSpec.length < 2) {
                    throw new IllegalArgumentException("Usage: /subagent-config role-route <role> <spec|clear>");
                }
                SubagentRoutes.load(path).withRole(roleAndSpec[0], parseRoute(roleAndSpec[1])).save(path);
                return "Subagent settings saved.\n" + status(path, config);
            }
            default -> throw new IllegalArgumentException(HELP);
        }
        config.save(path);
        return "Subagent settings saved.\n" + status(path, config);
    }

    /**
     * {@code [provider[/model]] [auth=..] [credential=..] [thinking=..]}, or clear/none for no route.
     * {@code provider=} and {@code model=} are accepted as keys too.
     */
    static SessionModelLadder.ModelRung parseRoute(String spec) {
        String text = spec == null ? "" : spec.strip();
        if (text.isEmpty()) throw new IllegalArgumentException("Route spec is required (or clear)");
        if (text.equalsIgnoreCase("clear") || text.equalsIgnoreCase("none")) return null;
        String provider = null, model = null, auth = null, credential = null, thinking = null;
        for (String token : text.split("\\s+")) {
            int eq = token.indexOf('=');
            if (eq < 0) {
                if (provider != null) throw new IllegalArgumentException("Unexpected route token: " + token);
                int slash = token.indexOf('/');
                provider = slash < 0 ? token : token.substring(0, slash);
                if (slash >= 0) model = token.substring(slash + 1);
                continue;
            }
            String key = token.substring(0, eq).toLowerCase(Locale.ROOT);
            String val = token.substring(eq + 1);
            switch (key) {
                case "provider" -> provider = val;
                case "model" -> model = val;
                case "auth", "authenticationmethod", "authentication_method" -> {
                    val = val.toLowerCase(Locale.ROOT);
                    if (!List.of("oauth", "native", "api-key", "none").contains(val)) {
                        throw new IllegalArgumentException("auth must be oauth, native, api-key or none");
                    }
                    auth = val;
                }
                case "credential", "credentialname" -> credential = val;
                case "thinking" -> thinking = val;
                default -> throw new IllegalArgumentException("Unknown route key: " + key);
            }
        }
        if (provider != null && ChatProviderRegistry.find(provider.toLowerCase(Locale.ROOT)) == null) {
            throw new IllegalArgumentException("Unknown provider: " + provider);
        }
        return new SessionModelLadder.ModelRung(provider == null ? null : provider.toLowerCase(Locale.ROOT),
                model, credential, null, thinking, auth);
    }

    /** {@code a,b,c}, or {@code default}/{@code clear} (null) to restore the built-in set. */
    static List<String> parsePreload(String value) {
        String text = value == null ? "" : value.strip();
        if (text.equalsIgnoreCase("default") || text.equalsIgnoreCase("clear")) return null;
        List<String> tools = SubagentToolPreload.parse(text);
        if (tools.isEmpty()) {
            throw new IllegalArgumentException("Use /subagent-config preload-tools <comma-separated tool ids|default>");
        }
        return tools;
    }

    private static int parseMax(String value) {
        if (value.equalsIgnoreCase("unlimited")) return -1;
        try {
            int max = Integer.parseInt(value);
            if (max >= 0) return max;
        } catch (NumberFormatException ignored) { }
        throw new IllegalArgumentException("Use /subagent-config max <non-negative integer|unlimited>");
    }

    /**
     * The harness-limit actions: budget/ceiling/session-budget are tokens, time is active
     * runtime minutes, grace is seconds.
     */
    private static SubagentHarnessConfig applyHarness(SubagentHarnessConfig harness, String action, String value) {
        return switch (action) {
            case "budget" -> harness.withTokenBudget(parseLimit(value, "Use /subagent-config budget <tokens|unlimited>"));
            case "cost-budget" -> harness.withCostBudgetUsd(parseCostUsd(value));
            case "ceiling" -> harness.withContextCeiling(value.equalsIgnoreCase("model") ? 0
                    : parseLimit(value, "Use /subagent-config ceiling <tokens|model>"));
            case "time" -> harness.withActiveMinutes(parseLimit(value, "Use /subagent-config time <minutes|off>"));
            case "session-budget" -> harness.withSessionTokenBudget(
                    parseLimit(value, "Use /subagent-config session-budget <tokens|unlimited>"));
            case "autoresume" -> harness.withAutoResume(parseAutoResume(value));
            default -> harness.withResumeGrace(parseGrace(value));
        };
    }

    /** A dollar limit: 0, off or unlimited disable it; otherwise a finite non-negative amount (a leading $ is allowed). */
    private static double parseCostUsd(String value) {
        if (value.equalsIgnoreCase("unlimited") || value.equalsIgnoreCase("off")) return 0;
        String text = value.startsWith("$") ? value.substring(1) : value;
        try {
            double parsed = Double.parseDouble(text);
            if (Double.isFinite(parsed) && parsed >= 0) return parsed;
        } catch (NumberFormatException notNumeric) {
            // fall through to the usage error below
        }
        throw new IllegalArgumentException("Use /subagent-config cost-budget <usd|off>");
    }

    private static long parseLimit(String value, String usage) {
        if (value.equalsIgnoreCase("unlimited") || value.equalsIgnoreCase("off")) return 0;
        try {
            long parsed = Long.parseLong(value);
            if (parsed >= 0) return parsed;
        } catch (NumberFormatException ignored) { }
        throw new IllegalArgumentException(usage);
    }

    private static boolean parseAutoResume(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "on" -> true;
            case "off" -> false;
            default -> throw new IllegalArgumentException("Use /subagent-config autoresume <on|off>");
        };
    }

    private static int parseGrace(String value) {
        try {
            int grace = Integer.parseInt(value);
            if (grace >= 0) return grace;
        } catch (NumberFormatException ignored) { }
        throw new IllegalArgumentException("Use /subagent-config grace <non-negative seconds>");
    }

    private static String status(Path path, SubagentConfig config) {
        SubagentRoutes routes;
        try {
            routes = SubagentRoutes.load(path);
        } catch (IOException unreadable) {
            return status(path, config, SubagentHarnessConfig.load(path), null) + "\nSubagent routes: " + unreadable.getMessage();
        }
        return status(path, config, SubagentHarnessConfig.load(path), routes);
    }

    private static String status(Path path, SubagentConfig config, SubagentHarnessConfig harness, SubagentRoutes routes) {
        return status(path, config, harness, routes, SubagentToolPreload.configuredDefault(path),
                WorkerAgentsMd.configured(path), WorkerVendorPrompt.configured(path));
    }

    private static String status(Path path, SubagentConfig config, SubagentHarnessConfig harness, SubagentRoutes routes,
                                 List<String> preloadTools, Map<String, String> agentsMd,
                                 Map<String, String> vendorPrompt) {
        var bySession = SubagentAdmission.activeBySession();
        String sessionLines = bySession.isEmpty() ? ""
                : "\nPer-session running: " + bySession.entrySet().stream()
                        .map(e -> (e.getKey().isEmpty() ? "(unknown session)" : e.getKey()) + "=" + e.getValue())
                        .collect(java.util.stream.Collectors.joining(", "));
        return "Subagents running in this process: " + SubagentAdmission.activeCount()
                + "\nMaximum concurrent: " + (config.maxConcurrent() == -1 ? "unlimited" : config.maxConcurrent())
                + "\nMaximum concurrent per session: "
                + (config.maxConcurrentPerSession() == -1 ? "unlimited" : config.maxConcurrentPerSession())
                + sessionLines
                + "\nBanned model patterns: " + (config.bannedModels().isEmpty() ? "none" : String.join(", ", config.bannedModels()))
                + "\n" + String.join("\n", FailoverConfigWizard.describe(config.failoverEnabled(), config.failoverRungs()))
                + "\nToken budget: " + (harness.defaultTokenBudget() <= 0 ? "unlimited" : harness.defaultTokenBudget())
                + "\nCost budget: " + (harness.defaultCostBudgetUsd() <= 0 ? "unlimited"
                        : String.format(Locale.ROOT, harness.defaultCostBudgetUsd() < 0.01 ? "$%.4f" : "$%.2f",
                                harness.defaultCostBudgetUsd()))
                + "\nContext ceiling: " + (harness.defaultContextCeilingTok() <= 0 ? "the model's context window"
                        : harness.defaultContextCeilingTok() + " (at most the model's context window)")
                + "\nActive runtime limit: " + (harness.defaultWallClockMinutes() <= 0 ? "off"
                        : harness.defaultWallClockMinutes() + " min of model time")
                + "\nSession total budget: " + (harness.defaultSessionTokenBudget() <= 0 ? "unlimited"
                        : harness.defaultSessionTokenBudget())
                + "\nWorker auto-resume: " + (harness.workerAutoResume() ? "on" : "off")
                + " (grace " + harness.workerResumeGraceSeconds() + "s)"
                + (routes == null ? "" : routeLines(routes))
                + "\nPreloaded worker tools (when a dispatch names none): "
                + String.join(", ", SubagentToolPreload.resolve(null, preloadTools))
                + WorkerAgentsMd.statusLines(agentsMd)
                + WorkerVendorPrompt.statusLines(vendorPrompt)
                + "\nGlobal config: " + path;
    }

    private static String routeLines(SubagentRoutes routes) {
        StringBuilder lines = new StringBuilder("\nSubagent route (default): ")
                .append(SubagentRoutes.describe(routes.defaultRoute()));
        routes.roleRoutes().forEach((role, route) ->
                lines.append("\nSubagent route (").append(role).append("): ").append(SubagentRoutes.describe(route)));
        return lines.toString();
    }

    /** Stage changes until Save; interruption/EOF leaves the saved policy untouched. */
    public static void wizard(LineReader reader, Path path,
                              BiConsumer<String, List<String>> page, Runnable closePage) throws IOException {
        wizard(reader, path, page, closePage, null);
    }

    public static void wizard(LineReader reader, Path path, BiConsumer<String, List<String>> page,
                              Runnable closePage, ChatConfig current) throws IOException {
        SubagentConfig config = SubagentConfig.load(path);
        SubagentHarnessConfig harness = SubagentHarnessConfig.load(path);
        SubagentRoutes routes = SubagentRoutes.load(path);
        List<String> preloadTools = SubagentToolPreload.configuredDefault(path);
        boolean preloadChanged = false;
        Map<String, String> agentsMd = new LinkedHashMap<>(WorkerAgentsMd.configured(path));
        Map<String, String> agentsMdChanged = new LinkedHashMap<>();
        Map<String, String> vendorPrompt = new LinkedHashMap<>(WorkerVendorPrompt.configured(path));
        Map<String, String> vendorPromptChanged = new LinkedHashMap<>();
        String notice = "Changes apply to new runs after Save. * and ? are model glob wildcards.";
        try {
            while (true) {
                var lines = new ArrayList<>(status(path, config, harness, routes, preloadTools, agentsMd, vendorPrompt).lines().toList());
                lines.addAll(List.of("", "1. Set maximum concurrent subagents", "2. Ban a model pattern", "3. Remove a model ban pattern",
                        "4. Clear model bans", "5. Save and close", "6. Configure model failover",
                        "7. Set subagent token budget", "8. Set context ceiling", "9. Set active runtime limit",
                        "10. Toggle worker auto-resume", "11. Set worker resume grace",
                        "12. Set maximum concurrent per session",
                        "13. Set default subagent route/credential", "14. Set a role's subagent route/credential",
                        "15. Set session total budget",
                        "16. Set preloaded worker tools",
                        "17. Set whether a runtime's workers get AGENTS.md",
                        "18. Set whether a runtime's workers keep its own system prompt",
                        "19. Set subagent cost budget (USD)",
                        "0. Cancel", notice));
                page.accept("Subagent settings", List.copyOf(lines));
                String choice = read(reader, "Choice: ");
                try {
                    var bans = new ArrayList<>(config.bannedModels());
                    switch (choice) {
                        case "0" -> { return; }
                        case "1" -> config = new SubagentConfig(parseMax(read(reader, "Maximum (0 disables, unlimited for no limit): ")),
                                config.maxConcurrentPerSession(), bans, config.failoverEnabled(), config.failoverRungs());
                        case "2" -> {
                            bans.add(read(reader, "Model glob (e.g. *haiku*): "));
                            config = new SubagentConfig(config.maxConcurrent(), config.maxConcurrentPerSession(), bans, config.failoverEnabled(), config.failoverRungs());
                        }
                        case "3" -> {
                            String pattern = read(reader, "Exact ban pattern to remove: ");
                            if (!bans.remove(pattern)) throw new IllegalArgumentException("No model ban pattern found: " + pattern);
                            config = new SubagentConfig(config.maxConcurrent(), config.maxConcurrentPerSession(), bans, config.failoverEnabled(), config.failoverRungs());
                        }
                        case "4" -> config = new SubagentConfig(config.maxConcurrent(), config.maxConcurrentPerSession(), List.of(), config.failoverEnabled(), config.failoverRungs());
                        case "5" -> {
                            config.save(path); harness.save(path); routes.save(path);
                            if (preloadChanged) SubagentToolPreload.saveDefault(path, preloadTools);
                            for (var change : agentsMdChanged.entrySet()) {
                                WorkerAgentsMd.save(path, change.getKey(), change.getValue());
                            }
                            for (var change : vendorPromptChanged.entrySet()) {
                                WorkerVendorPrompt.save(path, change.getKey(), change.getValue());
                            }
                            return;
                        }
                        case "6" -> {
                            var draft = FailoverConfigWizard.edit(reader, config.failoverEnabled(), config.failoverRungs(), current, page);
                            if (draft != null) config = new SubagentConfig(config.maxConcurrent(), config.maxConcurrentPerSession(), config.bannedModels(), draft.enabled(), draft.rungs());
                        }
                        case "7" -> harness = applyHarness(harness, "budget", read(reader, "Token budget (unlimited for no limit): "));
                        case "8" -> harness = applyHarness(harness, "ceiling", read(reader, "Context ceiling in tokens (off for none): "));
                        case "9" -> harness = applyHarness(harness, "time", read(reader, "Active runtime minutes of model time (off for none): "));
                        case "10" -> harness = applyHarness(harness, "autoresume", read(reader, "Worker auto-resume (on/off): "));
                        case "11" -> harness = applyHarness(harness, "grace", read(reader, "Resume grace in seconds: "));
                        case "12" -> config = new SubagentConfig(config.maxConcurrent(),
                                parseMax(read(reader, "Per-session maximum (0 disables, unlimited for no limit): ")),
                                bans, config.failoverEnabled(), config.failoverRungs());
                        case "13" -> routes = routes.withDefault(parseRoute(read(reader,
                                "Route ([provider[/model]] [auth=..] [credential=..] [thinking=..], or clear): ")));
                        case "14" -> {
                            String role = read(reader, "Role (or agent type, e.g. general, explore): ");
                            routes = routes.withRole(role, parseRoute(read(reader,
                                    "Route ([provider[/model]] [auth=..] [credential=..] [thinking=..], or clear): ")));
                        }
                        case "15" -> harness = applyHarness(harness, "session-budget",
                                read(reader, "Session total budget in tokens (unlimited for no limit): "));
                        case "16" -> {
                            List<String> chosen = parsePreload(read(reader,
                                    "Tool ids, comma-separated (default restores the built-in set): "));
                            preloadTools = chosen == null ? SubagentToolPreload.DEFAULT_TOOLS : chosen;
                            preloadChanged = true;
                        }
                        case "17" -> {
                            String runtime = WorkerAgentsMd.parseRuntime(read(reader,
                                    "Agent runtime (" + String.join(", ", WorkerAgentsMd.RUNTIMES) + "): "));
                            String mode = WorkerAgentsMd.parseMode(read(reader,
                                    "AGENTS.md (" + String.join(", ", WorkerAgentsMd.MODES) + "): "));
                            if (WorkerAgentsMd.AUTO.equals(mode)) agentsMd.remove(runtime); else agentsMd.put(runtime, mode);
                            agentsMdChanged.put(runtime, mode);
                        }
                        case "18" -> {
                            String runtime = WorkerAgentsMd.parseRuntime(read(reader,
                                    "Agent runtime (" + String.join(", ", WorkerVendorPrompt.REPLACEABLE) + "): "));
                            if (!WorkerVendorPrompt.REPLACEABLE.contains(runtime)) {
                                throw new IllegalArgumentException("vendor-prompt applies to: "
                                        + String.join(", ", WorkerVendorPrompt.REPLACEABLE));
                            }
                            String mode = WorkerVendorPrompt.parseMode(read(reader,
                                    "Vendor prompt (" + String.join(", ", WorkerVendorPrompt.MODES) + "): "));
                            if (WorkerVendorPrompt.REPLACE.equals(mode)) vendorPrompt.remove(runtime); else vendorPrompt.put(runtime, mode);
                            vendorPromptChanged.put(runtime, mode);
                        }
                        case "19" -> harness = applyHarness(harness, "cost-budget",
                                read(reader, "Cost budget in USD (off or 0 for no limit): "));
                        default -> throw new IllegalArgumentException("Choose 0 through 19.");
                    }
                    notice = "Unsaved changes; choose 5 to save or 0 to cancel.";
                } catch (IllegalArgumentException e) { notice = e.getMessage(); }
            }
        } catch (UserInterruptException | EndOfFileException ignored) {
            // Cancel without saving.
        } finally { closePage.run(); }
    }

    public static void failoverWizard(LineReader reader, Path path, ChatConfig current,
                                      BiConsumer<String, List<String>> page, Runnable closePage) throws IOException {
        try {
            SubagentConfig config = SubagentConfig.load(path);
            var draft = FailoverConfigWizard.edit(reader, config.failoverEnabled(), config.failoverRungs(), current, page);
            if (draft != null) new SubagentConfig(config.maxConcurrent(), config.maxConcurrentPerSession(),
                    config.bannedModels(), draft.enabled(), draft.rungs()).save(path);
        } finally { closePage.run(); }
    }

    private static String read(LineReader reader, String prompt) {
        String value = reader.readLine(prompt);
        if (value == null) throw new EndOfFileException();
        return value.strip();
    }
}
