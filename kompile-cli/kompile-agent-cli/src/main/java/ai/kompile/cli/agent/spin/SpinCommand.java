/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.agent.spin;

import ai.kompile.cli.common.gc.SessionTmpPaths;
import picocli.CommandLine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;

/** Create, validate, package, install, and launch custom Kompile distributions. */
@CommandLine.Command(name = "spin",
        description = "Build and run installable Kompile spins with custom prompts, MCP tools, and models.",
        mixinStandardHelpOptions = true,
        subcommands = {
                SpinCommand.Init.class,
                SpinCommand.Component.class,
                SpinCommand.Keygen.class,
                SpinCommand.Sign.class,
                SpinCommand.Validate.class,
                SpinCommand.Build.class,
                SpinCommand.BundleInstaller.class,
                SpinCommand.Install.class,
                SpinCommand.ListInstalled.class,
                SpinCommand.Upgrade.class,
                SpinCommand.Rollback.class,
                SpinCommand.Uninstall.class,
                SpinCommand.Qualify.class,
                SpinCommand.Provision.class,
                SpinCommand.SupportBundle.class,
                SpinCommand.Launch.class,
                SpinCommand.Exec.class,
                SpinCommand.Doctor.class
        })
public final class SpinCommand implements Callable<Integer> {
    @Override
    public Integer call() {
        new CommandLine(this).usage(System.err);
        return 0;
    }

    @CommandLine.Command(name = "init", description = "Create a new spin source directory.",
            mixinStandardHelpOptions = true)
    public static final class Init implements Callable<Integer> {
        @CommandLine.Parameters(index = "0", description = "Directory to create")
        private Path directory;
        @CommandLine.Option(names = "--id", description = "Stable lowercase spin id")
        private String id;
        @CommandLine.Option(names = "--version", defaultValue = "0.1.0",
                description = "Initial spin version")
        private String version;
        @CommandLine.Option(names = "--display-name", description = "Human-readable name")
        private String displayName;
        @CommandLine.Option(names = {"--project", "--v2"},
                description = "Create a v2 project-backed spin with kompile.project.json distribution composition")
        private boolean projectBacked;
        @CommandLine.Option(names = "--delivery", defaultValue = "native",
                description = "Project-backed delivery mode: native, mixed, or jar (default: native)")
        private String delivery;
        @CommandLine.Option(names = "--web-bind", defaultValue = "127.0.0.1",
                description = "Local web chat bind address for project-backed spins (default: 127.0.0.1)")
        private String webBind;
        @CommandLine.Option(names = "--no-web",
                description = "Disable default local web chat for project-backed spins")
        private boolean noWeb;
        @CommandLine.Option(names = "--runtime-dir",
                description = "Optional Kompile distribution directory to register Kompile runtime components")
        private Path runtimeDirectory;

