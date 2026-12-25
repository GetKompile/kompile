package ai.kompile.cli.common.gc;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static org.junit.jupiter.api.Assertions.*;

class GcServiceTest {
    @TempDir Path home;

    /** Records every call so a test can prove what ran and in which mode. */
    private static final class Recording implements GcTarget {
        private final String id;
        private final boolean selectedByDefault;
        private final Exception failure;
        private final List<String> calls;

        Recording(String id, boolean selectedByDefault, Exception failure, List<String> calls) {
            this.id = id;
            this.selectedByDefault = selectedByDefault;
            this.failure = failure;
            this.calls = calls;
        }

        @Override public String id() { return id; }
        @Override public String description() { return id; }
        @Override public boolean reversible() { return true; }
        @Override public boolean defaultSelected() { return selectedByDefault; }

        @Override public GcResult run(GcOptions options, boolean dryRun) throws IOException {
            calls.add(id + (dryRun ? ":dry" : ":real"));
            if (failure instanceof IOException io) throw io;
            if (failure instanceof RuntimeException runtime) throw runtime;
            return new GcResult(id, dryRun, 10, 4, 1, List.of("note for " + id), List.of());
        }
    }

    private GcOptions options() {
        return GcOptions.builder().kompileHome(home).build();
    }

    @Test void targetsKeepRegistrationOrderAndDuplicateIdsAreRejected() {
        List<String> calls = new ArrayList<>();
        GcService service = new GcService()
                .register(new Recording("b", true, null, calls))
                .register(new Recording("a", true, null, calls));
        assertEquals(List.of("b", "a"), service.targets().stream().map(GcTarget::id).toList());
        assertTrue(service.target("a").isPresent());
        assertTrue(service.target("missing").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> service.register(new Recording("a", true, null, calls)));
    }

