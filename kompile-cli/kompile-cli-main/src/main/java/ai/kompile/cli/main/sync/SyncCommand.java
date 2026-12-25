/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.registry.KompileHomeIdentity;
import ai.kompile.cli.main.chat.tools.MemoryTool;
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * Main entry point: {@code kompile sync [peer] [options]}.
 *
 * <p>Bare invocation launches the wizard (per project convention). With a peer
 * name it runs a noninteractive sync: handshake, inventory exchange, plan,
 * then apply — aborting before any write when conflicts exist unless
 * {@code --force-remote} / {@code --force-local} choose a winner.</p>
 *
 * <pre>
 *   kompile sync                                       # wizard
 *   kompile sync workstation                           # bidirectional sync
 *   kompile sync workstation --dry-run                 # plan only
 *   kompile sync workstation --only skills,memories    # component subset
 *   kompile sync workstation --direction push|pull     # one-way
 *   kompile sync workstation --scope project:/abs/path # project scope
 *   kompile sync workstation --local --home /other/home  # same-machine homes
 *   kompile sync status [peer]                         # saved baseline summary
 * </pre>
 */
@Command(name = "sync",
        mixinStandardHelpOptions = true,
        description = "Synchronize portable content and opt-in Codex/Claude settings and logins between two installs.",
        subcommands = {SyncPeerCommand.class, SyncServeCommand.class, SyncCommand.Status.class})
public class SyncCommand implements Callable<Integer> {

    @Parameters(index = "0", arity = "0..1", description = "Registered peer name or ad-hoc user@host (omit for the wizard).")
    private String peerName;

    @Option(names = {"--only", "-o"}, split = ",",
            description = "State components or presets: skills,memories,roles,prompts,provider-skills,agents,config,extensions,harness-settings,harness-credentials,cli-settings,credentials,transcripts,judge-records; presets: default,portable,harnesses,cli-state,all.")
    private List<String> only;

    @Option(names = {"--exclude", "-x"}, split = ",",
            description = "State components or presets to exclude after expanding --only.")
    private List<String> exclude;

    @Option(names = "--artifacts", split = ",",
            description = "Runtime artifacts, backend libraries, and plugins to pull/push: launcher,cli,cli-harness,local-runtime,backend-libs,plugins,agent-cli,app-cli,model-cli,component-cli,remote-cli,chat,chat-harness,serving,runtime,harness,cli-all,all.")
    private List<String> artifacts;

    @Option(names = "--bootstrap",
            description = "Bootstrap an empty or missing remote Kompile install (defaults to --artifacts cli-all when --artifacts is omitted).")
    private boolean bootstrap;

    @Option(names = "--artifacts-only",
            description = "Deploy selected runtime artifacts only and skip state sync.")
    private boolean artifactsOnly;

    @Option(names = "--backend", defaultValue = "auto",
            description = "Target backend profile for runtime artifacts: auto (detect remote), cpu, cuda-12.9, cuda-13.1, vulkan, zluda, ...")
    private String backend;

    @Option(names = "--from-repo",
            description = "Local Kompile repository checkout to build target-backend jars when local and remote backends differ.")
    private Path fromRepo;

    @Option(names = "--from-release",
            description = "Bootstrap/update remote runtime via install.sh instead of pushing local jars.")
    private boolean fromRelease;

    @Option(names = "--ssh",
            description = "Ad-hoc SSH target (user@host or ~/.ssh/config alias) without requiring 'sync peer add'.")
    private String sshTarget;

    @Option(names = "--port", defaultValue = "-1",
            description = "SSH port for ad-hoc --ssh targets.")
    private int sshPort;

    @Option(names = "--save-peer",
            description = "With --ssh or ad-hoc user@host: save the target as a named peer.")
    private String savePeerName;

    @Option(names = "--reset-baseline",
            description = "Clear the saved sync baseline for this peer and scope before syncing (recovers from mount path changes).")
    private boolean resetBaseline;

    @Option(names = "--direction", defaultValue = "both", description = "push | pull | both (default: both).")
    private String direction;

    @Option(names = "--scope", defaultValue = "global", description = "global or project:<absolute-project-path>.")
    private String scopeToken;

    @Option(names = "--dry-run", description = "Show the transfer plan without applying it.")
    private boolean dryRun;

    @Option(names = "--allow-delete", description = "Propagate deletions (default: withhold).")
    private boolean allowDelete;

    @Option(names = "--force-remote", description = "Resolve conflicts by taking the remote version.")
    private boolean forceRemote;

    @Option(names = "--force-local", description = "Resolve conflicts by pushing the local version.")
    private boolean forceLocal;

    @Option(names = "--local", description = "Sync with another home on this machine (subprocess transport).")
    private boolean localMode;

