/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.services.agent.HarnessSourcesWebService;
import ai.kompile.cli.common.blob.BlobStoreConfig;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HarnessSourcesControllerTest {

    @TempDir
    Path temp;

    @Test
    void delegatesSourcesPeersSearchBrowseWriteAndPullPushWithValidation() throws Exception {
        List<List<String>> captured = new ArrayList<>();
        HarnessSourcesWebService service = new HarnessSourcesWebService((args, timeout) -> {
            captured.add(List.copyOf(args));
            if (args.size() >= 2 && "sources".equals(args.get(0)) && "status".equals(args.get(1))) {
                return new HarnessSourcesWebService.CommandOutcome(0,
                        "{\"ok\":true,\"configuredCount\":1,\"discoveredUnattachedCount\":2,\"sources\":[],\"discovered\":[]}", "");
            }
            if (args.size() >= 2 && "sources".equals(args.get(0)) && "search".equals(args.get(1))) {
                return new HarnessSourcesWebService.CommandOutcome(0,
                        "{\"ok\":true,\"query\":\"needle\",\"hitCount\":1,\"sourcesQueried\":[\"local\",\"team-r2\"],\"hits\":[{\"source\":\"team-r2\",\"sourceType\":\"blob-store\",\"component\":\"memories\",\"path\":\"rule.md\",\"title\":\"Rule\",\"snippet\":\"needle\",\"line\":1,\"score\":1.5}]}", "");
            }
            if (args.size() >= 2 && "sources".equals(args.get(0)) && "pull".equals(args.get(1))) {
                boolean applied = args.contains("--yes");
                return new HarnessSourcesWebService.CommandOutcome(0,
                        "{\"ok\":true,\"direction\":\"pull\",\"source\":\"team-r2\",\"dryRun\":" + !applied + ",\"itemCount\":3,\"items\":[]}", "");
            }
            return new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true}", "");
        }, temp);

        // Seed one blob store config to verify zero-secret listing.
        BlobStoreConfig bcfg = new BlobStoreConfig();
        BlobStoreConfig.StoreEntry entry = new BlobStoreConfig.StoreEntry();
        entry.provider = BlobStoreConfig.PROVIDER_FILESYSTEM;
        entry.localPath = temp.resolve("blobs").toString();
        bcfg.stores.put("team-r2", entry);
        bcfg.save(BlobStoreConfig.configFile(temp));

        HarnessSourcesController controller = new HarnessSourcesController(service);

        ObjectNode status = controller.status();
        assertTrue(status.path("ok").asBoolean());
        assertEquals(9, status.path("availableComponents").size());
        assertEquals(7, status.path("availableTypes").size());
        assertTrue(status.path("availableTypes").toString().contains("github-repo"));

        ObjectNode search = controller.search("needle", "memories,transcripts", "all", true, 25);
        assertEquals(1, search.path("hitCount").asInt());
        assertTrue(captured.get(captured.size() - 1).contains("--components"));

        ObjectNode pullPreview = controller.pull("team-r2",
                new HarnessSourcesController.TransferRequest(List.of("memories", "transcripts"), List.of(), false));
        assertTrue(pullPreview.path("dryRun").asBoolean());
        assertFalse(captured.get(captured.size() - 1).contains("--yes"));

        ObjectNode pullApply = controller.pull("team-r2",
                new HarnessSourcesController.TransferRequest(List.of("memories"), List.of("rule.md"), true));
        assertFalse(pullApply.path("dryRun").asBoolean());
        assertTrue(captured.get(captured.size() - 1).contains("--yes"));
        assertTrue(captured.get(captured.size() - 1).contains("--paths"));

        // Write creates temp file and passes --file + --yes to CLI.
        ObjectNode written = controller.writeItem("team-r2",
                new HarnessSourcesController.WriteItemRequest("memories", "note.md", "# Note\nHello\n"));
        assertTrue(written.path("ok").asBoolean());
        List<String> writeArgs = captured.get(captured.size() - 1);
        assertTrue(writeArgs.contains("--file"));
        assertTrue(writeArgs.contains("--yes"));

        // Connect peer with autoAttachSource=true runs both peer add and sources add.
        int beforePeer = captured.size();
        ObjectNode peerAdded = controller.addPeer(new HarnessSourcesController.AddPeerRequest(
                "gpu-box", "tls://10.0.0.5:7337", "abcdef1234", "/home/u/.kompile/peer/gpu.token", true));
        assertTrue(peerAdded.path("ok").asBoolean());
        assertEquals(beforePeer + 2, captured.size());
        assertEquals("peer", captured.get(beforePeer).get(0));
        assertEquals("sources", captured.get(beforePeer + 1).get(0));

        // Zero-config peer connect (omitting fingerprint & tokenFile) delegates cleanly for TLS auto-pull.
        int beforeAutoPeer = captured.size();
        ObjectNode autoPeerAdded = controller.addPeer(new HarnessSourcesController.AddPeerRequest(
                "bazzite", "tls://192.168.1.42:7337", null, null, false));
        assertTrue(autoPeerAdded.path("ok").asBoolean());
        List<String> autoPeerArgs = captured.get(beforeAutoPeer);
        assertEquals(List.of("peer", "add", "bazzite", "--address", "tls://192.168.1.42:7337", "--yes"), autoPeerArgs);

        // LAN peer discovery delegates to `kompile peer discover`.
        ObjectNode discoveredPeers = controller.discoverPeers(1000);
        assertTrue(discoveredPeers.path("ok").asBoolean());
        assertEquals(List.of("peer", "discover", "--timeout-ms", "1000"), captured.get(captured.size() - 1));

        // Blob stores listed cleanly with zero secrets.
        ObjectNode stores = controller.listBlobStores();
        assertEquals(1, stores.path("count").asInt());
        assertEquals("team-r2", stores.path("stores").get(0).path("name").asText());

        // Paginated items listing forwards offset, limit, and query to CLI.
        controller.listItems("local", "transcripts", "", "sess", 20, 50);
        List<String> itemArgs = captured.get(captured.size() - 1);
        assertTrue(itemArgs.contains("--offset"));
        assertTrue(itemArgs.contains("20"));
        assertTrue(itemArgs.contains("--limit"));
        assertTrue(itemArgs.contains("50"));
        assertTrue(itemArgs.contains("--query"));
        assertTrue(itemArgs.contains("sess"));

        // Add/test/remove blob store delegates to kompile blob-store CLI.
        int beforeBlob = captured.size();
        ObjectNode blobAdded = controller.addBlobStore(new HarnessSourcesController.AddBlobStoreRequest(
                "local-fs", "filesystem", temp.resolve("fs-blobs").toString(),
                null, null, null, null, null, null, false, false, true));
        assertTrue(blobAdded.path("ok").asBoolean());
        assertEquals(beforeBlob + 2, captured.size());
        assertEquals("blob-store", captured.get(beforeBlob).get(0));
        assertEquals("add", captured.get(beforeBlob).get(1));
        assertEquals("sources", captured.get(beforeBlob + 1).get(0));
        assertTrue(controller.testBlobStore("local-fs").path("ok").asBoolean());
        assertTrue(controller.removeBlobStore("local-fs").path("ok").asBoolean());

        // Validation guards reject bad component names, bad peer addresses, and bad source names.
        assertThrows(ResponseStatusException.class,
                () -> controller.listItems("team-r2", "credentials", null, null, 0, 100));
        assertThrows(ResponseStatusException.class,
                () -> controller.addPeer(new HarnessSourcesController.AddPeerRequest(
                        "bad", "http://plain:7337", "fp", "/tmp/t", false)));
        assertThrows(ResponseStatusException.class,
                () -> controller.addBlobStore(new HarnessSourcesController.AddBlobStoreRequest(
                        "bad", "ftp", null, null, null, null, null, null, null, false, false, false)));
        assertThrows(ResponseStatusException.class,
                () -> controller.removeSource("../bad"));
    }

    @Test
    void managesPeerListenerStartStatusAndStopWithValidation() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean listening = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean initialized = new java.util.concurrent.atomic.AtomicBoolean(false);
        List<List<String>> launchedArgs = new ArrayList<>();
        Path logFile = temp.resolve("logs/peer-listener.log");

        HarnessSourcesWebService service = new HarnessSourcesWebService(
                (args, timeout) -> {
                    if (args.size() >= 2 && "peer".equals(args.get(0)) && "local_status".equals(args.get(1))) {
                        String body = listening.get()
                                ? "{\"ok\":true,\"listening\":true,\"external\":true,\"pid\":" + ProcessHandle.current().pid()
                                + ",\"bind\":\"0.0.0.0\",\"port\":7337,\"localIdentityInitialized\":true,\"logFile\":\"" + logFile + "\"}"
                                : "{\"ok\":true,\"listening\":false,\"localIdentityInitialized\":" + initialized.get() + "}";
                        return new HarnessSourcesWebService.CommandOutcome(0, body, "");
                    }
                    if (args.size() >= 2 && "peer".equals(args.get(0)) && "init".equals(args.get(1))) {
                        initialized.set(true);
                        return new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true,\"fingerprint\":\"abc123\"}", "");
                    }
                    if (args.size() >= 2 && "peer".equals(args.get(0)) && "stop".equals(args.get(1))) {
                        listening.set(false);
                        return new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true,\"stopped\":true,\"note\":\"Stopped.\"}", "");
                    }
                    return new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true}", "");
                },
                (cliArgs, log) -> {
                    launchedArgs.add(List.copyOf(cliArgs));
                    java.nio.file.Files.createDirectories(log.getParent());
                    java.nio.file.Files.writeString(log, "Peer listener started on 0.0.0.0:7337\n");
                    Path stateFile = temp.resolve("peer/listener.json");
                    java.nio.file.Files.createDirectories(stateFile.getParent());
                    java.nio.file.Files.writeString(stateFile, "{\"pid\":" + ProcessHandle.current().pid() + ",\"port\":7337}");
                    listening.set(true);
                    return null;
                },
                temp);

        HarnessSourcesController controller = new HarnessSourcesController(service);

        ObjectNode before = controller.peerListenerStatus();
        assertFalse(before.path("listening").asBoolean());
        assertTrue(before.path("availableListenerComponents").size() >= 8);

        // Rejects secret families like credentials and invalid ports/hosts.
        assertThrows(ResponseStatusException.class, () -> controller.startPeerListener(
                new HarnessSourcesController.StartPeerListenerRequest(
                        "127.0.0.1", 7337, List.of("credentials"), null, true, false, false, false, true, true)));
        assertThrows(ResponseStatusException.class, () -> controller.startPeerListener(
                new HarnessSourcesController.StartPeerListenerRequest(
                        "127.0.0.1", 99999, List.of("memories"), null, true, false, false, false, true, true)));

        // Starts cleanly, auto-initializing TLS identity and returning log tail.
        ObjectNode started = controller.startPeerListener(
                new HarnessSourcesController.StartPeerListenerRequest(
                        "0.0.0.0", 7337, List.of("memories", "transcripts"), null, true, true, false, false, true, true));
        assertTrue(started.path("listening").asBoolean());
        assertEquals(7337, started.path("port").asInt());
        assertTrue(started.path("logTail").asText().contains("Peer listener started"));
        assertEquals(1, launchedArgs.size());
        assertTrue(launchedArgs.get(0).contains("--allow-artifacts"));
        assertTrue(launchedArgs.get(0).contains("--yes"));

        // Stop delegates cleanly.
        ObjectNode stopped = controller.stopPeerListener();
        assertTrue(stopped.path("stopped").asBoolean());
        assertFalse(stopped.path("listening").asBoolean());
    }

    @Test
    void surfacesConciseCliErrorMessageInsteadOfOpaqueBadGateway() {
        HarnessSourcesWebService failingService = new HarnessSourcesWebService(
                (args, timeout) -> new HarnessSourcesWebService.CommandOutcome(
                        1,
                        "",
                        "Dec 01, 2026 7:50:00 AM ai.kompile.utils.NativeLibraryResolver resolve\n"
                                + "WARNING: KOMPILE_NATIVE_LIB_DIR=/home/u/.kompile/lib but no native libs found there\n"
                                + "java.io.IOException: Authentication rejected.\n"
                                + "\tat ai.kompile.cli.main.sync.PeerConnection.probeDiscovery(PeerConnection.java:103)\n"),
                temp);
        HarnessSourcesController controller = new HarnessSourcesController(failingService);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> controller.addPeer(new HarnessSourcesController.AddPeerRequest(
                        "bazzite", "tls://192.168.1.204:7337", null, null, false)));
        assertEquals(502, ex.getStatusCode().value());
        assertEquals("Authentication rejected.", ex.getReason());

        var response = controller.handleStatusException(ex);
        assertEquals(502, response.getStatusCode().value());
        assertNotNull(response.getBody());
        assertFalse(response.getBody().path("ok").asBoolean());
        assertEquals("Authentication rejected.", response.getBody().path("message").asText());
        assertEquals("Authentication rejected.", response.getBody().path("error").asText());
    }

    @Test
    void shutdownManagedListenerTerminatesChildProcessLaunchedByWebHarness() throws Exception {
        Process dummyChild = new ProcessBuilder("sleep", "30").start();
        try {
            HarnessSourcesWebService service = new HarnessSourcesWebService(
                    (args, timeout) -> {
                        if (args.size() >= 2 && "peer".equals(args.get(0)) && "local_status".equals(args.get(1))) {
                            boolean up = dummyChild.isAlive() && java.nio.file.Files.isRegularFile(temp.resolve("peer/listener.json"));
                            return new HarnessSourcesWebService.CommandOutcome(0,
                                    "{\"ok\":true,\"listening\":" + up + ",\"localIdentityInitialized\":true,\"pid\":" + dummyChild.pid() + ",\"port\":7337}", "");
                        }
                        return new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true}", "");
                    },
                    (cliArgs, log) -> {
                        Path stateFile = temp.resolve("peer/listener.json");
                        java.nio.file.Files.createDirectories(stateFile.getParent());
                        java.nio.file.Files.writeString(stateFile, "{\"pid\":" + dummyChild.pid() + ",\"port\":7337}");
                        return dummyChild;
                    },
                    temp);

            service.startPeerListener("0.0.0.0", 7337, List.of("skills"), null, true, false, false, false, true, true);
            assertTrue(dummyChild.isAlive());

            service.shutdownManagedListener();
            assertFalse(dummyChild.isAlive(), "Child peer listener process must be terminated on web harness shutdown");
        } finally {
            if (dummyChild.isAlive()) dummyChild.destroyForcibly();
        }
    }

    @Test
    void reconnectPeersEndpointForwardsOptionalPeerName() {
        List<List<String>> captured = new ArrayList<>();
        HarnessSourcesWebService service = new HarnessSourcesWebService(
                (args, timeout) -> {
                    captured.add(List.copyOf(args));
                    return new HarnessSourcesWebService.CommandOutcome(0,
                            "{\"ok\":true,\"attempted\":1,\"connected\":1,\"failed\":0,\"peers\":[]}", "");
                },
                temp);
        HarnessSourcesController controller = new HarnessSourcesController(service);

        ObjectNode allRes = controller.reconnectPeers(null);
        assertTrue(allRes.path("ok").asBoolean());
        assertEquals(List.of("peer", "reconnect"), captured.get(0));

        ObjectNode oneRes = controller.reconnectPeers("gpu-box");
        assertTrue(oneRes.path("ok").asBoolean());
        assertEquals(List.of("peer", "reconnect", "gpu-box"), captured.get(1));
    }

    @Test
    void inspectsAndTransfersPeerArtifactsAndPluginsWithValidation() {
        List<List<String>> captured = new ArrayList<>();
        HarnessSourcesWebService service = new HarnessSourcesWebService(
                (args, timeout) -> {
                    captured.add(List.copyOf(args));
                    if (args.size() >= 2 && "peer".equals(args.get(0)) && "artifacts".equals(args.get(1))) {
                        return new HarnessSourcesWebService.CommandOutcome(0,
                                "{\"ok\":true,\"peer\":\"gpu\",\"local\":{\"platform\":\"linux-x86_64\",\"backendProfile\":\"cpu\",\"installedFamilies\":[],\"installedBackends\":[],\"installedPlugins\":[],\"files\":[]},"
                                        + "\"remote\":{\"platform\":\"linux-x86_64\",\"backendProfile\":\"cuda-12.9\",\"allowArtifacts\":true,\"installedFamilies\":[\"local-runtime\",\"plugins\"],\"installedBackends\":[\"cuda-12.9\"],\"installedPlugins\":[\"hello@1.0.0\"],\"files\":[]},"
                                        + "\"availableFamilies\":[\"local-runtime\",\"backend-libs\",\"plugins\"]}", "");
                    }
                    return new HarnessSourcesWebService.CommandOutcome(0,
                            "{\"ok\":true,\"dryRun\":false,\"artifacts\":{\"direction\":\"pull\",\"strategy\":\"DIRECT_COPY\",\"items\":[{\"family\":\"local-runtime\",\"dest\":\"lib/kompile-local-runtime.jar\"}]}}", "");
                },
                temp);
        HarnessSourcesController controller = new HarnessSourcesController(service);

        ObjectNode probed = controller.peerArtifacts("gpu");
        assertTrue(probed.path("ok").asBoolean());
        assertEquals("cuda-12.9", probed.path("remote").path("backendProfile").asText());
        assertEquals(List.of("peer", "artifacts", "gpu"), captured.get(0));

        ObjectNode pulled = controller.transferPeerArtifacts("gpu",
                new HarnessSourcesController.PeerArtifactTransferRequest(
                        "pull", List.of("local-runtime", "plugins"), "cuda-12.9", true));
        assertTrue(pulled.path("ok").asBoolean());
        assertEquals(List.of("peer", "sync", "gpu", "--artifacts", "local-runtime,plugins",
                "--artifacts-only", "--direction", "pull", "--backend", "cuda-12.9", "--apply", "--yes"),
                captured.get(1));

        // Validation guards reject bad direction and unknown artifact family.
        assertThrows(ResponseStatusException.class, () -> controller.transferPeerArtifacts("gpu",
                new HarnessSourcesController.PeerArtifactTransferRequest("sideways", List.of("plugins"), "auto", false)));
        assertThrows(ResponseStatusException.class, () -> controller.transferPeerArtifacts("gpu",
                new HarnessSourcesController.PeerArtifactTransferRequest("pull", List.of("../secret"), "auto", false)));
        assertThrows(ResponseStatusException.class, () -> controller.transferPeerArtifacts("gpu",
                new HarnessSourcesController.PeerArtifactTransferRequest("push", List.of(), "auto", false)));
    }

    @Test
    void listsCatalogAndInstallsArtifactsFromSourceWithValidation() {
        List<List<String>> captured = new ArrayList<>();
        HarnessSourcesWebService service = new HarnessSourcesWebService(
                (args, timeout) -> {
                    captured.add(List.copyOf(args));
                    if (args.size() >= 2 && "sources".equals(args.get(0)) && "catalog".equals(args.get(1))) {
                        return new HarnessSourcesWebService.CommandOutcome(0,
                                "{\"ok\":true,\"source\":\"team-s3\",\"sourceType\":\"blob-store\",\"sourceRef\":\"r2\",\"writable\":true,"
                                        + "\"kind\":\"extension\",\"localPlatform\":\"linux-x86_64\",\"localBackendProfile\":\"cuda-12.9\",\"count\":1,"
                                        + "\"availableKinds\":[\"local-runtime\",\"backend-libs\",\"extension\",\"distribution\"],"
                                        + "\"items\":[{\"id\":\"hello-ext-1.0.0\",\"kind\":\"extension\",\"name\":\"hello-ext\",\"version\":\"1.0.0\","
                                        + "\"platform\":\"any\",\"backend\":\"any\",\"size\":1024,\"compatible\":true}]}", "");
                    }
                    return new HarnessSourcesWebService.CommandOutcome(0,
                            "{\"ok\":true,\"source\":\"team-s3\",\"dryRun\":false,\"sha256Verified\":true,"
                                    + "\"artifact\":{\"id\":\"hello-ext-1.0.0\",\"kind\":\"extension\"},\"message\":\"Installed extension hello-ext\"}", "");
                },
                temp);
        HarnessSourcesController controller = new HarnessSourcesController(service);

        assertTrue(HarnessSourcesWebService.AVAILABLE_TYPES.contains("github-releases"));

        ObjectNode cat = controller.sourceCatalog("team-s3", "extension");
        assertTrue(cat.path("ok").asBoolean());
        assertEquals(1, cat.path("count").asInt());
        assertEquals(List.of("sources", "catalog", "team-s3", "--kind", "extension", "--json"), captured.get(0));

        ObjectNode installed = controller.installFromSource("team-s3",
                new HarnessSourcesController.InstallFromSourceRequest("hello-ext-1.0.0", "extension", "cuda-12.9", true, true));
        assertTrue(installed.path("ok").asBoolean());
        assertTrue(installed.path("sha256Verified").asBoolean());
        assertEquals(List.of("sources", "install", "team-s3", "--artifact", "hello-ext-1.0.0",
                        "--kind", "extension", "--backend", "cuda-12.9", "--replace", "--yes", "--json"),
                captured.get(1));

        // Validation guards reject bad kind and traversal backend.
        assertThrows(ResponseStatusException.class, () -> controller.sourceCatalog("team-s3", "not-a-kind"));
        assertThrows(ResponseStatusException.class, () -> controller.installFromSource("team-s3",
                new HarnessSourcesController.InstallFromSourceRequest("id", "local-runtime", "../etc", false, false)));
    }

    @Test
    void localModelsAndPeerModelsEndpointsForwardCliArgsAndValidateInputs() {
        List<List<String>> captured = new ArrayList<>();
        List<Integer> timeouts = new ArrayList<>();
        HarnessSourcesWebService service = new HarnessSourcesWebService(
                (args, timeout) -> {
                    captured.add(List.copyOf(args));
                    timeouts.add(timeout);
                    return new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true,\"count\":1}", "");
                },
                temp);
        HarnessSourcesController controller = new HarnessSourcesController(service);

        assertTrue(controller.localModelsStatus().path("ok").asBoolean());
        assertEquals(List.of("local-models", "status", "--json"), captured.get(0));

        assertTrue(controller.localModelsList().path("ok").asBoolean());
        assertEquals(List.of("local-models", "list", "--json"), captured.get(1));

        assertTrue(controller.searchHuggingFaceModels("Qwen2.5", true, 15).path("ok").asBoolean());
        assertEquals(List.of("local-models", "search", "Qwen2.5", "--limit", "15", "--json"), captured.get(2));

        assertTrue(controller.downloadLocalModel(
                new HarnessSourcesController.LocalModelDownloadRequest("Qwen/Qwen2.5-0.5B-Instruct-GGUF", "main"))
                .path("ok").asBoolean());
        assertEquals(List.of("local-models", "download", "Qwen/Qwen2.5-0.5B-Instruct-GGUF", "--revision", "main", "--json"),
                captured.get(3));
        assertEquals(0, timeouts.get(3), "downloadLocalModel must not impose an arbitrary wall-clock timeout");

        assertTrue(controller.startLocalModel(
                new HarnessSourcesController.LocalModelStartRequest("Qwen/Qwen2.5-0.5B-Instruct-GGUF", 8092, false))
                .path("ok").asBoolean());
        assertEquals(List.of("local-models", "start", "Qwen/Qwen2.5-0.5B-Instruct-GGUF", "--port", "8092", "--json"),
                captured.get(4));
        assertEquals(0, timeouts.get(4), "startLocalModel must not impose an arbitrary 600s timeout");

        assertTrue(controller.stopLocalModel(
                new HarnessSourcesController.LocalModelActionRequest("Qwen/Qwen2.5-0.5B-Instruct-GGUF"))
                .path("ok").asBoolean());
        assertEquals(List.of("local-models", "stop", "Qwen/Qwen2.5-0.5B-Instruct-GGUF", "--json"), captured.get(5));

        assertTrue(controller.removeLocalModel(
                new HarnessSourcesController.LocalModelActionRequest("Qwen/Qwen2.5-0.5B-Instruct-GGUF"))
                .path("ok").asBoolean());
        assertEquals(List.of("local-models", "remove", "Qwen/Qwen2.5-0.5B-Instruct-GGUF", "--yes", "--json"), captured.get(6));

        assertTrue(controller.peerModels("gpu-box").path("ok").asBoolean());
        assertEquals(List.of("local-models", "peers", "gpu-box", "--json"), captured.get(7));

        assertTrue(controller.inspectHuggingFaceModel("unsloth/Qwen3.8-Flash-Next-GGUF", "main").path("ok").asBoolean());
        assertEquals(List.of("local-models", "inspect", "unsloth/Qwen3.8-Flash-Next-GGUF", "--revision", "main", "--json"),
                captured.get(8));

        assertTrue(controller.downloadLocalModel(
                new HarnessSourcesController.LocalModelDownloadRequest(
                        "unsloth/Qwen3.8-Flash-Next-GGUF", "main", "UD-Q2_K_XL"))
                .path("ok").asBoolean());
        assertEquals(List.of(
                "local-models", "download", "unsloth/Qwen3.8-Flash-Next-GGUF",
                "--revision", "main", "--quant", "UD-Q2_K_XL", "--json"),
                captured.get(9));

        assertTrue(controller.stopAllLocalModels().path("ok").asBoolean());
        assertEquals(List.of("local-models", "stop", "--all", "--json"), captured.get(10));

        assertTrue(controller.updateLocalModelsConfig(
                new HarnessSourcesController.LocalModelRuntimeConfigRequest(
                        null, null, null, null, false,
                        "4", null, null, null, null, null, null, null, null, null,
                        null, null, null, null, "15", "1"))
                .path("ok").asBoolean());
        List<String> configArgs = captured.get(11);
        assertEquals(List.of(
                "local-models", "config",
                "--max-streams", "4",
                "--idle-unload-minutes", "15",
                "--max-resident-servers", "1",
                "--json"), configArgs);

        // Validation guards
        assertThrows(ResponseStatusException.class, () -> controller.inspectHuggingFaceModel("not-a-repo-id", null));
        assertThrows(ResponseStatusException.class, () -> controller.downloadLocalModel(
                new HarnessSourcesController.LocalModelDownloadRequest("not-a-repo-id", null)));
        assertThrows(ResponseStatusException.class, () -> controller.startLocalModel(
                new HarnessSourcesController.LocalModelStartRequest("m", 99999, false)));
    }

    @Test
    void localModelsDiagnosticsEndpointsForwardFlagsAndValidateInputs() {
        List<List<String>> captured = new ArrayList<>();
        HarnessSourcesWebService service = new HarnessSourcesWebService(
                (args, timeout) -> {
                    captured.add(List.copyOf(args));
                    return new HarnessSourcesWebService.CommandOutcome(0,
                            "{\"ok\":true,\"diagnostics\":{\"dspDiagnostics\":\"ALL\",\"dspDiagnosticsLevel\":\"full\",\"tritonVerbose\":true}}", "");
                },
                temp);
        HarnessSourcesController controller = new HarnessSourcesController(service);

        assertTrue(controller.localModelsDiagnostics().path("ok").asBoolean());
        assertEquals(List.of("local-models", "diagnostics", "--json"), captured.get(0));

        ObjectNode updated = controller.updateLocalModelsDiagnostics(
                new HarnessSourcesController.LocalModelDiagnosticsRequest(
                        "GRAPH_REPLAY,SEGMENT", "full", true, true, false, true, true, false));
        assertTrue(updated.path("ok").asBoolean());
        assertEquals(List.of(
                "local-models", "diagnostics",
                "--dsp-diagnostics=GRAPH_REPLAY,SEGMENT",
                "--dsp-level=full",
                "--op-timing=true",
                "--triton-verbose=true",
                "--debug=false",
                "--verbose=true",
                "--javacpp-debug=true",
                "--json"), captured.get(1));

        ObjectNode withLogLevel = controller.updateLocalModelsDiagnostics(
                new HarnessSourcesController.LocalModelDiagnosticsRequest(
                        "COMPILE,TIMING,PHASE", "full", false, false, false, false, false, false, "info"));
        assertTrue(withLogLevel.path("ok").asBoolean());
        assertEquals(List.of(
                "local-models", "diagnostics",
                "--dsp-diagnostics=COMPILE,TIMING,PHASE",
                "--dsp-level=full",
                "--op-timing=false",
                "--triton-verbose=false",
                "--debug=false",
                "--verbose=false",
                "--javacpp-debug=false",
                "--log-level=INFO",
                "--json"), captured.get(2));

        ObjectNode reset = controller.updateLocalModelsDiagnostics(
                new HarnessSourcesController.LocalModelDiagnosticsRequest(
                        null, null, null, null, null, null, null, true));
        assertTrue(reset.path("ok").asBoolean());
        assertEquals(List.of("local-models", "diagnostics", "--reset", "--json"), captured.get(3));

        // Validation guards
        assertThrows(ResponseStatusException.class, () -> controller.updateLocalModelsDiagnostics(
                new HarnessSourcesController.LocalModelDiagnosticsRequest(
                        "ALL;evil", "full", null, null, null, null, null, false)));
        assertThrows(ResponseStatusException.class, () -> controller.updateLocalModelsDiagnostics(
                new HarnessSourcesController.LocalModelDiagnosticsRequest(
                        "ALL", "bogus", null, null, null, null, null, false)));
        assertThrows(ResponseStatusException.class, () -> controller.updateLocalModelsDiagnostics(
                new HarnessSourcesController.LocalModelDiagnosticsRequest(
                        "ALL", "full", null, null, null, null, null, false, "TRACE")));
    }

    @Test
    void forwardsDefaultWriteForOnAddAndConfigureSourceAndClearsWithNone() {
        List<List<String>> captured = new ArrayList<>();
        HarnessSourcesWebService service = new HarnessSourcesWebService(
                (args, timeout) -> {
                    captured.add(List.copyOf(args));
                    return new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true}", "");
                },
                temp);
        HarnessSourcesController controller = new HarnessSourcesController(service);

        ObjectNode added = controller.addSource(new HarnessSourcesController.AddSourceRequest(
                "fedora", "peer", "fedora", "read-write", List.of("memories", "transcripts"),
                10, null, true, List.of("memories", "transcripts"), "Primary box"));
        assertTrue(added.path("ok").asBoolean());
        assertTrue(captured.get(0).contains("default_write_for=memories,transcripts"),
                "Expected default_write_for in add args: " + captured.get(0));

        ObjectNode updated = controller.configureSource("fedora", new HarnessSourcesController.ConfigureSourceRequest(
                null, null, null, null, null, null, List.of("memories")));
        assertTrue(updated.path("ok").asBoolean());
        assertTrue(captured.get(1).contains("default_write_for=memories"),
                "Expected default_write_for=memories in config args: " + captured.get(1));

        ObjectNode cleared = controller.configureSource("fedora", new HarnessSourcesController.ConfigureSourceRequest(
                null, null, null, null, null, null, List.of()));
        assertTrue(cleared.path("ok").asBoolean());
        assertTrue(captured.get(2).contains("default_write_for=none"),
                "Expected default_write_for=none when clearing overrides: " + captured.get(2));
    }

    @Test
    void projectDirectoryScopesEverySourcesCommandAndGithubRepoForwardsTheCredentialName() throws Exception {
        List<List<String>> captured = new ArrayList<>();
        HarnessSourcesWebService service = new HarnessSourcesWebService(
                (args, timeout) -> {
                    captured.add(List.copyOf(args));
                    return new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true}", "");
                },
                temp);
        Path project = Files.createDirectories(temp.resolve("proj"));
        String dir = project.toString();

        service.withProject(dir, () -> service.addSource("team", "github-repo", "acme/team@main:.kompile",
                null, null, null, null, null, null, null, "work"));
        assertEquals(List.of("sources", "--project", dir, "add", "team", "type=github-repo",
                "ref=acme/team@main:.kompile", "--json", "credential=work"), captured.get(0));

        service.withProject(dir, service::status);
        assertEquals(List.of("sources", "--project", dir, "status", "--json"), captured.get(1));
        service.status();
        assertEquals(List.of("sources", "status", "--json"), captured.get(2), "scoping ends with the call");
        service.withProject(dir, service::listPeers);
        assertFalse(captured.get(3).contains("--project"), "only sources commands are project-scoped: " + captured.get(3));

        assertThrows(IllegalArgumentException.class, () -> service.withProject("relative/dir", service::status));
        assertThrows(IllegalArgumentException.class,
                () -> service.withProject(temp.resolve("missing").toString(), service::status));
        assertThrows(IllegalArgumentException.class, () -> service.addSource("team", "github-repo", "acme/team",
                null, null, null, null, null, null, null, "../escape"));

        HarnessSourcesController controller = new HarnessSourcesController(service);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/agents/chat/sources");
        request.setParameter(HarnessSourcesController.PROJECT_PARAM, dir);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            controller.status();
            assertEquals(List.of("sources", "--project", dir, "status", "--json"), captured.get(captured.size() - 1));

            request.setParameter(HarnessSourcesController.PROJECT_PARAM, "relative/dir");
            ResponseStatusException bad = assertThrows(ResponseStatusException.class, controller::status);
            assertEquals(400, bad.getStatusCode().value());
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test
    void localModelDownloadJobsStreamNdjsonProgressDeduplicateAndCancel() throws Exception {
        List<List<String>> launchedArgs = new ArrayList<>();
        java.io.PipedOutputStream pipeOut = new java.io.PipedOutputStream();
        java.io.PipedInputStream pipeIn = new java.io.PipedInputStream(pipeOut);
        java.util.concurrent.CountDownLatch allowExit = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean destroyed = new java.util.concurrent.atomic.AtomicBoolean(false);

        HarnessSourcesWebService service = new HarnessSourcesWebService(
                (args, timeout) -> new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true}", ""),
                temp);
        service.setStreamingLauncher(args -> {
            launchedArgs.add(List.copyOf(args));
            return new Process() {
                @Override public java.io.OutputStream getOutputStream() { return java.io.OutputStream.nullOutputStream(); }
                @Override public java.io.InputStream getInputStream() { return pipeIn; }
                @Override public java.io.InputStream getErrorStream() { return java.io.InputStream.nullInputStream(); }
                @Override public int waitFor() throws InterruptedException { allowExit.await(); return destroyed.get() ? 143 : 0; }
                @Override public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
                    return allowExit.await(timeout, unit);
                }
                @Override public int exitValue() { return destroyed.get() ? 143 : 0; }
                @Override public void destroy() {
                    destroyed.set(true);
                    try { pipeOut.close(); } catch (java.io.IOException ignored) { }
                    allowExit.countDown();
                }
                @Override public boolean isAlive() { return allowExit.getCount() > 0; }
            };
        });
        HarnessSourcesController controller = new HarnessSourcesController(service);

        ObjectNode started = controller.startLocalModelDownload(
                new HarnessSourcesController.LocalModelDownloadRequest("Qwen/Qwen2.5-0.5B-Instruct-GGUF", "main"));
        assertTrue(started.path("ok").asBoolean());
        String jobId = started.path("jobId").asText();
        assertFalse(jobId.isBlank());
        assertTrue(started.path("active").asBoolean());
        assertEquals("Qwen/Qwen2.5-0.5B-Instruct-GGUF", started.path("repository").asText());

        // Second start for same repo deduplicates to existing active job
        ObjectNode deduped = controller.startLocalModelDownload(
                new HarnessSourcesController.LocalModelDownloadRequest("Qwen/Qwen2.5-0.5B-Instruct-GGUF", null));
        assertEquals(jobId, deduped.path("jobId").asText());
        assertTrue(deduped.path("alreadyRunning").asBoolean());

        // Emit NDJSON progress lines and verify snapshot reflects real byte counts
        pipeOut.write(("{\"type\":\"progress\",\"repository\":\"Qwen/Qwen2.5-0.5B-Instruct-GGUF\","
                + "\"phase\":\"downloading\",\"fileName\":\"qwen2.5-0.5b-q4_k_m.gguf\","
                + "\"bytesDownloaded\":500000,\"totalBytes\":1000000,\"fileBytesDownloaded\":500000,"
                + "\"fileTotalBytes\":1000000,\"fileIndex\":1,\"totalFiles\":2,"
                + "\"percent\":50.0,\"bytesPerSecond\":250000,\"message\":\"Downloading qwen2.5-0.5b-q4_k_m.gguf\"}\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        pipeOut.flush();

        long deadline = System.currentTimeMillis() + 3000L;
        ObjectNode mid = null;
        while (System.currentTimeMillis() < deadline) {
            mid = service.getLocalModelDownload(jobId);
            if (mid != null && mid.path("bytesDownloaded").asLong(0L) == 500_000L) break;
            Thread.sleep(25L);
        }
        assertNotNull(mid);
        assertEquals("downloading", mid.path("status").asText());
        assertEquals("qwen2.5-0.5b-q4_k_m.gguf", mid.path("fileName").asText());
        assertEquals(500_000L, mid.path("bytesDownloaded").asLong());
        assertEquals(1_000_000L, mid.path("totalBytes").asLong());
        assertEquals(50.0, mid.path("percent").asDouble(), 0.1);
        assertEquals(250_000L, mid.path("bytesPerSecond").asLong());
        assertEquals(1, mid.path("fileIndex").asInt());
        assertEquals(2, mid.path("totalFiles").asInt());

        // Emit completion and close stdout
        pipeOut.write(("{\"type\":\"complete\",\"ok\":true,\"repository\":\"Qwen/Qwen2.5-0.5B-Instruct-GGUF\","
                + "\"directory\":\"/tmp/model\",\"sizeBytes\":1000000,\"message\":\"Downloaded\"}\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        pipeOut.flush();
        pipeOut.close();
        allowExit.countDown();

        deadline = System.currentTimeMillis() + 3000L;
        ObjectNode done = null;
        while (System.currentTimeMillis() < deadline) {
            done = service.getLocalModelDownload(jobId);
            if (done != null && !done.path("active").asBoolean(true)) break;
            Thread.sleep(25L);
        }
        assertNotNull(done);
        assertEquals("completed", done.path("status").asText());
        assertEquals(100.0, done.path("percent").asDouble(), 0.1);
        assertFalse(done.path("active").asBoolean());
        assertEquals(1, launchedArgs.size());
        assertEquals(List.of("local-models", "download", "Qwen/Qwen2.5-0.5B-Instruct-GGUF",
                "--revision", "main", "--progress-jsonl", "--json"), launchedArgs.get(0));

        // Listing returns the job
        ObjectNode list = controller.listLocalModelDownloads();
        assertTrue(list.path("ok").asBoolean());
        assertEquals(1, list.path("count").asInt());

        // Invalid repo rejected with 400
        assertThrows(ResponseStatusException.class, () -> controller.startLocalModelDownload(
                new HarnessSourcesController.LocalModelDownloadRequest("invalid-repo", null)));

        // Verify cancellation terminates a running download job
        java.io.PipedOutputStream cancelPipeOut = new java.io.PipedOutputStream();
        java.io.PipedInputStream cancelPipeIn = new java.io.PipedInputStream(cancelPipeOut);
        java.util.concurrent.CountDownLatch cancelExit = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean cancelDestroyed = new java.util.concurrent.atomic.AtomicBoolean(false);
        service.setStreamingLauncher(args -> new Process() {
            @Override public java.io.OutputStream getOutputStream() { return java.io.OutputStream.nullOutputStream(); }
            @Override public java.io.InputStream getInputStream() { return cancelPipeIn; }
            @Override public java.io.InputStream getErrorStream() { return java.io.InputStream.nullInputStream(); }
            @Override public int waitFor() throws InterruptedException { cancelExit.await(); return 143; }
            @Override public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
                return cancelExit.await(timeout, unit);
            }
            @Override public int exitValue() { return 143; }
            @Override public void destroy() {
                cancelDestroyed.set(true);
                try { cancelPipeOut.close(); } catch (java.io.IOException ignored) { }
                cancelExit.countDown();
            }
            @Override public boolean isAlive() { return cancelExit.getCount() > 0; }
        });
        ObjectNode cJob = controller.startLocalModelDownload(
                new HarnessSourcesController.LocalModelDownloadRequest("Org/Cancel-Model", null));
        String cJobId = cJob.path("jobId").asText();
        ObjectNode cancelled = controller.cancelLocalModelDownload(cJobId);
        assertEquals("cancelled", cancelled.path("status").asText());
        assertFalse(cancelled.path("active").asBoolean());
    }

    @Test
    void streamingDownloadJobClearsStaleTotalBytesAcrossMultiShardTransition() throws Exception {
        java.io.PipedOutputStream pipeOut = new java.io.PipedOutputStream();
        java.io.PipedInputStream pipeIn = new java.io.PipedInputStream(pipeOut);
        java.util.concurrent.CountDownLatch allowExit = new java.util.concurrent.CountDownLatch(1);
        HarnessSourcesWebService service = new HarnessSourcesWebService(
                (args, timeout) -> new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true}", ""),
                temp);
        service.setStreamingLauncher(args -> new Process() {
            @Override public java.io.OutputStream getOutputStream() { return java.io.OutputStream.nullOutputStream(); }
            @Override public java.io.InputStream getInputStream() { return pipeIn; }
            @Override public java.io.InputStream getErrorStream() { return java.io.InputStream.nullInputStream(); }
            @Override public int waitFor() throws InterruptedException { allowExit.await(); return 0; }
            @Override public int exitValue() { return 0; }
            @Override public void destroy() { allowExit.countDown(); }
            @Override public boolean isAlive() { return allowExit.getCount() > 0; }
        });
        HarnessSourcesController controller = new HarnessSourcesController(service);

        ObjectNode started = controller.startLocalModelDownload(
                new HarnessSourcesController.LocalModelDownloadRequest("unsloth/Qwen4-35B-A3B-MLX-4bit", null));
        String jobId = started.path("jobId").asText();

        // Simulate an earlier probing file emitting small totalBytes (19.6 MB),
        // then shard 1/7 downloading 500 MB with unknown overall totalBytes.
        String line1 = "{\"type\":\"progress\",\"phase\":\"downloading\",\"fileName\":\"tokenizer.json\","
                + "\"bytesDownloaded\":19600000,\"totalBytes\":19600000,\"percent\":100.0}\n";
        String line2 = "{\"type\":\"progress\",\"phase\":\"downloading\",\"fileName\":\"model-00001-of-00007.safetensors\","
                + "\"fileBytesDownloaded\":500000000,\"fileTotalBytes\":2000000000,"
                + "\"bytesDownloaded\":519600000,\"fileIndex\":1,\"totalFiles\":7}\n";
        pipeOut.write((line1 + line2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        pipeOut.flush();

        ObjectNode snap = null;
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            snap = service.getLocalModelDownload(jobId);
            if ("model-00001-of-00007.safetensors".equals(snap.path("fileName").asText(""))) {
                break;
            }
            Thread.sleep(20);
        }
        assertNotNull(snap);
        assertEquals("model-00001-of-00007.safetensors", snap.path("fileName").asText());
        assertFalse(snap.has("totalBytes"), "stale 19.6MB totalBytes must be cleared when shard omits totalBytes");
        assertTrue(snap.path("percent").asDouble() > 0.0 && snap.path("percent").asDouble() < 15.0,
                "expected ~3.6% shard-interpolated progress for 25% of shard 1/7, got " + snap.path("percent").asDouble());

        pipeOut.close();
        allowExit.countDown();
    }

    @Test
    void streamingDownloadJobComputesPercentFromFileTotalWhenSingleFileOmitsOverallTotal() throws Exception {
        java.io.PipedOutputStream pipeOut = new java.io.PipedOutputStream();
        java.io.PipedInputStream pipeIn = new java.io.PipedInputStream(pipeOut);
        java.util.concurrent.CountDownLatch allowExit = new java.util.concurrent.CountDownLatch(1);
        HarnessSourcesWebService service = new HarnessSourcesWebService(
                (args, timeout) -> new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true}", ""),
                temp);
        service.setStreamingLauncher(args -> new Process() {
            @Override public java.io.OutputStream getOutputStream() { return java.io.OutputStream.nullOutputStream(); }
            @Override public java.io.InputStream getInputStream() { return pipeIn; }
            @Override public java.io.InputStream getErrorStream() { return java.io.InputStream.nullInputStream(); }
            @Override public int waitFor() throws InterruptedException { allowExit.await(); return 0; }
            @Override public int exitValue() { return 0; }
            @Override public void destroy() { allowExit.countDown(); }
            @Override public boolean isAlive() { return allowExit.getCount() > 0; }
        });
        HarnessSourcesController controller = new HarnessSourcesController(service);
        ObjectNode started = controller.startLocalModelDownload(
                new HarnessSourcesController.LocalModelDownloadRequest("org/single-file-model", null));
        String jobId = started.path("jobId").asText();

        String line = "{\"type\":\"progress\",\"phase\":\"downloading\",\"fileName\":\"model.safetensors\","
                + "\"fileBytesDownloaded\":250000000,\"fileTotalBytes\":1000000000,"
                + "\"bytesDownloaded\":250000000}\n";
        pipeOut.write(line.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        pipeOut.flush();

        ObjectNode snap = null;
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            snap = service.getLocalModelDownload(jobId);
            if ("model.safetensors".equals(snap.path("fileName").asText(""))) {
                break;
            }
            Thread.sleep(20);
        }
        assertNotNull(snap);
        assertEquals(1_000_000_000L, snap.path("fileTotalBytes").asLong());
        assertEquals(25.0, snap.path("percent").asDouble(), 0.1);

        pipeOut.close();
        allowExit.countDown();
    }

    @Test
    void streamingStartJobTracksConversionAndLoadStepsAndSupportsCancel() throws Exception {
        java.io.PipedOutputStream pipeOut = new java.io.PipedOutputStream();
        java.io.PipedInputStream pipeIn = new java.io.PipedInputStream(pipeOut);
        java.util.concurrent.CountDownLatch allowExit = new java.util.concurrent.CountDownLatch(1);
        List<List<String>> launchedArgs = new ArrayList<>();
        HarnessSourcesWebService service = new HarnessSourcesWebService(
                (args, timeout) -> new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true}", ""),
                temp);
        service.setStreamingLauncher(args -> {
            launchedArgs.add(args);
            return new Process() {
                @Override public java.io.OutputStream getOutputStream() { return java.io.OutputStream.nullOutputStream(); }
                @Override public java.io.InputStream getInputStream() { return pipeIn; }
                @Override public java.io.InputStream getErrorStream() { return java.io.InputStream.nullInputStream(); }
                @Override public int waitFor() throws InterruptedException { allowExit.await(); return 0; }
                @Override public int exitValue() { return 0; }
                @Override public void destroy() { allowExit.countDown(); }
                @Override public boolean isAlive() { return allowExit.getCount() > 0; }
            };
        });
        HarnessSourcesController controller = new HarnessSourcesController(service);

        ObjectNode started = controller.startLocalModelAsync(
                new HarnessSourcesController.LocalModelStartRequest("org/qwen-35b-gguf", null, false));
        assertTrue(started.path("ok").asBoolean());
        assertTrue(started.path("active").asBoolean());
        String jobId = started.path("jobId").asText();
        assertTrue(jobId.startsWith("start-"));

        // Deduplicates concurrent starts for the same model
        ObjectNode deduped = controller.startLocalModelAsync(
                new HarnessSourcesController.LocalModelStartRequest("org/qwen-35b-gguf", null, false));
        assertEquals(jobId, deduped.path("jobId").asText());
        assertTrue(deduped.path("alreadyRunning").asBoolean());

        String ev1 = "{\"type\":\"progress\",\"modelId\":\"org/qwen-35b-gguf\",\"phase\":\"converting\","
                + "\"message\":\"Converting org/qwen-35b-gguf to SameDiff (.sdz): saving archive to disk...\","
                + "\"detail\":\"Writing staged SameDiff (.sdz) archive (14.2 GB written)\","
                + "\"elapsedMs\":24000,\"bytesProcessed\":14200000000}\n";
        String ev2 = "{\"type\":\"progress\",\"modelId\":\"org/qwen-35b-gguf\",\"phase\":\"loading_model\","
                + "\"message\":\"Loading org/qwen-35b-gguf from disk...\","
                + "\"detail\":\"Loading model weights from disk: qwen.sdz (33.10 GB)\","
                + "\"elapsedMs\":5000}\n";
        String complete = "{\"type\":\"complete\",\"ok\":true,\"message\":\"Started local model server\",\"server\":{\"modelId\":\"org/qwen-35b-gguf\",\"port\":8095}}\n";
        pipeOut.write(ev1.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        pipeOut.flush();

        ObjectNode snap = null;
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            snap = service.getLocalModelStart(jobId);
            if ("converting".equals(snap.path("phase").asText(""))) break;
            Thread.sleep(20);
        }
        assertNotNull(snap);
        assertEquals("converting", snap.path("phase").asText());
        assertEquals(14_200_000_000L, snap.path("bytesProcessed").asLong());

        pipeOut.write((ev2 + complete).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        pipeOut.flush();
        pipeOut.close();
        allowExit.countDown();

        deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            snap = service.getLocalModelStart(jobId);
            if (!snap.path("active").asBoolean()) break;
            Thread.sleep(20);
        }
        assertNotNull(snap);
        assertEquals("completed", snap.path("status").asText());
        assertEquals("ready", snap.path("phase").asText());
        assertTrue(snap.path("steps").size() >= 2);
        assertEquals("converting", snap.path("steps").get(0).path("phase").asText());
        assertTrue(snap.path("steps").get(0).path("completed").asBoolean());
        assertEquals("loading_model", snap.path("steps").get(1).path("phase").asText());
        assertEquals(8095, snap.path("server").path("port").asInt());

        ObjectNode list = controller.listLocalModelStarts();
        assertEquals(1, list.path("count").asInt());
        assertTrue(launchedArgs.get(0).contains("--progress-jsonl"));

        // Verify cancel terminates an active start job
        java.util.concurrent.CountDownLatch cancelLatch = new java.util.concurrent.CountDownLatch(1);
        service.setStreamingLauncher(args -> new Process() {
            @Override public java.io.OutputStream getOutputStream() { return java.io.OutputStream.nullOutputStream(); }
            @Override public java.io.InputStream getInputStream() {
                return new java.io.InputStream() {
                    @Override public int read() throws java.io.IOException {
                        try { cancelLatch.await(); } catch (InterruptedException ignored) {}
                        return -1;
                    }
                };
            }
            @Override public java.io.InputStream getErrorStream() { return java.io.InputStream.nullInputStream(); }
            @Override public int waitFor() throws InterruptedException { cancelLatch.await(); return 143; }
            @Override public int exitValue() { return 143; }
            @Override public void destroy() { cancelLatch.countDown(); }
            @Override public boolean isAlive() { return cancelLatch.getCount() > 0; }
        });
        ObjectNode cancelStarted = controller.startLocalModelAsync(
                new HarnessSourcesController.LocalModelStartRequest("org/cancel-me", null, false));
        ObjectNode cancelled = controller.cancelLocalModelStart(cancelStarted.path("jobId").asText());
        assertEquals("cancelled", cancelled.path("status").asText());
        assertFalse(cancelled.path("active").asBoolean());
    }

    @Test
    void localModelStartsSharesInFlightChatLoadsAndAcknowledgesAlreadyServingModels(@TempDir Path tempDir) throws Exception {
        List<List<String>> launchedArgs = new ArrayList<>();
        HarnessSourcesWebService service = new HarnessSourcesWebService(
                (args, timeout) -> new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true}", ""),
                tempDir);
        service.setStreamingLauncher(args -> {
            launchedArgs.add(args);
            throw new AssertionError("Should not spawn duplicate CLI start when shared start or running server exists");
        });
        HarnessSourcesController controller = new HarnessSourcesController(service);

        Path localModelsDir = tempDir.resolve("local-models");
        Files.createDirectories(localModelsDir);
        long now = System.currentTimeMillis();
        long myPid = ProcessHandle.current().pid();
        String startsJson = """
                {
                  "schemaVersion": 1,
                  "starts": [{
                    "startId": "chatload1234",
                    "modelId": "ego-ai/Gemma-4-31B-Persona-Voice-GGUF",
                    "source": "chat",
                    "ownerPid": %d,
                    "phase": "loading_model",
                    "message": "Loading Gemma-4 weights...",
                    "detail": "Requested inline by chat",
                    "startedAtMs": %d,
                    "updatedAtMs": %d,
                    "elapsedMs": 3200
                  }]
                }
                """.formatted(myPid, now - 3200, now);
        Files.writeString(localModelsDir.resolve("starts.json"), startsJson);

        // 1. Models tab listLocalModelStarts() immediately surfaces the in-flight chat load.
        ObjectNode startsList = controller.listLocalModelStarts();
        assertEquals(1, startsList.path("count").asInt());
        assertEquals("shared-chatload1234", startsList.path("starts").get(0).path("jobId").asText());
        assertEquals("chat", startsList.path("starts").get(0).path("source").asText());
        assertTrue(startsList.path("starts").get(0).path("active").asBoolean());

        // 2. Clicking Start under Models joins that shared in-flight load instead of spawning a second CLI.
        ObjectNode joined = controller.startLocalModelAsync(
                new HarnessSourcesController.LocalModelStartRequest("ego-ai/Gemma-4-31B-Persona-Voice-GGUF", null, false));
        assertEquals("shared-chatload1234", joined.path("jobId").asText());
        assertTrue(joined.path("alreadyRunning").asBoolean());
        assertTrue(joined.path("active").asBoolean());
        assertEquals("chat", joined.path("source").asText());
        assertTrue(launchedArgs.isEmpty());

        // 3. Once chat finished loading into servers.json, clicking Start immediately acknowledges it.
        Files.deleteIfExists(localModelsDir.resolve("starts.json"));
        String serversJson = """
                {
                  "schemaVersion": 1,
                  "servers": [{
                    "modelId": "ego-ai/Gemma-4-31B-Persona-Voice-GGUF",
                    "pid": %d,
                    "host": "127.0.0.1",
                    "port": 41009,
                    "baseUrl": "http://127.0.0.1:41009",
                    "mode": "local-serving-auto",
                    "startedAt": "2026-12-24T08:00:00Z"
                  }]
                }
                """.formatted(myPid);
        Files.writeString(localModelsDir.resolve("servers.json"), serversJson);

        ObjectNode ack = controller.startLocalModelAsync(
                new HarnessSourcesController.LocalModelStartRequest("ego-ai/Gemma-4-31B-Persona-Voice-GGUF", null, false));
        assertTrue(ack.path("ok").asBoolean());
        assertTrue(ack.path("alreadyRunning").asBoolean());
        assertFalse(ack.path("active").asBoolean());
        assertEquals("completed", ack.path("status").asText());
        assertEquals("http://127.0.0.1:41009", ack.path("server").path("baseUrl").asText());
        assertTrue(ack.path("message").asText().contains("loaded by chat"));
        assertTrue(launchedArgs.isEmpty());
    }
}
