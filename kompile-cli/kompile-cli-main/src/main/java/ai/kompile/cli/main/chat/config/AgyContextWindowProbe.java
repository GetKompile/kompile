/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.agent.acp.AgyAcpSession;
import ai.kompile.cli.main.chat.agent.SubprocessAgentRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Zero-prompt, read-only ACP context window probe for the Antigravity ({@code agy}) / Gemini
 * native route.
 *
 * <p>{@code agy models} prints only {@code slug\tDisplay Label} with no context window metadata.
 * Antigravity's ACP server ({@code agy acp}) reports every offered model in {@code session/new}
 * and immediately pushes {@code session/update} ({@code usage_update: {used, size}}) both after
 * {@code session/new} and whenever {@code session/set_config_option} switches to a model with a
 * different context window — without sending any prompt or consuming quota.</p>
 */
final class AgyContextWindowProbe {

    private static final long PROBE_BUDGET_MS = 15_000L;
    private static final long INITIAL_USAGE_WAIT_MS = 2_000L;
    private static final long SWITCH_COMMANDS_WAIT_MS = 250L;
    private static final long SWITCH_USAGE_GRACE_MS = 60L;

    /** Test seam: replaces live {@code agy acp} execution in discovery/resolver unit tests. */
    private static volatile Function<ChatConfig.AgyLogin, ProbeResult> testProber;

    record ProbeResult(List<LiveModelDiscovery.Model> models, String problem) {
        ProbeResult {
            models = models == null ? List.of() : List.copyOf(models);
        }

        boolean isUsable() {
            return !models.isEmpty();
        }
    }

    private AgyContextWindowProbe() {}

    static void setTestProber(Function<ChatConfig.AgyLogin, ProbeResult> prober) {
        testProber = prober;
    }

    /** Probe all models and live context windows on {@code login} (null = agy's own sign-in). */
    static ProbeResult probe(ChatConfig.AgyLogin login) {
        Function<ChatConfig.AgyLogin, ProbeResult> override = testProber;
        if (override != null) {
            ProbeResult result = override.apply(login);
            return result == null ? new ProbeResult(List.of(), null) : result;
        }
        return probe(login, null, null, Map.of());
    }

