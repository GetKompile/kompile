package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;

/** The same operations as the peer MCP/chat tool. Bare invocation is an interactive wizard. */
@Command(name = "peer", mixinStandardHelpOptions = true,
        description = "Pair encrypted CLI peers, sync selected state, exchange agent messages and request advisory judgements.")
public final class PeerCommand implements Callable<Integer> {
    @Parameters(index = "0", arity = "0..1", description = "init|listen|stop|discover|reconnect|add|list|remove|status|local_status|artifacts|models|logs|log|chats|chat-read|chat-resume|evals|eval-categories|eval-leaderboard|eval-report|resources|schedule|agents|sync|search|read|send|inbox|ack|judge|serve-install") String action;
    @Parameters(index = "1", arity = "0..1", description = "Registered peer name (or search query for 'search' when --query is omitted)") String peer;
    @Parameters(index = "2", arity = "0..1", description = "Optional logId for 'log' or sessionId for 'chat-read'/'chat-resume'") String logTarget;
    @Option(names = "--address", description = "tls://host:port (optional when peer is discoverable by name on LAN)") String address;
    @Option(names = "--fingerprint", description = "Optional trusted peer SHA-256 certificate fingerprint (auto-pulled over TLS if omitted)") String fingerprint;
    @Option(names = "--token-file", description = "Optional private local copy of the peer's pairing token; chmod 600 (auto-pulled over TLS if omitted)") Path tokenFile;
    @Option(names = "--no-broadcast", description = "For listen: disable LAN UDP peer broadcast and TLS auto-discovery/auto-pair") boolean noBroadcast;
    @Option(names = "--discovery-port", description = "For listen/discover/add: UDP broadcast discovery port (default: 7338)") Integer discoveryPort;
    @Option(names = "--timeout-ms", description = "For discover/add: LAN discovery scan timeout in ms (default: 1200)") Integer timeoutMs;
    @Option(names = "--identity", description = "Listener identity directory (default: Kompile home/peer/identity)") Path identity;
    @Option(names = "--bind", description = "Listener bind address (default: 127.0.0.1 for listen, 0.0.0.0 for serve-install)") String bind;
    @Option(names = "--port", description = "Listener port (default: 7337 for listen, 8765 for serve-install)") Integer port;
    @Option(names = "--only", split = ",", description = "Explicit sync/listener/search families; all includes secrets") List<String> components;
    @Option(names = "--search-only", split = ",", description = "For listen: additional read-only searchable families (e.g. transcripts,memories) without sync write access") List<String> searchComponents;
    @Option(names = "--no-search", description = "For listen: disable remote server-side search/read") boolean noSearch;
    @Option(names = "--no-logs", description = "For listen: disable remote read-only log browsing") boolean noLogs;
    @Option(names = "--no-evals", description = "For listen: disable remote peer eval tracker & resource snapshot access") boolean noEvals;
    @Option(names = {"--category", "--task-type"}, description = "For evals/eval-leaderboard/schedule: canonical eval category or task type") String evalCategory;
    @Option(names = "--model", description = "For evals/schedule: filter or prefer model substring") String evalModel;
    @Option(names = "--provider", description = "For evals/schedule: filter or require provider") String evalProvider;
    @Option(names = "--family", description = "For evals: filter by eval family") String evalFamily;
    @Option(names = "--suite", description = "For evals: filter by suite ID") String evalSuite;
    @Option(names = "--report-id", description = "For eval-report: saved eval report ID") String evalReportId;
    @Option(names = "--sort", description = "For evals: sort order (recent|score|latency|throughput)") String evalSort;
    @Option(names = "--local-only", description = "For schedule: restrict to locally hosted models") boolean localOnly;
    @Option(names = "--min-score", description = "For evals/schedule: minimum quality score [0.0..1.0]") Double minScore;
    @Option(names = "--min-vram-mb", description = "For schedule: minimum free GPU VRAM in MB") Long minVramMb;
    @Option(names = "--min-ram-mb", description = "For schedule: minimum free host RAM in MB") Long minRamMb;
    @Option(names = "--max-cpu-load", description = "For schedule: maximum peer CPU load [0.0..1.0]") Double maxCpuLoad;
    @Option(names = "--log-id", description = "For log: remote log ID (e.g. subprocess:model-serving/run-1.log)") String logId;
    @Option(names = "--mode", description = "For log: tail|read|search|grep") String logMode;
    @Option(names = "--tail", description = "For log: trailing lines for tail mode") Integer tailLines;
    @Option(names = "--pattern", description = "For log: regex pattern for grep mode") String logPattern;
    @Option(names = "--query", description = "For search/chats: search query") String query;
    @Option(names = "--source", description = "For chats/chat-read/chat-resume: chat source (kompile, claude-code, codex, ...)") String chatSource;
    @Option(names = "--before", description = "For chat-read: return turns before this 0-based index") Integer before;
    @Option(names = "--since-fingerprint", description = "For chat-read: return unchanged=true when the remote fingerprint matches") String sinceFingerprint;
    @Option(names = "--no-native", description = "For chats: list Kompile chats only (exclude 3rd-party harness chats)") boolean noNative;
    @Option(names = "--force-new", description = "For chat-resume: create a fresh local chat copy instead of reusing an existing continuation") boolean forceNew;
    @Option(names = "--no-local", description = "For search: skip local search and query peer(s) only") boolean noLocal;
    @Option(names = "--component", description = "For read: component family (transcripts, memories, skills, roles, ...)") String component;
    @Option(names = "--path", description = "For read: file path or transcript session id on the peer") String readPath;
    @Option(names = "--scope", defaultValue = "global", description = "For read: memory scope (global|project)") String scope;
    @Option(names = "--offset", defaultValue = "1", description = "For read: 1-based starting line") int offset;
    @Option(names = "--limit", description = "Max hits for search (default 20) or lines for read (default 200)") Integer limit;
    @Option(names = "--memory-type", description = "For search: filter memories by type (user|feedback|project|reference)") String memoryType;
    @Option(names = "--agent", description = "For search: filter transcripts by agent substring") String agentFilter;
    @Option(names = "--regex", description = "For search: interpret query as regular expression") boolean regex;
    @Option(names = "--case-sensitive", description = "For search: case-sensitive matching") boolean caseSensitive;
    @Option(names = "--artifacts", split = ",", description = "Runtime artifacts, native backend libs, and plugins to pull/push over TLS: launcher,cli,cli-harness,local-runtime,backend-libs,plugins,remote-cli,chat,chat-harness,serving,runtime,harness,cli-all,all") List<String> artifacts;
    @Option(names = "--artifacts-only", description = "Sync selected runtime artifacts over TLS only and skip state sync") boolean artifactsOnly;
    @Option(names = "--backend", defaultValue = "auto", description = "Target backend profile for runtime artifacts (default: auto)") String backend;
    @Option(names = "--from-repo", description = "Local Kompile checkout for cross-backend artifact builds") Path fromRepo;
    @Option(names = "--archive", description = "For serve-install: distribution archive (.tar.gz/.zip) or directory (default: auto-detect dist/)") Path archive;
    @Option(names = "--install-script", description = "For serve-install: path to install.sh (default: auto-detect)") Path installScript;
    @Option(names = "--variant", description = "For serve-install: preferred distribution variant when scanning a directory (default: cli-harness)") String variant;
    @Option(names = "--advertise-host", description = "For serve-install: explicit hostname/IP to print in the bootstrap URL") String advertiseHost;
    @Option(names = "--peer-port", defaultValue = "7337", description = "For serve-install: peer TLS port shown in follow-up pairing commands") int peerPort;
    @Option(names = "--user-home", description = "Explicit external harness profile home") Path userHome;
    @Option(names = "--home", description = "Kompile profile root") Path home;
    @Option(names = "--project", description = "Project for local/received agent messages (default: cwd)") Path project;
    @Option(names = "--session", description = "Local coordination session id; required for CLI inbox/ack") String session;
    @Option(names = "--target-session", description = "Remote coordination session id, from agents") String target;
    @Option(names = "--message") String message;
    @Option(names = "--message-id") String messageId;
    @Option(names = "--reply-to") String replyTo;
    @Option(names = "--prompt", description = "Judge task prompt (advisory only) or Kourier session prompt") String prompt;
    @Option(names = "--payload", description = "JSON payload for kourier-schedule-upsert") String payload;
    @Option(names = "--schedule-id", description = "Target schedule id for kourier-schedule-action") String scheduleId;
    @Option(names = "--schedule-action", description = "Action for kourier-schedule-action (pause|resume|complete|delete)") String scheduleAction;
    @Option(names = "--item-id", description = "Inbox item id for kourier-inbox-ack") String itemId;
    @Option(names = "--state", description = "Triage state for kourier-inbox-ack (READ|ACKED|SNOOZED|ARCHIVED)") String triageState;
    @Option(names = "--since-ms", description = "Incremental timestamp watermark in ms for kourier-snapshot") Long sinceMs;
    @Option(names = "--snooze-until-ms", description = "Snooze deadline in ms for kourier-inbox-ack") Long snoozeUntilMs;
    @Option(names = "--output-file", description = "UTF-8 agent output to judge; maximum 64KiB") Path outputFile;
    @Option(names = "--direction", defaultValue = "both") String direction;
    @Option(names = "--conflict", defaultValue = "abort", description = "abort|local|remote") String conflict;
    @Option(names = "--apply", description = "Apply the sync (default is preview)") boolean apply;
    @Option(names = "--allow-delete", description = "Explicitly enable sync deletions on this side") boolean allowDelete;
    @Option(names = "--allow-judge", description = "Listener may run local configured judge at peer request (costs provider usage)") boolean allowJudge;
    @Option(names = "--allow-artifacts", description = "Listener may accept allowlisted runtime artifact updates (bin/kompile, lib/*.jar)") boolean allowArtifacts;
    @Option(names = "--allow-models", description = "Listener may expose local/staged models for authenticated peer chat inference") boolean allowModels;
    @Option(names = "--allow-providers", description = "Listener may expose this host's configured remote/subscription providers and peer subagents for authenticated peer chat/tasks (uses host provider quota)") boolean allowProviders;
    @Option(names = "--exposed-providers", split = ",", description = "Optional comma-separated remote provider allowlist for --allow-providers (e.g. anthropic,openai,gemini; omitted exposes all configured)") java.util.List<String> exposedProviders;
    @Option(names = "--allow-host-control", description = "Listener may expose host processes, enforcers, remote terminal, and companion controls to authenticated peers") boolean allowHostControl;
    @Option(names = "--yes", description = "Explicit operator authorization for pairing/listening/applying/secrets/judge/bootstrap serving") boolean yes;

