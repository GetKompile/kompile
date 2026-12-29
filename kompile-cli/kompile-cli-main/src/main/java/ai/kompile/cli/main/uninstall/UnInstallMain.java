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
 * limitations under the License.
 */

package ai.kompile.cli.main.uninstall;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.install.CompanionOverlayManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.io.FileUtils;
import picocli.CommandLine;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

@CommandLine.Command(
        name = "uninstall",
        description = "Remove installed Kompile companion components or managed prerequisites.",
        mixinStandardHelpOptions = true,
        subcommands = {
                UnInstallGraalvm.class,
                UnInstallPython.class,
                UnInstallMaven.class,
                UnInstallAll.class
        })
public class UnInstallMain implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @CommandLine.Parameters(
            arity = "0..*",
            paramLabel = "COMPONENT",
            description = "Companion component(s) to uninstall (e.g. local-runtime, model-staging, crawl-manager, contextual-intelligence, coding-tools, kourier, pipeline-serving).")
    private List<String> components;

    @CommandLine.Option(names = {"--dir", "-d"},
            description = "Target Kompile install directory (default: active install root).")
    private File installDir;

    @CommandLine.Option(names = "--dry-run",
            description = "Show the files that would be removed without deleting anything.")
    private boolean dryRun;

    @CommandLine.Option(names = "--json",
            description = "Print uninstall results as JSON.")
    private boolean jsonOutput;

    private final PrintWriter out;
    private final PrintWriter err;

    public UnInstallMain() {
        this(new PrintWriter(System.out, true), new PrintWriter(System.err, true));
    }

    public UnInstallMain(PrintWriter out, PrintWriter err) {
        this.out = out;
        this.err = err;
    }

    public static void deleteDirectory(File dir) throws IOException {
        if (dir.exists()) {
            FileUtils.deleteDirectory(dir);
            System.out.println("Uninstalled " + dir.getName());
        } else {
            System.err.println("No directory at " + dir.getAbsolutePath() + " found. Skipping. ");
        }
    }

    @Override
    public Integer call() throws Exception {
        if (components == null || components.isEmpty()) {
            CommandLine commandLine = new CommandLine(new UnInstallMain());
            commandLine.usage(err);
            err.println();
            err.println("Companion components: " + String.join(", ", CompanionOverlayManager.supportedIds()));
            err.println("Examples:");
            err.println("  kompile uninstall local-runtime");
            err.println("  kompile uninstall local-runtime --dry-run");
            err.println("  kompile uninstall model-staging crawl-manager");
            return 0;
        }

        Path root = installDir != null
                ? installDir.toPath().toAbsolutePath().normalize()
                : CompanionOverlayManager.defaultInstallRoot();
        List<CompanionOverlayManager.UninstallResult> results = new ArrayList<>();
        for (String raw : components) {
            try {
                results.add(CompanionOverlayManager.uninstall(root, raw, dryRun));
            } catch (IllegalArgumentException e) {
                err.println(e.getMessage());
                return 2;
            } catch (IllegalStateException e) {
                err.println(e.getMessage());
                return 1;
            } catch (IOException e) {
                err.println("Failed to uninstall component '" + raw + "': " + e.getMessage());
                return 1;
            }
        }

        if (jsonOutput) {
            out.println(MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(results));
            return 0;
        }

        for (CompanionOverlayManager.UninstallResult result : results) {
            if (dryRun) {
                out.println("Dry run — would uninstall " + result.componentId()
                        + " (" + result.removedPaths().size() + " path(s)):");
                for (String path : result.removedPaths()) {
                    out.println("  - " + path);
                }
            } else {
                out.println("Uninstalled " + result.componentId()
                        + " (" + result.removedPaths().size() + " path(s) removed).");
            }
            if (!result.preservedSharedPaths().isEmpty()) {
                out.println("  Preserved shared path(s): " + String.join(", ", result.preservedSharedPaths()));
            }
        }
        return 0;
    }
}
