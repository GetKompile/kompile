/*
 *   Copyright 2026 Kompile Inc.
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
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.UserInterruptException;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Interactive numbered-choice migration wizard for {@code kompile migrate} and chat {@code /migrate}.
 *
 * <p>Every screen presents numbered options {@code 1..N} with {@code 0} for Back (or Exit on the
 * first step), stepping cleanly backward one screen at a time without losing earlier selections.</p>
 */
public final class MigrateWizard {

    /** Presentation and input bridge so the same wizard runs in standalone CLI and chat TUI. */
    public interface Ui {
        void showPage(String title, List<String> lines);

        /** Reads a trimmed line, or {@code null} on EOF / Ctrl+C. */
        String readLine(String prompt) throws IOException;

        void notice(String message);

        default void closePage() { }
    }

    private record EndpointChoice(String target, String label, boolean tls) { }

    private static final int STEP_SOURCE = 1;
    private static final int STEP_DESTINATION = 2;
    private static final int STEP_COMPONENTS = 3;
    private static final int STEP_SCOPE = 4;
    private static final int STEP_POLICY = 5;
    private static final int STEP_REVIEW = 6;

    private final PeerMigrationService service;
    private final Ui ui;

    public MigrateWizard(PeerMigrationService service, Ui ui) {
        this.service = service;
        this.ui = ui;
    }

    public MigrateWizard(BufferedReader in, PrintStream out, Path home, Path workDir) {
        this(new PeerMigrationService(home, workDir), consoleUi(in, out));
    }

    /** Standalone terminal entry point for bare {@code kompile migrate}. */
    public static int run(Path homeOverride, Path workDirOverride) {
        Path home = homeOverride != null ? homeOverride : KompileHome.homeDirectory().toPath();
        Path workDir = workDirOverride != null
                ? workDirOverride
                : Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        return new MigrateWizard(reader, System.out, home, workDir).runLoop();
    }

    /** Chat REPL TUI entry point for bare {@code /migrate}, sharing the active JLine reader. */
    public static String runInChat(LineReader reader, Path homeOverride, Path workDir,
                                   BiConsumer<String, List<String>> page, Runnable closePage) {
        Path home = homeOverride != null ? homeOverride : KompileHome.homeDirectory().toPath();
        Path wd = workDir != null ? workDir : Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        StringBuilder lastSummary = new StringBuilder();
        Ui chatUi = new Ui() {
            @Override
            public void showPage(String title, List<String> lines) {
                page.accept(title, lines);
            }

            @Override
            public String readLine(String prompt) {
                try {
                    String line = reader.readLine(prompt);
                    return line == null ? null : line.trim();
                } catch (EndOfFileException | UserInterruptException e) {
                    return null;
                }
            }

            @Override
            public void notice(String message) {
                if (message != null && !message.isBlank()) {
                    lastSummary.setLength(0);
                    lastSummary.append(message);
                }
            }

            @Override
            public void closePage() {
                if (closePage != null) {
                    closePage.run();
                }
            }
        };
        try {
            new MigrateWizard(new PeerMigrationService(home, wd), chatUi).runLoop();
        } finally {
            chatUi.closePage();
        }
        return lastSummary.isEmpty() ? null : lastSummary.toString();
    }

    public static Ui consoleUi(BufferedReader in, PrintStream out) {
        return new Ui() {
            @Override
            public void showPage(String title, List<String> lines) {
                out.println();
                out.println("=== " + title + " ===");
                for (String line : lines) {
                    out.println(line);
                }
                out.flush();
            }

            @Override
            public String readLine(String prompt) throws IOException {
                out.print(prompt);
                out.flush();
                String line = in.readLine();
                return line == null ? null : line.trim();
            }

            @Override
            public void notice(String message) {
                if (message != null && !message.isBlank()) {
                    out.println(message);
                    out.flush();
                }
            }
        };
    }