    @Option(names = "--home", description = "With --local or SSH: the other kompile home (or project root).")
    private Path localHome;

    @Option(names = "--user-home", description = "Local external harness user home (default: current profile; explicit values ignore provider home overrides).")
    private Path userHome;

    @Option(names = "--remote-user-home", description = "External harness user home on the peer (required with --local for harness sync).")
    private Path remoteUserHome;

    @Option(names = "--binary", description = "With --local: kompile binary to launch (default: this executable).")
    private Path localBinary;

    @Option(names = "--yes", description = "Authorize the transfer and skip confirmation (including secrets when harness families are selected).")
    private boolean assumeYes;

    private String resolvedRemoteBinary;

    @Override
    public Integer call() throws Exception {
        if (SyncCommand.Status.STATUS.equals(peerName)) {
            return new Status().call();
        }

        if ((peerName == null || peerName.isBlank()) && (sshTarget == null || sshTarget.isBlank())) {
            if (System.console() == null) {
                System.err.println("kompile sync requires a peer name or --ssh target in noninteractive contexts.");
                return 2;
            }
            return SyncWizard.run();
        }

        List<String> components;
        List<String> artifactFamilies;
        SyncScope scope;
        SyncSession.Direction dir;
        try {
            components = artifactsOnly ? List.of() : SyncCatalog.validate(only, exclude);
            artifactFamilies = SyncCatalog.validateArtifacts(artifacts);
            if (bootstrap && artifactFamilies.isEmpty()) {
                artifactFamilies = SyncCatalog.CLI_ARTIFACTS;
            }
            if (artifactsOnly && artifactFamilies.isEmpty()) {
                throw new IllegalArgumentException("--artifacts-only requires --artifacts or --bootstrap.");
            }
            scope = SyncScope.parse(scopeToken);
            if (!artifactFamilies.isEmpty() && scope.isProject()) {
                throw new IllegalArgumentException("Runtime artifact sync and --bootstrap require --scope global.");
            }
            dir = parseDirection(direction);
            if (forceLocal && forceRemote) throw new IllegalArgumentException("Choose only one conflict winner.");
            if (!components.isEmpty() && SyncCatalog.includesSensitive(components)) {
                System.err.println(SyncCatalog.HARNESS_WARNING);
                System.err.println("CLI transcripts, credentials, judge records and settings may contain secrets. Close writers before applying whole-file snapshots.");
                if (scope.isProject()) throw new IllegalArgumentException("Harness sync requires --scope global.");
                if (SyncCatalog.includesHarness(components) && localMode && remoteUserHome == null) {
                    throw new IllegalArgumentException("Harness sync with --local requires --remote-user-home to identify the other profile.");
                }
                if (!dryRun && !assumeYes) {
                    if (System.console() == null) {
                        throw new IllegalArgumentException("Harness sync requires explicit authorization: use --yes or preview with --dry-run.");
                    }
                    if (!confirm("Authorize transfer of potentially secret harness files?")) return 0;
                }
            }
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            return 2;
        }

        SyncPeerStore store = new SyncPeerStore(ai.kompile.cli.common.KompileHome.homeDirectory().toPath());
        ObjectNode peer;
        String effectivePeerName;
        if (sshTarget != null && !sshTarget.isBlank()) {
            if (!SyncTransport.isValidSshTarget(sshTarget)) {
                System.err.println("Invalid --ssh target (expected user@host or SSH host alias): " + sshTarget);
                return 2;
            }
            peer = adHocSshPeer(sshTarget, sshPort, localHome, backend);
            effectivePeerName = resolvePeerKey(savePeerName != null && !savePeerName.isBlank()
                    ? savePeerName : (peerName != null && !peerName.isBlank() ? peerName : sshTarget));
            if (savePeerName != null && !savePeerName.isBlank()) {
                peer.put("name", effectivePeerName);
                store.savePeer(effectivePeerName, peer);
                System.out.println("Peer '" + effectivePeerName + "' saved (" + sshTarget + ").");
            }
        } else {
            var peerOpt = SyncPeerStore.isValidPeerName(peerName) ? store.loadPeer(peerName) : java.util.Optional.<ObjectNode>empty();
            if (peerOpt.isPresent()) {
                peer = peerOpt.get();
                effectivePeerName = peerName;
            } else if (peerName.contains("@") && SyncTransport.isValidSshTarget(peerName)) {
                peer = adHocSshPeer(peerName, sshPort, localHome, backend);
                effectivePeerName = resolvePeerKey(savePeerName != null && !savePeerName.isBlank() ? savePeerName : peerName);
                if (savePeerName != null && !savePeerName.isBlank()) {
                    peer.put("name", effectivePeerName);
                    store.savePeer(effectivePeerName, peer);
                    System.out.println("Peer '" + effectivePeerName + "' saved (" + peerName + ").");
                }
            } else {
                System.err.println("Unknown peer '" + peerName + "'. Register a TLS peer (no SSH) or SSH peer first:");
                System.err.println("  kompile peer add " + peerName + " --address tls://host:7337 --fingerprint <sha256> --token-file <path> --yes");
                System.err.println("  kompile sync peer add " + peerName + " --ssh user@host");
                return 2;
            }
        }

        // Phase 1/2: Probe remote install + optional empty-install bootstrap / artifact deployment.
        resolvedRemoteBinary = null;
        boolean tlsPeerMode = !localMode && peer.hasNonNull("address");
        boolean realSshMode = !localMode && !tlsPeerMode && getClass() == SyncCommand.class;
        boolean needArtifacts = !artifactFamilies.isEmpty();
        RemoteInstallProbe targetProbe = null;
        if (needArtifacts || realSshMode) {
            targetProbe = probeTarget(peer);
            if (targetProbe != null && targetProbe.kompileBinary() != null) {
                resolvedRemoteBinary = targetProbe.kompileBinary();
            }
            if (targetProbe != null && targetProbe.emptyInstall() && !needArtifacts) {
                printEmptyInstallHelp(effectivePeerName, peer, targetProbe);
                if (System.console() != null && !dryRun && confirm("Bootstrap this empty install now with CLI artifacts?")) {
                    artifactFamilies = SyncCatalog.CLI_ARTIFACTS;
                    needArtifacts = true;
                } else {
                    return 4;
                }
            }
        }

        if (needArtifacts) {
            Path localInstallRoot = ai.kompile.cli.common.KompileHome.installDirectory().toPath();
            RemoteInstallProbe localProbe = RemoteInstallProbe.probeLocal(localInstallRoot);
            String requestedBackend = (backend != null && !backend.isBlank() && !"auto".equalsIgnoreCase(backend))
                    ? backend
                    : peer.path("backend").asText("auto");
            Path repoRoot = fromRelease ? null : SyncArtifactDeployer.detectLocalRepo(fromRepo);

            if (tlsPeerMode) {
                boolean isPull = "pull".equalsIgnoreCase(direction);
                try (PeerConnection peerConn = openPeerConnection(peer)) {
                    SyncArtifactDeployer.PeerProbeResult probeResult = SyncArtifactDeployer.probePeer(peerConn);
                    targetProbe = probeResult.probe();
                    SyncArtifactDeployer.DeploymentPlan artifactPlan = isPull
                            ? SyncArtifactDeployer.planPullFromPeer(artifactFamilies, requestedBackend, localProbe, probeResult)
                            : SyncArtifactDeployer.plan(
                                    artifactFamilies, requestedBackend, localInstallRoot, localProbe, targetProbe, repoRoot, fromRelease);
                    printArtifactPlan(artifactPlan, targetProbe);

                    if (dryRun) {
                        if (!isPull && !probeResult.allowArtifacts()) {
                            System.err.println("Note: peer listener currently has remote artifact writes disabled (restart with --allow-artifacts before applying).");
                        }
                        System.out.println(isPull
                                ? "Dry run: no runtime artifacts were pulled."
                                : "Dry run: no runtime artifacts were deployed.");
                        if (artifactsOnly) {
                            return 0;
                        }
                    } else if (isPull) {
                        if (!assumeYes && System.console() != null && !confirm("Pull these runtime artifacts from peer over TLS?")) {
                            System.out.println("Cancelled.");
                            return 0;
                        }
                        SyncArtifactDeployer.executePeerPull(artifactPlan, localInstallRoot, peerConn, System.out::println);
                        System.out.println("Runtime artifacts pulled over TLS.");
                    } else {
                        if (!probeResult.allowArtifacts()) {
                            System.err.println("Peer listener does not allow runtime artifact writes; restart the peer listener with --allow-artifacts.");
                            return 2;
                        }
                        if (!assumeYes && System.console() != null && !confirm("Deploy these runtime artifacts over TLS?")) {
                            System.out.println("Cancelled.");
                            return 0;
                        }
                        SyncArtifactDeployer.executePeer(artifactPlan, targetProbe, peerConn, repoRoot, System.out::println);
                        System.out.println("Runtime artifacts deployed over TLS.");
                    }
                }
                if (artifactsOnly) {
                    return 0;
                }
            } else {
                if (targetProbe == null) {
                    targetProbe = probeTarget(peer);
                }
                if (targetProbe == null) {
                    System.err.println("Could not probe target for runtime artifact deployment.");
                    return 2;
                }
                SyncArtifactDeployer.DeploymentPlan artifactPlan = SyncArtifactDeployer.plan(
                        artifactFamilies, requestedBackend, localInstallRoot, localProbe, targetProbe, repoRoot, fromRelease);
                printArtifactPlan(artifactPlan, targetProbe);

                if (dryRun) {
                    System.out.println("Dry run: no runtime artifacts were deployed.");
                    if (artifactsOnly || targetProbe.emptyInstall()) {
                        return 0;
                    }
                } else {
                    if (!assumeYes && System.console() != null && !confirm("Deploy these runtime artifacts?")) {
                        System.out.println("Cancelled.");
                        return 0;
                    }
                    if (localMode) {
                        Path targetHome = localHome != null
                                ? localHome
                                : ai.kompile.cli.common.KompileHome.homeDirectory().toPath();
                        SyncArtifactDeployer.executeLocal(artifactPlan, targetHome, System.out::println);
                        Path localLauncher = ai.kompile.cli.common.util.KompileCliLauncher.resolveInstalledLauncher(targetHome);
                        resolvedRemoteBinary = (localLauncher != null
                                ? localLauncher
                                : targetHome.resolve("bin/kompile").toAbsolutePath().normalize()).toString();
                    } else {
                        String ssh = peer.path("ssh").asText();
                        int port = peer.path("port").asInt(-1);
                        SyncArtifactDeployer.executeSsh(artifactPlan, targetProbe, ssh, port, Path.of("ssh"), repoRoot, System.out::println);
                        resolvedRemoteBinary = targetProbe.kompileHome() + "/bin/kompile";
                    }
                    System.out.println("Runtime artifacts deployed.");
                }
                if (artifactsOnly) {
                    return 0;
                }
            }
        }

        Path scopeRoot = scopeRoot(scope);
        if (localMode) {
            Path targetHome = resolveLocalTargetHome(scope);
            if (KompileHomeIdentity.isSameKompileHome(scopeRoot, targetHome)) {
                System.err.println("Refusing to sync: local target '" + targetHome
                        + "' resolves to the same Kompile home as this instance (" + scopeRoot + ").");
                return 2;
            }
            if (SyncCatalog.includesHarness(components) && remoteUserHome != null) {
                Path localUser = userHome != null ? userHome : KompileHome.userHomeDirectory();
                if (KompileHomeIdentity.canonicalize(localUser).equals(KompileHomeIdentity.canonicalize(remoteUserHome))) {
                    System.err.println("Refusing to sync: --remote-user-home '" + remoteUserHome
                            + "' resolves to the same user home as this instance (" + localUser + ").");
                    return 2;
                }
            }
        }
        if (peer.hasNonNull("fingerprint")) {
            PeerIdentityGuard.Validation preCheck = PeerIdentityGuard.evaluateRemotePeer(
                    scopeRoot, peer.path("fingerprint").asText(""), peer.path("remoteHomeId").asText(""));
            if (!preCheck.valid()) {
                System.err.println("Refusing to sync with '" + effectivePeerName + "': " + preCheck.reason());
                return 2;
            }
        }
        SyncPaths paths = SyncPaths.configured(scopeRoot, scope.kind(), userHome);
        var localInventory = SyncInventoryScanner.scan(paths, components);
        reportMissingCredentials("Local", localInventory, components);
        if (resetBaseline) {
            store.resetBaseline(effectivePeerName, scope);
            System.out.println("Reset sync baseline for " + effectivePeerName + " [" + scope + "].");
        }
        Map<String, String> baseline = store.loadBaseline(effectivePeerName, scope);

        try (SyncSession session = new SyncSession(buildTransport(peer, components, scope), localInventory, baseline,
                paths::read, System.out::println)) {
            String peerHost = session.handshake();
            String peerMeta = formatPeerMetadata(session);
            System.out.println("Connected to " + peerHost + " (" + transportDescription(peer) + ")" + peerMeta);
            PeerIdentityGuard.Validation liveCheck = PeerIdentityGuard.evaluateRemotePeer(
                    scopeRoot, peer.path("fingerprint").asText(""), session.remoteHomeId());
            if (!liveCheck.valid()) {
                throw new IOException("Refusing to sync with '" + effectivePeerName + "': " + liveCheck.reason());
            }
            if (SyncCatalog.includesHarness(components) && session.remoteMountIdentity().isBlank()) {
                throw new IOException("Peer does not identify its harness mounts; update both Kompile installs.");
            }
            String mountIdentity = SyncSession.sha256((paths.mountIdentity() + "\n" + session.remoteMountIdentity()
                    + (peer.hasNonNull("fingerprint") ? "\n" + peer.path("fingerprint").asText().toLowerCase(java.util.Locale.ROOT) : ""))
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            store.validateBaselineMounts(effectivePeerName, scope, mountIdentity);

            var remoteInventory = session.remoteInventory(scope.kind(), components);
            reportMissingCredentials("Peer", remoteInventory, components);
            // Validate peer-provided paths before any payload can be read or written.
            for (var entries : remoteInventory.values()) for (SyncEntry entry : entries) paths.resolve(entry);
            SyncPlan plan = autoResolveMemoryIndexConflict(session.computePlan(allowDelete), paths);

            printPlan(plan, peerHost);

            if (plan.hasConflicts()) {
                if (forceRemote || forceLocal) {
                    plan = resolveConflicts(plan, forceRemote, allowDelete);
                    if (plan.hasConflicts()) {
                        System.err.println("The selected conflict winner deleted a file; --allow-delete is required. Nothing was transferred.");
                        return 3;
                    }
                    System.out.println(forceRemote
                            ? "Conflicts resolved in favor of the remote side."
                            : "Conflicts resolved in favor of the local side.");
                } else {
                    System.err.println("Conflicts detected; nothing was transferred.");
                    System.err.println("Resolve with --force-local or --force-remote, or run the wizard.");
                    return 3;
                }
            }

            if (dryRun) {
                System.out.println("Dry run: no changes were applied.");
                return 0;
            }
            if (plan.isNoop()) {
                saveBaseline(plan, dir, allowDelete, baseline, effectivePeerName, scope, store, mountIdentity);
                System.out.println("Already in sync.");
                return 0;
            }

            if (!assumeYes && System.console() != null) {
                if (!confirm("Apply this sync plan?")) {
                    System.out.println("Cancelled.");
                    return 0;
                }
            }

            apply(session, paths, plan, dir, allowDelete, baseline, effectivePeerName, scope, store, mountIdentity);
            return 0;
        }
    }

    RemoteInstallProbe probeTarget(ObjectNode peer) throws IOException {
        if (localMode) {
            Path targetHome = localHome != null
                    ? localHome
                    : ai.kompile.cli.common.KompileHome.homeDirectory().toPath();
            return RemoteInstallProbe.probeLocal(targetHome);
        }
        if (peer.hasNonNull("address")) {
            return null;
        }
        String ssh = peer.path("ssh").asText("");
        if (ssh.isBlank()) return null;
        int port = peer.path("port").asInt(-1);
        String remoteHome = peer.path("remoteHome").asText("");
        return RemoteInstallProbe.probeSsh(ssh, port, Path.of("ssh"), remoteHome);
    }

    private static ObjectNode adHocSshPeer(String ssh, int port, Path remoteHome, String backend) {
        ObjectNode node = SyncProtocol.mapper().createObjectNode();
        node.put("ssh", ssh);
        if (port > 0) node.put("port", port);
        if (remoteHome != null) node.put("remoteHome", remoteHome.toString());
        if (backend != null && !backend.isBlank() && !"auto".equalsIgnoreCase(backend)) {
            node.put("backend", backend.trim());
        }
        return node;
    }

    private static String resolvePeerKey(String raw) {
        String sanitized = raw.replaceAll("[^A-Za-z0-9._-]", "_");
        if (sanitized.isEmpty() || !Character.isLetterOrDigit(sanitized.charAt(0))) {
            sanitized = "p" + sanitized;
        }
        return sanitized;
    }

    private static void printEmptyInstallHelp(String peerName, ObjectNode peer, RemoteInstallProbe probe) {
        System.err.println("Target '" + peerName + "' does not have Kompile installed yet:");
        System.err.println("  Home:     " + probe.kompileHome() + " (real home: " + probe.realHome() + ")");
        System.err.println("  Platform: " + probe.platform());
        System.err.println("  Backend:  " + probe.effectiveBackend() + " (hardware detected)");
        System.err.println("  Java:     " + (probe.javaVersion().isBlank() ? "NOT FOUND (install Java 17+ or use --from-release)" : probe.javaVersion()));
        String targetFlag = peer.hasNonNull("name") ? peerName : "--ssh " + peer.path("ssh").asText();
        System.err.println("Bootstrap it in one command:");
        System.err.println("  kompile sync " + targetFlag + " --bootstrap --backend " + probe.effectiveBackend() + " --yes");
    }

    private static void printArtifactPlan(SyncArtifactDeployer.DeploymentPlan plan, RemoteInstallProbe probe) {
        System.out.println();
        System.out.println("Runtime artifact plan (" + plan.strategy() + "):");
        System.out.println("  Target:   " + probe.kompileHome() + " (" + plan.targetPlatform() + ", backend=" + plan.targetBackend() + ")");
        System.out.println("  Local:    " + plan.localPlatform() + ", backend=" + plan.localBackend());
        System.out.println("  Reason:   " + plan.reason());
        for (var item : plan.items()) {
            String src = item.localSource() != null ? item.localSource().toString()
                    : (plan.strategy() == SyncArtifactDeployer.Strategy.REMOTE_INSTALL_SCRIPT ? "<install.sh>" : "<build for " + plan.targetBackend() + ">");
            System.out.println("  + " + item.spec().relativeDest() + "  ←  " + src);
        }
    }

    private static String formatPeerMetadata(SyncSession session) {
        List<String> parts = new java.util.ArrayList<>();
        if (!session.remotePlatform().isBlank()) parts.add(session.remotePlatform());
        if (!session.remoteBackendProfile().isBlank()) parts.add("backend=" + session.remoteBackendProfile());
        if (!session.remoteCliVersion().isBlank()) parts.add("v" + session.remoteCliVersion());
        return parts.isEmpty() ? "" : " [" + String.join(", ", parts) + "]";
    }

    SyncTransport buildTransport(ObjectNode peer, List<String> components, SyncScope scope) {
        List<String> options = new java.util.ArrayList<>(List.of("--components", String.join(",", components),
                "--scope", scope.kind()));
        if (remoteUserHome != null) {
            options.add("--user-home");
            options.add(remoteUserHome.toString());
        }
        if (localMode) {
            Path home = resolveLocalTargetHome(scope);
            Path binary = localBinary != null ? localBinary : defaultBinary();
            return SyncTransport.localSubprocess(binary, home, Map.of(), options);
        }
        if (peer.hasNonNull("address")) {
            if (scope.isProject()) throw new IllegalArgumentException("Address-based peers expose a fixed global profile; use SSH for project sync.");
            return openPeerConnection(peer);
        }
        String ssh = peer.path("ssh").asText();
        int port = peer.path("port").asInt(-1);
        String remoteHome = peer.path("remoteHome").asText("");
        if (!remoteHome.isBlank()) {
            options.add("--home");
            options.add(remoteHome);
        } else if (scope.isProject()) {
            options.add("--home");
            options.add(scope.projectId());
        }
        return SyncTransport.ssh(ssh, port, Path.of("ssh"), Map.of(), options, resolvedRemoteBinary);
    }

    private static PeerConnection openPeerConnection(ObjectNode peer) {
        try {
            return new PeerConnection(peer.path("address").asText(), peer.path("fingerprint").asText(),
                    PeerTls.readSecret(Path.of(peer.path("tokenFile").asText())));
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot read peer token file.", e);
        }
    }

    private Path resolveLocalTargetHome(SyncScope scope) {
        if (localHome != null) {
            return localHome;
        }
        if (scope.isProject()) {
            return Path.of(scope.projectId());
        }
        if (remoteUserHome != null) {
            return remoteUserHome.resolve(".kompile");
        }
        return KompileHome.homeDirectory().toPath();
    }

    private String transportDescription(ObjectNode peer) {
        return localMode
                ? "local:" + (localHome != null ? localHome : "~/.kompile")
                : peer.path("address").asText("ssh:" + peer.path("ssh").asText("?"));
    }

    private static Path defaultBinary() {
        Path self = ai.kompile.utils.NativeImageInfo.getExecutablePathAsPath();
        if (self != null && Files.isRegularFile(self)) {
            return self;
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            for (String dir : pathEnv.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
                if (dir.isBlank()) {
                    continue;
                }
                Path candidate = Path.of(dir, "kompile");
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return candidate;
                }
            }
        }
        throw new IllegalStateException("Cannot locate a kompile binary for --local sync; pass --binary.");
    }

