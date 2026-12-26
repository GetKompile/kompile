/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.main.chat.harness.eval.BuiltinEvalCatalog;
import ai.kompile.cli.main.chat.harness.eval.EvalCategory;
import ai.kompile.cli.main.chat.harness.eval.EvalTrackerStore;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

class PeerEvalTrackerAndSchedulerTest {

    @TempDir
    Path temp;

    @Test
    void mapsSuitesFamiliesAndTaskAliasesToCanonicalEvalCategories() {
        assertEquals(EvalCategory.CODING, EvalCategory.resolve("code-review"));
        assertEquals(EvalCategory.CODING, EvalCategory.forSuiteAndFamily("coding", "core"));
        assertEquals(EvalCategory.REASONING, EvalCategory.forSuiteAndFamily("graph", "core"));
        assertEquals(EvalCategory.REASONING, EvalCategory.forSuiteAndFamily("hotpotqa", "multihop"));
        assertEquals(EvalCategory.GROUNDING, EvalCategory.forSuiteAndFamily("qa", "core"));
        assertEquals(EvalCategory.GROUNDING, EvalCategory.forSuiteAndFamily("ragbench", "ragbench"));
        assertEquals(EvalCategory.LONG_CONTEXT, EvalCategory.forSuiteAndFamily("long-context-economics", "long-context"));
        assertEquals(EvalCategory.COMPUTER_USE, EvalCategory.forSuiteAndFamily("gui-grounding", "computer-use"));
        assertEquals(EvalCategory.MEMORY, EvalCategory.forSuiteAndFamily("longmemeval", "memory"));
        assertEquals(EvalCategory.STRUCTURED_DATA, EvalCategory.forSuiteAndFamily("officeqa", "officeqa"));
        assertEquals(EvalCategory.STRUCTURED_DATA, EvalCategory.forSuiteAndFamily("cuad", "legal"));
        assertEquals(EvalCategory.MULTILINGUAL, EvalCategory.forSuiteAndFamily("mlqa", "multilingual"));
        assertEquals(EvalCategory.THROUGHPUT, EvalCategory.resolve("tok/s"));
        assertEquals(EvalCategory.GENERAL, EvalCategory.resolve("something-unknown"));

        ObjectNode catalog = BuiltinEvalCatalog.toJson(SyncProtocol.mapper(), null, null);
        assertTrue(catalog.path("categories").size() >= 10);
        for (JsonNode suite : catalog.path("suites")) {
            assertFalse(suite.path("category").asText("").isBlank(),
                    "Suite missing category: " + suite.path("id").asText());
        }
    }

