/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.util.NativeCliProcess;
import ai.kompile.cli.main.chat.agent.HarnessInstaller;
import ai.kompile.cli.main.chat.agent.SubprocessAgentRunner;
import ai.kompile.core.agent.AgentProvider;
import ai.kompile.core.agent.CliAgentRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Fetches model and vendor-native thinking capabilities from the selected vendor.
 *
 * <p>No model ids or thinking values are stored here. Native agents expose their
 * own discovery command; API vendors expose their own model endpoint.</p>
 */
public final class LiveModelDiscovery {
    static final long PROCESS_TIMEOUT_SECONDS = 20;
    private static final int MAX_NATIVE_OUTPUT_CHARS = 4 * 1024 * 1024;
    private static final ObjectMapper MAPPER = ai.kompile.cli.common.util.JsonUtils.standardMapper();

    private LiveModelDiscovery() {
    }

    public record Variant(String value, String label, String description) {
        public Variant(String value, String label) {
            this(value, label, "");
        }

        public Variant {
            value = value == null ? "" : value.trim();
            label = label == null || label.isBlank() ? value : label.trim();
            description = description == null ? "" : description.trim();
        }
    }

    public record Model(
            String id,
            List<String> variants,
            Map<String, String> variantLabels,
            String defaultVariant,
            boolean reasoningMandatory,
            String capabilitySource,
            int contextWindow,
            int maxOutputTokens) {
        public Model(String id, List<String> variants, Map<String, String> variantLabels,
                     String defaultVariant, boolean reasoningMandatory, String capabilitySource) {
            this(id, variants, variantLabels, defaultVariant, reasoningMandatory, capabilitySource, 0, 0);
        }

        public Model(String id, List<String> variants) {
            this(id, variants, Map.of(), "", false, "");
        }

        public Model(
                String id,
                List<String> variants,
                Map<String, String> variantLabels,
                String defaultVariant) {
            this(id, variants, variantLabels, defaultVariant, false, "");
        }

        public Model {
            id = id == null ? "" : id.trim();
            variants = variants == null ? List.of() : List.copyOf(variants);
            Map<String, String> labels = new LinkedHashMap<>();
            if (variantLabels != null) {
                variantLabels.forEach((value, label) -> {
                    if (value != null && !value.isBlank()
                            && label != null && !label.isBlank()) {
                        labels.put(value, label.trim());
                    }
                });
            }
            variantLabels = Map.copyOf(labels);
            defaultVariant = defaultVariant == null ? "" : defaultVariant.trim();
            capabilitySource = capabilitySource == null ? "" : capabilitySource.trim();
            contextWindow = Math.max(0, contextWindow);
            maxOutputTokens = Math.max(0, maxOutputTokens);
        }

        public List<Variant> thinkingVariants() {
            return variants.stream()
                    .map(value -> new Variant(value, variantLabels.getOrDefault(value, value)))
                    .toList();
        }
    }

    private static final class ModelBuilder {
        private final String id;
        private final LinkedHashSet<String> variants = new LinkedHashSet<>();
        private final Map<String, String> labels = new LinkedHashMap<>();
        private String defaultVariant = "";
        private boolean reasoningMandatory;
        private String capabilitySource = "";
        private int contextWindow;
        private int maxOutputTokens;

        private ModelBuilder(String id) {
            this.id = id;
        }

        private void addVariant(String value, String label) {
            if (value == null || value.isBlank()) {
                return;
            }
            String normalized = value.trim();
            variants.add(normalized);
            if (label != null && !label.isBlank()) {
                labels.put(normalized, label.trim());
            }
        }

        private Model build() {
            return new Model(
                    id,
                    List.copyOf(variants),
                    labels,
                    defaultVariant,
                    reasoningMandatory,
                    capabilitySource,
                    contextWindow,
                    maxOutputTokens);
        }
    }

    /** Discover models from a native provider-owned command. */
    static List<Model> discoverNative(String provider) {
        return discoverNative(provider, environment -> { });
    }

    /** As {@link #discoverNative(String)}, with the listing process's environment adjusted first. */
    static List<Model> discoverNative(String provider, Consumer<Map<String, String>> environment) {
        return listNative(provider, environment).models();
    }

    /**
     * A native catalog read: the models, or (when there are none) why — the CLI's exit and
     * the tail of what it printed, so a failure names its cause instead of a generic hint.
     */
    record NativeListing(List<Model> models, String problem) {
        NativeListing {
            models = models == null ? List.of() : List.copyOf(models);
        }
    }

    static NativeListing listNative(String provider, Consumer<Map<String, String>> environment) {
        AgentProvider agent = findAgent(provider);
        if (agent == null || agent.getModelListCommand() == null
                || agent.getModelListCommand().isEmpty()) {
            return new NativeListing(List.of(), "no model-list command is registered for " + provider);
        }
        return listNative(agent, environment);
    }

