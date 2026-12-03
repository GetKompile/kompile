/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.models;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.sync.PeerModelClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine;

import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.Callable;

/**
 * Manage local models (HuggingFace search/download, cached inventory, persistent
 * local model server start/stop, and peer-hosted model discovery) from both minimal
 * {@code cli-harness} and full installations.
 */
@CommandLine.Command(
        name = "local-models",
        aliases = {"local-model"},
        mixinStandardHelpOptions = true,
        description = "Search/download HuggingFace models, start/stop local model servers, and list peer-hosted models.")
public final class LocalModelsCommand implements Callable<Integer> {

    @CommandLine.Parameters(index = "0", arity = "0..1", defaultValue = "status",
            description = "Action: status | list | search | download | start | stop | remove | peers")
    private String action;

    @CommandLine.Parameters(index = "1", arity = "0..1",
            description = "Query (for search), HuggingFace repo id (for download), model id (for start/stop/remove), or peer name (for peers).")
    private String target;

    @CommandLine.Option(names = "--gguf-only", negatable = true, defaultValue = "true",
            description = "For search: filter HuggingFace results to GGUF-ready repos (default: true; pass --no-gguf-only for all).")
    private boolean ggufOnly = true;

    @CommandLine.Option(names = "--limit", defaultValue = "20",
            description = "For search: maximum results (1-50). Default: ${DEFAULT-VALUE}")
    private int limit = 20;

    @CommandLine.Option(names = "--revision",
            description = "For download: optional HuggingFace branch, tag, or commit.")
    private String revision;

    @CommandLine.Option(names = "--host", defaultValue = "127.0.0.1",
            description = "For start: bind host (default: 127.0.0.1).")
    private String host = "127.0.0.1";

    @CommandLine.Option(names = "--port",
            description = "For start: optional port (default: ephemeral free port, or 8091 with --via-staging).")
    private Integer port;

    @CommandLine.Option(names = "--via-staging",
            description = "For start: delegate serving to kompile-model-staging on :8090 instead of standalone ServingSubprocessMain.")
    private boolean viaStaging;

    @CommandLine.Option(names = "--timeout", defaultValue = "180",
            description = "For start: startup readiness timeout in seconds. Default: ${DEFAULT-VALUE}")
    private int timeoutSeconds = 180;

    @CommandLine.Option(names = "--yes",
            description = "Confirm destructive actions such as remove.")
    private boolean yes;

    @CommandLine.Option(names = "--json",
            description = "Emit machine-readable JSON output.")
    private boolean json;

    @Override
    public Integer call() {
        Path home = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
        Path installRoot = KompileHome.installDirectory().toPath().toAbsolutePath().normalize();
        String act = action == null ? "status" : action.trim().toLowerCase(Locale.ROOT);
        try {
            ObjectNode result = switch (act) {
                case "status" -> LocalModelManagerService.status(home, installRoot);
                case "list", "ls" -> LocalModelManagerService.list(home, installRoot);
                case "search", "hf" -> LocalModelManagerService.searchHuggingFace(
                        home, installRoot, target == null ? "" : target, ggufOnly, limit);
                case "download", "pull" -> {
                    if (target == null || target.isBlank()) {
                        throw new IllegalArgumentException("Usage: kompile local-models download <owner/model>");
                    }
                    yield LocalModelManagerService.downloadFromHuggingFace(home, target, revision, null);
                }
                case "start", "serve" -> {
                    if (target == null || target.isBlank()) {
                        throw new IllegalArgumentException("Usage: kompile local-models start <model-id> [--port N]");
                    }
                    yield LocalModelManagerService.startServer(
                            home, installRoot, target, host, port, viaStaging, timeoutSeconds);
                }
                case "stop" -> {
                    if (target == null || target.isBlank()) {
                        throw new IllegalArgumentException("Usage: kompile local-models stop <model-id>");
                    }
                    yield LocalModelManagerService.stopServer(home, target);
                }
                case "remove", "rm", "delete" -> {
                    if (target == null || target.isBlank()) {
                        throw new IllegalArgumentException("Usage: kompile local-models remove <model-id> --yes");
                    }
                    if (!yes) {
                        throw new IllegalArgumentException("Pass --yes to confirm deleting cached model '" + target + "'.");
                    }
                    yield LocalModelManagerService.removeCachedModel(home, target);
                }
                case "peers", "peer-list" -> (target != null && !target.isBlank())
                        ? PeerModelClient.listPeerModels(home, target.trim())
                        : PeerModelClient.discoverAllPeerModels(home);
                default -> throw new IllegalArgumentException(
                        "Unknown local-models action: " + action
                                + " (expected: status, list, search, download, start, stop, remove, peers)");
            };

            if (json) {
                System.out.println(result.toPrettyString());
            } else {
                printText(act, result);
            }
            return result.path("ok").asBoolean(true) ? 0 : 1;
        } catch (Exception e) {
            if (json) {
                System.out.println("{\"ok\":false,\"error\":" + quoteJson(e.getMessage() != null ? e.getMessage() : e.toString()) + "}");
            } else {
                System.err.println("Error: " + (e.getMessage() != null ? e.getMessage() : e.toString()));
            }
            return 1;
        }
    }

    private static void printText(String act, ObjectNode result) {
        switch (act) {
            case "status" -> System.out.print(LocalModelManagerService.formatStatusText(result));
            case "list", "ls" -> System.out.print(LocalModelManagerService.formatListText(result));
            case "search", "hf" -> System.out.print(LocalModelManagerService.formatSearchText(result));
            case "peers", "peer-list" -> {
                JsonNode models = result.path("models");
                System.out.println("Peer-Hosted Models (" + result.path("count").asInt(0) + "):");
                if (!models.isArray() || models.isEmpty()) {
                    System.out.println("  (No paired peers are currently exposing local models. Start a peer listener with --allow-models.)");
                } else {
                    for (JsonNode m : models) {
                        System.out.println("  [" + m.path("peer").asText() + "] "
                                + m.path("qualifiedId").asText()
                                + (m.path("serving").asBoolean() ? "  [running]" : ""));
                    }
                }
            }
            default -> System.out.println(result.path("message").asText(result.toPrettyString()));
        }
    }

    private static String quoteJson(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