    static Path scopeRoot(SyncScope scope) {
        if (scope.isProject()) {
            Path projectRoot = Path.of(scope.projectId());
            Path kompileDir = projectRoot.resolve(".kompile");
            if (!Files.isDirectory(kompileDir)) {
                throw new IllegalArgumentException("not a kompile project (missing .kompile): " + projectRoot);
            }
            return kompileDir;
        }
        return ai.kompile.cli.common.KompileHome.homeDirectory().toPath();
    }

    private static SyncSession.Direction parseDirection(String token) {
        switch (token.toLowerCase(java.util.Locale.ROOT)) {
            case "push": return SyncSession.Direction.PUSH;
            case "pull": return SyncSession.Direction.PULL;
            case "both": return SyncSession.Direction.BOTH;
            default:
                throw new IllegalArgumentException("Unknown direction: " + token + " (push|pull|both)");
        }
    }

    /** Select the winning content, or its deletion only with explicit authorization. */
    static SyncPlan autoResolveMemoryIndexConflict(SyncPlan original, SyncPaths mounts) {
        if (!original.hasConflicts()) {
            return original;
        }
        Path indexFile = mounts.componentRoot(SyncCatalog.MEMORIES).resolve("MEMORY.md");
        if (!MemoryTool.isDerivedMemoryIndexOnly(indexFile)) {
            return original;
        }
        boolean changed = false;
        SyncPlan plan = new SyncPlan();
        for (SyncPlan.Item item : original.items()) {
            if (item.action() == SyncPlan.Action.CONFLICT
                    && SyncCatalog.MEMORIES.equals(item.entry().component())
                    && "MEMORY.md".equals(item.entry().relativePath())) {
                plan.add(new SyncPlan.Item(item.entry(), SyncPlan.Action.NOOP,
                        item.localHash(), item.remoteHash(), item.baselineHash()));
                changed = true;
            } else {
                plan.add(item);
            }
        }
        if (changed) {
            original.notes().forEach((c, notes) -> notes.forEach(n -> plan.note(c, n)));
            return plan;
        }
        return original;
    }

