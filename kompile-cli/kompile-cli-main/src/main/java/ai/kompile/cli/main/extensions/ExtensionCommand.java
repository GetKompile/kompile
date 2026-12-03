package ai.kompile.cli.main.extensions;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.install.ArtifactSourceCatalog;
import ai.kompile.cli.plugin.api.CliExtension;
import ai.kompile.cli.plugin.api.CliExtensionCatalog;
import ai.kompile.cli.main.extensions.process.ProcessCliExtension;
import ai.kompile.cli.main.extensions.process.ProcessExtensionManifest;
import ai.kompile.cli.main.extensions.process.ProcessExtensionSourceResolver;
import ai.kompile.cli.main.extensions.process.ProcessExtensionStore;
import ai.kompile.cli.plugin.api.CliExtensionDescriptor;
import ai.kompile.cli.plugin.api.CliToolDescriptor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

/** Inspect composed extensions without constructing their tools or loading models. */
@CommandLine.Command(name = "extension", mixinStandardHelpOptions = true,
        subcommands = {ExtensionCommand.Install.class, ExtensionCommand.Remove.class, ExtensionCommand.Inspect.class},
        description = "Inspect composed extensions or manage trusted process packages (not model readiness).")
public final class ExtensionCommand implements Callable<Integer> {
    @CommandLine.Parameters(index = "0", arity = "0..1", paramLabel = "ID",
            description = "Optional extension id to inspect.")
    private String extensionId;

    @CommandLine.Option(names = "--json", description = "Print the extension ownership/capability catalog as JSON.")
    private boolean json;

    @CommandLine.Spec
    private CommandLine.Model.CommandSpec spec;

    private final Supplier<CliExtensionCatalog> catalogSupplier;
    private final Supplier<ProcessExtensionStore> storeSupplier;
    private final Supplier<ExtensionJarStore> jarStoreSupplier;

    public ExtensionCommand() {
        this(InstalledCliExtensions::discover, InstalledCliExtensions::store, InstalledCliExtensions::jarStore);
    }

    public ExtensionCommand(Supplier<CliExtensionCatalog> catalogSupplier) {
        this(catalogSupplier, InstalledCliExtensions::store, InstalledCliExtensions::jarStore);
    }

    public ExtensionCommand(Supplier<CliExtensionCatalog> catalogSupplier,
                            Supplier<ProcessExtensionStore> storeSupplier) {
        this(catalogSupplier, storeSupplier, InstalledCliExtensions::jarStore);
    }

    public ExtensionCommand(Supplier<CliExtensionCatalog> catalogSupplier,
                            Supplier<ProcessExtensionStore> storeSupplier,
                            Supplier<ExtensionJarStore> jarStoreSupplier) {
        this.catalogSupplier = Objects.requireNonNull(catalogSupplier, "catalogSupplier");
        this.storeSupplier = Objects.requireNonNull(storeSupplier, "storeSupplier");
        this.jarStoreSupplier = Objects.requireNonNull(jarStoreSupplier, "jarStoreSupplier");
    }

    @Override
    public Integer call() {
        CliExtensionCatalog catalog = catalogSupplier.get();
        List<CliExtensionDescriptor> descriptors = catalog.descriptors().stream()
                .filter(d -> extensionId == null || d.id().equals(extensionId))
                .toList();
        if (extensionId != null && descriptors.isEmpty()) {
            spec.commandLine().getErr().println("Unknown composed extension: " + extensionId);
            return 2;
        }
        PrintWriter out = spec.commandLine().getOut();
        if (json) {
            ObjectMapper mapper = new ObjectMapper();
            ObjectNode result = mapper.createObjectNode();
            result.put("schemaVersion", "kompile-cli-extensions/v1");
            result.put("composition", catalog.extensions().stream().anyMatch(ProcessCliExtension.class::isInstance)
                    ? "compiled-and-installed-process" : "build-classpath");
            result.put("runtimeReadinessChecked", false);
            ArrayNode entries = result.putArray("extensions");
            descriptors.forEach(d -> entries.add(describe(mapper, d)));
            out.println(result);
        } else {
            out.println("Composed CLI extensions (capabilities are not model/runtime readiness):");
            for (CliExtensionDescriptor d : descriptors) {
                out.println(d.id() + " " + d.version() + " (API " + d.apiVersion() + ")");
                out.println("  provides: " + String.join(", ", d.provides()));
                if (!d.requires().isEmpty()) out.println("  requires: " + String.join(", ", d.requires()));
                if (!d.commands().isEmpty()) out.println("  commands: " + String.join(", ", d.commands()));
                out.println("  tools: " + String.join(", ", d.tools().stream().map(CliToolDescriptor::id).toList()));
            }
        }
        out.flush();
        return 0;
    }

