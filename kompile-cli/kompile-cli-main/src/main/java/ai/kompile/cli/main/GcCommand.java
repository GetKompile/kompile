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
 * Defaults to a safe dry-run report unless {@code --yes} / {@code --apply} is passed.
 */
@CommandLine.Command(
        name = "gc",
        mixinStandardHelpOptions = true,
        description = "Inspect and garbage-collect Kompile disk stores (dry run unless --yes)"
)
public class GcCommand implements Callable<Integer> {

    @CommandLine.Parameters(index = "0", arity = "0..1", defaultValue = "report",
            description = "Action: report | run | compress | purge | chats | memory | drafts | restore | pin | unpin")
    String action = "report";

    @CommandLine.Parameters(index = "1..*", arity = "0..*",
            description = "Target ids (for run/purge) or session id (for restore/pin/unpin)")
    List<String> args = new ArrayList<>();

    @CommandLine.Option(names = {"--yes", "--apply", "-y"},
            description = "Apply changes (default is dry run)")
    boolean apply;

    @CommandLine.Option(names = {"--older-than"},
            description = "Archive chat sessions idle longer than N days")
    Long olderThanDays;

    @CommandLine.Option(names = {"--grace"},
            description = "Purge only archives retired more than N days ago (>=1)")
    Long graceDays;

    @CommandLine.Option(names = {"--delete-conversations"},
            description = "Explicitly allow irreversible deletion of archived conversations during 'purge trash'")
    boolean deleteConversations;

    @CommandLine.Option(names = {"--session"},
            description = "Session id for session-tmp / restore / pin / unpin")
    String sessionId;

    @CommandLine.Option(names = {"--all-projects"},
            description = "Also clean every known project's .kompile (logs, process-output, aux-state, compress, "
                    + "drafts); by default only the current project's .kompile is touched. The report always "
                    + "lists every known project's store.")
    boolean allProjects;

    @Override
    public Integer call() throws Exception {
        Path kompileHome = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
        Path workingDir = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        GcConfig config = GcConfig.load();
        String act = action == null ? "report" : action.trim().toLowerCase(Locale.ROOT);

        switch (act) {
            case "report" -> {
                GcOptions opts = buildOptions(config, kompileHome, workingDir);
                GcReport report = GcService.withDefaultTargets().report(opts);
                System.out.print(report.render());
                System.out.print(GcTool.renderExtraResults(List.of(
                        GcTool.runSearchIndexGc(kompileHome, true, List.of()),
                        GcTool.runMemoryGc(workingDir, true, false),
                        GcTool.runDraftsGc(opts.projectRoots(), true))));
                return 0;
            }
            case "chats" -> {
                GcOptions opts = buildOptions(config, kompileHome, workingDir);
                GcReport report = GcService.withDefaultTargets().run(List.of("chats"), opts, !apply);
                System.out.print(report.render());
                if (!apply) System.out.println("Pass --yes to actually archive and pack.");
                return report.hasFailures() ? 1 : 0;
            }
            case "compress" -> {
                GcOptions opts = buildOptions(config, kompileHome, workingDir);
                GcReport report = GcService.withDefaultTargets().run(List.of("compress"), opts, !apply);
                System.out.print(report.render());
                if (!apply) System.out.println("Pass --yes to actually compress pre-existing archives.");
                return report.hasFailures() ? 1 : 0;
            }
            case "memory" -> {
                GcResult res = GcTool.runMemoryGc(workingDir, !apply, apply);
                System.out.print(GcTool.renderExtraResults(List.of(res)));
                if (!apply) System.out.println("Pass --yes to apply memory compaction.");
                return res.failures().isEmpty() ? 0 : 1;
            }
            case "drafts" -> {
                GcResult res = GcTool.runDraftsGc(
                        buildOptions(config, kompileHome, workingDir).projectRoots(), !apply);
                System.out.print(GcTool.renderExtraResults(List.of(res)));
                if (!apply) System.out.println("Pass --yes to repack drafts.git.");
                return res.failures().isEmpty() ? 0 : 1;
            }
            case "run", "purge" -> {
                boolean purge = act.equals("purge");
                GcOptions opts = buildOptions(config, kompileHome, workingDir);
                List<String> requested = args == null || args.isEmpty() ? null
                        : args.stream().map(s -> s.trim().toLowerCase(Locale.ROOT))
                                .filter(s -> !s.isEmpty()).toList();
                GcTool.ExecutionOutcome outcome = GcTool.executeRunOrPurge(
                        kompileHome, workingDir, opts, requested, purge, apply);
                System.out.print(outcome.rendered());
                if (!apply) System.out.println("Pass --yes to actually clean.");
                return outcome.hasFailures() ? 1 : 0;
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
                System.err.println("Unknown gc action '" + act
                        + "'. Valid: report, run, compress, purge, chats, memory, drafts, restore, pin, unpin");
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