    /** Executes the step-by-step wizard loop with full {@code 0 = Back} navigation. */
    public int runLoop() {
        EndpointChoice source = null;
        EndpointChoice destination = null;
        List<String> components = new ArrayList<>(PeerMigrationService.DEFAULT_COMPONENTS);
        SyncScope scope = SyncScope.global();
        PeerMigrationService.ConflictPolicy policy = PeerMigrationService.ConflictPolicy.SKIP;
        boolean move = false;
        String banner = null;

        int step = STEP_SOURCE;
        try {
            while (true) {
                switch (step) {
                    case STEP_SOURCE -> {
                        EndpointChoice picked = pickEndpoint(
                                "Kompile Migrate — Step 1/6: Select Source Peer",
                                "Choose where to migrate memories, transcripts, or other components FROM.",
                                null, false, banner);
                        banner = null;
                        if (picked == null) {
                            return 0;
                        }
                        source = picked;
                        if (destination != null && destination.target().equals(source.target())) {
                            destination = null;
                        }
                        step = STEP_DESTINATION;
                    }
                    case STEP_DESTINATION -> {
                        EndpointChoice picked = pickEndpoint(
                                "Kompile Migrate — Step 2/6: Select Destination Peer",
                                "Source: " + source.label() + "  |  Choose where to migrate TO.",
                                source.target(), true, banner);
                        banner = null;
                        if (picked == null) {
                            step = STEP_SOURCE;
                        } else {
                            destination = picked;
                            step = STEP_COMPONENTS;
                        }
                    }
                    case STEP_COMPONENTS -> {
                        List<String> picked = pickComponents(source, destination, components, banner);
                        banner = null;
                        if (picked == null) {
                            step = STEP_DESTINATION;
                        } else {
                            components = new ArrayList<>(picked);
                            if (requiresGlobalScope(source, destination, components)) {
                                scope = SyncScope.global();
                                step = STEP_POLICY;
                            } else {
                                step = STEP_SCOPE;
                            }
                        }
                    }
                    case STEP_SCOPE -> {
                        SyncScope picked = pickScope(source, destination, components, banner);
                        banner = null;
                        if (picked == null) {
                            step = STEP_COMPONENTS;
                        } else {
                            scope = picked;
                            step = STEP_POLICY;
                        }
                    }
                    case STEP_POLICY -> {
                        PolicyChoice picked = pickPolicy(source, destination, components, scope, banner);
                        banner = null;
                        if (picked == null) {
                            step = requiresGlobalScope(source, destination, components) ? STEP_COMPONENTS : STEP_SCOPE;
                        } else {
                            policy = picked.policy();
                            move = picked.move();
                            step = STEP_REVIEW;
                        }
                    }
                    case STEP_REVIEW -> {
                        ReviewOutcome outcome = runReviewStep(source, destination, components, scope, policy, move, banner);
                        banner = null;
                        switch (outcome) {
                            case BACK -> step = STEP_POLICY;
                            case AGAIN -> {
                                source = null;
                                destination = null;
                                components = new ArrayList<>(PeerMigrationService.DEFAULT_COMPONENTS);
                                scope = SyncScope.global();
                                policy = PeerMigrationService.ConflictPolicy.SKIP;
                                move = false;
                                step = STEP_SOURCE;
                            }
                            case DONE -> {
                                return 0;
                            }
                        }
                    }
                    default -> {
                        return 0;
                    }
                }
            }
        } catch (IOException e) {
            ui.notice("Migration wizard error: " + e.getMessage());
            return 1;
        }
    }

    private static boolean requiresGlobalScope(EndpointChoice source, EndpointChoice destination, List<String> components) {
        return (source != null && source.tls())
                || (destination != null && destination.tls())
                || SyncCatalog.includesSensitive(components);
    }

    // ── Step 1 & 2: Source / Destination Peer Picker ────────────────────────