    static void reconcileMemoriesAfterApply(SyncPlan plan, SyncPaths paths, SyncSession.Direction direction,
                                            boolean allowDelete, Map<String, String> baseline, String peerName,
                                            SyncScope scope, SyncPeerStore store, String mountIdentity) throws IOException {
        boolean touchedMemories = plan.items().stream().anyMatch(i ->
                SyncCatalog.MEMORIES.equals(i.entry().component())
                        && (i.action() != SyncPlan.Action.NOOP || "MEMORY.md".equals(i.entry().relativePath())));
        if (touchedMemories) {
            MemoryTool.reconcileIndexBestEffort(paths.componentRoot(SyncCatalog.MEMORIES));
        }
        saveBaseline(plan, direction, allowDelete, baseline, peerName, scope, store, mountIdentity);
        if (touchedMemories) {
            Path indexFile = paths.componentRoot(SyncCatalog.MEMORIES).resolve("MEMORY.md");
            if (Files.isRegularFile(indexFile) && MemoryTool.isDerivedMemoryIndexOnly(indexFile)) {
                Map<String, String> updated = new HashMap<>(store.loadBaseline(peerName, scope));
                updated.put(SyncCatalog.MEMORIES + "/MEMORY.md", SyncSession.sha256(Files.readAllBytes(indexFile)));
                store.saveBaseline(peerName, scope, updated, Map.of(
                        "syncedAt", Instant.now().toString(),
                        "direction", direction.toString(),
                        "mountIdentity", mountIdentity));
            }
        }
    }

