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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class OfficeQaBenchmarkRunnerTest {

    private static Path treasuryMiniDir() {
        Path fromModule = Path.of("../../../evals/officeqa/datasets/treasury-mini").normalize();
        if (Files.isDirectory(fromModule)) return fromModule;
        return Path.of("evals/officeqa/datasets/treasury-mini").toAbsolutePath();
    }

    @Test
    void loadsBundledTreasuryMiniCsvAndRunsMultiArmComparison(@TempDir Path tempDir) throws Exception {
        Path dir = treasuryMiniDir();
        List<OfficeQaBenchmarkRunner.OfficeQaItem> items =
                OfficeQaBenchmarkRunner.loadCsv(dir.resolve("officeqa_mini.csv"));
        assertEquals(14, items.size());
        assertEquals("oqa-01", items.get(0).uid());
        assertEquals("[43848, 40626]", items.get(11).answer());

        // Verify all referenced source files exist in corpus/
        for (OfficeQaBenchmarkRunner.OfficeQaItem item : items) {
            assertFalse(item.sourceFiles().isEmpty(), item.uid());
            for (String f : item.sourceFiles()) {
                assertTrue(Files.isRegularFile(dir.resolve("corpus").resolve(f)),
                        "Missing corpus file " + f + " for " + item.uid());
            }
        }

        Map<String, OfficeQaBenchmarkRunner.OfficeQaArm> arms = new LinkedHashMap<>();
        arms.put("no-kb", item -> new OfficeQaBenchmarkRunner.ArmResponse(
                "<FINAL_ANSWER>0</FINAL_ANSWER>", 10.0, null));
        arms.put("oracle-docs", item -> new OfficeQaBenchmarkRunner.ArmResponse(
                "Computed from tables.\n<FINAL_ANSWER>" + item.answer() + "</FINAL_ANSWER>", 15.0, null));

        BenchmarkComparisonReport.ComparisonDocument doc = OfficeQaBenchmarkRunner.run(
                items, arms, "oracle-docs", tempDir, "test-oqa");

        BenchmarkComparisonReport.ArmReport oracle = doc.arms().stream()
                .filter(a -> a.arm().equals("oracle-docs")).findFirst().orElseThrow();
        BenchmarkComparisonReport.ArmReport noKb = doc.arms().stream()
                .filter(a -> a.arm().equals("no-kb")).findFirst().orElseThrow();

        assertEquals(1.0, oracle.metrics().get("Acc@1%"), 1e-6);
        assertEquals(1.0, oracle.metrics().get("Acc@0%"), 1e-6);
        assertEquals(0.0, noKb.metrics().get("Acc@1%"), 1e-6);
        assertTrue(Files.isRegularFile(tempDir.resolve("test-oqa-compare.md")));
    }

    @Test
    void loadsConvFinQaMultiTurnConversationAndMaterializesReport(@TempDir Path tempDir) throws Exception {
        Path devTurn = tempDir.resolve("dev_turn.json");
        Files.writeString(devTurn, """
                [
                  {
                    "id": "Single_ETR/2016/page_23.pdf-2_1",
                    "filename": "ETR/2016/page_23.pdf",
                    "pre_text": ["Revenue summary for fiscal years 2015 and 2016."],
                    "table": [
                      ["Metric", "2016", "2015"],
                      ["Revenue", "5829", "5735"]
                    ],
                    "post_text": ["All figures in millions."],
                    "annotation": {
                      "cur_dial": ["What was revenue in 2016?", "What was the change from 2015?"],
                      "turn_ind": 1,
                      "cur_type": "program_turn",
                      "exe_ans": 94.0
                    }
                  }
                ]
                """);
        Path corpusDir = tempDir.resolve("convfinqa-corpus");
        List<OfficeQaBenchmarkRunner.OfficeQaItem> items =
                OfficeQaBenchmarkRunner.loadConvFinQa(devTurn, corpusDir, 5);

        assertEquals(1, items.size());
        assertEquals("hard", items.get(0).difficulty());
        assertTrue(items.get(0).question().contains("Turn 1: What was revenue in 2016?"));
        assertTrue(items.get(0).question().contains("Current question (Turn 2): What was the change from 2015?"));
        assertTrue(Files.isRegularFile(corpusDir.resolve(items.get(0).sourceFiles().get(0))));
    }

    @Test
    void loadsFinanceBenchDiversifiedAcrossCompanies(@TempDir Path tempDir) throws Exception {
        Path fbJson = tempDir.resolve("financebench.json");
        Files.writeString(fbJson, """
                {
                  "rows": [
                    {
                      "row": {
                        "financebench_id": "fb-3m-1",
                        "company": "3M",
                        "doc_name": "3M_2018_10K",
                        "doc_type": "10k",
                        "doc_period": 2018,
                        "gics_sector": "Industrials",
                        "question_type": "metrics-generated",
                        "question_reasoning": "Information extraction",
                        "question": "What is the FY2018 capital expenditure amount (in USD millions) for 3M?",
                        "answer": "$1577.00",
                        "evidence": [
                          {
                            "doc_name": "3M_2018_10K",
                            "evidence_page_num": 59,
                            "evidence_text_full_page": "Purchases of property, plant and equipment (PP&E) (1,577)"
                          }
                        ]
                      }
                    },
                    {
                      "row": {
                        "financebench_id": "fb-3m-2",
                        "company": "3M",
                        "doc_name": "3M_2018_10K",
                        "doc_type": "10k",
                        "doc_period": 2018,
                        "gics_sector": "Industrials",
                        "question_type": "metrics-generated",
                        "question_reasoning": "Numerical reasoning",
                        "question": "What was 3M FY2018 net income?",
                        "answer": "$5363.00",
                        "evidence": [
                          {
                            "doc_name": "3M_2018_10K",
                            "evidence_page_num": 59,
                            "evidence_text_full_page": "Net income $5,363"
                          }
                        ]
                      }
                    },
                    {
                      "row": {
                        "financebench_id": "fb-adobe-1",
                        "company": "Adobe",
                        "doc_name": "ADOBE_2022_10K",
                        "doc_type": "10k",
                        "doc_period": 2022,
                        "gics_sector": "Information Technology",
                        "question_type": "metrics-generated",
                        "question_reasoning": "Numerical reasoning",
                        "question": "What was Adobe FY2022 operating margin?",
                        "answer": "34.6%",
                        "evidence": [
                          {
                            "doc_name": "ADOBE_2022_10K",
                            "evidence_page_num": 41,
                            "evidence_text_full_page": "Operating income $6,098 million; Total revenue $17,606 million."
                          }
                        ]
                      }
                    }
                  ]
                }
                """);
        Path corpusDir = tempDir.resolve("fb-corpus");
        List<OfficeQaBenchmarkRunner.OfficeQaItem> items =
                OfficeQaBenchmarkRunner.loadFinanceBench(fbJson, corpusDir, 2);

        assertEquals(2, items.size());
        assertEquals("fb-3m-1", items.get(0).uid());
        assertEquals("fb-adobe-1", items.get(1).uid());
        assertEquals("easy", items.get(0).difficulty());
        assertEquals("hard", items.get(1).difficulty());
        assertTrue(Files.isRegularFile(corpusDir.resolve(items.get(0).sourceFiles().get(0))));
        assertTrue(Files.isRegularFile(corpusDir.resolve(items.get(1).sourceFiles().get(0))));
    }

    @Test
    void loadsWikiTableQaOfflineAndRendersMarkdownTables(@TempDir Path tempDir) throws Exception {
        Path tsv = tempDir.resolve("wtq.tsv");
        Files.writeString(tsv, """
                id\tutterance\tcontext\ttargetValue
                nu-0\twhich country had the most cyclists?\tcsv/203-csv/733.csv\tItaly
                nu-1\thow many riders scored more than 15 points?\tcsv/204-csv/149.csv\t4
                """);
        Path cache = tempDir.resolve("wtq-cache");
        Files.createDirectories(cache);
        Files.writeString(cache.resolve("csv_203-csv_733.csv"), """
                "Rank","Cyclist","Time","Points"
                "1","Alejandro Valverde (ESP)","5h 29' 10\\"","40"
                "2","Davide Rebellin (ITA)","s.t.","30"
                "3","Paolo Bettini (ITA)","s.t.","20"
                """);
        Files.writeString(cache.resolve("page_203-page_733.json"), """
                {"title": "2008 Clasica de San Sebastian"}
                """);
        Files.writeString(cache.resolve("csv_204-csv_149.csv"), """
                "Rank","Rider","Points"
                "1","Rider A","40"
                "2","Rider B","30"
                "3","Rider C","20"
                "4","Rider D","18"
                """);
        Files.writeString(cache.resolve("page_204-page_149.json"), """
                {"title": "Sky Track Cycling"}
                """);
        Path corpusDir = tempDir.resolve("wtq-corpus");
        List<OfficeQaBenchmarkRunner.OfficeQaItem> items =
                OfficeQaBenchmarkRunner.loadWikiTableQa(tsv, cache, corpusDir, 2);

        assertEquals(2, items.size());
        assertEquals("4", items.get(0).answer());
        assertTrue(items.get(0).question().contains("Table: Sky Track Cycling"));
        assertEquals("Italy", items.get(1).answer());
        assertTrue(items.get(1).question().contains("Table: 2008 Clasica de San Sebastian"));
        String md0 = Files.readString(corpusDir.resolve(items.get(0).sourceFiles().get(0)));
        assertTrue(md0.contains("# Sky Track Cycling (csv/204-csv/149.csv)"));
        assertTrue(md0.contains("| Rank | Rider | Points |"));
        String md1 = Files.readString(corpusDir.resolve(items.get(1).sourceFiles().get(0)));
        assertTrue(md1.contains("| 1 | Alejandro Valverde (ESP) | 5h 29' 10\" | 40 |"));
        assertTrue(md1.contains("| 2 | Davide Rebellin (ITA) | s.t. | 30 |"));
        assertTrue(md1.contains("| 3 | Paolo Bettini (ITA) | s.t. | 20 |"));
    }

    @Test
    void loadsDocFinQaOfflineAndDeduplicatesFilings(@TempDir Path tempDir) throws Exception {
        Path json = tempDir.resolve("docfinqa.json");
        Files.writeString(json, """
                [
                  {"Context":"Item 7. Net revenue was $1,200 million in 2022 and $1,500 million in 2023.","Question":"What was the percentage growth in net revenue from 2022 to 2023?","Answer":"25%","Program":"(1500 - 1200) / 1200"},
                  {"Context":"Item 7. Net revenue was $1,200 million in 2022 and $1,500 million in 2023.","Question":"Duplicate filing question?","Answer":"1500","Program":"1500"},
                  {"Context":"Item 8. Total assets stood at $4,850 million at year end.","Question":"What were total assets at year end?","Answer":"$4,850 million","Program":"4850"}
                ]
                """);
        Path corpusDir = tempDir.resolve("docfinqa-corpus");
        List<OfficeQaBenchmarkRunner.OfficeQaItem> items =
                OfficeQaBenchmarkRunner.loadDocFinQa(json, corpusDir, 5);
        assertEquals(2, items.size());
        assertEquals("25%", items.get(0).answer());
        assertEquals("hard", items.get(0).difficulty());
        assertTrue(items.get(0).question().contains("DOCFINQA-SEC-001"));
        assertEquals("$4,850 million", items.get(1).answer());
        assertEquals("easy", items.get(1).difficulty());
    }

    @Test
    void cleansDocFinQaEscapedTabsAndRendersOfficeQaProV2Json(@TempDir Path tempDir) throws Exception {
        // 1. DocFinQA escaped \t/\n table cleanup
        String cleaned = OfficeQaBenchmarkRunner.cleanDocFinQaText(
                "# ANNUAL\tREPORT\n| Item\\t1A | Risk\\tFactors | 22 |\n| :--- | :--- | :--- |\n| PART\\tIV\\nItem\\t15 | Exhibits | 244 |");
        assertTrue(cleaned.contains("# ANNUAL REPORT"));
        assertTrue(cleaned.contains("| Item 1A | Risk Factors | 22 |"));
        assertTrue(cleaned.contains("| PART IV Item 15 | Exhibits | 244 |"));

        // 2. OfficeQA Pro V2 parsed JSON renderer + semicolon-delimited CSV loader
        Path jsonDir = tempDir.resolve("v2-jsons");
        Files.createDirectories(jsonDir);
        Files.writeString(jsonDir.resolve("combined_statement__historical__cs-1872.json"), """
                {
                  "document": {
                    "elements": [
                      {"type": "title", "content": "Combined Statement of Receipts 1872"},
                      {"type": "table", "content": "<table><tr><th>State</th><th>Ratio</th></tr><tr><td>Massachusetts</td><td>0.866</td></tr></table>"},
                      {"type": "footnote", "content": "Amounts in dollars."}
                    ]
                  }
                }
                """);
        Path csv = tempDir.resolve("officeqa_pro_v2.csv");
        Files.writeString(csv, """
                uid,question,answer,source_docs,source_files
                qid_7,"Which state had the highest ratio and what was it?","[Massachusetts, 0.866]","corpus_file=combined_statement__historical__cs-1872.txt | pdf_page_number=12 | year=1872","combined_statement__historical__cs-1872.txt"
                """);
        List<OfficeQaBenchmarkRunner.OfficeQaItem> v2Items = OfficeQaBenchmarkRunner.loadCsv(csv);
        assertEquals(1, v2Items.size());
        assertEquals("[Massachusetts, 0.866]", v2Items.get(0).answer());
        Path outTxtDir = tempDir.resolve("v2-txt");
        int rendered = OfficeQaBenchmarkRunner.materializeOfficeQaJsonCorpus(jsonDir, outTxtDir, v2Items);
        assertEquals(1, rendered);
        String renderedMd = Files.readString(outTxtDir.resolve("combined_statement__historical__cs-1872.txt"));
        assertTrue(renderedMd.contains("## Combined Statement of Receipts 1872"));
        assertTrue(renderedMd.contains("| State | Ratio |"));
        assertTrue(renderedMd.contains("| Massachusetts | 0.866 |"));

        // 3. Yale DocMath-Eval separator-less pipe table normalization + loader
        Path docMathJsonl = tempDir.resolve("docmath.jsonl");
        Files.writeString(docMathJsonl, """
                {"data_source":"docmath_0_20000","prompt":[{"role":"user","content":"Read:\\n<text>\\n||Year ended December 31,|\\n|<i>(Millions)</i>|2012|2011|\\n|Balance|$404|$349|\\n</text>\\n\\nWhat percent did the balance increase? (in percentage)\\n\\nFormat your response as follows: \\"Therefore, the answer is (insert answer here)\\"."}],"reward_model":{"ground_truth":"Therefore, the answer is 15.759."},"extra_info":{"index":42}}
                """);
        Path docMathCorpus = tempDir.resolve("docmath-corpus");
        List<OfficeQaBenchmarkRunner.OfficeQaItem> dmItems =
                OfficeQaBenchmarkRunner.loadDocMath(docMathJsonl, docMathCorpus, 4);
        assertEquals(1, dmItems.size());
        assertEquals("docmath-42", dmItems.get(0).uid());
        assertEquals("15.759%", dmItems.get(0).answer());
        String dmDoc = Files.readString(docMathCorpus.resolve(dmItems.get(0).sourceFiles().get(0)));
        assertTrue(dmDoc.contains("### Year ended December 31,"));
        assertTrue(dmDoc.contains("|(Millions)|2012|2011|"));
        assertTrue(dmDoc.contains("|---|---|---|"));
    }

    @Test
    void loadsHiTabHierarchicalTablesAndHonorsExplicitFalseBooleanFlags(@TempDir Path tempDir) throws Exception {
        // 1. HiTab hierarchical table rendering (merged regions + multi-row compound headers) + loader
        Path zipPath = tempDir.resolve("hitab_tables.zip");
        String tableJson = """
                {
                  "title": "Adult offenders in correctional services, 2013/2014",
                  "top_header_rows_num": 2,
                  "left_header_columns_num": 1,
                  "texts": [
                    ["Jurisdiction", "Correctional services", ""],
                    ["", "Custody", "Community"],
                    ["Provincial", "40,000", "76,442"],
                    ["Federal", "15,000", "7,895"]
                  ],
                  "merged_regions": [
                    {"first_row": 0, "last_row": 0, "first_column": 1, "last_column": 2}
                  ]
                }
                """;
        try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new java.util.zip.ZipEntry("tables/raw/1028.json"));
            zos.write(tableJson.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        Path jsonlPath = tempDir.resolve("hitab_test.jsonl");
        Files.writeString(jsonlPath, """
                {"id":"h1","table_id":"1028","table_source":"statcan","question":"What is the total adult offenders in provincial and federal custody?","answer":[55000],"aggregation":["sum"]}
                """, StandardCharsets.UTF_8);

        Path corpusDir = tempDir.resolve("hitab-corpus");
        List<OfficeQaBenchmarkRunner.OfficeQaItem> items =
                OfficeQaBenchmarkRunner.loadHiTab(jsonlPath, zipPath, corpusDir, 4);
        assertEquals(1, items.size());
        assertEquals("hitab-1", items.get(0).uid());
        assertEquals("55000", items.get(0).answer());
        assertEquals("hard", items.get(0).difficulty());
        String md = Files.readString(corpusDir.resolve(items.get(0).sourceFiles().get(0)));
        assertTrue(md.contains("Correctional services / Custody"));
        assertTrue(md.contains("Correctional services / Community"));
        assertTrue(md.contains("| Provincial | 40,000 | 76,442 |"));

        // 2. Fix #20: BenchmarkCli.parseArgs must honor explicit `--crawl-corpus false` instead of forcing true
        var parsedFalse = BenchmarkCli.parseArgs(new String[]{
                "graphrag-bench-medical", "--crawl-corpus", "false", "--limit", "12"
        }, 1);
        assertEquals("false", parsedFalse.get("--crawl-corpus"));
        assertEquals("12", parsedFalse.get("--limit"));

        var parsedBare = BenchmarkCli.parseArgs(new String[]{
                "docfinqa", "--crawl-corpus", "--limit", "8"
        }, 1);
        assertEquals("true", parsedBare.get("--crawl-corpus"));
        assertEquals("8", parsedBare.get("--limit"));

        // 3. Fix #21: HiTab div ratio-to-percentage scaling (0.876527 -> 87.65%)
        Path jsonlPct = tempDir.resolve("hitab_pct.jsonl");
        Files.writeString(jsonlPct, """
                {"id":"h2","table_id":"1028","table_source":"statcan","question":"What percentage of offenders were in custody?","answer":[0.876527],"aggregation":["div"]}
                """, StandardCharsets.UTF_8);
        List<OfficeQaBenchmarkRunner.OfficeQaItem> pctItems =
                OfficeQaBenchmarkRunner.loadHiTab(jsonlPct, zipPath, tempDir.resolve("hitab-pct"), 2);
        assertEquals(1, pctItems.size());
        assertEquals("87.65%", pctItems.get(0).answer());

        // 4. TabMWP (ICLR 2023) free-text tabular math word problems
        Path tabMwpJson = tempDir.resolve("tabmwp.json");
        Files.writeString(tabMwpJson, """
                {
                  "16": {
                    "question": "What is the mean of the numbers?",
                    "choices": null,
                    "answer": "84",
                    "unit": "$",
                    "table_title": "Coin collections",
                    "table": "Name | Value\\nBraden | 76\\nCamilla | 92",
                    "ques_type": "free_text",
                    "ans_type": "integer_number",
                    "grade": 7
                  }
                }
                """, StandardCharsets.UTF_8);
        Path tabMwpCorpus = tempDir.resolve("tabmwp-corpus");
        List<OfficeQaBenchmarkRunner.OfficeQaItem> mwpItems =
                OfficeQaBenchmarkRunner.loadTabMwp(tabMwpJson, tabMwpCorpus, 4);
        assertEquals(1, mwpItems.size());
        assertEquals("tabmwp-16", mwpItems.get(0).uid());
        assertEquals("$84", mwpItems.get(0).answer());
        assertEquals("hard", mwpItems.get(0).difficulty());
        String mwpDoc = Files.readString(tabMwpCorpus.resolve(mwpItems.get(0).sourceFiles().get(0)));
        assertTrue(mwpDoc.contains("| Name | Value |"));
        assertTrue(mwpDoc.contains("|---|---|"));

        // 5. Kensho BizBench SEC-NUM (multi-table SEC footnote cleaner + XBRL loader)
        Path secJson = tempDir.resolve("bizbench_sec.json");
        Files.writeString(secJson, """
                {
                  "rows": [
                    {
                      "row_idx": 50,
                      "row": {
                        "question": "Operating Lease, Liability, Noncurrent",
                        "answer": "85",
                        "task": "SEC-NUM",
                        "context": "Lease footnote:\\n\\n|  |  |  |\\n| --- | --- | --- |\\n| (Dollars in millions) | Line item | Balance |\\n| Operating leases | Other liabilities | $ | 85 |\\n| Discount rate | Operating | 4.3 | % |"
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);
        Path secCorpus = tempDir.resolve("bizbench-sec-corpus");
        List<OfficeQaBenchmarkRunner.OfficeQaItem> secItems =
                OfficeQaBenchmarkRunner.loadBizBenchSec(secJson, secCorpus, 4);
        assertEquals(1, secItems.size());
        assertEquals("bizbench-sec-50", secItems.get(0).uid());
        assertEquals("85", secItems.get(0).answer());
        String secDoc = Files.readString(secCorpus.resolve(secItems.get(0).sourceFiles().get(0)));
        assertTrue(secDoc.contains("| (Dollars in millions) | Line item | Balance |"));
        assertTrue(secDoc.contains("| Operating leases | Other liabilities | $85 |"));
        assertTrue(secDoc.contains("| Discount rate | Operating | 4.3% |"));

        // 6. SciTableQA (MIT/ODU 2025): Textract CSV cleaning (leading apostrophe + Confidence Scores truncation) & GT extraction
        Path sciCache = tempDir.resolve("scitableqa-cache");
        Files.createDirectories(sciCache);
        Files.writeString(sciCache.resolve("t1.csv"),
                "\"'Class\",\"'Train\",\"'Dev\",\n\"'Original\",\"'267\",\"'50\",\n\"'Candidates\",\"'2669\",\"'500\",\n\n'Confidence Scores % (Table Cell)\n\"'94.6\",\"'89.7\",\"'89.8\",\n");
        Files.writeString(sciCache.resolve("t1.json"), """
                [{"QuestionID":"Q1","Question":"What is the average Train?","Answer":"Average = 881","TableName":"table-1.csv","GT":"Average Train = (267 + 2669) / 2 = 1468"}]
                """);
        Path sciManifest = tempDir.resolve("scitableqa_manifest.json");
        Files.writeString(sciManifest, """
                [{"domain":"CompSci","paperId":"16031","tableName":"table-1.csv","qaFile":"t1.json","csvFile":"t1.csv"}]
                """);
        Path sciCorpus = tempDir.resolve("scitableqa-corpus");
        List<OfficeQaBenchmarkRunner.OfficeQaItem> sciItems =
                OfficeQaBenchmarkRunner.loadSciTableQa(sciManifest, sciCache, sciCorpus, 4);
        assertEquals(1, sciItems.size());
        assertEquals("1468", sciItems.get(0).answer());
        String sciDoc = Files.readString(sciCorpus.resolve(sciItems.get(0).sourceFiles().get(0)));
        assertTrue(sciDoc.contains("| Class | Train | Dev |"));
        assertTrue(sciDoc.contains("| Original | 267 | 50 |"));
        assertFalse(sciDoc.contains("Confidence Scores"));

        // 7. Kensho BizBench CodeTAT-QA (nested JSON financial table renderer + loader)
        Path codeTatJson = tempDir.resolve("bizbench_codetatqa.json");
        Files.writeString(codeTatJson, """
                {"rows":[{"row_idx":3600,"row":{"question":"What is the average salaries and fees between 2018 and 2019?","answer":"4","task":"CodeTAT-QA","context":"{\\"Salaries and fees\\":{\\"2019 m\\":4,\\"2018 m\\":4},\\"Incentive schemes\\":{\\"2019 m\\":2,\\"2018 m\\":3}}","program":"answer = (4 + 4) / 2"}}]}
                """);
        Path codeTatCorpus = tempDir.resolve("bizbench-codetatqa-corpus");
        List<OfficeQaBenchmarkRunner.OfficeQaItem> ctItems =
                OfficeQaBenchmarkRunner.loadBizBenchCodeTatQa(codeTatJson, codeTatCorpus, 4);
        assertEquals(1, ctItems.size());
        assertEquals("4", ctItems.get(0).answer());
        String ctDoc = Files.readString(codeTatCorpus.resolve(ctItems.get(0).sourceFiles().get(0)));
        assertTrue(ctDoc.contains("| Line Item | 2019 m | 2018 m |"));
        assertTrue(ctDoc.contains("| Salaries and fees | 4 | 4 |"));

        // 8. Kensho BizBench CodeFinQA (SEC 10-K prose + HTML-cleaned Markdown table loader)
        Path codeFinJson = tempDir.resolve("bizbench_codefinqa.json");
        Files.writeString(codeFinJson, """
                {"rows":[{"row_idx":3950,"row":{"question":"What was the ratio of amortization expense in 2018 to 2019?","answer":"1.19","task":"CodeFinQA","context":"humana 2019s amortization 2014 notes.\\n\\n| | <i>(in millions)</i> |\\n| :--- | :--- |\\n| 2018 | $64 |\\n| 2019 | 54 |\\n","program":"answer = 64 / 54"}}]}
                """);
        Path codeFinCorpus = tempDir.resolve("bizbench-codefinqa-corpus");
        List<OfficeQaBenchmarkRunner.OfficeQaItem> cfItems =
                OfficeQaBenchmarkRunner.loadBizBenchCodeFinQa(codeFinJson, codeFinCorpus, 4);
        assertEquals(1, cfItems.size());
        assertEquals("1.19", cfItems.get(0).answer());
        String cfDoc = Files.readString(codeFinCorpus.resolve(cfItems.get(0).sourceFiles().get(0)));
        assertTrue(cfDoc.contains("humana's amortization — notes."));
        assertTrue(cfDoc.contains("| 2018 | $64 |"));
        assertFalse(cfDoc.contains("<i>"));

        // 9. Kensho BizBench ConvFinQA (quantity extraction with Conext: prefix strip)
        Path convJson = tempDir.resolve("bizbench_convfinqa.json");
        Files.writeString(convJson, """
                {"rows":[{"row_idx":2240,"row":{"question":"What were total annual dividend requirements?","answer":"3","task":"ConvFinQA","context":"Conext: \\nthe aes corporation 2014 notes.\\n\\n| | | |\\n| :--- | :--- | :--- |\\n| 1 | 2016 | 2015 |\\n| 2 | $618 | $460 |\\n"}}]}
                """);
        Path convCorpus = tempDir.resolve("bizbench-convfinqa-corpus");
        List<OfficeQaBenchmarkRunner.OfficeQaItem> cvItems =
                OfficeQaBenchmarkRunner.loadBizBenchConvFinQa(convJson, convCorpus, 4);
        assertEquals(1, cvItems.size());
        assertEquals("3", cvItems.get(0).answer());
        String cvDoc = Files.readString(convCorpus.resolve(cvItems.get(0).sourceFiles().get(0)));
        assertFalse(cvDoc.contains("Conext:"));
        assertTrue(cvDoc.contains("| 1 | 2016 | 2015 |"));

        // 10. ChartQA Human-Authored Tables (ACL 2022 Statista/Pew/OWID CSV table loader + visual filter)
        Path cqaCache = tempDir.resolve("chartqa-cache");
        Files.createDirectories(cqaCache);
        Files.writeString(cqaCache.resolve("41699051005347.csv"),
                "Country,\"Food price index, 1934\"\nLamb,103.7\nCorn,103.13\n");
        Path cqaJson = tempDir.resolve("chartqa.json");
        Files.writeString(cqaJson, """
                [
                  {"imgname":"41699051005347.png","query":"What color is the highest bar?","label":"blue"},
                  {"imgname":"41699051005347.png","query":"What is the difference between Lamb and Corn?","label":"0.57"}
                ]
                """);
        Path cqaCorpus = tempDir.resolve("chartqa-corpus");
        List<OfficeQaBenchmarkRunner.OfficeQaItem> cqaItems =
                OfficeQaBenchmarkRunner.loadChartQa(cqaJson, cqaCache, cqaCorpus, 4);
        assertEquals(1, cqaItems.size());
        assertEquals("0.57", cqaItems.get(0).answer());
        String cqaDoc = Files.readString(cqaCorpus.resolve(cqaItems.get(0).sourceFiles().get(0)));
        assertTrue(cqaDoc.contains("| Lamb | 103.7 |"));
    }
}