    private EndpointChoice pickEndpoint(String title, String subtitle, String excludeTarget,
                                        boolean canBack, String notice) throws IOException {
        while (true) {
            List<PeerMigrationService.PeerSummary> peers = service.listAvailablePeers();
            List<EndpointChoice> options = new ArrayList<>();
            List<String> warnings = new ArrayList<>();

            for (PeerMigrationService.PeerSummary peer : peers) {
                if (!peer.valid()) {
                    warnings.add("Skipped invalid peer '" + peer.id() + "': " + peer.invalidReason());
                    continue;
                }
                if (excludeTarget != null && excludeTarget.equals(peer.id())) {
                    continue;
                }
                String label = peer.local()
                        ? "local (" + peer.detail() + ")"
                        : peer.id() + "  [" + peer.transport() + " · " + peer.detail() + "]";
                options.add(new EndpointChoice(peer.id(), label, "tls".equals(peer.transport())));
            }

            List<String> labels = new ArrayList<>();
            for (EndpointChoice opt : options) {
                labels.add(opt.label());
            }
            int idxCustomLocal = labels.size();
            labels.add("Custom local Kompile home path (local:/path)");
            int idxAdHocSsh = labels.size();
            labels.add("Ad-hoc SSH peer (user@host)");

            List<String> header = new ArrayList<>();
            header.add(subtitle);
            if (peers.size() == 1) {
                header.add("Tip: Register remote peers with 'kompile peer add ...' or 'kompile sync peer add ...'.");
            }
            for (String w : warnings) {
                header.add("Note: " + w);
            }
            if (notice != null && !notice.isBlank()) {
                header.add(notice);
                notice = null;
            }

            int pick = promptMenu(title, header, labels, canBack);
            if (pick < 0) {
                return null;
            }
            if (pick < options.size()) {
                return options.get(pick);
            }
            if (pick == idxCustomLocal) {
                String path = promptText(title, List.of("Enter local Kompile home directory path (0 to go back):"), "Path [0 = Back]: ");
                if (path == null) continue;
                String target = "local:" + path;
                if (excludeTarget != null && excludeTarget.equals(target)) {
                    notice = "Destination cannot be the same as source.";
                    continue;
                }
                return new EndpointChoice(target, "local (" + path + ")", false);
            }
            if (pick == idxAdHocSsh) {
                String ssh = promptText(title, List.of("Enter SSH target such as user@host or ~/.ssh/config alias (0 to go back):"), "SSH target [0 = Back]: ");
                if (ssh == null) continue;
                if (!SyncTransport.isValidSshTarget(ssh)) {
                    notice = "Invalid SSH target: " + ssh;
                    continue;
                }
                if (excludeTarget != null && excludeTarget.equals(ssh)) {
                    notice = "Destination cannot be the same as source.";
                    continue;
                }
                return new EndpointChoice(ssh, ssh + "  [ssh]", false);
            }
        }
    }

    // ── Step 3: Component Selection & Toggle Checklist ──────────────────────

