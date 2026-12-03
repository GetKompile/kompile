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
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package ai.kompile.cli.main;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.blob.BlobStoreHttpServer;
import ai.kompile.cli.main.chat.tools.BlobStoreTool;
import ai.kompile.cli.main.chat.tools.ToolResult;
import picocli.CommandLine;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * Standalone CLI command ({@code kompile blob-store}) delegating to the shared {@link BlobStoreTool}
 * grammar. When invoked as {@code kompile blob-store serve start}, blocks until interrupted so a
 * harness instance can run cleanly as a background/systemd transcript-sharing service.
 */
@CommandLine.Command(
        name = "blob-store",
        mixinStandardHelpOptions = true,
        description = "Configure, sync, search, and serve Kompile harness archive/transcript blob stores"
)
public final class BlobStoreCommand implements Callable<Integer> {

    @CommandLine.Parameters(arity = "0..*", description = "Subcommand and arguments (same grammar as /blob-store)")
    List<String> args = new ArrayList<>();

    @Override
    public Integer call() {
        String joined = String.join(" ", args);
        BlobStoreTool.Command parsed = BlobStoreTool.parseCommand(joined);
        if (parsed.interactiveSetup()) {
            System.out.println("Use /blob-store setup inside interactive chat, or run:\n"
                    + "  kompile blob-store add <name> provider=s3 bucket=<bucket> endpoint=<url> region=<region>");
            return 0;
        }
        if (!parsed.runs()) {
            System.out.println(parsed.message());
            return BlobStoreTool.COMMAND_HELP.equals(parsed.message()) ? 0 : 2;
        }

        Path home = KompileHome.homeDirectory().toPath();
        Path workDir = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        BlobStoreTool tool = new BlobStoreTool(JsonUtils.standardMapper());
        ToolResult result = tool.executeWithHome(parsed.params(), home, workDir);
        if (result.getOutput() != null && !result.getOutput().isEmpty()) {
            System.out.print(result.getOutput());
            if (!result.getOutput().endsWith("\n")) {
                System.out.println();
            }
        }
        if (result.isError()) {
            return 1;
        }

        // Keep foreground process alive when started from CLI as `kompile blob-store serve start`.
        if ("serve".equals(parsed.params().path("action").asText(""))
                && "start".equals(parsed.params().path("serve_action").asText(""))) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> BlobStoreHttpServer.stop(home)));
            System.out.println("Serving harness blob store. Press Ctrl+C to stop.");
            try {
                Thread.currentThread().join();
            } catch (InterruptedException ignored) {
                BlobStoreHttpServer.stop(home);
                Thread.currentThread().interrupt();
            }
        }
        return 0;
    }
}
