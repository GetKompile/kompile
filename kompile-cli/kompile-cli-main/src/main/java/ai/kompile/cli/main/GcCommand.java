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
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package ai.kompile.cli.main;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention;
import ai.kompile.cli.common.gc.GcConfig;
import ai.kompile.cli.common.gc.GcOptions;
import ai.kompile.cli.common.gc.GcReport;
import ai.kompile.cli.common.gc.GcResult;
import ai.kompile.cli.common.gc.GcService;
import ai.kompile.cli.common.gc.KnownProjects;
import ai.kompile.cli.main.chat.tools.GcTool;
import picocli.CommandLine;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;

/**
 * Standalone CLI garbage-collection and disk-maintenance command ({@code kompile gc}).
 *
 * <p>Shares the exact {@link GcService}, {@link GcTool} extra targets (search-index compaction,
 * memory dedupe, drafts git gc), and {@link ChatTranscriptRetention} primitives used by {@code /gc}.
 * Bare {@code kompile gc} inspects every store (dry run); {@code kompile gc --yes} (or
 * {@code -y}, {@code --apply}, {@code --dry-run=false}) cleans default safe targets.
 */
@CommandLine.Command(
        name = "gc",
        mixinStandardHelpOptions = true,
        sortOptions = false,
        description = {
                "Inspect and clean Kompile disk stores (dry run by default).",
                "",
                "Without an action:",
                "  kompile gc                  Inspect every store and report reclaimable space (dry run)",
                "  kompile gc --yes            Clean default safe targets (shorthand for 'kompile gc run --yes')"
        },
        footer = {
                "",
                "Actions:",
                "  report                      Dry-run breakdown of every store (default without --yes)",
                "  run [targets...]            Clean default targets, or only the named targets",
                "  compress                    Losslessly compress archived chats and idle logs in place",
                "  chats                       Archive and pack idle chat sessions (reversible)",
                "  purge [targets...]          Compact journals & search-index (pass 'trash --delete-conversations'",
                "                              to permanently delete archived conversations past --grace)",
                "  memory                      Deduplicate project and global memory files",
                "  drafts                      Repack loose JGit objects in .kompile/drafts.git",
                "  restore <session-id>        Restore and pin an archived chat session from trash",
                "  pin|unpin <session-id>      Protect or unprotect a chat session from archival",
                "",
                "Targets (for 'run' / 'purge'):",
                "  Default (run):              chats, logs, temp, session-tmp, process-output, aux-state,",
                "                              compress, native-libs",
                "  Opt-in (run <target>):      cache, external-caches, search-index, memory, drafts",
                "  Purge (purge [target]):     journals, search-index (default); trash (needs --delete-conversations)",
                "",
                "Examples:",
                "  kompile gc                                   # Dry-run report of all stores",
                "  kompile gc --yes                             # Clean default safe targets",
                "  kompile gc run --all-projects --yes          # Also clean every known project's .kompile",
                "  kompile gc run cache external-caches --yes   # Clear managed and external runtime caches",
                "  kompile gc purge --yes                       # Compact journals and search-index",
                "  kompile gc chats --older-than 14 --yes       # Archive chats idle > 14 days"
        }
)
public class GcCommand implements Callable<Integer> {

    @CommandLine.Parameters(index = "0", arity = "0..1", paramLabel = "<action>",
            description = "Action: report | run | compress | chats | purge | memory | drafts | restore | pin | unpin "
                    + "(default: report; or run when --yes/--apply/--dry-run=false is passed)")
    String action;

    @CommandLine.Parameters(index = "1..*", arity = "0..*", paramLabel = "<args>",
            description = "Target ids (for run/purge) or session id (for restore/pin/unpin)")
    List<String> args = new ArrayList<>();

    @CommandLine.Option(names = {"-y", "--yes", "--apply"},
            description = "Apply changes instead of doing a dry run")
    boolean apply;

    @CommandLine.Option(names = {"--dry-run"}, arity = "0..1", fallbackValue = "true", paramLabel = "true|false",
            description = "Preview without modifying files (default: true; pass --dry-run=false or --yes to apply)")
    Boolean dryRun;

    @CommandLine.Option(names = {"--all-projects"},
            description = "Also clean every known project's .kompile (logs, process-output, aux-state, compress, "
                    + "cache, drafts); by default only the current project is cleaned. Reports always list every project.")
    boolean allProjects;

    @CommandLine.Option(names = {"--older-than"}, paramLabel = "<days>",
            description = "Archive chat sessions idle longer than N days")
    Long olderThanDays;

    @CommandLine.Option(names = {"--grace"}, paramLabel = "<days>",
            description = "Purge only archives retired more than N days ago (>=1)")
    Long graceDays;

    @CommandLine.Option(names = {"--delete-conversations"},
            description = "Allow irreversible deletion of archived conversations during 'purge trash'")
    boolean deleteConversations;

    @CommandLine.Option(names = {"--session"}, paramLabel = "<session-id>",
            description = "Session id for session-tmp, restore, pin, or unpin")
    String sessionId;

