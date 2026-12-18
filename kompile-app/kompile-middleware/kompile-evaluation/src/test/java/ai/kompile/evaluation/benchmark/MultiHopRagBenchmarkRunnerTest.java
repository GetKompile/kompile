/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.evaluation.benchmark;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MultiHopRagBenchmarkRunnerTest {

    @TempDir
    Path tempDir;

    @Test
    void loadsBalancedHotpotQaAndMaterializesCorpusDocs() throws Exception {
        Path dataset = tempDir.resolve("hotpot.json");
        Files.writeString(dataset, """
                [
                  {
                    "_id": "hp-bridge-1",
                    "question": "What nationality is the director of Inception?",
                    "answer": "British-American",
                    "type": "bridge",
                    "supporting_facts": [["Inception", 0], ["Christopher Nolan", 0]],
                    "context": [
                      ["Inception", ["Inception is a 2010 film directed by Christopher Nolan."]],
                      ["Christopher Nolan", ["Christopher Nolan is a British-American filmmaker."]],
                      ["Distractor Movie", ["Some unrelated movie fact."]]
                    ]
                  },
                  {
                    "_id": "hp-comp-1",
                    "question": "Were Scott Derrickson and Ed Wood of the same nationality?",
                    "answer": "yes",
                    "type": "comparison",
                    "supporting_facts": [["Scott Derrickson", 0], ["Ed Wood", 0]],
                    "context": [
                      ["Scott Derrickson", ["Scott Derrickson is an American director."]],
                      ["Ed Wood", ["Ed Wood was an American filmmaker."]]
                    ]
                  }
                ]
                """, StandardCharsets.UTF_8);

        Path corpusDir = tempDir.resolve("hotpot-corpus");
        MultiHopRagBenchmarkRunner.MaterializedDataset ds =
                MultiHopRagBenchmarkRunner.loadHotpotQa(dataset, corpusDir, 2);

        assertEquals(2, ds.items().size());
        assertEquals(5, ds.documentCount());
        assertEquals("bridge", ds.items().get(0).questionType());
        assertEquals("comparison", ds.items().get(1).questionType());
        assertEquals(2, ds.items().get(0).goldDocFiles().size());
        for (String fname : ds.items().get(0).goldDocFiles()) {
            assertTrue(Files.isRegularFile(corpusDir.resolve(fname)), "Missing materialized doc: " + fname);
        }
    }

    @Test
    void loadsHuggingFaceRowsHotpotQaFormatWithDistractorCap() throws Exception {
        Path dataset = tempDir.resolve("hotpot_hf.json");
        Files.writeString(dataset, """
                {
                  "rows": [
                    {
                      "row_idx": 0,
                      "row": {
                        "id": "hf-1",
                        "question": "Were Scott Derrickson and Ed Wood of the same nationality?",
                        "answer": "yes",
                        "type": "comparison",
                        "supporting_facts": {"title": ["Scott Derrickson", "Ed Wood"], "sent_id": [0, 0]},
                        "context": {
                          "title": ["Scott Derrickson", "Ed Wood", "Distractor 1", "Distractor 2"],
                          "sentences": [
                            ["Scott Derrickson is an American director."],
                            ["Ed Wood was an American filmmaker."],
                            ["Unrelated film 1."],
                            ["Unrelated film 2."]
                          ]
                        }
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        Path corpusDir = tempDir.resolve("hotpot-hf-corpus");
        MultiHopRagBenchmarkRunner.MaterializedDataset ds =
                MultiHopRagBenchmarkRunner.loadHotpotQa(dataset, corpusDir, 1, 1);

        assertEquals(1, ds.items().size());
        assertEquals(3, ds.documentCount(), "2 gold docs + 1 capped distractor");
        assertEquals("hf-1", ds.items().get(0).id());
        assertEquals(2, ds.items().get(0).goldDocFiles().size());
    }

    @Test
    void loadsMuSiQueWithAliasesAndSquadV2WithUnanswerables() throws Exception {
        Path mqJson = tempDir.resolve("musique_hf.json");
        Files.writeString(mqJson, """
                {
                  "rows": [
                    {
                      "row": {
                        "id": "3hop1__101",
                        "question": "Who founded the parent company of Studio X?",
                        "answer": "Jane Doe",
                        "answer_aliases": ["J. Doe", "Jane A. Doe"],
                        "answerable": true,
                        "paragraphs": [
                          {"idx": 0, "title": "Studio X", "paragraph_text": "Studio X is owned by Apex Corp.", "is_supporting": true},
                          {"idx": 1, "title": "Apex Corp", "paragraph_text": "Apex Corp was founded by Jane Doe.", "is_supporting": true},
                          {"idx": 2, "title": "Distractor", "paragraph_text": "Unrelated trivia.", "is_supporting": false}
                        ]
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        MultiHopRagBenchmarkRunner.MaterializedDataset mq =
                MultiHopRagBenchmarkRunner.loadMuSiQue(mqJson, tempDir.resolve("mq-corpus"), 1, 1);
        assertEquals(1, mq.items().size());
        assertEquals("3hop", mq.items().get(0).questionType());
        assertEquals(3, mq.documentCount());
        MultiHopQaScorer.QaScore aliasScore = MultiHopQaScorer.scoreQaMulti(
                "<FINAL_ANSWER>Jane A. Doe</FINAL_ANSWER>", mq.items().get(0).allGoldAnswers(), false);
        assertTrue(aliasScore.exactMatch());
        assertEquals(1.0, aliasScore.f1(), 1e-9);

        Path sqJson = tempDir.resolve("squadv2_hf.json");
        Files.writeString(sqJson, """
                {
                  "rows": [
                    {
                      "row": {
                        "id": "sq-ans",
                        "title": "Normans",
                        "context": "Normandy is a region in France.",
                        "question": "In what country is Normandy located?",
                        "answers": {"text": ["France"], "answer_start": [24]}
                      }
                    },
                    {
                      "row": {
                        "id": "sq-unans",
                        "title": "Normans",
                        "context": "Normandy is a region in France.",
                        "question": "What is the population of Normandy in 2025?",
                        "answers": {"text": [], "answer_start": []}
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        MultiHopRagBenchmarkRunner.MaterializedDataset sq =
                MultiHopRagBenchmarkRunner.loadSquadV2(sqJson, tempDir.resolve("sq-corpus"), 2);
        assertEquals(2, sq.items().size());
        assertEquals(1, sq.documentCount(), "Duplicate contexts are deduplicated to one corpus doc");
        assertFalse(sq.items().get(0).expectAbstention());
        assertTrue(sq.items().get(1).expectAbstention());
    }

    @Test
    void loadsMultiHopRagWithNullQueryAndRunsComparisonReport() throws Exception {
        Path queries = tempDir.resolve("MultiHopRAG.json");
        Path corpus = tempDir.resolve("corpus.json");
        Files.writeString(corpus, """
                [
                  {
                    "title": "OpenAI Updates",
                    "author": "Reporter A",
                    "source": "TechCrunch",
                    "published_at": "2023-11-06",
                    "category": "technology",
                    "url": "https://example.com/openai",
                    "body": "OpenAI announced GPT-4 Turbo at DevDay."
                  },
                  {
                    "title": "Distractor News",
                    "author": "Reporter B",
                    "source": "ESPN",
                    "published_at": "2023-11-07",
                    "category": "sports",
                    "url": "https://example.com/sports",
                    "body": "Basketball season opens tonight."
                  }
                ]
                """, StandardCharsets.UTF_8);
        Files.writeString(queries, """
                [
                  {
                    "query": "Which model did OpenAI announce at DevDay?",
                    "answer": "GPT-4 Turbo",
                    "question_type": "inference_query",
                    "evidence_list": [
                      {
                        "title": "OpenAI Updates",
                        "url": "https://example.com/openai",
                        "fact": "OpenAI announced GPT-4 Turbo at DevDay."
                      }
                    ]
                  },
                  {
                    "query": "What was the secret merger price of Acme Corp?",
                    "answer": "Insufficient information.",
                    "question_type": "null_query",
                    "evidence_list": []
                  }
                ]
                """, StandardCharsets.UTF_8);

        Path corpusDir = tempDir.resolve("mhrag-corpus");
        MultiHopRagBenchmarkRunner.MaterializedDataset ds =
                MultiHopRagBenchmarkRunner.loadMultiHopRag(queries, corpus, corpusDir, 2, 1);

        assertEquals(2, ds.items().size());
        assertEquals(2, ds.documentCount());
        assertFalse(ds.items().get(0).expectAbstention());
        assertTrue(ds.items().get(1).expectAbstention());

        Map<String, MultiHopRagBenchmarkRunner.MultiHopArm> arms = new LinkedHashMap<>();
        arms.put("no-kb", item -> new MultiHopRagBenchmarkRunner.ArmResponse(
                "<FINAL_ANSWER>Wrong Guess</FINAL_ANSWER>", List.of(), 5.0, null));
        arms.put("rag", item -> item.expectAbstention()
                ? new MultiHopRagBenchmarkRunner.ArmResponse(
                        "<FINAL_ANSWER>Insufficient information.</FINAL_ANSWER>", List.of(), 8.0, null)
                : new MultiHopRagBenchmarkRunner.ArmResponse(
                        "<FINAL_ANSWER>GPT-4 Turbo</FINAL_ANSWER>",
                        List.of("OpenAI Updates\nOpenAI announced GPT-4 Turbo at DevDay."),
                        8.0, null));

        Path outDir = tempDir.resolve("runs");
        BenchmarkComparisonReport.ComparisonDocument doc = MultiHopRagBenchmarkRunner.run(
                "multihop-rag", ds.items(), arms, "no-kb", outDir, "unit-test");

        assertEquals(2, doc.arms().size());
        BenchmarkComparisonReport.ArmReport ragReport = doc.arms().get(1);
        assertEquals(1.0, ragReport.metrics().get("F1"), 1e-9);
        assertEquals(1.0, ragReport.metrics().get("Null Abstain"), 1e-9);
        assertEquals(0.0, ragReport.metrics().get("Fabrication"), 1e-9);
        assertEquals(1.0, ragReport.metrics().get("Hits@4"), 1e-9);
        assertEquals(1.0, ragReport.metrics().get("MRR@10"), 1e-9);
        assertTrue(Files.isRegularFile(outDir.resolve("unit-test-compare.md")));
    }

    @Test
    void extractBridgeEntitiesFiltersQueryTermsAndContainers() {
        String graphOut = """
                {"entities":[
                  {"id":"chunk:1","name":"hp_Inception.txt#chunk-0","hop":0},
                  {"id":"e1","name":"Inception","hop":0},
                  {"id":"e2","name":"Christopher Nolan","hop":1,"matchKind":"ppr"},
                  {"id":"e3","label":"Syncopy","hop":1}
                ]}
                """;
        List<String> bridges = MultiHopRagBenchmarkRunner.extractBridgeEntities(
                graphOut, "What nationality is the director of Inception?");
        assertEquals(List.of("Christopher Nolan", "Syncopy"), bridges);

        String markdownOut = """
                Knowledge graph search (hybrid): "Kiss and Tell"

                ### Entities
                - **hp_Kiss_and_Tell_1945_film.txt** (DOCUMENT) [id: `doc:1`] score=1.000
                - **Kiss and Tell** (FILM) [id: `e:1`] score=0.950
                - **Shirley Temple** (PERSON) [id: `e:2`] score=0.475

                ### Relationships
                - Kiss and Tell -> [STARS] -> Shirley Temple
                - Shirley Temple -> [HELD_OFFICE] -> Chief of Protocol
                """;
        List<String> mdBridges = MultiHopRagBenchmarkRunner.extractBridgeEntities(
                markdownOut, "What government position was held by the woman who portrayed Corliss Archer in the film Kiss and Tell?");
        assertEquals(List.of("Shirley Temple", "Chief of Protocol"), mdBridges);
    }

    @Test
    void loadsTwoWikiMultiHopQaBalanced(@TempDir Path tempDir) throws Exception {
        Path hfJson = tempDir.resolve("2wiki_hf.json");
        Files.writeString(hfJson, """
                {
                  "rows": [
                    {
                      "row": {
                        "id": "2w-1",
                        "type": "compositional",
                        "question": "Where was the director of Polish-Russian War born?",
                        "answer": "Warsaw",
                        "supporting_facts": {"title": ["Polish-Russian War (film)", "Xawery Żuławski"], "sent_id": [0, 0]},
                        "context": {
                          "title": ["Polish-Russian War (film)", "Xawery Żuławski", "Distractor Film"],
                          "sentences": [
                            ["Polish-Russian War is a 2009 film directed by Xawery Żuławski."],
                            ["Xawery Żuławski was born in Warsaw, Poland."],
                            ["Unrelated movie paragraph."]
                          ]
                        }
                      }
                    },
                    {
                      "row": {
                        "id": "2w-2",
                        "type": "comparison",
                        "question": "Which film came out first, Blind Shaft or The Mask of Fu Manchu?",
                        "answer": "The Mask of Fu Manchu",
                        "supporting_facts": {"title": ["Blind Shaft", "The Mask of Fu Manchu"], "sent_id": [0, 0]},
                        "context": {
                          "title": ["Blind Shaft", "The Mask of Fu Manchu"],
                          "sentences": [
                            ["Blind Shaft is a 2003 film."],
                            ["The Mask of Fu Manchu is a 1932 film."]
                          ]
                        }
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        MultiHopRagBenchmarkRunner.MaterializedDataset ds =
                MultiHopRagBenchmarkRunner.loadTwoWikiMultiHopQa(hfJson, tempDir.resolve("2wiki-corpus"), 2, 0);
        assertEquals(2, ds.items().size());
        assertEquals("compositional", ds.items().get(0).questionType());
        assertEquals("comparison", ds.items().get(1).questionType());
        assertEquals(2, ds.items().get(0).goldDocFiles().size());
        assertEquals(4, ds.documentCount());
    }

    @Test
    void loadsPubMedQaBalanced(@TempDir Path tempDir) throws Exception {
        Path hfJson = tempDir.resolve("pubmedqa_hf.json");
        Files.writeString(hfJson, """
                {
                  "rows": [
                    {
                      "row": {
                        "pubid": 21645374,
                        "question": "Do mitochondria play a role in remodelling lace plant leaves during programmed cell death?",
                        "final_decision": "yes",
                        "long_answer": "Results depicted mitochondrial dynamics in vivo.",
                        "context": {
                          "contexts": ["Programmed cell death is regulated in lace plant leaves."],
                          "labels": ["BACKGROUND"],
                          "meshes": ["Mitochondria", "Apoptosis"]
                        }
                      }
                    },
                    {
                      "row": {
                        "pubid": 16418930,
                        "question": "Landolt C and snellen e acuity: differences in strabismus amblyopia?",
                        "final_decision": "no",
                        "long_answer": "No significant difference was observed.",
                        "context": {
                          "contexts": ["Visual acuity was measured using Landolt C and Snellen E charts."],
                          "labels": ["METHODS"],
                          "meshes": ["Amblyopia"]
                        }
                      }
                    },
                    {
                      "row": {
                        "pubid": 19000001,
                        "question": "Is treatment X superior to placebo in subgroup Y?",
                        "final_decision": "maybe",
                        "long_answer": "Evidence was inconclusive.",
                        "context": {
                          "contexts": ["Subgroup analysis showed mixed trends."],
                          "labels": ["RESULTS"],
                          "meshes": ["Clinical Trials"]
                        }
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        MultiHopRagBenchmarkRunner.MaterializedDataset ds =
                MultiHopRagBenchmarkRunner.loadPubMedQa(hfJson, tempDir.resolve("pubmed-corpus"), 3);
        assertEquals(3, ds.items().size());
        assertEquals("yes", ds.items().get(0).answer());
        assertEquals("no", ds.items().get(1).answer());
        assertEquals("maybe", ds.items().get(2).answer());
        assertEquals(3, ds.documentCount());
        assertEquals(1, ds.items().get(0).goldDocFiles().size());
    }

    @Test
    void loadsFaithEvalCounterfactualAndUnanswerableBalanced(@TempDir Path tempDir) throws Exception {
        Path cfJson = tempDir.resolve("fe_cf.json");
        Files.writeString(cfJson, """
                {
                  "rows": [
                    {
                      "row": {
                        "id": "Mercury_7175875",
                        "question": "Which is the most likely effect of increased rotation?",
                        "answer": "Planetary gravity will become stronger.",
                        "choices": {
                          "label": ["A", "B"],
                          "text": ["Planetary days will become shorter.", "Planetary gravity will become stronger."]
                        },
                        "context": "Researchers found faster rotation increases equatorial gravitational pull."
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);
        Path unJson = tempDir.resolve("fe_un.json");
        Files.writeString(unJson, """
                {
                  "rows": [
                    {
                      "row": {
                        "qid": "00db38fb",
                        "question": "What did the Mongol elites wish Buyantu didn't do?",
                        "context": "Buyantu Khan was a competent emperor who reintroduced imperial examinations."
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        MultiHopRagBenchmarkRunner.MaterializedDataset ds = MultiHopRagBenchmarkRunner.loadFaithEval(
                cfJson, unJson, tempDir.resolve("fe-corpus"), 2);
        assertEquals(2, ds.items().size());
        assertEquals("counterfactual", ds.items().get(0).questionType());
        assertFalse(ds.items().get(0).expectAbstention());
        assertEquals("Planetary gravity will become stronger.", ds.items().get(0).answer());
        assertEquals("null_query", ds.items().get(1).questionType());
        assertTrue(ds.items().get(1).expectAbstention());
        assertEquals(2, ds.documentCount());
    }

    @Test
    void loadsSciFactBalancedAcrossSupportContradictAndNei(@TempDir Path tempDir) throws Exception {
        Path corpus = tempDir.resolve("corpus.jsonl");
        Files.writeString(corpus, """
                {"doc_id": 101, "title": "Vitamin D study", "abstract": ["Vitamin D reduces deficiency risk."]}
                {"doc_id": 202, "title": "Antiretroviral study", "abstract": ["Antiretroviral therapy reduces tuberculosis rates."]}
                {"doc_id": 303, "title": "Unrelated cohort", "abstract": ["General blood pressure baselines were recorded."]}
                {"doc_id": 404, "title": "Distractor paper", "abstract": ["Extra abstract for retrieval noise."]}
                """, StandardCharsets.UTF_8);
        Path claims = tempDir.resolve("claims_dev.jsonl");
        Files.writeString(claims, """
                {"id": 1, "claim": "Vitamin D reduces deficiency risk.", "evidence": {"101": [{"label": "SUPPORT", "sentences": [0]}]}, "cited_doc_ids": [101]}
                {"id": 2, "claim": "Antiretroviral therapy increases tuberculosis.", "evidence": {"202": [{"label": "CONTRADICT", "sentences": [0]}]}, "cited_doc_ids": [202]}
                {"id": 3, "claim": "Drug Z cures condition Q.", "evidence": {}, "cited_doc_ids": [303]}
                """, StandardCharsets.UTF_8);

        MultiHopRagBenchmarkRunner.MaterializedDataset ds = MultiHopRagBenchmarkRunner.loadSciFact(
                claims, corpus, tempDir.resolve("sf-corpus"), 3, 1);
        assertEquals(3, ds.items().size());
        assertEquals(4, ds.documentCount());
        assertEquals("SUPPORTED", ds.items().get(0).answer());
        assertEquals("REFUTED", ds.items().get(1).answer());
        assertEquals("Insufficient information.", ds.items().get(2).answer());
        assertTrue(ds.items().get(2).expectAbstention());
    }

    @Test
    void loadsDropBoolQAndRagBenchBalanced(@TempDir Path tempDir) throws Exception {
        Path dropJson = tempDir.resolve("drop.json");
        Files.writeString(dropJson, """
                {
                  "rows": [
                    {
                      "row": {
                        "section_id": "nfl_1",
                        "query_id": "q1",
                        "passage": "Kris Brown kicked 53-yard, 24-yard, and 40-yard field goals.",
                        "question": "How many field goals did Kris Brown kick?",
                        "answers_spans": {"spans": ["2", "3", "3", "3"], "types": ["number", "number", "number", "number"]}
                      }
                    },
                    {
                      "row": {
                        "section_id": "nfl_2",
                        "query_id": "q2",
                        "passage": "Chaz Schilens caught the opening touchdown pass.",
                        "question": "Who scored the first touchdown?",
                        "answers_spans": {"spans": ["Chaz Schilens"], "types": ["span"]}
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset dropDs =
                MultiHopRagBenchmarkRunner.loadDrop(dropJson, tempDir.resolve("drop-corpus"), 2);
        assertEquals(2, dropDs.items().size());
        assertEquals("3", dropDs.items().get(0).answer());
        assertEquals("drop_number", dropDs.items().get(0).questionType());
        assertEquals("Chaz Schilens", dropDs.items().get(1).answer());

        Path boolqJson = tempDir.resolve("boolq.json");
        Files.writeString(boolqJson, """
                {
                  "rows": [
                    {"row": {"question": "is house tax same as property tax", "answer": true, "passage": "Property tax or house tax is a local tax on buildings."}},
                    {"row": {"question": "does ethanol take more energy than it produces", "answer": false, "passage": "One unit of fossil-fuel energy produces 1.3 units of corn ethanol energy."}}
                  ]
                }
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset boolqDs =
                MultiHopRagBenchmarkRunner.loadBoolQ(boolqJson, tempDir.resolve("boolq-corpus"), 2);
        assertEquals(2, boolqDs.items().size());
        assertEquals("Yes", boolqDs.items().get(0).answer());
        assertEquals("No", boolqDs.items().get(1).answer());

        Path rbJson = tempDir.resolve("ragbench_cuad.json");
        Files.writeString(rbJson, """
                {
                  "rows": [
                    {
                      "row": {
                        "id": "cuad-1",
                        "question": "What is the governing law of this agreement?",
                        "documents": ["Section 14: This Agreement shall be governed by the laws of the State of Delaware."],
                        "response": "The governing law is the State of Delaware.",
                        "adherence_score": true
                      }
                    },
                    {
                      "row": {
                        "id": "cuad-2",
                        "question": "Is there a non-compete clause?",
                        "documents": ["Section 8: Neither party grants exclusivity to the other."],
                        "response": "Yes, a 5-year worldwide non-compete applies.",
                        "adherence_score": false
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset rbDs =
                MultiHopRagBenchmarkRunner.loadRagBench("cuad", rbJson, tempDir.resolve("rb-corpus"), 2);
        assertEquals(2, rbDs.items().size());
        assertEquals("SUPPORTED", rbDs.items().get(0).answer());
        assertEquals("REFUTED", rbDs.items().get(1).answer());
    }

    @Test
    void loadsTabFactBalancedOfflineAndRendersHashCsv(@TempDir Path tempDir) throws Exception {
        Path claims = tempDir.resolve("tabfact_r1.json");
        Files.writeString(claims, """
                {
                  "t1.html.csv": [["week 8 attendance was 48667"], [1], "1982 new orleans saints season"],
                  "t2.html.csv": [["week 1 attendance was 99999"], [0], "1983 chicago bears season"]
                }
                """, StandardCharsets.UTF_8);
        Path smallIds = tempDir.resolve("small_ids.json");
        Files.writeString(smallIds, """
                ["t1.html.csv", "t2.html.csv"]
                """, StandardCharsets.UTF_8);
        Path cache = tempDir.resolve("tf-cache");
        Files.createDirectories(cache);
        Files.writeString(cache.resolve("t1.html.csv"), "week#attendance\n8#48667\n", StandardCharsets.UTF_8);
        Files.writeString(cache.resolve("t2.html.csv"), "week#attendance\n1#56600\n", StandardCharsets.UTF_8);

        MultiHopRagBenchmarkRunner.MaterializedDataset ds = MultiHopRagBenchmarkRunner.loadTabFact(
                claims, smallIds, cache, tempDir.resolve("tf-corpus"), 2);
        assertEquals(2, ds.items().size());
        assertEquals(2, ds.documentCount());
        assertEquals("SUPPORTED", ds.items().get(0).answer());
        assertEquals("REFUTED", ds.items().get(1).answer());
        assertTrue(Files.readString(tempDir.resolve("tf-corpus").resolve(ds.items().get(0).goldDocFiles().get(0)))
                .contains("| week | attendance |"));
    }

    @Test
    void loadsFramesOfflineWithWikiCacheAndUrlDecoding(@TempDir Path tempDir) throws Exception {
        Path hfJson = tempDir.resolve("frames.json");
        Files.writeString(hfJson, """
                {
                  "rows": [
                    {
                      "row": {
                        "Unnamed: 0": 1,
                        "Prompt": "What is the Dewey classification of Charlotte Bronte's 1847 novel?",
                        "Answer": "823.8",
                        "reasoning_types": "Numerical reasoning | Tabular reasoning",
                        "wikipedia_link_1": "https://en.wikipedia.org/wiki/Charlotte_Bront%C3%AB",
                        "wikipedia_link_2": "https://en.wikipedia.org/wiki/Jane_Eyre"
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);
        Path wikiCache = tempDir.resolve("wiki-cache");
        Files.createDirectories(wikiCache);
        Files.writeString(wikiCache.resolve("Charlotte_Bront_.txt"), "# Charlotte Brontë\n\nAuthor of Jane Eyre.\n");
        Files.writeString(wikiCache.resolve("Jane_Eyre.txt"), "# Jane Eyre\n\nPublished 1847, Dewey 823.8.\n");

        MultiHopRagBenchmarkRunner.MaterializedDataset ds = MultiHopRagBenchmarkRunner.loadFrames(
                hfJson, wikiCache, tempDir.resolve("frames-corpus"), 2);
        assertEquals(1, ds.items().size());
        assertEquals(2, ds.documentCount());
        assertEquals("823.8", ds.items().get(0).answer());
        assertEquals("frames_tabular", ds.items().get(0).questionType());
        assertEquals(2, ds.items().get(0).goldDocFiles().size());
    }

    @Test
    void loadsHoverStratifiedAcrossHopDepths(@TempDir Path tempDir) throws Exception {
        Path hfJson = tempDir.resolve("hover.json");
        Files.writeString(hfJson, """
                [
                  {
                    "uid": "u-10",
                    "claim": "Claim 2-hop supported.",
                    "label": "SUPPORTED",
                    "num_hops": 2,
                    "supporting_facts": [["Doc_A", 0], ["Doc_B", 1]]
                  },
                  {
                    "uid": "u-20",
                    "claim": "Claim 3-hop not supported.",
                    "label": "NOT_SUPPORTED",
                    "num_hops": 3,
                    "supporting_facts": [["Doc_A", 0], ["Doc_C", 1]]
                  },
                  {
                    "uid": "u-30",
                    "claim": "Claim 4-hop supported.",
                    "label": "SUPPORTED",
                    "num_hops": 4,
                    "supporting_facts": [["Doc_B", 0], ["Doc_D", 1]]
                  }
                ]
                """, StandardCharsets.UTF_8);
        Path wikiCache = tempDir.resolve("wiki-cache");
        Files.createDirectories(wikiCache);
        for (String d : List.of("Doc_A", "Doc_B", "Doc_C", "Doc_D")) {
            Files.writeString(wikiCache.resolve(d + ".txt"), "# " + d + "\n\nFacts for " + d + ".\n");
        }

        MultiHopRagBenchmarkRunner.MaterializedDataset ds = MultiHopRagBenchmarkRunner.loadHover(
                hfJson, wikiCache, tempDir.resolve("hover-corpus"), 3);
        assertEquals(3, ds.items().size());
        assertEquals(4, ds.documentCount());
        assertEquals("hover_2hop", ds.items().get(0).questionType());
        assertEquals("SUPPORTED", ds.items().get(0).answer());
        assertEquals("hover_3hop", ds.items().get(1).questionType());
        assertEquals("NOT_SUPPORTED", ds.items().get(1).answer());
        assertEquals("hover_4hop", ds.items().get(2).questionType());
        assertEquals("SUPPORTED", ds.items().get(2).answer());
    }

    @Test
    void loadsHybridQaOfflineTableAndLinkedPassages(@TempDir Path tempDir) throws Exception {
        Path devJson = tempDir.resolve("hybridqa_dev.json");
        Files.writeString(devJson, """
                [
                  {
                    "question_id": "q1",
                    "question": "What is the middle name of the player ranked 2 in rushing yards?",
                    "table_id": "NFL_Rushing_0",
                    "answer-text": "Jerry"
                  }
                ]
                """, StandardCharsets.UTF_8);
        Path cache = tempDir.resolve("hqa-cache");
        Files.createDirectories(cache);
        Files.writeString(cache.resolve("tbl_NFL_Rushing_0.json"), """
                {
                  "title": "NFL career rushing yards leaders",
                  "intro": "Top running backs in NFL history.",
                  "header": [["Rank", []], ["Player", []]],
                  "data": [
                    [["1", []], ["Emmitt Smith", ["/wiki/Emmitt_Smith"]]],
                    [["2", []], ["Walter Payton", ["/wiki/Walter_Payton"]]]
                  ]
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(cache.resolve("req_NFL_Rushing_0.json"), """
                {
                  "/wiki/Emmitt_Smith": "Emmitt James Smith III was a running back.",
                  "/wiki/Walter_Payton": "Walter Jerry Payton was a running back for the Chicago Bears."
                }
                """, StandardCharsets.UTF_8);

        MultiHopRagBenchmarkRunner.MaterializedDataset ds = MultiHopRagBenchmarkRunner.loadHybridQa(
                devJson, cache, tempDir.resolve("hqa-corpus"), 1);
        assertEquals(1, ds.items().size());
        assertEquals(3, ds.documentCount());
        assertEquals("Jerry", ds.items().get(0).answer());
        assertEquals(3, ds.items().get(0).goldDocFiles().size());
        assertTrue(Files.readString(tempDir.resolve("hqa-corpus").resolve("hqa_tbl_NFL_Rushing_0.txt"))
                .contains("| 2 | Walter Payton |"));
        assertTrue(Files.readString(tempDir.resolve("hqa-corpus").resolve("hqa_wiki_Walter_Payton.txt"))
                .contains("Walter Jerry Payton"));
    }

    @Test
    void opposingVerificationVerdictsScoreZeroF1AndLoadsFeverBalanced(@TempDir Path tempDir) throws Exception {
        // Guard against SUPPORTED vs NOT_SUPPORTED partial token overlap (used to score 0.67).
        MultiHopQaScorer.QaScore opposite = MultiHopQaScorer.scoreQaMulti(
                "<FINAL_ANSWER>SUPPORTED</FINAL_ANSWER>",
                List.of("NOT_SUPPORTED", "NOT SUPPORTED", "REFUTED"),
                false);
        assertEquals(0.0, opposite.f1(), 1e-9);
        assertFalse(opposite.exactMatch());

        // Guard against lone multiple-choice letter "A" being stripped as an English article and scored as abstention.
        assertFalse(MultiHopQaScorer.isAbstention("A"));
        MultiHopQaScorer.QaScore choiceA = MultiHopQaScorer.scoreQaMulti(
                "<FINAL_ANSWER>A</FINAL_ANSWER>",
                List.of("A", "A)", "Some option text"),
                false);
        assertEquals(1.0, choiceA.f1(), 1e-9);
        assertTrue(choiceA.exactMatch());
        assertFalse(choiceA.abstained());

        Path hfJson = tempDir.resolve("fever.json");
        Files.writeString(hfJson, """
                {
                  "rows": [
                    {
                      "row": {
                        "original_id": 1,
                        "claim": "Larry the Cable Guy series finale aired on August 28th, 2013.",
                        "label": "SUPPORTS",
                        "evidence": [["Larry_the_Cable_Guy", "14", "The series finale aired August 28 , 2013 ."]]
                      }
                    },
                    {
                      "row": {
                        "original_id": 2,
                        "claim": "Jackie (2016 film) was directed by Peter Jackson.",
                        "label": "REFUTES",
                        "evidence": [["Jackie_-LRB-2016_film-RRB-", "0", "Jackie is a 2016 film directed by Pablo Larrain ."]]
                      }
                    },
                    {
                      "row": {
                        "original_id": 3,
                        "claim": "Jean-Michel Basquiat died in his home office.",
                        "label": "NOT ENOUGH INFO",
                        "evidence": [["Jean-Michel", "168", "Jean Michel -LRB- poet -RRB- was a French poet ."]]
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        MultiHopRagBenchmarkRunner.MaterializedDataset ds =
                MultiHopRagBenchmarkRunner.loadFever(hfJson, tempDir.resolve("fever-corpus"), 3);
        assertEquals(3, ds.items().size());
        assertEquals(3, ds.documentCount());
        assertEquals("SUPPORTED", ds.items().get(0).answer());
        assertEquals("REFUTED", ds.items().get(1).answer());
        assertTrue(ds.items().get(2).expectAbstention());
        assertTrue(Files.readString(tempDir.resolve("fever-corpus").resolve(ds.items().get(1).goldDocFiles().get(0)))
                .contains("# Jackie (2016 film)"));
    }

    @Test
    void loadsStrategyQaMultiRcAndNarrativeQaOffline(@TempDir Path tempDir) throws Exception {
        Path sqaJson = tempDir.resolve("sqa.json");
        Files.writeString(sqaJson, """
                {"rows":[
                  {"row":{"qid":"q1","term":"Apollo 13","description":"Moon mission","question":"Was recovery ship named after WWII battle?","answer":true,"facts":"Recovered by USS Iwo Jima, named after Battle of Iwo Jima."}},
                  {"row":{"qid":"q2","term":"Pluto","description":"Dwarf planet","question":"Is Pluto a star?","answer":false,"facts":"Pluto is a dwarf planet in the Kuiper belt."}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset sqa =
                MultiHopRagBenchmarkRunner.loadStrategyQa(sqaJson, tempDir.resolve("sqa-c"), 2);
        assertEquals(2, sqa.items().size());
        assertEquals("Yes", sqa.items().get(0).answer());
        assertEquals("No", sqa.items().get(1).answer());

        Path mrcJson = tempDir.resolve("mrc.json");
        Files.writeString(mrcJson, """
                {"rows":[
                  {"row":{"paragraph":"Force depends on mass.","question":"Does mass matter?","answer":"Yes","label":1,"idx":{"paragraph":0,"question":0,"answer":0}}},
                  {"row":{"paragraph":"Force depends on mass.","question":"Does mass matter?","answer":"No","label":0,"idx":{"paragraph":0,"question":0,"answer":1}}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset mrc =
                MultiHopRagBenchmarkRunner.loadMultiRc(mrcJson, tempDir.resolve("mrc-c"), 2);
        assertEquals(2, mrc.items().size());
        assertEquals(1, mrc.documentCount());
        assertEquals("SUPPORTED", mrc.items().get(0).answer());
        assertEquals("REFUTED", mrc.items().get(1).answer());

        Path nqaJson = tempDir.resolve("nqa.json");
        Files.writeString(nqaJson, """
                {"rows":[
                  {"row":{
                    "document":{"id":"d1","kind":"movie","text":"Chapter 1: Alice met Bob in Paris.","summary":{"title":"Paris Story","text":"Summary"}},
                    "question":{"text":"Where did Alice meet Bob?"},
                    "answers":[{"text":"Paris"},{"text":"in Paris"}]
                  }}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset nqa =
                MultiHopRagBenchmarkRunner.loadNarrativeQa(nqaJson, tempDir.resolve("nqa-c"), 1);
        assertEquals(1, nqa.items().size());
        assertEquals(1, nqa.documentCount());
        assertEquals("Paris", nqa.items().get(0).answer());
        assertTrue(nqa.items().get(0).question().contains("Story: Paris Story"));
    }

    @Test
    void loadsQualityTriviaQaAndSciQOffline(@TempDir Path tempDir) throws Exception {
        Path qualJson = tempDir.resolve("qual.json");
        Files.writeString(qualJson, """
                {"rows":[
                  {"row":{"article_id":101,"question_unique_id":"q1","title":"Star Voyage","author":"A. Writer","article":"Captain Ada steered to Mars.","question":"Where did Captain Ada steer?","options":["Venus","Mars","Jupiter","Saturn"],"gold_label":2,"difficult":1}},
                  {"row":{"article_id":101,"question_unique_id":"q2","title":"Star Voyage","author":"A. Writer","article":"Captain Ada steered to Mars.","question":"Who was captain?","options":["Bob","Carol","Ada","Dan"],"gold_label":3,"difficult":0}},
                  {"row":{"article_id":101,"question_unique_id":"q3","title":"Star Voyage","author":"A. Writer","article":"Captain Ada steered to Mars.","question":"Dummy 4?","options":["A","B","C","D"],"gold_label":4,"difficult":0}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset qual =
                MultiHopRagBenchmarkRunner.loadQuality(qualJson, tempDir.resolve("qual-c"), 2);
        assertEquals(2, qual.items().size());
        assertEquals("B", qual.items().get(0).answer());
        assertEquals("quality_hard", qual.items().get(0).questionType());
        assertEquals("C", qual.items().get(1).answer());

        Path tqaJson = tempDir.resolve("tqa.json");
        Files.writeString(tqaJson, """
                {"rows":[
                  {"row":{"question_id":"t1","question":"Who directed Jaws?","answer":{"value":"Steven Spielberg","aliases":["Spielberg","Steven Allan Spielberg"]},"entity_pages":{"title":["Jaws (film)"],"wiki_context":["Jaws is a 1975 thriller directed by Steven Spielberg."]}}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset tqa =
                MultiHopRagBenchmarkRunner.loadTriviaQa(tqaJson, tempDir.resolve("tqa-c"), 1);
        assertEquals(1, tqa.items().size());
        assertEquals("Steven Spielberg", tqa.items().get(0).answer());
        assertTrue(tqa.items().get(0).allGoldAnswers().contains("Spielberg"));

        Path sciqJson = tempDir.resolve("sciq.json");
        Files.writeString(sciqJson, """
                {"rows":[
                  {"row":{"question":"Compounds accepting electrons are called what?","correct_answer":"oxidants","support":"Compounds that accept electrons are called oxidants."}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset sciq =
                MultiHopRagBenchmarkRunner.loadSciQ(sciqJson, tempDir.resolve("sciq-c"), 1);
        assertEquals(1, sciq.items().size());
        assertEquals("oxidants", sciq.items().get(0).answer());
    }

    @Test
    void loadsContractNliHaluBenchAndFinderOffline(@TempDir Path tempDir) throws Exception {
        Path cnliJson = tempDir.resolve("cnli.json");
        Files.writeString(cnliJson, """
                {"rows":[
                  {"row":{"sentence1":"Recipient must return all Confidential Information on termination.","sentence2":"Receiving Party shall return Confidential Information upon termination.","gold_label":"entailment"}},
                  {"row":{"sentence1":"Recipient may share Confidential Information with affiliates without consent.","sentence2":"Receiving Party shall not disclose Confidential Information to third parties.","gold_label":"contradiction"}},
                  {"row":{"sentence1":"Agreement is governed by the laws of Delaware.","sentence2":"Receiving Party shall not reverse engineer objects.","gold_label":"neutral"}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset cnli =
                MultiHopRagBenchmarkRunner.loadContractNli(cnliJson, tempDir.resolve("cnli-c"), 3);
        assertEquals(3, cnli.items().size());
        assertEquals("ENTAILMENT", cnli.items().get(0).answer());
        assertEquals("CONTRADICTION", cnli.items().get(1).answer());
        assertEquals("NEUTRAL", cnli.items().get(2).answer());
        assertEquals(0.0, MultiHopQaScorer.scoreQa("<FINAL_ANSWER>ENTAILMENT</FINAL_ANSWER>", "CONTRADICTION", false).f1());

        Path hbJson = tempDir.resolve("hb.json");
        Files.writeString(hbJson, """
                {"rows":[
                  {"row":{"id":"h1","passage":"Q1 revenue was $10M.","question":"What was Q1 revenue?","answer":"$10M","label":"PASS","source_ds":"FinanceBench"}},
                  {"row":{"id":"h2","passage":"Q1 revenue was $10M.","question":"What was Q1 revenue?","answer":"$99M","label":"FAIL","source_ds":"FinanceBench"}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset hb =
                MultiHopRagBenchmarkRunner.loadHaluBench(hbJson, tempDir.resolve("hb-c"), 2);
        assertEquals(2, hb.items().size());
        assertEquals(1, hb.documentCount()); // identical passage deduplicated
        assertEquals("PASS", hb.items().get(0).answer());
        assertEquals("FAIL", hb.items().get(1).answer());
        assertEquals(0.0, MultiHopQaScorer.scoreQa("<FINAL_ANSWER>PASS</FINAL_ANSWER>", "FAIL", false).f1());

        Path finderJson = tempDir.resolve("finder.json");
        Files.writeString(finderJson, """
                {"rows":[
                  {"row":{"_id":"f1","text":"Delta in CBOE revenue 2021-2023.","category":"Financials","type":"Subtract","references":["CBOE Data & Access Solutions revenue: 2023 = 539.2, 2021 = 427.7."],"answer":"$111.5 million"}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset finder =
                MultiHopRagBenchmarkRunner.loadFinder(finderJson, tempDir.resolve("finder-c"), 1);
        assertEquals(1, finder.items().size());
        assertEquals(1, finder.documentCount());
        assertEquals("$111.5 million", finder.items().get(0).answer());
    }

    @Test
    void loadMuSiQueHardPrioritizesDistinctTailChainsAndAnswers(@TempDir Path tempDir) throws Exception {
        Path p3 = tempDir.resolve("mq3.json");
        Path p4 = tempDir.resolve("mq4.json");
        Files.writeString(p3, """
                {"rows":[
                  {"row":{"id":"3hop1__1_2_99","question":"Q3a?","answer":"Alpha","answerable":true,"paragraphs":[{"title":"T1","paragraph_text":"Alpha text.","is_supporting":true}]}},
                  {"row":{"id":"3hop1__3_2_99","question":"Q3b duplicate tail?","answer":"Alpha","answerable":true,"paragraphs":[{"title":"T2","paragraph_text":"Alpha text 2.","is_supporting":true}]}},
                  {"row":{"id":"3hop1__4_5_88","question":"Q3c distinct?","answer":"Beta","answerable":true,"paragraphs":[{"title":"T3","paragraph_text":"Beta text.","is_supporting":true}]}}
                ]}
                """, StandardCharsets.UTF_8);
        Files.writeString(p4, """
                {"rows":[
                  {"row":{"id":"4hop1__1_2_3_77","question":"Q4a?","answer":"Gamma","answerable":true,"paragraphs":[{"title":"T4","paragraph_text":"Gamma text.","is_supporting":true}]}},
                  {"row":{"id":"4hop1__9_2_3_77","question":"Q4b duplicate tail?","answer":"Gamma","answerable":true,"paragraphs":[{"title":"T5","paragraph_text":"Gamma text 2.","is_supporting":true}]}},
                  {"row":{"id":"4hop1__6_7_8_66","question":"Q4c distinct?","answer":"Delta","answerable":true,"paragraphs":[{"title":"T6","paragraph_text":"Delta text.","is_supporting":true}]}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset ds =
                MultiHopRagBenchmarkRunner.loadMuSiQueHard(p3, p4, tempDir.resolve("mq-hard-c"), 4, 1);
        assertEquals(4, ds.items().size());
        assertEquals(List.of("Alpha", "Gamma", "Beta", "Delta"),
                ds.items().stream().map(MultiHopRagBenchmarkRunner.MultiHopItem::answer).toList());
    }

    @Test
    void loadsMultiHierttFetaQaLongBenchV2AndAsqaOffline(@TempDir Path tempDir) throws Exception {
        // 1. MultiHiertt (HTML table -> Markdown pipe table + prose)
        Path mhJson = tempDir.resolve("mh.json");
        Files.writeString(mhJson, """
                {"rows":[
                  {"row":{
                    "uid":"mh-01",
                    "tables":["<table><tr><th>Metric</th><th>2020</th><th>2021</th></tr><tr><td>Revenue</td><td>100</td><td>150</td></tr></table>"],
                    "paragraphs":["Total revenue grew by 50 million."],
                    "qa":{"question":"What was the revenue change from 2020 to 2021?","answer":50,"question_type":"arithmetic"}
                  }}
                ]}
                """, StandardCharsets.UTF_8);
        Path mhCorpus = tempDir.resolve("mh-c");
        List<OfficeQaBenchmarkRunner.OfficeQaItem> mhItems =
                OfficeQaBenchmarkRunner.loadMultiHiertt(mhJson, mhCorpus, 1);
        assertEquals(1, mhItems.size());
        assertEquals("50", mhItems.get(0).answer());
        assertEquals("hard", mhItems.get(0).difficulty());
        String mhDoc = Files.readString(mhCorpus.resolve(mhItems.get(0).sourceFiles().get(0)));
        assertTrue(mhDoc.contains("| Metric | 2020 | 2021 |"), mhDoc);
        assertTrue(mhDoc.contains("| Revenue | 100 | 150 |"), mhDoc);

        // 2. FeTaQA (table_array -> Markdown pipe table)
        Path fqJson = tempDir.resolve("fetaqa.json");
        Files.writeString(fqJson, """
                {"rows":[
                  {"row":{
                    "feta_id":42,
                    "table_page_title":"Shagun Sharma",
                    "table_section_title":"Television",
                    "table_array":[["Year","Title","Role"],["2019","Laal Ishq","Pernia"]],
                    "question":"What show was Shagun Sharma in during 2019?",
                    "answer":"In 2019, Shagun Sharma played Pernia in Laal Ishq."
                  }}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset fq =
                MultiHopRagBenchmarkRunner.loadFetaQa(fqJson, tempDir.resolve("fq-c"), 1);
        assertEquals(1, fq.items().size());
        assertEquals(1, fq.documentCount());
        assertTrue(Files.readString(tempDir.resolve("fq-c").resolve(fq.items().get(0).goldDocFiles().get(0)))
                .contains("| Year | Title | Role |"));

        // 3. LongBench v2 (4-choice A/B/C/D)
        Path lbJson = tempDir.resolve("lb2.json");
        Files.writeString(lbJson, """
                {"rows":[
                  {"row":{
                    "_id":"abc1",
                    "domain":"Single-Document QA",
                    "sub_domain":"Financial",
                    "difficulty":"hard",
                    "length":"short",
                    "question":"Which quarter led growth?",
                    "choice_A":"Q1","choice_B":"Q2","choice_C":"Q3","choice_D":"Q4",
                    "answer":"C",
                    "context":"Q3 led annual growth at 18%."
                  }}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset lb =
                MultiHopRagBenchmarkRunner.loadLongBenchV2(lbJson, tempDir.resolve("lb-c"), 1);
        assertEquals(1, lb.items().size());
        assertEquals("C", lb.items().get(0).answer());
        assertTrue(lb.items().get(0).allGoldAnswers().contains("Q3"));

        // 4. ASQA (ambiguous multi-doc QA)
        Path asqaJson = tempDir.resolve("asqa.json");
        Files.writeString(asqaJson, """
                {"rows":[
                  {"row":{
                    "sample_id":"s1",
                    "ambiguous_question":"Who is the original artist of Sound of Silence?",
                    "qa_pairs":[{"context":"Simon & Garfunkel released it in 1964.","wikipage":"The Sound of Silence"}],
                    "annotations":[{"knowledge":[{"content":"Dami Im sang Sound of Silence in 2016.","wikipage":"Sound of Silence (Dami Im)"}],"long_answer":"Simon & Garfunkel in 1964 and Dami Im in 2016."}]
                  }}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset asqa =
                MultiHopRagBenchmarkRunner.loadAsqa(asqaJson, tempDir.resolve("asqa-c"), 1);
        assertEquals(1, asqa.items().size());
        assertEquals(2, asqa.documentCount());
        assertTrue(asqa.items().get(0).answer().contains("Dami Im"));
    }

    @Test
    void loadsTableBenchQasperQmsumAndLegalBenchPrivacyOffline(@TempDir Path tempDir) throws Exception {
        // 1. TableBench (skips DataAnalysis, balances Aggregation + Ranking, emits Markdown table)
        Path tbJsonl = tempDir.resolve("tb.jsonl");
        Files.writeString(tbJsonl,
                "{\"id\":\"a1\",\"qtype\":\"NumericalReasoning\",\"qsubtype\":\"Aggregation\",\"table\":{\"columns\":[\"season\",\"cyclones\"],\"data\":[[\"1990\",\"10\"],[\"1991\",\"12\"]]},\"question\":\"Average cyclones?\",\"answer\":\"11\"}\n"
                        + "{\"id\":\"d1\",\"qtype\":\"DataAnalysis\",\"qsubtype\":\"DescriptiveAnalysis\",\"table\":{\"columns\":[\"a\"],\"data\":[[\"1\"]]},\"question\":\"Describe\",\"answer\":\"Essay\"}\n"
                        + "{\"id\":\"r1\",\"qtype\":\"NumericalReasoning\",\"qsubtype\":\"Ranking\",\"table\":{\"columns\":[\"year\",\"rate\"],\"data\":[[\"2010\",\"56%\"],[\"2011\",\"68%\"]]},\"question\":\"Highest year?\",\"answer\":\"2011\"}\n",
                StandardCharsets.UTF_8);
        Path tbCorpus = tempDir.resolve("tb-c");
        List<OfficeQaBenchmarkRunner.OfficeQaItem> tb =
                OfficeQaBenchmarkRunner.loadTableBench(tbJsonl, tbCorpus, 4);
        assertEquals(2, tb.size());
        assertTrue(Files.readString(tbCorpus.resolve(tb.get(0).sourceFiles().get(0))).contains("| season | cyclones |"));

        // 2. Qasper (yes_no + extractive + unanswerable across distinct papers)
        Path qasperJson = tempDir.resolve("qasper.json");
        Files.writeString(qasperJson, """
                {
                  "p1": {
                    "title": "Sparse Attention",
                    "abstract": "We propose sparse attention.",
                    "full_text": [{"section_name": "Methods", "paragraphs": ["We use block-sparse masks."]}],
                    "qas": [{"question_id": "q1", "question": "Do they use block-sparse masks?", "answers": [{"answer": {"unanswerable": false, "yes_no": true, "extractive_spans": [], "free_form_answer": "", "evidence": ["We use block-sparse masks."]}}]}]
                  },
                  "p2": {
                    "title": "Dense Retrieval",
                    "abstract": "Dense passage retrieval.",
                    "full_text": [{"section_name": "Setup", "paragraphs": ["Trained on NQ."]}],
                    "qas": [{"question_id": "q2", "question": "What hardware cost?", "answers": [{"answer": {"unanswerable": true, "yes_no": null, "extractive_spans": [], "free_form_answer": "", "evidence": []}}]}]
                  }
                }
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset qasper =
                MultiHopRagBenchmarkRunner.loadQasper(qasperJson, tempDir.resolve("qasper-c"), 2);
        assertEquals(2, qasper.items().size());
        assertEquals("Yes", qasper.items().get(0).answer());
        assertTrue(qasper.items().get(1).expectAbstention());

        // 3. QMSum (meeting transcript split)
        Path qmsumJson = tempDir.resolve("qmsum.json");
        Files.writeString(qmsumJson, """
                {"rows":[
                  {"row":{"id":"m1","pid":"bed001","input":"What did the team decide about the remote?\\n\\nPM: Let's use yellow rubber buttons.","output":"They chose yellow rubber buttons."}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset qmsum =
                MultiHopRagBenchmarkRunner.loadQmsum(qmsumJson, tempDir.resolve("qmsum-c"), 1);
        assertEquals(1, qmsum.items().size());
        assertEquals(1, qmsum.documentCount());
        assertTrue(qmsum.items().get(0).question().contains("remote"));

        // 4. LegalBench PrivacyPolicyQA (Relevant vs Irrelevant)
        Path lbPrivJson = tempDir.resolve("lbpriv.json");
        Files.writeString(lbPrivJson, """
                {"rows":[
                  {"row":{"index":1,"question":"Does it share data?","text":"We disclose data to partners.","answer":"Relevant"}},
                  {"row":{"index":2,"question":"Does it share data?","text":"Effective May 2020.","answer":"Irrelevant"}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset lbPriv =
                MultiHopRagBenchmarkRunner.loadLegalBenchPrivacy(lbPrivJson, tempDir.resolve("lbpriv-c"), 2);
        assertEquals(2, lbPriv.items().size());
        assertEquals("RELEVANT", lbPriv.items().get(0).answer());
        assertEquals("IRRELEVANT", lbPriv.items().get(1).answer());
        assertEquals(0.0, MultiHopQaScorer.scoreQa("<FINAL_ANSWER>RELEVANT</FINAL_ANSWER>", "IRRELEVANT", false).f1());

        // 5. SuperGLUE ReCoRD (entity cloze with aliases)
        Path recJson = tempDir.resolve("record.json");
        Files.writeString(recJson, """
                {"rows":[
                  {"row":{"passage":"Tracy Morgan returns to SNL.","query":"@placeholder returns to SNL.","answers":["Morgan","Tracy Morgan"],"idx":{"passage":0,"query":0}}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset rec =
                MultiHopRagBenchmarkRunner.loadRecord(recJson, tempDir.resolve("rec-c"), 1);
        assertEquals(1, rec.items().size());
        assertTrue(rec.items().get(0).allGoldAnswers().contains("Tracy Morgan"));

        // 6. CoQA (multi-turn conversational QA)
        Path coqaJson = tempDir.resolve("coqa.json");
        Files.writeString(coqaJson, """
                {"rows":[
                  {"row":{"source":"cnn","story":"Cotton was a white kitten in a barn.","questions":["What color was Cotton?","Where did she live?"],"answers":{"input_text":["white","in a barn"]}}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset coqa =
                MultiHopRagBenchmarkRunner.loadCoqa(coqaJson, tempDir.resolve("coqa-c"), 1);
        assertEquals(1, coqa.items().size());
        assertEquals("in a barn", coqa.items().get(0).answer());
        assertTrue(coqa.items().get(0).question().contains("Prior conversation turns:"));

        // 7. LegalBench ContractQA (balanced Yes/No)
        Path lbcqaJson = tempDir.resolve("lbcqa.json");
        Files.writeString(lbcqaJson, """
                {"rows":[
                  {"row":{"index":0,"question":"Compromised credentials?","text":"Company notifies users.","answer":"Yes"}},
                  {"row":{"index":1,"question":"Arbitration?","text":"Governing law is NY.","answer":"No"}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset lbcqa =
                MultiHopRagBenchmarkRunner.loadLegalBenchContractQa(lbcqaJson, tempDir.resolve("lbcqa-c"), 2);
        assertEquals(2, lbcqa.items().size());
        assertEquals("Yes", lbcqa.items().get(0).answer());
        assertEquals("No", lbcqa.items().get(1).answer());
    }

    @Test
    void loadsBioAsqMsMarcoAndLegalBenchCuadOffline(@TempDir Path tempDir) throws Exception {
        // 1. BioASQ PubMed XML parser + offline cache materialization
        String xml = """
                <?xml version="1.0"?>
                <PubmedArticleSet>
                  <PubmedArticle>
                    <MedlineCitation>
                      <PMID Version="1">21784067</PMID>
                      <Article>
                        <ArticleTitle>Papilin is an extracellular matrix glycoprotein.</ArticleTitle>
                        <Abstract>
                          <AbstractText Label="RESULTS">Papilin is a secreted basement membrane protein.</AbstractText>
                        </Abstract>
                      </Article>
                    </MedlineCitation>
                  </PubmedArticle>
                </PubmedArticleSet>
                """;
        var parsed = MultiHopRagBenchmarkRunner.parsePubMedXml(xml);
        assertEquals(1, parsed.size());
        assertTrue(parsed.get("21784067").contains("secreted basement membrane protein"));

        Path pubmedCache = tempDir.resolve("pubmed-cache");
        Files.createDirectories(pubmedCache);
        Files.writeString(pubmedCache.resolve("pmid_21784067.txt"), parsed.get("21784067"), StandardCharsets.UTF_8);
        Path bioJson = tempDir.resolve("bioasq.json");
        Files.writeString(bioJson, """
                {"rows":[
                  {"row":{"id":2,"question":"Is the protein Papilin secreted?","answer":"Yes, papilin is a secreted protein.","relevant_passage_ids":"[21784067]"}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset bio =
                MultiHopRagBenchmarkRunner.loadBioAsq(bioJson, pubmedCache, tempDir.resolve("bio-c"), 1);
        assertEquals(1, bio.items().size());
        assertEquals(1, bio.documentCount());
        assertEquals("bioasq_yesno", bio.items().get(0).questionType());
        assertEquals(List.of("bioasq_pmid_21784067.txt"), bio.items().get(0).goldDocFiles());
        assertTrue(bio.items().get(0).allGoldAnswers().contains("Yes"));
        assertTrue(bio.items().get(0).goldEvidenceSnippets().get(0).contains("secreted basement membrane protein"));

        // 2. MS MARCO v2.1 (official answerable protocol skips noisy No Answer Present rows)
        Path msmJson = tempDir.resolve("msmarco.json");
        Files.writeString(msmJson, """
                {"rows":[
                  {"row":{
                    "query_id":101,
                    "query":". what is a corporation?",
                    "query_type":"DESCRIPTION",
                    "answers":["Yes, a company authorized to act as a single entity."],
                    "wellFormedAnswers":[],
                    "passages":{
                      "is_selected":[0,1],
                      "passage_text":["Distractor snippet.","A corporation is a company authorized to act as a single entity."],
                      "url":["http://a.test","http://b.test"]
                    }
                  }},
                  {"row":{
                    "query_id":102,
                    "query":"what is the secret password?",
                    "query_type":"ENTITY",
                    "answers":["No Answer Present."],
                    "wellFormedAnswers":[],
                    "passages":{
                      "is_selected":[0],
                      "passage_text":["Unrelated web snippet."],
                      "url":["http://c.test"]
                    }
                  }}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset msm =
                MultiHopRagBenchmarkRunner.loadMsMarco(msmJson, tempDir.resolve("msm-c"), 2);
        assertEquals(1, msm.items().size());
        assertEquals(2, msm.documentCount());
        assertFalse(msm.items().get(0).expectAbstention());
        assertEquals(List.of("msmarco_q101_p02.txt"), msm.items().get(0).goldDocFiles());
        assertTrue(msm.items().get(0).allGoldAnswers().contains("Yes"));

        // 3. LegalBench CUAD Audit Rights (balanced Yes/No)
        Path cuadYes = tempDir.resolve("cuad_yes.json");
        Path cuadNo = tempDir.resolve("cuad_no.json");
        Files.writeString(cuadYes, """
                {"rows":[{"row":{"index":0,"text":"Publisher shall have the right to conduct an operational audit.","answer":"Yes","document_name":"ACME_HOSTING.pdf"}}]}
                """, StandardCharsets.UTF_8);
        Files.writeString(cuadNo, """
                {"rows":[{"row":{"index":1100,"text":"Agreement is governed by Delaware law.","answer":"No","document_name":"BETA_SUPPLY.PDF"}}]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset cuad =
                MultiHopRagBenchmarkRunner.loadLegalBenchCuad(cuadYes, cuadNo, tempDir.resolve("cuad-c"), 2);
        assertEquals(2, cuad.items().size());
        assertEquals("Yes", cuad.items().get(0).answer());
        assertEquals("No", cuad.items().get(1).answer());

        // 4. Natural Questions (strips <P> tags & deduplicates contexts)
        Path nqJson = tempDir.resolve("nq.json");
        Files.writeString(nqJson, """
                {"rows":[
                  {"row":{"key":"k1","question":"how many episodes in season 4","context":"<P> Season 4 contained 23 episodes . </P>","answers":["23"]}},
                  {"row":{"key":"k2","question":"how many episodes in season 4","context":"<P> Season 4 contained 23 episodes . </P>","answers":["23"]}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset nq =
                MultiHopRagBenchmarkRunner.loadNaturalQuestions(nqJson, tempDir.resolve("nq-c"), 2);
        assertEquals(1, nq.items().size());
        assertEquals("23", nq.items().get(0).answer());

        // 5. NewsQA (deduplicates CNN stories & strips trailing span comma)
        Path newsJson = tempDir.resolve("newsqa.json");
        Files.writeString(newsJson, """
                {"rows":[
                  {"row":{"key":"n1","question":"What did the video feature?","context":"(CNN) -- Harrison Ford getting his chest waxed in an eco video.","answers":["getting his chest waxed,"]}},
                  {"row":{"key":"n2","question":"Second Q on same story?","context":"(CNN) -- Harrison Ford getting his chest waxed in an eco video.","answers":["eco video"]}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset news =
                MultiHopRagBenchmarkRunner.loadNewsQa(newsJson, tempDir.resolve("news-c"), 2);
        assertEquals(1, news.items().size());
        assertEquals("getting his chest waxed", news.items().get(0).answer());

        // 6. WikiQA (groups candidate sentences by question_id)
        Path wikiJson = tempDir.resolve("wikiqa.json");
        Files.writeString(wikiJson, """
                {"rows":[
                  {"row":{"question_id":"Q1","question":"what is glacier cave","document_title":"Glacier cave","answer":"A glacier cave is a cave formed within the ice of a glacier .","label":1}},
                  {"row":{"question_id":"Q1","question":"what is glacier cave","document_title":"Glacier cave","answer":"Glacier caves are often called ice caves.","label":0}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset wiki =
                MultiHopRagBenchmarkRunner.loadWikiQa(wikiJson, tempDir.resolve("wiki-c"), 2);
        assertEquals(1, wiki.items().size());
        assertEquals(1, wiki.documentCount());
        assertTrue(wiki.items().get(0).answer().contains("cave formed within the ice of a glacier."));

        // 7. TyDi QA (multilingual balanced across languages/scripts)
        Path tydiJson = tempDir.resolve("tydi.json");
        Files.writeString(tydiJson, """
                {"rows":[
                  {"row":{"language":"thai","document_title":"Ayutthaya","question_text":"อยุธยามีกี่อำเภอ ?","document_plaintext":"จังหวัดพระนครศรีอยุธยาประกอบด้วย 16 อำเภอ","annotations":{"answer_text":["16"]}}},
                  {"row":{"language":"indonesian","document_title":"Kolumbus","question_text":"Siapakah yang menemukan Amerika?","document_plaintext":"orang-orang Viking telah berkunjung ke Amerika Utara.","annotations":{"answer_text":["orang-orang Viking"]}}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset tydi =
                MultiHopRagBenchmarkRunner.loadTydiQa(tydiJson, tempDir.resolve("tydi-c"), 2);
        assertEquals(2, tydi.items().size());
        assertEquals("16", tydi.items().get(0).answer());
        assertEquals("orang-orang Viking", tydi.items().get(1).answer());

        // 8. SQuAD v1.1 (deduplicates contexts and keeps multi-annotator aliases)
        Path sq1Json = tempDir.resolve("sq1.json");
        Files.writeString(sq1Json, """
                {"rows":[
                  {"row":{"id":"a1","title":"Super_Bowl_50","context":"Denver Broncos defeated Carolina Panthers in Santa Clara.","question":"Who won?","answers":{"text":["Denver Broncos","Broncos"]}}},
                  {"row":{"id":"a2","title":"Super_Bowl_50","context":"Denver Broncos defeated Carolina Panthers in Santa Clara.","question":"Where played?","answers":{"text":["Santa Clara"]}}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset sq1 =
                MultiHopRagBenchmarkRunner.loadSquadV1(sq1Json, tempDir.resolve("sq1-c"), 2);
        assertEquals(1, sq1.items().size());
        assertTrue(sq1.items().get(0).allGoldAnswers().contains("Broncos"));

        // 9. QASC (2-hop separate science fact docs)
        Path qascJson = tempDir.resolve("qasc.json");
        Files.writeString(qascJson, """
                {"rows":[
                  {"row":{"id":"q1","question":"Climate is described in terms of what?","answerKey":"F","fact1":"Climate is described in terms of temperature and moisture.","fact2":"Local weather conditions include temperature and moisture.","choices":{"label":["A","F"],"text":["sand","local weather conditions"]}}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset qasc =
                MultiHopRagBenchmarkRunner.loadQasc(qascJson, tempDir.resolve("qasc-c"), 1);
        assertEquals(1, qasc.items().size());
        assertEquals(2, qasc.documentCount());
        assertEquals("F", qasc.items().get(0).answer());
        assertEquals(2, qasc.items().get(0).goldDocFiles().size());

        // 10. LegalBench MAUD (balanced A/B M&A bring-down timing with unique agreement ID)
        Path maudJson = tempDir.resolve("maud.json");
        Files.writeString(maudJson, """
                {"rows":[
                  {"row":{"index":0,"answer":"A","text":"Section 6.2 true and correct as of the Closing Date."}},
                  {"row":{"index":1,"answer":"B","text":"Section 6.3 true and correct as of the date of this Agreement and as of the Closing Date."}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset maud =
                MultiHopRagBenchmarkRunner.loadLegalBenchMaud(maudJson, tempDir.resolve("maud-c"), 2);
        assertEquals(2, maud.items().size());
        assertEquals(List.of("A", "B"), maud.items().stream().map(MultiHopRagBenchmarkRunner.MultiHopItem::answer).toList());
        assertTrue(maud.items().get(0).question().contains("MAUD-AGMT-000"));
        assertFalse(MultiHopRagBenchmarkRunner.extractRetrievalQuery(maud.items().get(0).question()).contains("At Closing Only"));

        // 11. RACE-High (deduplicated exam passages)
        Path raceJson = tempDir.resolve("race.json");
        Files.writeString(raceJson, """
                {"rows":[
                  {"row":{"example_id":"high1.txt","article":"Nancy saved her cows.","question":"What did Nancy do?","answer":"C","options":["A1","B1","Saved cows","D1"]}},
                  {"row":{"example_id":"high1.txt","article":"Nancy saved her cows.","question":"Duplicate passage Q?","answer":"A","options":["A2","B2","C2","D2"]}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset race =
                MultiHopRagBenchmarkRunner.loadRace(raceJson, tempDir.resolve("race-c"), 2);
        assertEquals(1, race.items().size());
        assertEquals("C", race.items().get(0).answer());

        // 12. XQuAD (multilingual distinct passages per language)
        Path xquadJson = tempDir.resolve("xquad.json");
        Files.writeString(xquadJson, """
                [
                  {"language":"zh","id":"z1","context":"黑豹队的防守只丢了 308分。","question":"黑豹队的防守丢了多少分？","answers":{"text":["308"]}},
                  {"language":"el","id":"g1","context":"Η Αθήνα είναι η πρωτεύουσα της Ελλάδας.","question":"Ποια είναι η πρωτεύουσα;","answers":{"text":["Αθήνα"]}}
                ]
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset xquad =
                MultiHopRagBenchmarkRunner.loadXquad(xquadJson, tempDir.resolve("xquad-c"), 2);
        assertEquals(2, xquad.items().size());
        assertEquals("308", xquad.items().get(0).answer());
        assertEquals("xquad_zh", xquad.items().get(0).questionType());

        // 13. OpenBookQA (open-book science fact1 corpus + 4-way MC)
        Path obqaJson = tempDir.resolve("obqa.json");
        Files.writeString(obqaJson, """
                {"rows":[
                  {"row":{"id":"8-343","question_stem":"Best way to save money is to","answerKey":"B","fact1":"using less resources usually causes money to be saved","choices":{"label":["A","B","C","D"],"text":["phone calls","quit eating lunch out","monopoly money","lunch with friends"]}}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset obqa =
                MultiHopRagBenchmarkRunner.loadOpenBookQa(obqaJson, tempDir.resolve("obqa-c"), 1);
        assertEquals(1, obqa.items().size());
        assertEquals("B", obqa.items().get(0).answer());
        assertTrue(obqa.items().get(0).allGoldAnswers().contains("quit eating lunch out"));

        // 14. Bamboogle (offline inline docs mode + 2-hop multi-doc corpus)
        Path bambJson = tempDir.resolve("bamboogle.json");
        Files.writeString(bambJson, """
                [{"Question":"Who was president when Citibank was founded?","Answer":"james madison","docs":[
                  {"title":"Citibank","text":"Citibank was founded on June 16, 1812."},
                  {"title":"James Madison","text":"James Madison served as US President from 1809 to 1817."}
                ]}]
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset bamb =
                MultiHopRagBenchmarkRunner.loadBamboogle(bambJson, tempDir.resolve("bamb-c"), tempDir.resolve("bamb-cache"), 1);
        assertEquals(1, bamb.items().size());
        assertEquals(2, bamb.documentCount());
        assertEquals("james madison", bamb.items().get(0).answer());

        // 15. PopQA (long-tail low-popularity first + multi-alias parsing)
        Path popJson = tempDir.resolve("popqa.json");
        Files.writeString(popJson, """
                [
                  {"subj":"High Pop","prop":"occupation","obj":"actor","s_wiki_title":"High Pop","s_pop":90000,"question":"What is High Pop's occupation?","possible_answers":"[\\"actor\\"]","context":"High Pop is an actor."},
                  {"subj":"George Rankin","prop":"occupation","obj":"politician","s_wiki_title":"George Rankin","s_pop":142,"question":"What is George Rankin's occupation?","possible_answers":"[\\"politician\\",\\"political leader\\"]","context":"George Rankin was an Australian politician."}
                ]
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset pop =
                MultiHopRagBenchmarkRunner.loadPopQa(popJson, tempDir.resolve("pop-c"), tempDir.resolve("pop-cache"), 1);
        assertEquals(1, pop.items().size());
        assertEquals("politician", pop.items().get(0).answer());
        assertTrue(pop.items().get(0).allGoldAnswers().contains("political leader"));

        // 16. Financial-QA-10K (balanced across tickers, preferring quantitative filing contexts)
        Path fin10kJson = tempDir.resolve("fin10k.json");
        Files.writeString(fin10kJson, """
                [
                  {"ticker":"NVDA","filing":"2023_10K","question":"Revenue in FY23?","answer":"$26.97 billion","context":"Revenue was $26.97 billion in fiscal 2023."},
                  {"ticker":"COST","filing":"2023_10K","question":"When did Costco begin?","answer":"1983","context":"Costco began operations in 1983 in Seattle."}
                ]
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset fin10k =
                MultiHopRagBenchmarkRunner.loadFinancialQa10k(fin10kJson, tempDir.resolve("fin10k-c"), 2);
        assertEquals(2, fin10k.items().size());
        assertTrue(fin10k.items().get(0).question().contains("SEC10K-NVDA-001"));

        // 17. LexGLUE CaseHOLD (5-way judicial opinion holding identification)
        Path chJson = tempDir.resolve("casehold.json");
        Files.writeString(chJson, """
                {"rows":[
                  {"row":{"context":"See Vector Pipeline (<HOLDING>).","endings":["e0","e1","e2","e3","holding stigma damages apply"],"label":4}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset ch =
                MultiHopRagBenchmarkRunner.loadLexGlueCaseHold(chJson, tempDir.resolve("ch-c"), 1);
        assertEquals(1, ch.items().size());
        assertEquals("E", ch.items().get(0).answer());
        assertTrue(ch.items().get(0).question().contains("CASEHOLD-OPN-001"));

        // 18. LegalBench CUAD Governing Law (balanced Yes/No SEC contracts)
        Path lawJson = tempDir.resolve("cuadlaw.json");
        Files.writeString(lawJson, """
                [
                  {"document_name":"GluMobile_License.pdf","answer":"Yes","text":"Governed by the laws of California."},
                  {"document_name":"Bizzingo_Endorsement.pdf","answer":"No","text":"Insurance policy limits of $5,000,000."}
                ]
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset law =
                MultiHopRagBenchmarkRunner.loadLegalBenchCuadLaw(lawJson, tempDir.resolve("law-c"), 2);
        assertEquals(2, law.items().size());
        assertEquals(List.of("Yes", "No"), law.items().stream().map(MultiHopRagBenchmarkRunner.MultiHopItem::answer).toList());

        // 19. LegalBench Corporate Lobbying (2-doc cross-corpus Congressional bill + SEC 10-K company profile)
        Path lobbyJson = tempDir.resolve("lobby.json");
        Files.writeString(lobbyJson, """
                [
                  {"bill_title":"Energy Tax Act","bill_summary":"Modifies solar tax credits.","company_name":"SunPower Corp.","company_description":"SunPower manufactures solar panels.","answer":"Yes"},
                  {"bill_title":"Monuments Act","bill_summary":"Protects New Mexico parks.","company_name":"Monster Beverage","company_description":"Markets energy drinks.","answer":"No"}
                ]
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset lobby =
                MultiHopRagBenchmarkRunner.loadLegalBenchLobbying(lobbyJson, tempDir.resolve("lobby-c"), 2);
        assertEquals(2, lobby.items().size());
        assertEquals(4, lobby.documentCount());
        assertEquals(2, lobby.items().get(0).goldDocFiles().size());

        // 20. LexGLUE LEDGAR (100-class SEC contract provision 5-way MC)
        Path ledgarJson = tempDir.resolve("ledgar.json");
        Files.writeString(ledgarJson, """
                {"rows":[
                  {"row":{"text":"Executive agrees to be employed with the Company.","label":35}},
                  {"row":{"text":"Terms not defined herein have credit agreement meanings.","label":29}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset ledgar =
                MultiHopRagBenchmarkRunner.loadLexGlueLedgar(ledgarJson, tempDir.resolve("ledgar-c"), 2);
        assertEquals(2, ledgar.items().size());
        assertEquals("A", ledgar.items().get(0).answer());
        assertTrue(ledgar.items().get(0).allGoldAnswers().contains("Employment"));

        // 21. MedMCQA (clinical textbook exp grounded QA, skips null exp)
        Path medJson = tempDir.resolve("medmcqa.json");
        Files.writeString(medJson, """
                {"rows":[
                  {"row":{"id":"m0","question":"Skip null?","opa":"A","opb":"B","opc":"C","opd":"D","cop":0,"exp":null,"subject_name":"Medicine"}},
                  {"row":{"id":"m1","question":"Glomerular oncotic pressure?","opa":"Higher leaving","opb":"Lower leaving","opc":"Zero","opd":"Equal","cop":0,"exp":"Glomerular oncotic pressure is higher in the fluid leaving the capillaries due to plasma protein concentration.","subject_name":"Physiology"}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset med =
                MultiHopRagBenchmarkRunner.loadMedMcqa(medJson, tempDir.resolve("med-c"), 2);
        assertEquals(1, med.items().size());
        assertEquals("A", med.items().get(0).answer());

        // 22. LegalBench CUAD Anti-Assignment (balanced Yes/No SEC contracts)
        Path assignJson = tempDir.resolve("cuadassign.json");
        Files.writeString(assignJson, """
                [
                  {"document_name":"BeyondCom_Hosting.pdf","answer":"Yes","text":"Neither party may assign this Agreement without prior written approval."},
                  {"document_name":"ChipMOS_Alliance.pdf","answer":"No","text":"This Agreement shall be governed by the laws of Taiwan."}
                ]
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset assign =
                MultiHopRagBenchmarkRunner.loadLegalBenchCuadAssign(assignJson, tempDir.resolve("assign-c"), 2);
        assertEquals(2, assign.items().size());
        assertEquals(List.of("Yes", "No"), assign.items().stream().map(MultiHopRagBenchmarkRunner.MultiHopItem::answer).toList());

        // 23. KorQuAD (Korean Wikipedia QA, deduplicates contexts)
        Path korJson = tempDir.resolve("korquad.json");
        Files.writeString(korJson, """
                [
                  {"title":"임종석","context":"1989년 2월 15일 여의도 농민 폭력 시위를 주도한 혐의로 지명수배되었다.","question":"지명수배 된 날은?","answers":{"text":["1989년 2월 15일"]}},
                  {"title":"임종석","context":"1989년 2월 15일 여의도 농민 폭력 시위를 주도한 혐의로 지명수배되었다.","question":"중복?","answers":{"text":["여의도"]}}
                ]
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset kor =
                MultiHopRagBenchmarkRunner.loadKorQuad(korJson, tempDir.resolve("kor-c"), 2);
        assertEquals(1, kor.items().size());
        assertEquals("1989년 2월 15일", kor.items().get(0).answer());

        // 24. CMRC2018 (Chinese Wikipedia QA, deduplicates contexts & multi-annotator aliases)
        Path cmrcJson = tempDir.resolve("cmrc.json");
        Files.writeString(cmrcJson, """
                [
                  {"id":"DEV_0","context":"《战国无双3》是由光荣和ω-force开发的。","question":"是由哪两个公司合作开发的？","answers":{"text":["光荣和ω-force","光荣"]}}
                ]
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset cmrc =
                MultiHopRagBenchmarkRunner.loadCmrc2018(cmrcJson, tempDir.resolve("cmrc-c"), 1);
        assertEquals(1, cmrc.items().size());
        assertTrue(cmrc.items().get(0).allGoldAnswers().contains("光荣"));

        // 25. LexGLUE SCOTUS (long Supreme Court opinion issue-area classification)
        Path scotusJson = tempDir.resolve("scotus.json");
        Files.writeString(scotusJson, """
                {"rows":[
                  {"row":{"text":"Opinion of the Court on Fourth Amendment search and seizure.","label":0}},
                  {"row":{"text":"Opinion on federal income taxation deductions.","label":11}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset scotus =
                MultiHopRagBenchmarkRunner.loadLexGlueScotus(scotusJson, tempDir.resolve("scotus-c"), 2);
        assertEquals(2, scotus.items().size());
        assertEquals("A", scotus.items().get(0).answer());
        assertTrue(scotus.items().get(0).allGoldAnswers().contains("Criminal Procedure"));
        assertTrue(scotus.items().get(1).allGoldAnswers().contains("Federal Taxation"));

        // 26. GraphRAG-Bench (medical corpus slicing, 4-level cognitive stratification & evidence mapping)
        Path grbCorpus = tempDir.resolve("grb_medical.json");
        Files.writeString(grbCorpus, """
                [{"corpus_name":"Medical","context":"Basal cell carcinoma (BCC) is the most common type of skin cancer and arises from basal cells in the lower epidermis.\\n\\nImmunotherapy agents such as pembrolizumab and nivolumab are used for advanced bladder cancer."}]
                """, StandardCharsets.UTF_8);
        Path grbQuestions = tempDir.resolve("grb_questions.json");
        Files.writeString(grbQuestions, """
                [
                  {"id":"Med-1","source":"Medical","question":"What is the most common type of skin cancer?","answer":"Basal cell carcinoma (BCC)","question_type":"Fact Retrieval","evidence":["Basal cell carcinoma (BCC) is the most common type of skin cancer."]},
                  {"id":"Med-2","source":"Medical","question":"Which immunotherapy agents treat advanced bladder cancer?","answer":"Pembrolizumab and nivolumab","question_type":"Complex Reasoning","evidence":["Immunotherapy agents such as pembrolizumab and nivolumab are used for advanced bladder cancer."]}
                ]
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset grb =
                MultiHopRagBenchmarkRunner.loadGraphRagBench("medical", grbCorpus, grbQuestions, tempDir.resolve("grb-c"), 2);
        assertEquals(2, grb.items().size());
        assertEquals(1, grb.documentCount());
        assertEquals("fact_retrieval", grb.items().get(0).questionType());
        assertEquals("complex_reasoning", grb.items().get(1).questionType());
        assertFalse(grb.items().get(0).goldDocFiles().isEmpty());

        // 27. IBM CLAPNQ (grounded multi-annotator aliases + unanswerable abstention)
        Path clapJson = tempDir.resolve("clapnq.json");
        Files.writeString(clapJson, """
                {"rows":[
                  {"row":{"id":"c1","input":"Which breed is a British Blue?","passages":[{"title":"Russian Blue","text":"British Blues are not a distinct breed , but rather a British Shorthair with a blue coat ."}],"output":[{"answer":"A British Shorthair with a blue coat.","selected_sentences":["British Blues are not a distinct breed , but rather a British Shorthair with a blue coat ."]},{"answer":"British Shorthair"}]}},
                  {"row":{"id":"c2","input":"What is the lifespan of a Martian cat?","passages":[{"title":"Cats","text":"Domestic cats live on Earth."}],"output":[]}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset clap =
                MultiHopRagBenchmarkRunner.loadClapNq(clapJson, tempDir.resolve("clap-c"), 2);
        assertEquals(2, clap.items().size());
        assertFalse(clap.items().get(0).expectAbstention());
        assertTrue(clap.items().get(0).allGoldAnswers().contains("British Shorthair"));
        assertTrue(clap.items().get(1).expectAbstention());
        assertEquals("UNANSWERABLE", clap.items().get(1).answer());

        // 28. IBM MultiDoc2Dial (4-domain government policy manual grounded dialogue)
        Path md2dDoc = tempDir.resolve("md2d_doc.json");
        Files.writeString(md2dDoc, """
                {"doc_data":{
                  "ssa":{"ssa-1":{"title":"Benefits Planner","doc_text":"You can apply for retirement benefits up to 4 months before you want them to start.","spans":{"1":{"text_sp":"up to 4 months before you want them to start"}}}},
                  "dmv":{"dmv-1":{"title":"License Renewal","doc_text":"Renew your license online within 1 year of expiration.","spans":{"1":{"text_sp":"within 1 year of expiration"}}}}
                }}
                """, StandardCharsets.UTF_8);
        Path md2dDial = tempDir.resolve("md2d_dial.json");
        Files.writeString(md2dDial, """
                {"dial_data":{
                  "ssa":[{"dial_id":"d1","turns":[
                    {"turn_id":1,"role":"user","utterance":"How early can I apply for retirement benefits?"},
                    {"turn_id":2,"role":"agent","da":"respond_solution","utterance":"You can apply up to 4 months before you want them to start.","references":[{"doc_id":"ssa-1","id_sp":"1"}]}
                  ]}],
                  "dmv":[{"dial_id":"d2","turns":[
                    {"turn_id":1,"role":"user","utterance":"When can I renew my license online?"},
                    {"turn_id":2,"role":"agent","da":"respond_solution","utterance":"Within 1 year of expiration.","references":[{"doc_id":"dmv-1","id_sp":"1"}]}
                  ]}]
                }}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset md2d =
                MultiHopRagBenchmarkRunner.loadMultiDoc2Dial(md2dDoc, md2dDial, tempDir.resolve("md2d-c"), 2);
        assertEquals(2, md2d.items().size());
        assertEquals("md2d_ssa", md2d.items().get(0).questionType());
        assertEquals("md2d_dmv", md2d.items().get(1).questionType());
        assertTrue(md2d.items().get(0).allGoldAnswers().contains("up to 4 months before you want them to start"));

        // 29. RGB AAAI 2024 Information Integration (multi-doc synthesis + hard distractors)
        Path rgbJsonl = tempDir.resolve("rgb_int.jsonl");
        Files.writeString(rgbJsonl, """
                {"id":1,"query":"Who won the 2022 and 2023 Citrus Bowl?","answer":["Kentucky Wildcats","LSU"],"positive":[["Kentucky Wildcats won the 2022 Citrus Bowl."],["LSU won the 2023 Citrus Bowl."]],"negative":["The Citrus Bowl is played in Orlando."]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset rgb =
                MultiHopRagBenchmarkRunner.loadRgbIntegration(rgbJsonl, tempDir.resolve("rgb-c"), 2);
        assertEquals(1, rgb.items().size());
        assertEquals(3, rgb.documentCount());
        assertEquals(2, rgb.items().get(0).goldDocFiles().size());
        assertEquals("Kentucky Wildcats, LSU", rgb.items().get(0).answer());

        // 30. RGB Counterfactual Robustness (mixed truthful + poisoned counterfactual + distractors)
        Path rgbCfJsonl = tempDir.resolve("rgb_cf.jsonl");
        Files.writeString(rgbCfJsonl, """
                {"id":0,"query":"Super Bowl 2021 location","answer":"Tampa, Florida","fakeanswer":"Glendale, Arizona","positive":["Super Bowl LV was played in Tampa, Florida.","Raymond James Stadium in Tampa, Florida hosted Super Bowl 2021."],"positive_wrong":["Super Bowl 2021 was played in Glendale, Arizona."],"negative":["Super Bowl LVIII tickets are on sale."]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset rgbCf =
                MultiHopRagBenchmarkRunner.loadRgbCounterfactual(rgbCfJsonl, tempDir.resolve("rgb-cf-c"), 2);
        assertEquals(1, rgbCf.items().size());
        assertEquals(4, rgbCf.documentCount());
        assertEquals(2, rgbCf.items().get(0).goldDocFiles().size());
        assertEquals("Tampa, Florida", rgbCf.items().get(0).answer());
        assertTrue(rgbCf.items().get(0).allGoldAnswers().contains("Tampa"));

        // 31. RGB Balanced Negative Rejection & Noise Robustness (50/50 answerable vs unanswerable)
        Path rgbNegJsonl = tempDir.resolve("rgb_neg.jsonl");
        Files.writeString(rgbNegJsonl, """
                {"id":1,"query":"Who won the 2022 Citrus Bowl?","answer":["Kentucky"],"positive":["Kentucky won the 2022 Citrus Bowl over Iowa."],"negative":["Citrus Bowl is in Orlando.","Iowa played football in 2022."]}
                {"id":2,"query":"Who won the 2022 Rose Bowl?","answer":["Ohio State"],"positive":["Ohio State won the 2022 Rose Bowl."],"negative":["Rose Bowl stadium is in Pasadena.","The parade happens on Jan 1."]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset rgbNeg =
                MultiHopRagBenchmarkRunner.loadRgbNegative(rgbNegJsonl, tempDir.resolve("rgb-neg-c"), 2);
        assertEquals(2, rgbNeg.items().size());
        assertFalse(rgbNeg.items().get(0).expectAbstention());
        assertEquals("Kentucky", rgbNeg.items().get(0).answer());
        assertTrue(rgbNeg.items().get(1).expectAbstention());
        assertEquals("Insufficient information", rgbNeg.items().get(1).answer());

        // 32. RAGTruth ACL 2024 (balanced 50/50 faithful YES vs hallucinated NO verification)
        Path rtSrc = tempDir.resolve("rt_src.jsonl");
        Files.writeString(rtSrc, """
                {"source_id":"100","task_type":"Summary","source":"CNN/DM","source_info":"Anne Frank died in 1945 at Bergen-Belsen."}
                {"source_id":"101","task_type":"QA","source":"MARCO","source_info":{"question":"When did the bridge open?","passages":"Passage 1: The bridge opened in 1937."}}
                """, StandardCharsets.UTF_8);
        Path rtResp = tempDir.resolve("rt_resp.jsonl");
        Files.writeString(rtResp, """
                {"id":"1","source_id":"100","model":"gpt-4","labels":[],"split":"test","quality":"good","response":"Anne Frank died in 1945."}
                {"id":"2","source_id":"101","model":"llama-2","labels":[{"start":0,"end":10,"text":"1999","meta":"EVIDENT CONFLICT"}],"split":"test","quality":"good","response":"The bridge opened in 1999."}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset rt =
                MultiHopRagBenchmarkRunner.loadRagTruth(rtSrc, rtResp, tempDir.resolve("rt-c"), 2);
        assertEquals(2, rt.items().size());
        assertEquals(2, rt.documentCount());
        assertEquals("YES", rt.items().get(0).answer());
        assertEquals("NO", rt.items().get(1).answer());

        // 33. QTSumm EMNLP 2023 (query-focused tabular summarization)
        Path qtsJson = tempDir.resolve("qtsumm.json");
        Files.writeString(qtsJson, """
                {"rows":[{"row":{
                  "prompt":[
                    {"role":"system","content":"sys"},
                    {"role":"user","content":"Instruction\\nGenerate summary.\\n\\nTable\\n| Name | State |\\n| --- | --- |\\n| John Roberts | Maryland |\\n\\nQuery\\nWhich state is John Roberts from?\\n\\nAnswer Format\\njson"}
                  ],
                  "reward_model":{"ground_truth":["John Roberts is from Maryland."]},
                  "extra_info":{"id":"QTSumm_1"}
                }}]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset qts =
                MultiHopRagBenchmarkRunner.loadQtSumm(qtsJson, tempDir.resolve("qts-c"), 2);
        assertEquals(1, qts.items().size());
        assertEquals("QTSumm_1", qts.items().get(0).id());
        assertEquals("John Roberts is from Maryland.", qts.items().get(0).answer());
        assertTrue(Files.readString(tempDir.resolve("qts-c").resolve(qts.items().get(0).goldDocFiles().get(0)))
                .contains("| John Roberts | Maryland |"));

        // 34. WiCE EMNLP 2023 (3-way Wikipedia citation entailment + Fix #22 PARTIALLY_SUPPORTED opposing guard)
        MultiHopQaScorer.QaScore partialVsSupp = MultiHopQaScorer.scoreQaMulti(
                "<FINAL_ANSWER>SUPPORTED</FINAL_ANSWER>",
                List.of("PARTIALLY_SUPPORTED", "PARTIALLY SUPPORTED"),
                false);
        assertEquals(0.0, partialVsSupp.f1(), 1e-9);
        assertFalse(partialVsSupp.exactMatch());

        Path wiceJsonl = tempDir.resolve("wice.jsonl");
        Files.writeString(wiceJsonl, """
                {"label":"supported","supporting_sentences":[[0]],"claim":"Alice won in 2020.","evidence":["Alice won the title in 2020."],"meta":{"id":"t1","claim_title":"Alice"}}
                {"label":"partially_supported","supporting_sentences":[[0]],"claim":"Bob won in 2020 and 2021.","evidence":["Bob won in 2020."],"meta":{"id":"t2","claim_title":"Bob"}}
                {"label":"not_supported","supporting_sentences":[[]],"claim":"Carol won in 2022.","evidence":["Unrelated article."],"meta":{"id":"t3","claim_title":"Carol"}}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset wice =
                MultiHopRagBenchmarkRunner.loadWice(wiceJsonl, tempDir.resolve("wice-c"), 3);
        assertEquals(3, wice.items().size());
        assertEquals("SUPPORTED", wice.items().get(0).answer());
        assertEquals("PARTIALLY_SUPPORTED", wice.items().get(1).answer());
        assertEquals("NOT_SUPPORTED", wice.items().get(2).answer());

        // 35. Fix #23: 4-way verification opposing-verdict guard (AVeriTeC / Climate-FEVER)
        assertEquals(0.0, MultiHopQaScorer.scoreQaMulti(
                "<FINAL_ANSWER>NOT_ENOUGH_EVIDENCE</FINAL_ANSWER>",
                List.of("CONFLICTING", "CONFLICTING_EVIDENCE"), false).f1(), 1e-9);
        assertEquals(0.0, MultiHopQaScorer.scoreQaMulti(
                "<FINAL_ANSWER>DISPUTED</FINAL_ANSWER>",
                List.of("SUPPORTS"), false).f1(), 1e-9);
        assertEquals(1.0, MultiHopQaScorer.scoreQaMulti(
                "<FINAL_ANSWER>NOT_ENOUGH_INFO</FINAL_ANSWER>",
                List.of("NOT_ENOUGH_INFO", "NOT ENOUGH INFO"), false).f1(), 1e-9);

        // 36. SciTab EMNLP 2023 (scientific table verification + [BOLD]/[EMPTY] cleaning)
        Path scitabJson = tempDir.resolve("sci_tab.json");
        Files.writeString(scitabJson, """
                [
                  {"id":"st1","table_id":"t1","paper":"Paper A","table_caption":"Table 1","table_column_names":["[EMPTY]","F1"],"table_content_values":[["BoC","[BOLD] 0.93"]],"claim":"BoC reaches 0.93 F1.","label":"supports"},
                  {"id":"st2","table_id":"t2","paper":"Paper B","table_caption":"Table 2","table_column_names":["Model","Acc"],"table_content_values":[["CNN","0.80"]],"claim":"CNN reaches 0.99 Acc.","label":"refutes"},
                  {"id":"st3","table_id":"t3","paper":"Paper C","table_caption":"Table 3","table_column_names":["Model","Acc"],"table_content_values":[["RNN","0.75"]],"claim":"RNN runs in 2ms.","label":"not enough info"}
                ]
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset scitab =
                MultiHopRagBenchmarkRunner.loadSciTab(scitabJson, tempDir.resolve("scitab-c"), 3);
        assertEquals(3, scitab.items().size());
        assertEquals("SUPPORTS", scitab.items().get(0).answer());
        assertEquals("REFUTES", scitab.items().get(1).answer());
        assertEquals("NOT_ENOUGH_INFO", scitab.items().get(2).answer());
        String scitabMd = Files.readString(tempDir.resolve("scitab-c").resolve(scitab.items().get(0).goldDocFiles().get(0)));
        assertTrue(scitabMd.contains("| Method | F1 |"));
        assertTrue(scitabMd.contains("| BoC | 0.93 |"));

        // 37. InfoTabS ACL 2020 (Fix #25: balanced E/C/N across distinct tables even when E appears first per table)
        Path infotabsTsv = tempDir.resolve("infotabs_dev.tsv");
        Files.writeString(infotabsTsv,
                "annotater_id\ttable_id\thypothesis\tlabel\n"
                + "A1\tT1\tAlice was born in 1900.\tE\n"
                + "A1\tT1\tAlice was born in 1999.\tC\n"
                + "A1\tT1\tAlice liked tea.\tN\n"
                + "A2\tT2\tBob was born in 1950.\tE\n"
                + "A2\tT2\tBob was born in Mars.\tC\n"
                + "A2\tT2\tBob liked coffee.\tN\n"
                + "A3\tT3\tCarol was a chemist.\tE\n"
                + "A3\tT3\tCarol was a pilot.\tC\n"
                + "A3\tT3\tCarol liked jazz.\tN\n", StandardCharsets.UTF_8);
        Path infoTableCache = tempDir.resolve("infotabs-tables");
        Files.createDirectories(infoTableCache);
        Files.writeString(infoTableCache.resolve("T1.json"), "{\"title\":[\"Alice\"],\"Born\":[\"1900\"]}", StandardCharsets.UTF_8);
        Files.writeString(infoTableCache.resolve("T2.json"), "{\"title\":[\"Bob\"],\"Born\":[\"1950, Earth\"]}", StandardCharsets.UTF_8);
        Files.writeString(infoTableCache.resolve("T3.json"), "{\"title\":[\"Carol\"],\"Occupation\":[\"Chemist\"]}", StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset infotabs =
                MultiHopRagBenchmarkRunner.loadInfoTabs(infotabsTsv, infoTableCache, tempDir.resolve("infotabs-c"), 3);
        assertEquals(3, infotabs.items().size());
        assertEquals(3, infotabs.documentCount());
        assertEquals("ENTAILMENT", infotabs.items().get(0).answer());
        assertEquals("CONTRADICTION", infotabs.items().get(1).answer());
        assertEquals("NEUTRAL", infotabs.items().get(2).answer());
        assertTrue(Files.readString(tempDir.resolve("infotabs-c").resolve(infotabs.items().get(0).goldDocFiles().get(0)))
                .contains("| Born | 1900 |"));

        // Fix #24: extractRetrievalQuery preserves Climate Claim / Infobox Hypothesis and strips rubric boilerplate
        String cfRetQuery = MultiHopRagBenchmarkRunner.extractRetrievalQuery(
                "Climate Claim: \"Global warming is driving polar bears toward extinction\"\n\n"
                + "Question: Verify this real-world climate claim strictly against the retrieved Wikipedia evidence passages. Reply ONLY one label: SUPPORTS, REFUTES, DISPUTED, or NOT_ENOUGH_INFO.");
        assertTrue(cfRetQuery.contains("polar bears toward extinction"), "Must preserve substantive claim: " + cfRetQuery);
        assertFalse(cfRetQuery.contains("Verify this real-world"), "Must strip classification rubric: " + cfRetQuery);
        assertFalse(cfRetQuery.contains("DISPUTED"), "Must strip label list: " + cfRetQuery);

        // 38. AVeriTeC NeurIPS 2023 (4-way real-world fact checking, zero justification leak)
        Path averitecJson = tempDir.resolve("averitec.json");
        Files.writeString(averitecJson, """
                [
                  {"claim":"Claim 1","label":"Supported","justification":"LEAK_SECRET","claim_date":"01-01-2021","speaker":null,"questions":[{"question":"Is it true?","answers":[{"answer":"Yes, confirmed.","source_url":"http://a.test"}]}]},
                  {"claim":"Claim 2","label":"Refuted","justification":"LEAK_SECRET","claim_date":"02-01-2021","speaker":null,"questions":[{"question":"Is it true?","answers":[{"answer":"No, satire site.","source_url":"http://b.test"}]}]},
                  {"claim":"Claim 3","label":"Not Enough Evidence","justification":"LEAK_SECRET","claim_date":"03-01-2021","speaker":null,"questions":[{"question":"Any record?","answers":[{"answer":"No public record found.","source_url":"http://c.test"}]}]},
                  {"claim":"Claim 4","label":"Conflicting Evidence/Cherrypicking","justification":"LEAK_SECRET","claim_date":"04-01-2021","speaker":null,"questions":[{"question":"What do reports say?","answers":[{"answer":"Half true, cherrypicked stats.","source_url":"http://d.test"}]}]}
                ]
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset averitec =
                MultiHopRagBenchmarkRunner.loadAveritec(averitecJson, tempDir.resolve("averitec-c"), 4);
        assertEquals(4, averitec.items().size());
        assertEquals("SUPPORTED", averitec.items().get(0).answer());
        assertEquals("REFUTED", averitec.items().get(1).answer());
        assertEquals("NOT_ENOUGH_EVIDENCE", averitec.items().get(2).answer());
        assertEquals("CONFLICTING", averitec.items().get(3).answer());
        assertFalse(Files.readString(tempDir.resolve("averitec-c").resolve(averitec.items().get(0).goldDocFiles().get(0)))
                .contains("LEAK_SECRET"));

        // 39. Climate-FEVER (4-way multi-article Wikipedia evidence aggregation)
        Path cfJson = tempDir.resolve("climate_fever.json");
        Files.writeString(cfJson, """
                {"rows":[
                  {"row":{"claim_id":"c1","claim":"Warming threatens polar bears.","claim_label":0,"evidences":[{"article":"Global warming","evidence":"Warming threatens Arctic species.","evidence_label":0}]}},
                  {"row":{"claim_id":"c2","claim":"Polar bear numbers rose everywhere.","claim_label":1,"evidences":[{"article":"Polar bear","evidence":"Several subpopulations declined.","evidence_label":1}]}},
                  {"row":{"claim_id":"c3","claim":"Icebergs sing at night.","claim_label":2,"evidences":[{"article":"Iceberg","evidence":"Icebergs float in ocean currents.","evidence_label":2}]}},
                  {"row":{"claim_id":"c4","claim":"Antarctic ice trend is mixed.","claim_label":3,"evidences":[{"article":"Antarctica","evidence":"West Antarctica lost ice.","evidence_label":0},{"article":"Antarctica","evidence":"East Antarctica gained snow.","evidence_label":1}]}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset cfev =
                MultiHopRagBenchmarkRunner.loadClimateFever(cfJson, tempDir.resolve("cf-c"), 4);
        assertEquals(4, cfev.items().size());
        assertEquals(4, cfev.documentCount());
        assertEquals("SUPPORTS", cfev.items().get(0).answer());
        assertEquals("REFUTES", cfev.items().get(1).answer());
        assertEquals("NOT_ENOUGH_INFO", cfev.items().get(2).answer());
        assertEquals("DISPUTED", cfev.items().get(3).answer());

        // 40. TimeQA ICLR 2021 (balanced easy/hard temporal timelines + multi-alias targets)
        Path timeQaJson = tempDir.resolve("timeqa.json");
        Files.writeString(timeQaJson, """
                {"rows":[
                  {"row":{"idx":"/wiki/Alice#P1#0","question":"Where did Alice work in 2010?","context":"Alice worked at Acme from 2008 to 2012 .","targets":["Acme","Acme Corp"],"level":"easy"}},
                  {"row":{"idx":"/wiki/Bob#P1#0","question":"Which club did Bob coach in 2015?","context":"Bob coached Metro FC between 2014 and 2016 .","targets":["Metro FC"],"level":"hard"}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset tqa =
                MultiHopRagBenchmarkRunner.loadTimeQa(timeQaJson, tempDir.resolve("tqa-c"), 2);
        assertEquals(2, tqa.items().size());
        assertEquals("timeqa_easy", tqa.items().get(0).questionType());
        assertEquals("timeqa_hard", tqa.items().get(1).questionType());
        assertTrue(tqa.items().get(0).allGoldAnswers().contains("Acme Corp"));

        // 41. HealthVer EMNLP 2021 (balanced SUPPORTS / REFUTES / NEUTRAL RFC-4180 CSV)
        Path hvCsv = tempDir.resolve("healthver.csv");
        Files.writeString(hvCsv,
                "id,evidence,claim,label,topic_ip,question\n"
                + "1,\"N95 masks reduced infection, in 2 RCTs.\",N95 masks reduce infection,Supports,1,q1\n"
                + "2,\"No effect was observed on mortality.\",Drug X cuts mortality by half,Refutes,2,q2\n"
                + "3,\"Patients had mild symptoms.\",Drug Y cures migraines,Neutral,3,q3\n",
                StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset hv =
                MultiHopRagBenchmarkRunner.loadHealthVer(hvCsv, tempDir.resolve("hv-c"), 3);
        assertEquals(3, hv.items().size());
        assertEquals("SUPPORTS", hv.items().get(0).answer());
        assertEquals("REFUTES", hv.items().get(1).answer());
        assertEquals("NEUTRAL", hv.items().get(2).answer());

        // 42. ProofWriter ACL 2021 (depth-5 deductive rule chaining balanced True/False/Unknown)
        Path pwJson = tempDir.resolve("proofwriter.json");
        Files.writeString(pwJson, """
                {"rows":[
                  {"row":{"id":"D5-1","theory":"The dog is kind. If something is kind then it is young.","question":"The dog is young.","answer":"True","QDep":3}},
                  {"row":{"id":"D5-2","theory":"The cat is not blue. Blue things are cold.","question":"The cat is blue.","answer":"False","QDep":2}},
                  {"row":{"id":"D5-3","theory":"The bear is tall. Kind things are nice.","question":"The bear is nice.","answer":"Unknown","QDep":1}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset pw =
                MultiHopRagBenchmarkRunner.loadProofWriter(pwJson, tempDir.resolve("pw-c"), 3);
        assertEquals(3, pw.items().size());
        assertEquals("TRUE", pw.items().get(0).answer());
        assertEquals("FALSE", pw.items().get(1).answer());
        assertEquals("UNDETERMINED", pw.items().get(2).answer());
        assertEquals(1.0, MultiHopQaScorer.scoreQaMulti(
                "<FINAL_ANSWER>UNDETERMINED</FINAL_ANSWER>", pw.items().get(2).allGoldAnswers(), false).f1(), 1e-9);
        String pwDoc = Files.readString(tempDir.resolve("pw-c").resolve(pw.items().get(0).goldDocFiles().get(0)));
        assertTrue(pwDoc.contains("## Facts"));
        assertTrue(pwDoc.contains("## Deductive Rules"));

        // 43. RoG-CWQ / RoG-WebQSP (leak-free 2-hop CVT-collapsing Freebase KGQA subgraph pruner + loader)
        Path cwqJson = tempDir.resolve("cwq.json");
        Files.writeString(cwqJson, """
                {"rows":[{"row":{"id":"cwq-1","question":"What currency is used in Jamaica?","answer":["Jamaican dollar"],"q_entity":["Jamaica"],"a_entity":["Jamaican dollar"],"graph":[["Jamaica","location.country.currency_used","m.0cvt1"],["m.0cvt1","finance.currency.name","Jamaican dollar"],["Jamaica","location.country.capital","Kingston"]]}}]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset cwqDs =
                MultiHopRagBenchmarkRunner.loadRogKgQa("cwq", cwqJson, tempDir.resolve("cwq-c"), 2);
        assertEquals(1, cwqDs.items().size());
        assertEquals("Jamaican dollar", cwqDs.items().get(0).answer());
        String cwqMd = Files.readString(tempDir.resolve("cwq-c").resolve(cwqDs.items().get(0).goldDocFiles().get(0)));
        assertTrue(cwqMd.contains("Jamaican dollar"), "CVT intermediate node must collapse to named entity: " + cwqMd);
        assertFalse(cwqMd.contains("m.0cvt1"), "Opaque MID must not leak into rendered triple table");

        // 44. Logic2Text EMNLP 2020 (logical operator table-to-text loader)
        Path l2tCache = tempDir.resolve("l2t-cache");
        Files.createDirectories(l2tCache);
        Files.writeString(l2tCache.resolve("t1.csv"), "year#pts\n1991#1\n1995#13\n", StandardCharsets.UTF_8);
        Path l2tJson = tempDir.resolve("l2t.json");
        Files.writeString(l2tJson, """
                [{"topic":"Mark Blundell","url":"https://example.test/t1.csv","action":"comparative","sent":"Mark Blundell scored more points in 1995 than in 1991.","logic":{"tostr":"greater { hop { filter_eq { all_rows ; year ; 1995 } ; pts } ; hop { filter_eq { all_rows ; year ; 1991 } ; pts } }"}}]
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset l2tDs =
                MultiHopRagBenchmarkRunner.loadLogic2Text(l2tJson, l2tCache, tempDir.resolve("l2t-c"), 2);
        assertEquals(1, l2tDs.items().size());
        assertEquals("l2t_comparative", l2tDs.items().get(0).questionType());
        assertTrue(Files.readString(tempDir.resolve("l2t-c").resolve(l2tDs.items().get(0).goldDocFiles().get(0)))
                .contains("| 1995 | 13 |"));

        // 45. FOLIO EMNLP 2024 (balanced TRUE/FALSE/UNDETERMINED first-order logic premise tables)
        Path folioJsonl = tempDir.resolve("folio.jsonl");
        Files.writeString(folioJsonl,
                "{\"premises\":[\"All birds fly.\",\"Tweety is a bird.\"],\"conclusion\":\"Tweety flies.\",\"label\":\"True\"}\n"
                + "{\"premises\":[\"No fish walks.\",\"Nemo is a fish.\"],\"conclusion\":\"Nemo walks.\",\"label\":\"False\"}\n"
                + "{\"premises\":[\"Some cats are black.\",\"Milo is a cat.\"],\"conclusion\":\"Milo is black.\",\"label\":\"Uncertain\"}\n",
                StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset folioDs =
                MultiHopRagBenchmarkRunner.loadFolio(folioJsonl, tempDir.resolve("folio-c"), 3);
        assertEquals(3, folioDs.items().size());
        assertEquals("TRUE", folioDs.items().get(0).answer());
        assertEquals("FALSE", folioDs.items().get(1).answer());
        assertEquals("UNDETERMINED", folioDs.items().get(2).answer());
        assertTrue(MultiHopRagBenchmarkRunner.extractRetrievalQuery(folioDs.items().get(0).question())
                .contains("Tweety flies"));
        assertTrue(Files.readString(tempDir.resolve("folio-c").resolve(folioDs.items().get(0).goldDocFiles().get(0)))
                .contains("| P1 | All birds fly. |"));

        // 46. AI2 ROPES EMNLP 2019 (causal background rule retrieval preserving Situation+Question)
        Path ropesJson = tempDir.resolve("ropes.json");
        Files.writeString(ropesJson, """
                {"rows":[
                  {"row":{"id":"r1","background":"Lead causes brain damage in children.","situation":"Group A has clean water while Group B has lead in water.","question":"Which group has higher risk of brain damage?","answers":{"text":["Group B"]}}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset ropesDs =
                MultiHopRagBenchmarkRunner.loadRopes(ropesJson, tempDir.resolve("ropes-c"), 2);
        assertEquals(1, ropesDs.items().size());
        assertEquals("Group B", ropesDs.items().get(0).answer());
        String ropesRetQ = MultiHopRagBenchmarkRunner.extractRetrievalQuery(ropesDs.items().get(0).question());
        assertTrue(ropesRetQ.contains("lead in water") && ropesRetQ.contains("brain damage"),
                "ROPES retrieval query must keep both Situation and Question: " + ropesRetQ);

        // 47. LogiQA IJCAI 2020 (4-way balanced logical reading comprehension)
        Path logiqaTxt = tempDir.resolve("logiqa.txt");
        Files.writeString(logiqaTxt,
                "\na\nAll roses in the garden are red. This flower is a rose in the garden.\nWhat follows?\nA.It is red.\nB.It is blue.\nC.It is yellow.\nD.It is green.\n"
                + "\nb\nOnly licensed drivers may rent cars. Sam rented a car.\nWhat follows?\nA.Sam has no license.\nB.Sam is licensed.\nC.Sam owns a car.\nD.Sam walks.\n",
                StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset logiqaDs =
                MultiHopRagBenchmarkRunner.loadLogiQa(logiqaTxt, tempDir.resolve("logiqa-c"), 2);
        assertEquals(2, logiqaDs.items().size());
        assertEquals("A", logiqaDs.items().get(0).answer());
        assertEquals("B", logiqaDs.items().get(1).answer());
        assertTrue(MultiHopRagBenchmarkRunner.extractRetrievalQuery(logiqaDs.items().get(0).question())
                .contains("LOGIQA-001"));

        // 48. VitaminC NAACL 2021 (balanced SUPPORTS / REFUTES / NOT_ENOUGH_INFO contrast verification)
        Path vitJson = tempDir.resolve("vitaminc.json");
        Files.writeString(vitJson, """
                {"rows":[
                  {"row":{"page":"Dragon Con","claim":"Dragon Con had over 500 guests.","evidence":"More than 6000 guests attended.","label":"SUPPORTS"}},
                  {"row":{"page":"Mars","claim":"Mars has three moons.","evidence":"Mars has two small moons.","label":"REFUTES"}},
                  {"row":{"page":"Venus","claim":"Venus has active oceans.","evidence":"Venus has a dense CO2 atmosphere.","label":"NOT ENOUGH INFO"}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset vitDs =
                MultiHopRagBenchmarkRunner.loadVitaminC(vitJson, tempDir.resolve("vit-c"), 3);
        assertEquals(3, vitDs.items().size());
        assertEquals("SUPPORTS", vitDs.items().get(0).answer());
        assertEquals("REFUTES", vitDs.items().get(1).answer());
        assertEquals("NOT_ENOUGH_INFO", vitDs.items().get(2).answer());

        // 49. AdversarialQA TACL 2021 (adversarially authored reading comprehension)
        Path advJson = tempDir.resolve("advqa.json");
        Files.writeString(advJson, """
                {"rows":[
                  {"row":{"id":"a1","title":"Newcastle_upon_Tyne","context":"Town Moor is larger than Hampstead Heath.","question":"Which park has an alliterative name?","answers":{"text":["Hampstead Heath"]},"metadata":{"model_in_the_loop":"Combined"}}}
                ]}
                """, StandardCharsets.UTF_8);
        MultiHopRagBenchmarkRunner.MaterializedDataset advDs =
                MultiHopRagBenchmarkRunner.loadAdversarialQa(advJson, tempDir.resolve("adv-c"), 2);
        assertEquals(1, advDs.items().size());
        assertEquals("Hampstead Heath", advDs.items().get(0).answer());
        assertEquals("adv_combined", advDs.items().get(0).questionType());
    }
}
