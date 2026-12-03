package ai.kompile.cli.main.extensions;

import ai.kompile.cli.main.Info;
import ai.kompile.cli.main.extensions.process.ProcessCliExtension;
import ai.kompile.cli.main.extensions.process.ProcessExtensionStore;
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
        List<CliExtension> compiled = CliExtensionDiscovery.providers();
        if (!isLocalRuntimePresent()) {
            boolean minimal = isMinimalRemoteOnlyMode();
            compiled = compiled.stream()
                    .filter(ext -> {
                        String id = ext.descriptor().id();
                        if (OptionalToolAvailability.LOCAL_RUNTIME_EXTENSION_IDS.contains(id)) {
                            return false;
                        }
                        return !minimal || !OptionalToolAvailability.CODE_EXTENSION_ID.equals(id);
                    })
                    .toList();
        }
        return discover(store(), compiled);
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
