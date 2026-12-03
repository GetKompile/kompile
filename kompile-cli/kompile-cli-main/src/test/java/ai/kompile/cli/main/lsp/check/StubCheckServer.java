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

package ai.kompile.cli.main.lsp.check;

import ai.kompile.cli.main.lsp.LspServerConfig;
import ai.kompile.cli.main.lsp.LspServerConnection;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticRegistrationOptions;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.DocumentDiagnosticParams;
import org.eclipse.lsp4j.DocumentDiagnosticReport;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.RelatedFullDocumentDiagnosticReport;
import org.eclipse.lsp4j.ServerCapabilities;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageClientAware;
import org.eclipse.lsp4j.services.LanguageServer;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.eclipse.lsp4j.services.WorkspaceService;

import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;

/**
 * In-JVM language server for check tests. Every line containing {@code ERROR} becomes an error
 * diagnostic and every line containing {@code WARN} a warning. A document whose URI contains
 * {@code silent} never gets a publish; text containing {@code STALE_FIRST} is answered first
 * with an error for the previous version, then correctly. In pull mode the server advertises
 * {@code textDocument/diagnostic} and publishes nothing.
 */
final class StubCheckServer implements LanguageServer, TextDocumentService, WorkspaceService, LanguageClientAware,
        AutoCloseable {

    final boolean pull;
    final Map<String, String> texts = new ConcurrentHashMap<>();
    final List<String> opened = new CopyOnWriteArrayList<>();
    final List<String> closed = new CopyOnWriteArrayList<>();
    volatile LanguageClient client;
    private volatile boolean closing;

    private final List<AutoCloseable> streams = new ArrayList<>();
    private Future<Void> listening;
    private LspServerConnection connection;

    StubCheckServer(boolean pull) {
        this.pull = pull;
    }

    /** Start the stub and return a client connection to it, already initialized. */
    LspServerConnection connect(String language, Path root) throws IOException {
        PipedInputStream serverIn = new PipedInputStream(1 << 16);
        PipedOutputStream clientOut = new PipedOutputStream(serverIn);
        PipedInputStream clientIn = new PipedInputStream(1 << 16);
        PipedOutputStream serverOut = new PipedOutputStream(clientIn);
        streams.addAll(List.of(serverIn, clientOut, clientIn, serverOut));
        Launcher<LanguageClient> launcher = LSPLauncher.createServerLauncher(this, serverIn, serverOut);
        listening = launcher.startListening();
        connect(launcher.getRemoteProxy());
        LspServerConfig cfg = LspServerConfig.builder(language).build();
        connection = new LspServerConnection(cfg, root, clientIn, clientOut);
        connection.initialize();
        return connection;
    }

    @Override
    public void close() {
        closing = true;
        if (connection != null) {
            connection.stop();
        }
        if (listening != null) {
            listening.cancel(true);
        }
        for (AutoCloseable c : streams) {
            try {
                c.close();
            } catch (Exception ignore) {
                // teardown best-effort
            }
        }
    }

    @Override
    public void connect(LanguageClient client) {
        this.client = client;
    }

    @Override
    public CompletableFuture<InitializeResult> initialize(InitializeParams params) {
        ServerCapabilities caps = new ServerCapabilities();
        if (pull) {
            caps.setDiagnosticProvider(new DiagnosticRegistrationOptions(false, false));
        }
        return CompletableFuture.completedFuture(new InitializeResult(caps));
    }

    @Override
    public CompletableFuture<Object> shutdown() {
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void exit() {
    }

    @Override
    public TextDocumentService getTextDocumentService() {
        return this;
    }

    @Override
    public WorkspaceService getWorkspaceService() {
        return this;
    }

    @Override
    public void didOpen(DidOpenTextDocumentParams params) {
        String uri = params.getTextDocument().getUri();
        opened.add(uri);
        texts.put(uri, params.getTextDocument().getText());
        publish(uri, params.getTextDocument().getText(), params.getTextDocument().getVersion());
    }

    @Override
    public void didChange(DidChangeTextDocumentParams params) {
        String uri = params.getTextDocument().getUri();
        String text = params.getContentChanges().get(params.getContentChanges().size() - 1).getText();
        texts.put(uri, text);
        publish(uri, text, params.getTextDocument().getVersion());
    }

    @Override
    public void didClose(DidCloseTextDocumentParams params) {
        String uri = params.getTextDocument().getUri();
        closed.add(uri);
        texts.remove(uri);
        if (client != null && !pull && !closing) {
            // Like clangd: clearing on close carries no version.
            try {
                client.publishDiagnostics(new PublishDiagnosticsParams(uri, List.of()));
            } catch (RuntimeException ignore) {
                // the test already tore the pipes down
            }
        }
    }

    @Override
    public void didSave(DidSaveTextDocumentParams params) {
    }

    @Override
    public CompletableFuture<DocumentDiagnosticReport> diagnostic(DocumentDiagnosticParams params) {
        String text = texts.getOrDefault(params.getTextDocument().getUri(), "");
        return CompletableFuture.completedFuture(
                new DocumentDiagnosticReport(new RelatedFullDocumentDiagnosticReport(diagnose(text))));
    }

    @Override
    public void didChangeConfiguration(DidChangeConfigurationParams params) {
    }

    @Override
    public void didChangeWatchedFiles(DidChangeWatchedFilesParams params) {
    }

    private void publish(String uri, String text, int version) {
        if (client == null || pull || uri.contains("silent")) {
            return;
        }
        if (text.contains("STALE_FIRST")) {
            client.publishDiagnostics(new PublishDiagnosticsParams(uri,
                    List.of(diagnostic(0, "stale result", DiagnosticSeverity.Error)), version - 1));
        }
        client.publishDiagnostics(new PublishDiagnosticsParams(uri, diagnose(text), version));
    }

    static List<Diagnostic> diagnose(String text) {
        List<Diagnostic> out = new ArrayList<>();
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains("ERROR")) {
                out.add(diagnostic(i, "stub error", DiagnosticSeverity.Error));
            } else if (lines[i].contains("WARN")) {
                out.add(diagnostic(i, "stub warning", DiagnosticSeverity.Warning));
            }
        }
        return out;
    }

    private static Diagnostic diagnostic(int line, String message, DiagnosticSeverity severity) {
        return new Diagnostic(new Range(new Position(line, 0), new Position(line, 1)), message, severity, "stub");
    }
}