    /** The last few lines a CLI printed, bounded, for a failure message. */
    static String outputTail(String output) {
        if (output == null || output.isBlank()) return "it printed nothing";
        List<String> lines = output.strip().lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
        String tail = String.join(" | ", lines.subList(Math.max(0, lines.size() - 4), lines.size()));
        return tail.length() > 400 ? "…" + tail.substring(tail.length() - 400) : tail;
    }

    /**
     * Parse Antigravity's {@code agy models} listing: one model per line as
     * {@code slug\tDisplay Label} (verified against the installed CLI, e.g.
     * {@code gemini-3.8-flash-high\tGemini 3.8 Flash (High)}). The slug is the
     * {@code --model} value; the label annotates the picker. Slugs carry no
     * {@code provider/} prefix, so the generic {@link #parseNativeOutput} line
     * match never fires for them — this parser owns agy's format.
     */
    static List<Model> parseAgyModelsOutput(String output) {
        Map<String, ModelBuilder> models = new LinkedHashMap<>();
        for (String line : output == null ? new String[0] : output.split("\\R")) {
            String value = line.trim();
            if (value.isEmpty() || value.startsWith("Fetching")) {
                continue;
            }
            int tab = value.indexOf('\t');
            if (tab <= 0) {
                continue;
            }
            String slug = value.substring(0, tab).trim();
            String label = value.substring(tab + 1).trim();
            if (slug.isEmpty() || slug.contains(" ")) {
                continue;
            }
            ModelBuilder model = models.computeIfAbsent(slug, ModelBuilder::new);
            if (!label.isEmpty()) {
                model.addVariant(slug, label);
            }
        }
        return models.values().stream()
                .map(ModelBuilder::build)
                .toList();
    }

    /**
     * Claude Code's own model catalog for the Claude Code route: the rows its
     * model picker shows, each {@code value} exactly what {@code --model}
     * accepts, with the effort levels Claude Code reports for that model.
     * Flow: `claude auth status` gate first (not logged in → null +
     * authNotice); logged in → the stream-json {@code initialize} handshake
     * (the Agent SDK's supportedModels()). The handshake sends no user
     * message, so no model turn runs. Kompile never reads Claude Code's own
     * credentials.
     */
    static List<Model> discoverClaudeCliModels() {
        return discoverClaudeCliModels(null, null, null);
    }

    /**
     * Same as {@link #discoverClaudeCliModels()}, run as a chat whose selected
     * Claude Code credential has {@code setupToken} (null: Claude Code's own
     * login), with two optional sinks: {@code authNotice} fires only when the
     * route is logged out; {@code listingError} fires when it is logged in but
     * the catalog could not be read (Claude Code's own error text when it gave one).
     */
    static List<Model> discoverClaudeCliModels(String setupToken, Consumer<String> authNotice,
            Consumer<String> listingError) {
        String binary = claudeBinary();
        if (binary == null) {
            if (listingError != null) {
                listingError.accept("No claude agent is registered.");
            }
            return List.of();
        }
        if (!claudeCodeLogin(setupToken).loggedIn()) {
            if (authNotice != null) {
                authNotice.accept("claude is not logged in.");
            }
            return null;
        }
        ClaudeCatalog catalog = parseClaudeInitializeResponse(
                runCaptured(claudeCatalogCommand(binary), CLAUDE_INITIALIZE_REQUEST, setupToken));
        if (catalog.models().isEmpty() && listingError != null) {
            listingError.accept(catalog.error());
        }
        return catalog.models();
    }

    /** The control request Claude Code answers with its session catalog (models, effort levels). */
    private static final String CLAUDE_INITIALIZE_REQUEST =
            "{\"type\":\"control_request\",\"request_id\":\"kompile-model-discovery\","
                    + "\"request\":{\"subtype\":\"initialize\"}}\n";

    /**
     * A headless Claude Code session that only answers the initialize handshake:
     * MCP servers are not started (--strict-mcp-config with no --mcp-config)
     * and nothing is saved to Claude Code's session history. Never --bare,
     * which ignores the claude.ai login.
     */
    static List<String> claudeCatalogCommand(String binary) {
        return List.of(binary, "-p",
                "--input-format", "stream-json",
                "--output-format", "stream-json", "--verbose",
                "--strict-mcp-config", "--no-session-persistence");
    }

    /** Claude Code's catalog, or the reason it could not be read. */
    record ClaudeCatalog(List<Model> models, String error) {
        ClaudeCatalog {
            models = models == null ? List.of() : List.copyOf(models);
            error = error == null ? "" : error;
        }
    }

