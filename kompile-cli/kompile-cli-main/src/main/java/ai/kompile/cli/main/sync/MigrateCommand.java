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
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;

/**
 * CLI entry point for {@code kompile migrate}.
 *
 * <p>Bare invocation opens {@link MigrateWizard} (numbered choices with {@code 0} for Back).
 * Passing {@code --from}/{@code --to} (or positional {@code <source> <destination>}) runs
 * non-interactive migration of memories, transcripts, skills, roles, and other components
 * between local homes, pinned-TLS peers, and SSH peers.</p>
 */
@Command(name = "migrate",
        mixinStandardHelpOptions = true,
        description = "Migrate memories, transcripts, skills, roles, and other components between peers (wizard when run without arguments).")
public final class MigrateCommand implements Callable<Integer> {

    @Spec
    CommandSpec spec;

    @Parameters(index = "0", arity = "0..1", paramLabel = "SOURCE",
            description = "Optional source endpoint (local, local:/path, registered peer name, or user@host).")
    private String sourcePositional;

    @Parameters(index = "1", arity = "0..1", paramLabel = "DESTINATION",
            description = "Optional destination endpoint (local, local:/path, registered peer name, or user@host).")
    private String destPositional;

    @Option(names = {"--from", "-f"}, paramLabel = "PEER",
            description = "Source endpoint: local, local:/path, registered peer name, or user@host.")
    private String fromOption;

    @Option(names = {"--to", "-t"}, paramLabel = "PEER",
            description = "Destination endpoint: local, local:/path, registered peer name, or user@host.")
    private String toOption;

    @Option(names = {"--components", "-c", "--only", "-o"}, split = ",",
            description = "Components or presets to migrate: memories,transcripts,skills,roles,prompts,provider-skills,agents,config,extensions,cli-settings,credentials,judge-records,harness-settings,harness-credentials; presets: migrate,default,portable,portable-all,cli-state,harnesses,all (default: memories,transcripts,skills,roles).")
    private List<String> components;

    @Option(names = {"--exclude", "-x"}, split = ",",
            description = "Components or presets to exclude after expanding --components.")
    private List<String> exclude;

    @Option(names = "--scope", defaultValue = "global",
            description = "Migration scope: global or project:<absolute-project-path> (default: global).")
    private String scopeToken;

    @Option(names = {"--on-conflict", "--conflict"}, defaultValue = "skip",
            description = "Policy when a destination file already exists with different content: skip | overwrite | abort (default: skip).")
    private String conflictPolicyToken;

    @Option(names = "--move",
            description = "Delete successfully migrated files from the source after verified write on the destination (requires --yes).")
    private boolean move;

    @Option(names = "--dry-run",
            description = "Preview the migration plan without writing or deleting any files.")
    private boolean dryRun;

    @Option(names = {"--yes", "-y"},
            description = "Authorize applying changes without interactive confirmation (required for sensitive components or --move in non-interactive mode).")
    private boolean assumeYes;

    @Option(names = "--json",
            description = "Emit machine-readable JSON output.")
    private boolean jsonOutput;

    @Option(names = "--home", paramLabel = "DIR",
            description = "Override local Kompile home directory.")
    private Path homeOverride;

    @Option(names = "--from-home", paramLabel = "DIR",
            description = "Override Kompile home directory on the source endpoint.")
    private Path fromHomeOverride;

    @Option(names = "--to-home", paramLabel = "DIR",
            description = "Override Kompile home directory on the destination endpoint.")
    private Path toHomeOverride;

    @Option(names = "--from-port", defaultValue = "-1",
            description = "SSH port override for an SSH source endpoint.")
    private int fromSshPort;

    @Option(names = "--to-port", defaultValue = "-1",
            description = "SSH port override for an SSH destination endpoint.")
    private int toSshPort;

    @Option(names = "--user-home", paramLabel = "DIR",
            description = "Override local user home when migrating external harness settings/credentials.")
    private Path userHomeOverride;

    @Option(names = {"--wizard", "-w"},
            description = "Launch the interactive numbered migration wizard.")
    private boolean wizard;

    @Option(names = "--list-peers",
            description = "List available local and registered peers and exit.")
    private boolean listPeers;

    @Option(names = "--list-components",
            description = "List available migration components and presets and exit.")
    private boolean listComponents;

    private final Path workingDirectoryOverride;

    public MigrateCommand() {
        this(null);
    }