    @Test
    void harvestsBuiltinReportsAndExplicitTrackerRecordsWithLeaderboard() throws Exception {
        Path home = Files.createDirectories(temp.resolve("local-home"));
        Path work = Files.createDirectories(temp.resolve("work"));

        // Seed a built-in *-compare.json report under <home>/evals/runs/computer-use/
        Path cuDir = Files.createDirectories(home.resolve("evals/runs/computer-use"));
        Files.writeString(cuDir.resolve("gui-smoke-compare.json"), """
                {
                  "track": "gui-grounding",
                  "targetModel": "qwen2.5-vl-7b",
                  "targetProvider": "kompile-serving",
                  "arms": [
                    {
                      "arm": "kompile-chat",
                      "totalCases": 20,
                      "errors": 1,
                      "primaryScore": 0.90,
                      "primaryMetricName": "click_accuracy",
                      "metrics": { "p50_ms": 420.0, "output_tok_per_sec": 68.5 }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        EvalTrackerStore store = new EvalTrackerStore(home, work);

        // Explicitly record coding eval results for two models
        EvalTrackerStore.TrackedEvalRecord recA = new EvalTrackerStore.TrackedEvalRecord();
        recA.category = "code-review"; // alias -> coding
        recA.model = "qwen3-coder-32b";
        recA.provider = "kompile-serving";
        recA.suiteId = "coding";
        recA.score = 0.92;
        recA.passedCases = 23;
        recA.totalCases = 25;
        recA.tokensPerSec = 55.0;
        recA.localModel = true;
        store.record(recA);

        EvalTrackerStore.TrackedEvalRecord recB = new EvalTrackerStore.TrackedEvalRecord();
        recB.category = "coding";
        recB.model = "llama3-8b";
        recB.provider = "kompile-serving";
        recB.suiteId = "coding";
        recB.score = 0.64;
        recB.passedCases = 16;
        recB.totalCases = 25;
        recB.tokensPerSec = 110.0;
        recB.localModel = true;
        store.record(recB);

        List<EvalTrackerStore.TrackedEvalRecord> all = store.loadAllRecords();
        assertEquals(3, all.size());
        assertTrue(all.stream().anyMatch(r -> "computer-use".equals(r.category) && "qwen2.5-vl-7b".equals(r.model)));
        assertTrue(all.stream().anyMatch(r -> "coding".equals(r.category) && "qwen3-coder-32b".equals(r.model)));

        List<EvalTrackerStore.CategoryModelRanking> codingBoard =
                EvalTrackerStore.computeLeaderboard(all, "coding", 10);
        assertEquals(2, codingBoard.size());
        assertEquals("qwen3-coder-32b", codingBoard.get(0).model());
        assertEquals("llama3-8b", codingBoard.get(1).model());
        assertTrue(codingBoard.get(0).confidenceAdjustedScore() > codingBoard.get(1).confidenceAdjustedScore());
    }

    @Test
    void federatesEvalTrackerCategoriesResourcesAndSchedulingOverMtls() throws Exception {
        Path remoteHome = Files.createDirectories(temp.resolve("gpu-box-home"));
        Path clientHome = Files.createDirectories(temp.resolve("client-home"));
        Path project = Files.createDirectories(temp.resolve("proj"));

        // Seed remote peer eval tracker (strong coding model on gpu-box)
        EvalTrackerStore remoteStore = new EvalTrackerStore(remoteHome, project);
        EvalTrackerStore.TrackedEvalRecord remoteCoding = new EvalTrackerStore.TrackedEvalRecord();
        remoteCoding.category = "coding";
        remoteCoding.model = "qwen3-coder-32b";
        remoteCoding.provider = "kompile-serving";
        remoteCoding.suiteId = "coding";
        remoteCoding.score = 0.94;
        remoteCoding.passedCases = 47;
        remoteCoding.totalCases = 50;
        remoteCoding.tokensPerSec = 82.0;
        remoteCoding.localModel = true;
        remoteStore.record(remoteCoding);

        // Seed local tracker (weaker coding model locally)
        EvalTrackerStore localStore = new EvalTrackerStore(clientHome, project);
        EvalTrackerStore.TrackedEvalRecord localCoding = new EvalTrackerStore.TrackedEvalRecord();
        localCoding.category = "coding";
        localCoding.model = "small-local-7b";
        localCoding.provider = "kompile-serving";
        localCoding.suiteId = "coding";
        localCoding.score = 0.62;
        localCoding.passedCases = 31;
        localCoding.totalCases = 50;
        localCoding.tokensPerSec = 45.0;
        localCoding.localModel = true;
        localStore.record(localCoding);

        Path idDir = remoteHome.resolve("peer/identity");
        PeerTls.init(idDir);
        String token = PeerTls.readSecret(idDir.resolve("token"));
        String fingerprint = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
        SyncPaths mounts = SyncPaths.configured(remoteHome, SyncScope.GLOBAL, temp);
        CoordinationStateManager coord = new CoordinationStateManager(project, "gpu-box-srv", SyncProtocol.mapper());

        try (PeerServer server = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills"), coord, false, false, false,
                        true, true, true, true, false, List.of("skills"), new ReentrantLock(), null, null, null, project))) {
            registerPeer(clientHome, "gpu-box", "127.0.0.1", server.port(), fingerprint, token);

            // 1. Federated tracker merges local + gpu-box with provenance
            ObjectNode tracker = PeerEvalClient.browseTracker(clientHome, project, "all",
                    new EvalTrackerStore.QueryFilter("coding", null, null, null, null, null, null, null, null, "score", 20, 0));
            assertTrue(tracker.path("ok").asBoolean());
            assertEquals(2, tracker.path("total").asInt());
            Set<String> peersSeen = new HashSet<>();
            for (JsonNode rec : tracker.path("records")) {
                peersSeen.add(rec.path("peer").asText());
            }
            assertEquals(Set.of("local", "gpu-box"), peersSeen);
            assertEquals("gpu-box", tracker.path("records").get(0).path("peer").asText());
            assertEquals("qwen3-coder-32b", tracker.path("records").get(0).path("model").asText());

            // 2. Federated categories report best model across peers
            ObjectNode categories = PeerEvalClient.listCategories(clientHome, project, "all");
            assertTrue(categories.path("ok").asBoolean());
            JsonNode codingCat = null;
            for (JsonNode c : categories.path("categories")) {
                if ("coding".equals(c.path("id").asText())) {
                    codingCat = c;
                    break;
                }
            }
            assertNotNull(codingCat);
            assertEquals("qwen3-coder-32b", codingCat.path("bestModel").asText());
            assertEquals("gpu-box", codingCat.path("bestPeer").asText());

            // 3. Federated resources probe reaches local + gpu-box
            var res = PeerEvalClient.probeAllResources(clientHome, project, coord, "all");
            assertEquals(2, res.peers().size());
            assertTrue(res.peers().stream().allMatch(PeerResourceSnapshot.Snapshot::online));
            assertTrue(res.peers().stream().anyMatch(p -> "gpu-box".equals(p.peer()) && p.allowModels()));

            // 4. Live peer scheduling selects gpu-box + qwen3-coder-32b for coding
            PeerTaskScheduler.ScheduleDecision decision = PeerTaskScheduler.schedule(
                    clientHome, project, coord, PeerTaskScheduler.ScheduleRequest.forTask("coding"));
            assertNotNull(decision.recommended());
            assertEquals("gpu-box", decision.recommended().peer());
            assertEquals("qwen3-coder-32b", decision.recommended().model());
            assertEquals("peer://gpu-box/qwen3-coder-32b", decision.recommended().dispatchTarget());
        } finally {
            coord.shutdown();
        }
    }

    @Test
    void rejectsRemoteEvalAccessWhenAllowEvalsIsFalse() throws Exception {
        Path remoteHome = Files.createDirectories(temp.resolve("noeval-home"));
        Path clientHome = Files.createDirectories(temp.resolve("noeval-cli"));
        Path project = Files.createDirectories(temp.resolve("noeval-proj"));

        Path idDir = remoteHome.resolve("peer/identity");
        PeerTls.init(idDir);
        String token = PeerTls.readSecret(idDir.resolve("token"));
        String fingerprint = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
        SyncPaths mounts = SyncPaths.configured(remoteHome, SyncScope.GLOBAL, temp);
        CoordinationStateManager coord = new CoordinationStateManager(project, "noeval-srv", SyncProtocol.mapper());

        try (PeerServer server = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills"), coord, false, false, false,
                        false, true, true, false, false, List.of("skills"), new ReentrantLock(), null, null, null, project))) {
            registerPeer(clientHome, "locked-peer", "127.0.0.1", server.port(), fingerprint, token);

            ObjectNode tracker = PeerEvalClient.browseTracker(clientHome, project, "locked-peer", null);
            assertEquals(0, tracker.path("total").asInt());
            assertTrue(tracker.path("peerErrors").size() >= 1);
            assertTrue(tracker.path("peerErrors").get(0).asText().contains("disabled"));
        } finally {
            coord.shutdown();
        }
    }

    @Test
    void schedulerBalancesEvalQualityResourceAvailabilityConstraintsAndWarmth() {
        // Two peers:
        // - gpu-heavy: saturated (low VRAM free, high CPU, 3 running evals), has coding-pro-70b
        // - gpu-idle: idle (44GB VRAM free, low CPU, 0 running evals), has coding-pro-32b (warm!)
        // - no-models-peer: idle, but allowModels=false -> must be rejected for remote local serving
        PeerResourceSnapshot.Snapshot gpuHeavy = new PeerResourceSnapshot.Snapshot(
                "gpu-heavy", "heavy-host", "h1", "Linux", "amd64", "linux-x86_64", "cuda-12.9",
                true, true, true, false, 32, 0.92, 28.0, 128_000, 12_000,
                List.of(new PeerResourceSnapshot.GpuInfo(0, "RTX 4090", 24_576, 22_000, 2_576, 95)),
                24_576, 2_576, 4, 3,
                List.of(), List.of("coding-pro-70b"),
                PeerResourceSnapshot.computeAvailabilityScore(true, 0.92, 128_000, 12_000, 24_576, 2_576,
                        List.of(new PeerResourceSnapshot.GpuInfo(0, "RTX 4090", 24_576, 22_000, 2_576, 95)), 4, 3),
                "saturated", "2026-12-26T00:00:00Z", null);

        PeerResourceSnapshot.Snapshot gpuIdle = new PeerResourceSnapshot.Snapshot(
                "gpu-idle", "idle-host", "h2", "Linux", "arm64", "linux-arm64", "cuda-12.9",
                true, true, true, false, 20, 0.08, 0.5, 128_000, 108_000,
                List.of(new PeerResourceSnapshot.GpuInfo(0, "GB10", 65_536, 18_000, 47_536, 5)),
                65_536, 47_536, 0, 0,
                List.of("coding-pro-32b"), List.of("coding-pro-32b"),
                PeerResourceSnapshot.computeAvailabilityScore(true, 0.08, 128_000, 108_000, 65_536, 47_536,
                        List.of(new PeerResourceSnapshot.GpuInfo(0, "GB10", 65_536, 18_000, 47_536, 5)), 0, 0),
                "idle", "2026-12-26T00:00:00Z", null);

        PeerResourceSnapshot.Snapshot noModelsPeer = new PeerResourceSnapshot.Snapshot(
                "no-models", "nomodels-host", "h3", "Linux", "amd64", "linux-x86_64", "cpu",
                true, false, true, false, 16, 0.05, 0.2, 64_000, 56_000,
                List.of(), 0, 0, 0, 0,
                List.of("coding-pro-32b"), List.of("coding-pro-32b"),
                0.90, "idle", "2026-12-26T00:00:00Z", null);

        List<EvalTrackerStore.TrackedEvalRecord> records = List.of(
                makeRecord("gpu-heavy", "coding", "coding-pro-70b", "kompile-serving", true, 0.91, 25.0),
                makeRecord("gpu-heavy", "coding", "coding-pro-70b", "kompile-serving", true, 0.90, 24.0),
                makeRecord("gpu-idle", "coding", "coding-pro-32b", "kompile-serving", true, 0.88, 95.0),
                makeRecord("gpu-idle", "coding", "coding-pro-32b", "kompile-serving", true, 0.89, 98.0),
                makeRecord("no-models", "coding", "coding-pro-32b", "kompile-serving", true, 0.95, 100.0)
        );

        // 1. Balanced scheduling picks gpu-idle (warm + huge headroom + high tok/s) over saturated gpu-heavy,
        //    and rejects no-models because allowModels=false!
        PeerTaskScheduler.ScheduleDecision decision = PeerTaskScheduler.scheduleWithEvidence(
                new PeerTaskScheduler.ScheduleRequest("coding", true, null, null, List.of(), List.of(),
                        0.70, 8_000L, null, null, null, null, null, 10),
                records, List.of(gpuHeavy, gpuIdle, noModelsPeer), List.of());

        assertNotNull(decision.recommended());
        assertEquals("gpu-idle", decision.recommended().peer());
        assertEquals("coding-pro-32b", decision.recommended().model());
        assertTrue(decision.recommended().warmModel());
        assertEquals("peer://gpu-idle/coding-pro-32b", decision.recommended().dispatchTarget());
        assertEquals(1, decision.rankedCandidates().size());
        assertEquals(2, decision.rejectedCandidates().size());
        assertTrue(decision.rejectedCandidates().stream()
                .anyMatch(rc -> "gpu-heavy".equals(rc.peer()) && rc.reason().contains("VRAM")));
        assertTrue(decision.rejectedCandidates().stream()
                .anyMatch(rc -> "no-models".equals(rc.peer()) && rc.reason().contains("allow-models")));
    }

    private static EvalTrackerStore.TrackedEvalRecord makeRecord(
            String peer, String category, String model, String provider, boolean local, double score, double tokS) {
        EvalTrackerStore.TrackedEvalRecord r = new EvalTrackerStore.TrackedEvalRecord();
        r.recordId = peer + ":" + category + ":" + model + ":" + score + ":" + tokS;
        r.source = "manual";
        r.peer = peer;
        r.category = category;
        r.model = model;
        r.provider = provider;
        r.localModel = local;
        r.score = score;
        r.tokensPerSec = tokS;
        r.passedCases = (int) Math.round(score * 100);
        r.totalCases = 100;
        r.recordedAt = "2026-12-26T00:00:00Z";
        return r;
    }

    private static void registerPeer(Path home, String name, String host, int port,
                                     String fingerprint, String token) throws IOException {
        Path tokens = Files.createDirectories(home.resolve("peer/tokens"));
        Path tokenFile = tokens.resolve(name + ".token");
        Files.writeString(tokenFile, token + "\n", StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(tokenFile, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) { }

        SyncPeerStore store = new SyncPeerStore(home);
        ObjectNode rec = SyncProtocol.mapper().createObjectNode();
        rec.put("name", name);
        rec.put("address", "tls://" + host + ":" + port);
        rec.put("fingerprint", fingerprint);
        rec.put("tokenFile", tokenFile.toAbsolutePath().normalize().toString());
        store.savePeer(name, rec);
    }
}