    /**
     * Parse the initialize {@code control_response}: {@code models[]} rows as
     * Claude Code serves them ({@code value} goes to {@code --model},
     * {@code supportedEffortLevels} to {@code --effort}). Rows Claude Code
     * marks disabled are skipped; nothing is invented.
     */
    static ClaudeCatalog parseClaudeInitializeResponse(String output) {
        for (JsonNode event : jsonObjects(output)) {
            if (!"control_response".equals(event.path("type").asText())) {
                continue;
            }
            JsonNode response = event.path("response");
            if (!"success".equals(response.path("subtype").asText())) {
                String error = response.path("error").asText("");
                return new ClaudeCatalog(List.of(), "Claude Code rejected the model catalog request"
                        + (error.isBlank() ? "." : ": " + error));
            }
            Map<String, Model> models = new LinkedHashMap<>();
            for (JsonNode row : response.path("response").path("models")) {
                String value = row.path("value").asText("").trim();
                if (value.isEmpty() || row.path("disabled").asBoolean(false)) {
                    continue;
                }
                ModelBuilder model = new ModelBuilder(value);
                addContextMetadata(row, model, "claude");
                for (JsonNode effort : row.path("supportedEffortLevels")) {
                    model.addVariant(effort.asText(""), capitalize(effort.asText("")));
                }
                if (!model.variants.isEmpty()) {
                    model.capabilitySource = "native:claude initialize";
                }
                models.putIfAbsent(value, model.build());
            }
            return new ClaudeCatalog(List.copyOf(models.values()),
                    models.isEmpty() ? "Claude Code reported no available models." : "");
        }
        String detail = trimToMeaningful(output);
        return new ClaudeCatalog(List.of(), "Claude Code did not answer the model catalog request"
                + (detail.isBlank() ? "." : ": " + detail));
    }

    /** The registered claude CLI binary (downloading it in-harness on first use if needed), or null if unregistered. */
    static String claudeBinary() {
        AgentProvider agent = CliAgentRegistry.loadAll().stream()
                .filter(candidate -> "claude".equalsIgnoreCase(candidate.getCommand())
                        || "claude".equalsIgnoreCase(candidate.getName()))
                .findFirst()
                .orElse(null);
        if (agent == null) {
            return null;
        }
        String command = agent.getCommand() == null || agent.getCommand().isBlank()
                ? "claude" : agent.getCommand();
        return resolveCliExecutable(
                command,
                SubprocessAgentRunner::resolveAgentBinary,
                name -> HarnessInstaller.ensureInstalled(name, System.out::println));
    }

    static String resolveCliExecutable(
            String command,
            Function<String, String> binaryResolver,
            Function<String, String> autoInstaller) {
        if (command == null || command.isBlank()) {
            return command;
        }
        String resolved = binaryResolver.apply(command);
        if (resolved == null && autoInstaller != null) {
            resolved = autoInstaller.apply(command);
        }
        return resolved != null && !resolved.isBlank() ? resolved : command;
    }

    static List<String> resolvedModelListCommand(
            AgentProvider agent,
            Function<String, String> binaryResolver,
            Function<String, String> autoInstaller) {
        List<String> command = new ArrayList<>(agent.getModelListCommand());
        if (!command.isEmpty()) {
            command.set(0, resolveCliExecutable(command.get(0), binaryResolver, autoInstaller));
        }
        return List.copyOf(command);
    }

    /**
     * Non-secret fields of `claude auth status`: whether and how Claude Code is
     * signed in, as seen by the Claude Code route (which runs without
     * ANTHROPIC_API_KEY). Never carries a token.
     */
    public record ClaudeCodeLogin(boolean loggedIn, String authMethod, String subscriptionType,
                                  boolean apiKeyEnvironmentIgnored) {
        /** authMethod value when the route runs on the chat's selected stored setup token. */
        public static final String MANAGED_AUTH_METHOD = "Kompile-managed setup token";

        /** The route runs on a stored claude-code credential, not the CLI's own login. */
        public boolean managed() {
            return MANAGED_AUTH_METHOD.equals(authMethod);
        }

        /** One user-facing line stating exactly which login the Claude Code route uses. */
        public String describe() {
            if (!loggedIn) {
                return "Claude Code is not logged in on this machine. Run `claude auth login` "
                        + "in a terminal, or use /auth (Anthropic → OAuth) to sign in with a "
                        + "setup token and select it.";
            }
            if (managed()) {
                return "Claude Code runs on the selected " + authMethod
                        + ", set as CLAUDE_CODE_OAUTH_TOKEN on this chat's claude process."
                        + (apiKeyEnvironmentIgnored
                        ? " ANTHROPIC_API_KEY is ignored here; it belongs to the Anthropic API-key route." : "");
            }
            List<String> details = new ArrayList<>();
            if (authMethod != null && !authMethod.isBlank()) details.add(authMethod);
            if (subscriptionType != null && !subscriptionType.isBlank()) {
                details.add(subscriptionType + " subscription");
            }
            return "Claude Code login verified" + (details.isEmpty() ? "" : " (" + String.join(", ", details) + ")")
                    + " — no setup token is selected, so Claude Code uses its own login."
                    + (apiKeyEnvironmentIgnored
                    ? " ANTHROPIC_API_KEY is ignored here; it belongs to the Anthropic API-key route." : "");
        }
    }