    static SyncPlan resolveConflicts(SyncPlan original, boolean takeRemote, boolean allowDelete) {
        SyncPlan plan = new SyncPlan();
        for (SyncPlan.Item item : original.items()) {
            if (item.action() == SyncPlan.Action.CONFLICT) {
                if (takeRemote && item.remoteHash() != null) {
                    plan.add(new SyncPlan.Item(item.entry(), SyncPlan.Action.COPY_TO_LOCAL,
                            item.localHash(), item.remoteHash(), item.baselineHash()));
                } else if (!takeRemote && item.localHash() != null) {
                    plan.add(new SyncPlan.Item(item.entry(), SyncPlan.Action.COPY_TO_REMOTE,
                            item.localHash(), item.remoteHash(), item.baselineHash()));
                } else if (allowDelete) {
                    plan.add(new SyncPlan.Item(item.entry(), takeRemote ? SyncPlan.Action.DELETE_LOCAL : SyncPlan.Action.DELETE_REMOTE,
                            item.localHash(), item.remoteHash(), item.baselineHash()));
                } else {
                    plan.add(item);
                }
            } else {
                plan.add(item);
            }
        }
        return plan;
    }

    private static void printPlan(SyncPlan plan, String peerHost) {
        System.out.println();
        System.out.println("Sync plan vs " + peerHost + ":");
        for (SyncPlan.Item item : plan.items()) {
            if (item.action() != SyncPlan.Action.NOOP) {
                System.out.println("  " + item);
            }
        }
        System.out.println("  (" + plan.count(SyncPlan.Action.NOOP) + " unchanged)");
        plan.notes().forEach((component, notes) -> {
            System.out.println("  notes [" + component + "]:");
            notes.forEach(n -> System.out.println("    - " + n));
        });
    }

