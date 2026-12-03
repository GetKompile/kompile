/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.onboarding;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.configure.ConfigureCommand;
import ai.kompile.cli.main.sync.PeerCommand;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;

/**
 * Guided onboarding wizard and non-interactive auto-configuration entry point for minimal
 * Kompile installs.
 *
 * <p>Invoked bare ({@code kompile onboard}), launches the interactive numbered wizard to
 * auto-detect installed harnesses, download missing ones, import existing harness conversations,
 * and connect/federate with TLS peers.</p>
 */
@Command(name = "onboard",
        mixinStandardHelpOptions = true,
        description = "Guided wizard to auto-detect harnesses, download CLIs, import conversations, and connect to peers.")
public final class OnboardCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final String RESET = "\033[0m";
    private static final String BOLD = "\033[1m";
    private static final String DIM = "\033[2m";
    private static final String CYAN = "\033[36m";
    private static final String GREEN = "\033[32m";
    private static final String YELLOW = "\033[33m";

    @Option(names = "--status", description = "Show onboarding readiness snapshot and exit")
    boolean statusOnly;

    @Option(names = "--probe-peers", description = "With --status: probe live reachability of registered TLS peers")
    boolean probePeers;

    @Option(names = "--json", description = "Emit machine-readable JSON output")
    boolean jsonOutput;

    @Option(names = "--auto", description = "Run non-interactive auto-configuration from a minimal install")
    boolean autoConfigure;

    @Option(names = "--install", split = ",", description = "With --auto: download/install harnesses (e.g. claude,codex,opencode)")
    List<String> installHarnesses;

    @Option(names = "--harness", description = "With --auto: preferred default harness (e.g. claude, codex, gemini, opencode, agy, pi)")
    String preferredHarness;

    @Option(names = "--configure-subagents", description = "With --auto: apply recommended subagent defaults (concurrency, auto-resume, compliant native route)")
    boolean configureSubagents;

    @Option(names = "--import-all", description = "With --auto: import conversations from all detected harnesses")
    boolean importAll;

    @Option(names = "--import-sources", split = ",", description = "With --auto: import conversations from specific sources (e.g. claude-code,codex)")
    List<String> importSources;

    @Option(names = "--peer-name", description = "With --auto: peer name to pair and verify")
    String peerName;

    @Option(names = "--peer-address", description = "With --auto: tls://host:port of peer to pair")
    String peerAddress;

    @Option(names = "--peer-fingerprint", description = "With --auto: trusted SHA-256 certificate fingerprint")
    String peerFingerprint;

    @Option(names = "--peer-token-file", description = "With --auto: private token file path (chmod 600)")
    Path peerTokenFile;

    @Option(names = "--sync-starter", description = "With --auto and --peer-name: pull starter skills/memories/roles/config after connecting")
    boolean syncStarter;

    @Option(names = "--home", description = "Override Kompile home directory")
    Path homeOverride;

    @Option(names = "--yes", description = "Authorize mutations without interactive confirmation")
    boolean yes;

    @Override
    public Integer call() throws Exception {
        Path home = homeOverride != null ? homeOverride : KompileHome.homeDirectory().toPath();
        Path workDir = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        HarnessOnboardingService service = new HarnessOnboardingService(home, workDir, null);

        if (statusOnly) {
            ObjectNode snap = service.inspect(probePeers);
            if (jsonOutput) {
                System.out.println(snap.toPrettyString());
            } else {
                printSnapshot(snap);
            }
            return 0;
        }

        if (autoConfigure) {
            return runNonInteractiveAutoConfigure(service, workDir);
        }

        if (System.console() == null) {
            ObjectNode snap = service.inspect(probePeers);
            if (jsonOutput) {
                System.out.println(snap.toPrettyString());
            } else {
                printSnapshot(snap);
                System.out.println("Non-interactive terminal detected. Pass --auto --yes to auto-configure, or --help for options.");
            }
            return 0;
        }

        return runInteractiveWizard(service, home, workDir);
    }

    /** Entry point for interactive chat {@code /onboard}. */
    public static int runWizardInChat(Path workDir) {
        try {
            Path home = KompileHome.homeDirectory().toPath();
            HarnessOnboardingService service = new HarnessOnboardingService(home, workDir, null);
            return new OnboardCommand().runInteractiveWizard(service, home, workDir);
        } catch (Exception e) {
            System.err.println("Onboard wizard failed: " + e.getMessage());
            return 1;
        }
    }

    private int runNonInteractiveAutoConfigure(HarnessOnboardingService service, Path workDir) throws Exception {
        ObjectNode opts = MAPPER.createObjectNode()
                .put("dryRun", !yes)
                .put("confirmed", yes)
                .put("initPeerIdentity", true);
        if (preferredHarness != null && !preferredHarness.isBlank()) {
            opts.put("preferredHarness", preferredHarness.trim());
        }
        if (configureSubagents) {
            opts.put("configureSubagents", true);
        }
        if (installHarnesses != null && !installHarnesses.isEmpty()) {
            ArrayNode arr = opts.putArray("installHarnesses");
            installHarnesses.forEach(arr::add);
        }
        if (importAll || (importSources != null && !importSources.isEmpty())) {
            opts.put("importConversations", true);
            if (importSources != null && !importSources.isEmpty()) {
                ArrayNode arr = opts.putArray("importSources");
                importSources.forEach(arr::add);
            }
        }
        if (peerName != null && !peerName.isBlank()) {
            ObjectNode peer = opts.putObject("peer").put("name", peerName.trim());
            if (peerAddress != null) peer.put("address", peerAddress.trim());
            if (peerFingerprint != null) peer.put("fingerprint", peerFingerprint.trim());
            if (peerTokenFile != null) peer.put("tokenFile", peerTokenFile.toAbsolutePath().normalize().toString());
            peer.put("syncStarterState", syncStarter);
        }

        ObjectNode result = service.autoConfigure(opts, autoApproveContext(workDir),
                jsonOutput ? null : System.out::println);
        if (jsonOutput) {
            System.out.println(result.toPrettyString());
        } else {
            System.out.println(result.path("dryRun").asBoolean(false)
                    ? "\nDry-run plan (re-run with --yes to apply):"
                    : "\nAuto-configure complete:");
            for (JsonNode step : result.path("steps")) {
                System.out.println("  [" + step.path("action").asText(step.path("ok").asBoolean(false) ? "ok" : "err")
                        + "] " + step.path("step").asText()
                        + (step.hasNonNull("detail") ? " — " + step.path("detail").asText() : "")
                        + (step.hasNonNull("harness") ? " (" + step.path("harness").asText() + ")" : ""));
            }
        }
        return result.path("ok").asBoolean(false) ? 0 : 1;
    }

    private int runInteractiveWizard(HarnessOnboardingService service, Path home, Path workDir) {
        try (Terminal terminal = TerminalBuilder.builder().system(true).build()) {
            LineReader reader = LineReaderBuilder.builder().terminal(terminal).build();
            while (true) {
                ObjectNode snap = service.inspect(false);
                printHeader("Kompile Federation & Harness Onboarding");
                printSnapshot(snap);
                System.out.println(BOLD + "  Choose a step:" + RESET);
                List<String> menu = List.of(
                        "Quick Auto-Configure (init home + peer identity + default harness + subagents + optional import/peer)",
                        "Configure Subagents, Auto-Compact, Judge/Edit-Locks & Process Limits",
                        "Detect & Download Agent Harnesses (Claude Code, Codex, Gemini, OpenCode, Antigravity, Pi)",
                        "Import Conversations from Detected Harnesses into Kompile",
                        "Connect to a Peer / Federation (pair TLS peer, federated search, or start listener)",
                        "Show Full Setup Overview (kompile explain)",
                        "Open Full Configure Menu (kompile configure)"
                );
                int choice = selectNumbered(reader, menu);
                if (choice <= 0) {
                    return 0;
                }
                switch (choice) {
                    case 1 -> wizardQuickAutoConfigure(reader, service, snap, workDir);
                    case 2 -> wizardConfigureSubsystems(reader, home, workDir);
                    case 3 -> wizardManageHarnesses(reader, service);
                    case 4 -> wizardImportConversations(reader, service, workDir);
                    case 5 -> wizardPeerFederation(reader, service, home, workDir);
                    case 6 -> {
                        KompileExplainService explainer = new KompileExplainService(home, workDir, null);
                        System.out.println(KompileExplainService.formatText(explainer.explain("all", false)));
                    }
                    case 7 -> new CommandLine(new ConfigureCommand()).execute();
                    default -> { }
                }
                prompt(reader, "\n  Press Enter to continue...");
            }
        } catch (UserInterruptException | EndOfFileException e) {
            return 0;
        } catch (Exception e) {
            System.err.println("Onboarding wizard failed: " + e.getMessage());
            return 1;
        }
    }

    private void wizardQuickAutoConfigure(LineReader reader, HarnessOnboardingService service,
                                          ObjectNode snap, Path workDir) throws Exception {
        printHeader("Quick Auto-Configure");
        ObjectNode opts = MAPPER.createObjectNode()
                .put("dryRun", false)
                .put("confirmed", true)
                .put("initPeerIdentity", true);

        int installedCount = snap.path("installedHarnessCount").asInt(0);
        if (installedCount == 0) {
            String wanted = prompt(reader, "  No harnesses installed yet. Download one now? (claude/codex/gemini/opencode/agy/pi, blank to skip): ");
            if (wanted != null && !wanted.isBlank()) {
                ArrayNode arr = opts.putArray("installHarnesses");
                for (String token : wanted.trim().split("[,\\s]+")) {
                    if (!token.isBlank()) arr.add(token.trim());
                }
            }
        }

        String subAns = prompt(reader, "  Apply recommended subagent defaults (concurrency 4/3, auto-resume, compliant native route)? [Y/n]: ");
        if (subAns == null || subAns.isBlank() || subAns.trim().toLowerCase(Locale.ROOT).startsWith("y")) {
            opts.put("configureSubagents", true);
        }

        int importable = snap.path("importableConversationCount").asInt(0);
        if (importable > 0) {
            String ans = prompt(reader, "  Found " + importable + " external conversation(s). Import all into Kompile now? [Y/n]: ");
            if (ans == null || ans.isBlank() || ans.trim().toLowerCase(Locale.ROOT).startsWith("y")) {
                opts.put("importConversations", true);
            }
        }

        String pairAns = prompt(reader, "  Pair with an existing Kompile TLS peer now? [y/N]: ");
        if (pairAns != null && pairAns.trim().toLowerCase(Locale.ROOT).startsWith("y")) {
            ObjectNode peerObj = readPeerPrompt(reader);
            if (peerObj != null) {
                opts.set("peer", peerObj);
            }
        }

        System.out.println("\n  Applying configuration...");
        ObjectNode res = service.autoConfigure(opts, autoApproveContext(workDir), line -> System.out.println("  " + line));
        for (JsonNode step : res.path("steps")) {
            System.out.println("  " + GREEN + "✓" + RESET + " " + step.path("step").asText()
                    + " (" + step.path("action").asText("done") + ")");
        }
    }

    private void wizardConfigureSubsystems(LineReader reader, Path home, Path workDir) throws Exception {
        KompileExplainService explainer = new KompileExplainService(home, workDir, null);
        while (true) {
            printHeader("Subagents, Auto-Compact, Judge/Edit-Locks & Process Limits");
            List<String> items = List.of(
                    "Subagents: Apply Recommended Defaults (concurrency 4/3, auto-resume, compliant native route)",
                    "Subagents: Tune Concurrency, Budgets, Wall-Clock & Default Route",
                    "Auto-Compact: Toggle & Set Context Compaction Threshold",
                    "Performance Harness: Judge & Multi-Agent Edit-Lock Mode (enforce/advisory/off)",
                    "Background Process Limits: Enable & Set Max Runtime / Test / Idle Timeouts",
                    "Show Current Values for All Subsystems"
            );
            int choice = selectNumbered(reader, items);
            if (choice <= 0) {
                return;
            }
            switch (choice) {
                case 1 -> {
                    ObjectNode res = explainer.configureSection("subagents",
                            MAPPER.createObjectNode().put("applyRecommendedDefaults", true), false, true);
                    System.out.println("  " + GREEN + "Applied subagent defaults:" + RESET + " " + res.path("changes"));
                }
                case 2 -> {
                    ObjectNode s = MAPPER.createObjectNode();
                    String mc = prompt(reader, "  Max concurrent subagents globally (-1=unlimited, blank=keep): ");
                    if (mc != null && !mc.isBlank()) s.put("maxConcurrent", Integer.parseInt(mc.trim()));
                    String mps = prompt(reader, "  Max concurrent subagents per session (-1=unlimited, blank=keep): ");
                    if (mps != null && !mps.isBlank()) s.put("maxConcurrentPerSession", Integer.parseInt(mps.trim()));
                    String wc = prompt(reader, "  Default wall-clock budget in minutes (0=unlimited, blank=keep): ");
                    if (wc != null && !wc.isBlank()) s.put("defaultWallClockMinutes", Long.parseLong(wc.trim()));
                    String cost = prompt(reader, "  Default USD cost budget per subagent (0=unlimited, blank=keep): ");
                    if (cost != null && !cost.isBlank()) s.put("defaultCostBudgetUsd", Double.parseDouble(cost.trim()));
                    String routeProv = prompt(reader, "  Default subagent provider (anthropic/openai/opencode/openrouter, blank=keep): ");
                    if (routeProv != null && !routeProv.isBlank()) {
                        ObjectNode dr = s.putObject("defaultRoute").put("provider", routeProv.trim());
                        String authM = prompt(reader, "  Authentication method (native or api-key, default native): ");
                        String m = (authM == null || authM.isBlank()) ? "native" : authM.trim();
                        dr.put("authenticationMethod", m);
                        if (!"native".equalsIgnoreCase(m)) {
                            String cred = prompt(reader, "  Stored credential name (required for Kompile-billed routes): ");
                            if (cred != null && !cred.isBlank()) dr.put("credentialName", cred.trim());
                        }
                        String model = prompt(reader, "  Model override (blank=provider default): ");
                        if (model != null && !model.isBlank()) dr.put("model", model.trim());
                    }
                    if (!s.isEmpty()) {
                        ObjectNode res = explainer.configureSection("subagents", s, false, true);
                        System.out.println("  " + GREEN + "Updated subagents:" + RESET + " " + res.path("changes"));
                    }
                }
                case 3 -> {
                    ObjectNode s = MAPPER.createObjectNode();
                    String en = prompt(reader, "  Enable auto-compact? [y/n/blank=keep]: ");
                    if (en != null && !en.isBlank()) s.put("enabled", en.trim().toLowerCase(Locale.ROOT).startsWith("y"));
                    String thr = prompt(reader, "  Compaction threshold (e.g. 80% or 0.80, blank=keep): ");
                    if (thr != null && !thr.isBlank()) s.put("threshold", thr.trim());
                    String resTok = prompt(reader, "  Reserve tokens (e.g. 20000 or 20k, blank=keep): ");
                    if (resTok != null && !resTok.isBlank()) s.put("reserveTokens", resTok.trim());
                    if (!s.isEmpty()) {
                        ObjectNode res = explainer.configureSection("auto_compact", s, false, true);
                        System.out.println("  " + GREEN + "Updated auto-compact:" + RESET + " " + res.path("changes"));
                    }
                }
                case 4 -> {
                    ObjectNode s = MAPPER.createObjectNode();
                    String jg = prompt(reader, "  Enable Judge globally? [y/n/blank=keep]: ");
                    if (jg != null && !jg.isBlank()) s.put("judgeGlobalEnabled", jg.trim().toLowerCase(Locale.ROOT).startsWith("y"));
                    String ec = prompt(reader, "  Multi-agent edit coordination mode (enforce/advisory/off, blank=keep): ");
                    if (ec != null && !ec.isBlank()) s.put("editCoordinationMode", ec.trim());
                    String swap = prompt(reader, "  Enable auto-swap on degradation? [y/n/blank=keep]: ");
                    if (swap != null && !swap.isBlank()) s.put("autoSwapEnabled", swap.trim().toLowerCase(Locale.ROOT).startsWith("y"));
                    if (!s.isEmpty()) {
                        ObjectNode res = explainer.configureSection("harness", s, false, true);
                        System.out.println("  " + GREEN + "Updated harness:" + RESET + " " + res.path("changes"));
                    }
                }
                case 5 -> {
                    ObjectNode s = MAPPER.createObjectNode();
                    String en = prompt(reader, "  Enable background process limits? [y/n/blank=keep]: ");
                    if (en != null && !en.isBlank()) s.put("enabled", en.trim().toLowerCase(Locale.ROOT).startsWith("y"));
                    String maxR = prompt(reader, "  Max runtime minutes (0=unlimited, blank=keep): ");
                    if (maxR != null && !maxR.isBlank()) s.put("maxRuntimeMinutes", Integer.parseInt(maxR.trim()));
                    String testT = prompt(reader, "  Test command timeout minutes (e.g. 15, blank=keep): ");
                    if (testT != null && !testT.isBlank()) s.put("testTimeoutMinutes", Integer.parseInt(testT.trim()));
                    String idle = prompt(reader, "  Idle timeout minutes (0=unlimited, blank=keep): ");
                    if (idle != null && !idle.isBlank()) s.put("idleTimeoutMinutes", Integer.parseInt(idle.trim()));
                    if (!s.isEmpty()) {
                        ObjectNode res = explainer.configureSection("process_limits", s, false, true);
                        System.out.println("  " + GREEN + "Updated process limits:" + RESET + " " + res.path("changes"));
                    }
                }
                case 6 -> {
                    for (String sec : List.of("subagents", "chat", "harness", "processes")) {
                        System.out.println(KompileExplainService.formatText(explainer.explain(sec, false)));
                    }
                }
                default -> { }
            }
            prompt(reader, "\n  Press Enter to continue...");
        }
    }

    private void wizardManageHarnesses(LineReader reader, HarnessOnboardingService service) {
        printHeader("Agent Harnesses (Auto-Detected)");
        ArrayNode harnesses = service.detectHarnessesArray();
        List<JsonNode> list = new ArrayList<>();
        for (int i = 0; i < harnesses.size(); i++) {
            JsonNode h = harnesses.get(i);
            list.add(h);
            boolean installed = h.path("installed").asBoolean(false);
            String badge = installed
                    ? GREEN + "installed" + RESET + " (" + h.path("binaryPath").asText() + ")"
                    : (h.path("installable").asBoolean(false) ? YELLOW + "not installed (downloadable)" + RESET : DIM + "manual install" + RESET);
            System.out.printf("  %s%2d%s  %-12s %-10s %s%n",
                    CYAN, i + 1, RESET, h.path("displayName").asText(), h.path("command").asText(), badge);
        }
        System.out.println("  " + CYAN + " 0" + RESET + "  Back");
        String raw = prompt(reader, "\n  Enter number or harness name to download/install (add --force to reinstall, 0=back): ");
        if (raw == null || raw.isBlank() || "0".equals(raw.trim())) {
            return;
        }
        String trimmed = raw.trim();
        boolean force = trimmed.contains("--force");
        String target = trimmed.replace("--force", "").trim();
        try {
            int idx = Integer.parseInt(target);
            if (idx >= 1 && idx <= list.size()) {
                target = list.get(idx - 1).path("command").asText();
            }
        } catch (NumberFormatException ignored) { }

        ObjectNode res = service.installHarness(target, force, line -> System.out.println("  " + line));
        if (res.path("ok").asBoolean(false)) {
            System.out.println("  " + GREEN + "Ready:" + RESET + " " + res.path("displayName").asText()
                    + " at " + res.path("binaryPath").asText());
            if (res.hasNonNull("loginHint")) {
                System.out.println("  Sign in: " + res.path("loginHint").asText());
            }
        } else {
            System.out.println("  " + YELLOW + res.path("error").asText(res.path("message").asText("Install failed")) + RESET);
        }
    }

    private void wizardImportConversations(LineReader reader, HarnessOnboardingService service, Path workDir) {
        printHeader("Import External Harness Conversations");
        ArrayNode sources = service.detectConversationSourcesArray();
        List<JsonNode> available = new ArrayList<>();
        for (JsonNode s : sources) {
            if (s.path("available").asBoolean(false) && s.path("sessionCount").asInt(0) > 0) {
                available.add(s);
            }
        }
        if (available.isEmpty()) {
            System.out.println("  No external harness conversations detected on this machine.");
            return;
        }
        System.out.println("  " + CYAN + " 1" + RESET + "  Import ALL detected sources (" + available.size() + " harness store(s))");
        for (int i = 0; i < available.size(); i++) {
            JsonNode s = available.get(i);
            System.out.printf("  %s%2d%s  %-14s %d session(s)  %s(%s)%s%n",
                    CYAN, i + 2, RESET, s.path("source").asText(), s.path("sessionCount").asInt(),
                    DIM, s.path("path").asText(), RESET);
        }
        System.out.println("  " + CYAN + " 0" + RESET + "  Back");
        String raw = prompt(reader, "\n  Choice (0-" + (available.size() + 1) + "): ");
        if (raw == null || raw.isBlank() || "0".equals(raw.trim())) {
            return;
        }
        List<String> chosen = new ArrayList<>();
        try {
            int n = Integer.parseInt(raw.trim());
            if (n == 1) {
                chosen.add("all");
            } else if (n >= 2 && n <= available.size() + 1) {
                chosen.add(available.get(n - 2).path("source").asText());
            } else {
                return;
            }
        } catch (NumberFormatException e) {
            chosen.add(raw.trim());
        }
        ObjectNode res = service.importConversations(chosen, null, autoApproveContext(workDir));
        System.out.println("\n  " + GREEN + "Imported " + res.path("totalImported").asInt()
                + " conversation(s)" + RESET + " across " + res.path("sourcesProcessed").asInt()
                + " source(s) (skipped=" + res.path("totalSkipped").asInt()
                + ", failed=" + res.path("totalFailed").asInt() + ").");
    }

    private void wizardPeerFederation(LineReader reader, HarnessOnboardingService service,
                                      Path home, Path workDir) throws Exception {
        printHeader("Peer Federation (Encrypted TLS, No SSH)");
        List<String> options = List.of(
                "Connect to a remote peer (pair TLS peer + verify capabilities)",
                "Initialize this host's TLS peer identity (kompile peer init)",
                "Start peer listener on this host (exposes search + sync)",
                "Start bootstrap HTTP server to install Kompile on another box (serve-install)"
        );
        int choice = selectNumbered(reader, options);
        switch (choice) {
            case 1 -> {
                ObjectNode peerObj = readPeerPrompt(reader);
                if (peerObj == null) return;
                ObjectNode res = service.connectPeer(
                        peerObj.path("name").asText(),
                        peerObj.path("address").asText(),
                        peerObj.path("fingerprint").asText(),
                        Path.of(peerObj.path("tokenFile").asText()),
                        peerObj.path("syncStarterState").asBoolean(false),
                        null, true);
                System.out.println("\n  " + GREEN + "Connected to peer '" + res.path("peer").asText() + "'" + RESET);
                System.out.println("  Searchable families: " + res.path("status").path("searchableComponents"));
                System.out.println("  Tip: Search locally + this peer without transferring files:");
                System.out.println("    kompile peer search \"your query\"");
            }
            case 2 -> new CommandLine(new PeerCommand()).execute("init", "--home", home.toString(), "--yes");
            case 3 -> {
                String port = prompt(reader, "  Listen port [7337]: ");
                String effectivePort = (port == null || port.isBlank()) ? "7337" : port.trim();
                new CommandLine(new PeerCommand()).execute(
                        "listen", "--bind", "0.0.0.0", "--port", effectivePort,
                        "--search-only", "transcripts", "--allow-artifacts",
                        "--home", home.toString(), "--project", workDir.toString(), "--yes");
            }
            case 4 -> new CommandLine(new PeerCommand()).execute(
                    "serve-install", "--home", home.toString(), "--project", workDir.toString(), "--yes");
            default -> { }
        }
    }

    private ObjectNode readPeerPrompt(LineReader reader) {
        String name = prompt(reader, "  Peer name (e.g. main-box): ");
        if (name == null || name.isBlank()) return null;
        String addr = prompt(reader, "  Peer address (tls://host:7337): ");
        String fp = prompt(reader, "  Trusted SHA-256 fingerprint: ");
        String tok = prompt(reader, "  Private local token file path (chmod 600): ");
        if (addr == null || addr.isBlank() || fp == null || fp.isBlank() || tok == null || tok.isBlank()) {
            System.out.println("  Cancelled (address, fingerprint, and token file are required).");
            return null;
        }
        String syncAns = prompt(reader, "  Pull starter skills/memories/roles/config after connecting? (leave N for search-only) [y/N]: ");
        boolean sync = syncAns != null && syncAns.trim().toLowerCase(Locale.ROOT).startsWith("y");
        return MAPPER.createObjectNode()
                .put("name", name.trim())
                .put("address", addr.trim())
                .put("fingerprint", fp.trim())
                .put("tokenFile", tok.trim())
                .put("syncStarterState", sync);
    }

    private static void printSnapshot(ObjectNode snap) {
        System.out.println(BOLD + "  Current setup" + RESET);
        System.out.println("    Kompile home:   " + flag(snap.path("homeInitialized").asBoolean()) + " " + snap.path("kompileHome").asText());
        System.out.println("    Chat config:    " + flag(snap.path("chatConfigured").asBoolean()));
        List<String> installed = new ArrayList<>();
        for (JsonNode h : snap.path("harnesses")) {
            if (h.path("installed").asBoolean(false)) {
                installed.add(h.path("command").asText());
            }
        }
        System.out.println("    Harnesses:      " + (installed.isEmpty()
                ? YELLOW + "none installed" + RESET
                : GREEN + String.join(", ", installed) + RESET));
        System.out.println("    Importable:     " + snap.path("importableConversationCount").asInt() + " external conversation(s)");
        System.out.println("    Peer identity:  " + flag(snap.path("peerIdentityInitialized").asBoolean())
                + (snap.hasNonNull("peerFingerprint") ? " (" + snap.path("peerFingerprint").asText().substring(0, 16) + "…)" : ""));
        System.out.println("    TLS peers:      " + snap.path("tlsPeerCount").asInt() + " registered");
        JsonNode recs = snap.path("recommendations");
        if (recs.isArray() && !recs.isEmpty()) {
            System.out.println();
            System.out.println(BOLD + "  Next steps" + RESET);
            for (JsonNode r : recs) {
                System.out.println("    - " + r.asText());
            }
        }
        System.out.println();
    }

    private static String flag(boolean ok) {
        return ok ? GREEN + "ready" + RESET : YELLOW + "not set up" + RESET;
    }

    private static void printHeader(String title) {
        System.out.println();
        System.out.println(BOLD + CYAN + "  " + title + RESET);
        System.out.println(BOLD + CYAN + "  " + "=".repeat(title.length()) + RESET);
        System.out.println();
    }

    private static int selectNumbered(LineReader reader, List<String> items) {
        for (int i = 0; i < items.size(); i++) {
            System.out.printf("  %s%2d%s  %s%n", CYAN, i + 1, RESET, items.get(i));
        }
        System.out.println("  " + CYAN + " 0" + RESET + "  Exit");
        System.out.println();
        while (true) {
            String input = prompt(reader, "  Choice (0-" + items.size() + "): ");
            if (input == null) return 0;
            String t = input.trim();
            if (t.equalsIgnoreCase("q") || t.equalsIgnoreCase("quit") || t.equals("0")) return 0;
            try {
                int n = Integer.parseInt(t);
                if (n >= 1 && n <= items.size()) return n;
            } catch (NumberFormatException ignored) { }
        }
    }

    private static String prompt(LineReader reader, String label) {
        try {
            return reader.readLine(label);
        } catch (UserInterruptException | EndOfFileException e) {
            return null;
        }
    }

    private static ToolContext autoApproveContext(Path workDir) {
        PermissionService perms = new PermissionService();
        perms.setAutoApproveAll(true);
        return new ToolContext("onboard-cli", null, perms, workDir, null);
    }
}