    public MigrateCommand(Path workingDirectoryOverride) {
        this.workingDirectoryOverride = workingDirectoryOverride;
    }

    @Override
    public Integer call() {
        PrintWriter out = out();
        PrintWriter err = err();
        Path home = homeOverride != null ? homeOverride : KompileHome.homeDirectory().toPath();
        Path workDir = workingDirectoryOverride != null
                ? workingDirectoryOverride.toAbsolutePath().normalize()
                : Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        PeerMigrationService service = new PeerMigrationService(home, workDir);

        if (listPeers) {
            printPeers(service, out);
            return 0;
        }
        if (listComponents) {
            printComponents(out);
            return 0;
        }

        String from;
        String to;
        try {
            from = resolveEndpointArg(sourcePositional, fromOption, "--from");
            to = resolveEndpointArg(destPositional, toOption, "--to");
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            return 2;
        }

        if (wizard || (from == null && to == null)) {
            if (System.console() == null) {
                err.println("kompile migrate requires --from and --to in non-interactive contexts (or run interactively for the wizard).");
                err.println("Examples:");
                err.println("  kompile migrate --from workstation --to local --components memories,transcripts --dry-run");
                err.println("  kompile migrate --from local --to gpu-box --components portable-all --yes");
                err.println("  kompile migrate --list-peers");
                return 2;
            }
            return MigrateWizard.run(home, workDir);
        }

        if (from == null || to == null) {
            err.println("Both source (--from) and destination (--to) endpoints are required.");
            err.println("Example: kompile migrate --from <source-peer|local> --to <dest-peer|local> [--components memories,transcripts] [--dry-run]");
            return 2;
        }

        List<String> resolvedComponents;
        SyncScope scope;
        PeerMigrationService.ConflictPolicy policy;
        try {
            resolvedComponents = PeerMigrationService.resolveComponents(components, exclude);
            scope = SyncScope.parse(scopeToken);
            policy = PeerMigrationService.ConflictPolicy.parse(conflictPolicyToken);
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            return 2;
        }

        boolean sensitive = SyncCatalog.includesSensitive(resolvedComponents);
        if (!dryRun && (sensitive || move) && !assumeYes) {
            if (System.console() == null) {
                if (move) {
                    err.println("--move deletes migrated files from the source and requires --yes (or preview with --dry-run).");
                } else {
                    err.println("Migrating sensitive components (" + String.join(", ", resolvedComponents)
                            + ") requires explicit authorization: pass --yes or preview with --dry-run.");
                }
                return 2;
            }
            if (sensitive) {
                err.println("WARNING: Selected components include sensitive data (transcripts, credentials, settings, or harness state).");
            }
            if (move) {
                err.println("WARNING: --move will delete successfully migrated files from the source after verified copy.");
            }
            if (!confirmNumbered(out, "Authorize and apply this migration?")) {
                out.println("Cancelled.");
                return 0;
            }
        }

        PeerMigrationService.MigrationRequest request = new PeerMigrationService.MigrationRequest(
                from, to, resolvedComponents, scope, policy, move, dryRun,
                fromHomeOverride, toHomeOverride, fromSshPort, toSshPort, userHomeOverride);

        try {
            PeerMigrationService.MigrationResult result = service.migrate(request,
                    jsonOutput ? null : line -> out.println("  " + line));
            if (jsonOutput) {
                out.println(result.toJson().toPrettyString());
            } else {
                printResult(result, out);
            }
            if (result.abortedForConflicts()) {
                return 3;
            }
            return 0;
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            return 2;
        } catch (IOException e) {
            err.println("Migration failed: " + e.getMessage());
            return 1;
        }
    }

    private static String resolveEndpointArg(String positional, String option, String flagName) {
        boolean hasPos = positional != null && !positional.isBlank();
        boolean hasOpt = option != null && !option.isBlank();
        if (hasPos && hasOpt && !positional.trim().equals(option.trim())) {
            throw new IllegalArgumentException("Conflicting values for " + flagName + ": '" + positional + "' and '" + option + "'.");
        }
        if (hasOpt) return option.trim();
        if (hasPos) return positional.trim();
        return null;
    }