    /**
     * Applies the plan through the session (protocol side for the remote,
     * direct file IO for the local side) and advances the baseline only for
     * actions that actually ran given the direction and deletion policy.
     */
    private static void apply(SyncSession session,
                              SyncPaths paths,
                              SyncPlan plan,
                              SyncSession.Direction direction,
                              boolean allowDelete,
                              Map<String, String> baseline,
                              String peerName,
                              SyncScope scope,
                              SyncPeerStore store,
                              String mountIdentity) throws IOException {

        SyncSession.LocalSink localSink = new SyncSession.LocalSink() {
            @Override
            public void write(SyncEntry entry, byte[] bytes) throws IOException {
                paths.checkUnchanged(entry, plannedLocalHash(plan, entry));
                paths.write(entry, bytes);
            }

            @Override
            public void delete(SyncEntry entry) throws IOException {
                paths.checkUnchanged(entry, plannedLocalHash(plan, entry));
                paths.delete(entry);
            }
        };

        session.apply(plan, localSink, direction, allowDelete);
        reconcileMemoriesAfterApply(plan, paths, direction, allowDelete, baseline, peerName, scope, store, mountIdentity);
        System.out.println("Sync complete. Baseline updated.");
    }

    static void saveBaseline(SyncPlan plan, SyncSession.Direction direction, boolean allowDelete,
                                     Map<String, String> baseline, String peerName, SyncScope scope,
                                     SyncPeerStore store, String mountIdentity) throws IOException {
        Map<String, String> nextBaseline = new HashMap<>(baseline);
        for (SyncPlan.Item item : plan.items()) {
            String key = item.entry().component() + "/" + item.entry().relativePath();
            boolean ran = switch (item.action()) {
                case COPY_TO_REMOTE -> direction != SyncSession.Direction.PULL;
                case DELETE_REMOTE -> direction != SyncSession.Direction.PULL && allowDelete;
                case COPY_TO_LOCAL -> direction != SyncSession.Direction.PUSH;
                case DELETE_LOCAL -> direction != SyncSession.Direction.PUSH && allowDelete;
                case NOOP -> java.util.Objects.equals(item.localHash(), item.remoteHash());
                default -> false;
            };
            if (!ran) {
                continue;
            }
            switch (item.action()) {
                case COPY_TO_REMOTE -> nextBaseline.put(key, item.localHash());
                case COPY_TO_LOCAL -> nextBaseline.put(key, item.remoteHash());
                case DELETE_REMOTE, DELETE_LOCAL -> nextBaseline.remove(key);
                case NOOP -> {
                    if (item.localHash() == null) nextBaseline.remove(key);
                    else nextBaseline.put(key, item.localHash());
                }
                default -> { }
            }
        }
        Map<String, String> meta = Map.of(
                "syncedAt", java.time.Instant.now().toString(),
                "direction", direction.toString(),
                "mountIdentity", mountIdentity);
        store.saveBaseline(peerName, scope, nextBaseline, meta);
    }

