package ai.kompile.cli.main.extensions;

import ai.kompile.cli.main.Info;
import ai.kompile.cli.main.extensions.process.ProcessCliExtension;
import ai.kompile.cli.main.extensions.process.ProcessExtensionStore;
import ai.kompile.cli.main.extensions.tools.ToolExtensionContext;
import ai.kompile.cli.plugin.api.CliExtension;
import ai.kompile.cli.plugin.api.CliExtensionCatalog;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Only explicitly installed user packages are considered; the working directory is never scanned. */
public final class InstalledCliExtensions {
    public static final String REMOTE_ONLY_PROPERTY = "kompile.cli.remoteOnly";
    public static final String REMOTE_ONLY_ENV = "KOMPILE_CLI_REMOTE_ONLY";

    private static final String LOCAL_RUNTIME_SENTINEL_RESOURCE =
            "ai/kompile/graph/reasoning/unified/UnifiedGraph.class";

    private InstalledCliExtensions() { }

    /**
     * True when the caller explicitly requested remote-only harness mode (hiding heavy
     * local-runtime built-in extensions so bare {@code cli} behavior can be exercised
     * without uninstalling local companions).
     */
    public static boolean isRemoteOnlyMode() {
        String raw = remoteOnlyValue();
        if (raw == null || raw.isBlank()) return false;
        String v = raw.trim().toLowerCase(Locale.ROOT);
        return "1".equals(v) || "true".equals(v) || "yes".equals(v) || "minimal".equals(v);
    }

    /**
     * Passive check whether the heavy local runtime companion (ND4J, graph reasoning,
     * local crawl/ingest, dense embeddings) is present on the classpath AND not
     * suppressed by {@link #isRemoteOnlyMode()}. Never initializes ML or native classes.
     */
    public static boolean isLocalRuntimePresent() {
        if (isRemoteOnlyMode()) {
            return false;
        }
        ClassLoader cl = InstalledCliExtensions.class.getClassLoader();
        return cl != null && cl.getResource(LOCAL_RUNTIME_SENTINEL_RESOURCE) != null;
    }

    /** True when {@code KOMPILE_CLI_REMOTE_ONLY=minimal} also suppresses {@code builtin.code}. */
    public static boolean isMinimalRemoteOnlyMode() {
        String raw = remoteOnlyValue();
        return raw != null && "minimal".equalsIgnoreCase(raw.trim());
    }

    private static String remoteOnlyValue() {
        String prop = System.getProperty(REMOTE_ONLY_PROPERTY);
        return prop != null ? prop : System.getenv(REMOTE_ONLY_ENV);
    }

    public static ProcessExtensionStore store() {
        return new ProcessExtensionStore(Info.homeDirectory().toPath().resolve("extensions"), new ObjectMapper());
    }

    public static ExtensionJarStore jarStore() {
        return new ExtensionJarStore(Info.homeDirectory().toPath().resolve("extensions"));
    }

    public static CliExtensionCatalog discover() {
        return discover((ToolExtensionContext) null);
    }

    /**
     * Discover built-in and installed extensions for the given host context.
     *
     * <p>When {@code kompile-local-runtime} is absent, local-only extensions stay hidden unless a
     * remote Kompile server URL is explicitly configured in {@code context}, in which case the
     * remote-capable {@code builtin.knowledge}, {@code builtin.crawl}, and {@code builtin.graph}
     * extensions are kept so slim {@code cli-harness} sessions can invoke remote server tools over
     * pure JDK HTTP.</p>
     */
    public static CliExtensionCatalog discover(ToolExtensionContext context) {
        List<CliExtension> compiled = CliExtensionDiscovery.providers();
        if (!isLocalRuntimePresent()) {
            boolean minimal = isMinimalRemoteOnlyMode();
            boolean hasRemoteApp = context != null && hasText(context.baseUrl());
            boolean hasRemoteCrawl = context != null && hasText(context.crawlBaseUrl());
            boolean hasRemoteGraph = context != null && (hasText(context.baseUrl())
                    || hasText(context.graphBaseUrl())
                    || hasText(context.contextualIntelligenceUrl()));
            compiled = compiled.stream()
                    .filter(ext -> {
                        String id = ext.descriptor().id();
                        if (OptionalToolAvailability.LOCAL_RUNTIME_EXTENSION_IDS.contains(id)) {
                            if ("builtin.knowledge".equals(id)) return hasRemoteApp || hasRemoteGraph;
                            if ("builtin.crawl".equals(id)) return hasRemoteCrawl;
                            if ("builtin.graph".equals(id)) return hasRemoteGraph;
                            return false;
                        }
                        return !minimal || !OptionalToolAvailability.CODE_EXTENSION_ID.equals(id);
                    })
                    .toList();
        }
        return discover(store(), compiled);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    public static CliExtensionCatalog discover(ProcessExtensionStore store,
                                                Collection<? extends CliExtension> compiled) {
        List<CliExtension> selected = new ArrayList<>(compiled);
        try {
            for (var installed : store.installed()) selected.add(new ProcessCliExtension(installed));
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot read installed process extensions from " + store.root(), failure);
        }
        return new CliExtensionCatalog(selected, Set.of());
    }
}
