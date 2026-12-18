/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.evaluation.benchmark;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryBenchmarkTest {

    @Test
    void longMemEvalLoaderAndOfficialJudgePromptsWork(@TempDir Path tmp) throws Exception {
        Path json = tmp.resolve("lme.json");
        Files.writeString(json, """
                [
                  {
                    "question_id": "q1",
                    "question_type": "temporal-reasoning",
                    "question": "How many days passed between my Seattle trip and buying the bike?",
                    "question_date": "2023/05/30 (Tue) 23:40",
                    "answer": "18 days",
                    "answer_session_ids": ["sess_a", "sess_b"],
                    "haystack_session_ids": ["sess_a", "sess_b"],
                    "haystack_dates": ["2023/05/01 (Mon) 10:00", "2023/05/19 (Fri) 14:00"],
                    "haystack_sessions": [
                      [{"role": "user", "content": "I just returned from Seattle today!"}],
                      [{"role": "user", "content": "Bought a blue gravel bike this afternoon."}]
                    ]
                  },
                  {
                    "question_id": "q2_abs",
                    "question_type": "single-session-user",
                    "question": "What is my cat's name?",
                    "question_date": "2023/05/30 (Tue) 23:40",
                    "answer": "The user never mentioned owning a cat.",
                    "answer_session_ids": [],
                    "haystack_session_ids": ["sess_c"],
                    "haystack_dates": ["2023/05/10 (Wed) 09:00"],
                    "haystack_sessions": [
                      [{"role": "user", "content": "I love hiking in Colorado."}]
                    ]
                  }
                ]
                """, StandardCharsets.UTF_8);

        MemoryBenchmarkRunner.MemoryDataset ds = MemoryBenchmarkRunner.loadLongMemEval(json, "s", 10);
        assertEquals(2, ds.questions().size());
        assertEquals(2, ds.conversations().size());
        assertFalse(ds.questions().get(0).abstention());
        assertEquals(Set.of("sess_a", "sess_b"), ds.questions().get(0).evidenceSessionIds());
        assertTrue(ds.questions().get(1).abstention());

        String temporalPrompt = MemoryBenchmarkScorer.buildLongMemEvalJudgePrompt(
                "temporal-reasoning", "How many days?", "18 days", "19 days", false);
        assertTrue(temporalPrompt.contains("off-by-one errors"));

        String absPrompt = MemoryBenchmarkScorer.buildLongMemEvalJudgePrompt(
                "single-session-user", "What is my cat's name?", "Never mentioned", "Not mentioned.", true);
        assertTrue(absPrompt.contains("correctly identify the question as unanswerable"));
    }

    @Test
    void locomoLoaderAndCategoryScorersWork(@TempDir Path tmp) throws Exception {
        Path json = tmp.resolve("locomo10.json");
        Files.writeString(json, """
                [
                  {
                    "sample_id": "conv-1",
                    "conversation": {
                      "speaker_a": "Alice",
                      "speaker_b": "Bob",
                      "session_1_date_time": "1:56 pm on 8 May, 2023",
                      "session_1": [
                        {"speaker": "Alice", "dia_id": "D1:1", "text": "I painted a sunrise yesterday!", "blip_caption": "a watercolor sunrise over mountains"}
                      ],
                      "session_2_date_time": "3:00 pm on 15 May, 2023",
                      "session_2": [
                        {"speaker": "Bob", "dia_id": "D2:1", "text": "Let's hike Mount Rainier and Olympic Park."}
                      ]
                    },
                    "qa": [
                      {"question": "Which two parks did Bob suggest?", "answer": "Mount Rainier, Olympic Park", "evidence": ["D2:1"], "category": 1},
                      {"question": "When did Alice paint a sunrise?", "answer": "7 May 2023", "evidence": ["D1:1"], "category": 2},
                      {"question": "What breed is Bob's dog?", "adversarial_answer": "Golden Retriever", "evidence": [], "category": 5}
                    ]
                  }
                ]
                """, StandardCharsets.UTF_8);

        MemoryBenchmarkRunner.MemoryDataset ds = MemoryBenchmarkRunner.loadLoCoMo(json, 10, 0);
        assertEquals(3, ds.questions().size());
        assertEquals(Set.of("session_2"), ds.questions().get(0).evidenceSessionIds());
        assertTrue(ds.conversations().get("conv-1").sessions().get(0).turns().get(0).text()
                .contains("watercolor sunrise"));

        assertEquals(1.0, MemoryBenchmarkScorer.scoreLoCoMoF1(1, "Olympic Park, Mount Rainier", "Mount Rainier, Olympic Park"), 1e-6);
        assertEquals(1.0, MemoryBenchmarkScorer.scoreLoCoMoF1(5, "No information available in the conversation.", "Golden Retriever"), 1e-6);
        assertEquals(0.0, MemoryBenchmarkScorer.scoreLoCoMoF1(5, "Golden Retriever", "Golden Retriever"), 1e-6);
    }

    @Test
    void beam10MLoaderStripsMarkersAndScoresPartialAndStrictRubrics(@TempDir Path tmp) throws Exception {
        Path convDir = tmp.resolve("chats/10M/1");
        Files.createDirectories(convDir.resolve("probing_questions"));
        // 10M chained-plan format: [{"plan-1": [...batches]}]
        Files.writeString(convDir.resolve("chat.json"), """
                [
                  {
                    "plan-1": [
                      {
                        "batch_number": 1,
                        "time_anchor": null,
                        "turns": [
                          [
                            {"role": "user", "time_anchor": "March 10, 2025", "content": "Remember I moved my budget to $68,000 ->-> 1,1"},
                            {"role": "assistant", "content": "Got it, noted $68,000."}
                          ]
                        ]
                      }
                    ]
                  }
                ]
                """, StandardCharsets.UTF_8);
        Files.writeString(convDir.resolve("probing_questions/probing_questions.json"), """
                {
                  "knowledge_update": [
                    {
                      "question": "What is my updated budget?",
                      "answer": "$68,000",
                      "rubric": ["States the updated budget is $68,000", "Does not confuse with old budget"]
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        MemoryBenchmarkRunner.MemoryDataset ds = MemoryBenchmarkRunner.loadBeam(tmp, "10M", 10, 0);
        assertEquals(1, ds.questions().size());
        assertEquals("2025-03-11", ds.questions().get(0).questionDate());
        assertEquals("Remember I moved my budget to $68,000",
                ds.conversations().get("10M_1").sessions().get(0).turns().get(0).text());

        // Official BEAM prompt fills <question>, <rubric_item>, <llm_response>
        String prompt = MemoryBenchmarkScorer.buildBeamRubricPrompt(
                "What is my updated budget?", "States $68,000", "Your budget is 68k USD.");
        assertFalse(prompt.contains("<question>"));
        assertTrue(prompt.contains("What is my updated budget?"));

        // Partial vs Strict scoring (batched multi-item rubric response)
        JudgeLlm batchJudge = p -> """
                ```json
                {"judgements": [
                  {"index": 1, "score": 1.0, "reason": "exact"},
                  {"index": 2, "score": 0.5, "reason": "partial"}
                ]}
                ```
                """;
        MemoryBenchmarkScorer.BeamScore bs = MemoryBenchmarkScorer.judgeBeam(
                batchJudge, "What is my updated budget?",
                List.of("States $68,000", "Does not confuse"), "$68,000", "68k");
        assertEquals(0.75, bs.partial(), 1e-6);
        assertEquals(0.50, bs.strict(), 1e-6);

        // Single-item rubric fallback path
        JudgeLlm singleJudge = p -> "{\"score\": 1.0, \"reason\": \"exact\"}";
        MemoryBenchmarkScorer.BeamScore single = MemoryBenchmarkScorer.judgeBeam(
                singleJudge, "What is my updated budget?",
                List.of("States $68,000"), "$68,000", "68k");
        assertEquals(1.0, single.partial(), 1e-6);
        assertEquals(1.0, single.strict(), 1e-6);
    }

    @Test
    void kompileMemoryMaterializationAndChronologicalReorderingWork(@TempDir Path tmp) throws Exception {
        MemoryBenchmarkRunner.MemoryConversation conv = new MemoryBenchmarkRunner.MemoryConversation(
                "test-conv", "longmemeval", "s",
                List.of(
                        new MemoryBenchmarkRunner.MemorySession("sess_old", 1, "2023/05/01",
                                List.of(new MemoryBenchmarkRunner.Turn("user", "I live in Austin.", null))),
                        new MemoryBenchmarkRunner.MemorySession("sess_new", 2, "2023/05/20",
                                List.of(new MemoryBenchmarkRunner.Turn("user", "I just moved to Denver.", null)))
                ),
                "2023/05/30");

        Path convDir = MemoryBenchmarkRunner.materializeKompileMemoryProject(tmp, conv, false, false);
        Path memDir = convDir.resolve(".kompile/memory");
        assertTrue(Files.isRegularFile(memDir.resolve("MEMORY.md")));
        assertTrue(Files.isRegularFile(memDir.resolve("session_timeline.md")));
        assertTrue(Files.isRegularFile(memDir.resolve("u0001_timeline.md")));
        Path oldFile = memDir.resolve("s0001_sess_old.md");
        Path newFile = memDir.resolve("s0002_sess_new.md");
        assertTrue(Files.isRegularFile(oldFile));
        assertTrue(Files.isRegularFile(newFile));
        assertTrue(Files.getLastModifiedTime(newFile).toMillis() > Files.getLastModifiedTime(oldFile).toMillis());
        assertTrue(Files.readString(newFile).contains("I just moved to Denver."));
        assertTrue(Files.readString(memDir.resolve("u0001_timeline.md")).contains("type: user"));
        String timeline = Files.readString(memDir.resolve("session_timeline.md"));
        assertTrue(timeline.contains("I live in Austin."));
        assertTrue(timeline.contains("I just moved to Denver."));
        assertTrue(timeline.indexOf("Austin") < timeline.indexOf("Denver"));

        String outOfOrderRecall = "Recalled 5 memories:\n\n"
                + "## observations_master (project, project/observations_master.md)\nMaster\n\n"
                + "## o0001_obs (project, project/o0001_obs.md)\nObs\n\n"
                + "## session_timeline (project, project/session_timeline.md)\nTimeline\n\n"
                + "## u0001_timeline (user, project/u0001_timeline.md)\nUser shard\n\n"
                + "## s0002_sess_new (reference, project/s0002_sess_new.md)\nI just moved to Denver.\n\n"
                + "## s0001_sess_old (reference, project/s0001_sess_old.md)\nI live in Austin.";
        String ordered = MemoryBenchmarkRunner.reorderMemoryBlocksChronologically(outOfOrderRecall);
        assertTrue(ordered.indexOf("s0001_sess_old") < ordered.indexOf("s0002_sess_new"));
        assertEquals(List.of("sess_new", "sess_old"),
                MemoryBenchmarkRunner.extractRetrievedSessionIds(outOfOrderRecall));
    }

    @Test
    void memoryObserverConsolidatesCachesAndResumes(@TempDir Path tmp) throws Exception {
        MemoryBenchmarkRunner.MemoryConversation conv = new MemoryBenchmarkRunner.MemoryConversation(
                "obs-conv", "beam-100k", "100K",
                List.of(
                        new MemoryBenchmarkRunner.MemorySession("batch_1", 1, "March-15-2024",
                                List.of(
                                        new MemoryBenchmarkRunner.Turn("user", "Set MVP deadline to March 29.", "T0"),
                                        new MemoryBenchmarkRunner.Turn("assistant", "A".repeat(2500), "T1")
                                )),
                        new MemoryBenchmarkRunner.MemorySession("batch_2", 2, "April-05-2024",
                                List.of(
                                        new MemoryBenchmarkRunner.Turn("user", "Updated MVP deadline to April 15.", "T2")
                                ))
                ),
                "2024-04-06");
        Path convDir = MemoryBenchmarkRunner.materializeKompileMemoryProject(tmp, conv, false, false);

        int[] calls = {0};
        MemoryObserver.ObserverLlmSupplier stub = () -> prompt -> {
            calls[0]++;
            assertTrue(prompt.contains("Set MVP deadline to March 29."));
            assertTrue(prompt.contains("[...omitted assistant code/prose...]"));
            return "- [March-15-2024 | S1 | T0] MVP deadline set to March 29.\n"
                    + "- [April-05-2024 | S2 | T2] [UPDATE] MVP deadline moved to April 15.";
        };
        MemoryObserver.ConsolidationStats stats = MemoryObserver.consolidate(conv, convDir, stub, 2, true);
        assertEquals(1, stats.windows());
        assertEquals(1, calls[0]);
        assertFalse(stats.reflected());
        assertFalse(stats.cacheHit());
        assertTrue(Files.isRegularFile(convDir.resolve(".kompile/memory/o0001_obs.md")));
        assertTrue(Files.isRegularFile(convDir.resolve(".kompile/memory/observations_master.md")));

        // Second call with reuse=true hits cache with zero LLM calls
        MemoryObserver.ConsolidationStats cached = MemoryObserver.consolidate(conv, convDir, stub, 2, true);
        assertTrue(cached.cacheHit());
        assertEquals(1, calls[0]);
    }
}