    @Override public Integer call() throws Exception {
        Path profile = home == null ? KompileHome.homeDirectory().toPath() : home;
        Path wd = project == null ? Path.of(System.getProperty("user.dir")) : project;
        if (action == null) {
            if (System.console() == null) {
                System.err.println("Use kompile peer --help or specify an action.");
                return 2;
            }
            return SyncWizard.runPeer(profile, wd);
        }
        if (List.of("init", "listen", "stop", "add", "remove", "judge", "serve-install").contains(action) || ("sync".equals(action) && apply)) {
            if (!yes && System.console() != null) yes = "yes".equalsIgnoreCase(System.console().readLine(
                    "Authorize %s? Selected snapshots may contain secrets; only pair trusted devices. Type yes: ", action));
        }
        if ("serve-install".equals(action)) {
            if (!yes) {
                System.err.println("Explicit operator authorization required: pass --yes to start the bootstrap HTTP server.");
                return 2;
            }
            String effectiveBind = (bind == null || bind.isBlank()) ? "0.0.0.0" : bind;
            int effectivePort = port == null ? 8765 : port;
            try (PeerBootstrapHttpServer server = PeerBootstrapHttpServer.start(
                    effectiveBind, effectivePort, archive, installScript, variant, advertiseHost, wd)) {
                Runtime.getRuntime().addShutdownHook(new Thread(server::close, "kompile-bootstrap-http-shutdown"));
                System.out.println("Kompile bootstrap HTTP server listening on " + server.bindHost() + ":" + server.port());
                System.out.println("Allowlisted files:");
                System.out.println("  /install.sh -> " + server.installScript());
                server.windowsInstallScript().ifPresent(ps1 ->
                        System.out.println("  /install.ps1 -> " + ps1));
                for (PeerBootstrapHttpServer.ServedArchive a : server.archives()) {
                    System.out.printf("  /dist/%s (%d bytes, sha256=%s…) + .sha256%n",
                            a.filename(), a.size(), a.sha256().substring(0, 12));
                }
                System.out.println();
                System.out.println("Run on the target box (requires Java 17+ on PATH; no SSH needed):");
                System.out.println("  Linux/macOS: " + server.bootstrapCommand());
                server.windowsBootstrapCommand().ifPresent(winCmd ->
                        System.out.println("  Windows (PowerShell): " + winCmd));
                System.out.println();
                server.pairingInstructions(profile, peerPort).ifPresentOrElse(
                        System.out::println,
                        () -> {
                            System.out.println("To pair the new box for ongoing TLS sync (no SSH needed), initialize this host's peer identity:");
                            System.out.println("  kompile peer init --yes");
                            System.out.println("  kompile peer listen --bind 0.0.0.0 --port " + peerPort + " --allow-artifacts --yes");
                        });
                System.out.println();
                System.out.println("Bootstrap HTTP server is running; Ctrl+C stops it.");
                try { new java.util.concurrent.CountDownLatch(1).await(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return 0;
            }
        }
        if (List.of("inbox", "ack").contains(action) && (session == null || session.isBlank())) {
            System.err.println("CLI inbox/ack require --session; the MCP tool is automatically bound to its caller."); return 2;
        }
        String effectiveBind = (bind == null || bind.isBlank()) ? "127.0.0.1" : bind;
        int effectivePort = port == null ? 7337 : port;
        String effectivePeer = peer;
        String effectiveQuery = query;
        if ("search".equals(action) && (effectiveQuery == null || effectiveQuery.isBlank()) && effectivePeer != null) {
            effectiveQuery = effectivePeer;
            effectivePeer = "all";
        }
        var args = SyncProtocol.mapper().createObjectNode().put("action", action).put("confirmed", yes)
                .put("bind", effectiveBind).put("port", effectivePort).put("dryRun", !apply).put("direction", direction).put("conflict", conflict)
                .put("allowDelete", allowDelete).put("allowJudge", allowJudge).put("allowArtifacts", allowArtifacts)
                .put("allowModels", allowModels)
                .put("allowProviders", allowProviders)
                .put("allowHostControl", allowHostControl)
                .put("allowSearch", !noSearch).put("allowLogs", !noLogs).put("allowEvals", !noEvals).put("includeLocal", !noLocal)
                .put("broadcast", !noBroadcast)
                .put("artifactsOnly", artifactsOnly).put("backend", backend)
                .put("localOnly", localOnly)
                .put("scope", scope).put("offset", offset).put("regex", regex).put("caseSensitive", caseSensitive);
        if (evalCategory != null && !evalCategory.isBlank()) {
            args.put("category", evalCategory);
            args.put("taskType", evalCategory);
        }
        if (evalModel != null && !evalModel.isBlank()) args.put("model", evalModel);
        if (evalProvider != null && !evalProvider.isBlank()) args.put("provider", evalProvider);
        if (evalFamily != null && !evalFamily.isBlank()) args.put("family", evalFamily);
        if (evalSuite != null && !evalSuite.isBlank()) args.put("suite", evalSuite);
        if (evalReportId != null && !evalReportId.isBlank()) args.put("reportId", evalReportId);
        if (evalSort != null && !evalSort.isBlank()) args.put("sortBy", evalSort);
        if (exposedProviders != null && !exposedProviders.isEmpty()) {
            args.set("exposedProviders", SyncProtocol.mapper().valueToTree(exposedProviders));
        }
        if (minScore != null) args.put("minScore", minScore);
        if (minVramMb != null) args.put("minFreeVramMb", minVramMb);
        if (minRamMb != null) args.put("minFreeRamMb", minRamMb);
        if (maxCpuLoad != null) args.put("maxCpuLoad", maxCpuLoad);
        String effectiveLogId = (logId != null && !logId.isBlank()) ? logId : logTarget;
        if (effectiveLogId != null && !effectiveLogId.isBlank()) args.put("logId", effectiveLogId);
        if (List.of("chat-read", "chat_read", "chat-resume", "chat_resume").contains(action)) {
            String effectiveChatSession = (session != null && !session.isBlank()) ? session : logTarget;
            if (effectiveChatSession != null && !effectiveChatSession.isBlank()) {
                args.put("sessionId", effectiveChatSession);
            }
        }
        if (chatSource != null && !chatSource.isBlank()) args.put("source", chatSource);
        if (before != null) args.put("before", before);
        if (noNative) args.put("includeNative", false);
        if (forceNew) args.put("forceNew", true);
        if (project != null) args.put("workingDirectory", project.toAbsolutePath().normalize().toString());
        if (logMode != null && !logMode.isBlank()) args.put("mode", logMode);
        if (tailLines != null && tailLines > 0) args.put("tail", tailLines);
        if (logPattern != null && !logPattern.isBlank()) args.put("pattern", logPattern);
        if (discoveryPort != null) args.put("discoveryPort", discoveryPort);
        if (timeoutMs != null) args.put("timeoutMs", timeoutMs);
        if (effectivePeer != null) args.put("peer", effectivePeer);
        if (effectiveQuery != null) args.put("query", effectiveQuery);
        if (component != null) args.put("component", component);
        if (readPath != null) args.put("path", readPath);
        if (limit != null) args.put("limit", limit);
        if (memoryType != null) args.put("memoryType", memoryType);
        if (agentFilter != null) args.put("agent", agentFilter);
        if (address != null) args.put("address", address);
        if (fingerprint != null) args.put("fingerprint", fingerprint);
        if (tokenFile != null) args.put("tokenFile", tokenFile.toString());
        if (identity != null) args.put("identity", identity.toString());
        if (userHome != null) args.put("userHome", userHome.toString());
        if (fromRepo != null) args.put("fromRepo", fromRepo.toString());
        if (target != null) args.put("targetSessionId", target);
        if (message != null) args.put("message", message);
        if (messageId != null) args.put("messageId", messageId);
        if (replyTo != null) args.put("replyTo", replyTo);
        if (prompt != null) args.put("prompt", prompt);
        if (payload != null) args.put("payload", payload);
        if (scheduleId != null) args.put("scheduleId", scheduleId);
        if (scheduleAction != null) args.put("scheduleAction", scheduleAction);
        if (itemId != null) args.put("itemId", itemId);
        if (triageState != null) args.put("state", triageState);
        if (sinceMs != null) args.put("sinceMs", sinceMs);
        if (snoozeUntilMs != null) args.put("snoozeUntilMs", snoozeUntilMs);
        if (List.of("kourier-session-prompt", "kourier_session_prompt").contains(action)) {
            String effectiveChatSession = (session != null && !session.isBlank()) ? session : logTarget;
            if (effectiveChatSession != null && !effectiveChatSession.isBlank()) {
                args.put("sessionId", effectiveChatSession);
            }
        }
        if (outputFile != null) {
            try (var in = Files.newInputStream(outputFile)) {
                byte[] bytes = in.readNBytes(65_537);
                if (bytes.length > 65_536) throw new IllegalArgumentException("Judge output file exceeds 64KiB.");
                args.put("output", new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        if (components != null) { var array = args.putArray("components"); components.forEach(array::add); }
        if (searchComponents != null) { var array = args.putArray("searchComponents"); searchComponents.forEach(array::add); }
        if (artifacts != null) { var array = args.putArray("artifacts"); artifacts.forEach(array::add); }
        if (List.of("chat-read", "chat_read").contains(action)
                && sinceFingerprint != null && !sinceFingerprint.isBlank()
                && effectivePeer != null) {
            String effectiveChatSession = (session != null && !session.isBlank()) ? session : logTarget;
            var result = PeerChatClient.readPeerChat(
                    profile,
                    effectivePeer,
                    effectiveChatSession,
                    chatSource,
                    limit == null ? 100 : limit,
                    before,
                    sinceFingerprint);
            System.out.println(result.toPrettyString());
            return result.path("ok").asBoolean(false) ? 0 : 3;
        }
        String coordSession = session == null ? "peer-cli" : session;
        var coordinator = "listen".equals(action)
                ? new CoordinationStateManager(wd, coordSession, SyncProtocol.mapper())
                : CoordinationStateManager.forCli(wd, coordSession, SyncProtocol.mapper());
        try {
            var result = new PeerService(profile, wd, coordinator).execute(args);
            System.out.println(result.toPrettyString());
            if ("listen".equals(action)) {
                System.out.println("Peer listener is running; Ctrl+C stops it. Export only selected families; close active state writers before sync.");
                try { PeerService.awaitListenerExit(profile); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            return result.path("ok").asBoolean(false) ? 0 : 3;
        } finally {
            coordinator.closeLocalResources();
        }
    }
}
