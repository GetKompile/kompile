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
package ai.kompile.cli.main.onboarding;

import ai.kompile.cli.common.KompileHome;
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.nio.file.Path;
import java.util.concurrent.Callable;

/**
 * Root-level explainer showing everything installed and configured across Kompile:
 * installation/variant, external harnesses, stored credentials (names only), subagents,
 * chat &amp; auto-compact, performance harness/judge &amp; edit coordination, process limits,
 * project enforcer, MCP servers &amp; assets, LSP servers, peer federation, and quick commands.
 */
@Command(name = "explain",
        aliases = {"overview", "whats-configured"},
        mixinStandardHelpOptions = true,
        description = "Explain everything installed and configured in Kompile (harnesses, subagents, auth, judge, limits, LSP, MCP, peers).")
public final class ExplainCommand implements Callable<Integer> {

    @Parameters(index = "0", arity = "0..1", defaultValue = "all",
            description = "Section to explain: all|install|harnesses|auth|subagents|chat|harness|processes|enforcer|mcp|lsp|federation|sources|commands")
    String section;

    @Option(names = "--json", description = "Emit machine-readable JSON for scripts or agents")
    boolean json;

    @Option(names = "--probe-peers", description = "Probe live reachability and capabilities of registered TLS peers")
    boolean probePeers;

    @Option(names = "--home", description = "Override Kompile home directory")
    Path homeOverride;

    @Override
    public Integer call() throws Exception {
        Path home = homeOverride != null ? homeOverride : KompileHome.homeDirectory().toPath();
        Path workDir = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        KompileExplainService service = new KompileExplainService(home, workDir, null);
        ObjectNode report = service.explain(section, probePeers);
        if (json) {
            System.out.println(report.toPrettyString());
        } else {
            System.out.println(KompileExplainService.formatText(report));
        }
        return 0;
    }

    /** Entry point for interactive chat {@code /explain [section]}. */
    public static void runInChat(String args, Path workDir) {
        try {
            String section = (args == null || args.isBlank()) ? "all" : args.trim().split("\\s+")[0];
            boolean probe = args != null && args.contains("--probe-peers");
            boolean asJson = args != null && args.contains("--json");
            KompileExplainService service = new KompileExplainService(
                    KompileHome.homeDirectory().toPath(), workDir, null);
            ObjectNode report = service.explain(section, probe);
            System.out.println(asJson ? report.toPrettyString() : KompileExplainService.formatText(report));
        } catch (Exception e) {
            System.err.println("Explain failed: " + e.getMessage());
        }
    }
}