    private List<String> pickComponents(EndpointChoice source, EndpointChoice destination,
                                        List<String> current, String notice) throws IOException {
        List<String> presetLabels = List.of(
                "Memories & Transcripts (memories, transcripts)",
                "Core Portable + Transcripts (memories, transcripts, skills, roles)",
                "All Portable + Transcripts (memories, transcripts, skills, roles, prompts, provider-skills, agents, config, extensions)",
                "Portable Only — no transcripts/secrets (skills, memories, roles, prompts, provider-skills, agents, config, extensions)",
                "Full CLI State (cli-settings, credentials, transcripts, judge-records)",
                "External Harness Settings & Logins (harness-settings, harness-credentials)",
                "Choose individual components (numbered toggle checklist)");

        while (true) {
            List<String> header = new ArrayList<>();
            header.add("Route: " + source.label() + "  ->  " + destination.label());
            header.add("Current selection: " + String.join(", ", current));
            if (notice != null && !notice.isBlank()) {
                header.add(notice);
                notice = null;
            }

            int pick = promptMenu("Kompile Migrate — Step 3/6: Select Components", header, presetLabels, true);
            if (pick < 0) {
                return null;
            }
            switch (pick) {
                case 0 -> { return List.of(SyncCatalog.MEMORIES, SyncCatalog.TRANSCRIPTS); }
                case 1 -> { return PeerMigrationService.DEFAULT_COMPONENTS; }
                case 2 -> { return PeerMigrationService.PORTABLE_WITH_TRANSCRIPTS; }
                case 3 -> {
                    List<String> portable = new ArrayList<>(SyncCatalog.PORTABLE_COMPONENTS);
                    portable.add(SyncCatalog.EXTENSIONS);
                    return List.copyOf(portable);
                }
                case 4 -> { return SyncCatalog.PRESETS.get("cli-state"); }
                case 5 -> { return SyncCatalog.PRESETS.get("harnesses"); }
                case 6 -> {
                    List<String> toggled = pickComponentChecklist(source, destination, current);
                    if (toggled != null && !toggled.isEmpty()) {
                        return toggled;
                    }
                    // 0 = Back from checklist returns to Step 3 presets.
                }
                default -> { }
            }
        }
    }

    private List<String> pickComponentChecklist(EndpointChoice source, EndpointChoice destination,
                                                List<String> initial) throws IOException {
        Map<String, Boolean> selected = new LinkedHashMap<>();
        for (String comp : PeerMigrationService.ORDERED_COMPONENTS) {
            selected.put(comp, initial.contains(comp));
        }
        String notice = null;
        while (true) {
            List<String> options = new ArrayList<>();
            for (String comp : PeerMigrationService.ORDERED_COMPONENTS) {
                boolean on = Boolean.TRUE.equals(selected.get(comp));
                String tag = SyncCatalog.isSensitive(comp) ? "  [sensitive]" : "";
                options.add((on ? "[x] " : "[ ] ") + comp + tag);
            }
            int selectedCount = (int) selected.values().stream().filter(Boolean::booleanValue).count();
            int idxAll = options.size();
            options.add("Select all portable + transcripts");
            int idxClear = options.size();
            options.add("Clear all");
            int idxDone = options.size();
            options.add("Continue with selected (" + selectedCount + ")");

            List<String> header = new ArrayList<>();
            header.add("Route: " + source.label() + "  ->  " + destination.label());
            header.add("Enter a component number to toggle it on/off, or choose Continue.");
            if (notice != null) {
                header.add(notice);
                notice = null;
            }

            int pick = promptMenu("Kompile Migrate — Select Individual Components", header, options, true);
            if (pick < 0) {
                return null;
            }
            if (pick < PeerMigrationService.ORDERED_COMPONENTS.size()) {
                String comp = PeerMigrationService.ORDERED_COMPONENTS.get(pick);
                selected.put(comp, !Boolean.TRUE.equals(selected.get(comp)));
            } else if (pick == idxAll) {
                for (String comp : PeerMigrationService.ORDERED_COMPONENTS) {
                    selected.put(comp, PeerMigrationService.PORTABLE_WITH_TRANSCRIPTS.contains(comp));
                }
            } else if (pick == idxClear) {
                selected.replaceAll((k, v) -> Boolean.FALSE);
            } else if (pick == idxDone) {
                List<String> chosen = selected.entrySet().stream()
                        .filter(Map.Entry::getValue)
                        .map(Map.Entry::getKey)
                        .toList();
                if (chosen.isEmpty()) {
                    notice = "Select at least one component before continuing (or press 0 to go back).";
                } else {
                    return chosen;
                }
            }
        }
    }

    // ── Step 4: Scope ───────────────────────────────────────────────────────