        @Override
        public Integer call() {
            try {
                Path root = directory.toAbsolutePath().normalize();
                String resolvedId = id == null || id.isBlank()
                        ? slug(root.getFileName().toString()) : id.trim();
                String resolvedDisplay = displayName == null || displayName.isBlank()
                        ? title(resolvedId) : displayName.trim();
                if (!resolvedId.matches("[a-z][a-z0-9-]{0,62}")) {
                    throw new IOException("Invalid spin id: " + resolvedId);
                }
                if (version == null || !version.matches("[A-Za-z0-9][A-Za-z0-9._+-]{0,127}")) {
                    throw new IOException("Invalid spin version: " + version);
                }
                if (Files.isSymbolicLink(root)) {
                    throw new IOException("Spin directory must not be a symbolic link: " + root);
                }
                if (Files.exists(root)) {
                    try (var files = Files.list(root)) {
                        if (files.findAny().isPresent()) {
                            throw new IOException("Spin directory is not empty: " + root);
                        }
                    }
                }
                Files.createDirectories(root.resolve("tools"));
                Files.createDirectories(root.resolve("skills"));
                if (projectBacked) {
                    String resolvedDelivery = delivery == null ? "native" : delivery.trim().toLowerCase(Locale.ROOT);
                    if (!java.util.Set.of("native", "mixed", "jar").contains(resolvedDelivery)) {
                        throw new IOException("--delivery must be native, mixed, or jar");
                    }
                    Files.createDirectories(root.resolve("components"));
                    Files.createDirectories(root.resolve("targets"));
                    Files.createDirectories(root.resolve("project/data/models"));
                    Files.createDirectories(root.resolve("project/data/pipelines"));
                    Files.createDirectories(root.resolve("project/config"));
                    Files.writeString(root.resolve("spin.yaml"), """
                            schemaVersion: '2'
                            metadata:
                              id: %s
                              version: %s
                              displayName: %s
                              command: %s
                            runtime:
                              delivery: embedded
                            project:
                              template: project
                            """.formatted(resolvedId, version, yamlScalar(resolvedDisplay), resolvedId));
                    Files.writeString(root.resolve("agent.yaml"), """
                            schemaVersion: '1'
                            metadata:
                              name: %s
                              description: %s
                            engine: cli-loop
                            systemPrompt:
                              path: prompt.md
                            instructions:
                              - instructions.md
                            role:
                              name: %s
                              displayName: %s
                              canSpawn: false
                              tools: '*'
                            skills: []
                            mcp:
                              servers: []
                            """.formatted(resolvedId,
                            yamlScalar("Project-backed Kompile spin " + resolvedDisplay), resolvedId,
                            yamlScalar(resolvedDisplay)));
                    String bind = webBind == null || webBind.isBlank() ? "127.0.0.1" : webBind.trim();
                    Files.writeString(root.resolve("project/kompile.project.json"), """
                            {
                              "schemaVersion": 1,
                              "projectId": "%s",
                              "name": "%s",
                              "description": "Curated Kompile spin project",
                              "tags": ["%s", "spin"],
                              "models": [],
                              "pipelines": [],
                              "workflows": [],
                              "components": [],
                              "modules": [],
                              "metadata": {
                                "productName": "%s"
                              },
                              "distribution": {
                                "delivery": "%s",
                                "materialization": "bundle",
                                "buildTier": "assemble",
                                "software": [],
                                "targets": [],
                                "web": {
                                  "enabled": %s,
                                  "bind": "%s"
                                }
                              }
                            }
                            """.formatted(resolvedId, jsonEscape(resolvedDisplay), resolvedId,
                            jsonEscape(resolvedDisplay), resolvedDelivery, !noWeb, jsonEscape(bind)));
                    Files.writeString(root.resolve("prompt.md"),
                            "You are " + resolvedDisplay + ". Follow the packaged instructions and use tools when needed.\n");
                    Files.writeString(root.resolve("instructions.md"),
                            "Use only authoritative tool results for stateful claims. Never embed credentials in this spin.\n");
                    if (runtimeDirectory != null) {
                        SpinComponentManager.add(root, new SpinComponentManager.AddRequest(
                                "kompile-runtime", null, null, version, null, null, null, null, false,
                                null, null, null, false, false, null, null, null, null, null, null,
                                null, null, "bundle", "assemble", runtimeDirectory.toAbsolutePath().normalize(), true));
                        SpinDefinition definition = SpinDefinition.load(root, runtimeDirectory.toAbsolutePath().normalize());
                        System.out.println("Created v2 project-backed spin " + definition.id() + " at " + root);
                    } else {
                        System.out.println("Created v2 project-backed spin " + resolvedId + " at " + root);
                        System.out.println("Next: add components with 'kompile spin component add " + root
                                + " --type ...' and package with 'kompile spin build " + root + " --runtime-dir <kompile-dist>'");
                    }
                    return 0;
                }
                Files.createDirectories(root.resolve("models"));
                Files.createDirectories(root.resolve("workspace/data/input_documents"));
                Files.writeString(root.resolve("spin.yaml"), """
                        schemaVersion: '1'
                        metadata:
                          id: %s
                          version: %s
                          displayName: %s
                          command: %s
                        runtime:
                          delivery: thin
                        """.formatted(resolvedId, version, yamlScalar(resolvedDisplay), resolvedId));
                Files.writeString(root.resolve("agent.yaml"), """
                        schemaVersion: '1'
                        metadata:
                          name: %s
                          description: %s
                        engine: cli-loop
                        systemPrompt:
                          path: prompt.md
                        instructions:
                          - instructions.md
                        role:
                          name: %s
                          displayName: %s
                          canSpawn: false
                          tools: '*'
                        models: []
                        mcp:
                          servers: []
                        """.formatted(resolvedId,
                        yamlScalar("Custom Kompile spin " + resolvedDisplay), resolvedId,
                        yamlScalar(resolvedDisplay)));
                Files.writeString(root.resolve("prompt.md"),
                        "You are " + resolvedDisplay + ". Follow the packaged instructions and use tools when needed.\n");
                Files.writeString(root.resolve("instructions.md"),
                        "Use only authoritative tool results for stateful claims. Never embed credentials in this spin.\n");
                Files.writeString(root.resolve("tools/README.md"), """
                        # Bundled MCP tools

                        Put an MCP stdio executable here, then declare it in `agent.yaml`:

                        ```yaml
                        mcp:
                          servers:
                            - id: my-tools
                              command: tools/my-mcp-server
                              bundled: true
                              executable: true
                              required: true
                        ```
                        """);
                Files.writeString(root.resolve("models/README.md"), """
                        # Bundled models

                        Put model artifacts here, then declare them in `agent.yaml`:

                        ```yaml
                        models:
                          - id: local-model
                            path: models/model.gguf
                            tokenizer: models/tokenizer.json
                            provider: kompile-local
                            default: true
                        ```
                        """);
                SpinDefinition definition = SpinDefinition.load(root);
                System.out.println("Created spin " + definition.id() + " at " + root);
                return 0;
            } catch (Exception e) {
                System.err.println("Could not initialize spin: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "keygen",
            description = "Generate an Ed25519 publisher key pair for spin releases.",
            mixinStandardHelpOptions = true)
    public static final class Keygen implements Callable<Integer> {
        @CommandLine.Option(names = "--private-key", required = true,
                description = "PEM private-key output (keep outside the spin source)")
        private Path privateKey;
        @CommandLine.Option(names = "--public-key", required = true,
                description = "PEM public-key output to distribute to users")
        private Path publicKey;
        @CommandLine.Option(names = "--force",
                description = "Replace existing key files")
        private boolean force;

        @Override
        public Integer call() {
            try {
                SpinSignature.KeyFiles keys = SpinSignature.generateKeyPair(
                        privateKey, publicKey, force);
                System.out.println("Generated Ed25519 publisher key pair");
                System.out.println("  private: " + keys.privateKey());
                System.out.println("  public:  " + keys.publicKey());
                System.out.println("  key sha256: " + keys.publicKeySha256());
                return 0;
            } catch (Exception e) {
                System.err.println("Could not generate publisher keys: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "sign",
            description = "Create a detached Ed25519 signature for a .kspin archive.",
            mixinStandardHelpOptions = true)
    public static final class Sign implements Callable<Integer> {
        @CommandLine.Parameters(index = "0", description = ".kspin archive to sign")
        private Path archive;
        @CommandLine.Option(names = "--private-key", required = true,
                description = "Publisher PEM private key")
        private Path privateKey;
        @CommandLine.Option(names = {"-o", "--output"},
                description = "Detached signature output (default: <archive>.sig)")
        private Path output;

        @Override
        public Integer call() {
            try {
                SpinArchive.Identity identity = SpinArchive.readIdentity(archive);
                Path target = output == null ? SpinSignature.defaultSignaturePath(archive)
                        : output.toAbsolutePath().normalize();
                SpinSignature.Signed signed = SpinSignature.sign(archive, privateKey, target);
                System.out.println("Signed spin: " + identity.id() + " " + identity.version());
                System.out.println("  signature: " + signed.signatureFile());
                System.out.println("  sha256:    " + signed.archiveSha256());
                return 0;
            } catch (Exception e) {
                System.err.println("Could not sign spin: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "validate", description = "Validate a spin directory or .kspin archive.",
            mixinStandardHelpOptions = true)
    public static final class Validate implements Callable<Integer> {
        @CommandLine.Parameters(index = "0", description = "Spin directory or .kspin archive")
        private Path source;
        @CommandLine.Option(names = "--signature",
                description = "Detached signature (default with --trusted-key: <archive>.sig)")
        private Path signature;
        @CommandLine.Option(names = "--trusted-key",
                description = "Trusted publisher PEM public key; requires a valid signature")
        private Path trustedKey;
        @CommandLine.Option(names = "--runtime-dir",
                description = "Optional Kompile distribution directory when validating a v2 spin source before packaging")
        private Path runtimeDirectory;

        @Override
        public Integer call() {
            Path temporary = null;
            try {
                SpinDefinition definition;
                SpinSignature.Verification publisher = null;
                if (Files.isDirectory(source)) {
                    if (signature != null || trustedKey != null) {
                        throw new IOException("Publisher signatures apply to .kspin archives, not source directories");
                    }
                    Path supplied = runtimeDirectory == null ? null : runtimeDirectory.toAbsolutePath().normalize();
                    definition = SpinDefinition.load(source, supplied);
                    if (definition.projectBacked() && supplied != null) {
                        SpinDefinition.validateProjectRuntime(definition.project(), supplied,
                                definition.requiresLocalModelRuntime());
                    }
                } else {
                    temporary = SessionTmpPaths.createTempDirectory("kompile-spin-validate-");
                    try (SpinSignature.VerifiedArchive verified = stagePublisher(
                            source, signature, trustedKey)) {
                        Path archive = verified == null ? source : verified.archive();
                        publisher = verified == null ? null : verified.verification();
                        definition = SpinArchive.extractVerified(archive, temporary);
                    }
                }
                printDefinition(definition);
                if (publisher != null) {
                    System.out.println("Publisher key SHA-256: " + publisher.publicKeySha256());
                }
                System.out.println("Status: valid");
                return 0;
            } catch (Exception e) {
                System.err.println("Invalid spin: " + e.getMessage());
                return 1;
            } finally {
                SpinArchive.deleteTree(temporary);
            }
        }
    }

    @CommandLine.Command(name = "build", description = "Build a deterministic .kspin archive.",
            mixinStandardHelpOptions = true)
    public static final class Build implements Callable<Integer> {
        @CommandLine.Parameters(index = "0", description = "Spin source directory")
        private Path source;
        @CommandLine.Option(names = {"-o", "--output"}, description = "Output .kspin path")
        private Path output;
        @CommandLine.Option(names = "--runtime-dir",
                description = "Extracted Kompile distribution to embed under runtime/")
        private Path runtimeDirectory;
        @CommandLine.Option(names = "--signing-key",
                description = "Publisher PEM private key; must be outside the spin source")
        private Path signingKey;
        @CommandLine.Option(names = "--signature-output",
                description = "Detached signature output (default: <archive>.sig)")
        private Path signatureOutput;

        @Override
        public Integer call() {
            try {
                Path root = source.toAbsolutePath().normalize();
                Path target = output == null
                        ? root.resolveSibling(root.getFileName() + ".kspin")
                        : output.toAbsolutePath().normalize();
                if (signatureOutput != null && signingKey == null) {
                    throw new IOException("--signature-output requires --signing-key");
                }
                Path signatureTarget = null;
                if (signingKey != null) {
                    SpinSignature.validatePrivateKey(signingKey);
                    if (signingKey.toRealPath().startsWith(root.toRealPath())) {
                        throw new IOException("Signing key must be outside the spin source so it cannot be bundled");
                    }
                    signatureTarget = signatureOutput == null
                            ? SpinSignature.defaultSignaturePath(target)
                            : signatureOutput.toAbsolutePath().normalize();
                    if (signatureTarget.startsWith(root)) {
                        throw new IOException("Signature output must be outside the spin source");
                    }
                }
                SpinArchive.BuildResult result = SpinArchive.build(root, target, runtimeDirectory);
                System.out.println("Built spin: " + result.archive());
                System.out.println("  id:      " + result.id());
                System.out.println("  version: " + result.version());
                System.out.println("  sha256:  " + result.sha256());
                System.out.println("  bytes:   " + result.bytes());
                if (signingKey != null) {
                    try {
                        SpinSignature.Signed signed = SpinSignature.sign(
                                result.archive(), signingKey, signatureTarget);
                        System.out.println("  signature: " + signed.signatureFile());
                    } catch (Exception e) {
                        Files.deleteIfExists(signatureTarget);
                        throw e;
                    }
                }
                return 0;
            } catch (Exception e) {
                System.err.println("Could not build spin: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "install", description = "Verify and install a .kspin archive.",
            mixinStandardHelpOptions = true)
    public static final class Install implements Callable<Integer> {
        @CommandLine.Parameters(index = "0", description = ".kspin archive")
        private Path archive;
        @CommandLine.Option(names = "--home", description = "Spin home (default: ~/.<spin-id>)")
        private Path home;
        @CommandLine.Option(names = "--signature",
                description = "Detached signature (default with --trusted-key: <archive>.sig)")
        private Path signature;
        @CommandLine.Option(names = "--trusted-key",
                description = "Trusted publisher PEM public key; requires a valid signature")
        private Path trustedKey;

        @Override
        public Integer call() {
            try {
                SpinInstallation.Installed installed = SpinInstallation.install(
                        archive, home, signature, trustedKey);
                System.out.println("Installed " + installed.definition().displayName()
                        + " " + installed.definition().version());
                System.out.println("  home:      " + installed.home());
                System.out.println("  release:   " + installed.release());
                System.out.println("  workspace: " + installed.workspace());
                if (installed.publisherKeySha256() != null) {
                    System.out.println("  publisher key sha256: "
                            + installed.publisherKeySha256());
                }
                System.out.println("  command:   " + installed.home().resolve("bin")
                        .resolve(installed.definition().commandName()));
                return 0;
            } catch (Exception e) {
                System.err.println("Could not install spin: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "launch", aliases = "run",
            description = "Launch the current installed spin.", mixinStandardHelpOptions = true)
    public static final class Launch implements Callable<Integer> {
        @CommandLine.Option(names = "--home", required = true, description = "Installed spin home")
        private Path home;
        @CommandLine.Unmatched
        private List<String> arguments = new ArrayList<>();

        @Override
        public Integer call() {
            try {
                return SpinLauncher.launch(home, arguments);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return 130;
            } catch (Exception e) {
                System.err.println("Could not launch spin: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "exec", description = "Run one headless turn through an installed spin.",
            mixinStandardHelpOptions = true)
    public static final class Exec implements Callable<Integer> {
        @CommandLine.Option(names = "--home", required = true, description = "Installed spin home")
        private Path home;
        @CommandLine.Parameters(arity = "1..*", description = "Prompt and optional chat arguments")
        private List<String> prompt = new ArrayList<>();

        @Override
        public Integer call() {
            try {
                List<String> args = new ArrayList<>();
                args.add("exec");
                args.addAll(prompt);
                return SpinLauncher.launch(home, args);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return 130;
            } catch (Exception e) {
                System.err.println("Could not execute spin: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "doctor", description = "Verify an installed spin and its artifacts.",
            mixinStandardHelpOptions = true)
    public static final class Doctor implements Callable<Integer> {
        @CommandLine.Option(names = "--home", required = true, description = "Installed spin home")
        private Path home;

        @Override
        public Integer call() {
            return SpinLauncher.doctor(home);
        }
    }

    @CommandLine.Command(name = "list", aliases = "ls",
            description = "List installed spins or installed releases under a spin home.",
            mixinStandardHelpOptions = true)
    public static final class ListInstalled implements Callable<Integer> {
        @CommandLine.Option(names = "--home",
                description = "Specific installed spin home (if omitted, scans user home for installed spins)")
        private Path home;
        @CommandLine.Option(names = "--base-dir",
                description = "Base directory to scan for installed spins when --home is omitted")
        private Path baseDir;

        @Override
        public Integer call() {
            try {
                if (home != null) {
                    List<SpinInstallation.ReleaseInfo> releases = SpinInstallation.listReleases(home);
                    if (releases.isEmpty()) {
                        System.out.println("No releases installed under " + home.toAbsolutePath().normalize());
                        return 0;
                    }
                    System.out.println("Releases under " + home.toAbsolutePath().normalize() + ":");
                    for (SpinInstallation.ReleaseInfo rel : releases) {
                        StringBuilder flags = new StringBuilder();
                        if (rel.active()) flags.append(" [active]");
                        if (rel.previous()) flags.append(" [previous]");
                        if (!rel.valid()) flags.append(" [INVALID: ").append(rel.error()).append("]");
                        System.out.println("  - " + rel.releaseId()
                                + " (id=" + rel.spinId() + ", version=" + rel.version() + ")" + flags);
                    }
                    return 0;
                }
                List<SpinInstallation.InstalledSpinSummary> spins = SpinInstallation.listInstalledHomes(baseDir);
                if (spins.isEmpty()) {
                    System.out.println("No installed spins found.");
                    return 0;
                }
                for (SpinInstallation.InstalledSpinSummary spin : spins) {
                    System.out.println(spin.spinId() + " " + spin.version()
                            + " (release=" + spin.activeReleaseId()
                            + ", releases=" + spin.releaseCount()
                            + ", home=" + spin.home() + ")");
                }
                return 0;
            } catch (Exception e) {
                System.err.println("Could not list installed spins: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "upgrade",
            description = "Upgrade an installed spin from a local .kspin archive or verified URL.",
            mixinStandardHelpOptions = true)
    public static final class Upgrade implements Callable<Integer> {
        @CommandLine.Parameters(index = "0", description = "Local .kspin path or https:// / file:// URL")
        private String source;
        @CommandLine.Option(names = "--home", description = "Spin home (default: ~/.<spin-id>)")
        private Path home;
        @CommandLine.Option(names = "--signature",
                description = "Detached signature file (default with --trusted-key: <source>.sig)")
        private Path signature;
        @CommandLine.Option(names = "--trusted-key",
                description = "Trusted publisher PEM public key")
        private Path trustedKey;
        @CommandLine.Option(names = "--sha256",
                description = "Expected 64-character hex SHA-256 of the .kspin archive")
        private String expectedSha256;

        @Override
        public Integer call() {
            try {
                SpinLifecycleOps.UpgradeResult result = SpinLifecycleOps.upgrade(
                        source, home, signature, trustedKey, expectedSha256);
                SpinInstallation.Installed inst = result.installed();
                System.out.println("Upgraded " + inst.definition().displayName()
                        + " to " + inst.definition().version());
                if (result.previousReleaseId() != null) {
                    System.out.println("  previous: " + result.previousReleaseId());
                }
                System.out.println("  current:  " + inst.releaseId());
                System.out.println("  home:     " + inst.home());
                return 0;
            } catch (Exception e) {
                System.err.println("Could not upgrade spin: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "rollback",
            description = "Atomically roll back an installed spin to its previous or named release.",
            mixinStandardHelpOptions = true)
    public static final class Rollback implements Callable<Integer> {
        @CommandLine.Option(names = "--home", required = true, description = "Installed spin home")
        private Path home;
        @CommandLine.Option(names = "--release",
                description = "Target release id (defaults to recorded previous release)")
        private String releaseId;

        @Override
        public Integer call() {
            try {
                SpinInstallation.Current current = SpinInstallation.rollback(home, releaseId);
                System.out.println("Rolled back " + current.definition().displayName()
                        + " to " + current.definition().version()
                        + " (" + current.releaseId() + ")");
                return 0;
            } catch (Exception e) {
                System.err.println("Could not roll back spin: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "uninstall",
            description = "Uninstall a spin cleanly (preserves user workspace unless --purge-workspace is set).",
            mixinStandardHelpOptions = true)
    public static final class Uninstall implements Callable<Integer> {
        @CommandLine.Option(names = "--home", required = true, description = "Installed spin home")
        private Path home;
        @CommandLine.Option(names = "--purge-workspace",
                description = "Also permanently delete user workspace, sessions, and data")
        private boolean purgeWorkspace;

        @Override
        public Integer call() {
            try {
                SpinInstallation.UninstallResult result = SpinInstallation.uninstall(home, purgeWorkspace);
                System.out.println("Uninstalled spin"
                        + (result.spinId() == null ? "" : " " + result.spinId())
                        + " from " + result.home());
                if (result.workspacePreserved()) {
                    System.out.println("  workspace preserved: " + result.home().resolve("workspace"));
                } else if (result.workspacePurged()) {
                    System.out.println("  workspace purged");
                }
                return 0;
            } catch (Exception e) {
                System.err.println("Could not uninstall spin: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "qualify",
            description = "Verify an installed spin and write an immutable qualification receipt.",
            mixinStandardHelpOptions = true)
    public static final class Qualify implements Callable<Integer> {
        @CommandLine.Option(names = "--home", required = true, description = "Installed spin home")
        private Path home;

        @Override
        public Integer call() {
            try {
                SpinLifecycleOps.QualificationResult result = SpinLifecycleOps.qualify(home);
                for (SpinLifecycleOps.CheckResult check : result.checks()) {
                    System.out.println((check.passed() ? "[PASS] " : "[FAIL] ")
                            + check.name() + ": " + check.detail());
                }
                System.out.println("Qualification " + (result.passed() ? "PASSED" : "FAILED")
                        + " — receipt: " + result.receiptPath());
                return result.passed() ? 0 : 1;
            } catch (Exception e) {
                System.err.println("Could not qualify spin: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "provision",
            description = "Download and SHA-256-verify pinned installation assets into <home>/installation-assets/<release>/.",
            mixinStandardHelpOptions = true)
    public static final class Provision implements Callable<Integer> {
        @CommandLine.Option(names = "--home", required = true, description = "Installed spin home")
        private Path home;
        @CommandLine.Option(names = "--manifest",
                description = "Explicit provision-manifest.json path (defaults to release provision-manifest.json)")
        private Path manifest;

        @Override
        public Integer call() {
            try {
                SpinProvisioner.ProvisionResult result = SpinProvisioner.provision(home, manifest);
                System.out.println("Provisioned assets for release " + result.releaseId() + ":");
                for (SpinProvisioner.ProvisionedAsset asset : result.assets()) {
                    System.out.println("  - " + asset.id() + " [" + asset.status() + "] -> "
                            + asset.targetPath());
                }
                System.out.println("  receipt: " + result.receiptPath());
                return 0;
            } catch (Exception e) {
                System.err.println("Could not provision spin assets: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "support-bundle",
            description = "Create a redacted diagnostic support bundle (.zip) for an installed spin.",
            mixinStandardHelpOptions = true)
    public static final class SupportBundle implements Callable<Integer> {
        @CommandLine.Option(names = "--home", required = true, description = "Installed spin home")
        private Path home;
        @CommandLine.Option(names = {"-o", "--output"},
                description = "Output zip path (default: <home>/support-<id>-<release>.zip)")
        private Path output;

        @Override
        public Integer call() {
            try {
                SpinLifecycleOps.SupportBundleResult result = SpinLifecycleOps.supportBundle(home, output);
                System.out.println("Created redacted support bundle: " + result.archivePath());
                System.out.println("  entries: " + result.entries().size());
                System.out.println("  bytes:   " + result.bytes());
                return 0;
            } catch (Exception e) {
                System.err.println("Could not create support bundle: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "bundle-installer",
            description = "Generate a zero-prerequisite self-extracting installer (.sh or .ps1) wrapping a .kspin archive.",
            mixinStandardHelpOptions = true)
    public static final class BundleInstaller implements Callable<Integer> {
        @CommandLine.Parameters(index = "0", description = "Input .kspin archive")
        private Path archive;
        @CommandLine.Option(names = {"-o", "--output"},
                description = "Output installer path (default: <id>-<version>-installer.<format>)")
        private Path output;
        @CommandLine.Option(names = "--format",
                description = "Installer format: sh (Linux/macOS) or ps1 (Windows)")
        private String format;
        @CommandLine.Option(names = "--signature",
                description = "Detached .kspin signature to embed alongside --trusted-key")
        private Path signature;
        @CommandLine.Option(names = "--trusted-key",
                description = "Trusted publisher PEM public key to embed inside the installer")
        private Path trustedKey;

        @Override
        public Integer call() {
            try {
                SpinInstallerBuilder.BuiltInstaller built = SpinInstallerBuilder.build(
                        archive, output, format, signature, trustedKey);
                System.out.println("Built self-extracting installer: " + built.installerPath());
                System.out.println("  format:           " + built.format());
                System.out.println("  archive sha256:   " + built.archiveSha256());
                System.out.println("  installer sha256: " + built.installerSha256());
                System.out.println("  signed payload:   " + built.embeddedSignature());
                System.out.println("  bytes:            " + built.bytes());
                return 0;
            } catch (Exception e) {
                System.err.println("Could not build self-extracting installer: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "component", aliases = "components",
            description = "Add, remove, or list components inside a spin source directory.",
            mixinStandardHelpOptions = true,
            subcommands = {
                    SpinCommand.Component.Add.class,
                    SpinCommand.Component.Remove.class,
                    SpinCommand.Component.ListCmd.class
            })
    public static final class Component implements Callable<Integer> {
        @Override
        public Integer call() {
            new CommandLine(this).usage(System.err);
            return 0;
        }

        @CommandLine.Command(name = "add",
                description = "Add or update a component (software, kompile-runtime, mcp, skill, model, pipeline, target, project-component, web-panel, entrypoint, product-profile, role, hook, workflow, enforcer, permissions, knowledge-pack).",
                mixinStandardHelpOptions = true)
        public static final class Add implements Callable<Integer> {
            @CommandLine.Parameters(index = "0", description = "Spin source directory")
            private Path directory;
            @CommandLine.Option(names = "--type", required = true,
                    description = "Component type: software, kompile-runtime, mcp, skill, model, pipeline, target, project-component, web-panel, entrypoint, product-profile, role, hook, workflow, enforcer, permissions, knowledge-pack")
            private String type;
            @CommandLine.Option(names = "--id", description = "Stable component/entry id")
            private String id;
            @CommandLine.Option(names = "--component", description = "Logical component name (defaults to --id)")
            private String component;
            @CommandLine.Option(names = "--version", description = "Pinned software version")
            private String version;
            @CommandLine.Option(names = "--source", description = "Host file or directory to copy into the spin")
            private Path source;
            @CommandLine.Option(names = "--path", description = "Spin-relative destination or existing relative path")
            private String path;
            @CommandLine.Option(names = "--tokenizer", description = "Tokenizer file for --type model")
            private Path tokenizer;
            @CommandLine.Option(names = "--provider", description = "Model provider (default: kompile-local)")
            private String provider;
            @CommandLine.Option(names = "--default", description = "Mark model as default chat model")
            private boolean defaultModel;
            @CommandLine.Option(names = "--command", description = "Command path for --type mcp")
            private String command;
            @CommandLine.Option(names = "--arg", description = "Repeatable argument for --type mcp")
            private List<String> args = new ArrayList<>();
            @CommandLine.Option(names = "--env", description = "Repeatable KEY=VALUE env entry for --type mcp")
            private List<String> envEntries = new ArrayList<>();
            @CommandLine.Option(names = "--bundled", description = "Mark MCP server as bundled")
            private boolean bundled;
            @CommandLine.Option(names = "--required", description = "Mark MCP server as required")
            private boolean required;
            @CommandLine.Option(names = "--include-tool", description = "Repeatable includeTools entry for --type mcp")
            private List<String> includeTools = new ArrayList<>();
            @CommandLine.Option(names = "--exclude-tool", description = "Repeatable excludeTools entry for --type mcp")
            private List<String> excludeTools = new ArrayList<>();
            @CommandLine.Option(names = "--model-ref", description = "Repeatable model ID reference for --type pipeline")
            private List<String> modelRefs = new ArrayList<>();
            @CommandLine.Option(names = "--os", description = "Target OS for --type target (e.g. linux, macos, windows)")
            private String os;
            @CommandLine.Option(names = "--arch", description = "Target arch for --type target (e.g. x86_64, aarch64)")
            private String arch;
            @CommandLine.Option(names = "--backend", description = "Target backend for --type target (e.g. nd4j-native, nd4j-cuda-12.9)")
            private String backend;
            @CommandLine.Option(names = "--component-type", description = "Storage component type for --type project-component")
            private String projectComponentType;
            @CommandLine.Option(names = "--description", description = "Optional description")
            private String description;
            @CommandLine.Option(names = "--materialization", description = "Materialization override: bundle, provision, external")
            private String materialization;
            @CommandLine.Option(names = "--build-tier", description = "Build tier override: assemble, java, native-image, backend-source")
            private String buildTier;
            @CommandLine.Option(names = "--runtime-dir", description = "Kompile distribution directory for --type kompile-runtime")
            private Path runtimeDir;
            @CommandLine.Option(names = "--all", description = "Register all Kompile runtime components present in --runtime-dir")
            private boolean allRuntime;

            @Override
            public Integer call() {
                try {
                    Map<String, String> env = new LinkedHashMap<>();
                    for (String item : envEntries) {
                        int eq = item.indexOf('=');
                        if (eq <= 0) throw new IOException("Invalid --env entry (expected KEY=VALUE): " + item);
                        env.put(item.substring(0, eq).trim(), item.substring(eq + 1));
                    }
                    String summary = SpinComponentManager.add(directory, new SpinComponentManager.AddRequest(
                            type, id, component, version, source, path, tokenizer, provider, defaultModel,
                            command, args, env, bundled, required, includeTools, excludeTools, modelRefs,
                            os, arch, backend, projectComponentType, description, materialization, buildTier,
                            runtimeDir, allRuntime));
                    System.out.println(summary);
                    return 0;
                } catch (Exception e) {
                    System.err.println("Could not add spin component: " + e.getMessage());
                    return 1;
                }
            }
        }

        @CommandLine.Command(name = "remove", aliases = "rm",
                description = "Remove a declared component entry from a spin source directory.",
                mixinStandardHelpOptions = true)
        public static final class Remove implements Callable<Integer> {
            @CommandLine.Parameters(index = "0", description = "Spin source directory")
            private Path directory;
            @CommandLine.Option(names = "--type", required = true, description = "Component type to remove")
            private String type;
            @CommandLine.Option(names = "--id", required = true, description = "Component/entry id to remove")
            private String id;

            @Override
            public Integer call() {
                try {
                    System.out.println(SpinComponentManager.remove(directory, type, id));
                    return 0;
                } catch (Exception e) {
                    System.err.println("Could not remove spin component: " + e.getMessage());
                    return 1;
                }
            }
        }

        @CommandLine.Command(name = "list", aliases = "ls",
                description = "List all components, models, pipelines, targets, MCP servers, and skills in a spin.",
                mixinStandardHelpOptions = true)
        public static final class ListCmd implements Callable<Integer> {
            @CommandLine.Parameters(index = "0", defaultValue = ".", description = "Spin source directory")
            private Path directory;

            @Override
            public Integer call() {
                try {
                    System.out.print(SpinComponentManager.listSummary(directory));
                    return 0;
                } catch (Exception e) {
                    System.err.println("Could not list spin components: " + e.getMessage());
                    return 1;
                }
            }
        }
    }

    private static void printDefinition(SpinDefinition definition) {
        System.out.println("Spin: " + definition.displayName());
        System.out.println("ID: " + definition.id());
        System.out.println("Version: " + definition.version());
        System.out.println("Delivery: " + definition.delivery());
        System.out.println("Role: " + definition.roleName());
        System.out.println("Bundled models: " + definition.models().size());
        System.out.println("MCP servers: " + definition.mcpServers().size());
        if (definition.projectBacked()) {
            var dist = definition.project().distribution();
            System.out.println("Project distribution: delivery=" + dist.getDelivery()
                    + " software=" + dist.getSoftware().size()
                    + " targets=" + dist.getTargets().size()
                    + " web=" + (dist.getWeb().isEnabled() ? dist.getWeb().getBind() : "disabled"));
            if (dist.getEntrypoint() != null) {
                System.out.println("Entrypoint: " + dist.getEntrypoint());
            }
            if (definition.project().productProfile() != null) {
                System.out.println("Product profile: " + definition.project().productProfile());
            }
        }
    }

    private static SpinSignature.VerifiedArchive stagePublisher(
            Path archive, Path signature, Path trustedKey) throws IOException {
        if (trustedKey == null) {
            if (signature != null) {
                throw new IOException("--signature requires --trusted-key");
            }
            return null;
        }
        Path sidecar = signature == null ? SpinSignature.defaultSignaturePath(archive) : signature;
        return SpinSignature.stageVerified(archive, sidecar, trustedKey);
    }

    private static String slug(String value) {
        String result = value.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        if (result.isBlank()) return "my-spin";
        return result.length() > 63 ? result.substring(0, 63).replaceAll("-+$", "") : result;
    }

    private static String title(String id) {
        StringBuilder value = new StringBuilder();
        for (String part : id.split("-")) {
            if (part.isBlank()) continue;
            if (value.length() > 0) value.append(' ');
            value.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        return value.toString();
    }

    private static String yamlScalar(String value) {
        String oneLine = value.replace('\r', ' ').replace('\n', ' ').trim();
        return "'" + oneLine.replace("'", "''") + "'";
    }

    private static String jsonEscape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\r", " ").replace("\n", " ").trim();
    }
}
