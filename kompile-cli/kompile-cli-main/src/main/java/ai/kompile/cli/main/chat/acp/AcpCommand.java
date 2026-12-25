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
package ai.kompile.cli.main.chat.acp;

import picocli.CommandLine;

import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;

/**
 * {@code kompile acp} — run Kompile CLI chat as an Agent Client Protocol (ACP) v1 server
 * over newline-delimited JSON-RPC 2.0 on stdio, allowing ACP clients (Zed, JetBrains IDEs,
 * Neovim, Emacs, etc.) to drive Kompile's agent harness directly.
 */
@CommandLine.Command(
        name = "acp",
        description = "Run Kompile CLI chat as an Agent Client Protocol (ACP) v1 stdio server.",
        mixinStandardHelpOptions = true
)
public final class AcpCommand implements Callable<Integer> {

    @CommandLine.Option(names = {"-C", "--working-dir", "--cwd"}, paramLabel = "DIR",
            description = "Default working directory when a session omits cwd (default: current directory).")
    private Path workingDirectory;

    @CommandLine.Option(names = "--agent", defaultValue = "coder",
            description = "Initial Kompile agent mode (default: ${DEFAULT-VALUE}).")
    private String agentName = "coder";

    @CommandLine.Option(names = "--model",
            description = "Override the configured LLM model for ACP sessions.")
    private String model;

    @CommandLine.Option(names = "--provider",
            description = "Override the configured LLM provider for ACP sessions.")
    private String provider;

    @CommandLine.Option(names = "--auth", paramLabel = "METHOD",
            description = "Override the configured authentication method (oauth, native, api-key, none).")
    private String auth;

    @CommandLine.Option(names = "--credential", paramLabel = "NAME",
            description = "Named managed credential to pin for ACP sessions (see `kompile auth list`).")
    private String credential;

    @CommandLine.Option(names = {"--base-url", "--api-base"}, paramLabel = "URL",
            description = "Override the provider API base URL (e.g. Ollama, vLLM, llama.cpp, LM Studio, or custom OpenAI-compatible server).")
    private String baseUrl;

    @CommandLine.Option(names = {"--thinking", "--effort"},
            description = "Override reasoning effort (off, low, medium, high).")
    private String thinking;

    @CommandLine.Option(names = "--dangerously-skip-permissions", defaultValue = "false",
            description = "Auto-approve all tool permission checks instead of asking the ACP client.")
    private boolean skipPermissions;

    @CommandLine.Option(names = "--no-client-fs", defaultValue = "false",
            description = "Always use Kompile's local file tools even if the ACP client advertises fs/* capabilities.")
    private boolean noClientFs;

    @CommandLine.Option(names = "--no-client-terminal", defaultValue = "false",
            description = "Always use Kompile's local bash tool even if the ACP client advertises terminal/* capabilities.")
    private boolean noClientTerminal;

    @CommandLine.Option(names = "--no-tools", defaultValue = "false",
            description = "Disable all built-in, client, and MCP tools so the model responds directly without tool schemas.")
    private boolean noTools;

    @CommandLine.Option(names = "--log-file", paramLabel = "FILE",
            description = "Redirect diagnostic output (non-protocol stderr/stdout chrome) to FILE.")
    private Path logFile;

    @Override
    public Integer call() {
        return runServer(new KompileAcpServer.Options(
                workingDirectory == null ? Path.of(".").toAbsolutePath().normalize() : workingDirectory,
                agentName,
                model,
                provider,
                auth,
                thinking,
                skipPermissions,
                !noClientFs,
                !noClientTerminal,
                null,
                credential,
                baseUrl,
                noTools), logFile);
    }

    /**
     * Launch Kompile's ACP stdio server with strict stdio isolation: captures the real
     * stdin/stdout streams for JSON-RPC frames and redirects {@code System.out} to
     * {@code System.err} (or {@code logFile}) so no console output ever corrupts the protocol stream.
     */
    public static int runServer(KompileAcpServer.Options options, Path logFile) {
        InputStream protocolIn = System.in;
        PrintStream protocolOut = System.out;
        PrintStream originalErr = System.err;
        PrintStream logStream = null;
        try {
            if (logFile != null) {
                Path abs = logFile.toAbsolutePath().normalize();
                if (abs.getParent() != null) {
                    Files.createDirectories(abs.getParent());
                }
                logStream = new PrintStream(new FileOutputStream(abs.toFile(), true), true, StandardCharsets.UTF_8);
                System.setOut(logStream);
                System.setErr(logStream);
            } else {
                System.setOut(originalErr);
            }
            try (KompileAcpServer server = new KompileAcpServer(protocolIn, protocolOut, options)) {
                server.runBlocking();
            }
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 130;
        } catch (Exception e) {
            originalErr.println("kompile acp failed: " + e.getMessage());
            return 1;
        } finally {
            System.setOut(protocolOut);
            System.setErr(originalErr);
            if (logStream != null) {
                logStream.close();
            }
        }
    }
}