    @CommandLine.Command(name = "install", mixinStandardHelpOptions = true,
            description = "Trust and install a process-extension directory/.zip, a drop-in SPI .jar (JVM mode), https:// URL, or packaged extension from --from-source. No code runs during installation.")
    static final class Install implements Callable<Integer> {
        @CommandLine.ParentCommand private ExtensionCommand parent;
        @CommandLine.Parameters(index = "0", arity = "0..1", paramLabel = "SOURCE",
                description = "Local directory, .zip archive, SPI .jar file, https:// / file:// URL, or artifact id/name when --from-source is set.")
        private String source;
        @CommandLine.Option(names = "--from-source", paramLabel = "NAME",
                description = "Configured Kompile source name (blob-store/S3, github-releases, or local-dir) to download & verify the extension from.")
        private String fromSource;
        @CommandLine.Option(names = "--replace", description = "Replace an existing extension JAR or select a new immutable version of an already installed process extension.")
        private boolean replace;
        @CommandLine.Option(names = "--sha256", paramLabel = "HEX",
                description = "Expected SHA-256 hex digest when installing from a .zip/.jar file or URL.")
        private String sha256;

        @Override public Integer call() throws Exception {
            if (fromSource != null && !fromSource.isBlank()) {
                ObjectNode res = ArtifactSourceCatalog.installFromSource(
                        KompileHome.homeDirectory().toPath(),
                        KompileHome.installDirectory().toPath(),
                        fromSource.trim(),
                        source,
                        ArtifactSourceCatalog.KIND_EXTENSION,
                        null,
                        replace,
                        false);
                parent.spec.commandLine().getOut().println(res.path("message").asText(
                        "Installed trusted process extension from source " + fromSource.trim() + "; available in new sessions."));
                return 0;
            }
            if (source == null || source.isBlank()) {
                throw new IllegalArgumentException(
                        "Provide a local directory, .zip archive, SPI .jar file, https:// URL, or --from-source <source-name> [extension-id].");
            }
            if (ExtensionJarStore.isJarSource(source)) {
                ExtensionJarStore jarStore = parent.jarStoreSupplier.get();
                ExtensionJarStore.InstalledJar installed = jarStore.install(source, sha256, replace);
                PrintWriter out = parent.spec.commandLine().getOut();
                out.println("Installed extension JAR " + installed.fileName()
                        + " (providers: " + String.join(", ", installed.providers()) + ")"
                        + " into " + jarStore.jarsDirectory()
                        + "; available in new JVM sessions.");
                if (System.getProperty("org.graalvm.nativeimage.imagecode") != null) {
                    out.println("Note: drop-in SPI JARs auto-load on the JVM launcher (cli-harness-any / kompile.sh / kompile.cmd). "
                            + "GraalVM native binaries require a process extension package (extension.json with kind: \"jar\").");
                }
                return 0;
            }
            try (ProcessExtensionSourceResolver.ResolvedPackage resolved =
                         ProcessExtensionSourceResolver.resolve(source, sha256)) {
                Path packageDir = resolved.directory();
                Path manifestPath = packageDir.toAbsolutePath().normalize().resolve("extension.json");
                if (!Files.isRegularFile(manifestPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        || Files.size(manifestPath) > 1_048_576) {
                    throw new IllegalArgumentException("A regular extension.json of at most 1 MiB is required");
                }
                ProcessExtensionManifest manifest;
                try (var input = Files.newInputStream(manifestPath)) {
                    manifest = ProcessExtensionManifest.parse(new ObjectMapper().readTree(input));
                }
                ProcessExtensionStore store = parent.storeSupplier.get();
                List<CliExtension> compiled = CliExtensionDiscovery.providers();
                List<CliExtension> selected = new ArrayList<>(compiled);
                for (var installed : store.installed()) {
                    if (!installed.manifest().id().equals(manifest.id())) selected.add(new ProcessCliExtension(installed));
                }
                selected.add(new ProcessCliExtension(new ProcessExtensionStore.InstalledExtension(
                        manifest, packageDir.toAbsolutePath().normalize())));
                // Preflight identity/capability and cross-package command ownership without launching code.
                CliExtensionCatalog proposed = new CliExtensionCatalog(selected, Set.of());
                CommandLine root = parent.spec.commandLine().getParent();
                Set<String> reserved = root == null ? Set.of("extension") : root.getSubcommands().keySet();
                for (String name : manifest.commands().keySet()) {
                    if (reserved.contains(name)) throw new IllegalArgumentException("Extension command conflicts with host command: " + name);
                }
                var installed = store.install(packageDir, replace,
                        compiled.stream().map(proposed::descriptorOf).toList(), Set.copyOf(reserved));
                parent.spec.commandLine().getOut().println("Installed trusted process extension "
                        + installed.manifest().id() + " " + installed.manifest().version()
                        + "; available in new sessions.");
                return 0;
            }
        }
    }