    private static final Supplier<ClaudeCodeLogin> CLAUDE_AUTH_STATUS =
            () -> {
                String binary = claudeBinary();
                return parseClaudeAuthStatus(
                        binary == null ? "" : runCaptured(List.of(binary, "auth", "status")),
                        hasText(System.getenv("ANTHROPIC_API_KEY")));
            };

    private static volatile Supplier<ClaudeCodeLogin> claudeCodeLoginProbe = CLAUDE_AUTH_STATUS;

    /** Claude Code's own login, as `claude auth status` reports it. */
    public static ClaudeCodeLogin claudeCodeLogin() {
        return claudeCodeLogin(null);
    }

    /**
     * Login state of a Claude Code route whose selected credential has
     * {@code setupToken} ({@link ChatConfig#resolveClaudeCodeToken()}). Claude Code
     * prefers CLAUDE_CODE_OAUTH_TOKEN over its own login, so a selected token is
     * the login in use; with none, `claude auth status` reports Claude Code's own
     * login. Never reads Claude Code's credential files.
     */
    public static ClaudeCodeLogin claudeCodeLogin(String setupToken) {
        if (setupToken != null) {
            return new ClaudeCodeLogin(true, ClaudeCodeLogin.MANAGED_AUTH_METHOD, null,
                    hasText(System.getenv("ANTHROPIC_API_KEY")));
        }
        return claudeCodeLoginProbe.get();
    }

    /** Test seam: replace the ambient `claude auth status` probe; null restores the real one. */
    public static void useClaudeCodeLoginProbe(Supplier<ClaudeCodeLogin> probe) {
        claudeCodeLoginProbe = probe == null ? CLAUDE_AUTH_STATUS : probe;
    }