    private static void reportMissingCredentials(String side, Map<String, List<SyncEntry>> inventory, List<String> components) {
        if (!components.contains(SyncCatalog.HARNESS_CREDENTIALS)) return;
        var entries = inventory.getOrDefault(SyncCatalog.HARNESS_CREDENTIALS, List.of());
        for (String provider : List.of("codex", "claude")) {
            if (entries.stream().noneMatch(entry -> entry.relativePath().startsWith(provider + "/"))) {
                System.err.println(side + ": no file-based " + provider + " credentials found; keychain/environment logins are not exported.");
            }
        }
    }

    static String plannedLocalHash(SyncPlan plan, SyncEntry entry) {
        return plan.items().stream().filter(item -> item.entry().packagePath().equals(entry.packagePath()))
                .findFirst().orElseThrow().localHash();
    }

    private static boolean confirm(String prompt) throws IOException {
        System.out.print(prompt + " [y/N] ");
        String line = new java.io.BufferedReader(
                new java.io.InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
        return line != null && line.trim().equalsIgnoreCase("y");
    }

    /** Baseline status subcommand. */
    @Command(name = "status", mixinStandardHelpOptions = true,
            description = "Show the saved sync baseline for peers.")
    public static class Status implements Callable<Integer> {

        static final String STATUS = "status";

        @Parameters(index = "0", arity = "0..1", description = "Peer name (omit for all).")
        private String peerName;

        @Option(names = "--scope", defaultValue = "global", description = "global or project:<path>.")
        private String scopeToken;

        @Override
        public Integer call() throws Exception {
            SyncPeerStore store = new SyncPeerStore(
                    ai.kompile.cli.common.KompileHome.homeDirectory().toPath());
            SyncScope scope = SyncScope.parse(scopeToken);
            List<String> peers = peerName != null ? List.of(peerName) : store.listPeers();
            if (peers.isEmpty()) {
                System.out.println("No peers registered.");
                return 0;
            }
            for (String peer : peers) {
                Map<String, String> baseline = store.loadBaseline(peer, scope);
                System.out.println(peer + " [" + scope + "] baseline: " + baseline.size() + " entries");
            }
            return 0;
        }
    }
}
