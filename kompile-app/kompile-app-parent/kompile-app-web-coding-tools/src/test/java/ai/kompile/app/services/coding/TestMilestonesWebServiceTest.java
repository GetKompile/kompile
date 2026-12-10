/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.coding;

import ai.kompile.app.services.coding.TestMilestonesWebService.MilestoneListResponse;
import ai.kompile.app.services.coding.TestMilestonesWebService.TestMilestoneDetailView;
import ai.kompile.app.services.coding.TestMilestonesWebService.TestMilestoneView;
import ai.kompile.app.services.diffindex.ConversationTitleResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TestMilestonesWebServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void normalizesRunClassAndMalformedMilestonesAndFiltersCleanly() throws Exception {
        Path projectRoot = tempDir.resolve("demo-repo");
        Path milestonesDir = projectRoot.resolve(".kompile/test-milestones/milestones");
        Files.createDirectories(milestonesDir);

        Path logFile = tempDir.resolve("proc-042.log");
        Files.writeString(logFile, "line 1\n[INFO] Tests run: 12, Failures: 0, Errors: 0\nBUILD SUCCESS\n");

        // 1. Harness run milestone (passed) with sessionId + logReference
        Files.writeString(milestonesDir.resolve("a1b2c3d4.json"), """
                {
                  "id": "a1b2c3d4",
                  "source": "harness",
                  "framework": "maven-surefire",
                  "outcome": "passed",
                  "module": "kompile-app-coding-tools",
                  "totalTests": 12,
                  "passed": 12,
                  "failed": 0,
                  "skipped": 0,
                  "durationMs": 4200,
                  "exitCode": 0,
                  "branch": "main",
                  "commit": "1234567890abcdef1234567890abcdef12345678",
                  "timestamp": "2026-12-09T03:00:00Z",
                  "sessionId": "11111111-2222-3333-4444-555555555555",
                  "executionId": "11111111-2222-3333-4444-555555555555:proc-042",
                  "logReference": "%s",
                  "tags": "smoke,coding-tools",
                  "notes": "All coding-tools tests passed"
                }
                """.formatted(logFile.toString().replace("\\", "\\\\")));

        // 2. Legacy agent milestone where passing=true but failed=1 -> normalized to failed!
        Files.writeString(milestonesDir.resolve("deadbeef.json"), """
                {
                  "id": "deadbeef",
                  "passing": true,
                  "module": "platform-tests",
                  "totalTests": 3,
                  "passed": 2,
                  "failed": 1,
                  "skipped": 0,
                  "branch": "feat/gpu",
                  "commit": "abcdef0123456789",
                  "timestamp": "2026-12-09T02:00:00Z",
                  "tags": ["cuda", "regression"],
                  "failingTests": ["KernelOpTest#testFp16"],
                  "notes": "FP16 regression"
                }
                """);

        // 3. Interrupted harness run (inconclusive)
        Files.writeString(milestonesDir.resolve("c72f04f7.json"), """
                {
                  "id": "c72f04f7",
                  "source": "harness",
                  "framework": "generic",
                  "outcome": "interrupted",
                  "module": "kompile",
                  "durationMs": 15000,
                  "exitCode": 137,
                  "timestamp": "2026-12-09T03:10:00Z",
                  "executionId": "11111111-2222-3333-4444-555555555555:proc-099",
                  "notes": "Automatically observed generic execution: interrupted"
                }
                """);

        // 4. Class-sweep record using legacy "total" key
        Files.writeString(milestonesDir.resolve("SampleSweepTest.json"), """
                {
                  "module": "kompile-app-coding-tools",
                  "total": 5,
                  "passed": 5,
                  "failed": 0,
                  "passing": true,
                  "commit": "fedcba9876543210",
                  "timestamp": "2026-12-09T01:00:00Z"
                }
                """);

        // 5. Malformed JSON should be skipped gracefully
        Files.writeString(milestonesDir.resolve("broken.json"), "{ not valid json");

        TestMilestonesWebService service = new TestMilestonesWebService(
                null, new ConversationTitleResolver(() -> null), List.of(projectRoot));

        MilestoneListResponse all = service.listMilestones(
                null, null, null, null, null, null, null, null, null, null, null, "timestamp", "desc", 50);

        assertEquals(4, all.totalMatching());
        assertEquals(2, all.summary().passed());
        assertEquals(1, all.summary().failed());
        assertEquals(1, all.summary().inconclusive());
        assertEquals(66.7, all.summary().passRatePct(), 0.1);
        assertEquals(20L, all.summary().totalTestsExecuted());

        // Newest first: c72f04f7 -> a1b2c3d4 -> deadbeef -> SampleSweepTest
        assertEquals("c72f04f7", all.milestones().get(0).id());
        assertFalse(all.milestones().get(0).conclusive());
        assertEquals("11111111-2222-3333-4444-555555555555", all.milestones().get(0).sessionId());

        TestMilestoneView deadbeef = all.milestones().stream()
                .filter(m -> "deadbeef".equals(m.id()))
                .findFirst().orElseThrow();
        assertEquals("failed", deadbeef.outcome());
        assertEquals("agent", deadbeef.source());
        assertEquals("abcdef0", deadbeef.commitShort());
        assertEquals(List.of("cuda", "regression"), deadbeef.tags());
        assertEquals(List.of("KernelOpTest#testFp16"), deadbeef.failingTests());

        TestMilestoneView sweep = all.milestones().stream()
                .filter(m -> "SampleSweepTest".equals(m.id()))
                .findFirst().orElseThrow();
        assertEquals("class", sweep.kind());
        assertEquals(5, sweep.totalTests());
        assertEquals("fedcba9", sweep.commitShort());

        // Filter by outcome=inconclusive
        MilestoneListResponse inconclusive = service.listMilestones(
                null, null, null, "inconclusive", null, null, null, null, null, null, null, null, null, 50);
        assertEquals(1, inconclusive.totalMatching());
        assertEquals("c72f04f7", inconclusive.milestones().get(0).id());

        // Filter by session
        List<TestMilestoneView> forSession = service.listMilestonesForSession("11111111-2222-3333-4444-555555555555");
        assertEquals(2, forSession.size());

        // Detail lookup reads log preview
        TestMilestoneDetailView detail = service.getMilestoneDetail("a1b2c3d4", projectRoot.toString());
        assertNotNull(detail);
        assertEquals("log-file", detail.logSource());
        assertFalse(detail.logTruncated());
        assertTrue(detail.logPreview().contains("BUILD SUCCESS"));

        // Path traversal rejected
        assertNull(service.getMilestoneDetail("../secret", projectRoot.toString()));
    }
}