    /** Probe against an explicit binary/working directory/environment (used by hermetic tests). */
    static ProbeResult probe(ChatConfig.AgyLogin login, String binaryOverride,
                             Path workingDirectoryOverride, Map<String, String> extraEnv) {
        String binary = binaryOverride != null && !binaryOverride.isBlank()
                ? binaryOverride
                : SubprocessAgentRunner.resolveAgentBinary("agy");
        if (binary == null || binary.isBlank()) {
            return new ProbeResult(List.of(), "The 'agy' CLI is not installed or not on PATH");
        }
        Path workDir = workingDirectoryOverride;
        if (workDir == null) {
            workDir = KompileHome.runtimeDirectory().toPath().resolve("agy-probe");
            try {
                Files.createDirectories(workDir);
            } catch (IOException e) {
                workDir = Path.of(".").toAbsolutePath().normalize();
            }
        }
        String identity = "agy-context-probe|" + AgyCliClient.loginIdentity(login);
        AgyAcpSession.Launch launch = new AgyAcpSession.Launch(
                binary,
                List.of("acp"),
                workDir,
                environment -> {
                    if (extraEnv != null) {
                        environment.putAll(extraEnv);
                    }
                    AgyCliClient.applyLogin(environment, login);
                    VendorUsageService.AGY_NON_INTERACTIVE_GUI_ENVIRONMENT.forEach(environment::remove);
                    environment.put("CI", "true");
                    environment.put("GEMINI_CLI_TRUST_WORKSPACE", "true");
                    return List.of();
                },
                identity,
                true,
                List.of(),
                null);

        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PROBE_BUDGET_MS);
        try (AgyAcpSession session = new AgyAcpSession()) {
            session.open(launch, null);
            AgyAcpSession.ContextUsage initialUsage = session.awaitContextUsage(
                    Math.min(INITIAL_USAGE_WAIT_MS, remainingMs(deadlineNanos)));
            int currentWindow = toContextWindow(initialUsage);

            List<AgyAcpSession.ModelEntry> entries = session.availableModelEntries();
            List<String> families = session.configModelOptions();
            String initialOption = session.currentModelOption();
            String initialModel = session.currentModel();

            Map<String, Integer> familyWindows = new LinkedHashMap<>();
            Map<String, Integer> directWindows = new LinkedHashMap<>();
            if (currentWindow > 0) {
                if (initialOption != null && !initialOption.isBlank()) {
                    familyWindows.put(initialOption, currentWindow);
                }
                if (initialModel != null && !initialModel.isBlank()) {
                    directWindows.put(initialModel, currentWindow);
                }
            }

            // Probe each distinct model family option once; effort variants share the family window.
            for (String family : families) {
                if (family == null || family.isBlank()) continue;
                if (family.equals(initialOption) && familyWindows.containsKey(family)) continue;
                if (remainingMs(deadlineNanos) <= 0) break;
                currentWindow = switchAndReadWindow(session, family, currentWindow, deadlineNanos);
                if (currentWindow > 0) {
                    familyWindows.put(family, currentWindow);
                }
            }

            List<LiveModelDiscovery.Model> models = new ArrayList<>();
            if (!entries.isEmpty()) {
                for (AgyAcpSession.ModelEntry entry : entries) {
                    String id = entry.id();
                    int window = resolveWindowForModel(id, familyWindows, directWindows);
                    if (window <= 0 && remainingMs(deadlineNanos) > 0) {
                        currentWindow = switchAndReadWindow(session, id, currentWindow, deadlineNanos);
                        if (currentWindow > 0) {
                            window = currentWindow;
                            directWindows.put(id, window);
                        }
                    }
                    boolean hasLabel = entry.name() != null && !entry.name().isBlank();
                    List<String> variants = hasLabel ? List.of(id) : List.of();
                    Map<String, String> labels = hasLabel ? Map.of(id, entry.name().trim()) : Map.of();
                    models.add(new LiveModelDiscovery.Model(id, variants, labels, "", false, "", window, 0));
                }
            } else if (!families.isEmpty()) {
                for (String family : families) {
                    models.add(new LiveModelDiscovery.Model(
                            family, List.of(), Map.of(), "", false, "", familyWindows.getOrDefault(family, 0), 0));
                }
            }
            return new ProbeResult(models, null);
        } catch (AgyAcpSession.NotStartedException e) {
            return new ProbeResult(List.of(), e.getMessage());
        }
    }

    private static int switchAndReadWindow(AgyAcpSession session, String target,
                                           int currentWindow, long deadlineNanos) {
        if (target.equals(session.currentModel()) || target.equals(session.currentModelOption())) {
            int existing = toContextWindow(session.contextUsage());
            return existing > 0 ? existing : currentWindow;
        }
        long prevUsage = session.usageUpdateSequence();
        long prevCmd = session.availableCommandsSequence();
        long selectBudget = remainingMs(deadlineNanos);
        if (selectBudget <= 0) return currentWindow;
        try {
            session.selectOption("model", target, selectBudget);
        } catch (AgyAcpSession.NotStartedException ignored) {
            return currentWindow;
        }
        long budget = remainingMs(deadlineNanos);
        if (budget <= 0) return currentWindow;
        AgyAcpSession.ContextUsage usage = session.awaitModelSwitchUsage(
                prevUsage, prevCmd,
                Math.min(SWITCH_COMMANDS_WAIT_MS, budget),
                Math.min(SWITCH_USAGE_GRACE_MS, budget));
        int window = toContextWindow(usage);
        return window > 0 ? window : currentWindow;
    }

    /** Match a selectable model slug to its direct window or longest matching family option prefix. */
    static int resolveWindowForModel(String modelId, Map<String, Integer> familyWindows,
                                     Map<String, Integer> directWindows) {
        if (modelId == null || modelId.isBlank()) return 0;
        Integer direct = directWindows.get(modelId);
        if (direct != null && direct > 0) return direct;
        Integer exactFamily = familyWindows.get(modelId);
        if (exactFamily != null && exactFamily > 0) return exactFamily;
        String bestFamily = null;
        int bestWindow = 0;
        for (Map.Entry<String, Integer> entry : familyWindows.entrySet()) {
            String family = entry.getKey();
            Integer window = entry.getValue();
            if (family == null || family.isBlank() || window == null || window <= 0) continue;
            if (modelId.startsWith(family + "-")
                    && (bestFamily == null || family.length() > bestFamily.length())) {
                bestFamily = family;
                bestWindow = window;
            }
        }
        return bestWindow;
    }

    static int toContextWindow(AgyAcpSession.ContextUsage usage) {
        if (usage == null || usage.contextWindowTokens() <= 0L) return 0;
        return (int) Math.min(usage.contextWindowTokens(), Integer.MAX_VALUE);
    }

    private static long remainingMs(long deadlineNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    }
}