    /** Parse `claude auth status` JSON (warnings may precede it); unreadable output is logged out. */
    static ClaudeCodeLogin parseClaudeAuthStatus(String output, boolean apiKeyEnvironmentIgnored) {
        int start = output == null ? -1 : output.indexOf('{');
        int end = output == null ? -1 : output.lastIndexOf('}');
        if (start < 0 || end < start) {
            return new ClaudeCodeLogin(false, null, null, apiKeyEnvironmentIgnored);
        }
        try {
            JsonNode status = MAPPER.readTree(output.substring(start, end + 1));
            return new ClaudeCodeLogin(status.path("loggedIn").asBoolean(false),
                    status.path("authMethod").asText(null),
                    status.path("subscriptionType").asText(null),
                    apiKeyEnvironmentIgnored);
        } catch (IOException e) {
            return new ClaudeCodeLogin(false, null, null, apiKeyEnvironmentIgnored);
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /** First non-warning, non-event line of CLI output, trimmed to a user-presentable size. */
    private static String trimToMeaningful(String output) {
        if (output == null) return "";
        for (String line : output.split("\\R")) {
            String value = line.trim();
            if (!value.isBlank() && !value.startsWith("Warning:")
                    && !value.startsWith("[claude-code:") && !value.startsWith("{")) {
                return value.length() > 200 ? value.substring(0, 200) + "..." : value;
            }
        }
        return "";
    }

    /** Run one command to completion with stdin on the null device, capturing merged stdout+stderr. */
    private static String runCaptured(List<String> command) {
        return runCaptured(command, null, null);
    }

    /**
     * Run one command to completion, capturing merged stdout+stderr. When
     * {@code input} is given it is written to stdin, which is then closed. A
     * {@code setupToken} is set as the process's CLAUDE_CODE_OAUTH_TOKEN, as the
     * chat's own claude process gets it. A timeout or spawn failure comes back as
     * its reason, so callers can show why a probe produced nothing.
     */
    private static String runCaptured(List<String> command, String input, String setupToken) {
        Process process = null;
        ExecutorService readerExecutor = null;
        Future<String> outputTask = null;
        try {
            ProcessBuilder builder = ClaudeCliClient.withSetupToken(ClaudeCliClient.withoutApiKeyEnvironment(
                            NativeCliProcess.processBuilder(List.copyOf(command), null))
                    .redirectErrorStream(true), setupToken);
            if (input != null) {
                builder.redirectInput(ProcessBuilder.Redirect.PIPE);
            }
            process = builder.start();
            if (input != null) {
                try (OutputStream stdin = process.getOutputStream()) {
                    stdin.write(input.getBytes(StandardCharsets.UTF_8));
                } catch (IOException exitedEarly) {
                    // The process ended before reading stdin; its output says why.
                }
            }
            Process running = process;
            readerExecutor = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "claude-probe-reader");
                thread.setDaemon(true);
                return thread;
            });
            outputTask = readerExecutor.submit(() -> {
                StringBuilder collected = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        running.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] buffer = new char[8192];
                    int read;
                    while ((read = reader.read(buffer)) >= 0) {
                        if (collected.length() >= MAX_NATIVE_OUTPUT_CHARS) continue;
                        collected.append(buffer, 0, read);
                    }
                }
                return collected.toString();
            });
            if (!process.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
                return "claude did not finish within " + PROCESS_TIMEOUT_SECONDS + " seconds.";
            }
            return outputTask.get(2, TimeUnit.SECONDS);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                return "";
            }
            return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            if (process != null) {
                try { process.getInputStream().close(); } catch (IOException ignored) { }
            }
            if (outputTask != null && !outputTask.isDone()) outputTask.cancel(true);
            if (readerExecutor != null) {
                readerExecutor.shutdownNow();
                try {
                    readerExecutor.awaitTermination(1, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static AgentProvider findAgent(String provider) {
        if (provider == null || provider.isBlank()) {
            return null;
        }
        return CliAgentRegistry.loadAll().stream()
                .filter(agent -> provider.equalsIgnoreCase(agent.getCommand())
                        || provider.equalsIgnoreCase(agent.getName()))
                .findFirst()
                .orElse(null);
    }

    private static NativeListing listNative(AgentProvider agent,
                                            Consumer<Map<String, String>> environment) {
        Process process = null;
        ExecutorService readerExecutor = null;
        Future<String> outputTask = null;
        AtomicBoolean outputOverflow = new AtomicBoolean(false);
        try {
            List<String> resolvedCommand = resolvedModelListCommand(
                    agent,
                    SubprocessAgentRunner::resolveAgentBinary,
                    name -> HarnessInstaller.ensureInstalled(name, System.out::println));
            ProcessBuilder builder = NativeCliProcess.processBuilder(resolvedCommand, null)
                    .redirectErrorStream(true);
            environment.accept(builder.environment());
            process = builder.start();
            Process running = process;
            readerExecutor = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "provider-model-list-reader");
                thread.setDaemon(true);
                return thread;
            });
            outputTask = readerExecutor.submit(() -> {
                StringBuilder collected = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        running.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] buffer = new char[8192];
                    int read;
                    while ((read = reader.read(buffer)) >= 0) {
                        if (read == 0) continue;
                        if (collected.length() >= MAX_NATIVE_OUTPUT_CHARS) {
                            outputOverflow.set(true);
                            continue;
                        }
                        int retained = Math.min(read,
                                MAX_NATIVE_OUTPUT_CHARS - collected.length());
                        collected.append(buffer, 0, retained);
                        if (retained < read) outputOverflow.set(true);
                    }
                }
                return collected.toString();
            });
            String listing = String.join(" ", agent.getModelListCommand());
            if (!process.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
                return new NativeListing(List.of(), "`" + listing + "` did not finish within "
                        + PROCESS_TIMEOUT_SECONDS + "s");
            }
            int exit = process.exitValue();
            String retainedOutput = outputTask.get(2, TimeUnit.SECONDS);
            if (exit != 0) {
                return new NativeListing(List.of(), "`" + listing + "` exited " + exit + ": " + outputTail(retainedOutput));
            }
            if (outputOverflow.get()) {
                return new NativeListing(List.of(), "`" + listing + "` printed more than "
                        + MAX_NATIVE_OUTPUT_CHARS + " characters");
            }
            String command = agent.getCommand() == null ? "" : agent.getCommand().toLowerCase(Locale.ROOT);
            String name = agent.getName() == null ? "" : agent.getName().toLowerCase(Locale.ROOT);
            List<Model> models = command.contains("agy") || name.contains("agy") || command.contains("antigravity")
                    ? parseAgyModelsOutput(retainedOutput) : parseNativeOutput(retainedOutput);
            return new NativeListing(models, models.isEmpty()
                    ? "`" + listing + "` listed no models: " + outputTail(retainedOutput) : null);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return new NativeListing(List.of(), "the model listing could not run: " + e.getMessage());
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            if (process != null) {
                try { process.getInputStream().close(); } catch (IOException ignored) { }
            }
            if (outputTask != null && !outputTask.isDone()) outputTask.cancel(true);
            if (readerExecutor != null) {
                readerExecutor.shutdownNow();
                try {
                    readerExecutor.awaitTermination(1, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    static List<Model> parseNativeOutput(String output) {
        Map<String, ModelBuilder> models = new LinkedHashMap<>();
        for (String line : output == null ? new String[0] : output.split("\\R")) {
            String value = line.trim();
            if (value.matches("[^\\s/]+/[^\\s/]+")) {
                models.computeIfAbsent(value, ModelBuilder::new);
            }
        }

        for (JsonNode node : jsonObjects(output)) {
            String id = node.path("id").asText(null);
            if (id == null || id.isBlank()) {
                continue;
            }
            String provider = node.path("providerID").asText(null);
            String modelId = id.contains("/") || provider == null || provider.isBlank()
                    ? id : provider + "/" + id;
            ModelBuilder model = models.computeIfAbsent(modelId, ModelBuilder::new);
            addCapabilityMetadata(node, model, "opencode");
        }

        return models.values().stream()
                .map(ModelBuilder::build)
                .toList();
    }

    static List<Model> parseHttpModels(String body, String provider) {
        ProviderModelCatalogs.Descriptor descriptor = ProviderModelCatalogs.find(provider);
        return parseHttpModels(
                body,
                provider,
                descriptor == null ? "STANDARD" : descriptor.responseProfile(),
                descriptor == null ? List.of() : descriptor.idFields());
    }

    static List<Model> parseHttpModels(
            String body,
            String provider,
            String responseProfile) {
        return parseHttpModels(body, provider, responseProfile, List.of());
    }

    static List<Model> parseHttpModels(
            String body,
            String provider,
            String responseProfile,
            List<String> idFields) {
        String vendor = provider == null ? "" : provider.trim().toLowerCase(Locale.ROOT);
        String profile = responseProfile == null
                ? "STANDARD" : responseProfile.trim().toUpperCase(Locale.ROOT);
        if (!"GEMINI".equals(profile)) {
            return parseHttpModelsBody(body, vendor, profile, idFields);
        }
        try {
            JsonNode root = MAPPER.readTree(body);
            JsonNode values = root.isArray() ? root : root.path("data");
            if (!values.isArray()) {
                values = root.path("models");
            }
            if (!values.isArray()) {
                values = root.path("result").path("models");
            }
            if (!values.isArray()) {
                return List.of();
            }
            ArrayNode filtered = MAPPER.createArrayNode();
            for (JsonNode value : values) {
                JsonNode methods = value.path("supportedGenerationMethods");
                if (!value.has("supportedGenerationMethods") || supportsGenerateContent(methods)) {
                    filtered.add(value);
                }
            }
            return parseHttpModelsBody(
                    MAPPER.writeValueAsString(filtered), vendor, profile, idFields);
        } catch (Exception ignored) {
            return parseHttpModelsBody(body, vendor, profile, idFields);
        }
    }

    private static boolean supportsGenerateContent(JsonNode methods) {
        if (!methods.isArray()) {
            return false;
        }
        for (JsonNode method : methods) {
            if ("generateContent".equals(method.asText())) {
                return true;
            }
        }
        return false;
    }

    static List<Model> parseHttpModels(String body) {
        return parseHttpModelsBody(body, "", "STANDARD", List.of());
    }

    private static List<Model> parseHttpModelsBody(
            String body,
            String vendor,
            String responseProfile,
            List<String> idFields) {
        if (body == null || body.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = MAPPER.readTree(body);
            JsonNode values = root.isArray() ? root : root.path("data");
            if (!values.isArray()) {
                values = root.path("models");
            }
            if (!values.isArray()) {
                values = root.path("result").path("models");
            }
            if (!values.isArray()) {
                return List.of();
            }

            Map<String, ModelBuilder> models = new LinkedHashMap<>();
            for (JsonNode value : values) {
                if ("CODEX".equals(responseProfile)
                        && value.hasNonNull("visibility")
                        && !"list".equalsIgnoreCase(value.path("visibility").asText())) {
                    continue;
                }
                if ("GITHUB_COPILOT".equals(responseProfile)
                        && !copilotPickerModel(value)) {
                    continue;
                }
                // Gemini exposes baseModelId alongside name=models/{id}; the base id
                // is the identifier accepted by generateContent and is therefore the
                // useful selectable value. Other vendors expose id/model directly.
                String id = idFields == null || idFields.isEmpty()
                        ? firstText(value, "id", "model", "slug", "baseModelId", "name")
                        : firstConfiguredText(value, idFields);
                if (id == null || id.isBlank()) {
                    continue;
                }
                if (id.startsWith("models/")) {
                    id = id.substring("models/".length());
                }
                ModelBuilder model = models.computeIfAbsent(id, ModelBuilder::new);
                addCapabilityMetadata(value, model, vendor);
            }
            return models.values().stream()
                    .map(ModelBuilder::build)
                    .toList();
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private static String firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            JsonNode candidate = node.path(field);
            if (!candidate.isTextual()) continue;
            String value = candidate.asText(null);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static String firstConfiguredText(JsonNode node, List<String> fields) {
        for (String field : fields) {
            if (field == null || field.isBlank()) continue;
            JsonNode candidate = node.path(field);
            if (!candidate.isTextual()) continue;
            String value = candidate.asText(null);
            if (value != null && !value.isBlank()) return value;
        }
        return null;
    }

    private static boolean copilotPickerModel(JsonNode model) {
        if (!model.path("model_picker_enabled").isBoolean()
                || !model.path("model_picker_enabled").asBoolean()) return false;
        JsonNode type = model.path("capabilities").path("type");
        return type.isTextual() && "chat".equalsIgnoreCase(type.asText());
    }

    private static void addContextMetadata(JsonNode model, ModelBuilder builder, String provider) {
        ModelContextResolver.ModelLimits limits = ProviderContextMetadata.limits(provider, model);
        if (limits.contextWindow() > 0) builder.contextWindow = limits.contextWindow();
        if (limits.maxOutputTokens() > 0) builder.maxOutputTokens = limits.maxOutputTokens();
    }

    private static void addCapabilityMetadata(
            JsonNode model, ModelBuilder builder, String provider) {
        addContextMetadata(model, builder, provider);
        int previousSize = builder.variants.size();
        String vendor = provider == null ? "" : provider.trim().toLowerCase(Locale.ROOT);
        if ("anthropic".equals(vendor)) {
            addAnthropicEffortMetadata(model, builder);
        } else if ("openrouter".equals(vendor)) {
            addOpenRouterReasoningMetadata(model, builder);
        } else if ("radius".equals(vendor)) {
            addRadiusThinkingMetadata(model, builder);
        }

        addVariantNode(model.path("supportedReasoningEfforts"), builder);
        addVariantNode(model.path("supported_reasoning_levels"), builder);
        addVariantNode(model.path("thinking_variants"), builder);
        addVariantNode(model.path("thinkingVariants"), builder);
        addVariantNode(model.path("variants"), builder);
        JsonNode thinkingLabels = model.path("thinking_labels");
        if (!thinkingLabels.isObject()) thinkingLabels = model.path("thinkingLabels");
        if (thinkingLabels.isObject()) {
            thinkingLabels.fields().forEachRemaining(entry -> {
                if (entry.getValue().isTextual() && builder.variants.contains(entry.getKey())) {
                    builder.addVariant(entry.getKey(), entry.getValue().asText());
                }
            });
        }
        JsonNode capabilities = model.path("capabilities");
        if (capabilities.isArray()) {
            for (JsonNode cap : capabilities) {
                String capName = cap.asText("").trim().toLowerCase(Locale.ROOT);
                if ("thinking".equals(capName) || "reasoning".equals(capName)) {
                    builder.addVariant("enabled", "Thinking on");
                    builder.addVariant("disabled", "Thinking off");
                }
            }
        }
        addVariantNode(capabilities.path("variants"), builder);
        addVariantNode(capabilities.path("thinking").path("variants"), builder);
        addVariantNode(capabilities.path("thinking").path("efforts"), builder);
        addVariantNode(capabilities.path("reasoning").path("variants"), builder);
        addVariantNode(capabilities.path("reasoning").path("efforts"), builder);
        addVariantNode(capabilities.path("reasoning_effort"), builder);
        addVariantNode(capabilities.path("reasoningEffort"), builder);

        JsonNode thinking = model.path("thinking");
        addVariantNode(thinking.path("variants"), builder);
        addVariantNode(thinking.path("efforts"), builder);

        JsonNode reasoning = model.path("reasoning");
        addVariantNode(reasoning.path("variants"), builder);
        addVariantNode(reasoning.path("efforts"), builder);

        addVariantNode(model.path("reasoning_effort"), builder);
        addVariantNode(model.path("reasoningEffort"), builder);

        String defaultValue = firstText(model,
                "defaultVariant", "default_variant", "defaultThinking",
                "default_thinking", "defaultReasoningEffort",
                "default_reasoning_effort", "defaultReasoningLevel",
                "default_reasoning_level");
        if (defaultValue == null) {
            defaultValue = firstText(capabilities,
                    "defaultVariant", "default_variant", "defaultValue");
        }
        if (defaultValue == null) {
            defaultValue = firstText(thinking, "defaultVariant", "default_variant", "defaultValue");
        }
        if (defaultValue == null) {
            defaultValue = firstText(reasoning, "defaultVariant", "default_variant", "defaultValue");
        }
        if (defaultValue != null && !defaultValue.isBlank()) {
            builder.defaultVariant = defaultValue.trim();
        }
        if (builder.variants.size() > previousSize) {
            builder.capabilitySource = "opencode".equals(vendor)
                    ? "native:opencode models --verbose"
                    : "live:" + (vendor.isBlank() ? "provider" : vendor) + " model metadata";
        }
    }

    private static void addAnthropicEffortMetadata(JsonNode model, ModelBuilder builder) {
        JsonNode effort = model.path("capabilities").path("effort");
        if (!supported(effort)) {
            return;
        }
        for (String value : List.of("low", "medium", "high", "xhigh", "max")) {
            if (supported(effort.path(value))) {
                builder.addVariant(value, capitalize(value));
            }
        }
    }

    private static void addOpenRouterReasoningMetadata(JsonNode model, ModelBuilder builder) {
        JsonNode reasoning = model.path("reasoning");
        addVariantNode(reasoning.path("supported_efforts"), builder);
        String defaultValue = firstText(reasoning, "default_effort");
        if (defaultValue != null) {
            builder.defaultVariant = defaultValue;
        }
        builder.reasoningMandatory = reasoning.path("mandatory").asBoolean(false);
    }

    private static void addRadiusThinkingMetadata(JsonNode model, ModelBuilder builder) {
        JsonNode levels = model.path("thinkingLevelMap");
        if (!levels.isObject()) return;
        levels.fields().forEachRemaining(entry -> {
            JsonNode mapped = entry.getValue();
            if (mapped != null && mapped.isTextual() && !mapped.asText().isBlank()) {
                builder.addVariant(entry.getKey(), capitalize(entry.getKey()));
            }
        });
    }

    private static boolean supported(JsonNode capability) {
        if (capability == null || capability.isMissingNode() || capability.isNull()) {
            return false;
        }
        return capability.isBoolean()
                ? capability.asBoolean()
                : capability.path("supported").asBoolean(false);
    }

    private static String capitalize(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        return Character.toUpperCase(value.charAt(0)) + value.substring(1);
    }

    private static void addVariantNode(JsonNode values, ModelBuilder builder) {
        if (values == null || values.isMissingNode() || values.isNull()) {
            return;
        }
        if (values.isObject()) {
            values.fields().forEachRemaining(entry -> {
                String value = entry.getKey();
                JsonNode metadata = entry.getValue();
                String label = metadata != null && metadata.isObject()
                        ? firstText(metadata, "label", "displayName", "title") : null;
                builder.addVariant(value, label);
                if (metadata != null && metadata.isObject()) {
                    if (metadata.path("default").asBoolean(false)) {
                        builder.defaultVariant = value;
                    }
                    String nestedDefault = firstText(metadata,
                            "defaultVariant", "default_variant", "defaultValue");
                    if (nestedDefault != null && !nestedDefault.isBlank()) {
                        builder.defaultVariant = nestedDefault.trim();
                    }
                }
            });
            return;
        }
        if (values.isArray()) {
            for (JsonNode value : values) {
                if (value.isTextual()) {
                    builder.addVariant(value.asText(), value.asText());
                    continue;
                }
                if (!value.isObject()) {
                    continue;
                }
                String variant = firstText(
                        value, "value", "id", "key", "name", "reasoningEffort", "effort");
                if (variant == null || variant.isBlank()) {
                    continue;
                }
                String label = firstText(value, "label", "displayName", "title");
                String description = firstText(value, "description");
                if ((label == null || label.isBlank())
                        && description != null && !description.isBlank()) {
                    label = variant + " — " + description;
                }
                builder.addVariant(variant, label);
                if (value.path("default").asBoolean(false)) {
                    builder.defaultVariant = variant;
                }
            }
        }
    }

    static Model merge(Model first, Model second) {
        if (first == null) return second;
        if (second == null) return first;
        LinkedHashSet<String> values = new LinkedHashSet<>(first.variants());
        values.addAll(second.variants());
        Map<String, String> labels = new LinkedHashMap<>(first.variantLabels());
        labels.putAll(second.variantLabels());
        String defaultVariant = second.defaultVariant().isBlank()
                ? first.defaultVariant() : second.defaultVariant();
        String source = second.capabilitySource().isBlank()
                ? first.capabilitySource() : second.capabilitySource();
        return new Model(
                first.id(),
                List.copyOf(values),
                labels,
                defaultVariant,
                first.reasoningMandatory() || second.reasoningMandatory(),
                source,
                second.contextWindow() > 0 ? second.contextWindow() : first.contextWindow(),
                second.maxOutputTokens() > 0 ? second.maxOutputTokens() : first.maxOutputTokens());
    }

    private static List<JsonNode> jsonObjects(String output) {
        List<JsonNode> nodes = new ArrayList<>();
        if (output == null || output.isBlank()) {
            return nodes;
        }
        int start = -1;
        int depth = 0;
        boolean quoted = false;
        boolean escaped = false;
        for (int i = 0; i < output.length(); i++) {
            char c = output.charAt(i);
            if (start < 0) {
                if (c == '{') {
                    start = i;
                    depth = 1;
                }
                continue;
            }
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\') {
                escaped = true;
                continue;
            }
            if (c == '"') {
                quoted = !quoted;
            } else if (!quoted && c == '{') {
                depth++;
            } else if (!quoted && c == '}') {
                depth--;
                if (depth == 0) {
                    try {
                        nodes.add(MAPPER.readTree(output.substring(start, i + 1)));
                    } catch (IOException ignored) {
                    }
                    start = -1;
                    quoted = false;
                }
            }
        }
        return nodes;
    }
}
