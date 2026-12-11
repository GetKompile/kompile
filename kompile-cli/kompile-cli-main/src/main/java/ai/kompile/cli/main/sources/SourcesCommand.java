/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.sources;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.SourcesTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.sync.SyncWizard;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Unmatched;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * Standalone CLI command ({@code kompile sources}) sharing the exact grammar and execution backend
 * as chat {@code /sources} and MCP {@code sources}.
 */
@Command(name = "sources",
        aliases = {"source"},
        mixinStandardHelpOptions = true,
        description = "Manage unified harness sources (peers, blob stores, local dirs, external harnesses, GitHub repositories) for reading, writing, searching, pulling, and pushing agent components.")
public final class SourcesCommand implements Callable<Integer> {

    @Option(names = "--home", description = "Override Kompile home directory")
    Path homeOverride;

    @Option(names = "--project", description = "Project directory to work in instead of the current directory "
            + "(project-scoped sources such as github-repo live in <project>/.kompile/config/sources.json)")
    Path project;

    @Unmatched
    List<String> args = new ArrayList<>();

    @Override
    public Integer call() throws Exception {
        Path home = homeOverride != null ? homeOverride : KompileHome.homeDirectory().toPath();
        Path workDir = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        if (project != null) {
            if (!project.isAbsolute() || !Files.isDirectory(project)) {
                System.err.println("--project must be an existing absolute directory: " + project);
                return 2;
            }
            workDir = project.toAbsolutePath().normalize();
        }
        if ((args == null || args.isEmpty()) && System.console() != null) {
            return SyncWizard.runSources(home, workDir);
        }
        String joined = args == null ? "" : String.join(" ", args.stream()
                .map(a -> a.contains(" ") ? "\"" + a.replace("\"", "\\\"") + "\"" : a).toList());
        SourcesTool.Command parsed = SourcesTool.parseCommand(joined);
        if (!parsed.runs()) {
            System.out.println(parsed.message());
            return SourcesTool.COMMAND_HELP.equals(parsed.message()) ? 0 : 2;
        }
        if (parsed.dryRunNotice()) {
            System.out.println("Dry run — add --yes to apply.");
        }
        PermissionService perms = new PermissionService();
        perms.setAutoApproveAll(true);
        ToolContext ctx = new ToolContext("sources-cli", null, perms, workDir, null);
        SourcesTool tool = new SourcesTool();
        ToolResult res = tool.executeWithHome(parsed.params(), ctx, home);
        if (res.getOutput() != null && !res.getOutput().isEmpty()) {
            System.out.println(res.getOutput());
        }
        return res.isError() ? 1 : 0;
    }
}