    private SyncScope pickScope(EndpointChoice source, EndpointChoice destination,
                                List<String> components, String notice) throws IOException {
        List<String> header = new ArrayList<>();
        header.add("Route: " + source.label() + "  ->  " + destination.label());
        header.add("Components: " + String.join(", ", components));
        if (notice != null) header.add(notice);

        int pick = promptMenu("Kompile Migrate — Step 4/6: Select Scope", header, List.of(
                "Global (" + service.home() + ")",
                "Current project (" + service.workDir() + ")"), true);
        if (pick < 0) return null;
        return pick == 1 ? SyncScope.project(service.workDir().toString()) : SyncScope.global();
    }

    // ── Step 5: Mode & Conflict Policy ──────────────────────────────────────

    private record PolicyChoice(PeerMigrationService.ConflictPolicy policy, boolean move) { }

    private PolicyChoice pickPolicy(EndpointChoice source, EndpointChoice destination,
                                    List<String> components, SyncScope scope, String notice) throws IOException {
        List<String> header = new ArrayList<>();
        header.add("Route: " + source.label() + "  ->  " + destination.label());
        header.add("Components: " + String.join(", ", components) + "  |  Scope: " + scope.label());
        if (notice != null) header.add(notice);

        int pick = promptMenu("Kompile Migrate — Step 5/6: Transfer Mode & Conflicts", header, List.of(
                "Copy — skip files that already differ on destination (safe default)",
                "Copy — overwrite differing files on destination",
                "Copy — abort if any file differs on destination",
                "Move — copy then delete migrated files from source (skip differing)",
                "Move — copy then delete migrated files from source (overwrite differing)"), true);
        if (pick < 0) return null;
        return switch (pick) {
            case 0 -> new PolicyChoice(PeerMigrationService.ConflictPolicy.SKIP, false);
            case 1 -> new PolicyChoice(PeerMigrationService.ConflictPolicy.OVERWRITE, false);
            case 2 -> new PolicyChoice(PeerMigrationService.ConflictPolicy.ABORT, false);
            case 3 -> new PolicyChoice(PeerMigrationService.ConflictPolicy.SKIP, true);
            case 4 -> new PolicyChoice(PeerMigrationService.ConflictPolicy.OVERWRITE, true);
            default -> null;
        };
    }

    // ── Step 6: Review, Preview & Apply ─────────────────────────────────────

    private enum ReviewOutcome { BACK, AGAIN, DONE }

    private ReviewOutcome runReviewStep(EndpointChoice source, EndpointChoice destination,
                                        List<String> components, SyncScope scope,
                                        PeerMigrationService.ConflictPolicy policy, boolean move,
                                        String notice) throws IOException {
        boolean sensitive = SyncCatalog.includesSensitive(components);
        String statusNotice = notice;

        while (true) {
            List<String> header = new ArrayList<>();
            header.add("Source:          " + source.label());
            header.add("Destination:     " + destination.label());
            header.add("Components:      " + String.join(", ", components));
            header.add("Scope:           " + scope.label());
            header.add("Mode:            " + (move ? "MOVE (deletes migrated files from source after verified copy)" : "COPY (leaves source untouched)"));
            header.add("On conflict:     " + policy.name().toLowerCase(Locale.ROOT));
            if (sensitive) {
                header.add("WARNING: Selection includes sensitive files (transcripts, settings, credentials, or harness state).");
            }
            if (statusNotice != null && !statusNotice.isBlank()) {
                header.add("");
                header.add(statusNotice);
                statusNotice = null;
            }

            int pick = promptMenu("Kompile Migrate — Step 6/6: Review & Run", header, List.of(
                    "Preview migration plan (dry-run)",
                    "Run migration now"), true);
            if (pick < 0) {
                return ReviewOutcome.BACK;
            }
            if (pick == 0) {
                try {
                    PeerMigrationService.MigrationResult preview = executeMigration(
                            source, destination, components, scope, policy, move, true);
                    ReviewOutcome afterPreview = showPreviewAndConfirm(
                            preview, source, destination, components, scope, policy, move, sensitive);
                    if (afterPreview != null) {
                        return afterPreview;
                    }
                } catch (Exception e) {
                    statusNotice = "Preview failed: " + e.getMessage();
                }
            } else if (pick == 1) {
                if ((sensitive || move) && !confirmSensitiveOrMove(sensitive, move)) {
                    continue;
                }
                try {
                    PeerMigrationService.MigrationResult applied = executeMigration(
                            source, destination, components, scope, policy, move, false);
                    return showAppliedOutcome(applied);
                } catch (Exception e) {
                    statusNotice = "Migration failed: " + e.getMessage();
                }
            }
        }
    }