    @CommandLine.Command(name = "remove", mixinStandardHelpOptions = true,
            description = "Deactivate a process extension or remove a drop-in extension JAR from ~/.kompile/extensions/jars/.")
    static final class Remove implements Callable<Integer> {
        @CommandLine.ParentCommand private ExtensionCommand parent;
        @CommandLine.Parameters(index = "0", paramLabel = "ID") private String id;
        @Override public Integer call() throws Exception {
            boolean removedProcess = false;
            try {
                removedProcess = parent.storeSupplier.get().remove(id);
            } catch (IllegalArgumentException ignored) {
                // Identifiers with dots/uppercase (e.g., JAR filenames, descriptor IDs, provider FQCNs) target JAR extensions.
            }
            if (removedProcess) {
                parent.spec.commandLine().getOut().println("Deactivated process extension " + id);
                return 0;
            }
            Path codeSourceJar = resolveLoadedExtensionJar(parent.catalogSupplier, id);
            Optional<String> removedJar = parent.jarStoreSupplier.get().remove(id, codeSourceJar);
            if (removedJar.isPresent()) {
                parent.spec.commandLine().getOut().println(
                        "Removed extension JAR " + removedJar.get() + "; takes effect in new JVM sessions.");
                return 0;
            }
            parent.spec.commandLine().getOut().println("Extension is not installed: " + id);
            return 2;
        }
    }

    private static Path resolveLoadedExtensionJar(Supplier<CliExtensionCatalog> catalogSupplier, String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        try {
            CliExtensionCatalog catalog = catalogSupplier.get();
            for (CliExtension ext : catalog.extensions()) {
                if (id.equals(catalog.descriptorOf(ext).id())) {
                    CodeSource cs = ext.getClass().getProtectionDomain().getCodeSource();
                    if (cs != null && cs.getLocation() != null && "file".equalsIgnoreCase(cs.getLocation().getProtocol())) {
                        return Path.of(cs.getLocation().toURI());
                    }
                }
            }
        } catch (URISyntaxException | RuntimeException ignored) {
            // Fall back to filename / provider matching inside ExtensionJarStore.
        }
        return null;
    }

    @CommandLine.Command(name = "inspect", mixinStandardHelpOptions = true,
            description = "Inspect an extension by id, including ids that match management command names.")
    static final class Inspect implements Callable<Integer> {
        @CommandLine.ParentCommand private ExtensionCommand parent;
        @CommandLine.Parameters(index = "0", paramLabel = "ID") private String id;
        @CommandLine.Option(names = "--json") private boolean json;
        @Override public Integer call() {
            parent.extensionId = id;
            parent.json = json;
            return parent.call();
        }
    }

    private static ObjectNode describe(ObjectMapper mapper, CliExtensionDescriptor descriptor) {
        ObjectNode result = mapper.createObjectNode();
        result.put("id", descriptor.id());
        result.put("version", descriptor.version());
        result.put("apiVersion", descriptor.apiVersion());
        strings(result.putArray("provides"), descriptor.provides());
        strings(result.putArray("requires"), descriptor.requires());
        strings(result.putArray("commands"), descriptor.commands());
        ArrayNode tools = result.putArray("tools");
        for (CliToolDescriptor tool : descriptor.tools()) {
            ObjectNode entry = tools.addObject();
            entry.put("id", tool.id());
            strings(entry.putArray("requires"), tool.requires());
            ObjectNode actions = entry.putObject("actionRequirements");
            tool.actionRequirements().forEach((action, requirements) ->
                    strings(actions.putArray(action), requirements));
            ObjectNode conditional = entry.putObject("conditionalCapabilities");
            tool.conditionalCapabilities().forEach((action, capabilities) ->
                    strings(conditional.putArray(action), capabilities));
        }
        return result;
    }

    private static void strings(ArrayNode target, Set<String> values) {
        values.forEach(target::add);
    }
}