    @Override
    public Integer call() throws Exception {
        if (apply && Boolean.TRUE.equals(dryRun)) {
            System.err.println("Cannot combine --yes/--apply with --dry-run=true.");
            return 2;
        }
        boolean shouldApply = apply || Boolean.FALSE.equals(dryRun);
        String rawAction = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        String act;
        if (rawAction.isEmpty()) {
            act = shouldApply ? "run" : "report";
        } else {
            act = rawAction;
        }

        if ("report".equals(act) && shouldApply) {
            System.err.println("'report' is read-only and never modifies files. "
                    + "Run 'kompile gc --yes' (or 'kompile gc run --yes') to clean default targets.");
            return 2;
        }

        Path kompileHome = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
        Path workingDir = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        GcConfig config = GcConfig.load();

        switch (act) {
            case "report" -> {
                GcOptions opts = buildOptions(config, kompileHome, workingDir);
                GcReport report = GcService.withDefaultTargets().report(opts)
                        .withAdditionalResults(List.of(
                                GcTool.runSearchIndexGc(kompileHome, true, List.of()),
                                GcTool.runMemoryGc(workingDir, true, false),
                                GcTool.runDraftsGc(opts.projectRoots(), true)));
                System.out.print(report.render());
                System.out.println("Run 'kompile gc --yes' (or 'kompile gc run --yes') to clean default targets.");
                return 0;
            }
            case "chats" -> {
                GcOptions opts = buildOptions(config, kompileHome, workingDir);
                GcReport report = GcService.withDefaultTargets().run(List.of("chats"), opts, !shouldApply);
                System.out.print(report.render());
                if (!shouldApply) System.out.println("Pass --yes (or --dry-run=false) to archive and pack.");
                return report.hasFailures() ? 1 : 0;
            }
            case "compress" -> {
                GcOptions opts = buildOptions(config, kompileHome, workingDir);
                GcReport report = GcService.withDefaultTargets().run(List.of("compress"), opts, !shouldApply);
                System.out.print(report.render());
                if (!shouldApply) System.out.println("Pass --yes (or --dry-run=false) to compress pre-existing archives.");
                return report.hasFailures() ? 1 : 0;
            }
            case "memory" -> {
                GcResult res = GcTool.runMemoryGc(workingDir, !shouldApply, shouldApply);
                System.out.print(new GcReport(!shouldApply, List.of(res)).render());
                if (!shouldApply) System.out.println("Pass --yes (or --dry-run=false) to apply memory compaction.");
                return res.failures().isEmpty() ? 0 : 1;
            }
            case "drafts" -> {
                GcResult res = GcTool.runDraftsGc(
                        buildOptions(config, kompileHome, workingDir).projectRoots(), !shouldApply);
                System.out.print(new GcReport(!shouldApply, List.of(res)).render());
                if (!shouldApply) System.out.println("Pass --yes (or --dry-run=false) to repack drafts.git.");
                return res.failures().isEmpty() ? 0 : 1;
            }
            case "run", "purge" -> {
                boolean purge = act.equals("purge");
                GcOptions opts = buildOptions(config, kompileHome, workingDir);
                List<String> requested = args == null || args.isEmpty() ? null
                        : args.stream().map(s -> s.trim().toLowerCase(Locale.ROOT))
                                .filter(s -> !s.isEmpty()).toList();
                try {
                    GcTool.ExecutionOutcome outcome = GcTool.executeRunOrPurge(
                            kompileHome, workingDir, opts, requested, purge, shouldApply);
                    System.out.print(outcome.rendered());
                    if (!shouldApply) System.out.println("Pass --yes (or --dry-run=false) to apply.");
                    return outcome.hasFailures() ? 1 : 0;
                } catch (IllegalArgumentException e) {
                    System.err.println(e.getMessage());
                    return 2;
                }
            }
            case "restore" -> {
                String id = resolveSessionArg();
                if (id == null) {
                    System.err.println("Usage: kompile gc restore <session-id>");
                    return 2;
                }
                ChatTranscriptRetention.restore(kompileHome.resolve("conversations").toFile(), id);
                System.out.println("Restored and pinned session " + id + " from trash.");
                return 0;
            }
            case "pin", "unpin" -> {
                String id = resolveSessionArg();
                if (id == null) {
                    System.err.println("Usage: kompile gc " + act + " <session-id>");
                    return 2;
                }
                boolean pinned = act.equals("pin");
                ChatTranscriptRetention.setPinned(kompileHome.resolve("conversations").toFile(), id, pinned);
                System.out.println((pinned ? "Pinned " : "Unpinned ") + "session " + id);
                return 0;
            }
            default -> {
                if (GcTool.isIrreversiblePurgeTarget(act)) {
                    System.err.println("'" + act + "' is a purge target, not an action. Use: kompile gc purge " + act
                            + ("trash".equals(act) ? " --delete-conversations --yes" : " [--yes]"));
                } else if (GcTool.isKnownTarget(act)) {
                    System.err.println("'" + act + "' is a gc target, not an action. Use: kompile gc run " + act + " [--yes]");
                } else {
                    System.err.println("Unknown gc action '" + act
                            + "'. Valid actions: report, run, compress, chats, purge, memory, drafts, restore, pin, unpin");
                }
                return 2;
            }
        }
    }

    private String resolveSessionArg() {
        if (sessionId != null && !sessionId.isBlank()) return sessionId.trim();
        if (args != null && !args.isEmpty() && !args.get(0).isBlank()) return args.get(0).trim();
        return null;
    }

    GcOptions buildOptions(GcConfig config, Path kompileHome, Path workingDir) {
        GcOptions.GcOptionsBuilder builder = config.toOptions(kompileHome, workingDir).toBuilder()
                .chatMaxAgeDays(olderThanDays != null ? olderThanDays : config.chatMaxAgeDays)
                .trashGraceDays(graceDays != null ? Math.max(1L, graceDays) : config.trashGraceDays)
                .allowConversationDeletion(deleteConversations)
                .explicitSessionTmpId(sessionId != null && !sessionId.isBlank() ? sessionId.trim() : null);
        if (allProjects) builder.projectDirectories(KnownProjects.roots(kompileHome, workingDir));
        return builder.build();
    }
}