    private void printPeers(PeerMigrationService service, PrintWriter out) {
        List<PeerMigrationService.PeerSummary> peers = service.listAvailablePeers();
        if (jsonOutput) {
            var root = SyncProtocol.mapper().createObjectNode();
            var arr = root.putArray("peers");
            for (PeerMigrationService.PeerSummary p : peers) {
                var item = arr.addObject()
                        .put("id", p.id())
                        .put("transport", p.transport())
                        .put("detail", p.detail())
                        .put("local", p.local())
                        .put("valid", p.valid());
                if (p.invalidReason() != null) item.put("invalidReason", p.invalidReason());
            }
            out.println(root.toPrettyString());
            return;
        }
        out.println("Available migration endpoints:");
        for (PeerMigrationService.PeerSummary p : peers) {
            String status = p.valid() ? "" : "  [INVALID: " + p.invalidReason() + "]";
            out.printf("  %-20s [%s] %s%s%n", p.id(), p.transport(), p.detail(), status);
        }
    }

    private void printComponents(PrintWriter out) {
        if (jsonOutput) {
            var root = SyncProtocol.mapper().createObjectNode();
            var comps = root.putArray("components");
            for (String c : PeerMigrationService.ORDERED_COMPONENTS) {
                comps.addObject().put("name", c).put("sensitive", SyncCatalog.isSensitive(c));
            }
            var presets = root.putObject("presets");
            presets.putPOJO("migrate", PeerMigrationService.DEFAULT_COMPONENTS);
            presets.putPOJO("portable-all", PeerMigrationService.PORTABLE_WITH_TRANSCRIPTS);
            SyncCatalog.PRESETS.forEach(presets::putPOJO);
            out.println(root.toPrettyString());
            return;
        }
        out.println("Migration components:");
        for (String c : PeerMigrationService.ORDERED_COMPONENTS) {
            out.printf("  %-22s %s%n", c, SyncCatalog.isSensitive(c) ? "(sensitive, global scope)" : "(portable)");
        }
        out.println();
        out.println("Presets:");
        out.println("  migrate       : " + String.join(", ", PeerMigrationService.DEFAULT_COMPONENTS));
        out.println("  portable-all  : " + String.join(", ", PeerMigrationService.PORTABLE_WITH_TRANSCRIPTS));
        out.println("  default       : " + String.join(", ", SyncCatalog.PRESETS.get("default")));
        out.println("  portable      : " + String.join(", ", SyncCatalog.PRESETS.get("portable")));
        out.println("  cli-state     : " + String.join(", ", SyncCatalog.PRESETS.get("cli-state")));
        out.println("  harnesses     : " + String.join(", ", SyncCatalog.PRESETS.get("harnesses")));
        out.println("  all           : all components");
    }

    private static void printResult(PeerMigrationService.MigrationResult result, PrintWriter out) {
        out.println();
        out.println((result.dryRun() ? "Migration plan (dry-run): " : "Migration result: ")
                + result.sourceLabel() + " -> " + result.destinationLabel());
        out.println("  Scope:       " + result.scope().label());
        out.println("  Components:  " + String.join(", ", result.components()));
        out.println("  Mode:        " + (result.move() ? "move" : "copy")
                + " (on-conflict=" + result.conflictPolicy().name().toLowerCase(Locale.ROOT) + ")");
        for (String line : MigrateWizard.formatSummaryLines(result)) {
            out.println("  " + line);
        }
        for (PeerMigrationService.PlanItem item : result.items()) {
            if (item.action() != PeerMigrationService.Action.UNCHANGED) {
                out.println("  " + item.describe());
            }
        }
        for (String note : result.notes()) {
            out.println("  Note: " + note);
        }
        if (result.abortedForConflicts()) {
            out.println("Conflicts detected under --on-conflict abort; no files were written.");
            out.println("Re-run with --on-conflict skip or --on-conflict overwrite to proceed.");
        } else if (result.dryRun()) {
            out.println("Dry run: no changes were applied.");
        } else if (!result.hasChangesToApply()) {
            out.println("Already migrated; nothing to transfer.");
        }
    }

    private static boolean confirmNumbered(PrintWriter out, String question) {
        out.println();
        out.println(question);
        out.println("  1. Yes, continue");
        out.println("  0. Cancel");
        out.print("Choice (1, 0 = Cancel): ");
        out.flush();
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            String line = reader.readLine();
            return line != null && line.trim().equals("1");
        } catch (IOException e) {
            return false;
        }
    }

    private PrintWriter out() {
        return spec != null && spec.commandLine() != null
                ? spec.commandLine().getOut()
                : new PrintWriter(System.out, true);
    }

    private PrintWriter err() {
        return spec != null && spec.commandLine() != null
                ? spec.commandLine().getErr()
                : new PrintWriter(System.err, true);
    }
}