    private ReviewOutcome showPreviewAndConfirm(PeerMigrationService.MigrationResult preview,
                                                EndpointChoice source, EndpointChoice destination,
                                                List<String> components, SyncScope scope,
                                                PeerMigrationService.ConflictPolicy policy, boolean move,
                                                boolean sensitive) throws IOException {
        List<String> header = new ArrayList<>();
        header.add("Dry-run plan: " + preview.sourceLabel() + "  ->  " + preview.destinationLabel());
        header.addAll(formatSummaryLines(preview));
        int shown = 0;
        for (PeerMigrationService.PlanItem item : preview.items()) {
            if (item.action() == PeerMigrationService.Action.UNCHANGED) continue;
            if (shown < 20) {
                header.add("  " + item.describe());
            }
            shown++;
        }
        if (shown > 20) {
            header.add("  ... and " + (shown - 20) + " more item(s).");
        }
        for (String note : preview.notes()) {
            header.add("Note: " + note);
        }

        List<String> options = new ArrayList<>();
        boolean canApply = !preview.abortedForConflicts() && preview.hasChangesToApply();
        if (canApply) {
            options.add("Apply this migration now");
        } else if (preview.abortedForConflicts()) {
            header.add("Conflicts detected under policy=abort; press 0 to go back and change conflict policy.");
        } else {
            header.add("Nothing to transfer — destination already matches source.");
        }
        options.add("Change migration options");

        int pick = promptMenu("Kompile Migrate — Preview Plan", header, options, true);
        if (pick < 0) {
            return null; // Return to Step 6 review screen.
        }
        if (canApply && pick == 0) {
            if ((sensitive || move) && !confirmSensitiveOrMove(sensitive, move)) {
                return null;
            }
            PeerMigrationService.MigrationResult applied = executeMigration(
                    source, destination, components, scope, policy, move, false);
            return showAppliedOutcome(applied);
        }
        return ReviewOutcome.BACK;
    }

    private boolean confirmSensitiveOrMove(boolean sensitive, boolean move) throws IOException {
        List<String> header = new ArrayList<>();
        if (sensitive) {
            header.add("This migration includes sensitive data (transcripts, credentials, settings, or harness state).");
            header.add("Close active writers before applying whole-file snapshots and only migrate between trusted peers.");
        }
        if (move) {
            header.add("MOVE mode will DELETE migrated files from the source peer after verified copy to destination.");
        }
        int pick = promptMenu("Kompile Migrate — Confirm Authorization", header,
                List.of("Yes, authorize and apply migration"), true);
        return pick == 0;
    }

    private ReviewOutcome showAppliedOutcome(PeerMigrationService.MigrationResult result) throws IOException {
        List<String> header = new ArrayList<>();
        if (result.abortedForConflicts()) {
            header.add("Migration aborted due to " + result.conflictCount() + " conflict(s); no files were written.");
        } else {
            header.add("Migration complete: " + result.sourceLabel() + "  ->  " + result.destinationLabel());
        }
        header.addAll(formatSummaryLines(result));
        String oneLiner = result.abortedForConflicts()
                ? "Migration aborted: " + result.conflictCount() + " conflict(s)."
                : "Migrated " + (result.copiedCount() + result.overwrittenCount()) + " file(s) ("
                + result.bytesTransferred() + " B) from " + result.sourceLabel() + " to " + result.destinationLabel() + ".";
        ui.notice(oneLiner);

        int pick = promptMenu("Kompile Migrate — Complete", header,
                List.of("Run another migration"), false);
        return pick == 0 ? ReviewOutcome.AGAIN : ReviewOutcome.DONE;
    }