    @Test void unknownTargetIsRejectedBeforeAnythingRuns() {
        List<String> calls = new ArrayList<>();
        GcService service = new GcService().register(new Recording("known", true, null, calls));
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.run(List.of("known", "nope"), options(), false));
        assertTrue(error.getMessage().contains("nope"));
        assertTrue(error.getMessage().contains("known"));
        assertEquals(List.of(), calls);
    }

    @Test void noNamesRunsOnlyDefaultSelectedTargetsAndNamesRunInRegistrationOrder() {
        List<String> calls = new ArrayList<>();
        GcService service = new GcService()
                .register(new Recording("default", true, null, calls))
                .register(new Recording("explicit", false, null, calls));
        GcReport defaults = service.run(List.of(), options(), false);
        assertEquals(List.of("default:real"), calls);
        assertEquals(List.of("default"), defaults.results().stream().map(GcResult::targetId).toList());
        calls.clear();
        service.run(null, options(), true);
        assertEquals(List.of("default:dry"), calls);
        calls.clear();
        service.run(List.of("explicit", "default"), options(), false);
        assertEquals(List.of("default:real", "explicit:real"), calls);
    }

    @Test void aFailingTargetIsReportedAndLaterTargetsStillRun() {
        List<String> calls = new ArrayList<>();
        GcService service = new GcService()
                .register(new Recording("io", true, new IOException("disk said no"), calls))
                .register(new Recording("runtime", true, new IllegalArgumentException("bad grace"), calls))
                .register(new Recording("fine", true, null, calls));
        GcReport report = service.run(List.of(), options(), false);
        assertEquals(List.of("io:real", "runtime:real", "fine:real"), calls);
        assertTrue(report.hasFailures());
        assertEquals(List.of("disk said no"), report.results().get(0).failures());
        assertEquals(List.of("bad grace"), report.results().get(1).failures());
        assertFalse(report.results().get(2).failed());
        assertEquals(4, report.totalReclaimedBytes());
        assertEquals(10, report.totalScannedBytes());
    }

    @Test void reportRunsEveryTargetAsADryRun() {
        List<String> calls = new ArrayList<>();
        GcService service = new GcService()
                .register(new Recording("default", true, null, calls))
                .register(new Recording("explicit", false, null, calls));
        GcReport report = service.report(options());
        assertEquals(List.of("default:dry", "explicit:dry"), calls);
        assertTrue(report.dryRun());
        String text = report.render();
        assertTrue(text.contains("default"), text);
        assertTrue(text.contains("note for explicit"), text);
        assertTrue(text.contains("would reclaim"), text);
        assertTrue(text.contains("Dry run: nothing was changed."), text);
    }

    @Test void renderOfARealRunNamesFailuresAndDoesNotClaimADryRun() {
        GcReport report = new GcReport(false, List.of(
                new GcResult("ok", false, 2048, 1024, 3, List.of(), List.of()),
                GcResult.failure("broken", false, "disk said no")));
        String text = report.render();
        assertTrue(text.contains("FAILED: disk said no"), text);
        assertTrue(text.contains("reclaimed"), text);
        assertFalse(text.contains("Dry run"), text);
        assertEquals("1.0 KiB", GcReport.formatBytes(1024));
        assertEquals("512 B", GcReport.formatBytes(512));
        assertEquals("1.5 GiB", GcReport.formatBytes(3L * 512 * 1024 * 1024));
    }

    @Test void withAdditionalResultsPlacesExtrasBeforeTotalAndDryRunNotice() {
        GcReport base = new GcReport(true, List.of(
                new GcResult("external-caches", true, 2048, 1024, 2, List.of(), List.of())));
        GcReport combined = base.withAdditionalResults(List.of(
                new GcResult("search-index", true, 4096, 0, 0, List.of("rebuildable"), List.of())));
        assertEquals(6144, combined.totalScannedBytes());
        assertEquals(1024, combined.totalReclaimedBytes());
        String rendered = combined.render();
        int extraIdx = rendered.indexOf("search-index");
        int totalIdx = rendered.indexOf("total");
        int dryIdx = rendered.indexOf("Dry run: nothing was changed.");
        assertTrue(extraIdx >= 0 && extraIdx < totalIdx, rendered);
        assertTrue(totalIdx < dryIdx, rendered);
        assertFalse(rendered.contains("reclaimed"), "dry run must never say 'reclaimed': " + rendered);
    }

    private TreeMap<String, String> snapshot() throws IOException {
        TreeMap<String, String> state = new TreeMap<>();
        try (var paths = Files.walk(home)) {
            for (Path path : paths.toList()) {
                String kind = Files.isSymbolicLink(path) ? "link" : Files.isDirectory(path, NOFOLLOW_LINKS) ? "dir"
                        : Files.size(path) + "@" + Files.getLastModifiedTime(path, NOFOLLOW_LINKS).toMillis();
                state.put(home.relativize(path).toString(), kind);
            }
        }
        return state;
    }

    @Test void defaultTargetsChangeNothingInADryRunOrAReport() throws Exception {
        Path conversations = Files.createDirectories(home.resolve("conversations"));
        Files.writeString(conversations.resolve("old.txt"), "user\nassistant\n");
        Files.writeString(Files.createDirectories(conversations.resolve("old/tool-results")).resolve("1.txt"), "result");
        Files.writeString(conversations.resolve(".metrics-1.tmp"), "stale");
        Files.writeString(Files.createDirectories(home.resolve("tmp")).resolve("scratch"), "stale");
        Files.writeString(Files.createDirectories(home.resolve("logs/agents")).resolve("run.log"), "log line");
        Files.writeString(Files.createDirectories(home.resolve("models")).resolve("weights.bin"), "weights");
        try (var paths = Files.walk(home)) {
            for (Path path : paths.toList()) Files.setLastModifiedTime(path,
                    FileTime.from(Instant.now().minus(Duration.ofDays(100))));
        }
        TreeMap<String, String> before = snapshot();
        GcService service = GcService.withDefaultTargets();

        GcReport report = service.report(options());
        GcReport dryRun = service.run(List.of(), options(), true);

        assertEquals(before, snapshot());
        assertFalse(report.hasFailures(), report.render());
        assertFalse(dryRun.hasFailures(), dryRun.render());
        assertEquals(List.of("chats", "trash", "journals", "logs", "temp", "session-tmp",
                        "process-output", "aux-state", "compress", "models",
                        "components", "harnesses", "native-libs", "code-index", "lib", "backups",
                        "agent-state", "projects", "cache", "external-caches"),
                report.results().stream().map(GcResult::targetId).toList());
        assertEquals(List.of("chats", "logs", "temp", "session-tmp", "process-output", "aux-state", "compress",
                        "native-libs"),
                dryRun.results().stream().map(GcResult::targetId).toList());
        GcResult chats = report.results().get(0);
        assertEquals(1, chats.items(), "the idle session would be archived");
        GcResult models = report.results().stream().filter(r -> "models".equals(r.targetId())).findFirst().orElseThrow();
        assertEquals("weights".length(), models.scannedBytes());
        assertEquals(0, models.reclaimedBytes());
    }

    @Test void onlyDestructiveTargetsAreIrreversibleAndNoneOfThemRunsByDefault() {
        for (GcTarget target : GcService.withDefaultTargets().targets()) {
            boolean destructive = List.of("trash", "journals", "temp", "session-tmp",
                    "process-output", "aux-state", "native-libs", "cache", "external-caches").contains(target.id());
            assertEquals(!destructive, target.reversible(), target.id());
            if (List.of("trash", "journals", "cache", "external-caches").contains(target.id())) {
                assertFalse(target.defaultSelected(), target.id());
            }
        }
    }

    @Test void managedAndExternalCachesAreExplicitOptInAndClearCleanly(@TempDir Path userHome) throws Exception {
        Path vulkanPipe = Files.createDirectories(home.resolve("cache/vulkan/pipeline_cache"));
        Files.writeString(vulkanPipe.resolve("blob.bin"), "v".repeat(2048));
        Path ovCache = Files.createDirectories(userHome.resolve(".nd4j/openvino_cache"));
        Files.writeString(ovCache.resolve("model.blob"), "o".repeat(1024));
        Path javacpp = Files.createDirectories(userHome.resolve(".javacpp/cache"));
        Files.writeString(javacpp.resolve("libnd4j.so"), "j".repeat(512));

        GcOptions opts = GcOptions.builder().kompileHome(home).userHome(userHome).build();
        GcService service = GcService.withDefaultTargets();

        // Default run never deletes caches
        service.run(List.of(), opts, false);
        assertTrue(Files.exists(vulkanPipe.resolve("blob.bin")));
        assertTrue(Files.exists(ovCache.resolve("model.blob")));

        // Dry run reports sizes & reclaimable bytes without deleting
        GcReport dry = service.run(List.of("cache", "external-caches"), opts, true);
        assertEquals(2048L, dry.results().get(0).reclaimedBytes());
        assertEquals(1536L, dry.results().get(1).reclaimedBytes());
        assertTrue(Files.exists(vulkanPipe.resolve("blob.bin")));
        assertTrue(Files.exists(ovCache.resolve("model.blob")));

        // Real explicit run clears both cleanly
        GcReport real = service.run(List.of("cache", "external-caches"), opts, false);
        assertFalse(real.hasFailures(), real.render());
        assertEquals(2048L, real.results().get(0).reclaimedBytes());
        assertEquals(1536L, real.results().get(1).reclaimedBytes());
        assertFalse(Files.exists(vulkanPipe.resolve("blob.bin")));
        assertFalse(Files.exists(ovCache.resolve("model.blob")));
        assertFalse(Files.exists(javacpp.resolve("libnd4j.so")));
    }

    @Test void configRoundTripsAndMissingFileMeansDefaults() {
        Path file = home.resolve("config/gc-config.json");
        GcConfig defaults = GcConfig.load(file.toFile());
        assertEquals(30, defaults.chatMaxAgeDays);
        assertEquals(0, defaults.chatMaxTotalMb);
        assertEquals(0, defaults.chatMaxPerSource);
        assertEquals(7, defaults.trashGraceDays);
        assertFalse(defaults.autoArchiveAtStartup);

        GcConfig custom = new GcConfig();
        custom.chatMaxAgeDays = 14;
        custom.chatMaxTotalMb = 512;
        custom.chatMaxPerSource = 200;
        custom.trashGraceDays = 3;
        custom.save(file.toFile());
        GcConfig loaded = GcConfig.load(file.toFile());
        Path project = home.resolve("project");
        GcOptions options = loaded.toOptions(home, project);
        assertEquals(14, options.getChatMaxAgeDays());
        assertEquals(512, options.getChatMaxTotalMb());
        assertEquals(200, options.getChatMaxPerSource());
        assertEquals(3, options.getTrashGraceDays());
        assertFalse(options.isAllowConversationDeletion());
        assertEquals(home, options.getKompileHome());
        assertEquals(project, options.getWorkingDirectory());
        assertEquals(home.resolve("conversations"), options.conversationsDirectory());
    }
}