    private PeerMigrationService.MigrationResult executeMigration(
            EndpointChoice source, EndpointChoice destination, List<String> components,
            SyncScope scope, PeerMigrationService.ConflictPolicy policy, boolean move, boolean dryRun) throws IOException {
        PeerMigrationService.MigrationRequest request = new PeerMigrationService.MigrationRequest(
                source.target(), destination.target(), components, scope, policy, move, dryRun,
                null, null, -1, -1, null);
        return service.migrate(request, null);
    }

    static List<String> formatSummaryLines(PeerMigrationService.MigrationResult result) {
        List<String> lines = new ArrayList<>();
        lines.add(String.format("Summary: copy=%d, overwrite=%d, skipped=%d, conflicts=%d, unchanged=%d%s%s",
                result.copiedCount(), result.overwrittenCount(), result.skippedCount(),
                result.conflictCount(), result.unchangedCount(),
                result.applied() ? ", bytes=" + result.bytesTransferred() : "",
                result.deletedFromSourceCount() > 0 ? ", deletedFromSource=" + result.deletedFromSourceCount() : ""));
        for (Map.Entry<String, PeerMigrationService.ComponentStats> e : result.byComponent().entrySet()) {
            PeerMigrationService.ComponentStats s = e.getValue();
            lines.add(String.format("  %-20s copy=%d  overwrite=%d  skipped=%d  conflicts=%d  unchanged=%d",
                    e.getKey(), s.copy(), s.overwrite(), s.skipped(), s.conflicts(), s.unchanged()));
        }
        return lines;
    }

    // ── Numbered Menu Helpers (always 1..N + 0 for Back/Exit) ───────────────

    /**
     * Renders a numbered menu with {@code 1..N} options and {@code 0} for Back/Exit.
     * Returns the 0-based index of the selected option, or {@code -1} when {@code 0} / EOF is entered.
     */
    private int promptMenu(String title, List<String> header, List<String> options, boolean canBack) throws IOException {
        String error = null;
        while (true) {
            List<String> lines = new ArrayList<>(header);
            if (!header.isEmpty()) lines.add("");
            for (int i = 0; i < options.size(); i++) {
                lines.add("  " + (i + 1) + ". " + options.get(i));
            }
            lines.add("  0. " + (canBack ? "Back" : "Exit"));
            if (error != null) {
                lines.add("");
                lines.add("  " + error);
            }
            ui.showPage(title, lines);

            String prompt = "Choice (1-" + options.size() + ", 0 = " + (canBack ? "Back" : "Exit") + "): ";
            String raw = ui.readLine(prompt);
            if (raw == null) {
                return -1;
            }
            if (raw.equals("0") || raw.equalsIgnoreCase("back") || (!canBack && (raw.equalsIgnoreCase("q") || raw.equalsIgnoreCase("exit")))) {
                return -1;
            }
            try {
                int n = Integer.parseInt(raw);
                if (n >= 1 && n <= options.size()) {
                    return n - 1;
                }
            } catch (NumberFormatException ignored) {
                // Handled below.
            }
            error = "Enter a number from 1 to " + options.size() + ", or 0 to " + (canBack ? "go back" : "exit") + ".";
        }
    }

    private String promptText(String title, List<String> header, String prompt) throws IOException {
        List<String> lines = new ArrayList<>(header);
        lines.add("  0. Back");
        ui.showPage(title, lines);
        String raw = ui.readLine(prompt);
        if (raw == null || raw.isBlank() || raw.equals("0")) {
            return null;
        }
        return raw;
    }
}
