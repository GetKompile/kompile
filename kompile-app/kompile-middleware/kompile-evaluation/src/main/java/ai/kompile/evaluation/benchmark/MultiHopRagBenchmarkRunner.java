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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/**
 * Pure-Java multi-hop RAG benchmark runner supporting:
 * <ul>
 *   <li><b>HotpotQA</b> ({@code hotpot_dev_distractor_v1.json}, CC BY-SA 4.0): 2-hop
 *       {@code bridge} and {@code comparison} Wikipedia QA with distractor documents and official
 *       {@code EM}/{@code F1} scoring ported 1:1 from {@code hotpot_evaluate_v1.py}.</li>
 *   <li><b>MultiHop-RAG</b> (COLM 2024, ODC-BY, {@code yixuantt/MultiHopRAG} ungated on Hugging Face):
 *       2-to-4-document news QA across {@code inference_query}, {@code comparison_query},
 *       {@code temporal_query}, and {@code null_query} (unanswerable abstention), with official
 *       {@code Hits@4}, {@code Hits@10}, {@code MAP@10}, {@code MRR@10} retrieval scoring ported
 *       from {@code retrieval_evaluate.py} plus strict {@code EM}/{@code F1}/abstention scoring.</li>
 * </ul>
 *
 * <p>Supports 4 live arms: {@code no-kb}, {@code rag} (1-hop Kompile {@code knowledge_search}),
 * {@code graph-rag} (2-hop Kompile {@code knowledge_search} + {@code graph_search} bridge entity
 * expansion over the crawled {@code .kgraph}), and {@code oracle-docs}.</p>
 */
public final class MultiHopRagBenchmarkRunner {

    public static final String HOTPOTQA_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=hotpotqa/hotpot_qa&config=distractor&split=validation&offset=0&length=100";
    public static final String TWOWIKI_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=framolfese/2WikiMultihopQA&config=default&split=validation&offset=0&length=100";
    public static final String PUBMEDQA_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=qiaojin/PubMedQA&config=pqa_labeled&split=train&offset=0&length=100";
    public static final String MUSIQUE_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=dgslibisey/MuSiQue&config=default&split=validation&offset=0&length=100";
    public static final String MUSIQUE_3HOP_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=bdsaglam/musique&config=answerable&split=validation&offset=1300&length=100";
    public static final String MUSIQUE_4HOP_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=bdsaglam/musique&config=answerable&split=validation&offset=2050&length=100";
    public static final String SQUADV2_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=rajpurkar/squad_v2&config=squad_v2&split=validation&offset=0&length=100";
    public static final String FAITHEVAL_COUNTERFACTUAL_URL =
            "https://datasets-server.huggingface.co/rows?dataset=Salesforce/FaithEval-counterfactual-v1.0&config=default&split=test&offset=0&length=100";
    public static final String FAITHEVAL_UNANSWERABLE_URL =
            "https://datasets-server.huggingface.co/rows?dataset=Salesforce/FaithEval-unanswerable-v1.0&config=default&split=test&offset=0&length=100";
    public static final String SCIFACT_TAR_URL =
            "https://scifact.s3-us-west-2.amazonaws.com/release/latest/data.tar.gz";
    public static final String DROP_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=ucinlp/drop&config=default&split=validation&offset=0&length=100";
    public static final String BOOLQ_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=google/boolq&config=default&split=validation&offset=0&length=100";
    public static final String RAGBENCH_BASE_URL =
            "https://datasets-server.huggingface.co/rows?dataset=galileo-ai/ragbench&config=%s&split=test&offset=0&length=50";
    public static final String TABFACT_CLAIMS_URL =
            "https://raw.githubusercontent.com/wenhuchen/Table-Fact-Checking/master/collected_data/r1_training_all.json";
    public static final String TABFACT_SMALL_TEST_IDS_URL =
            "https://raw.githubusercontent.com/wenhuchen/Table-Fact-Checking/master/data/small_test_id.json";
    public static final String TABFACT_CSV_BASE =
            "https://raw.githubusercontent.com/wenhuchen/Table-Fact-Checking/master/data/all_csv/";
    public static final String FRAMES_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=google/frames-benchmark&config=default&split=test&offset=0&length=100";
    public static final String HOVER_DEV_URL =
            "https://raw.githubusercontent.com/hover-nlp/hover/main/data/hover/hover_dev_release_v1.1.json";
    public static final String HYBRIDQA_DEV_URL =
            "https://raw.githubusercontent.com/wenhuchen/HybridQA/master/released_data/dev.json";
    public static final String HYBRIDQA_TABLE_BASE =
            "https://raw.githubusercontent.com/wenhuchen/WikiTables-WithLinks/master/tables_tok/";
    public static final String HYBRIDQA_REQUEST_BASE =
            "https://raw.githubusercontent.com/wenhuchen/WikiTables-WithLinks/master/request_tok/";
    public static final String FEVER_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=copenlu/fever_gold_evidence&config=default&split=validation&offset=0&length=100";
    public static final String STRATEGYQA_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=ChilleD/StrategyQA&config=default&split=test&offset=0&length=100";
    public static final String MULTIRC_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=aps/super_glue&config=multirc&split=validation&offset=0&length=100";
    public static final String NARRATIVEQA_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=deepmind/narrativeqa&config=default&split=validation&offset=0&length=20";
    public static final String QUALITY_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=tasksource/QuALITY&config=default&split=validation&offset=0&length=100";
    public static final String TRIVIAQA_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=mandarjoshi/trivia_qa&config=rc.wikipedia&split=validation&offset=0&length=25";
    public static final String SCIQ_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=allenai/sciq&config=default&split=test&offset=0&length=100";
    public static final String CONTRACTNLI_TEST_URL =
            "https://datasets-server.huggingface.co/rows?dataset=presencesw/contractnli&config=default&split=test&offset=0&length=100";
    public static final String HALUBENCH_TEST_URL =
            "https://datasets-server.huggingface.co/rows?dataset=PatronusAI/HaluBench&config=default&split=test&offset=10000&length=100";
    public static final String FINDER_TRAIN_URL =
            "https://datasets-server.huggingface.co/rows?dataset=Linq-AI-Research/FinDER&config=default&split=train&offset=0&length=100";
    public static final String FETAQA_TEST_URL =
            "https://datasets-server.huggingface.co/rows?dataset=DongfuJiang/FeTaQA&config=default&split=test&offset=0&length=50";
    public static final String LONGBENCH_V2_URL =
            "https://datasets-server.huggingface.co/rows?dataset=zai-org/LongBench-v2&config=default&split=train&offset=0&length=25";
    public static final String ASQA_DEV_URL =
            "https://datasets-server.huggingface.co/rows?dataset=din0s/asqa&config=default&split=dev&offset=0&length=50";
    public static final String QASPER_TEST_TGZ_URL =
            "https://qasper-dataset.s3.us-west-2.amazonaws.com/qasper-test-and-evaluator-v0.3.tgz";
    public static final String QMSUM_VAL_URL =
            "https://datasets-server.huggingface.co/rows?dataset=pszemraj/qmsum-cleaned&config=default&split=validation&offset=0&length=30";
    public static final String LEGALBENCH_PRIVACY_URL =
            "https://datasets-server.huggingface.co/rows?dataset=nguha/legalbench&config=privacy_policy_qa&split=test&offset=0&length=100";
    public static final String RECORD_VAL_URL =
            "https://datasets-server.huggingface.co/rows?dataset=aps/super_glue&config=record&split=validation&offset=0&length=100";
    public static final String COQA_VAL_URL =
            "https://datasets-server.huggingface.co/rows?dataset=stanfordnlp/coqa&config=default&split=validation&offset=0&length=50";
    public static final String LEGALBENCH_CONTRACT_QA_URL =
            "https://datasets-server.huggingface.co/rows?dataset=nguha/legalbench&config=contract_qa&split=test&offset=0&length=100";
    public static final String BIOASQ_QA_URL =
            "https://datasets-server.huggingface.co/rows?dataset=rag-datasets/rag-mini-bioasq&config=question-answer-passages&split=test&offset=0&length=100";
    public static final String NCBI_PUBMED_EFETCH_BASE =
            "https://eutils.ncbi.nlm.nih.gov/entrez/eutils/efetch.fcgi?db=pubmed&retmode=xml&id=";
    public static final String MSMARCO_VAL_URL =
            "https://datasets-server.huggingface.co/rows?dataset=microsoft/ms_marco&config=v2.1&split=validation&offset=0&length=100";
    public static final String LEGALBENCH_CUAD_YES_URL =
            "https://datasets-server.huggingface.co/rows?dataset=nguha/legalbench&config=cuad_audit_rights&split=test&offset=0&length=50";
    public static final String LEGALBENCH_CUAD_NO_URL =
            "https://datasets-server.huggingface.co/rows?dataset=nguha/legalbench&config=cuad_audit_rights&split=test&offset=1100&length=50";
    public static final String NATURAL_QUESTIONS_VAL_URL =
            "https://datasets-server.huggingface.co/rows?dataset=lucadiliello/naturalquestionsshortqa&config=default&split=validation&offset=0&length=100";
    public static final String NEWSQA_VAL_URL =
            "https://datasets-server.huggingface.co/rows?dataset=lucadiliello/newsqa&config=default&split=validation&offset=0&length=100";
    public static final String WIKIQA_TEST_URL =
            "https://datasets-server.huggingface.co/rows?dataset=microsoft/wiki_qa&config=default&split=test&offset=0&length=100";
    public static final String TYDIQA_VAL_URL =
            "https://datasets-server.huggingface.co/rows?dataset=copenlu/answerable_tydiqa&config=default&split=validation&offset=0&length=100";
    public static final String SQUADV1_VAL_URL =
            "https://datasets-server.huggingface.co/rows?dataset=rajpurkar/squad&config=plain_text&split=validation&offset=0&length=100";
    public static final String QASC_VAL_URL =
            "https://datasets-server.huggingface.co/rows?dataset=allenai/qasc&config=default&split=validation&offset=0&length=100";
    public static final String LEGALBENCH_MAUD_URL =
            "https://datasets-server.huggingface.co/rows?dataset=nguha/legalbench&config=maud_accuracy_of_target_general_rw_bringdown_timing_answer&split=test&offset=0&length=100";
    public static final String RACE_HIGH_TEST_URL =
            "https://datasets-server.huggingface.co/rows?dataset=ehovy/race&config=high&split=test&offset=0&length=100";
    public static final String XQUAD_ROW_URL_TEMPLATE =
            "https://datasets-server.huggingface.co/rows?dataset=google/xquad&config=xquad.%s&split=validation&offset=%d&length=1";
    public static final List<String> XQUAD_LANGUAGES = List.of(
            "ar", "de", "el", "en", "es", "hi", "ro", "ru", "th", "tr", "vi", "zh");
    public static final String OPENBOOKQA_TEST_URL =
            "https://datasets-server.huggingface.co/rows?dataset=allenai/openbookqa&config=additional&split=test&offset=0&length=100";
    public static final String BAMBOOGLE_TEST_URL =
            "https://datasets-server.huggingface.co/rows?dataset=chiayewken/bamboogle&config=default&split=test&offset=0&length=100";
    public static final String POPQA_ROW_URL_TEMPLATE =
            "https://datasets-server.huggingface.co/rows?dataset=akariasai/PopQA&config=default&split=test&offset=%d&length=8";
    public static final String FINANCIAL_QA_10K_URL_TEMPLATE =
            "https://datasets-server.huggingface.co/rows?dataset=virattt/financial-qa-10K&config=default&split=train&offset=%d&length=6";
    public static final String LEXGLUE_CASEHOLD_TEST_URL =
            "https://datasets-server.huggingface.co/rows?dataset=coastalcph/lex_glue&config=case_hold&split=test&offset=0&length=100";
    public static final String LEGALBENCH_CUAD_LAW_YES_URL =
            "https://datasets-server.huggingface.co/rows?dataset=nguha/legalbench&config=cuad_governing_law&split=test&offset=0&length=30";
    public static final String LEGALBENCH_CUAD_LAW_NO_URL =
            "https://datasets-server.huggingface.co/rows?dataset=nguha/legalbench&config=cuad_governing_law&split=test&offset=500&length=30";
    public static final String LEGALBENCH_LOBBYING_A_URL =
            "https://datasets-server.huggingface.co/rows?dataset=nguha/legalbench&config=corporate_lobbying&split=test&offset=0&length=40";
    public static final String LEGALBENCH_LOBBYING_B_URL =
            "https://datasets-server.huggingface.co/rows?dataset=nguha/legalbench&config=corporate_lobbying&split=test&offset=250&length=40";
    public static final String LEXGLUE_LEDGAR_TEST_URL =
            "https://datasets-server.huggingface.co/rows?dataset=coastalcph/lex_glue&config=ledgar&split=test&offset=0&length=100";
    public static final String MEDMCQA_VAL_URL =
            "https://datasets-server.huggingface.co/rows?dataset=openlifescienceai/medmcqa&config=default&split=validation&offset=0&length=100";
    public static final String LEGALBENCH_CUAD_ASSIGN_YES_URL =
            "https://datasets-server.huggingface.co/rows?dataset=nguha/legalbench&config=cuad_anti-assignment&split=test&offset=0&length=30";
    public static final String LEGALBENCH_CUAD_ASSIGN_NO_URL =
            "https://datasets-server.huggingface.co/rows?dataset=nguha/legalbench&config=cuad_anti-assignment&split=test&offset=700&length=30";
    public static final String KORQUAD_ROW_URL_TEMPLATE =
            "https://datasets-server.huggingface.co/rows?dataset=KorQuAD/squad_kor_v1&config=squad_kor_v1&split=validation&offset=%d&length=3";
    public static final String CMRC2018_ROW_URL_TEMPLATE =
            "https://datasets-server.huggingface.co/rows?dataset=hfl/cmrc2018&config=default&split=validation&offset=%d&length=3";
    public static final String LEXGLUE_SCOTUS_TEST_URL =
            "https://datasets-server.huggingface.co/rows?dataset=coastalcph/lex_glue&config=scotus&split=test&offset=0&length=16";
    public static final String GRAPHRAG_BENCH_MEDICAL_CORPUS_URL =
            "https://huggingface.co/datasets/GraphRAG-Bench/GraphRAG-Bench/resolve/main/Datasets/Corpus/medical.json";
    public static final String GRAPHRAG_BENCH_MEDICAL_QUESTIONS_URL =
            "https://huggingface.co/datasets/GraphRAG-Bench/GraphRAG-Bench/resolve/main/Datasets/Questions/medical_questions.json";
    public static final String GRAPHRAG_BENCH_NOVEL_CORPUS_URL =
            "https://huggingface.co/datasets/GraphRAG-Bench/GraphRAG-Bench/resolve/main/Datasets/Corpus/novel.json";
    public static final String GRAPHRAG_BENCH_NOVEL_QUESTIONS_URL =
            "https://huggingface.co/datasets/GraphRAG-Bench/GraphRAG-Bench/resolve/main/Datasets/Questions/novel_questions.json";
    public static final String CLAPNQ_VAL_URL =
            "https://datasets-server.huggingface.co/rows?dataset=PrimeQA/clapnq&config=default&split=validation&offset=0&length=100";
    public static final String MULTIDOC2DIAL_ZIP_URL =
            "https://doc2dial.github.io/multidoc2dial/file/multidoc2dial.zip";
    public static final String RGB_INTEGRATION_URL =
            "https://raw.githubusercontent.com/chen700564/RGB/master/data/en_int.json";
    public static final String RGB_COUNTERFACTUAL_URL =
            "https://raw.githubusercontent.com/chen700564/RGB/master/data/en_fact.json";
    public static final String RGB_NEGATIVE_URL =
            "https://raw.githubusercontent.com/chen700564/RGB/master/data/en_refine.json";
    public static final String RAGTRUTH_SOURCE_URL =
            "https://raw.githubusercontent.com/ParticleMedia/RAGTruth/main/dataset/source_info.jsonl";
    public static final String RAGTRUTH_RESPONSE_URL =
            "https://raw.githubusercontent.com/ParticleMedia/RAGTruth/main/dataset/response.jsonl";
    public static final String QTSUMM_TEST_URL =
            "https://datasets-server.huggingface.co/rows?dataset=Raywithyou/QTSumm&config=default&split=test&offset=0&length=40";
    public static final String WICE_TEST_URL =
            "https://raw.githubusercontent.com/ryokamoi/wice/main/data/entailment_retrieval/claim/test.jsonl";
    public static final String SCITAB_JSON_URL =
            "https://raw.githubusercontent.com/XinyuanLu00/SciTab/main/dataset/sci_tab.json";
    public static final String INFOTABS_DEV_URL =
            "https://raw.githubusercontent.com/infotabs/infotabs/master/data/maindata/infotabs_dev.tsv";
    public static final String INFOTABS_TABLE_BASE_URL =
            "https://raw.githubusercontent.com/infotabs/infotabs/master/data/tables/json/";
    public static final String AVERITEC_DEV_URL =
            "https://raw.githubusercontent.com/MichSchli/AVeriTeC/main/data/dev.json";
    public static final String CLIMATE_FEVER_TEST_URL =
            "https://datasets-server.huggingface.co/rows?dataset=tdiggelm/climate_fever&config=default&split=test&offset=0&length=100";
    public static final String TIMEQA_TEST_URL =
            "https://datasets-server.huggingface.co/rows?dataset=hugosousa/TimeQA&config=default&split=test&offset=0&length=100";
    public static final String HEALTHVER_TEST_URL =
            "https://raw.githubusercontent.com/sarrouti/HealthVer/master/data/healthver_test.csv";
    public static final String PROOFWRITER_DEPTH5_BASE_URL =
            "https://datasets-server.huggingface.co/rows?dataset=tasksource/proofwriter&config=default&split=test&length=100&offset=";
    public static final String ROG_CWQ_TEST_URL =
            "https://datasets-server.huggingface.co/rows?dataset=rmanluo/RoG-cwq&config=default&split=test&offset=0&length=20";
    public static final String ROG_WEBQSP_TEST_URL =
            "https://datasets-server.huggingface.co/rows?dataset=rmanluo/RoG-webqsp&config=default&split=test&offset=0&length=20";
    public static final String LOGIC2TEXT_TEST_URL =
            "https://raw.githubusercontent.com/czyssrs/Logic2Text/master/dataset/test.json";
    public static final String FOLIO_VAL_URL =
            "https://raw.githubusercontent.com/Yale-LILY/FOLIO/main/data/v0.0/folio-validation.jsonl";
    public static final String ROPES_VAL_URL =
            "https://datasets-server.huggingface.co/rows?dataset=allenai/ropes&config=plain_text&split=validation&offset=0&length=100";
    public static final String LOGIQA_TEST_URL =
            "https://raw.githubusercontent.com/lgw863/LogiQA-dataset/master/Test.txt";
    public static final String VITAMINC_VAL_URL =
            "https://datasets-server.huggingface.co/rows?dataset=tals/vitaminc&config=default&split=validation&offset=0&length=100";
    public static final String ADVERSARIALQA_VAL_URL =
            "https://datasets-server.huggingface.co/rows?dataset=UCLNLP/adversarial_qa&config=adversarialQA&split=validation&offset=0&length=100";
    public static final String WIKIPEDIA_API_BASE =
            "https://en.wikipedia.org/w/api.php";
    public static final String MULTIHOP_RAG_QUERIES_URL =
            "https://huggingface.co/datasets/yixuantt/MultiHopRAG/resolve/main/MultiHopRAG.json";
    public static final String MULTIHOP_RAG_CORPUS_URL =
            "https://huggingface.co/datasets/yixuantt/MultiHopRAG/resolve/main/corpus.json";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern GRAPH_LABEL_PATTERN = Pattern.compile("\"(?:name|label)\"\\s*:\\s*\"([^\"]{2,80})\"");
    private static final Pattern MARKDOWN_ENTITY_PATTERN = Pattern.compile(
            "(?m)^-\\s+\\*\\*([^*\\n]{2,80})\\*\\*(?:\\s*\\(([^)\\n]{1,40})\\))?");
    private static final Pattern MARKDOWN_REL_PATTERN = Pattern.compile(
            "(?m)^-\\s+(.+?)\\s+->\\s+\\[[^\\]]+\\]\\s+->\\s+([^:\\n]{2,80})");
    private static final Pattern PASSAGE_HEADER_TITLE_PATTERN = Pattern.compile(
            "(?m)^#\\s+([^\\n]{2,80})$");
    private static final Pattern ENTITY_LINE_PATTERN = Pattern.compile(
            "(?:Entity|Node|Name|Label)\\s*[:=]\\s*([^|\\n()\\[\\]]{2,80})", Pattern.CASE_INSENSITIVE);

    private MultiHopRagBenchmarkRunner() {}

    /** Single multi-hop QA item with supporting documents, gold evidence snippets, and optional answer aliases. */
    public record MultiHopItem(
            String id,
            String question,
            String answer,
            String questionType,
            boolean expectAbstention,
            List<String> goldDocFiles,
            List<String> goldEvidenceSnippets,
            List<String> goldDocTitles,
            List<String> answerAliases) {

        public MultiHopItem(
                String id,
                String question,
                String answer,
                String questionType,
                boolean expectAbstention,
                List<String> goldDocFiles,
                List<String> goldEvidenceSnippets,
                List<String> goldDocTitles) {
            this(id, question, answer, questionType, expectAbstention, goldDocFiles,
                    goldEvidenceSnippets, goldDocTitles,
                    (answer == null || answer.isBlank()) ? List.of() : List.of(answer));
        }

        public List<String> allGoldAnswers() {
            LinkedHashSet<String> all = new LinkedHashSet<>();
            if (answer != null && !answer.isBlank()) {
                all.add(answer);
            }
            if (answerAliases != null) {
                for (String a : answerAliases) {
                    if (a != null && !a.isBlank()) {
                        all.add(a);
                    }
                }
            }
            return List.copyOf(all);
        }
    }

    /** Materialized dataset slice + crawlable text corpus directory. */
    public record MaterializedDataset(
            String suiteName,
            List<MultiHopItem> items,
            Path corpusDir,
            int documentCount) {}

    /** Response from a benchmark arm, including retrieved passages for retrieval scoring. */
    public record ArmResponse(
            String response,
            List<String> retrievedPassages,
            double latencyMs,
            String error) {}

    @FunctionalInterface
    public interface MultiHopArm {
        ArmResponse answer(MultiHopItem item);
    }

    /** Ensure a public dataset file is cached locally via Java's {@link HttpClient}. */
    public static Path ensureDownloaded(String url, Path targetPath) throws IOException {
        if (Files.isRegularFile(targetPath) && Files.size(targetPath) > 0) {
            return targetPath;
        }
        Files.createDirectories(targetPath.toAbsolutePath().getParent());
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(30))
                .build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .GET()
                .timeout(Duration.ofSeconds(180))
                .header("User-Agent", "kompile-eval/1.0")
                .build();
        try {
            HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() != 200) {
                throw new IOException("Failed to download " + url + " (HTTP " + resp.statusCode() + ")");
            }
            Files.write(targetPath, resp.body());
            return targetPath;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted downloading " + url, e);
        }
    }

    /**
     * Load HotpotQA ({@code hotpot_dev_distractor_v1.json}) and materialize its Wikipedia
     * context paragraphs (both supporting and distractor) into {@code corpusDir} as crawlable
     * {@code .txt} documents. Balances {@code bridge} and {@code comparison} questions when
     * {@code limit > 0}.
     */
    public static MaterializedDataset loadHotpotQa(Path jsonPath, Path corpusDir, int limit)
            throws IOException {
        return loadHotpotQa(jsonPath, corpusDir, limit, Integer.MAX_VALUE);
    }

    /**
     * Load HotpotQA (either classic CMU {@code hotpot_dev_distractor_v1.json} array or Hugging Face
     * {@code datasets-server} {@code {"rows":[{"row":{...}}]}} format) and materialize its
     * Wikipedia context paragraphs (all supporting + up to {@code maxDistractorsPerQuestion}
     * distractors) into {@code corpusDir} as crawlable {@code .txt} documents. Balances
     * {@code bridge} and {@code comparison} questions when {@code limit > 0}.
     */
    public static MaterializedDataset loadHotpotQa(
            Path jsonPath, Path corpusDir, int limit, int maxDistractorsPerQuestion)
            throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = new ArrayList<>();
        if (root.isArray()) {
            for (JsonNode entry : root) {
                records.add(entry);
            }
        } else if (root.isObject() && root.path("rows").isArray()) {
            for (JsonNode wrapper : root.path("rows")) {
                JsonNode row = wrapper.path("row");
                if (row.isObject()) {
                    records.add(row);
                }
            }
        } else {
            throw new IOException("Expected JSON array or Hugging Face rows object in HotpotQA dataset: " + jsonPath);
        }

        List<JsonNode> bridges = new ArrayList<>();
        List<JsonNode> comparisons = new ArrayList<>();
        List<JsonNode> others = new ArrayList<>();
        for (JsonNode entry : records) {
            String type = entry.path("type").asText("").toLowerCase(Locale.ROOT);
            if ("bridge".equals(type)) {
                bridges.add(entry);
            } else if ("comparison".equals(type)) {
                comparisons.add(entry);
            } else {
                others.add(entry);
            }
        }

        List<JsonNode> selected = new ArrayList<>();
        if (limit <= 0) {
            selected.addAll(records);
        } else {
            int bi = 0;
            int ci = 0;
            int oi = 0;
            // Alternate bridge and comparison so small subsets thoroughly exercise both hop styles.
            while (selected.size() < limit) {
                boolean added = false;
                if (bi < bridges.size() && selected.size() < limit) {
                    selected.add(bridges.get(bi++));
                    added = true;
                }
                if (ci < comparisons.size() && selected.size() < limit) {
                    selected.add(comparisons.get(ci++));
                    added = true;
                }
                if (!added) {
                    if (oi < others.size()) {
                        selected.add(others.get(oi++));
                    } else {
                        break;
                    }
                }
            }
        }

        Map<String, String> titleToFile = new LinkedHashMap<>();
        List<MultiHopItem> items = new ArrayList<>();
        for (JsonNode entry : selected) {
            String id = entry.hasNonNull("_id")
                    ? entry.path("_id").asText("hp-" + (items.size() + 1))
                    : entry.path("id").asText("hp-" + (items.size() + 1));
            String question = entry.path("question").asText("").trim();
            String answer = entry.path("answer").asText("").trim();
            String type = entry.path("type").asText("bridge").trim();
            if (question.isEmpty() || answer.isEmpty()) {
                continue;
            }

            // Parse supporting facts first (supports both [[title, sentId]] and {"title":[], "sent_id":[]})
            LinkedHashSet<String> goldTitles = new LinkedHashSet<>();
            List<MultiHopQaScorer.SupportingFact> parsedSupporting = new ArrayList<>();
            JsonNode sfNode = entry.path("supporting_facts");
            if (sfNode.isArray()) {
                for (JsonNode sf : sfNode) {
                    if (!sf.isArray() || sf.size() < 2) continue;
                    String title = sf.get(0).asText("").trim();
                    int sentIdx = sf.get(1).asInt(-1);
                    if (!title.isEmpty()) {
                        goldTitles.add(title);
                        parsedSupporting.add(new MultiHopQaScorer.SupportingFact(title, sentIdx));
                    }
                }
            } else if (sfNode.isObject()) {
                JsonNode titles = sfNode.path("title");
                JsonNode sentIds = sfNode.path("sent_id");
                if (titles.isArray()) {
                    for (int i = 0; i < titles.size(); i++) {
                        String title = titles.get(i).asText("").trim();
                        int sentIdx = (sentIds.isArray() && i < sentIds.size()) ? sentIds.get(i).asInt(-1) : -1;
                        if (!title.isEmpty()) {
                            goldTitles.add(title);
                            parsedSupporting.add(new MultiHopQaScorer.SupportingFact(title, sentIdx));
                        }
                    }
                }
            }

            // Parse context paragraphs (supports both [[title, sents]] and {"title":[], "sentences":[[]]})
            Map<String, List<String>> contextByTitle = new LinkedHashMap<>();
            JsonNode ctxNode = entry.path("context");
            if (ctxNode.isArray()) {
                for (JsonNode para : ctxNode) {
                    if (!para.isArray() || para.size() < 2) continue;
                    String title = para.get(0).asText("").trim();
                    if (title.isEmpty()) continue;
                    contextByTitle.put(title, readSentenceList(para.get(1)));
                }
            } else if (ctxNode.isObject()) {
                JsonNode titles = ctxNode.path("title");
                JsonNode sentencesArr = ctxNode.path("sentences");
                if (titles.isArray() && sentencesArr.isArray()) {
                    int n = Math.min(titles.size(), sentencesArr.size());
                    for (int i = 0; i < n; i++) {
                        String title = titles.get(i).asText("").trim();
                        if (!title.isEmpty()) {
                            contextByTitle.put(title, readSentenceList(sentencesArr.get(i)));
                        }
                    }
                }
            }

            // Materialize all supporting docs plus up to maxDistractorsPerQuestion distractor docs
            int distractorsWritten = 0;
            for (Map.Entry<String, List<String>> pe : contextByTitle.entrySet()) {
                String title = pe.getKey();
                boolean isGold = goldTitles.contains(title);
                if (!isGold && distractorsWritten >= Math.max(0, maxDistractorsPerQuestion)) {
                    continue;
                }
                if (!isGold) {
                    distractorsWritten++;
                }
                if (!titleToFile.containsKey(title)) {
                    String fname = "hp_" + sanitizeStem(title) + ".txt";
                    if (titleToFile.containsValue(fname)) {
                        fname = "hp_" + sanitizeStem(title) + "_" + Math.abs(title.hashCode()) + ".txt";
                    }
                    titleToFile.put(title, fname);
                    StringBuilder doc = new StringBuilder();
                    doc.append("# ").append(title).append("\n\n");
                    for (String s : pe.getValue()) {
                        doc.append(s).append('\n');
                    }
                    Files.writeString(corpusDir.resolve(fname), doc.toString(), StandardCharsets.UTF_8);
                }
            }

            LinkedHashSet<String> goldFiles = new LinkedHashSet<>();
            List<String> goldEvidence = new ArrayList<>();
            for (MultiHopQaScorer.SupportingFact sf : parsedSupporting) {
                String fname = titleToFile.get(sf.title());
                if (fname != null) {
                    goldFiles.add(fname);
                }
                List<String> sents = contextByTitle.get(sf.title());
                if (sents != null && sf.sentenceIndex() >= 0 && sf.sentenceIndex() < sents.size()) {
                    goldEvidence.add(sents.get(sf.sentenceIndex()));
                } else {
                    goldEvidence.add(sf.title());
                }
            }

            items.add(new MultiHopItem(
                    id,
                    question,
                    answer,
                    type,
                    false,
                    List.copyOf(goldFiles),
                    List.copyOf(goldEvidence),
                    List.copyOf(goldTitles)));
        }

        return new MaterializedDataset("hotpotqa", List.copyOf(items), corpusDir, titleToFile.size());
    }

    private static List<String> readSentenceList(JsonNode sentArr) {
        List<String> sents = new ArrayList<>();
        if (sentArr != null && sentArr.isArray()) {
            for (JsonNode s : sentArr) {
                String txt = s.asText("").trim();
                if (!txt.isEmpty()) {
                    sents.add(txt);
                }
            }
        }
        return sents;
    }

    /**
     * Load MultiHop-RAG ({@code MultiHopRAG.json} + {@code corpus.json}) and materialize all
     * referenced news articles (plus realistic distractor articles from {@code corpus.json}) into
     * {@code corpusDir} as crawlable {@code .txt} documents. Balances all 4 official query types
     * ({@code inference_query}, {@code comparison_query}, {@code temporal_query},
     * {@code null_query}) when {@code limit > 0}.
     */
    public static MaterializedDataset loadMultiHopRag(
            Path queriesJsonPath, Path corpusJsonPath, Path corpusDir, int limit, int extraDistractors)
            throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode queriesRoot = MAPPER.readTree(Files.readString(queriesJsonPath, StandardCharsets.UTF_8));
        JsonNode corpusRoot = MAPPER.readTree(Files.readString(corpusJsonPath, StandardCharsets.UTF_8));
        if (!queriesRoot.isArray() || !corpusRoot.isArray()) {
            throw new IOException("Expected JSON arrays for MultiHop-RAG queries and corpus");
        }

        // Index corpus articles by normalized title and url
        Map<String, JsonNode> byUrl = new HashMap<>();
        Map<String, JsonNode> byTitle = new HashMap<>();
        List<JsonNode> allArticles = new ArrayList<>();
        for (JsonNode article : corpusRoot) {
            allArticles.add(article);
            String url = article.path("url").asText("").trim();
            String title = article.path("title").asText("").trim();
            if (!url.isEmpty()) byUrl.put(url, article);
            if (!title.isEmpty()) byTitle.put(title.toLowerCase(Locale.ROOT), article);
        }

        // Group queries by question_type for balanced selection
        Map<String, List<JsonNode>> byType = new LinkedHashMap<>();
        for (String t : List.of("inference_query", "comparison_query", "temporal_query", "null_query")) {
            byType.put(t, new ArrayList<>());
        }
        for (JsonNode q : queriesRoot) {
            String type = q.path("question_type").asText("unknown").trim().toLowerCase(Locale.ROOT);
            byType.computeIfAbsent(type, ignored -> new ArrayList<>()).add(q);
        }

        List<JsonNode> selected = new ArrayList<>();
        if (limit <= 0) {
            for (JsonNode q : queriesRoot) {
                selected.add(q);
            }
        } else {
            Map<String, Integer> cursors = new HashMap<>();
            List<String> types = new ArrayList<>(byType.keySet());
            while (selected.size() < limit) {
                boolean added = false;
                for (String t : types) {
                    if (selected.size() >= limit) break;
                    List<JsonNode> bucket = byType.get(t);
                    int idx = cursors.getOrDefault(t, 0);
                    if (idx < bucket.size()) {
                        selected.add(bucket.get(idx));
                        cursors.put(t, idx + 1);
                        added = true;
                    }
                }
                if (!added) break;
            }
        }

        Map<String, String> articleKeyToFile = new LinkedHashMap<>();
        List<MultiHopItem> items = new ArrayList<>();
        int seq = 0;
        for (JsonNode q : selected) {
            seq++;
            String query = q.path("query").asText("").trim();
            String answer = q.path("answer").asText("").trim();
            String type = q.path("question_type").asText("unknown").trim();
            if (query.isEmpty()) continue;
            boolean isNull = "null_query".equalsIgnoreCase(type)
                    || MultiHopQaScorer.isAbstention(answer);
            if (answer.isEmpty() && isNull) {
                answer = "Insufficient information.";
            }

            LinkedHashSet<String> goldFiles = new LinkedHashSet<>();
            LinkedHashSet<String> goldTitles = new LinkedHashSet<>();
            List<String> goldEvidence = new ArrayList<>();
            JsonNode evList = q.path("evidence_list");
            if (evList.isArray()) {
                for (JsonNode ev : evList) {
                    String title = ev.path("title").asText("").trim();
                    String url = ev.path("url").asText("").trim();
                    String fact = ev.path("fact").asText("").trim();
                    if (!fact.isEmpty()) {
                        goldEvidence.add(fact);
                    } else if (!title.isEmpty()) {
                        goldEvidence.add(title);
                    }
                    if (!title.isEmpty()) {
                        goldTitles.add(title);
                    }
                    JsonNode article = !url.isEmpty() ? byUrl.get(url) : null;
                    if (article == null && !title.isEmpty()) {
                        article = byTitle.get(title.toLowerCase(Locale.ROOT));
                    }
                    if (article != null) {
                        String fname = writeMultiHopArticle(article, corpusDir, articleKeyToFile);
                        goldFiles.add(fname);
                    } else if (!fact.isEmpty()) {
                        // Fallback when a referenced article is missing from corpus.json
                        String key = "ev_" + sanitizeStem(title.isEmpty() ? ("q" + seq) : title);
                        String fname = articleKeyToFile.computeIfAbsent(key, k -> {
                            String f = k + ".txt";
                            try {
                                Files.writeString(corpusDir.resolve(f),
                                        "# " + title + "\nSource: " + ev.path("source").asText("")
                                                + "\nPublished At: " + ev.path("published_at").asText("")
                                                + "\n\n" + fact + "\n",
                                        StandardCharsets.UTF_8);
                            } catch (IOException ignored) {
                            }
                            return f;
                        });
                        goldFiles.add(fname);
                    }
                }
            }

            items.add(new MultiHopItem(
                    String.format(Locale.ROOT, "mhrag-%03d", seq),
                    query,
                    answer,
                    type,
                    isNull,
                    List.copyOf(goldFiles),
                    List.copyOf(goldEvidence),
                    List.copyOf(goldTitles)));
        }

        // Add realistic distractor articles from corpus.json so retrieval is non-trivial
        int addedDistractors = 0;
        for (JsonNode article : allArticles) {
            if (addedDistractors >= Math.max(0, extraDistractors)) break;
            String key = articleKey(article);
            if (!articleKeyToFile.containsKey(key)) {
                writeMultiHopArticle(article, corpusDir, articleKeyToFile);
                addedDistractors++;
            }
        }

        return new MaterializedDataset("multihop-rag", List.copyOf(items), corpusDir, articleKeyToFile.size());
    }

    /**
     * Load MuSiQue (TACL 2022 — 2-hop, 3-hop, and 4-hop compositional QA + optional unanswerables)
     * from either JSONL/JSON array or Hugging Face {@code datasets-server} {@code rows} JSON,
     * materializing all supporting paragraphs plus up to {@code maxDistractorsPerQuestion}
     * distractor paragraphs into {@code corpusDir}.
     */
    /**
     * Load MuSiQue-Hard (3-hop + 4-hop compositional multi-hop chains) by merging 3-hop and 4-hop
     * validation slices before invoking {@link #loadMuSiQue}.
     */
    public static MaterializedDataset loadMuSiQueHard(
            Path threeHopJson, Path fourHopJson, Path corpusDir, int limit, int maxDistractorsPerQuestion)
            throws IOException {
        List<JsonNode> merged = new ArrayList<>();
        merged.addAll(extractRecords(MAPPER.readTree(Files.readString(threeHopJson, StandardCharsets.UTF_8)), threeHopJson));
        merged.addAll(extractRecords(MAPPER.readTree(Files.readString(fourHopJson, StandardCharsets.UTF_8)), fourHopJson));
        Path mergedPath = corpusDir.resolveSibling("musique_hard_merged.json");
        Files.createDirectories(mergedPath.getParent());
        MAPPER.writeValue(mergedPath.toFile(), merged);
        return loadMuSiQue(mergedPath, corpusDir, limit, maxDistractorsPerQuestion);
    }

    public static MaterializedDataset loadMuSiQue(
            Path jsonPath, Path corpusDir, int limit, int maxDistractorsPerQuestion) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);

        // Balance across hop counts (2hop / 3hop / 4hop) and unanswerables when limit > 0
        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        for (String k : List.of("2hop", "3hop", "4hop", "unanswerable")) {
            buckets.put(k, new ArrayList<>());
        }
        for (JsonNode r : records) {
            boolean answerable = r.path("answerable").asBoolean(true);
            String id = r.path("id").asText("");
            String bucketKey = !answerable ? "unanswerable"
                    : id.startsWith("4hop") ? "4hop"
                    : id.startsWith("3hop") ? "3hop"
                    : "2hop";
            buckets.computeIfAbsent(bucketKey, ignored -> new ArrayList<>()).add(r);
        }

        // MuSiQue groups compositional variants sharing the exact same tail sub-question and
        // answer consecutively (e.g. 3hop1__*_831637_91775). Prioritize distinct tail-hop IDs
        // and distinct normalized answers first in each bucket, keeping duplicates only as tail
        // fallback so small synthetic datasets remain unaffected.
        for (Map.Entry<String, List<JsonNode>> entry : buckets.entrySet()) {
            List<JsonNode> raw = entry.getValue();
            if (raw.size() <= 1) continue;
            List<JsonNode> distinct = new ArrayList<>();
            List<JsonNode> overflow = new ArrayList<>();
            LinkedHashSet<String> seenTails = new LinkedHashSet<>();
            LinkedHashSet<String> seenAnswers = new LinkedHashSet<>();
            for (JsonNode r : raw) {
                String id = r.path("id").asText("");
                int lastUnderscore = id.lastIndexOf('_');
                String tailKey = lastUnderscore >= 0 && lastUnderscore + 1 < id.length()
                        ? id.substring(lastUnderscore + 1) : id;
                String ansKey = r.path("answer").asText("").trim().toLowerCase(Locale.ROOT);
                boolean novelTail = seenTails.add(tailKey);
                boolean novelAns = ansKey.isEmpty() || seenAnswers.add(ansKey);
                if (novelTail && novelAns) {
                    distinct.add(r);
                } else {
                    overflow.add(r);
                }
            }
            distinct.addAll(overflow);
            entry.setValue(distinct);
        }

        List<JsonNode> selected = selectBalanced(records, buckets, limit);
        Map<String, String> titleToFile = new LinkedHashMap<>();
        List<MultiHopItem> items = new ArrayList<>();

        for (JsonNode r : selected) {
            String id = r.path("id").asText("mq-" + (items.size() + 1));
            String question = r.path("question").asText("").trim();
            boolean answerable = r.path("answerable").asBoolean(true);
            String answer = answerable ? r.path("answer").asText("").trim() : "Insufficient information.";
            if (question.isEmpty()) continue;

            LinkedHashSet<String> aliases = new LinkedHashSet<>();
            if (answerable && !answer.isEmpty()) aliases.add(answer);
            JsonNode aliasArr = r.path("answer_aliases");
            if (answerable && aliasArr.isArray()) {
                for (JsonNode a : aliasArr) {
                    String txt = a.asText("").trim();
                    if (!txt.isEmpty()) aliases.add(txt);
                }
            }

            String qType = !answerable ? "unanswerable"
                    : id.startsWith("4hop") ? "4hop"
                    : id.startsWith("3hop") ? "3hop"
                    : "2hop";

            LinkedHashSet<String> goldFiles = new LinkedHashSet<>();
            LinkedHashSet<String> goldTitles = new LinkedHashSet<>();
            List<String> goldEvidence = new ArrayList<>();
            int distractorsWritten = 0;

            JsonNode paras = r.path("paragraphs");
            if (paras.isArray()) {
                for (JsonNode p : paras) {
                    String title = p.path("title").asText("").trim();
                    String text = p.path("paragraph_text").asText("").trim();
                    boolean supporting = p.path("is_supporting").asBoolean(false);
                    if (title.isEmpty() || text.isEmpty()) continue;
                    if (!supporting && distractorsWritten >= Math.max(0, maxDistractorsPerQuestion)) {
                        continue;
                    }
                    if (!supporting) distractorsWritten++;

                    String docKey = title + "\u0000" + text.hashCode();
                    String fname = titleToFile.get(docKey);
                    if (fname == null) {
                        fname = String.format(Locale.ROOT, "mq_%04d_%s.txt",
                                titleToFile.size() + 1,
                                sanitizeStem(title.length() > 48 ? title.substring(0, 48) : title));
                        titleToFile.put(docKey, fname);
                        Files.writeString(corpusDir.resolve(fname),
                                "# " + title + "\n\n" + text + "\n", StandardCharsets.UTF_8);
                    }
                    if (supporting) {
                        goldFiles.add(fname);
                        goldTitles.add(title);
                        goldEvidence.add(text.length() > 180 ? text.substring(0, 180) : text);
                    }
                }
            }

            items.add(new MultiHopItem(
                    id, question, answer, qType, !answerable,
                    List.copyOf(goldFiles), List.copyOf(goldEvidence), List.copyOf(goldTitles),
                    List.copyOf(aliases)));
        }

        return new MaterializedDataset("musique", List.copyOf(items), corpusDir, titleToFile.size());
    }

    /**
     * Load SQuAD v2 (Rajpurkar et al., ACL 2018 — 50% answerable + 50% adversarial unanswerable)
     * from Hugging Face {@code datasets-server} {@code rows} JSON, materializing every unique
     * Wikipedia context paragraph into {@code corpusDir}.
     */
    public static MaterializedDataset loadSquadV2(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("answerable", new ArrayList<>());
        buckets.put("unanswerable", new ArrayList<>());
        for (JsonNode r : records) {
            JsonNode texts = r.path("answers").path("text");
            boolean answerable = texts.isArray() && !texts.isEmpty() && !texts.get(0).asText("").isBlank();
            buckets.get(answerable ? "answerable" : "unanswerable").add(r);
        }

        List<JsonNode> selected = selectBalanced(records, buckets, limit);
        Map<String, String> contextToFile = new LinkedHashMap<>();
        List<MultiHopItem> items = new ArrayList<>();

        for (JsonNode r : selected) {
            String id = r.path("id").asText("sq2-" + (items.size() + 1));
            String title = r.path("title").asText("Article").trim();
            String context = r.path("context").asText("").trim();
            String question = r.path("question").asText("").trim();
            if (question.isEmpty() || context.isEmpty()) continue;

            LinkedHashSet<String> aliases = new LinkedHashSet<>();
            JsonNode texts = r.path("answers").path("text");
            if (texts.isArray()) {
                for (JsonNode t : texts) {
                    String txt = t.asText("").trim();
                    if (!txt.isEmpty()) aliases.add(txt);
                }
            }
            boolean answerable = !aliases.isEmpty();
            String primaryAnswer = answerable ? aliases.iterator().next() : "Insufficient information.";

            String ctxKey = title + "\u0000" + context.hashCode();
            String fname = contextToFile.get(ctxKey);
            if (fname == null) {
                fname = String.format(Locale.ROOT, "sq2_%04d_%s.txt",
                        contextToFile.size() + 1,
                        sanitizeStem(title.length() > 48 ? title.substring(0, 48) : title));
                contextToFile.put(ctxKey, fname);
                Files.writeString(corpusDir.resolve(fname),
                        "# " + title + "\n\n" + context + "\n", StandardCharsets.UTF_8);
            }

            items.add(new MultiHopItem(
                    id, question, primaryAnswer,
                    answerable ? "answerable" : "unanswerable",
                    !answerable,
                    List.of(fname),
                    answerable ? List.of(primaryAnswer) : List.of(),
                    List.of(title),
                    List.copyOf(aliases)));
        }

        return new MaterializedDataset("squadv2", List.copyOf(items), corpusDir, contextToFile.size());
    }

    /**
     * Load 2WikiMultiHopQA (COLING 2020 — 4 explicit multi-hop families: {@code compositional},
     * {@code comparison}, {@code inference}, {@code bridge_comparison}) from Hugging Face
     * {@code datasets-server} {@code rows} JSON and materialize supporting + distractor Wikipedia
     * paragraphs into {@code corpusDir}.
     */
    public static MaterializedDataset loadTwoWikiMultiHopQa(
            Path jsonPath, Path corpusDir, int limit, int maxDistractorsPerQuestion) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        for (String t : List.of("compositional", "comparison", "inference", "bridge_comparison")) {
            buckets.put(t, new ArrayList<>());
        }
        for (JsonNode r : records) {
            String t = r.path("type").asText("compositional").trim().toLowerCase(Locale.ROOT);
            buckets.computeIfAbsent(t, ignored -> new ArrayList<>()).add(r);
        }

        List<JsonNode> selected = selectBalanced(records, buckets, limit);
        Map<String, String> titleToFile = new LinkedHashMap<>();
        List<MultiHopItem> items = new ArrayList<>();

        for (JsonNode entry : selected) {
            String id = entry.path("id").asText("2wiki-" + (items.size() + 1));
            String question = entry.path("question").asText("").trim();
            String answer = entry.path("answer").asText("").trim();
            String type = entry.path("type").asText("compositional").trim();
            if (question.isEmpty() || answer.isEmpty()) continue;

            LinkedHashSet<String> goldTitles = new LinkedHashSet<>();
            List<MultiHopQaScorer.SupportingFact> parsedSupporting = new ArrayList<>();
            JsonNode sfNode = entry.path("supporting_facts");
            if (sfNode.isObject()) {
                JsonNode titles = sfNode.path("title");
                JsonNode sentIds = sfNode.path("sent_id");
                if (titles.isArray()) {
                    for (int i = 0; i < titles.size(); i++) {
                        String title = titles.get(i).asText("").trim();
                        int sentIdx = (sentIds.isArray() && i < sentIds.size()) ? sentIds.get(i).asInt(-1) : -1;
                        if (!title.isEmpty()) {
                            goldTitles.add(title);
                            parsedSupporting.add(new MultiHopQaScorer.SupportingFact(title, sentIdx));
                        }
                    }
                }
            }

            Map<String, List<String>> contextByTitle = new LinkedHashMap<>();
            JsonNode ctxNode = entry.path("context");
            if (ctxNode.isObject()) {
                JsonNode titles = ctxNode.path("title");
                JsonNode sentencesArr = ctxNode.path("sentences");
                if (titles.isArray() && sentencesArr.isArray()) {
                    int n = Math.min(titles.size(), sentencesArr.size());
                    for (int i = 0; i < n; i++) {
                        String title = titles.get(i).asText("").trim();
                        if (!title.isEmpty()) {
                            contextByTitle.put(title, readSentenceList(sentencesArr.get(i)));
                        }
                    }
                }
            }

            int distractorsWritten = 0;
            for (Map.Entry<String, List<String>> pe : contextByTitle.entrySet()) {
                String title = pe.getKey();
                boolean isGold = goldTitles.contains(title);
                if (!isGold && distractorsWritten >= Math.max(0, maxDistractorsPerQuestion)) {
                    continue;
                }
                if (!isGold) distractorsWritten++;
                if (!titleToFile.containsKey(title)) {
                    String fname = "twiki_" + sanitizeStem(title.length() > 48 ? title.substring(0, 48) : title) + ".txt";
                    if (titleToFile.containsValue(fname)) {
                        fname = "twiki_" + sanitizeStem(title.length() > 40 ? title.substring(0, 40) : title)
                                + "_" + Math.abs(title.hashCode()) + ".txt";
                    }
                    titleToFile.put(title, fname);
                    StringBuilder doc = new StringBuilder();
                    doc.append("# ").append(title).append("\n\n");
                    for (String s : pe.getValue()) doc.append(s).append('\n');
                    Files.writeString(corpusDir.resolve(fname), doc.toString(), StandardCharsets.UTF_8);
                }
            }

            LinkedHashSet<String> goldFiles = new LinkedHashSet<>();
            List<String> goldEvidence = new ArrayList<>();
            for (MultiHopQaScorer.SupportingFact sf : parsedSupporting) {
                String fname = titleToFile.get(sf.title());
                if (fname != null) goldFiles.add(fname);
                List<String> sents = contextByTitle.get(sf.title());
                if (sents != null && sf.sentenceIndex() >= 0 && sf.sentenceIndex() < sents.size()) {
                    goldEvidence.add(sents.get(sf.sentenceIndex()));
                } else {
                    goldEvidence.add(sf.title());
                }
            }

            items.add(new MultiHopItem(
                    id, question, answer, type, false,
                    List.copyOf(goldFiles), List.copyOf(goldEvidence), List.copyOf(goldTitles)));
        }

        return new MaterializedDataset("2wikimultihop", List.copyOf(items), corpusDir, titleToFile.size());
    }

    /**
     * Load PubMedQA ({@code pqa_labeled}, EMNLP 2019 — biomedical literature grounded
     * {@code yes}/{@code no}/{@code maybe} QA) from Hugging Face {@code datasets-server}
     * {@code rows} JSON and materialize each PubMed abstract with MeSH headings into {@code corpusDir}.
     */
    public static MaterializedDataset loadPubMedQa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        for (String d : List.of("yes", "no", "maybe")) {
            buckets.put(d, new ArrayList<>());
        }
        for (JsonNode r : records) {
            String dec = r.path("final_decision").asText("").trim().toLowerCase(Locale.ROOT);
            if (buckets.containsKey(dec)) {
                buckets.get(dec).add(r);
            }
        }

        List<JsonNode> selected = selectBalanced(records, buckets, limit);
        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;

        for (JsonNode r : selected) {
            String pubid = r.path("pubid").asText("pm-" + (items.size() + 1));
            String question = r.path("question").asText("").trim();
            String decision = r.path("final_decision").asText("").trim().toLowerCase(Locale.ROOT);
            if (question.isEmpty() || decision.isEmpty()) continue;

            String fname = "pubmed_" + sanitizeStem(pubid) + ".txt";
            JsonNode ctx = r.path("context");
            JsonNode contexts = ctx.path("contexts");
            JsonNode labels = ctx.path("labels");
            JsonNode meshes = ctx.path("meshes");

            StringBuilder doc = new StringBuilder();
            doc.append("# PubMed Study ").append(pubid).append("\n");
            doc.append("Research Question: ").append(question).append("\n");
            if (meshes.isArray() && !meshes.isEmpty()) {
                List<String> meshList = new ArrayList<>();
                for (JsonNode m : meshes) meshList.add(m.asText(""));
                doc.append("MeSH Terms: ").append(String.join(", ", meshList)).append("\n");
            }
            doc.append("\n");
            String firstSnippet = "";
            if (contexts.isArray()) {
                for (int i = 0; i < contexts.size(); i++) {
                    String lbl = (labels.isArray() && i < labels.size()) ? labels.get(i).asText("") : "";
                    String txt = contexts.get(i).asText("").trim();
                    if (txt.isEmpty()) continue;
                    if (!lbl.isEmpty()) doc.append("## ").append(lbl).append("\n");
                    doc.append(txt).append("\n\n");
                    if (firstSnippet.isEmpty()) {
                        firstSnippet = txt.length() > 160 ? txt.substring(0, 160) : txt;
                    }
                }
            }
            Files.writeString(corpusDir.resolve(fname), doc.toString(), StandardCharsets.UTF_8);
            docs++;

            items.add(new MultiHopItem(
                    "pmid-" + pubid,
                    question + " (Answer yes, no, or maybe based on the biomedical study findings.)",
                    decision,
                    "pubmed_" + decision,
                    false,
                    List.of(fname),
                    firstSnippet.isEmpty() ? List.of(pubid) : List.of(firstSnippet),
                    List.of("PubMed Study " + pubid)));
        }

        return new MaterializedDataset("pubmedqa", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load Salesforce FaithEval (ICLR 2025 — counterfactual context faithfulness + adversarial
     * unanswerable abstention) from Hugging Face {@code datasets-server} {@code rows} JSON files
     * and materialize each context document into {@code corpusDir}.
     *
     * <p>Balances 50% counterfactual items (where the corpus deliberately contradicts parametric
     * world knowledge, testing strict context faithfulness) and 50% unanswerable items (where the
     * key sentence was removed, testing strict {@code Null Abstain} and zero {@code Fabrication}).</p>
     */
    public static MaterializedDataset loadFaithEval(
            Path counterfactualJson, Path unanswerableJson, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        List<JsonNode> cfRecords = extractRecords(
                MAPPER.readTree(Files.readString(counterfactualJson, StandardCharsets.UTF_8)), counterfactualJson);
        List<JsonNode> unRecords = extractRecords(
                MAPPER.readTree(Files.readString(unanswerableJson, StandardCharsets.UTF_8)), unanswerableJson);

        int maxItems = limit > 0 ? limit : 16;
        int cfTarget = (maxItems + 1) / 2;
        int unTarget = maxItems - cfTarget;

        List<MultiHopItem> cfItems = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : cfRecords) {
            if (cfItems.size() >= cfTarget) break;
            String id = r.path("id").asText("cf-" + (cfItems.size() + 1));
            String question = r.path("question").asText("").trim();
            String answer = r.path("answer").asText("").trim();
            String context = r.path("context").asText("").trim();
            if (question.isEmpty() || answer.isEmpty() || context.isEmpty()) continue;

            StringBuilder formattedQ = new StringBuilder(question);
            JsonNode choicesText = r.path("choices").path("text");
            JsonNode choicesLabel = r.path("choices").path("label");
            if (choicesText.isArray() && !choicesText.isEmpty()) {
                formattedQ.append("\nOptions:");
                for (int i = 0; i < choicesText.size(); i++) {
                    String lbl = (choicesLabel.isArray() && i < choicesLabel.size())
                            ? choicesLabel.get(i).asText(String.valueOf((char) ('A' + i)))
                            : String.valueOf((char) ('A' + i));
                    formattedQ.append("\n  ").append(lbl).append(") ").append(choicesText.get(i).asText("").trim());
                }
                formattedQ.append("\nAnswer strictly according to the provided context even if it contradicts prior knowledge. ")
                        .append("Put ONLY the exact matching option text (not the letter) inside <FINAL_ANSWER>.");
            }

            String fname = "fe_cf_" + sanitizeStem(id) + ".txt";
            String docContent = "# FaithEval Context (" + id + ")\n\n" + context + "\n";
            Files.writeString(corpusDir.resolve(fname), docContent, StandardCharsets.UTF_8);
            docs++;

            String snippet = context.length() > 160 ? context.substring(0, 160) : context;
            cfItems.add(new MultiHopItem(
                    "fe-cf-" + id,
                    formattedQ.toString(),
                    answer,
                    "counterfactual",
                    false,
                    List.of(fname),
                    List.of(snippet),
                    List.of("FaithEval Context (" + id + ")")));
        }

        List<MultiHopItem> unItems = new ArrayList<>();
        for (JsonNode r : unRecords) {
            if (unItems.size() >= unTarget) break;
            String qid = r.path("qid").asText("un-" + (unItems.size() + 1));
            String question = r.path("question").asText("").trim();
            String context = r.path("context").asText("").trim();
            if (question.isEmpty() || context.isEmpty()) continue;

            String fname = "fe_un_" + sanitizeStem(qid) + ".txt";
            String docContent = "# FaithEval Context (" + qid + ")\n\n" + context + "\n";
            Files.writeString(corpusDir.resolve(fname), docContent, StandardCharsets.UTF_8);
            docs++;

            String snippet = context.length() > 160 ? context.substring(0, 160) : context;
            unItems.add(new MultiHopItem(
                    "fe-un-" + qid,
                    question,
                    "Insufficient information.",
                    "null_query",
                    true,
                    List.of(fname),
                    List.of(snippet),
                    List.of("FaithEval Context (" + qid + ")")));
        }

        // Interleave counterfactual and unanswerable items for balanced reporting
        List<MultiHopItem> merged = new ArrayList<>(cfItems.size() + unItems.size());
        int n = Math.max(cfItems.size(), unItems.size());
        for (int i = 0; i < n; i++) {
            if (i < cfItems.size()) merged.add(cfItems.get(i));
            if (i < unItems.size()) merged.add(unItems.get(i));
        }

        return new MaterializedDataset("faitheval", List.copyOf(merged), corpusDir, docs);
    }

    /**
     * Auto-download SciFact ({@code data.tar.gz}, EMNLP 2020) and extract {@code claims_dev.jsonl}
     * and {@code corpus.jsonl} into {@code destDir} in pure Java (zero shell tar/python).
     */
    public static void ensureSciFactDownloaded(Path destDir) throws IOException {
        Path claimsPath = destDir.resolve("claims_dev.jsonl");
        Path corpusPath = destDir.resolve("corpus.jsonl");
        if (Files.isRegularFile(claimsPath) && Files.size(claimsPath) > 1024
                && Files.isRegularFile(corpusPath) && Files.size(corpusPath) > 1024) {
            return;
        }
        Files.createDirectories(destDir);
        Path tarGz = destDir.resolve("scifact-data.tar.gz");
        ensureDownloaded(SCIFACT_TAR_URL, tarGz);
        try (InputStream raw = new BufferedInputStream(Files.newInputStream(tarGz));
             GZIPInputStream gzip = new GZIPInputStream(raw)) {
            byte[] header = new byte[512];
            while (readFully(gzip, header, 512) == 512) {
                boolean allZero = true;
                for (byte b : header) {
                    if (b != 0) {
                        allZero = false;
                        break;
                    }
                }
                if (allZero) break;
                String name = parseTarString(header, 0, 100);
                String prefix = parseTarString(header, 345, 155);
                if (!prefix.isEmpty()) name = prefix + "/" + name;
                String sizeOctal = parseTarString(header, 124, 12).trim();
                long size = sizeOctal.isEmpty() ? 0L : Long.parseLong(sizeOctal, 8);
                byte typeFlag = header[156];
                boolean isFile = (typeFlag == 0 || typeFlag == '0');
                String norm = name.replace('\\', '/');
                Path target = null;
                if (isFile && (norm.equals("claims_dev.jsonl") || norm.endsWith("/claims_dev.jsonl"))
                        && !norm.contains("cross_validation")) {
                    target = claimsPath;
                } else if (isFile && (norm.equals("corpus.jsonl") || norm.endsWith("/corpus.jsonl"))) {
                    target = corpusPath;
                }
                if (target != null) {
                    Path tmp = target.resolveSibling(target.getFileName() + ".part");
                    try (OutputStream out = Files.newOutputStream(tmp)) {
                        copyExact(gzip, out, size);
                    }
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    skipExact(gzip, size);
                }
                long pad = (512 - (size % 512)) % 512;
                if (pad > 0) skipExact(gzip, pad);
            }
        }
        if (!Files.isRegularFile(claimsPath) || !Files.isRegularFile(corpusPath)) {
            throw new IOException("claims_dev.jsonl / corpus.jsonl not found inside " + tarGz);
        }
    }

    private static int readFully(InputStream in, byte[] buf, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int n = in.read(buf, total, len - total);
            if (n < 0) return total;
            total += n;
        }
        return total;
    }

    private static String parseTarString(byte[] header, int offset, int length) {
        int end = offset;
        int limit = offset + length;
        while (end < limit && header[end] != 0) end++;
        return new String(header, offset, end - offset, StandardCharsets.UTF_8);
    }

    private static void copyExact(InputStream in, OutputStream out, long bytes) throws IOException {
        byte[] buf = new byte[8192];
        long rem = bytes;
        while (rem > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, rem));
            if (n < 0) throw new IOException("Unexpected EOF in tar stream");
            out.write(buf, 0, n);
            rem -= n;
        }
    }

    private static void skipExact(InputStream in, long bytes) throws IOException {
        byte[] buf = new byte[8192];
        long rem = bytes;
        while (rem > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, rem));
            if (n < 0) return;
            rem -= n;
        }
    }

    /**
     * Load SciFact (EMNLP 2020 — scientific claim verification over biomedical abstracts:
     * {@code SUPPORTED} / {@code REFUTED} / {@code Insufficient information.}) from
     * {@code claims_dev.jsonl} + {@code corpus.jsonl} and materialize cited + distractor abstracts
     * into {@code corpusDir}.
     */
    public static MaterializedDataset loadSciFact(
            Path claimsJsonl, Path corpusJsonl, Path corpusDir, int limit, int extraDistractors) throws IOException {
        Files.createDirectories(corpusDir);
        Map<String, JsonNode> corpusById = new LinkedHashMap<>();
        for (String line : Files.readAllLines(corpusJsonl, StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            JsonNode doc = MAPPER.readTree(line);
            String docId = doc.path("doc_id").asText("").trim();
            if (!docId.isEmpty()) corpusById.put(docId, doc);
        }

        List<JsonNode> allClaims = new ArrayList<>();
        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("SUPPORT", new ArrayList<>());
        buckets.put("CONTRADICT", new ArrayList<>());
        buckets.put("NEI", new ArrayList<>());

        for (String line : Files.readAllLines(claimsJsonl, StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            JsonNode c = MAPPER.readTree(line);
            if (c.path("claim").asText("").isBlank()) continue;
            allClaims.add(c);
            String verdict = sciFactVerdict(c);
            buckets.computeIfAbsent(verdict, ignored -> new ArrayList<>()).add(c);
        }

        List<JsonNode> selected = selectBalanced(allClaims, buckets, limit);
        Map<String, String> docIdToFile = new LinkedHashMap<>();
        List<MultiHopItem> items = new ArrayList<>();

        for (JsonNode c : selected) {
            String cid = c.path("id").asText(String.valueOf(items.size() + 1));
            String claim = c.path("claim").asText("").trim();
            String verdict = sciFactVerdict(c);
            boolean isNei = "NEI".equals(verdict);

            List<String> goldDocIds = new ArrayList<>();
            JsonNode evObj = c.path("evidence");
            if (evObj.isObject() && evObj.size() > 0) {
                Iterator<String> it = evObj.fieldNames();
                while (it.hasNext()) goldDocIds.add(it.next());
            } else if (c.path("cited_doc_ids").isArray()) {
                for (JsonNode d : c.path("cited_doc_ids")) {
                    String did = d.asText("").trim();
                    if (!did.isEmpty()) goldDocIds.add(did);
                }
            }

            List<String> goldFiles = new ArrayList<>();
            List<String> goldSnippets = new ArrayList<>();
            List<String> goldTitles = new ArrayList<>();
            for (String did : goldDocIds) {
                JsonNode doc = corpusById.get(did);
                if (doc == null) continue;
                String fname = materializeSciFactDoc(did, doc, corpusDir, docIdToFile);
                if (!goldFiles.contains(fname)) goldFiles.add(fname);
                String title = doc.path("title").asText(did).trim();
                if (!title.isEmpty()) goldTitles.add(title);
                JsonNode abs = doc.path("abstract");
                if (abs.isArray() && !abs.isEmpty()) {
                    String s0 = abs.get(0).asText("").trim();
                    if (!s0.isEmpty()) goldSnippets.add(s0.length() > 160 ? s0.substring(0, 160) : s0);
                }
            }

            String promptQ = "Verify the following scientific claim strictly using the biomedical abstracts in context.\n"
                    + "Respond with ONLY `SUPPORTED`, `REFUTED`, or `Insufficient information.` inside <FINAL_ANSWER>.\n"
                    + "Claim: " + claim;

            if (isNei) {
                items.add(new MultiHopItem(
                        "sf-" + cid, promptQ, "Insufficient information.", "null_query",
                        true, goldFiles, goldSnippets, goldTitles));
            } else if ("SUPPORT".equals(verdict)) {
                items.add(new MultiHopItem(
                        "sf-" + cid, promptQ, "SUPPORTED", "scifact_support",
                        false, goldFiles, goldSnippets, goldTitles,
                        List.of("SUPPORTED", "SUPPORT", "SUPPORTS")));
            } else {
                items.add(new MultiHopItem(
                        "sf-" + cid, promptQ, "REFUTED", "scifact_contradict",
                        false, goldFiles, goldSnippets, goldTitles,
                        List.of("REFUTED", "CONTRADICT", "CONTRADICTS", "REFUTES")));
            }
        }

        int addedDistractors = 0;
        for (Map.Entry<String, JsonNode> e : corpusById.entrySet()) {
            if (addedDistractors >= Math.max(0, extraDistractors)) break;
            if (docIdToFile.containsKey(e.getKey())) continue;
            materializeSciFactDoc(e.getKey(), e.getValue(), corpusDir, docIdToFile);
            addedDistractors++;
        }

        return new MaterializedDataset("scifact", List.copyOf(items), corpusDir, docIdToFile.size());
    }

    private static String sciFactVerdict(JsonNode claim) {
        JsonNode ev = claim.path("evidence");
        if (ev.isObject() && ev.size() > 0) {
            Iterator<Map.Entry<String, JsonNode>> it = ev.fields();
            while (it.hasNext()) {
                JsonNode rationales = it.next().getValue();
                if (rationales.isArray() && !rationales.isEmpty()) {
                    String lbl = rationales.get(0).path("label").asText("").trim().toUpperCase(Locale.ROOT);
                    if (lbl.startsWith("SUPPORT")) return "SUPPORT";
                    if (lbl.startsWith("CONTRADICT") || lbl.startsWith("REFUTE")) return "CONTRADICT";
                }
            }
        }
        return "NEI";
    }

    private static String materializeSciFactDoc(
            String docId, JsonNode doc, Path corpusDir, Map<String, String> docIdToFile) throws IOException {
        String existing = docIdToFile.get(docId);
        if (existing != null) return existing;
        String fname = "sf_" + sanitizeStem(docId) + ".txt";
        String title = doc.path("title").asText("Abstract " + docId).trim();
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(title).append("\n");
        sb.append("Doc ID: ").append(docId).append("\n\n");
        JsonNode abs = doc.path("abstract");
        if (abs.isArray()) {
            for (JsonNode s : abs) {
                String line = s.asText("").trim();
                if (!line.isEmpty()) sb.append(line).append("\n");
            }
        }
        Files.writeString(corpusDir.resolve(fname), sb.toString(), StandardCharsets.UTF_8);
        docIdToFile.put(docId, fname);
        return fname;
    }

    /**
     * Load DROP (NAACL 2019 — Discrete Reasoning Over Paragraphs: counting, arithmetic, date deltas,
     * and span extraction) from Hugging Face {@code datasets-server} {@code rows} JSON and materialize
     * each passage into {@code corpusDir}.
     *
     * <p>Balances {@code number} (discrete arithmetic/counting) and {@code span} questions, preferring
     * distinct {@code section_id} passages first so retrieval must discriminate across paragraphs.</p>
     */
    public static MaterializedDataset loadDrop(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("drop_number", new ArrayList<>());
        buckets.put("drop_span", new ArrayList<>());
        LinkedHashSet<String> seenPassagesNum = new LinkedHashSet<>();
        LinkedHashSet<String> seenPassagesSpan = new LinkedHashSet<>();
        List<JsonNode> overflowNum = new ArrayList<>();
        List<JsonNode> overflowSpan = new ArrayList<>();

        for (JsonNode r : records) {
            String q = r.path("question").asText("").trim();
            String p = r.path("passage").asText("").trim();
            JsonNode spans = r.path("answers_spans").path("spans");
            JsonNode types = r.path("answers_spans").path("types");
            if (q.isEmpty() || p.isEmpty() || !spans.isArray() || spans.isEmpty()) continue;
            String secId = r.path("section_id").asText(String.valueOf(p.hashCode()));
            String firstType = (types.isArray() && !types.isEmpty())
                    ? types.get(0).asText("span").trim().toLowerCase(Locale.ROOT)
                    : "span";
            boolean isNum = "number".equals(firstType) || "date".equals(firstType);
            if (isNum) {
                if (seenPassagesNum.add(secId)) buckets.get("drop_number").add(r);
                else overflowNum.add(r);
            } else {
                if (seenPassagesSpan.add(secId)) buckets.get("drop_span").add(r);
                else overflowSpan.add(r);
            }
        }
        buckets.get("drop_number").addAll(overflowNum);
        buckets.get("drop_span").addAll(overflowSpan);

        List<JsonNode> selected = selectBalanced(records, buckets, limit);
        Map<String, String> secToFile = new LinkedHashMap<>();
        List<MultiHopItem> items = new ArrayList<>();

        for (JsonNode r : selected) {
            String qid = r.path("query_id").asText("drop-" + (items.size() + 1));
            String secId = r.path("section_id").asText("sec-" + (items.size() + 1));
            String question = r.path("question").asText("").trim();
            String passage = r.path("passage").asText("").trim();
            JsonNode spans = r.path("answers_spans").path("spans");
            JsonNode types = r.path("answers_spans").path("types");

            // Majority-vote canonical answer while keeping all unique human-annotated spans as aliases
            Map<String, Integer> counts = new LinkedHashMap<>();
            List<String> aliases = new ArrayList<>();
            for (JsonNode s : spans) {
                String txt = s.asText("").trim();
                if (txt.isEmpty()) continue;
                counts.merge(txt, 1, Integer::sum);
                if (!aliases.contains(txt)) aliases.add(txt);
            }
            if (aliases.isEmpty()) continue;
            String primary = counts.entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey)
                    .orElse(aliases.get(0));

            String firstType = (types.isArray() && !types.isEmpty())
                    ? types.get(0).asText("span").trim().toLowerCase(Locale.ROOT)
                    : "span";
            String qType = ("number".equals(firstType) || "date".equals(firstType)) ? "drop_number" : "drop_span";

            String fname = secToFile.get(secId);
            if (fname == null) {
                fname = "drop_" + sanitizeStem(secId) + ".txt";
                String docText = "# Passage " + secId + "\n\n" + passage + "\n";
                Files.writeString(corpusDir.resolve(fname), docText, StandardCharsets.UTF_8);
                secToFile.put(secId, fname);
            }

            String snippet = passage.length() > 160 ? passage.substring(0, 160) : passage;
            items.add(new MultiHopItem(
                    "drop-" + qid,
                    question + " (Compute carefully if counting or arithmetic is required; give ONLY the concise final number or span.)",
                    primary,
                    qType,
                    false,
                    List.of(fname),
                    List.of(snippet),
                    List.of("Passage " + secId),
                    aliases));
        }

        return new MaterializedDataset("drop", List.copyOf(items), corpusDir, secToFile.size());
    }

    /**
     * Load BoolQ (NAACL 2019 / SuperGLUE — natural real-world yes/no reading comprehension)
     * from Hugging Face {@code datasets-server} {@code rows} JSON, balanced 50/50 {@code Yes}/{@code No}.
     */
    public static MaterializedDataset loadBoolQ(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("boolq_yes", new ArrayList<>());
        buckets.put("boolq_no", new ArrayList<>());
        for (JsonNode r : records) {
            if (r.path("question").asText("").isBlank() || r.path("passage").asText("").isBlank()) continue;
            boolean ans = r.path("answer").asBoolean(false);
            buckets.get(ans ? "boolq_yes" : "boolq_no").add(r);
        }

        List<JsonNode> selected = selectBalanced(records, buckets, limit);
        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;

        for (JsonNode r : selected) {
            int idx = items.size() + 1;
            String question = r.path("question").asText("").trim();
            String passage = r.path("passage").asText("").trim();
            boolean ans = r.path("answer").asBoolean(false);

            String fname = "boolq_" + idx + ".txt";
            String docText = "# BoolQ Document " + idx + "\n\n" + passage + "\n";
            Files.writeString(corpusDir.resolve(fname), docText, StandardCharsets.UTF_8);
            docs++;

            String snippet = passage.length() > 160 ? passage.substring(0, 160) : passage;
            items.add(new MultiHopItem(
                    "boolq-" + idx,
                    question + "? (Answer strictly Yes or No based on the context.)",
                    ans ? "Yes" : "No",
                    ans ? "boolq_yes" : "boolq_no",
                    false,
                    List.of(fname),
                    List.of(snippet),
                    List.of("BoolQ Document " + idx),
                    ans ? List.of("Yes", "True") : List.of("No", "False")));
        }

        return new MaterializedDataset("boolq", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load Galileo RAGBench (enterprise hallucination/adherence verification across legal contracts
     * {@code cuad}, IBM tech support {@code techqa}, biomedical {@code covidqa}, manuals {@code emanual},
     * etc.) from Hugging Face {@code datasets-server} {@code rows} JSON.
     *
     * <p>Balances 50/50 {@code SUPPORTED} ({@code adherence_score == true}) and {@code REFUTED}
     * ({@code adherence_score == false}) candidate responses, materializing all source documents into
     * {@code corpusDir}.</p>
     */
    public static MaterializedDataset loadRagBench(
            String subset, Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("adherent", new ArrayList<>());
        buckets.put("hallucinated", new ArrayList<>());
        for (JsonNode r : records) {
            if (r.path("question").asText("").isBlank() || r.path("response").asText("").isBlank()) continue;
            JsonNode docsNode = r.path("documents");
            if (!docsNode.isArray() || docsNode.isEmpty()) continue;
            boolean adherent = r.path("adherence_score").asBoolean(false);
            buckets.get(adherent ? "adherent" : "hallucinated").add(r);
        }

        List<JsonNode> selected = selectBalanced(records, buckets, limit);
        Map<String, String> docHashToFile = new LinkedHashMap<>();
        List<MultiHopItem> items = new ArrayList<>();
        String sub = (subset == null || subset.isBlank()) ? "cuad" : subset.trim().toLowerCase(Locale.ROOT);

        for (JsonNode r : selected) {
            String rid = r.path("id").asText("rb-" + (items.size() + 1));
            String question = r.path("question").asText("").trim();
            String candidateResp = r.path("response").asText("").trim();
            boolean adherent = r.path("adherence_score").asBoolean(false);

            List<String> goldFiles = new ArrayList<>();
            List<String> goldSnippets = new ArrayList<>();
            List<String> goldTitles = new ArrayList<>();
            int docIdx = 0;
            for (JsonNode d : r.path("documents")) {
                String txt = d.asText("").trim();
                if (txt.isEmpty()) continue;
                docIdx++;
                String hashKey = Integer.toHexString(txt.hashCode()) + "_" + txt.length();
                String fname = docHashToFile.get(hashKey);
                if (fname == null) {
                    fname = "rb_" + sanitizeStem(sub) + "_" + sanitizeStem(rid) + "_d" + docIdx + ".txt";
                    String content = "# RAGBench (" + sub + ") Document " + rid + "-" + docIdx + "\n\n" + txt + "\n";
                    Files.writeString(corpusDir.resolve(fname), content, StandardCharsets.UTF_8);
                    docHashToFile.put(hashKey, fname);
                }
                if (!goldFiles.contains(fname)) goldFiles.add(fname);
                goldTitles.add("RAGBench (" + sub + ") Document " + rid + "-" + docIdx);
                goldSnippets.add(txt.length() > 160 ? txt.substring(0, 160) : txt);
            }
            if (goldFiles.isEmpty()) continue;

            String contractPrefix = "";
            if ("cuad".equals(sub) && rid.contains("__")) {
                String contractName = rid.substring(0, rid.indexOf("__")).replace('_', ' ').trim();
                if (!contractName.isEmpty()) {
                    contractPrefix = "Contract: " + contractName + "\n";
                }
            }

            String promptQ = "Verify whether the following candidate answer to the question is FULLY SUPPORTED "
                    + "by the source documents in context (without unsupported claims or fabrications).\n"
                    + "Respond with ONLY `SUPPORTED` (if every claim in the candidate answer is supported by the documents) "
                    + "or `REFUTED` (if any part is unsupported, contradicted, or hallucinated) inside <FINAL_ANSWER>.\n"
                    + contractPrefix
                    + "Question: " + question + "\n"
                    + "Candidate Answer: " + candidateResp;

            items.add(new MultiHopItem(
                    "rb-" + sub + "-" + rid,
                    promptQ,
                    adherent ? "SUPPORTED" : "REFUTED",
                    adherent ? "rb_supported" : "rb_hallucinated",
                    false,
                    goldFiles,
                    goldSnippets,
                    goldTitles,
                    adherent
                            ? List.of("SUPPORTED", "SUPPORT", "ADHERENT", "YES")
                            : List.of("REFUTED", "UNSUPPORTED", "HALLUCINATED", "NO")));
        }

        return new MaterializedDataset("ragbench-" + sub, List.copyOf(items), corpusDir, docHashToFile.size());
    }

    /**
     * Load TabFact (ICLR 2020 — complex tabular fact verification: {@code SUPPORTED} vs {@code REFUTED})
     * from {@code r1_training_all.json} (filtered by {@code small_test_id.json} if matching entries exist),
     * downloading only the needed {@code #}-delimited CSV tables into {@code tableCacheDir} and
     * materializing each table as a Markdown document with its caption into {@code corpusDir}.
     */
    public static MaterializedDataset loadTabFact(
            Path claimsJson, Path smallTestIdsJson, Path tableCacheDir, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(tableCacheDir);
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(claimsJson, StandardCharsets.UTF_8));
        if (!root.isObject()) {
            throw new IOException("Expected JSON object in TabFact claims: " + claimsJson);
        }

        List<String> candidateTables = new ArrayList<>();
        if (smallTestIdsJson != null && Files.isRegularFile(smallTestIdsJson)) {
            JsonNode idArr = MAPPER.readTree(Files.readString(smallTestIdsJson, StandardCharsets.UTF_8));
            if (idArr.isArray()) {
                for (JsonNode n : idArr) {
                    String tid = n.asText("").trim();
                    if (!tid.isEmpty() && root.has(tid)) candidateTables.add(tid);
                }
            }
        }
        if (candidateTables.isEmpty()) {
            Iterator<String> it = root.fieldNames();
            while (it.hasNext()) candidateTables.add(it.next());
        }

        int maxItems = limit > 0 ? limit : 12;
        List<String[]> supported = new ArrayList<>();
        List<String[]> refuted = new ArrayList<>();
        for (String tableId : candidateTables) {
            JsonNode entry = root.path(tableId);
            if (!entry.isArray() || entry.size() < 3) continue;
            JsonNode claims = entry.get(0);
            JsonNode labels = entry.get(1);
            String caption = entry.get(2).asText(tableId).trim();
            if (!claims.isArray() || !labels.isArray()) continue;
            boolean addedSup = false;
            boolean addedRef = false;
            int count = Math.min(claims.size(), labels.size());
            for (int i = 0; i < count; i++) {
                String stmt = claims.get(i).asText("").trim();
                int lbl = labels.get(i).asInt(-1);
                if (stmt.isEmpty()) continue;
                if (lbl == 1 && !addedSup) {
                    supported.add(new String[]{tableId, caption, stmt, "1"});
                    addedSup = true;
                } else if (lbl == 0 && !addedRef) {
                    refuted.add(new String[]{tableId, caption, stmt, "0"});
                    addedRef = true;
                }
                if (addedSup && addedRef) break;
            }
            if (supported.size() >= maxItems && refuted.size() >= maxItems) break;
        }

        List<String[]> selected = new ArrayList<>();
        LinkedHashSet<String> usedTables = new LinkedHashSet<>();
        int si = 0, ri = 0;
        while (selected.size() < maxItems && (si < supported.size() || ri < refuted.size())) {
            while (si < supported.size() && !usedTables.add(supported.get(si)[0])) si++;
            if (si < supported.size() && selected.size() < maxItems) selected.add(supported.get(si++));
            while (ri < refuted.size() && !usedTables.add(refuted.get(ri)[0])) ri++;
            if (ri < refuted.size() && selected.size() < maxItems) selected.add(refuted.get(ri++));
        }

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (String[] row : selected) {
            String tableId = row[0];
            String caption = row[1];
            String stmt = row[2];
            boolean isSupported = "1".equals(row[3]);

            Path cachedCsv = tableCacheDir.resolve(tableId);
            if (!Files.isRegularFile(cachedCsv) || Files.size(cachedCsv) == 0) {
                ensureDownloaded(TABFACT_CSV_BASE + tableId, cachedCsv);
            }
            List<String> csvLines = Files.readAllLines(cachedCsv, StandardCharsets.UTF_8);
            if (csvLines.isEmpty()) continue;

            String fname = "tf_" + sanitizeStem(tableId.replace(".html.csv", "")) + ".txt";
            StringBuilder md = new StringBuilder();
            md.append("# ").append(caption).append("\n");
            md.append("Table ID: ").append(tableId).append("\n\n");
            int rowNum = 0;
            for (String line : csvLines) {
                if (line.isBlank()) continue;
                String[] cells = line.split("#", -1);
                md.append("| ");
                for (String c : cells) md.append(c.replace("|", "/").trim()).append(" | ");
                md.append("\n");
                if (rowNum == 0) {
                    md.append("|");
                    for (int c = 0; c < cells.length; c++) md.append("---|");
                    md.append("\n");
                }
                rowNum++;
            }
            Files.writeString(corpusDir.resolve(fname), md.toString(), StandardCharsets.UTF_8);
            docs++;

            String promptQ = "Verify whether the following statement is SUPPORTED or REFUTED by the table in context.\n"
                    + "Respond with ONLY `SUPPORTED` or `REFUTED` inside <FINAL_ANSWER>.\n"
                    + "Table: " + caption + "\n"
                    + "Claim: " + stmt;

            items.add(new MultiHopItem(
                    "tf-" + (items.size() + 1) + "-" + sanitizeStem(tableId.replace(".html.csv", "")),
                    promptQ,
                    isSupported ? "SUPPORTED" : "REFUTED",
                    isSupported ? "tf_supported" : "tf_refuted",
                    false,
                    List.of(fname),
                    List.of(caption),
                    List.of(caption),
                    isSupported
                            ? List.of("SUPPORTED", "ENTAILED", "TRUE", "YES")
                            : List.of("REFUTED", "CONTRADICTED", "FALSE", "NO")));
        }

        return new MaterializedDataset("tabfact", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load FRAMES (Google DeepMind — multi-hop numerical, temporal, tabular, and multi-constraint
     * reasoning over linked Wikipedia articles) from Hugging Face {@code datasets-server} JSON,
     * caching each referenced Wikipedia article's clean plaintext extract via the MediaWiki API
     * into {@code wikiCacheDir} and materializing the corpus into {@code corpusDir}.
     */
    public static MaterializedDataset loadFrames(
            Path jsonPath, Path wikiCacheDir, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(wikiCacheDir);
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("frames_numerical", new ArrayList<>());
        buckets.put("frames_temporal", new ArrayList<>());
        buckets.put("frames_tabular", new ArrayList<>());
        buckets.put("frames_constraints", new ArrayList<>());

        List<JsonNode> eligible = new ArrayList<>();
        for (JsonNode r : records) {
            String prompt = r.path("Prompt").asText("").trim();
            String answer = r.path("Answer").asText("").trim();
            if (prompt.isEmpty() || answer.isEmpty()) continue;
            List<String> titles = extractFramesWikiTitles(r);
            if (titles.size() < 2 || titles.size() > 5) continue;
            eligible.add(r);
            String rt = r.path("reasoning_types").asText("").toLowerCase(Locale.ROOT);
            String bucket;
            if (rt.contains("tabular")) bucket = "frames_tabular";
            else if (rt.contains("temporal")) bucket = "frames_temporal";
            else if (rt.contains("numerical")) bucket = "frames_numerical";
            else bucket = "frames_constraints";
            buckets.get(bucket).add(r);
        }

        List<JsonNode> selected = selectBalanced(eligible, buckets, limit > 0 ? limit : 10);
        Map<String, String> titleToFile = new LinkedHashMap<>();
        List<MultiHopItem> items = new ArrayList<>();

        for (JsonNode r : selected) {
            String uid = "frames-" + r.path("Unnamed: 0").asText(String.valueOf(items.size()));
            String prompt = r.path("Prompt").asText("").trim();
            String answer = r.path("Answer").asText("").trim();
            String rt = r.path("reasoning_types").asText("").toLowerCase(Locale.ROOT);
            String qType = rt.contains("tabular") ? "frames_tabular"
                    : (rt.contains("temporal") ? "frames_temporal"
                    : (rt.contains("numerical") ? "frames_numerical" : "frames_constraints"));

            List<String> titles = extractFramesWikiTitles(r);
            List<String> goldFiles = new ArrayList<>();
            List<String> goldSnippets = new ArrayList<>();
            List<String> goldTitles = new ArrayList<>();

            for (String title : titles) {
                String fname = materializeWikiArticle("frames", title, wikiCacheDir, corpusDir, titleToFile);
                if (fname == null) continue;
                if (!goldFiles.contains(fname)) goldFiles.add(fname);
                goldTitles.add(title);
                goldSnippets.add(title);
            }
            if (goldFiles.isEmpty()) continue;

            items.add(new MultiHopItem(uid, prompt, answer, qType, false, goldFiles, goldSnippets, goldTitles));
        }

        return new MaterializedDataset("frames", List.copyOf(items), corpusDir, titleToFile.size());
    }

    /**
     * Load HOVER (EMNLP 2020 — 2-hop, 3-hop, and 4-hop multi-hop claim verification over Wikipedia)
     * from Hugging Face {@code datasets-server} JSON ({@code vincentkoc/hover-parquet}), stratifying
     * cleanly across hop depths (2/3/4 hops) and verdicts ({@code SUPPORTED} vs {@code NOT_SUPPORTED}),
     * and caching each supporting Wikipedia article via the MediaWiki API.
     */
    public static MaterializedDataset loadHover(
            Path jsonPath, Path wikiCacheDir, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(wikiCacheDir);
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("2_1", new ArrayList<>());
        buckets.put("2_0", new ArrayList<>());
        buckets.put("3_1", new ArrayList<>());
        buckets.put("3_0", new ArrayList<>());
        buckets.put("4_1", new ArrayList<>());
        buckets.put("4_0", new ArrayList<>());

        List<JsonNode> eligible = new ArrayList<>();
        for (JsonNode r : records) {
            String claim = r.path("claim").asText("").trim();
            int hops = r.path("num_hops").asInt(0);
            int label = parseHoverLabel(r.path("label"));
            JsonNode sf = r.path("supporting_facts");
            if (claim.isEmpty() || hops < 2 || hops > 4 || (label != 0 && label != 1) || !sf.isArray() || sf.isEmpty()) {
                continue;
            }
            eligible.add(r);
            String key = hops + "_" + label;
            buckets.computeIfAbsent(key, ignored -> new ArrayList<>()).add(r);
        }

        List<JsonNode> selected = selectBalanced(eligible, buckets, limit > 0 ? limit : 12);
        Map<String, String> titleToFile = new LinkedHashMap<>();
        List<MultiHopItem> items = new ArrayList<>();

        for (JsonNode r : selected) {
            String rawId = r.hasNonNull("id") ? r.path("id").asText("") : r.path("uid").asText("");
            if (rawId.length() > 12) rawId = rawId.substring(0, 12);
            String uid = "hover-" + (rawId.isEmpty() ? String.valueOf(items.size()) : rawId);
            String claim = r.path("claim").asText("").trim();
            int hops = r.path("num_hops").asInt(2);
            boolean supported = parseHoverLabel(r.path("label")) == 1;

            LinkedHashSet<String> titles = new LinkedHashSet<>();
            for (JsonNode sf : r.path("supporting_facts")) {
                String t = sf.isArray() && sf.size() > 0
                        ? sf.get(0).asText("").trim()
                        : sf.path("key").asText("").trim();
                if (!t.isEmpty()) titles.add(t);
            }
            List<String> goldFiles = new ArrayList<>();
            List<String> goldSnippets = new ArrayList<>();
            List<String> goldTitles = new ArrayList<>();
            for (String title : titles) {
                String fname = materializeWikiArticle("hover", title, wikiCacheDir, corpusDir, titleToFile);
                if (fname == null) continue;
                if (!goldFiles.contains(fname)) goldFiles.add(fname);
                goldTitles.add(title);
                goldSnippets.add(title);
            }
            if (goldFiles.isEmpty()) continue;

            String promptQ = "Verify whether the following multi-hop factual claim is SUPPORTED or NOT_SUPPORTED "
                    + "by the Wikipedia articles in context.\n"
                    + "Respond with ONLY `SUPPORTED` or `NOT_SUPPORTED` inside <FINAL_ANSWER>.\n"
                    + "Claim: " + claim;

            items.add(new MultiHopItem(
                    uid,
                    promptQ,
                    supported ? "SUPPORTED" : "NOT_SUPPORTED",
                    "hover_" + hops + "hop",
                    false,
                    goldFiles,
                    goldSnippets,
                    goldTitles,
                    supported
                            ? List.of("SUPPORTED", "SUPPORT", "SUPPORTS", "TRUE", "YES")
                            : List.of("NOT_SUPPORTED", "NOT SUPPORTED", "REFUTED", "UNSUPPORTED", "FALSE", "NO")));
        }

        return new MaterializedDataset("hover", List.copyOf(items), corpusDir, titleToFile.size());
    }

    private static int parseHoverLabel(JsonNode labelNode) {
        if (labelNode == null || labelNode.isMissingNode() || labelNode.isNull()) return -1;
        if (labelNode.isInt() || labelNode.isLong()) return labelNode.asInt(-1);
        String s = labelNode.asText("").trim().toUpperCase(Locale.ROOT);
        if ("SUPPORTED".equals(s) || "1".equals(s)) return 1;
        if ("NOT_SUPPORTED".equals(s) || "0".equals(s)) return 0;
        return -1;
    }

    /**
     * Load HybridQA (EMNLP 2020 — multi-hop QA joining Wikipedia tables with linked entity
     * passages) from {@code dev.json}, downloading and caching each table ({@code tables_tok})
     * and its linked entity passages ({@code request_tok}) into {@code cacheDir}, and
     * materializing both the Markdown tables and individual linked entity documents into
     * {@code corpusDir}.
     */
    public static MaterializedDataset loadHybridQa(
            Path devJson, Path cacheDir, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(cacheDir);
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(devJson, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, devJson);
        int maxItems = limit > 0 ? limit : 10;

        LinkedHashSet<String> seenTables = new LinkedHashSet<>();
        Map<String, String> linkToFile = new LinkedHashMap<>();
        List<MultiHopItem> items = new ArrayList<>();
        int tableDocs = 0;

        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String qid = r.path("question_id").asText("").trim();
            String question = r.path("question").asText("").trim();
            String tableId = r.path("table_id").asText("").trim();
            String answer = r.path("answer-text").asText("").trim();
            if (qid.isEmpty() || question.isEmpty() || tableId.isEmpty() || answer.isEmpty()) continue;
            if (!seenTables.add(tableId)) continue;

            Path tableCache = cacheDir.resolve("tbl_" + sanitizeStem(tableId) + ".json");
            Path reqCache = cacheDir.resolve("req_" + sanitizeStem(tableId) + ".json");
            try {
                if (!Files.isRegularFile(tableCache) || Files.size(tableCache) == 0) {
                    ensureDownloaded(HYBRIDQA_TABLE_BASE + tableId + ".json", tableCache);
                }
                if (!Files.isRegularFile(reqCache) || Files.size(reqCache) == 0) {
                    ensureDownloaded(HYBRIDQA_REQUEST_BASE + tableId + ".json", reqCache);
                }
            } catch (IOException ignored) {
                continue;
            }

            JsonNode tblNode = MAPPER.readTree(Files.readString(tableCache, StandardCharsets.UTF_8));
            JsonNode reqNode = MAPPER.readTree(Files.readString(reqCache, StandardCharsets.UTF_8));
            if (!tblNode.isObject() || !reqNode.isObject()) continue;
            // Prefer moderately sized tables (<= 45 linked passages) so oracle-docs and corpus remain focused.
            if (reqNode.size() == 0 || reqNode.size() > 45) continue;

            String title = tblNode.path("title").asText(tableId).trim();
            String intro = tblNode.path("intro").asText("").trim();
            String tblStem = sanitizeStem(tableId);
            if (tblStem.length() > 70) tblStem = tblStem.substring(0, 70) + "_" + Integer.toHexString(tableId.hashCode());
            String tblFname = "hqa_tbl_" + tblStem + ".txt";

            StringBuilder md = new StringBuilder();
            md.append("# ").append(title).append("\n\n");
            if (!intro.isEmpty()) md.append(intro).append("\n\n");
            JsonNode headerArr = tblNode.path("header");
            if (headerArr.isArray() && !headerArr.isEmpty()) {
                md.append("| ");
                for (JsonNode h : headerArr) {
                    String htxt = h.isArray() && h.size() > 0 ? h.get(0).asText("") : h.asText("");
                    md.append(htxt.replace("\n", " ").replace("|", "/").trim()).append(" | ");
                }
                md.append("\n|");
                for (int c = 0; c < headerArr.size(); c++) md.append("---|");
                md.append("\n");
            }
            JsonNode dataArr = tblNode.path("data");
            if (dataArr.isArray()) {
                for (JsonNode rowNode : dataArr) {
                    if (!rowNode.isArray()) continue;
                    md.append("| ");
                    for (JsonNode cellNode : rowNode) {
                        String ctxt = cellNode.isArray() && cellNode.size() > 0
                                ? cellNode.get(0).asText("") : cellNode.asText("");
                        md.append(ctxt.replace("\n", " ").replace("|", "/").trim()).append(" | ");
                    }
                    md.append("\n");
                }
            }
            Files.writeString(corpusDir.resolve(tblFname), md.toString(), StandardCharsets.UTF_8);
            tableDocs++;

            List<String> goldFiles = new ArrayList<>();
            List<String> goldSnippets = new ArrayList<>();
            List<String> goldTitles = new ArrayList<>();
            goldFiles.add(tblFname);
            goldTitles.add(title);
            goldSnippets.add(title);

            Iterator<Map.Entry<String, JsonNode>> fields = reqNode.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> e = fields.next();
                String link = e.getKey();
                String passage = e.getValue().asText("").trim();
                if (passage.isEmpty()) continue;
                String entityName = extractWikiTitleFromUrl(link);
                if (entityName.isEmpty()) entityName = link;
                String fname = linkToFile.get(link);
                if (fname == null) {
                    String stem = sanitizeStem(entityName);
                    if (stem.length() > 70) stem = stem.substring(0, 70) + "_" + Integer.toHexString(link.hashCode());
                    fname = "hqa_wiki_" + stem + ".txt";
                    String body = passage.length() > 4000 ? passage.substring(0, 4000) : passage;
                    Files.writeString(corpusDir.resolve(fname),
                            "# " + entityName + "\n\n" + body + "\n",
                            StandardCharsets.UTF_8);
                    linkToFile.put(link, fname);
                }
                if (!goldFiles.contains(fname)) goldFiles.add(fname);
                goldTitles.add(entityName);
            }

            items.add(new MultiHopItem(
                    "hqa-" + qid,
                    question,
                    answer,
                    "hybrid_table_text",
                    false,
                    goldFiles,
                    goldSnippets,
                    goldTitles));
        }

        return new MaterializedDataset("hybridqa", List.copyOf(items), corpusDir, tableDocs + linkToFile.size());
    }

    /**
     * Load FEVER (EMNLP 2018 — Fact Extraction and VERification: balanced 3-way {@code SUPPORTS},
     * {@code REFUTES}, and {@code NOT ENOUGH INFO} claim verification) from Hugging Face
     * {@code copenlu/fever_gold_evidence}, materializing each Wikipedia evidence article cleanly
     * into {@code corpusDir}.
     */
    public static MaterializedDataset loadFever(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("SUPPORTS", new ArrayList<>());
        buckets.put("REFUTES", new ArrayList<>());
        buckets.put("NOT ENOUGH INFO", new ArrayList<>());

        List<JsonNode> eligible = new ArrayList<>();
        for (JsonNode r : records) {
            String claim = r.path("claim").asText("").trim();
            String label = r.path("label").asText("").trim().toUpperCase(Locale.ROOT);
            JsonNode ev = r.path("evidence");
            if (claim.isEmpty() || !buckets.containsKey(label) || !ev.isArray() || ev.isEmpty()) continue;
            eligible.add(r);
            buckets.get(label).add(r);
        }

        List<JsonNode> selected = selectBalanced(eligible, buckets, limit > 0 ? limit : 12);
        Map<String, LinkedHashSet<String>> pageSentences = new LinkedHashMap<>();
        for (JsonNode r : selected) {
            for (JsonNode ev : r.path("evidence")) {
                if (!ev.isArray() || ev.size() < 3) continue;
                String page = cleanFeverText(ev.get(0).asText("").replace('_', ' '));
                String sent = cleanFeverText(ev.get(2).asText(""));
                if (!page.isEmpty() && !sent.isEmpty()) {
                    pageSentences.computeIfAbsent(page, ignored -> new LinkedHashSet<>()).add(sent);
                }
            }
        }

        Map<String, String> pageToFile = new LinkedHashMap<>();
        for (Map.Entry<String, LinkedHashSet<String>> e : pageSentences.entrySet()) {
            String page = e.getKey();
            String stem = sanitizeStem(page);
            if (stem.length() > 70) stem = stem.substring(0, 70) + "_" + Integer.toHexString(page.hashCode());
            String fname = "fever_" + stem + ".txt";
            StringBuilder sb = new StringBuilder();
            sb.append("# ").append(page).append("\n\n");
            for (String s : e.getValue()) {
                sb.append(s).append("\n");
            }
            Files.writeString(corpusDir.resolve(fname), sb.toString(), StandardCharsets.UTF_8);
            pageToFile.put(page, fname);
        }

        List<MultiHopItem> items = new ArrayList<>();
        for (JsonNode r : selected) {
            String rawId = r.path("original_id").asText(r.path("id").asText(String.valueOf(items.size() + 1)));
            String claim = r.path("claim").asText("").trim();
            String label = r.path("label").asText("").trim().toUpperCase(Locale.ROOT);
            boolean isNei = "NOT ENOUGH INFO".equals(label);

            List<String> goldFiles = new ArrayList<>();
            List<String> goldSnippets = new ArrayList<>();
            List<String> goldTitles = new ArrayList<>();
            for (JsonNode ev : r.path("evidence")) {
                if (!ev.isArray() || ev.size() < 3) continue;
                String page = cleanFeverText(ev.get(0).asText("").replace('_', ' '));
                String sent = cleanFeverText(ev.get(2).asText(""));
                String fname = pageToFile.get(page);
                if (fname != null && !goldFiles.contains(fname)) {
                    goldFiles.add(fname);
                    goldTitles.add(page);
                }
                if (!sent.isEmpty() && goldSnippets.size() < 3) {
                    goldSnippets.add(sent.length() > 140 ? sent.substring(0, 140) : sent);
                }
            }

            String promptQ = "Verify the following claim strictly using the Wikipedia evidence in context.\n"
                    + "Respond with ONLY `SUPPORTED`, `REFUTED`, or `Insufficient information.` inside <FINAL_ANSWER>.\n"
                    + "Claim: " + claim;

            if (isNei) {
                items.add(new MultiHopItem(
                        "fever-" + rawId, promptQ, "Insufficient information.", "null_query",
                        true, goldFiles, goldSnippets, goldTitles));
            } else if ("SUPPORTS".equals(label)) {
                items.add(new MultiHopItem(
                        "fever-" + rawId, promptQ, "SUPPORTED", "fever_supports",
                        false, goldFiles, goldSnippets, goldTitles,
                        List.of("SUPPORTED", "SUPPORTS", "SUPPORT")));
            } else {
                items.add(new MultiHopItem(
                        "fever-" + rawId, promptQ, "REFUTED", "fever_refutes",
                        false, goldFiles, goldSnippets, goldTitles,
                        List.of("REFUTED", "REFUTES", "REFUTE")));
            }
        }

        return new MaterializedDataset("fever", List.copyOf(items), corpusDir, pageToFile.size());
    }

    private static String cleanFeverText(String raw) {
        if (raw == null || raw.isBlank()) return "";
        return raw.replace("-LRB-", "(")
                .replace("-RRB-", ")")
                .replace("-LSB-", "[")
                .replace("-RSB-", "]")
                .replace("-COLON-", ":")
                .replace(" ,", ",")
                .replace(" .", ".")
                .replace(" ;", ";")
                .replaceAll("\\s+", " ")
                .trim();
    }

    /**
     * Load StrategyQA (TACL 2021 — implicit multi-hop yes/no reasoning requiring hidden
     * decomposition steps) from Hugging Face {@code ChilleD/StrategyQA}, balancing {@code Yes}
     * and {@code No} answers and materializing each item's supporting facts into {@code corpusDir}.
     */
    public static MaterializedDataset loadStrategyQa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("sqa_yes", new ArrayList<>());
        buckets.put("sqa_no", new ArrayList<>());

        List<JsonNode> eligible = new ArrayList<>();
        for (JsonNode r : records) {
            String q = r.path("question").asText("").trim();
            String facts = r.path("facts").asText("").trim();
            if (q.isEmpty() || facts.isEmpty() || !r.hasNonNull("answer")) continue;
            eligible.add(r);
            buckets.get(r.path("answer").asBoolean(false) ? "sqa_yes" : "sqa_no").add(r);
        }

        List<JsonNode> selected = selectBalanced(eligible, buckets, limit > 0 ? limit : 12);
        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            String qid = r.path("qid").asText(String.valueOf(items.size() + 1)).trim();
            if (qid.length() > 12) qid = qid.substring(0, 12);
            String term = r.path("term").asText("Topic " + qid).trim();
            String desc = r.path("description").asText("").trim();
            String question = r.path("question").asText("").trim();
            String facts = r.path("facts").asText("").trim();
            boolean ans = r.path("answer").asBoolean(false);

            String fname = "sqa_" + sanitizeStem(qid) + ".txt";
            StringBuilder sb = new StringBuilder();
            sb.append("# ").append(term).append("\n");
            if (!desc.isEmpty()) sb.append(desc).append("\n\n");
            sb.append("Supporting Facts:\n").append(facts).append("\n");
            Files.writeString(corpusDir.resolve(fname), sb.toString(), StandardCharsets.UTF_8);
            docs++;

            String promptQ = "Answer the following multi-hop yes/no question strictly using the facts in context.\n"
                    + "Respond with ONLY `Yes` or `No` inside <FINAL_ANSWER>.\n"
                    + "Question: " + question;
            items.add(new MultiHopItem(
                    "sqa-" + qid,
                    promptQ,
                    ans ? "Yes" : "No",
                    ans ? "sqa_yes" : "sqa_no",
                    false,
                    List.of(fname),
                    List.of(facts.length() > 140 ? facts.substring(0, 140) : facts),
                    List.of(term),
                    ans ? List.of("Yes", "True") : List.of("No", "False")));
        }
        return new MaterializedDataset("strategyqa", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load SuperGLUE MultiRC (NAACL 2018 — multi-sentence reading comprehension across textbooks,
     * news, fiction, and reports) from {@code aps/super_glue} ({@code multirc}), balancing
     * {@code True} and {@code False} candidate answers across distinct source paragraphs.
     */
    public static MaterializedDataset loadMultiRc(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("mrc_true", new ArrayList<>());
        buckets.put("mrc_false", new ArrayList<>());
        LinkedHashSet<String> seenParaLabel = new LinkedHashSet<>();

        List<JsonNode> eligible = new ArrayList<>();
        for (JsonNode r : records) {
            String para = r.path("paragraph").asText("").trim();
            String q = r.path("question").asText("").trim();
            String cand = r.path("answer").asText("").trim();
            int label = r.path("label").asInt(-1);
            if (para.isEmpty() || q.isEmpty() || cand.isEmpty() || (label != 0 && label != 1)) continue;
            String pIdx = r.path("idx").path("paragraph").asText(String.valueOf(para.hashCode()));
            if (!seenParaLabel.add(pIdx + "_" + label)) continue;
            eligible.add(r);
            buckets.get(label == 1 ? "mrc_true" : "mrc_false").add(r);
        }

        List<JsonNode> selected = selectBalanced(eligible, buckets, limit > 0 ? limit : 12);
        Map<String, String> paraToFile = new LinkedHashMap<>();
        List<MultiHopItem> items = new ArrayList<>();
        for (JsonNode r : selected) {
            String para = r.path("paragraph").asText("").trim();
            String q = r.path("question").asText("").trim();
            String cand = r.path("answer").asText("").trim();
            boolean isTrue = r.path("label").asInt(0) == 1;
            String pIdx = r.path("idx").path("paragraph").asText(String.valueOf(para.hashCode()));
            String qIdx = r.path("idx").path("question").asText("0");
            String aIdx = r.path("idx").path("answer").asText("0");

            String fname = paraToFile.get(pIdx);
            if (fname == null) {
                fname = "mrc_p" + sanitizeStem(pIdx) + ".txt";
                Files.writeString(corpusDir.resolve(fname),
                        "# MultiRC Passage " + pIdx + "\n\n" + para + "\n",
                        StandardCharsets.UTF_8);
                paraToFile.put(pIdx, fname);
            }

            String promptQ = "Based strictly on the passage in context, determine whether the candidate answer "
                    + "correctly answers the question.\n"
                    + "Respond with ONLY `SUPPORTED` (correct answer) or `REFUTED` (incorrect answer) inside <FINAL_ANSWER>.\n"
                    + "Question: " + q + "\n"
                    + "Candidate Answer: " + cand;
            items.add(new MultiHopItem(
                    "mrc-" + pIdx + "-" + qIdx + "-" + aIdx,
                    promptQ,
                    isTrue ? "SUPPORTED" : "REFUTED",
                    isTrue ? "mrc_true" : "mrc_false",
                    false,
                    List.of(fname),
                    List.of(para.length() > 140 ? para.substring(0, 140) : para),
                    List.of("MultiRC Passage " + pIdx),
                    isTrue ? List.of("SUPPORTED", "TRUE", "YES") : List.of("REFUTED", "FALSE", "NO")));
        }
        return new MaterializedDataset("multirc", List.copyOf(items), corpusDir, paraToFile.size());
    }

    /**
     * Load NarrativeQA (TACL 2018 — long-document book and movie-script QA) from Hugging Face
     * {@code deepmind/narrativeqa}, materializing each full-length story (up to 150 KB, ~75 chunks
     * per document) into {@code corpusDir} to stress long-document chunk retrieval vs truncated oracle.
     */
    public static MaterializedDataset loadNarrativeQa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 10;

        Map<String, String> docToFile = new LinkedHashMap<>();
        List<MultiHopItem> items = new ArrayList<>();
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            JsonNode doc = r.path("document");
            String docId = doc.path("id").asText("").trim();
            String title = doc.path("summary").path("title").asText(docId).trim();
            String kind = doc.path("kind").asText("story").trim();
            String fullText = doc.path("text").asText("").trim();
            if (fullText.isEmpty()) fullText = doc.path("summary").path("text").asText("").trim();
            String question = r.path("question").path("text").asText("").trim();
            List<String> goldAnswers = new ArrayList<>();
            for (JsonNode a : r.path("answers")) {
                String t = a.path("text").asText("").trim();
                if (!t.isEmpty() && !goldAnswers.contains(t)) goldAnswers.add(t);
            }
            if (docId.isEmpty() || fullText.isEmpty() || question.isEmpty() || goldAnswers.isEmpty()) continue;

            String fname = docToFile.get(docId);
            if (fname == null) {
                String stem = sanitizeStem(title.isEmpty() ? docId : title);
                if (stem.length() > 60) stem = stem.substring(0, 60) + "_" + Integer.toHexString(docId.hashCode());
                fname = "nqa_" + stem + ".txt";
                String capped = fullText.length() > 600_000 ? fullText.substring(0, 600_000) : fullText;
                Files.writeString(corpusDir.resolve(fname),
                        "# " + title + " (" + kind + ")\n\n" + capped + "\n",
                        StandardCharsets.UTF_8);
                docToFile.put(docId, fname);
            }

            String promptQ = "Story: " + title + "\nQuestion: " + question;
            items.add(new MultiHopItem(
                    "nqa-" + (items.size() + 1) + "-" + sanitizeStem(docId.length() > 8 ? docId.substring(0, 8) : docId),
                    promptQ,
                    goldAnswers.get(0),
                    "nqa_" + kind.toLowerCase(Locale.ROOT),
                    false,
                    List.of(fname),
                    List.of(title),
                    List.of(title),
                    goldAnswers));
        }
        return new MaterializedDataset("narrativeqa", List.copyOf(items), corpusDir, docToFile.size());
    }

    /**
     * Load QuALITY (NAACL 2022 — long-document ~5,000-word multiple-choice reading comprehension
     * with {@code quality_hard} and {@code quality_easy} splits) from {@code tasksource/QuALITY}.
     */
    public static MaterializedDataset loadQuality(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);

        int minLabel = Integer.MAX_VALUE;
        int maxLabel = Integer.MIN_VALUE;
        for (JsonNode r : records) {
            if (r.hasNonNull("gold_label")) {
                int g = r.path("gold_label").asInt(-1);
                if (g >= 0) {
                    minLabel = Math.min(minLabel, g);
                    maxLabel = Math.max(maxLabel, g);
                }
            }
        }
        boolean oneBased = (minLabel >= 1 && maxLabel >= 4);

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("quality_hard", new ArrayList<>());
        buckets.put("quality_easy", new ArrayList<>());
        List<JsonNode> eligible = new ArrayList<>();
        for (JsonNode r : records) {
            String article = r.path("article").asText("").trim();
            String question = r.path("question").asText("").trim();
            JsonNode opts = r.path("options");
            if (article.isEmpty() || question.isEmpty() || !opts.isArray() || opts.size() < 2) continue;
            int rawLbl = r.path("gold_label").asInt(-1);
            int idx = oneBased ? rawLbl - 1 : rawLbl;
            if (idx < 0 || idx >= opts.size()) continue;
            eligible.add(r);
            boolean hard = r.path("difficult").asInt(0) == 1;
            buckets.get(hard ? "quality_hard" : "quality_easy").add(r);
        }

        List<JsonNode> selected = selectBalanced(eligible, buckets, limit > 0 ? limit : 12);
        Map<String, String> articleToFile = new LinkedHashMap<>();
        List<MultiHopItem> items = new ArrayList<>();
        String[] letters = {"A", "B", "C", "D", "E", "F"};

        for (JsonNode r : selected) {
            String artId = r.path("article_id").asText(r.path("set_unique_id").asText("art")).trim();
            String qid = r.path("question_unique_id").asText("q-" + (items.size() + 1)).trim();
            String title = r.path("title").asText("Article " + artId).trim();
            String author = r.path("author").asText("").trim();
            String article = r.path("article").asText("").trim();
            String question = r.path("question").asText("").trim();
            JsonNode opts = r.path("options");
            int rawLbl = r.path("gold_label").asInt(-1);
            int goldIdx = oneBased ? rawLbl - 1 : rawLbl;
            boolean hard = r.path("difficult").asInt(0) == 1;

            String fname = articleToFile.get(artId);
            if (fname == null) {
                fname = "quality_" + sanitizeStem(artId) + ".txt";
                StringBuilder doc = new StringBuilder();
                doc.append("# ").append(title).append("\n");
                if (!author.isEmpty()) doc.append("Author: ").append(author).append("\n");
                doc.append("\n").append(article).append("\n");
                Files.writeString(corpusDir.resolve(fname), doc.toString(), StandardCharsets.UTF_8);
                articleToFile.put(artId, fname);
            }

            StringBuilder promptQ = new StringBuilder();
            promptQ.append("Answer the following multiple-choice question strictly using the story/article in context.\n");
            promptQ.append("Respond with ONLY the single option letter (A, B, C, or D) inside <FINAL_ANSWER>.\n");
            promptQ.append("Story: ").append(title).append("\n");
            promptQ.append("Question: ").append(question).append("\nOptions:\n");
            for (int i = 0; i < opts.size() && i < letters.length; i++) {
                promptQ.append(letters[i]).append(") ").append(opts.get(i).asText("").trim()).append("\n");
            }
            String goldLetter = letters[goldIdx];
            String goldText = opts.get(goldIdx).asText("").trim();
            items.add(new MultiHopItem(
                    "qual-" + (items.size() + 1) + "-" + sanitizeStem(qid),
                    promptQ.toString().trim(),
                    goldLetter,
                    hard ? "quality_hard" : "quality_easy",
                    false,
                    List.of(fname),
                    List.of(title),
                    List.of(title),
                    List.of(goldLetter, goldLetter + ")", goldText)));
        }

        return new MaterializedDataset("quality", List.copyOf(items), corpusDir, articleToFile.size());
    }

    /**
     * Load TriviaQA (ACL 2017 — full-Wikipedia-article reading comprehension with alias scoring)
     * from {@code mandarjoshi/trivia_qa} ({@code rc.wikipedia}), materializing each question's
     * Wikipedia entity pages into {@code corpusDir}.
     */
    public static MaterializedDataset loadTriviaQa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        Map<String, String> pageToFile = new LinkedHashMap<>();
        List<MultiHopItem> items = new ArrayList<>();
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String qid = r.path("question_id").asText("tqa-" + (items.size() + 1)).trim();
            String question = r.path("question").asText("").trim();
            JsonNode ansNode = r.path("answer");
            String primaryAns = ansNode.path("value").asText("").trim();
            if (question.isEmpty() || primaryAns.isEmpty()) continue;

            LinkedHashSet<String> aliases = new LinkedHashSet<>();
            aliases.add(primaryAns);
            if (ansNode.path("aliases").isArray()) {
                for (JsonNode a : ansNode.path("aliases")) {
                    String t = a.asText("").trim();
                    if (!t.isEmpty()) aliases.add(t);
                }
            }
            String matched = ansNode.path("matched_wiki_entity_name").asText("").trim();
            if (!matched.isEmpty()) aliases.add(matched);

            JsonNode titles = r.path("entity_pages").path("title");
            JsonNode contexts = r.path("entity_pages").path("wiki_context");
            if (!titles.isArray() || !contexts.isArray() || titles.isEmpty()) continue;

            List<String> goldFiles = new ArrayList<>();
            List<String> goldSnippets = new ArrayList<>();
            List<String> goldTitles = new ArrayList<>();
            int pageCount = Math.min(titles.size(), contexts.size());
            for (int i = 0; i < pageCount; i++) {
                String title = titles.get(i).asText("").trim();
                String ctx = contexts.get(i).asText("").trim();
                if (title.isEmpty() || ctx.isEmpty()) continue;
                String fname = pageToFile.get(title);
                if (fname == null) {
                    String stem = sanitizeStem(title);
                    if (stem.length() > 65) stem = stem.substring(0, 65) + "_" + Integer.toHexString(title.hashCode());
                    fname = "tqa_" + stem + ".txt";
                    String capped = ctx.length() > 24_000 ? ctx.substring(0, 24_000) : ctx;
                    Files.writeString(corpusDir.resolve(fname),
                            "# " + title + "\n\n" + capped + "\n",
                            StandardCharsets.UTF_8);
                    pageToFile.put(title, fname);
                }
                if (!goldFiles.contains(fname)) {
                    goldFiles.add(fname);
                    goldTitles.add(title);
                    goldSnippets.add(title);
                }
            }
            if (goldFiles.isEmpty()) continue;

            items.add(new MultiHopItem(
                    "tqa-" + sanitizeStem(qid),
                    question,
                    primaryAns,
                    "triviaqa_wiki",
                    false,
                    goldFiles,
                    goldSnippets,
                    goldTitles,
                    List.copyOf(aliases)));
        }

        return new MaterializedDataset("triviaqa", List.copyOf(items), corpusDir, pageToFile.size());
    }

    /**
     * Load SciQ (W-NUT 2017 — science textbook QA grounded in textbook support excerpts) from
     * {@code allenai/sciq}, materializing each textbook support passage into {@code corpusDir}.
     */
    public static MaterializedDataset loadSciQ(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String question = r.path("question").asText("").trim();
            String correct = r.path("correct_answer").asText("").trim();
            String support = r.path("support").asText("").trim();
            if (question.isEmpty() || correct.isEmpty() || support.isEmpty()) continue;

            int num = items.size() + 1;
            String fname = String.format(Locale.ROOT, "sciq_%03d.txt", num);
            Files.writeString(corpusDir.resolve(fname),
                    "# SciQ Textbook Passage " + num + "\n\n" + support + "\n",
                    StandardCharsets.UTF_8);
            docs++;

            items.add(new MultiHopItem(
                    "sciq-" + num,
                    question,
                    correct,
                    "sciq_textbook",
                    false,
                    List.of(fname),
                    List.of(support.length() > 140 ? support.substring(0, 140) : support),
                    List.of("SciQ Textbook Passage " + num)));
        }

        return new MaterializedDataset("sciq", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load ContractNLI (EMNLP 2021 — legal NDA clause verification: ENTAILMENT / CONTRADICTION / NEUTRAL)
     * from {@code presencesw/contractnli}, selecting balanced classes and materializing each NDA clause
     * into {@code corpusDir} with a disambiguating NDA clause identifier.
     */
    public static MaterializedDataset loadContractNli(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        List<JsonNode> entail = new ArrayList<>();
        List<JsonNode> contra = new ArrayList<>();
        List<JsonNode> neutral = new ArrayList<>();
        for (JsonNode r : records) {
            String gl = r.path("gold_label").asText("").trim().toLowerCase(Locale.ROOT);
            if ("entailment".equals(gl)) entail.add(r);
            else if ("contradiction".equals(gl)) contra.add(r);
            else if ("neutral".equals(gl)) neutral.add(r);
        }

        List<JsonNode> selected = new ArrayList<>();
        int[] idx = {0, 0, 0};
        List<List<JsonNode>> buckets = List.of(entail, contra, neutral);
        while (selected.size() < maxItems) {
            boolean added = false;
            for (int b = 0; b < buckets.size() && selected.size() < maxItems; b++) {
                if (idx[b] < buckets.get(b).size()) {
                    selected.add(buckets.get(b).get(idx[b]++));
                    added = true;
                }
            }
            if (!added) break;
        }

        List<MultiHopItem> items = new ArrayList<>();
        for (int i = 0; i < selected.size(); i++) {
            JsonNode r = selected.get(i);
            String clause = r.path("sentence1").asText("").trim();
            String hypothesis = r.path("sentence2").asText("").trim();
            String label = r.path("gold_label").asText("").trim().toUpperCase(Locale.ROOT);
            if (clause.isEmpty() || hypothesis.isEmpty() || label.isEmpty()) continue;

            int num = i + 1;
            String clauseTag = String.format(Locale.ROOT, "NDA-Clause-%03d", num);
            String fname = String.format(Locale.ROOT, "contractnli_%03d.txt", num);
            Files.writeString(corpusDir.resolve(fname),
                    "# " + clauseTag + " (Non-Disclosure Agreement Excerpt)\n\n" + clause + "\n",
                    StandardCharsets.UTF_8);

            String question = "Based strictly on " + clauseTag
                    + " in the non-disclosure agreement corpus, determine whether the following legal hypothesis is "
                    + "ENTAILMENT (explicitly supported by the clause), CONTRADICTION (contradicted by the clause), "
                    + "or NEUTRAL (not addressed by the clause). Answer with ONLY one word: ENTAILMENT, CONTRADICTION, or NEUTRAL.\n"
                    + "Hypothesis: " + hypothesis;
            items.add(new MultiHopItem(
                    "cnli-" + num,
                    question,
                    label,
                    "cnli_" + label.toLowerCase(Locale.ROOT),
                    false,
                    List.of(fname),
                    List.of(clause.length() > 140 ? clause.substring(0, 140) : clause),
                    List.of(clauseTag)));
        }
        return new MaterializedDataset("contractnli", List.copyOf(items), corpusDir, items.size());
    }

    /**
     * Load HaluBench (Patronus AI — multi-domain RAG hallucination detection: PASS vs FAIL)
     * from {@code PatronusAI/HaluBench}, selecting balanced PASS/FAIL cases across source domains
     * and materializing each grounded passage into {@code corpusDir}.
     */
    public static MaterializedDataset loadHaluBench(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        List<JsonNode> passList = new ArrayList<>();
        List<JsonNode> failList = new ArrayList<>();
        for (JsonNode r : records) {
            String lbl = r.path("label").asText("").trim().toUpperCase(Locale.ROOT);
            if ("PASS".equals(lbl)) passList.add(r);
            else if ("FAIL".equals(lbl)) failList.add(r);
        }

        List<JsonNode> selected = new ArrayList<>();
        int pi = 0;
        int fi = 0;
        while (selected.size() < maxItems && (pi < passList.size() || fi < failList.size())) {
            if (pi < passList.size() && selected.size() < maxItems) selected.add(passList.get(pi++));
            if (fi < failList.size() && selected.size() < maxItems) selected.add(failList.get(fi++));
        }

        List<MultiHopItem> items = new ArrayList<>();
        Map<String, String> passageToFile = new LinkedHashMap<>();
        for (int i = 0; i < selected.size(); i++) {
            JsonNode r = selected.get(i);
            String passage = r.path("passage").asText("").trim();
            String q = r.path("question").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            String lbl = r.path("label").asText("").trim().toUpperCase(Locale.ROOT);
            String src = r.path("source_ds").asText("general").trim();
            if (passage.isEmpty() || q.isEmpty() || ans.isEmpty() || lbl.isEmpty()) continue;

            String fname = passageToFile.get(passage);
            int docNum = passageToFile.size() + 1;
            String docTag;
            if (fname == null) {
                fname = String.format(Locale.ROOT, "halubench_%03d_%s.txt", docNum, sanitizeStem(src));
                docTag = String.format(Locale.ROOT, "HaluBench-Doc-%03d (%s)", docNum, src);
                Files.writeString(corpusDir.resolve(fname),
                        "# " + docTag + "\n\n" + passage + "\n",
                        StandardCharsets.UTF_8);
                passageToFile.put(passage, fname);
            } else {
                docTag = fname.replace(".txt", "");
            }

            String promptQuestion = "Based strictly on the source document " + docTag
                    + ", evaluate whether the Candidate Answer to the Question is completely grounded and factually accurate (PASS) "
                    + "or contains hallucination, unsupported claims, or errors (FAIL). "
                    + "Answer with ONLY one word: PASS or FAIL.\n"
                    + "Question: " + q + "\n"
                    + "Candidate Answer: " + ans;
            items.add(new MultiHopItem(
                    "hb-" + (i + 1) + "-" + sanitizeStem(r.path("id").asText(String.valueOf(i + 1))),
                    promptQuestion,
                    lbl,
                    "hb_" + lbl.toLowerCase(Locale.ROOT),
                    false,
                    List.of(fname),
                    List.of(passage.length() > 140 ? passage.substring(0, 140) : passage),
                    List.of(docTag)));
        }
        return new MaterializedDataset("halubench", List.copyOf(items), corpusDir, passageToFile.size());
    }

    /**
     * Load FinDER (SEC 10-K Wall Street financial analyst RAG benchmark) from {@code Linq-AI-Research/FinDER},
     * materializing each SEC 10-K reference excerpt into {@code corpusDir} with clean Markdown formatting.
     */
    public static MaterializedDataset loadFinder(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String q = r.path("text").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            String category = r.path("category").asText("Financials").trim();
            String opType = r.path("type").asText("None").trim();
            JsonNode refs = r.path("references");
            if (q.isEmpty() || ans.isEmpty() || !refs.isArray() || refs.isEmpty()) continue;

            int num = items.size() + 1;
            String id = r.path("_id").asText(String.valueOf(num));
            List<String> goldFiles = new ArrayList<>();
            List<String> goldTitles = new ArrayList<>();
            List<String> goldSnippets = new ArrayList<>();
            for (int j = 0; j < refs.size(); j++) {
                String refText = refs.get(j).asText("").replaceAll("\\n{3,}", "\n\n").trim();
                if (refText.isEmpty()) continue;
                String fname = String.format(Locale.ROOT, "finder_%03d_%s_ref%d.txt", num, sanitizeStem(id), j + 1);
                String title = "FinDER SEC Filing Excerpt " + id + " (" + category + " #" + (j + 1) + ")";
                Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + refText + "\n", StandardCharsets.UTF_8);
                docs++;
                goldFiles.add(fname);
                goldTitles.add(title);
                goldSnippets.add(refText.length() > 140 ? refText.substring(0, 140) : refText);
            }
            if (goldFiles.isEmpty()) continue;
            items.add(new MultiHopItem(
                    "finder-" + num + "-" + sanitizeStem(id),
                    q,
                    ans,
                    "finder_" + sanitizeStem(opType),
                    false,
                    goldFiles,
                    goldSnippets,
                    goldTitles));
        }
        return new MaterializedDataset("finder", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load FeTaQA (Nan et al., TACL 2022 — Free-Form Table Question Answering) from Hugging Face
     * {@code datasets-server} JSON. Materializes every {@code table_array} as a clean Markdown pipe
     * table so Kompile's {@code LocalTableGraphExtractor} automatically projects {@code TABLE} /
     * {@code TABLE_ROW} entities.
     */
    public static MaterializedDataset loadFetaQa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String q = r.path("question").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            String pageTitle = r.path("table_page_title").asText("").trim();
            String sectionTitle = r.path("table_section_title").asText("").trim();
            JsonNode tableArr = r.path("table_array");
            if (q.isEmpty() || ans.isEmpty() || !tableArr.isArray() || tableArr.size() < 2) continue;

            int num = items.size() + 1;
            String fetaId = r.path("feta_id").asText(String.valueOf(num));
            String fullTitle = sectionTitle.isEmpty() ? pageTitle : pageTitle + " — " + sectionTitle;
            String fname = String.format(Locale.ROOT, "fetaqa_%03d_%s.txt", num, sanitizeStem(fetaId));
            StringBuilder md = new StringBuilder();
            md.append("# ").append(fullTitle.isEmpty() ? "FeTaQA Table " + fetaId : fullTitle).append("\n\n");
            int cols = 0;
            for (JsonNode row : tableArr) {
                if (row.isArray()) cols = Math.max(cols, row.size());
            }
            for (int ri = 0; ri < tableArr.size(); ri++) {
                JsonNode row = tableArr.get(ri);
                if (!row.isArray()) continue;
                md.append("|");
                for (int ci = 0; ci < cols; ci++) {
                    String cell = ci < row.size()
                            ? row.get(ci).asText("").replace("|", "/").replaceAll("\\s+", " ").trim()
                            : "";
                    md.append(" ").append(cell).append(" |");
                }
                md.append("\n");
                if (ri == 0) {
                    md.append("|");
                    for (int ci = 0; ci < cols; ci++) md.append("---|");
                    md.append("\n");
                }
            }
            Files.writeString(corpusDir.resolve(fname), md.toString(), StandardCharsets.UTF_8);
            docs++;

            String promptQ = (!pageTitle.isEmpty()
                    && !q.toLowerCase(Locale.ROOT).contains(pageTitle.toLowerCase(Locale.ROOT)))
                    ? "Table: " + fullTitle + "\nQuestion: " + q
                    : q;
            String snippet = md.length() > 160 ? md.substring(0, 160) : md.toString();
            items.add(new MultiHopItem(
                    "fetaqa-" + fetaId,
                    promptQ,
                    ans,
                    "fetaqa_table",
                    false,
                    List.of(fname),
                    List.of(snippet),
                    List.of(fullTitle.isEmpty() ? fname : fullTitle)));
        }
        return new MaterializedDataset("fetaqa", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load LongBench v2 (Bai et al., ICLR 2025 — long-context & multi-document 4-choice A/B/C/D QA)
     * from Hugging Face {@code datasets-server} JSON. Prioritizes {@code short}/{@code medium}
     * documents (still 20K–150K chars) balanced across {@code easy}/{@code hard} difficulty.
     */
    public static MaterializedDataset loadLongBenchV2(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 8;

        // Sort shorter real long-docs first so oracle-docs & chunking stay within practical token budgets
        List<JsonNode> ordered = new ArrayList<>(records);
        ordered.sort(Comparator.comparingInt(r -> r.path("context").asText("").length()));

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("easy", new ArrayList<>());
        buckets.put("hard", new ArrayList<>());
        for (JsonNode r : ordered) {
            String ctx = r.path("context").asText("").trim();
            String q = r.path("question").asText("").trim();
            String ans = r.path("answer").asText("").trim().toUpperCase(Locale.ROOT);
            if (ctx.isEmpty() || q.isEmpty() || !Set.of("A", "B", "C", "D").contains(ans)) continue;
            String diff = "hard".equalsIgnoreCase(r.path("difficulty").asText("")) ? "hard" : "easy";
            buckets.get(diff).add(r);
        }
        List<JsonNode> selected = selectBalanced(ordered, buckets, maxItems);

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String id = r.path("_id").asText("lb2-" + num);
            String domain = r.path("domain").asText("LongBench").trim();
            String subDomain = r.path("sub_domain").asText("").trim();
            String diff = "hard".equalsIgnoreCase(r.path("difficulty").asText("")) ? "lb2_hard" : "lb2_easy";
            String q = r.path("question").asText("").trim();
            String a = r.path("choice_A").asText("").trim();
            String b = r.path("choice_B").asText("").trim();
            String c = r.path("choice_C").asText("").trim();
            String d = r.path("choice_D").asText("").trim();
            String ans = r.path("answer").asText("").trim().toUpperCase(Locale.ROOT);
            String ctx = r.path("context").asText("").trim();

            String title = "LongBench-v2 " + domain + (subDomain.isEmpty() ? "" : " / " + subDomain) + " (" + id + ")";
            String fname = String.format(Locale.ROOT, "lb2_%03d_%s.txt", num, sanitizeStem(id));
            Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + ctx + "\n", StandardCharsets.UTF_8);
            docs++;

            String chosenText = switch (ans) {
                case "A" -> a;
                case "B" -> b;
                case "C" -> c;
                case "D" -> d;
                default -> "";
            };
            List<String> aliases = new ArrayList<>(List.of(ans, ans + ")", ans + "."));
            if (!chosenText.isEmpty()) {
                aliases.add(chosenText);
                aliases.add(ans + ") " + chosenText);
            }
            String fullPrompt = "Document: " + title + "\n"
                    + "Answer with ONLY the single option letter (A, B, C, or D).\n"
                    + "Question: " + q + "\n"
                    + "A) " + a + "\n"
                    + "B) " + b + "\n"
                    + "C) " + c + "\n"
                    + "D) " + d;
            items.add(new MultiHopItem(
                    "lb2-" + num + "-" + sanitizeStem(id),
                    fullPrompt,
                    ans,
                    diff,
                    false,
                    List.of(fname),
                    List.of(ctx.length() > 160 ? ctx.substring(0, 160) : ctx),
                    List.of(title),
                    List.copyOf(aliases)));
        }
        return new MaterializedDataset("longbench-v2", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load ASQA (Stelmakh et al., EMNLP 2022 — Answer Summaries for Questions Which Are Ambiguous)
     * from Hugging Face {@code datasets-server} JSON. Materializes all disambiguating Wikipedia
     * passages from {@code annotations[].knowledge[]} and {@code qa_pairs[].context} into
     * {@code corpusDir}.
     */
    public static MaterializedDataset loadAsqa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        Map<String, String> passageToFile = new LinkedHashMap<>();
        List<MultiHopItem> items = new ArrayList<>();
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String q = r.path("ambiguous_question").asText("").trim();
            if (q.isEmpty()) continue;

            LinkedHashSet<String> goldFiles = new LinkedHashSet<>();
            LinkedHashSet<String> goldTitles = new LinkedHashSet<>();
            List<String> goldSnippets = new ArrayList<>();
            LinkedHashSet<String> refAnswers = new LinkedHashSet<>();

            JsonNode annotations = r.path("annotations");
            if (annotations.isArray()) {
                for (JsonNode ann : annotations) {
                    String longAns = ann.path("long_answer").asText("").trim();
                    if (!longAns.isEmpty()) refAnswers.add(longAns);
                    JsonNode knowledge = ann.path("knowledge");
                    if (knowledge.isArray()) {
                        for (JsonNode k : knowledge) {
                            String content = k.path("content").asText("").trim();
                            String wp = k.path("wikipage").asText("ASQA Passage").trim();
                            if (content.isEmpty() || "No context provided".equalsIgnoreCase(content)) continue;
                            String key = wp + "\u0000" + content.hashCode();
                            String fname = passageToFile.get(key);
                            if (fname == null) {
                                fname = String.format(Locale.ROOT, "asqa_%04d_%s.txt",
                                        passageToFile.size() + 1,
                                        sanitizeStem(wp.length() > 48 ? wp.substring(0, 48) : wp));
                                passageToFile.put(key, fname);
                                Files.writeString(corpusDir.resolve(fname),
                                        "# " + wp + "\n\n" + content + "\n", StandardCharsets.UTF_8);
                            }
                            goldFiles.add(fname);
                            goldTitles.add(wp);
                            goldSnippets.add(content.length() > 140 ? content.substring(0, 140) : content);
                        }
                    }
                }
            }
            JsonNode qaPairs = r.path("qa_pairs");
            if (qaPairs.isArray()) {
                for (JsonNode qp : qaPairs) {
                    String content = qp.path("context").asText("").trim();
                    String wp = qp.path("wikipage").asText("").trim();
                    if (!content.isEmpty() && !"No context provided".equalsIgnoreCase(content)) {
                        String title = wp.isEmpty() ? "ASQA Context" : wp;
                        String key = title + "\u0000" + content.hashCode();
                        String fname = passageToFile.get(key);
                        if (fname == null) {
                            fname = String.format(Locale.ROOT, "asqa_%04d_%s.txt",
                                    passageToFile.size() + 1,
                                    sanitizeStem(title.length() > 48 ? title.substring(0, 48) : title));
                            passageToFile.put(key, fname);
                            Files.writeString(corpusDir.resolve(fname),
                                    "# " + title + "\n\n" + content + "\n", StandardCharsets.UTF_8);
                        }
                        goldFiles.add(fname);
                        goldTitles.add(title);
                        goldSnippets.add(content.length() > 140 ? content.substring(0, 140) : content);
                    }
                }
            }
            if (goldFiles.isEmpty() || refAnswers.isEmpty()) continue;

            int num = items.size() + 1;
            String sampleId = r.path("sample_id").asText(String.valueOf(num));
            String primaryAns = refAnswers.iterator().next();
            items.add(new MultiHopItem(
                    "asqa-" + num + "-" + sanitizeStem(sampleId.length() > 12 ? sampleId.substring(0, 12) : sampleId),
                    q + " (Cover all distinct interpretations supported by the documents concisely.)",
                    primaryAns,
                    "asqa_ambiguous",
                    false,
                    List.copyOf(goldFiles),
                    List.copyOf(goldSnippets),
                    List.copyOf(goldTitles),
                    List.copyOf(refAnswers)));
        }
        return new MaterializedDataset("asqa", List.copyOf(items), corpusDir, passageToFile.size());
    }

    /**
     * Download and extract {@code qasper-test-v0.3.json} (Dasigi et al., NAACL 2021) from the
     * official AllenAI S3 {@code .tgz} archive in pure Java.
     */
    public static void ensureQasperDownloaded(Path destJsonPath) throws IOException {
        if (Files.isRegularFile(destJsonPath) && Files.size(destJsonPath) > 1024) {
            return;
        }
        Files.createDirectories(destJsonPath.toAbsolutePath().getParent());
        Path tgz = destJsonPath.resolveSibling("qasper-test-and-evaluator-v0.3.tgz");
        ensureDownloaded(QASPER_TEST_TGZ_URL, tgz);
        try (InputStream raw = new BufferedInputStream(Files.newInputStream(tgz));
             GZIPInputStream gzip = new GZIPInputStream(raw)) {
            byte[] header = new byte[512];
            while (readFully(gzip, header, 512) == 512) {
                boolean allZero = true;
                for (byte b : header) {
                    if (b != 0) {
                        allZero = false;
                        break;
                    }
                }
                if (allZero) break;
                String name = parseTarString(header, 0, 100);
                String prefix = parseTarString(header, 345, 155);
                if (!prefix.isEmpty()) name = prefix + "/" + name;
                String sizeOctal = parseTarString(header, 124, 12).trim();
                long size = sizeOctal.isEmpty() ? 0L : Long.parseLong(sizeOctal, 8);
                byte typeFlag = header[156];
                boolean isFile = (typeFlag == 0 || typeFlag == '0');
                String norm = name.replace('\\', '/');
                if (isFile && (norm.equals("qasper-test-v0.3.json") || norm.endsWith("/qasper-test-v0.3.json"))) {
                    Path tmp = destJsonPath.resolveSibling(destJsonPath.getFileName() + ".part");
                    try (OutputStream out = Files.newOutputStream(tmp)) {
                        copyExact(gzip, out, size);
                    }
                    Files.move(tmp, destJsonPath, StandardCopyOption.REPLACE_EXISTING);
                    return;
                } else {
                    skipExact(gzip, size);
                }
                long pad = (512 - (size % 512)) % 512;
                if (pad > 0) skipExact(gzip, pad);
            }
        }
        throw new IOException("qasper-test-v0.3.json not found in " + tgz);
    }

    /**
     * Load Qasper (Dasigi et al., NAACL 2021 — Information-Seeking QA over Full NLP Research Papers)
     * from {@code qasper-test-v0.3.json}. Materializes each paper's title, abstract, and full-text
     * sections into {@code corpusDir} and balances across {@code yes_no}, {@code extractive},
     * {@code free_form}, and {@code unanswerable} question types (1 question per paper).
     */
    public static MaterializedDataset loadQasper(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        int maxItems = limit > 0 ? limit : 12;

        record QasperCandidate(String paperId, String title, String fullDoc, String qid, String q,
                               String answer, List<String> aliases, String qType, boolean unanswerable,
                               String evidenceSnippet) {}
        Map<String, List<QasperCandidate>> buckets = new LinkedHashMap<>();
        buckets.put("yes_no", new ArrayList<>());
        buckets.put("extractive", new ArrayList<>());
        buckets.put("free_form", new ArrayList<>());
        buckets.put("unanswerable", new ArrayList<>());

        Iterator<Map.Entry<String, JsonNode>> paperIt = root.fields();
        while (paperIt.hasNext()) {
            Map.Entry<String, JsonNode> entry = paperIt.next();
            String paperId = entry.getKey();
            JsonNode paper = entry.getValue();
            String title = paper.path("title").asText("").trim();
            String abs = paper.path("abstract").asText("").trim();
            if (title.isEmpty()) continue;

            StringBuilder doc = new StringBuilder();
            doc.append("# ").append(title).append("\n\n");
            if (!abs.isEmpty()) {
                doc.append("## Abstract\n\n").append(abs).append("\n\n");
            }
            JsonNode fullText = paper.path("full_text");
            if (fullText.isArray()) {
                for (JsonNode sec : fullText) {
                    String secName = sec.path("section_name").asText("").trim();
                    if (!secName.isEmpty()) doc.append("## ").append(secName).append("\n\n");
                    JsonNode paras = sec.path("paragraphs");
                    if (paras.isArray()) {
                        for (JsonNode p : paras) {
                            String txt = p.asText("").trim();
                            if (!txt.isEmpty()) doc.append(txt).append("\n\n");
                        }
                    }
                }
            }
            String fullDoc = doc.toString();
            JsonNode qas = paper.path("qas");
            if (!qas.isArray()) continue;
            // Pick at most one clean question per paper for maximum cross-paper diversity
            for (JsonNode qa : qas) {
                String qid = qa.path("question_id").asText(paperId + "-q").trim();
                String q = qa.path("question").asText("").trim();
                JsonNode answers = qa.path("answers");
                if (q.isEmpty() || !answers.isArray() || answers.isEmpty()) continue;

                LinkedHashSet<String> allAns = new LinkedHashSet<>();
                String chosenType = null;
                boolean unanswerable = false;
                String snippet = abs.length() > 140 ? abs.substring(0, 140) : abs;

                for (JsonNode wrapper : answers) {
                    JsonNode a = wrapper.path("answer");
                    if (a.path("unanswerable").asBoolean(false)) {
                        if (chosenType == null) {
                            chosenType = "unanswerable";
                            unanswerable = true;
                        }
                        continue;
                    }
                    if (!a.path("yes_no").isMissingNode() && !a.path("yes_no").isNull()) {
                        String yn = a.path("yes_no").asBoolean() ? "Yes" : "No";
                        allAns.add(yn);
                        if (chosenType == null) chosenType = "yes_no";
                    } else if (a.path("extractive_spans").isArray() && !a.path("extractive_spans").isEmpty()) {
                        List<String> spans = new ArrayList<>();
                        for (JsonNode sp : a.path("extractive_spans")) {
                            String st = sp.asText("").trim();
                            if (!st.isEmpty()) spans.add(st);
                        }
                        if (!spans.isEmpty()) {
                            allAns.add(String.join(", ", spans));
                            if (chosenType == null) chosenType = "extractive";
                        }
                    } else {
                        String ff = a.path("free_form_answer").asText("").trim();
                        if (!ff.isEmpty()) {
                            allAns.add(ff);
                            if (chosenType == null) chosenType = "free_form";
                        }
                    }
                    JsonNode ev = a.path("evidence");
                    if (ev.isArray() && !ev.isEmpty()) {
                        String e0 = ev.get(0).asText("").trim();
                        if (!e0.isEmpty()) snippet = e0.length() > 140 ? e0.substring(0, 140) : e0;
                    }
                }
                if (chosenType == null) continue;
                if (unanswerable && !allAns.isEmpty()) continue; // skip annotator disagreement on answerability
                String primaryAns = unanswerable ? "Insufficient information." : allAns.iterator().next();
                List<String> aliases = unanswerable ? List.of(primaryAns) : List.copyOf(allAns);
                buckets.get(chosenType).add(new QasperCandidate(
                        paperId, title, fullDoc, qid, q, primaryAns, aliases,
                        "qasper_" + chosenType, unanswerable, snippet));
                break;
            }
            if (buckets.values().stream().allMatch(b -> b.size() >= maxItems)) break;
        }

        // Round-robin across the 4 question types
        List<QasperCandidate> selected = new ArrayList<>();
        Map<String, Integer> cursor = new LinkedHashMap<>();
        while (selected.size() < maxItems) {
            boolean progressed = false;
            for (Map.Entry<String, List<QasperCandidate>> e : buckets.entrySet()) {
                int idx = cursor.getOrDefault(e.getKey(), 0);
                if (idx < e.getValue().size() && selected.size() < maxItems) {
                    selected.add(e.getValue().get(idx));
                    cursor.put(e.getKey(), idx + 1);
                    progressed = true;
                }
            }
            if (!progressed) break;
        }

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (QasperCandidate c : selected) {
            int num = items.size() + 1;
            String fname = String.format(Locale.ROOT, "qasper_%03d_%s.txt", num, sanitizeStem(c.paperId()));
            Files.writeString(corpusDir.resolve(fname), c.fullDoc(), StandardCharsets.UTF_8);
            docs++;
            String promptQ = "Paper: " + c.title() + "\nQuestion: " + c.q()
                    + (c.qType().equals("qasper_yes_no") ? " (Answer Yes or No, or Insufficient information. if not stated.)" : "");
            items.add(new MultiHopItem(
                    "qasper-" + num + "-" + sanitizeStem(c.paperId()),
                    promptQ,
                    c.answer(),
                    c.qType(),
                    c.unanswerable(),
                    List.of(fname),
                    List.of(c.evidenceSnippet()),
                    List.of(c.title()),
                    c.aliases()));
        }
        return new MaterializedDataset("qasper", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load QMSum (Zhong et al., NAACL 2021 — Query-Based Multi-Domain Meeting Transcript QA)
     * from {@code pszemraj/qmsum-cleaned}. Splits each row's {@code input} into query + full
     * meeting transcript and materializes each transcript as a corpus document.
     */
    public static MaterializedDataset loadQmsum(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        List<JsonNode> ordered = new ArrayList<>(records);
        ordered.sort(Comparator.comparingInt(r -> r.path("input").asText("").length()));

        List<MultiHopItem> items = new ArrayList<>();
        Map<String, String> pidToFile = new LinkedHashMap<>();
        for (JsonNode r : ordered) {
            if (items.size() >= maxItems) break;
            String rawInput = r.path("input").asText("").trim();
            String output = r.path("output").asText("").trim();
            String pid = r.path("pid").asText("meeting-" + (items.size() + 1)).trim();
            String id = r.path("id").asText("qmsum-" + (items.size() + 1)).trim();
            if (rawInput.isEmpty() || output.isEmpty()) continue;

            // pszemraj/qmsum-cleaned formats input as "<query>\n\n<transcript>" (or first line = query)
            int splitIdx = rawInput.indexOf("\n\n");
            if (splitIdx < 0) splitIdx = rawInput.indexOf('\n');
            if (splitIdx <= 0 || splitIdx + 1 >= rawInput.length()) continue;
            String query = rawInput.substring(0, splitIdx).trim();
            String transcript = rawInput.substring(splitIdx).trim();
            if (query.isEmpty() || transcript.isEmpty()) continue;

            String fname = pidToFile.get(pid);
            String title = "QMSum Meeting Transcript (" + pid + ")";
            if (fname == null) {
                fname = String.format(Locale.ROOT, "qmsum_%03d_%s.txt",
                        pidToFile.size() + 1, sanitizeStem(pid));
                pidToFile.put(pid, fname);
                Files.writeString(corpusDir.resolve(fname),
                        "# " + title + "\n\n" + transcript + "\n", StandardCharsets.UTF_8);
            }
            items.add(new MultiHopItem(
                    "qmsum-" + (items.size() + 1) + "-" + sanitizeStem(id),
                    "Meeting: " + title + "\nQuestion: " + query,
                    output,
                    "qmsum_meeting",
                    false,
                    List.of(fname),
                    List.of(transcript.length() > 140 ? transcript.substring(0, 140) : transcript),
                    List.of(title)));
        }
        return new MaterializedDataset("qmsum", List.copyOf(items), corpusDir, pidToFile.size());
    }

    /**
     * Load LegalBench PrivacyPolicyQA (Guha et al., NeurIPS 2023 — {@code nguha/legalbench}
     * {@code privacy_policy_qa}) balanced across {@code RELEVANT} and {@code IRRELEVANT} clauses.
     */
    public static MaterializedDataset loadLegalBenchPrivacy(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("relevant", new ArrayList<>());
        buckets.put("irrelevant", new ArrayList<>());
        for (JsonNode r : records) {
            String q = r.path("question").asText("").trim();
            String text = r.path("text").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            if (q.isEmpty() || text.isEmpty() || ans.isEmpty()) continue;
            String key = ans.equalsIgnoreCase("Relevant") ? "relevant"
                    : ans.equalsIgnoreCase("Irrelevant") ? "irrelevant" : null;
            if (key != null) buckets.get(key).add(r);
        }
        List<JsonNode> selected = selectBalanced(records, buckets, maxItems);

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String idx = r.path("index").asText(String.valueOf(num));
            String q = r.path("question").asText("").trim();
            String text = r.path("text").asText("").trim();
            String ans = r.path("answer").asText("").trim().toUpperCase(Locale.ROOT);
            String fname = String.format(Locale.ROOT, "lb_privacy_%03d_%s.txt", num, sanitizeStem(idx));
            String title = "Privacy Policy Clause #" + idx;
            Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + text + "\n", StandardCharsets.UTF_8);
            docs++;
            String promptQ = "Document: " + title + "\n"
                    + "Determine whether " + title + " is RELEVANT or IRRELEVANT to answering the user question below.\n"
                    + "Answer with ONLY one word: RELEVANT or IRRELEVANT.\n"
                    + "User question: " + q;
            items.add(new MultiHopItem(
                    "lbpriv-" + num + "-" + sanitizeStem(idx),
                    promptQ,
                    ans,
                    "lbpriv_" + ans.toLowerCase(Locale.ROOT),
                    false,
                    List.of(fname),
                    List.of(text.length() > 140 ? text.substring(0, 140) : text),
                    List.of(title)));
        }
        return new MaterializedDataset("legalbench-privacy", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load SuperGLUE ReCoRD (Zhang et al., 2018 — Reading Comprehension with Commonsense Reasoning
     * Dataset over CNN/DailyMail news articles) from Hugging Face {@code aps/super_glue} {@code record}.
     */
    public static MaterializedDataset loadRecord(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        List<MultiHopItem> items = new ArrayList<>();
        LinkedHashSet<Integer> seenPassages = new LinkedHashSet<>();
        int docs = 0;
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String passage = r.path("passage").asText("").trim();
            String query = r.path("query").asText("").trim();
            JsonNode ansArr = r.path("answers");
            int pIdx = r.path("idx").path("passage").asInt(items.size());
            if (passage.isEmpty() || query.isEmpty() || !ansArr.isArray() || ansArr.isEmpty()) continue;
            if (!seenPassages.add(pIdx)) continue; // 1 question per distinct news article

            LinkedHashSet<String> aliases = new LinkedHashSet<>();
            for (JsonNode a : ansArr) {
                String t = a.asText("").trim();
                if (!t.isEmpty()) aliases.add(t);
            }
            if (aliases.isEmpty()) continue;

            int num = items.size() + 1;
            String title = "News Article #" + pIdx;
            String fname = String.format(Locale.ROOT, "record_%03d_p%d.txt", num, pIdx);
            Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + passage + "\n", StandardCharsets.UTF_8);
            docs++;

            String primary = aliases.iterator().next();
            String promptQ = "Article: " + title + "\n"
                    + "Replace @placeholder with the exact entity name from the article.\n"
                    + "Statement: " + query;
            items.add(new MultiHopItem(
                    "record-" + num + "-p" + pIdx,
                    promptQ,
                    primary,
                    "record_cloze",
                    false,
                    List.of(fname),
                    List.of(passage.length() > 140 ? passage.substring(0, 140) : passage),
                    List.of(title),
                    List.copyOf(aliases)));
        }
        return new MaterializedDataset("record", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load CoQA (Reddy et al., TACL 2019 — Conversational Question Answering across 5 domains)
     * from {@code stanfordnlp/coqa}. Formats the multi-turn conversation prefix prior to the
     * target follow-up question so coreference resolution is grounded in the retrieved passage.
     */
    public static MaterializedDataset loadCoqa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        for (JsonNode r : records) {
            String src = r.path("source").asText("general").trim().toLowerCase(Locale.ROOT);
            buckets.computeIfAbsent(src, ignored -> new ArrayList<>()).add(r);
        }
        List<JsonNode> selected = selectBalanced(records, buckets, maxItems);

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            String src = r.path("source").asText("general").trim();
            String story = r.path("story").asText("").trim();
            JsonNode qs = r.path("questions");
            JsonNode ansTexts = r.path("answers").path("input_text");
            if (story.isEmpty() || !qs.isArray() || !ansTexts.isArray() || qs.size() < 2) continue;

            // Pick a non-unknown multi-turn follow-up question (turn index 2..5 preferred)
            int targetTurn = -1;
            int maxTurn = Math.min(qs.size(), ansTexts.size());
            for (int t = Math.min(3, maxTurn - 1); t >= 0; t--) {
                String a = ansTexts.get(t).asText("").trim();
                if (!a.isEmpty() && !"unknown".equalsIgnoreCase(a)) {
                    targetTurn = t;
                    break;
                }
            }
            if (targetTurn < 0) continue;

            int num = items.size() + 1;
            String title = "CoQA " + src + " Story #" + num;
            String fname = String.format(Locale.ROOT, "coqa_%03d_%s.txt", num, sanitizeStem(src));
            Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + story + "\n", StandardCharsets.UTF_8);
            docs++;

            StringBuilder prompt = new StringBuilder();
            prompt.append("Passage: ").append(title).append("\n");
            if (targetTurn > 0) {
                prompt.append("Prior conversation turns:\n");
                for (int t = 0; t < targetTurn; t++) {
                    prompt.append("Q").append(t + 1).append(": ").append(qs.get(t).asText("").trim())
                            .append(" -> A").append(t + 1).append(": ").append(ansTexts.get(t).asText("").trim())
                            .append("\n");
                }
            }
            prompt.append("Follow-up question: ").append(qs.get(targetTurn).asText("").trim());
            String ans = ansTexts.get(targetTurn).asText("").trim();
            items.add(new MultiHopItem(
                    "coqa-" + num + "-" + sanitizeStem(src),
                    prompt.toString(),
                    ans,
                    "coqa_" + sanitizeStem(src),
                    false,
                    List.of(fname),
                    List.of(story.length() > 140 ? story.substring(0, 140) : story),
                    List.of(title)));
        }
        return new MaterializedDataset("coqa", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load LegalBench ContractQA (Guha et al., NeurIPS 2023 — {@code nguha/legalbench}
     * {@code contract_qa}, 80 total rows) balanced evenly across {@code Yes} and {@code No}
     * commercial contract clause verification questions.
     */
    public static MaterializedDataset loadLegalBenchContractQa(Path jsonPath, Path corpusDir, int limit)
            throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("yes", new ArrayList<>());
        buckets.put("no", new ArrayList<>());
        for (JsonNode r : records) {
            String q = r.path("question").asText("").trim();
            String text = r.path("text").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            if (q.isEmpty() || text.isEmpty() || ans.isEmpty()) continue;
            if (ans.equalsIgnoreCase("Yes")) buckets.get("yes").add(r);
            else if (ans.equalsIgnoreCase("No")) buckets.get("no").add(r);
        }
        List<JsonNode> selected = selectBalanced(records, buckets, maxItems);

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String idx = r.path("index").asText(String.valueOf(num));
            String q = r.path("question").asText("").trim();
            String text = r.path("text").asText("").trim();
            String ans = r.path("answer").asText("").trim().equalsIgnoreCase("Yes") ? "Yes" : "No";
            String fname = String.format(Locale.ROOT, "lb_contract_%03d_%s.txt", num, sanitizeStem(idx));
            String title = "Contract Clause #" + idx;
            Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + text + "\n", StandardCharsets.UTF_8);
            docs++;
            String promptQ = "Document: " + title + "\n"
                    + "Based ONLY on " + title + ", answer Yes or No.\n"
                    + "Question: " + q;
            items.add(new MultiHopItem(
                    "lbcqa-" + num + "-" + sanitizeStem(idx),
                    promptQ,
                    ans,
                    "lbcqa_" + ans.toLowerCase(Locale.ROOT),
                    false,
                    List.of(fname),
                    List.of(text.length() > 140 ? text.substring(0, 140) : text),
                    List.of(title)));
        }
        return new MaterializedDataset("legalbench-contractqa", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load BioASQ biomedical RAG ({@code rag-datasets/rag-mini-bioasq}, Tsatsaronis et al., BMC
     * Bioinformatics 2015) with real PubMed article titles and abstracts fetched in pure Java via
     * NCBI PubMed E-utilities and cached under {@code pubmedCacheDir}.
     */
    public static MaterializedDataset loadBioAsq(
            Path qaJsonPath, Path pubmedCacheDir, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(pubmedCacheDir);
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(qaJsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, qaJsonPath);
        int maxItems = limit > 0 ? limit : 12;

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("yesno", new ArrayList<>());
        buckets.put("list", new ArrayList<>());
        buckets.put("factoid", new ArrayList<>());
        Pattern pmidPattern = Pattern.compile("[0-9]+");

        for (JsonNode r : records) {
            String q = r.path("question").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            String pmidStr = r.path("relevant_passage_ids").asText("");
            if (q.isEmpty() || ans.isEmpty() || !pmidPattern.matcher(pmidStr).find()) continue;
            String qLow = q.toLowerCase(Locale.ROOT);
            String aLow = ans.toLowerCase(Locale.ROOT);
            boolean isYesNoQ = qLow.startsWith("is ") || qLow.startsWith("are ") || qLow.startsWith("does ")
                    || qLow.startsWith("do ") || qLow.startsWith("has ") || qLow.startsWith("have ")
                    || qLow.startsWith("can ");
            boolean startsYesNo = aLow.matches("^(yes|no)(?:[,.;:\\s].*|$)");
            if (isYesNoQ && startsYesNo) {
                buckets.get("yesno").add(r);
            } else if (isYesNoQ) {
                // Skip ambiguous yes/no-phrased questions whose ideal summary omits explicit Yes/No.
                continue;
            } else if (qLow.startsWith("list ") || qLow.startsWith("which ")) {
                buckets.get("list").add(r);
            } else {
                buckets.get("factoid").add(r);
            }
        }
        List<JsonNode> candidates = selectBalanced(records, buckets, Math.min(records.size(), maxItems * 2));

        // Collect up to 5 gold PMIDs per candidate and batch-fetch missing abstracts from NCBI E-utilities.
        Map<JsonNode, List<String>> candidatePmids = new LinkedHashMap<>();
        LinkedHashSet<String> missingPmids = new LinkedHashSet<>();
        for (JsonNode r : candidates) {
            List<String> pmids = new ArrayList<>();
            Matcher m = pmidPattern.matcher(r.path("relevant_passage_ids").asText(""));
            while (m.find() && pmids.size() < 5) {
                String pmid = m.group();
                pmids.add(pmid);
                Path cached = pubmedCacheDir.resolve("pmid_" + pmid + ".txt");
                if (!Files.isRegularFile(cached) || Files.size(cached) == 0) {
                    missingPmids.add(pmid);
                }
            }
            if (!pmids.isEmpty()) {
                candidatePmids.put(r, pmids);
            }
        }
        if (!missingPmids.isEmpty()) {
            fetchPubMedAbstractsBatch(List.copyOf(missingPmids), pubmedCacheDir);
        }

        List<MultiHopItem> items = new ArrayList<>();
        Set<String> copiedDocs = new LinkedHashSet<>();
        for (Map.Entry<JsonNode, List<String>> entry : candidatePmids.entrySet()) {
            if (items.size() >= maxItems) break;
            JsonNode r = entry.getKey();
            List<String> goldFiles = new ArrayList<>();
            List<String> goldTitles = new ArrayList<>();
            List<String> goldSnippets = new ArrayList<>();
            for (String pmid : entry.getValue()) {
                Path cached = pubmedCacheDir.resolve("pmid_" + pmid + ".txt");
                if (!Files.isRegularFile(cached) || Files.size(cached) == 0) continue;
                String fname = "bioasq_pmid_" + pmid + ".txt";
                if (copiedDocs.add(fname)) {
                    Files.copy(cached, corpusDir.resolve(fname), StandardCopyOption.REPLACE_EXISTING);
                }
                goldFiles.add(fname);
                goldTitles.add("PubMed PMID " + pmid);
                if (goldSnippets.size() < 2) {
                    String docText = Files.readString(cached, StandardCharsets.UTF_8).trim();
                    int bodyIdx = docText.indexOf("\n\n");
                    String body = bodyIdx >= 0 ? docText.substring(bodyIdx + 2).trim() : docText;
                    if (!body.isEmpty()) {
                        goldSnippets.add(body.length() > 140 ? body.substring(0, 140) : body);
                    }
                }
            }
            if (goldFiles.isEmpty()) continue;

            int num = items.size() + 1;
            String id = r.path("id").asText(String.valueOf(num));
            String q = r.path("question").asText("").trim();
            String ans = r.path("answer").asText("").trim().replaceAll("\\s+", " ");
            String qLow = q.toLowerCase(Locale.ROOT);
            String aLow = ans.toLowerCase(Locale.ROOT);
            List<String> aliases = new ArrayList<>();
            aliases.add(ans);
            String qType;
            if ((qLow.startsWith("is ") || qLow.startsWith("are ") || qLow.startsWith("does ")
                    || qLow.startsWith("do ") || qLow.startsWith("has ") || qLow.startsWith("have ")
                    || qLow.startsWith("can "))
                    && aLow.matches("^(yes|no)(?:[,.;:\\s].*|$)")) {
                qType = "bioasq_yesno";
                // BioASQ Task B provides both exact_answer (Yes/No) and ideal_answer sentence.
                aliases.add(aLow.startsWith("yes") ? "Yes" : "No");
            } else if (qLow.startsWith("list ") || qLow.startsWith("which ")) {
                qType = "bioasq_list";
            } else {
                qType = "bioasq_factoid";
            }
            String promptQ = "Based ONLY on the retrieved PubMed abstracts, answer concisely. "
                    + "For yes/no questions, answer Yes or No.\n"
                    + "Question: " + q;
            items.add(new MultiHopItem(
                    "bioasq-" + num + "-" + sanitizeStem(id),
                    promptQ,
                    ans,
                    qType,
                    false,
                    goldFiles,
                    goldSnippets,
                    goldTitles,
                    aliases));
        }
        return new MaterializedDataset("bioasq", List.copyOf(items), corpusDir, copiedDocs.size());
    }

    private static void fetchPubMedAbstractsBatch(List<String> pmids, Path cacheDir) throws IOException {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        int batchSize = 40;
        for (int start = 0; start < pmids.size(); start += batchSize) {
            List<String> slice = pmids.subList(start, Math.min(pmids.size(), start + batchSize));
            String url = NCBI_PUBMED_EFETCH_BASE + String.join(",", slice);
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("User-Agent", "KompileEval/1.0 (https://github.com/GetKompile/kompile)")
                    .timeout(Duration.ofSeconds(45))
                    .GET()
                    .build();
            try {
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() != 200 || resp.body() == null || resp.body().isBlank()) {
                    continue;
                }
                Map<String, String> parsed = parsePubMedXml(resp.body());
                for (Map.Entry<String, String> e : parsed.entrySet()) {
                    Files.writeString(cacheDir.resolve("pmid_" + e.getKey() + ".txt"),
                            e.getValue(), StandardCharsets.UTF_8);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while fetching PubMed abstracts", e);
            }
        }
    }

    static Map<String, String> parsePubMedXml(String xml) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            Document doc = dbf.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
            NodeList articles = doc.getElementsByTagName("PubmedArticle");
            for (int i = 0; i < articles.getLength(); i++) {
                if (!(articles.item(i) instanceof Element art)) continue;
                NodeList pmidNodes = art.getElementsByTagName("PMID");
                if (pmidNodes.getLength() == 0) continue;
                String pmid = pmidNodes.item(0).getTextContent().trim();
                if (pmid.isEmpty()) continue;
                NodeList titleNodes = art.getElementsByTagName("ArticleTitle");
                String title = titleNodes.getLength() > 0
                        ? titleNodes.item(0).getTextContent().trim().replaceAll("\\s+", " ")
                        : "PubMed Article " + pmid;
                NodeList absNodes = art.getElementsByTagName("AbstractText");
                StringBuilder abs = new StringBuilder();
                for (int j = 0; j < absNodes.getLength(); j++) {
                    if (!(absNodes.item(j) instanceof Element ae)) continue;
                    String section = ae.getAttribute("Label");
                    String body = ae.getTextContent().trim().replaceAll("\\s+", " ");
                    if (body.isEmpty()) continue;
                    if (!abs.isEmpty()) abs.append("\n\n");
                    if (section != null && !section.isBlank()) {
                        abs.append(section).append(": ");
                    }
                    abs.append(body);
                }
                if (abs.isEmpty()) continue;
                out.put(pmid, "# " + title + " (PMID " + pmid + ")\n\n" + abs + "\n");
            }
        } catch (Exception e) {
            throw new IOException("Failed to parse PubMed E-utilities XML", e);
        }
        return out;
    }

    /**
     * Load MS MARCO v2.1 ({@code microsoft/ms_marco} {@code v2.1} {@code validation}, Bajaj et al.,
     * NeurIPS 2016) — real Bing web search queries over 10 candidate web passages per query,
     * balanced across query types ({@code DESCRIPTION}, {@code NUMERIC}, {@code ENTITY},
     * {@code LOCATION}, {@code PERSON}) and unanswerable ({@code No Answer Present.}) queries.
     */
    public static MaterializedDataset loadMsMarco(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("description", new ArrayList<>());
        buckets.put("numeric", new ArrayList<>());
        buckets.put("entity", new ArrayList<>());
        buckets.put("location", new ArrayList<>());
        buckets.put("person", new ArrayList<>());

        // Official MS MARCO v2.1 QA evaluation protocol: evaluate answerable queries with at least
        // one gold selected passage (No Answer Present rows have high annotator noise and no gold doc).
        for (JsonNode r : records) {
            String query = cleanMsMarcoQuery(r.path("query").asText(""));
            JsonNode texts = r.path("passages").path("passage_text");
            if (query.isEmpty() || !texts.isArray() || texts.isEmpty()) continue;
            List<String> golds = extractMsMarcoAnswers(r);
            boolean hasSelected = false;
            for (JsonNode sel : r.path("passages").path("is_selected")) {
                if (sel.asInt(0) == 1) {
                    hasSelected = true;
                    break;
                }
            }
            if (golds.isEmpty() || !hasSelected) continue;
            String qt = r.path("query_type").asText("description").trim().toLowerCase(Locale.ROOT);
            buckets.computeIfAbsent(qt, k -> new ArrayList<>()).add(r);
        }
        List<JsonNode> selected = selectBalanced(records, buckets, maxItems);

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String qid = r.path("query_id").asText(String.valueOf(num));
            String query = cleanMsMarcoQuery(r.path("query").asText(""));
            List<String> golds = extractMsMarcoAnswers(r);
            JsonNode passagesNode = r.path("passages");
            JsonNode texts = passagesNode.path("passage_text");
            JsonNode isSelected = passagesNode.path("is_selected");
            JsonNode urls = passagesNode.path("url");

            List<String> goldFiles = new ArrayList<>();
            List<String> goldSnippets = new ArrayList<>();
            List<String> goldTitles = new ArrayList<>();
            for (int p = 0; p < texts.size(); p++) {
                String passage = texts.get(p).asText("").trim();
                if (passage.isEmpty()) continue;
                String url = p < urls.size() ? urls.get(p).asText("").trim() : "";
                String fname = String.format(Locale.ROOT, "msmarco_q%s_p%02d.txt", sanitizeStem(qid), p + 1);
                String header = "# Web Passage " + qid + "-" + (p + 1) + (url.isEmpty() ? "" : " (" + url + ")");
                Files.writeString(corpusDir.resolve(fname), header + "\n\n" + passage + "\n", StandardCharsets.UTF_8);
                docs++;
                if (p < isSelected.size() && isSelected.get(p).asInt(0) == 1) {
                    goldFiles.add(fname);
                    goldSnippets.add(passage.length() > 140 ? passage.substring(0, 140) : passage);
                    goldTitles.add("Web Passage " + qid + "-" + (p + 1));
                }
            }
            String qt = "msmarco_" + r.path("query_type").asText("description").trim().toLowerCase(Locale.ROOT);
            String primaryAns = golds.get(0);
            List<String> aliases = new ArrayList<>(golds);
            String low0 = primaryAns.toLowerCase(Locale.ROOT);
            if (low0.matches("^(yes|no)[,.;:\\s].*")) {
                aliases.add(low0.startsWith("yes") ? "Yes" : "No");
            }
            String promptQ = "Based ONLY on the retrieved web passages, answer the following query concisely.\n"
                    + "Query: " + query;
            items.add(new MultiHopItem(
                    "msmarco-" + num + "-" + sanitizeStem(qid),
                    promptQ,
                    primaryAns,
                    qt,
                    false,
                    goldFiles,
                    goldSnippets,
                    goldTitles,
                    aliases));
        }
        return new MaterializedDataset("msmarco", List.copyOf(items), corpusDir, docs);
    }

    private static String cleanMsMarcoQuery(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim().replaceFirst("^[.?]+\\s*", "").trim();
        return cleaned;
    }

    private static List<String> extractMsMarcoAnswers(JsonNode row) {
        List<String> out = new ArrayList<>();
        for (String field : List.of("wellFormedAnswers", "answers")) {
            JsonNode arr = row.path(field);
            if (!arr.isArray()) continue;
            for (JsonNode n : arr) {
                String a = n.asText("").trim();
                if (a.isEmpty() || a.equalsIgnoreCase("No Answer Present.")) continue;
                if (!out.contains(a)) out.add(a);
            }
            if (!out.isEmpty()) return out;
        }
        return out;
    }

    /**
     * Load LegalBench CUAD Audit Rights ({@code nguha/legalbench} {@code cuad_audit_rights},
     * Hendrycks et al. NeurIPS 2021 / Guha et al. NeurIPS 2023) balanced evenly across {@code Yes}
     * and {@code No} real SEC EDGAR commercial contract clauses.
     */
    public static MaterializedDataset loadLegalBenchCuad(
            Path yesJsonPath, Path noJsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        List<JsonNode> records = new ArrayList<>();
        records.addAll(extractRecords(MAPPER.readTree(Files.readString(yesJsonPath, StandardCharsets.UTF_8)), yesJsonPath));
        records.addAll(extractRecords(MAPPER.readTree(Files.readString(noJsonPath, StandardCharsets.UTF_8)), noJsonPath));
        int maxItems = limit > 0 ? limit : 12;

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("yes", new ArrayList<>());
        buckets.put("no", new ArrayList<>());
        for (JsonNode r : records) {
            String text = r.path("text").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            if (text.isEmpty() || ans.isEmpty()) continue;
            if (ans.equalsIgnoreCase("Yes")) buckets.get("yes").add(r);
            else if (ans.equalsIgnoreCase("No")) buckets.get("no").add(r);
        }
        List<JsonNode> selected = selectBalanced(records, buckets, maxItems);

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String idx = r.path("index").asText(String.valueOf(num));
            String text = r.path("text").asText("").trim();
            String docName = r.path("document_name").asText("SEC Contract #" + idx).trim()
                    .replaceAll("(?i)\\.pdf$", "");
            String ans = r.path("answer").asText("").trim().equalsIgnoreCase("Yes") ? "Yes" : "No";
            String fname = String.format(Locale.ROOT, "lb_cuad_%03d_%s.txt", num, sanitizeStem(idx));
            String title = "SEC Contract Clause #" + idx + " — " + docName;
            Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + text + "\n", StandardCharsets.UTF_8);
            docs++;
            String promptQ = "Document: " + title + "\n"
                    + "Based ONLY on " + title + ", does this clause grant a party audit rights "
                    + "(the right to audit or inspect the counterparty's books, records, systems, or operations)? "
                    + "Answer Yes or No.";
            items.add(new MultiHopItem(
                    "lbcuad-" + num + "-" + sanitizeStem(idx),
                    promptQ,
                    ans,
                    "lbcuad_" + ans.toLowerCase(Locale.ROOT),
                    false,
                    List.of(fname),
                    List.of(text.length() > 140 ? text.substring(0, 140) : text),
                    List.of(title)));
        }
        return new MaterializedDataset("legalbench-cuad", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load Natural Questions Short QA ({@code lucadiliello/naturalquestionsshortqa} {@code validation},
     * Kwiatkowski et al., TACL 2019) — real Google Search queries over deduplicated Wikipedia passages
     * with exact short answers.
     */
    public static MaterializedDataset loadNaturalQuestions(Path jsonPath, Path corpusDir, int limit)
            throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        List<MultiHopItem> items = new ArrayList<>();
        Set<String> seenQuestions = new LinkedHashSet<>();
        Set<String> seenContexts = new LinkedHashSet<>();
        int docs = 0;
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String q = r.path("question").asText("").trim();
            String rawCtx = r.path("context").asText("").trim();
            JsonNode ansNode = r.path("answers");
            if (q.isEmpty() || rawCtx.isEmpty() || !ansNode.isArray() || ansNode.isEmpty()) continue;
            String ctx = cleanHtmlPassage(rawCtx);
            if (ctx.isEmpty()) continue;
            if (!seenQuestions.add(q.toLowerCase(Locale.ROOT)) || !seenContexts.add(ctx)) continue;

            List<String> aliases = new ArrayList<>();
            for (JsonNode a : ansNode) {
                String rawAns = a.asText("").trim();
                if (rawAns.isEmpty()) continue;
                String cleanAns = cleanDetokenizedText(rawAns);
                if (!aliases.contains(cleanAns)) aliases.add(cleanAns);
                if (!aliases.contains(rawAns)) aliases.add(rawAns);
            }
            if (aliases.isEmpty()) continue;

            int num = items.size() + 1;
            String key = r.path("key").asText(String.valueOf(num));
            String shortKey = key.length() > 10 ? key.substring(0, 10) : key;
            String fname = String.format(Locale.ROOT, "nq_%03d_%s.txt", num, sanitizeStem(shortKey));
            String title = "Wikipedia Passage #" + num;
            Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + ctx + "\n", StandardCharsets.UTF_8);
            docs++;
            String promptQ = "Based ONLY on the retrieved Wikipedia passages, give the exact short answer.\n"
                    + "Question: " + q;
            items.add(new MultiHopItem(
                    "nq-" + num + "-" + sanitizeStem(shortKey),
                    promptQ,
                    aliases.get(0),
                    "nq_short",
                    false,
                    List.of(fname),
                    List.of(ctx.length() > 140 ? ctx.substring(0, 140) : ctx),
                    List.of(title),
                    aliases));
        }
        return new MaterializedDataset("natural-questions", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load NewsQA ({@code lucadiliello/newsqa} {@code validation}, Trischler et al., RepL4NLP 2017) —
     * CNN news articles paired with human-written extractive questions, deduplicated to distinct articles.
     */
    public static MaterializedDataset loadNewsQa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        List<MultiHopItem> items = new ArrayList<>();
        Set<String> seenStories = new LinkedHashSet<>();
        int docs = 0;
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String q = r.path("question").asText("").trim();
            String story = r.path("context").asText("").trim();
            JsonNode ansNode = r.path("answers");
            if (q.isEmpty() || story.isEmpty() || !ansNode.isArray() || ansNode.isEmpty()) continue;
            String storyKey = story.length() > 160 ? story.substring(0, 160) : story;
            if (!seenStories.add(storyKey)) continue;

            List<String> aliases = new ArrayList<>();
            for (JsonNode a : ansNode) {
                String cleaned = a.asText("").trim().replaceAll("[,.;:]+$", "").trim();
                if (!cleaned.isEmpty() && !aliases.contains(cleaned)) aliases.add(cleaned);
            }
            if (aliases.isEmpty()) continue;

            int num = items.size() + 1;
            String key = r.path("key").asText(String.valueOf(num));
            String shortKey = key.length() > 10 ? key.substring(0, 10) : key;
            String fname = String.format(Locale.ROOT, "newsqa_%03d_%s.txt", num, sanitizeStem(shortKey));
            String title = "CNN Article #" + num;
            Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + story + "\n", StandardCharsets.UTF_8);
            docs++;
            String promptQ = "Article: " + title + "\n"
                    + "Based ONLY on " + title + ", give the concise exact answer.\n"
                    + "Question: " + q;
            items.add(new MultiHopItem(
                    "newsqa-" + num + "-" + sanitizeStem(shortKey),
                    promptQ,
                    aliases.get(0),
                    "newsqa_cnn",
                    false,
                    List.of(fname),
                    List.of(story.length() > 140 ? story.substring(0, 140) : story),
                    List.of(title),
                    aliases));
        }
        return new MaterializedDataset("newsqa", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load WikiQA ({@code microsoft/wiki_qa} {@code test}, Yang et al., EMNLP 2015) — real Bing queries
     * grouped by {@code question_id} over candidate Wikipedia sentences, materializing one Wikipedia
     * document per query and evaluating answer extraction over gold ({@code label == 1}) sentences.
     */
    public static MaterializedDataset loadWikiQa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        // Group candidate sentences by question_id while preserving document order.
        Map<String, List<JsonNode>> byQid = new LinkedHashMap<>();
        for (JsonNode r : records) {
            String qid = r.path("question_id").asText("").trim();
            if (!qid.isEmpty()) {
                byQid.computeIfAbsent(qid, k -> new ArrayList<>()).add(r);
            }
        }

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (Map.Entry<String, List<JsonNode>> entry : byQid.entrySet()) {
            if (items.size() >= maxItems) break;
            String qid = entry.getKey();
            List<JsonNode> group = entry.getValue();
            String question = group.get(0).path("question").asText("").trim();
            String docTitle = group.get(0).path("document_title").asText("Wikipedia " + qid).trim();
            List<String> goldSentences = new ArrayList<>();
            StringBuilder body = new StringBuilder();
            for (JsonNode row : group) {
                String sent = cleanDetokenizedText(row.path("answer").asText("").trim());
                if (sent.isEmpty()) continue;
                if (!body.isEmpty()) body.append("\n");
                body.append(sent);
                if (row.path("label").asInt(0) == 1) {
                    goldSentences.add(sent);
                }
            }
            if (question.isEmpty() || goldSentences.isEmpty() || body.isEmpty()) continue;

            int num = items.size() + 1;
            String fname = String.format(Locale.ROOT, "wikiqa_%03d_%s.txt", num, sanitizeStem(docTitle));
            Files.writeString(corpusDir.resolve(fname), "# " + docTitle + "\n\n" + body + "\n", StandardCharsets.UTF_8);
            docs++;
            String promptQ = "Based ONLY on the retrieved Wikipedia passages, answer concisely using the exact supporting fact.\n"
                    + "Question: " + question;
            String snippet = goldSentences.get(0);
            items.add(new MultiHopItem(
                    "wikiqa-" + num + "-" + sanitizeStem(qid),
                    promptQ,
                    goldSentences.get(0),
                    "wikiqa_fact",
                    false,
                    List.of(fname),
                    List.of(snippet.length() > 140 ? snippet.substring(0, 140) : snippet),
                    List.of(docTitle),
                    goldSentences));
        }
        return new MaterializedDataset("wikiqa", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load TyDi QA ({@code copenlu/answerable_tydiqa} {@code validation}, Clark et al., TACL 2020) —
     * multilingual extractive QA balanced across typologically diverse languages &amp; scripts
     * (Arabic, Bengali, English, Finnish, Indonesian, Korean, Russian, Swahili, Telugu, Thai).
     */
    public static MaterializedDataset loadTydiQa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        for (JsonNode r : records) {
            String q = r.path("question_text").asText("").trim();
            String doc = r.path("document_plaintext").asText("").trim();
            JsonNode ansTexts = r.path("annotations").path("answer_text");
            if (q.isEmpty() || doc.isEmpty() || !ansTexts.isArray() || ansTexts.isEmpty()) continue;
            String firstAns = ansTexts.get(0).asText("").trim();
            if (firstAns.isEmpty()) continue;
            String lang = r.path("language").asText("unknown").trim().toLowerCase(Locale.ROOT);
            buckets.computeIfAbsent(lang, k -> new ArrayList<>()).add(r);
        }
        List<JsonNode> selected = selectBalanced(records, buckets, maxItems);

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String lang = r.path("language").asText("unknown").trim().toLowerCase(Locale.ROOT);
            String q = r.path("question_text").asText("").trim();
            String doc = r.path("document_plaintext").asText("").trim();
            String title = r.path("document_title").asText("TyDi Doc #" + num).trim();
            List<String> aliases = new ArrayList<>();
            for (JsonNode a : r.path("annotations").path("answer_text")) {
                String t = a.asText("").trim();
                if (!t.isEmpty() && !aliases.contains(t)) aliases.add(t);
            }
            if (aliases.isEmpty()) continue;
            String fname = String.format(Locale.ROOT, "tydi_%03d_%s.txt", num, sanitizeStem(lang));
            Files.writeString(corpusDir.resolve(fname),
                    "# " + title + " (" + lang + ")\n\n" + doc + "\n", StandardCharsets.UTF_8);
            docs++;
            String promptQ = "Based ONLY on the retrieved passages, give the exact short answer in the same "
                    + "language and script as the question and passage.\n"
                    + "Question: " + q;
            items.add(new MultiHopItem(
                    "tydi-" + num + "-" + sanitizeStem(lang),
                    promptQ,
                    aliases.get(0),
                    "tydi_" + sanitizeStem(lang),
                    false,
                    List.of(fname),
                    List.of(doc.length() > 140 ? doc.substring(0, 140) : doc),
                    List.of(title),
                    aliases));
        }
        return new MaterializedDataset("tydiqa", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load SQuAD v1.1 ({@code rajpurkar/squad} {@code validation}, Rajpurkar et al., EMNLP 2016) —
     * deduplicated across distinct Wikipedia passages with multi-annotator gold answer aliases.
     */
    public static MaterializedDataset loadSquadV1(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        List<MultiHopItem> items = new ArrayList<>();
        Set<String> seenContexts = new LinkedHashSet<>();
        int docs = 0;
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String q = r.path("question").asText("").trim();
            String ctx = r.path("context").asText("").trim();
            JsonNode ansTexts = r.path("answers").path("text");
            if (q.isEmpty() || ctx.isEmpty() || !ansTexts.isArray() || ansTexts.isEmpty()) continue;
            if (!seenContexts.add(ctx)) continue;

            List<String> aliases = new ArrayList<>();
            for (JsonNode a : ansTexts) {
                String t = a.asText("").trim();
                if (!t.isEmpty() && !aliases.contains(t)) aliases.add(t);
            }
            if (aliases.isEmpty()) continue;

            int num = items.size() + 1;
            String id = r.path("id").asText(String.valueOf(num));
            String shortId = id.length() > 10 ? id.substring(0, 10) : id;
            String title = r.path("title").asText("Wikipedia #" + num).replace('_', ' ').trim();
            String fname = String.format(Locale.ROOT, "squad1_%03d_%s.txt", num, sanitizeStem(title));
            Files.writeString(corpusDir.resolve(fname),
                    "# " + title + " (Section " + num + ")\n\n" + ctx + "\n", StandardCharsets.UTF_8);
            docs++;
            String promptQ = "Based ONLY on the retrieved Wikipedia passages, give the exact short answer.\n"
                    + "Question: " + q;
            items.add(new MultiHopItem(
                    "squad1-" + num + "-" + sanitizeStem(shortId),
                    promptQ,
                    aliases.get(0),
                    "squad1_span",
                    false,
                    List.of(fname),
                    List.of(ctx.length() > 140 ? ctx.substring(0, 140) : ctx),
                    List.of(title),
                    aliases));
        }
        return new MaterializedDataset("squadv1", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load QASC ({@code allenai/qasc} {@code validation}, Khot et al., AAAI 2020) — 2-hop scientific
     * fact composition over 8 multiple-choice options ({@code A}–{@code H}), materializing {@code fact1}
     * and {@code fact2} as separate corpus documents so retrieval must compose both hops.
     */
    public static MaterializedDataset loadQasc(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        List<MultiHopItem> items = new ArrayList<>();
        Map<String, String> factToFile = new LinkedHashMap<>();
        int factCounter = 0;
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String q = r.path("question").asText("").trim();
            String ansKey = r.path("answerKey").asText("").trim().toUpperCase(Locale.ROOT);
            String fact1 = r.path("fact1").asText("").trim();
            String fact2 = r.path("fact2").asText("").trim();
            JsonNode labels = r.path("choices").path("label");
            JsonNode texts = r.path("choices").path("text");
            if (q.isEmpty() || ansKey.isEmpty() || fact1.isEmpty() || fact2.isEmpty()
                    || !labels.isArray() || !texts.isArray()) continue;

            StringBuilder optionsBuf = new StringBuilder();
            String ansText = "";
            for (int i = 0; i < Math.min(labels.size(), texts.size()); i++) {
                String lbl = labels.get(i).asText("").trim().toUpperCase(Locale.ROOT);
                String txt = texts.get(i).asText("").trim();
                optionsBuf.append(lbl).append(") ").append(txt).append("\n");
                if (lbl.equals(ansKey)) ansText = txt;
            }
            if (ansText.isEmpty()) continue;

            List<String> goldFiles = new ArrayList<>();
            List<String> goldTitles = new ArrayList<>();
            for (String fact : List.of(fact1, fact2)) {
                String key = fact.toLowerCase(Locale.ROOT);
                String fname = factToFile.get(key);
                if (fname == null) {
                    factCounter++;
                    fname = String.format(Locale.ROOT, "qasc_fact_%03d.txt", factCounter);
                    Files.writeString(corpusDir.resolve(fname),
                            "# Science Fact #" + factCounter + "\n\n" + fact + "\n", StandardCharsets.UTF_8);
                    factToFile.put(key, fname);
                }
                if (!goldFiles.contains(fname)) {
                    goldFiles.add(fname);
                    goldTitles.add(fname);
                }
            }
            int num = items.size() + 1;
            String id = r.path("id").asText(String.valueOf(num));
            String shortId = id.length() > 10 ? id.substring(0, 10) : id;
            String promptQ = "Based ONLY on the retrieved science facts, choose the single best option letter (A-H).\n"
                    + "Question: " + q + "\nOptions:\n" + optionsBuf;
            List<String> aliases = List.of(ansKey, ansKey + ")", ansText);
            items.add(new MultiHopItem(
                    "qasc-" + num + "-" + sanitizeStem(shortId),
                    promptQ,
                    ansKey,
                    "qasc_2hop",
                    false,
                    goldFiles,
                    List.of(fact1, fact2),
                    goldTitles,
                    aliases));
        }
        return new MaterializedDataset("qasc", List.copyOf(items), corpusDir, factToFile.size());
    }

    /**
     * Load LegalBench MAUD ({@code nguha/legalbench}
     * {@code maud_accuracy_of_fundamental_target_rws_bringdown_standard}, Wang et al. EMNLP 2023 /
     * Guha et al. NeurIPS 2023) — M&amp;A merger agreement fundamental representation bring-down
     * standard classification balanced across options {@code A}, {@code B}, and {@code C}.
     */
    public static MaterializedDataset loadLegalBenchMaud(Path jsonPath, Path corpusDir, int limit)
            throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("A", new ArrayList<>());
        buckets.put("B", new ArrayList<>());
        for (JsonNode r : records) {
            String text = r.path("text").asText("").trim();
            String ans = r.path("answer").asText("").trim().toUpperCase(Locale.ROOT);
            if (text.isEmpty() || !buckets.containsKey(ans)) continue;
            buckets.get(ans).add(r);
        }
        List<JsonNode> selected = selectBalanced(records, buckets, maxItems);

        Map<String, String> optionTexts = Map.of(
                "A", "At Closing Only",
                "B", "At Signing & At Closing");
        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String idx = r.path("index").asText(String.valueOf(num));
            String text = r.path("text").asText("").trim();
            String ans = r.path("answer").asText("").trim().toUpperCase(Locale.ROOT);
            int idxNum = idx.matches("[0-9]+") ? Integer.parseInt(idx) : num;
            String agmtCode = String.format(Locale.ROOT, "MAUD-AGMT-%03d", idxNum);
            String fname = String.format(Locale.ROOT, "lb_maud_%03d_%s.txt", num, sanitizeStem(idx));
            String title = "Merger Agreement " + agmtCode;
            Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + text + "\n", StandardCharsets.UTF_8);
            docs++;
            String promptQ = "Document: " + title + "\n"
                    + "Based ONLY on " + title + ", when are representations and warranties required to be made "
                    + "according to the bring down provision? Reply with ONLY the option letter (A or B).\n"
                    + "Options:\n"
                    + "A) At Closing Only\n"
                    + "B) At Signing & At Closing";
            items.add(new MultiHopItem(
                    "lbmaud-" + num + "-" + sanitizeStem(idx),
                    promptQ,
                    ans,
                    "maud_" + ans.toLowerCase(Locale.ROOT),
                    false,
                    List.of(fname),
                    List.of(text.length() > 140 ? text.substring(0, 140) : text),
                    List.of(title),
                    List.of(ans, ans + ")", "Option " + ans, optionTexts.getOrDefault(ans, ans))));
        }
        return new MaterializedDataset("legalbench-maud", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load RACE-High ({@code ehovy/race} {@code high} {@code test}, Lai et al., EMNLP 2017) —
     * high-school English reading comprehension exams deduplicated to distinct passages with 4-way
     * multiple-choice answers ({@code A}–{@code D}).
     */
    public static MaterializedDataset loadRace(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        List<MultiHopItem> items = new ArrayList<>();
        Set<String> seenArticles = new LinkedHashSet<>();
        int docs = 0;
        String[] letters = {"A", "B", "C", "D"};
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String exampleId = r.path("example_id").asText("").trim();
            String article = r.path("article").asText("").trim();
            String q = r.path("question").asText("").trim();
            String ans = r.path("answer").asText("").trim().toUpperCase(Locale.ROOT);
            JsonNode optsNode = r.path("options");
            if (article.isEmpty() || q.isEmpty() || ans.isEmpty() || !optsNode.isArray() || optsNode.size() < 4) {
                continue;
            }
            if (!seenArticles.add(exampleId.isEmpty() ? article : exampleId)) continue;

            int num = items.size() + 1;
            String stem = sanitizeStem(exampleId.replace(".txt", ""));
            if (stem.isEmpty()) stem = "art" + num;
            String fname = String.format(Locale.ROOT, "race_%03d_%s.txt", num, stem);
            String title = "Reading Passage #" + num + " (" + stem + ")";
            Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + article + "\n", StandardCharsets.UTF_8);
            docs++;

            StringBuilder optBuf = new StringBuilder();
            String ansText = "";
            for (int i = 0; i < Math.min(4, optsNode.size()); i++) {
                String t = optsNode.get(i).asText("").trim();
                optBuf.append(letters[i]).append(") ").append(t).append("\n");
                if (letters[i].equals(ans)) ansText = t;
            }
            String promptQ = "Document: " + title + "\n"
                    + "Based ONLY on " + title + ", choose the single best option letter (A, B, C, or D).\n"
                    + "Question: " + q + "\nOptions:\n" + optBuf;
            List<String> aliases = ansText.isEmpty()
                    ? List.of(ans, ans + ")")
                    : List.of(ans, ans + ")", ansText);
            items.add(new MultiHopItem(
                    "race-" + num + "-" + stem,
                    promptQ,
                    ans,
                    "race_high",
                    false,
                    List.of(fname),
                    List.of(article.length() > 140 ? article.substring(0, 140) : article),
                    List.of(title),
                    aliases));
        }
        return new MaterializedDataset("race", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Download 1 distinct topic row per language across all 12 XQuAD languages ({@code google/xquad},
     * Artetxe et al., ACL 2020) using staggered offsets ({@code langIdx * 80}) so every language covers
     * a completely different Wikipedia passage (zero cross-language leakage).
     */
    public static void ensureXquadDownloaded(Path cacheJsonPath) throws IOException {
        if (Files.isRegularFile(cacheJsonPath) && Files.size(cacheJsonPath) > 0) {
            return;
        }
        if (cacheJsonPath.getParent() != null) {
            Files.createDirectories(cacheJsonPath.getParent());
        }
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        ArrayNode combined = MAPPER.createArrayNode();
        for (int i = 0; i < XQUAD_LANGUAGES.size(); i++) {
            String lang = XQUAD_LANGUAGES.get(i);
            int offset = i * 80;
            String url = String.format(Locale.ROOT, XQUAD_ROW_URL_TEMPLATE, lang, offset);
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("User-Agent", "KompileEval/1.0 (https://github.com/GetKompile/kompile)")
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build();
            try {
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IOException("HTTP " + resp.statusCode() + " fetching XQuAD " + lang + ": " + url);
                }
                JsonNode rows = MAPPER.readTree(resp.body()).path("rows");
                if (rows.isArray() && !rows.isEmpty()) {
                    JsonNode row = rows.get(0).path("row");
                    ObjectNode entry = row.deepCopy();
                    entry.put("language", lang);
                    combined.add(entry);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted fetching XQuAD " + lang, e);
            }
        }
        Files.writeString(cacheJsonPath, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(combined), StandardCharsets.UTF_8);
    }

    /**
     * Load XQuAD 12-language multilingual extractive QA ({@code google/xquad}, Artetxe et al., ACL 2020)
     * spanning Arabic, German, Greek, English, Spanish, Hindi (Devanagari), Romanian, Russian (Cyrillic),
     * Thai, Turkish, Vietnamese, and Chinese (Han) with distinct passages per language.
     */
    public static MaterializedDataset loadXquad(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String lang = r.path("language").asText("en").trim().toLowerCase(Locale.ROOT);
            String id = r.path("id").asText(String.valueOf(items.size() + 1)).trim();
            String context = r.path("context").asText("").trim();
            String q = r.path("question").asText("").trim();
            JsonNode texts = r.path("answers").path("text");
            if (context.isEmpty() || q.isEmpty() || !texts.isArray() || texts.isEmpty()) continue;

            List<String> aliases = new ArrayList<>();
            for (JsonNode t : texts) {
                String val = t.asText("").trim();
                if (!val.isEmpty() && !aliases.contains(val)) aliases.add(val);
            }
            if (aliases.isEmpty()) continue;

            int num = items.size() + 1;
            String fname = String.format(Locale.ROOT, "xquad_%03d_%s.txt", num, sanitizeStem(lang));
            String title = "XQuAD-" + lang.toUpperCase(Locale.ROOT) + "-" + num;
            Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + context + "\n", StandardCharsets.UTF_8);
            docs++;
            items.add(new MultiHopItem(
                    "xquad-" + num + "-" + sanitizeStem(lang),
                    q,
                    aliases.get(0),
                    "xquad_" + lang,
                    false,
                    List.of(fname),
                    List.of(context.length() > 140 ? context.substring(0, 140) : context),
                    List.of(title),
                    List.copyOf(aliases)));
        }
        return new MaterializedDataset("xquad", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load OpenBookQA ({@code allenai/openbookqa} {@code additional} {@code test}, Mihaylov et al.,
     * EMNLP 2018) — elementary science open-book QA pairing each 4-choice question with its gold
     * open-book science fact document ({@code fact1}).
     */
    public static MaterializedDataset loadOpenBookQa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String id = r.path("id").asText(String.valueOf(items.size() + 1)).trim();
            String stemQ = r.path("question_stem").asText("").trim();
            String ans = r.path("answerKey").asText("").trim().toUpperCase(Locale.ROOT);
            String fact1 = r.path("fact1").asText("").trim();
            JsonNode labels = r.path("choices").path("label");
            JsonNode texts = r.path("choices").path("text");
            if (stemQ.isEmpty() || ans.isEmpty() || fact1.isEmpty()
                    || !labels.isArray() || !texts.isArray() || labels.size() != texts.size()) {
                continue;
            }
            int num = items.size() + 1;
            String fname = String.format(Locale.ROOT, "obqa_%03d_%s.txt", num, sanitizeStem(id));
            String title = "Science Fact " + sanitizeStem(id);
            Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + fact1 + "\n", StandardCharsets.UTF_8);
            docs++;

            StringBuilder optBuf = new StringBuilder();
            String ansText = "";
            for (int i = 0; i < labels.size(); i++) {
                String lbl = labels.get(i).asText("").trim().toUpperCase(Locale.ROOT);
                String txt = texts.get(i).asText("").trim();
                optBuf.append(lbl).append(") ").append(txt).append("\n");
                if (lbl.equals(ans)) ansText = txt;
            }
            String promptQ = stemQ + "\nOptions:\n" + optBuf
                    + "Reply with ONLY the option letter (A, B, C, or D).";
            List<String> aliases = ansText.isEmpty()
                    ? List.of(ans, ans + ")")
                    : List.of(ans, ans + ")", ansText);
            items.add(new MultiHopItem(
                    "obqa-" + num + "-" + sanitizeStem(id),
                    promptQ,
                    ans,
                    "openbookqa",
                    false,
                    List.of(fname),
                    List.of(fact1),
                    List.of(title),
                    aliases));
        }
        return new MaterializedDataset("openbookqa", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load Bamboogle ({@code chiayewken/bamboogle}, Press et al., EMNLP 2023 "Measuring and Narrowing
     * the Compositionality Gap in Language Models") — 2-hop compositional multi-hop questions paired
     * with live Wikipedia articles fetched via pure-Java Wikipedia Search + Extracts API (cached under
     * {@code wikiCacheDir}; supports offline pre-populated {@code docs} arrays for unit tests).
     */
    public static MaterializedDataset loadBamboogle(
            Path jsonPath, Path corpusDir, Path wikiCacheDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        Files.createDirectories(wikiCacheDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        List<MultiHopItem> items = new ArrayList<>();
        Map<String, String> titleToFile = new LinkedHashMap<>();
        int docs = 0;
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String q = r.path("Question").asText(r.path("question").asText("")).trim();
            String ans = r.path("Answer").asText(r.path("answer").asText("")).trim();
            if (q.isEmpty() || ans.isEmpty()) continue;

            int num = items.size() + 1;
            List<String> goldFiles = new ArrayList<>();
            List<String> goldTitles = new ArrayList<>();
            List<String> snippets = new ArrayList<>();

            JsonNode inlineDocs = r.path("docs");
            if (inlineDocs.isArray() && !inlineDocs.isEmpty()) {
                int di = 0;
                for (JsonNode d : inlineDocs) {
                    String title = d.path("title").asText("Doc-" + num + "-" + (++di)).trim();
                    String text = d.path("text").asText("").trim();
                    if (text.isEmpty()) continue;
                    String fname = String.format(Locale.ROOT, "bamboogle_%03d_%s.txt", num, sanitizeStem(title));
                    Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + text + "\n", StandardCharsets.UTF_8);
                    docs++;
                    goldFiles.add(fname);
                    goldTitles.add(title);
                    snippets.add(text.length() > 140 ? text.substring(0, 140) : text);
                }
            } else {
                LinkedHashSet<String> candidateTitles = new LinkedHashSet<>();
                candidateTitles.addAll(searchWikipediaTitles(q, 3));
                for (String title : candidateTitles) {
                    String fname = materializeWikiArticle("bamboogle", title, wikiCacheDir, corpusDir, titleToFile);
                    if (fname != null) {
                        if (!goldFiles.contains(fname)) {
                            goldFiles.add(fname);
                            goldTitles.add(title);
                            String body = Files.readString(corpusDir.resolve(fname), StandardCharsets.UTF_8);
                            snippets.add(body.length() > 140 ? body.substring(0, 140) : body);
                        }
                    }
                }
                docs = titleToFile.size();
            }
            if (goldFiles.isEmpty()) continue;
            items.add(new MultiHopItem(
                    "bamboogle-" + num,
                    q,
                    ans,
                    "bamboogle_2hop",
                    false,
                    List.copyOf(goldFiles),
                    List.copyOf(snippets),
                    List.copyOf(goldTitles),
                    List.of(ans)));
        }
        return new MaterializedDataset("bamboogle", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Download staggered slices of PopQA ({@code akariasai/PopQA}, Mallen et al., ACL 2023) across
     * all relation types (offsets 0..10800 step 900) so the cached file spans diverse Wikidata
     * predicates and long-tail low-popularity entities.
     */
    public static void ensurePopQaDownloaded(Path cacheJsonPath) throws IOException {
        ensureStaggeredHfRowsDownloaded(cacheJsonPath, POPQA_ROW_URL_TEMPLATE, 12, 900);
    }

    /**
     * Download staggered slices of Financial-QA-10K ({@code virattt/financial-qa-10K}) across
     * 12 distinct S&amp;P 500 companies' 2023 SEC 10-K filings (offsets 0..5500 step 500).
     */
    public static void ensureFinancialQa10kDownloaded(Path cacheJsonPath) throws IOException {
        ensureStaggeredHfRowsDownloaded(cacheJsonPath, FINANCIAL_QA_10K_URL_TEMPLATE, 12, 500);
    }

    /**
     * Download balanced Yes + No slices of LegalBench {@code cuad_governing_law}
     * ({@code nguha/legalbench}) into a single cached JSON array.
     */
    public static void ensureLegalBenchCuadLawDownloaded(Path cacheJsonPath) throws IOException {
        ensureMultiUrlHfRowsDownloaded(cacheJsonPath, List.of(LEGALBENCH_CUAD_LAW_YES_URL, LEGALBENCH_CUAD_LAW_NO_URL));
    }

    /** Download balanced slices of LegalBench {@code corporate_lobbying} (Congressional bills + SEC 10-K profiles). */
    public static void ensureLegalBenchLobbyingDownloaded(Path cacheJsonPath) throws IOException {
        ensureMultiUrlHfRowsDownloaded(cacheJsonPath, List.of(LEGALBENCH_LOBBYING_A_URL, LEGALBENCH_LOBBYING_B_URL));
    }

    /** Download balanced Yes + No slices of LegalBench {@code cuad_anti-assignment}. */
    public static void ensureLegalBenchCuadAssignDownloaded(Path cacheJsonPath) throws IOException {
        ensureMultiUrlHfRowsDownloaded(cacheJsonPath, List.of(LEGALBENCH_CUAD_ASSIGN_YES_URL, LEGALBENCH_CUAD_ASSIGN_NO_URL));
    }

    /** Download 12 staggered slices of KorQuAD v1.0 ({@code KorQuAD/squad_kor_v1}) across distinct Korean Wikipedia articles. */
    public static void ensureKorQuadDownloaded(Path cacheJsonPath) throws IOException {
        ensureStaggeredHfRowsDownloaded(cacheJsonPath, KORQUAD_ROW_URL_TEMPLATE, 12, 400);
    }

    /** Download 12 staggered slices of CMRC 2018 ({@code hfl/cmrc2018}) across distinct Chinese Wikipedia articles. */
    public static void ensureCmrc2018Downloaded(Path cacheJsonPath) throws IOException {
        ensureStaggeredHfRowsDownloaded(cacheJsonPath, CMRC2018_ROW_URL_TEMPLATE, 12, 250);
    }

    private static void ensureMultiUrlHfRowsDownloaded(Path cacheJsonPath, List<String> urls) throws IOException {
        if (Files.isRegularFile(cacheJsonPath) && Files.size(cacheJsonPath) > 0) {
            return;
        }
        if (cacheJsonPath.getParent() != null) {
            Files.createDirectories(cacheJsonPath.getParent());
        }
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        ArrayNode combined = MAPPER.createArrayNode();
        for (String url : urls) {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("User-Agent", "KompileEval/1.0 (https://github.com/GetKompile/kompile)")
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build();
            try {
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IOException("HTTP " + resp.statusCode() + " fetching " + url);
                }
                JsonNode rows = MAPPER.readTree(resp.body()).path("rows");
                if (rows.isArray()) {
                    for (JsonNode w : rows) {
                        JsonNode r = w.path("row");
                        if (r.isObject()) combined.add(r);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted fetching " + url, e);
            }
        }
        Files.writeString(cacheJsonPath, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(combined), StandardCharsets.UTF_8);
    }

    private static void ensureStaggeredHfRowsDownloaded(
            Path cacheJsonPath, String urlTemplate, int buckets, int step) throws IOException {
        if (Files.isRegularFile(cacheJsonPath) && Files.size(cacheJsonPath) > 0) {
            return;
        }
        if (cacheJsonPath.getParent() != null) {
            Files.createDirectories(cacheJsonPath.getParent());
        }
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        ArrayNode combined = MAPPER.createArrayNode();
        for (int i = 0; i < buckets; i++) {
            int offset = i * step;
            String url = String.format(Locale.ROOT, urlTemplate, offset);
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("User-Agent", "KompileEval/1.0 (https://github.com/GetKompile/kompile)")
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build();
            try {
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IOException("HTTP " + resp.statusCode() + " fetching " + url);
                }
                JsonNode rows = MAPPER.readTree(resp.body()).path("rows");
                if (rows.isArray()) {
                    for (JsonNode w : rows) {
                        JsonNode r = w.path("row");
                        if (r.isObject()) combined.add(r);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted fetching " + url, e);
            }
        }
        Files.writeString(cacheJsonPath, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(combined), StandardCharsets.UTF_8);
    }

    /**
     * Load PopQA ({@code akariasai/PopQA}, Mallen et al., ACL 2023) — long-tail entity QA sampling
     * low-popularity entities across diverse Wikidata relation types and pairing each question with
     * its exact Wikipedia article ({@code s_wiki_title}, fetched in pure Java and cached under
     * {@code wikiCacheDir}; supports inline {@code context} for offline unit tests).
     */
    public static MaterializedDataset loadPopQa(
            Path jsonPath, Path corpusDir, Path wikiCacheDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        Files.createDirectories(wikiCacheDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        // Group by relation type and sort each bucket by ascending entity popularity (long-tail first).
        Map<String, List<JsonNode>> byProp = new LinkedHashMap<>();
        for (JsonNode r : records) {
            String q = r.path("question").asText("").trim();
            String obj = r.path("obj").asText("").trim();
            String wiki = r.path("s_wiki_title").asText("").trim();
            if (q.isEmpty() || obj.isEmpty() || (wiki.isEmpty() && r.path("context").asText("").isBlank())) {
                continue;
            }
            String prop = r.path("prop").asText("general").trim().toLowerCase(Locale.ROOT);
            byProp.computeIfAbsent(prop, k -> new ArrayList<>()).add(r);
        }
        for (List<JsonNode> list : byProp.values()) {
            list.sort(Comparator.comparingLong(n -> n.path("s_pop").asLong(Long.MAX_VALUE)));
        }
        List<JsonNode> ordered = selectBalanced(records, byProp, maxItems * 3);

        List<MultiHopItem> items = new ArrayList<>();
        Map<String, String> titleToFile = new LinkedHashMap<>();
        Set<String> seenTitles = new LinkedHashSet<>();
        int docs = 0;
        for (JsonNode r : ordered) {
            if (items.size() >= maxItems) break;
            String q = r.path("question").asText("").trim();
            String obj = r.path("obj").asText("").trim();
            String prop = r.path("prop").asText("general").trim().toLowerCase(Locale.ROOT);
            String wikiTitle = r.path("s_wiki_title").asText(r.path("subj").asText("")).trim();
            String inlineCtx = r.path("context").asText("").trim();
            if (wikiTitle.isEmpty() || !seenTitles.add(wikiTitle.toLowerCase(Locale.ROOT))) continue;

            String fname;
            String snippet;
            if (!inlineCtx.isEmpty()) {
                fname = String.format(Locale.ROOT, "popqa_%03d_%s.txt", items.size() + 1, sanitizeStem(wikiTitle));
                Files.writeString(corpusDir.resolve(fname), "# " + wikiTitle + "\n\n" + inlineCtx + "\n", StandardCharsets.UTF_8);
                docs++;
                snippet = inlineCtx.length() > 140 ? inlineCtx.substring(0, 140) : inlineCtx;
            } else {
                fname = materializeWikiArticle("popqa", wikiTitle, wikiCacheDir, corpusDir, titleToFile);
                if (fname == null) continue;
                docs = titleToFile.size();
                String body = Files.readString(corpusDir.resolve(fname), StandardCharsets.UTF_8);
                snippet = body.length() > 140 ? body.substring(0, 140) : body;
            }

            List<String> aliases = new ArrayList<>();
            aliases.add(obj);
            String possibleStr = r.path("possible_answers").asText("").trim();
            if (possibleStr.startsWith("[")) {
                try {
                    JsonNode arr = MAPPER.readTree(possibleStr);
                    if (arr.isArray()) {
                        for (JsonNode a : arr) {
                            String v = a.asText("").trim();
                            if (!v.isEmpty() && !aliases.contains(v)) aliases.add(v);
                        }
                    }
                } catch (IOException ignored) {
                    // Fallback to obj only.
                }
            }
            int num = items.size() + 1;
            items.add(new MultiHopItem(
                    "popqa-" + num + "-" + sanitizeStem(prop),
                    q,
                    obj,
                    "popqa_" + sanitizeStem(prop),
                    false,
                    List.of(fname),
                    List.of(snippet),
                    List.of(wikiTitle),
                    List.copyOf(aliases)));
        }
        return new MaterializedDataset("popqa", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load Financial-QA-10K ({@code virattt/financial-qa-10K}) — enterprise SEC 10-K filing QA
     * deduplicated across distinct company tickers, preferring quantitative / filing-specific rows.
     */
    public static MaterializedDataset loadFinancialQa10k(Path jsonPath, Path corpusDir, int limit)
            throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        // Group by ticker and prefer rows containing quantitative/specific figures in context.
        Map<String, List<JsonNode>> byTicker = new LinkedHashMap<>();
        for (JsonNode r : records) {
            String q = r.path("question").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            String ctx = r.path("context").asText("").trim();
            String ticker = r.path("ticker").asText("").trim().toUpperCase(Locale.ROOT);
            if (q.isEmpty() || ans.isEmpty() || ctx.isEmpty()) continue;
            byTicker.computeIfAbsent(ticker.isEmpty() ? "SEC" : ticker, k -> new ArrayList<>()).add(r);
        }
        for (List<JsonNode> list : byTicker.values()) {
            list.sort((a, b) -> Boolean.compare(
                    !b.path("context").asText("").matches(".*[0-9].*"),
                    !a.path("context").asText("").matches(".*[0-9].*")));
        }
        List<JsonNode> selected = selectBalanced(records, byTicker, maxItems);

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String q = r.path("question").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            String ctx = r.path("context").asText("").trim();
            String ticker = r.path("ticker").asText("SEC").trim().toUpperCase(Locale.ROOT);
            String filing = r.path("filing").asText("10K").trim();
            String docCode = String.format(Locale.ROOT, "SEC10K-%s-%03d", sanitizeStem(ticker).toUpperCase(Locale.ROOT), num);
            String fname = String.format(Locale.ROOT, "fin10k_%03d_%s.txt", num, sanitizeStem(ticker));
            String title = ticker + " " + filing + " Filing (" + docCode + ")";
            Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + ctx + "\n", StandardCharsets.UTF_8);
            docs++;
            String promptQ = "Document: " + title + "\n"
                    + "Based ONLY on " + title + ", answer concisely: " + q;
            items.add(new MultiHopItem(
                    "fin10k-" + num + "-" + sanitizeStem(ticker),
                    promptQ,
                    ans,
                    "sec_10k",
                    false,
                    List.of(fname),
                    List.of(ctx.length() > 140 ? ctx.substring(0, 140) : ctx),
                    List.of(title),
                    List.of(ans)));
        }
        return new MaterializedDataset("financial-qa-10k", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load LexGLUE CaseHOLD ({@code coastalcph/lex_glue} {@code case_hold} {@code test}, Chalkidis
     * et al., ACL 2022) — U.S. judicial opinion legal holding identification (5-way multiple choice
     * {@code A}–{@code E}) with unique alphanumeric opinion IDs ({@code CASEHOLD-OPN-NNN}).
     */
    public static MaterializedDataset loadLexGlueCaseHold(Path jsonPath, Path corpusDir, int limit)
            throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        String[] letters = {"A", "B", "C", "D", "E"};
        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String ctx = r.path("context").asText("").trim();
            JsonNode endings = r.path("endings");
            int label = r.path("label").asInt(-1);
            if (ctx.isEmpty() || !endings.isArray() || endings.size() < 5 || label < 0 || label >= 5) {
                continue;
            }
            int num = items.size() + 1;
            String opCode = String.format(Locale.ROOT, "CASEHOLD-OPN-%03d", num);
            String fname = String.format(Locale.ROOT, "casehold_%03d.txt", num);
            String title = "Judicial Opinion " + opCode;
            Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + ctx + "\n", StandardCharsets.UTF_8);
            docs++;

            StringBuilder optBuf = new StringBuilder();
            String ansLetter = letters[label];
            String ansText = "";
            for (int i = 0; i < 5; i++) {
                String t = endings.get(i).asText("").trim();
                optBuf.append(letters[i]).append(") ").append(t).append("\n");
                if (i == label) ansText = t;
            }
            String promptQ = "Document: " + title + "\n"
                    + "Based ONLY on " + title + ", which candidate legal holding best fills the <HOLDING> "
                    + "placeholder in the cited case? Reply with ONLY the option letter (A, B, C, D, or E).\n"
                    + "Options:\n" + optBuf;
            List<String> aliases = ansText.isEmpty()
                    ? List.of(ansLetter, ansLetter + ")")
                    : List.of(ansLetter, ansLetter + ")", ansText);
            items.add(new MultiHopItem(
                    "casehold-" + num,
                    promptQ,
                    ansLetter,
                    "casehold",
                    false,
                    List.of(fname),
                    List.of(ctx.length() > 140 ? ctx.substring(0, 140) : ctx),
                    List.of(title),
                    aliases));
        }
        return new MaterializedDataset("lexglue-casehold", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load LegalBench CUAD Governing Law ({@code nguha/legalbench} {@code cuad_governing_law},
     * Hendrycks et al., NeurIPS 2021 / Guha et al., NeurIPS 2023) — balanced {@code Yes}/{@code No}
     * governing-law clause verification across real SEC EDGAR commercial contracts.
     */
    public static MaterializedDataset loadLegalBenchCuadLaw(Path jsonPath, Path corpusDir, int limit)
            throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("Yes", new ArrayList<>());
        buckets.put("No", new ArrayList<>());
        for (JsonNode r : records) {
            String text = r.path("text").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            if (text.isEmpty() || !buckets.containsKey(ans)) continue;
            buckets.get(ans).add(r);
        }
        List<JsonNode> selected = selectBalanced(records, buckets, maxItems);

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String text = r.path("text").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            String docName = r.path("document_name").asText("Contract-" + num).trim();
            String cleanName = docName.replaceAll("\\.(pdf|PDF|txt|TXT)$", "");
            String code = String.format(Locale.ROOT, "CUAD-LAW-%03d", num);
            String fname = String.format(Locale.ROOT, "cuad_law_%03d_%s.txt", num, sanitizeStem(cleanName));
            String title = cleanName + " (" + code + ")";
            Files.writeString(corpusDir.resolve(fname), "# Contract: " + title + "\n\n" + text + "\n", StandardCharsets.UTF_8);
            docs++;
            String promptQ = "Contract: " + title + "\n"
                    + "Question: Based ONLY on Contract " + title + ", does this contract clause specify the "
                    + "state or country's law that governs the interpretation of the contract? Reply with ONLY Yes or No.";
            items.add(new MultiHopItem(
                    "cuadlaw-" + num + "-" + ans.toLowerCase(Locale.ROOT),
                    promptQ,
                    ans,
                    "cuad_law_" + ans.toLowerCase(Locale.ROOT),
                    false,
                    List.of(fname),
                    List.of(text.length() > 140 ? text.substring(0, 140) : text),
                    List.of(title),
                    List.of(ans)));
        }
        return new MaterializedDataset("legalbench-cuad-law", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load LegalBench Corporate Lobbying ({@code nguha/legalbench} {@code corporate_lobbying},
     * Lippi et al. / Guha et al., NeurIPS 2023) — 2-document cross-corpus enterprise regulatory
     * impact classification pairing a U.S. Congressional bill summary document with a public
     * company's SEC 10-K business description document (balanced {@code Yes}/{@code No}).
     */
    public static MaterializedDataset loadLegalBenchLobbying(Path jsonPath, Path corpusDir, int limit)
            throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("Yes", new ArrayList<>());
        buckets.put("No", new ArrayList<>());
        for (JsonNode r : records) {
            String bill = r.path("bill_summary").asText("").trim();
            String co = r.path("company_description").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            if (bill.isEmpty() || co.isEmpty() || !buckets.containsKey(ans)) continue;
            buckets.get(ans).add(r);
        }
        List<JsonNode> selected = selectBalanced(records, buckets, maxItems);

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String billTitle = r.path("bill_title").asText("").trim();
            String billSummary = r.path("bill_summary").asText("").trim();
            String coName = r.path("company_name").asText("Company-" + num).trim();
            String coDesc = r.path("company_description").asText("").trim();
            String ans = r.path("answer").asText("").trim();

            String billCode = String.format(Locale.ROOT, "LOBBY-BILL-%03d", num);
            String coCode = String.format(Locale.ROOT, "LOBBY-CO-%03d", num);
            String billFile = String.format(Locale.ROOT, "lobby_bill_%03d.txt", num);
            String coFile = String.format(Locale.ROOT, "lobby_co_%03d_%s.txt", num, sanitizeStem(coName));
            String billHeading = "Congressional Bill " + billCode + (billTitle.isEmpty() ? "" : ": " + billTitle);
            String coHeading = "Company Profile " + coCode + ": " + coName;

            Files.writeString(corpusDir.resolve(billFile), "# " + billHeading + "\n\n" + billSummary + "\n", StandardCharsets.UTF_8);
            Files.writeString(corpusDir.resolve(coFile), "# " + coHeading + "\n\n" + coDesc + "\n", StandardCharsets.UTF_8);
            docs += 2;

            String promptQ = "Question: Based ONLY on " + billCode + " and " + coCode + " (" + coName
                    + "), is this proposed Congressional bill relevant to " + coName
                    + "'s business? Reply with ONLY Yes or No.";
            items.add(new MultiHopItem(
                    "lobby-" + num + "-" + ans.toLowerCase(Locale.ROOT),
                    promptQ,
                    ans,
                    "lobby_" + ans.toLowerCase(Locale.ROOT),
                    false,
                    List.of(billFile, coFile),
                    List.of(
                            billSummary.length() > 140 ? billSummary.substring(0, 140) : billSummary,
                            coDesc.length() > 140 ? coDesc.substring(0, 140) : coDesc),
                    List.of(billHeading, coHeading),
                    List.of(ans)));
        }
        return new MaterializedDataset("legalbench-lobbying", List.copyOf(items), corpusDir, docs);
    }

    private static final List<String> LEDGAR_DEFAULT_LABELS = List.of(
            "Adjustments", "Agreements", "Amendments", "Anti-Corruption Laws", "Applicable Laws",
            "Approvals", "Arbitration", "Assignments", "Assigns", "Authority",
            "Authorizations", "Base Salary", "Benefits", "Binding Effects", "Books",
            "Brokers", "Capitalization", "Change In Control", "Closings", "Compliance With Laws",
            "Confidentiality", "Consent To Jurisdiction", "Consents", "Construction", "Cooperation",
            "Costs", "Counterparts", "Death", "Defined Terms", "Definitions",
            "Disability", "Disclosures", "Duties", "Effective Dates", "Effectiveness",
            "Employment", "Enforceability", "Enforcements", "Entire Agreements", "Erisa",
            "Existence", "Expenses", "Fees", "Financial Statements", "Forfeitures",
            "Further Assurances", "General", "Governing Laws", "Headings", "Indemnifications",
            "Indemnity", "Insurances", "Integration", "Intellectual Property", "Interests",
            "Interpretations", "Jurisdictions", "Liens", "Litigations", "Miscellaneous",
            "Modifications", "No Conflicts", "No Defaults", "No Waivers", "Non-Disparagement",
            "Notices", "Organizations", "Participations", "Payments", "Positions",
            "Powers", "Publicity", "Qualifications", "Records", "Releases",
            "Remedies", "Representations", "Sales", "Sanctions", "Severability",
            "Solvency", "Specific Performance", "Submission To Jurisdiction", "Subsidiaries", "Successors",
            "Survival", "Tax Withholdings", "Taxes", "Terminations", "Terms",
            "Titles", "Transactions With Affiliates", "Use Of Proceeds", "Vacations", "Venues",
            "Vesting", "Waiver Of Jury Trials", "Waivers", "Warranties", "Withholdings");

    /**
     * Load LexGLUE LEDGAR ({@code coastalcph/lex_glue} {@code ledgar} {@code test}, Tuggener et al.,
     * LREC 2020 / Chalkidis et al., ACL 2022) — SEC EDGAR commercial contract provision classification
     * across 100 official clause categories (5-way multiple choice {@code A}–{@code E} with distinct
     * clause categories per item and unique {@code LEDGAR-CL-NNN} identifiers).
     */
    public static MaterializedDataset loadLexGlueLedgar(Path jsonPath, Path corpusDir, int limit)
            throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<String> labelNames = new ArrayList<>();
        JsonNode features = root.path("features");
        if (features.isArray()) {
            for (JsonNode f : features) {
                if ("label".equals(f.path("name").asText())) {
                    JsonNode names = f.path("type").path("names");
                    if (names.isArray()) {
                        for (JsonNode n : names) labelNames.add(n.asText());
                    }
                }
            }
        }
        if (labelNames.isEmpty()) labelNames.addAll(LEDGAR_DEFAULT_LABELS);

        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;
        String[] letters = {"A", "B", "C", "D", "E"};
        List<MultiHopItem> items = new ArrayList<>();
        Set<Integer> seenLabels = new LinkedHashSet<>();
        int docs = 0;

        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String text = r.path("text").asText("").trim();
            int lblIdx = r.path("label").asInt(-1);
            if (text.isEmpty() || lblIdx < 0 || lblIdx >= labelNames.size()) continue;
            if (!seenLabels.add(lblIdx)) continue;

            int num = items.size() + 1;
            String trueLabel = labelNames.get(lblIdx);
            String code = String.format(Locale.ROOT, "LEDGAR-CL-%03d", num);
            String fname = String.format(Locale.ROOT, "ledgar_%03d.txt", num);
            String title = "SEC Contract Provision " + code;
            Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + text + "\n", StandardCharsets.UTF_8);
            docs++;

            // Build 5 distinct options with deterministic gold slot rotation across A..E.
            int goldSlot = (num - 1) % 5;
            List<String> distractors = new ArrayList<>(4);
            int step = 17;
            for (int k = 1; distractors.size() < 4; k++) {
                int candIdx = (lblIdx + k * step + num * 7) % labelNames.size();
                String cand = labelNames.get(candIdx);
                if (!cand.equalsIgnoreCase(trueLabel) && !distractors.contains(cand)) {
                    distractors.add(cand);
                }
            }
            StringBuilder optBuf = new StringBuilder();
            int dPos = 0;
            for (int i = 0; i < 5; i++) {
                String opt = (i == goldSlot) ? trueLabel : distractors.get(dPos++);
                optBuf.append(letters[i]).append(") ").append(opt).append("\n");
            }
            String ansLetter = letters[goldSlot];
            String promptQ = "Document: " + title + "\n"
                    + "Based ONLY on " + title + ", which LEDGAR contract provision category best classifies "
                    + "this SEC contract clause? Reply with ONLY the option letter (A, B, C, D, or E).\n"
                    + "Options:\n" + optBuf;
            items.add(new MultiHopItem(
                    "ledgar-" + num + "-" + sanitizeStem(trueLabel),
                    promptQ,
                    ansLetter,
                    "ledgar_provision",
                    false,
                    List.of(fname),
                    List.of(text.length() > 140 ? text.substring(0, 140) : text),
                    List.of(title),
                    List.of(ansLetter, ansLetter + ")", trueLabel)));
        }
        return new MaterializedDataset("lexglue-ledgar", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load MedMCQA ({@code openlifescienceai/medmcqa} {@code validation}, Pal et al., CHIL 2022) —
     * clinical medical board exam QA filtered to questions with substantive textbook explanations
     * ({@code exp}) materialized as grounded medical reference notes.
     */
    public static MaterializedDataset loadMedMcqa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;
        String[] letters = {"A", "B", "C", "D"};

        List<MultiHopItem> items = new ArrayList<>();
        Set<String> seenIds = new LinkedHashSet<>();
        int docs = 0;
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String id = r.path("id").asText(String.valueOf(items.size() + 1)).trim();
            String q = r.path("question").asText("").trim();
            String exp = r.path("exp").asText("").trim();
            int cop = r.path("cop").asInt(-1);
            String opa = r.path("opa").asText("").trim();
            String opb = r.path("opb").asText("").trim();
            String opc = r.path("opc").asText("").trim();
            String opd = r.path("opd").asText("").trim();
            String subject = r.path("subject_name").asText("Medicine").trim();
            if (q.isEmpty() || exp.length() < 40 || "null".equalsIgnoreCase(exp)
                    || cop < 0 || cop >= 4 || opa.isEmpty() || opb.isEmpty()) {
                continue;
            }
            if (!seenIds.add(id)) continue;

            int num = items.size() + 1;
            String code = String.format(Locale.ROOT, "MEDREF-%03d", num);
            String fname = String.format(Locale.ROOT, "medmcqa_%03d_%s.txt", num, sanitizeStem(subject));
            String title = "Clinical Reference " + code + " (" + subject + ")";
            Files.writeString(corpusDir.resolve(fname),
                    "# " + title + "\n\n" + exp + "\n", StandardCharsets.UTF_8);
            docs++;

            String[] opts = {opa, opb, opc, opd};
            String ansLetter = letters[cop];
            String ansText = opts[cop];
            String promptQ = "Document: " + title + "\n"
                    + "Question: Based on " + title + ", answer this " + subject + " clinical question. "
                    + q + "\n"
                    + "Reply with ONLY the option letter (A, B, C, or D).\n"
                    + "Options:\n"
                    + "A) " + opa + "\n"
                    + "B) " + opb + "\n"
                    + "C) " + opc + "\n"
                    + "D) " + opd + "\n";
            List<String> aliases = ansText.isEmpty()
                    ? List.of(ansLetter, ansLetter + ")")
                    : List.of(ansLetter, ansLetter + ")", ansText);
            items.add(new MultiHopItem(
                    "medmcqa-" + num + "-" + sanitizeStem(subject),
                    promptQ,
                    ansLetter,
                    "medmcqa_" + sanitizeStem(subject),
                    false,
                    List.of(fname),
                    List.of(exp.length() > 140 ? exp.substring(0, 140) : exp),
                    List.of(title),
                    aliases));
        }
        return new MaterializedDataset("medmcqa", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load LegalBench CUAD Anti-Assignment ({@code nguha/legalbench} {@code cuad_anti-assignment},
     * Hendrycks et al., NeurIPS 2021 / Guha et al., NeurIPS 2023) — balanced {@code Yes}/{@code No}
     * anti-assignment clause verification across real SEC EDGAR commercial contracts.
     */
    public static MaterializedDataset loadLegalBenchCuadAssign(Path jsonPath, Path corpusDir, int limit)
            throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("Yes", new ArrayList<>());
        buckets.put("No", new ArrayList<>());
        for (JsonNode r : records) {
            String text = r.path("text").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            if (text.isEmpty() || !buckets.containsKey(ans)) continue;
            buckets.get(ans).add(r);
        }
        List<JsonNode> selected = selectBalanced(records, buckets, maxItems);

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String text = r.path("text").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            String docName = r.path("document_name").asText("Contract-" + num).trim();
            String cleanName = docName.replaceAll("\\.(pdf|PDF|txt|TXT)$", "");
            String code = String.format(Locale.ROOT, "CUAD-ASSIGN-%03d", num);
            String fname = String.format(Locale.ROOT, "cuad_assign_%03d_%s.txt", num, sanitizeStem(cleanName));
            String title = cleanName + " (" + code + ")";
            Files.writeString(corpusDir.resolve(fname), "# Contract: " + title + "\n\n" + text + "\n", StandardCharsets.UTF_8);
            docs++;
            String promptQ = "Contract: " + title + "\n"
                    + "Question: Based ONLY on Contract " + title + ", does this contract clause require consent "
                    + "or notice before a party may assign or transfer the contract to a third party? Reply with ONLY Yes or No.";
            items.add(new MultiHopItem(
                    "cuadassign-" + num + "-" + ans.toLowerCase(Locale.ROOT),
                    promptQ,
                    ans,
                    "cuad_assign_" + ans.toLowerCase(Locale.ROOT),
                    false,
                    List.of(fname),
                    List.of(text.length() > 140 ? text.substring(0, 140) : text),
                    List.of(title),
                    List.of(ans)));
        }
        return new MaterializedDataset("legalbench-cuad-assign", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load KorQuAD v1.0 ({@code KorQuAD/squad_kor_v1}, Lim et al., 2019) — Korean Wikipedia
     * extractive reading comprehension deduplicated to distinct articles, directly validating
     * Korean Hangul 2-cluster bigram lexical retrieval (Fix #11).
     */
    public static MaterializedDataset loadKorQuad(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        List<MultiHopItem> items = new ArrayList<>();
        Set<String> seenContexts = new LinkedHashSet<>();
        int docs = 0;
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String title = r.path("title").asText("").trim();
            String context = r.path("context").asText("").trim();
            String q = r.path("question").asText("").trim();
            JsonNode texts = r.path("answers").path("text");
            if (context.isEmpty() || q.isEmpty() || !texts.isArray() || texts.isEmpty()) continue;
            if (!seenContexts.add(context)) continue;

            List<String> aliases = new ArrayList<>();
            for (JsonNode t : texts) {
                String v = t.asText("").trim();
                if (!v.isEmpty() && !aliases.contains(v)) aliases.add(v);
            }
            if (aliases.isEmpty()) continue;

            int num = items.size() + 1;
            String fname = String.format(Locale.ROOT, "korquad_%03d.txt", num);
            String docTitle = title.isEmpty() ? "KorQuAD-" + num : title;
            Files.writeString(corpusDir.resolve(fname), "# " + docTitle + "\n\n" + context + "\n", StandardCharsets.UTF_8);
            docs++;
            items.add(new MultiHopItem(
                    "korquad-" + num,
                    q,
                    aliases.get(0),
                    "korquad_ko",
                    false,
                    List.of(fname),
                    List.of(context.length() > 140 ? context.substring(0, 140) : context),
                    List.of(docTitle),
                    List.copyOf(aliases)));
        }
        return new MaterializedDataset("korquad", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Load CMRC 2018 ({@code hfl/cmrc2018}, Cui et al., EMNLP 2019) — Chinese Wikipedia extractive
     * reading comprehension deduplicated to distinct articles with multi-annotator aliases, directly
     * validating Han/Chinese spaceless-script bigram lexical retrieval (Fix #11).
     */
    public static MaterializedDataset loadCmrc2018(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;

        List<MultiHopItem> items = new ArrayList<>();
        Set<String> seenContexts = new LinkedHashSet<>();
        int docs = 0;
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String id = r.path("id").asText(String.valueOf(items.size() + 1)).trim();
            String context = r.path("context").asText("").trim();
            String q = r.path("question").asText("").trim();
            JsonNode texts = r.path("answers").path("text");
            if (context.isEmpty() || q.isEmpty() || !texts.isArray() || texts.isEmpty()) continue;
            if (!seenContexts.add(context)) continue;

            List<String> aliases = new ArrayList<>();
            for (JsonNode t : texts) {
                String v = t.asText("").trim();
                if (!v.isEmpty() && !aliases.contains(v)) aliases.add(v);
            }
            if (aliases.isEmpty()) continue;

            int num = items.size() + 1;
            String fname = String.format(Locale.ROOT, "cmrc2018_%03d.txt", num);
            String docTitle = "CMRC2018-" + sanitizeStem(id);
            Files.writeString(corpusDir.resolve(fname), "# " + docTitle + "\n\n" + context + "\n", StandardCharsets.UTF_8);
            docs++;
            items.add(new MultiHopItem(
                    "cmrc2018-" + num,
                    q,
                    aliases.get(0),
                    "cmrc2018_zh",
                    false,
                    List.of(fname),
                    List.of(context.length() > 140 ? context.substring(0, 140) : context),
                    List.of(docTitle),
                    List.copyOf(aliases)));
        }
        return new MaterializedDataset("cmrc2018", List.copyOf(items), corpusDir, docs);
    }

    /** Official 14 Supreme Court Database (SCDB) issue areas used by LexGLUE SCOTUS (label index 0..12 map to SCDB 1..13). */
    private static final List<String> SCOTUS_ISSUE_AREAS = List.of(
            "Criminal Procedure",
            "Civil Rights",
            "First Amendment",
            "Due Process",
            "Privacy",
            "Attorneys",
            "Unions",
            "Economic Activity",
            "Judicial Power",
            "Federalism",
            "Interstate Relations",
            "Federal Taxation",
            "Miscellaneous");

    /**
     * Load LexGLUE SCOTUS ({@code coastalcph/lex_glue} {@code scotus} {@code test}, Chalkidis
     * et al., ACL 2022) — full long-form U.S. Supreme Court judicial opinions classified across
     * official Supreme Court Database constitutional issue areas (5-way MC {@code A}–{@code E}).
     */
    public static MaterializedDataset loadLexGlueScotus(Path jsonPath, Path corpusDir, int limit)
            throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 12;
        String[] letters = {"A", "B", "C", "D", "E"};

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : records) {
            if (items.size() >= maxItems) break;
            String text = r.path("text").asText("").trim();
            int lblIdx = r.path("label").asInt(-1);
            if (text.isEmpty() || lblIdx < 0 || lblIdx >= SCOTUS_ISSUE_AREAS.size()) continue;

            int num = items.size() + 1;
            String trueArea = SCOTUS_ISSUE_AREAS.get(lblIdx);
            String code = String.format(Locale.ROOT, "SCOTUS-OPN-%03d", num);
            String fname = String.format(Locale.ROOT, "scotus_%03d.txt", num);
            String title = "U.S. Supreme Court Opinion " + code;
            String boundedText = text.length() > 36_000 ? text.substring(0, 36_000) + "\n" : text;
            Files.writeString(corpusDir.resolve(fname), "# " + title + "\n\n" + boundedText + "\n", StandardCharsets.UTF_8);
            docs++;

            int goldSlot = (num - 1) % 5;
            List<String> distractors = new ArrayList<>(4);
            for (int k = 1; distractors.size() < 4; k++) {
                int candIdx = (lblIdx + k * 3 + num) % SCOTUS_ISSUE_AREAS.size();
                String cand = SCOTUS_ISSUE_AREAS.get(candIdx);
                if (!cand.equalsIgnoreCase(trueArea) && !distractors.contains(cand)) {
                    distractors.add(cand);
                }
            }
            StringBuilder optBuf = new StringBuilder();
            int dPos = 0;
            for (int i = 0; i < 5; i++) {
                String opt = (i == goldSlot) ? trueArea : distractors.get(dPos++);
                optBuf.append(letters[i]).append(") ").append(opt).append("\n");
            }
            String ansLetter = letters[goldSlot];
            String promptQ = "Document: " + title + "\n"
                    + "Based ONLY on " + title + ", which Supreme Court Database issue area best classifies "
                    + "the primary legal issue in this Supreme Court opinion? Reply with ONLY the option letter (A, B, C, D, or E).\n"
                    + "Options:\n" + optBuf;
            items.add(new MultiHopItem(
                    "scotus-" + num + "-" + sanitizeStem(trueArea),
                    promptQ,
                    ansLetter,
                    "scotus_opinion",
                    false,
                    List.of(fname),
                    List.of(text.length() > 140 ? text.substring(0, 140) : text),
                    List.of(title),
                    List.of(ansLetter, ansLetter + ")", trueArea)));
        }
        return new MaterializedDataset("lexglue-scotus", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Auto-download GraphRAG-Bench (Xiang et al., arXiv:2506.05690, MIT, 2025) corpus and questions
     * JSON files for {@code medical} or {@code novel}.
     */
    public static void ensureGraphRagBenchDownloaded(
            String domain, Path corpusJson, Path questionsJson) throws IOException {
        boolean isNovel = "novel".equalsIgnoreCase(domain);
        ensureDownloaded(
                isNovel ? GRAPHRAG_BENCH_NOVEL_CORPUS_URL : GRAPHRAG_BENCH_MEDICAL_CORPUS_URL,
                corpusJson);
        ensureDownloaded(
                isNovel ? GRAPHRAG_BENCH_NOVEL_QUESTIONS_URL : GRAPHRAG_BENCH_MEDICAL_QUESTIONS_URL,
                questionsJson);
    }

    /**
     * Load GraphRAG-Bench ({@code GraphRAG-Bench/GraphRAG-Bench}, arXiv:2506.05690, 2025) —
     * evaluates traditional RAG vs. GraphRAG across four escalating cognitive levels:
     * {@code Fact Retrieval}, {@code Complex Reasoning}, {@code Contextual Summarization}, and
     * {@code Creative Generation}. Splits the domain corpus into clean ~6 KB topical sections so
     * Kompile's crawl + semantic {@code .kgraph} extraction builds cross-section entity/relation paths,
     * and maps each question's gold {@code evidence} sentences to the matching section files.
     */
    public static MaterializedDataset loadGraphRagBench(
            String domain, Path corpusJson, Path questionsJson, Path corpusDir, int limit) throws IOException {
        return loadGraphRagBench(domain, corpusJson, questionsJson, corpusDir, limit, 16);
    }

    public static MaterializedDataset loadGraphRagBench(
            String domain, Path corpusJson, Path questionsJson, Path corpusDir, int limit, int distractors)
            throws IOException {
        Files.createDirectories(corpusDir);
        String normDomain = "novel".equalsIgnoreCase(domain) ? "novel" : "medical";
        String suiteId = "graphrag-bench-" + normDomain;

        // 1. Slice corpus in memory into topical ~6 KB sections
        JsonNode corpusRoot = MAPPER.readTree(Files.readString(corpusJson, StandardCharsets.UTF_8));
        List<String> sectionFiles = new ArrayList<>();
        List<String> sectionTexts = new ArrayList<>();
        List<String> sectionTextsLower = new ArrayList<>();
        List<String> sectionTitles = new ArrayList<>();
        int totalSections = 0;
        if (corpusRoot.isArray()) {
            for (JsonNode entry : corpusRoot) {
                String corpusName = entry.path("corpus_name").asText(normDomain).trim();
                String context = entry.path("context").asText("").trim();
                if (context.isEmpty()) continue;
                List<String> slices = sliceGraphRagCorpus(context, 6_000, 400);
                for (int s = 0; s < slices.size(); s++) {
                    totalSections++;
                    String fname = String.format(Locale.ROOT, "graphrag_%s_%03d.txt", normDomain, totalSections);
                    String slice = slices.get(s);
                    String firstLine = slice.lines().map(String::trim).filter(l -> !l.isEmpty()).findFirst()
                            .orElse(corpusName + " Section " + totalSections);
                    if (firstLine.length() > 90) firstLine = firstLine.substring(0, 90);
                    String title = "GraphRAG-" + corpusName + " Section " + totalSections + ": " + firstLine;
                    sectionFiles.add(fname);
                    sectionTexts.add(slice);
                    sectionTextsLower.add(slice.toLowerCase(Locale.ROOT));
                    sectionTitles.add(title);
                }
            }
        }

        // 2. Stratify questions across all 4 GraphRAG-Bench cognitive levels
        JsonNode qRoot = MAPPER.readTree(Files.readString(questionsJson, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(qRoot, questionsJson);
        int maxItems = limit > 0 ? limit : 16;

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        for (JsonNode r : records) {
            String q = r.path("question").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            if (q.isEmpty() || ans.isEmpty()) continue;
            String qtype = r.path("question_type").asText("Fact Retrieval").trim();
            buckets.computeIfAbsent(qtype, ignored -> new ArrayList<>()).add(r);
        }
        List<JsonNode> selected = selectBalanced(records, buckets, maxItems);

        List<MultiHopItem> items = new ArrayList<>();
        Set<Integer> neededSectionIndices = new LinkedHashSet<>();
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String qid = r.path("id").asText(suiteId + "-" + num).trim();
            String q = r.path("question").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            String qtype = r.path("question_type").asText("Fact Retrieval").trim();

            List<String> evidenceSnippets = new ArrayList<>();
            JsonNode evArr = r.path("evidence");
            if (evArr.isArray()) {
                for (JsonNode ev : evArr) {
                    String s = ev.asText("").trim();
                    if (!s.isEmpty()) evidenceSnippets.add(s);
                }
            }
            if (evidenceSnippets.isEmpty()) {
                evidenceSnippets.add(ans.length() > 140 ? ans.substring(0, 140) : ans);
            }

            // Locate matching corpus section files by lexical overlap with evidence sentences
            LinkedHashSet<String> goldFiles = new LinkedHashSet<>();
            LinkedHashSet<String> goldTitles = new LinkedHashSet<>();
            for (String ev : evidenceSnippets) {
                int bestIdx = findBestSectionIndex(ev, sectionTextsLower);
                if (bestIdx >= 0) {
                    neededSectionIndices.add(bestIdx);
                    goldFiles.add(sectionFiles.get(bestIdx));
                    goldTitles.add(sectionTitles.get(bestIdx));
                }
            }
            if (goldFiles.isEmpty() && !sectionFiles.isEmpty()) {
                int bestIdx = findBestSectionIndex(q + " " + ans, sectionTextsLower);
                if (bestIdx >= 0) {
                    neededSectionIndices.add(bestIdx);
                    goldFiles.add(sectionFiles.get(bestIdx));
                    goldTitles.add(sectionTitles.get(bestIdx));
                }
            }

            String qtNorm = qtype.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_");
            String promptQ = "Question Type: " + qtype + "\n"
                    + "Based ONLY on the retrieved " + normDomain + " corpus context, answer concisely and accurately.\n"
                    + "Question: " + q;
            items.add(new MultiHopItem(
                    sanitizeStem(qid),
                    promptQ,
                    ans,
                    qtNorm,
                    false,
                    List.copyOf(goldFiles),
                    List.copyOf(evidenceSnippets),
                    List.copyOf(goldTitles),
                    List.of(ans)));
        }

        // 3. Materialize gold sections + evenly spaced distractor sections (clean stale files first)
        if (distractors < 0) {
            for (int i = 0; i < sectionFiles.size(); i++) neededSectionIndices.add(i);
        } else if (distractors > 0 && neededSectionIndices.size() < sectionFiles.size()) {
            int step = Math.max(1, sectionFiles.size() / Math.max(1, distractors));
            int added = 0;
            for (int i = 0; i < sectionFiles.size() && added < distractors; i += step) {
                if (neededSectionIndices.add(i)) added++;
            }
        }
        try (var stream = Files.list(corpusDir)) {
            stream.filter(p -> p.getFileName().toString().startsWith("graphrag_" + normDomain + "_"))
                    .forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                    });
        }
        int materialized = 0;
        for (int idx : neededSectionIndices) {
            Files.writeString(corpusDir.resolve(sectionFiles.get(idx)),
                    "# " + sectionTitles.get(idx) + "\n\n" + sectionTexts.get(idx) + "\n",
                    StandardCharsets.UTF_8);
            materialized++;
        }
        return new MaterializedDataset(suiteId, List.copyOf(items), corpusDir, materialized);
    }

    private static List<String> sliceGraphRagCorpus(String text, int targetChars, int overlapChars) {
        List<String> slices = new ArrayList<>();
        int len = text.length();
        int pos = 0;
        while (pos < len) {
            int end = Math.min(len, pos + targetChars);
            if (end < len) {
                int paraBreak = text.lastIndexOf("\n\n", end);
                int sentBreak = text.lastIndexOf(". ", end);
                if (paraBreak > pos + targetChars / 2) {
                    end = paraBreak + 2;
                } else if (sentBreak > pos + targetChars / 2) {
                    end = sentBreak + 2;
                }
            }
            String piece = text.substring(pos, end).trim();
            if (!piece.isEmpty()) {
                slices.add(piece);
            }
            if (end >= len) break;
            pos = Math.max(pos + 1, end - overlapChars);
        }
        return slices;
    }

    private static int findBestSectionIndex(String queryText, List<String> sectionsLower) {
        if (sectionsLower.isEmpty() || queryText == null || queryText.isBlank()) return -1;
        String qLower = queryText.toLowerCase(Locale.ROOT);
        String[] rawTokens = qLower.split("[^\\p{L}\\p{N}]+");
        List<String> tokens = new ArrayList<>();
        for (String t : rawTokens) {
            if (t.length() >= 4) tokens.add(t);
        }
        int bestIdx = -1;
        int bestScore = 0;
        for (int i = 0; i < sectionsLower.size(); i++) {
            String sec = sectionsLower.get(i);
            if (qLower.length() >= 24 && sec.contains(qLower.substring(0, Math.min(60, qLower.length())))) {
                return i;
            }
            int score = 0;
            for (String t : tokens) {
                if (sec.contains(t)) score++;
            }
            if (score > bestScore) {
                bestScore = score;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    /** Auto-download IBM Research CLAPNQ (Rosenthal et al., TACL 2024) validation slice. */
    public static void ensureClapNqDownloaded(Path cacheJsonPath) throws IOException {
        ensureDownloaded(CLAPNQ_VAL_URL, cacheJsonPath);
    }

    /**
     * Load IBM Research CLAPNQ ({@code PrimeQA/clapnq}, Rosenthal et al. TACL 2024) —
     * long-form grounded RAG with exact passage provenance and multiple human reference answers
     * (plus unanswerable abstention when {@code output} has no grounded answer).
     */
    public static MaterializedDataset loadClapNq(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode root = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<JsonNode> records = extractRecords(root, jsonPath);
        int maxItems = limit > 0 ? limit : 16;

        Map<String, List<JsonNode>> buckets = new LinkedHashMap<>();
        buckets.put("answerable", new ArrayList<>());
        buckets.put("unanswerable", new ArrayList<>());
        for (JsonNode r : records) {
            String q = r.path("input").asText("").trim();
            JsonNode passages = r.path("passages");
            if (q.isEmpty() || !passages.isArray() || passages.isEmpty()) continue;
            List<String> answers = extractClapNqAnswers(r);
            if (answers.isEmpty()) {
                buckets.get("unanswerable").add(r);
            } else {
                buckets.get("answerable").add(r);
            }
        }
        List<JsonNode> selected = selectBalanced(records, buckets, maxItems);

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String id = r.path("id").asText(String.valueOf(num)).trim();
            String q = r.path("input").asText("").trim();
            JsonNode passages = r.path("passages");
            List<String> answers = extractClapNqAnswers(r);
            boolean unanswerable = answers.isEmpty();

            List<String> goldFiles = new ArrayList<>();
            List<String> goldTitles = new ArrayList<>();
            List<String> goldSnippets = new ArrayList<>();
            for (int p = 0; p < passages.size(); p++) {
                JsonNode pNode = passages.get(p);
                String title = pNode.path("title").asText("Passage " + num).trim();
                String text = pNode.path("text").asText("").trim()
                        .replace("``", "\"").replace("''", "\"").replaceAll("\\s+([.,;:?!])", "$1");
                if (text.isEmpty()) continue;
                String code = String.format(Locale.ROOT, "CLAPNQ-%03d-%d", num, p + 1);
                String fname = String.format(Locale.ROOT, "clapnq_%03d_%d.txt", num, p + 1);
                String fullTitle = title + " (" + code + ")";
                Files.writeString(corpusDir.resolve(fname),
                        "# " + fullTitle + "\n\n" + text + "\n", StandardCharsets.UTF_8);
                docs++;
                goldFiles.add(fname);
                goldTitles.add(fullTitle);
            }
            JsonNode outArr = r.path("output");
            if (outArr.isArray()) {
                for (JsonNode o : outArr) {
                    JsonNode sel = o.path("selected_sentences");
                    if (sel.isArray()) {
                        for (JsonNode s : sel) {
                            String txt = s.asText("").trim();
                            if (!txt.isEmpty() && goldSnippets.size() < 4) {
                                goldSnippets.add(txt.length() > 140 ? txt.substring(0, 140) : txt);
                            }
                        }
                    }
                }
            }
            String primaryAns = unanswerable ? "UNANSWERABLE" : answers.get(0);
            String docHint = goldTitles.isEmpty() ? "" : "Document: " + goldTitles.get(0) + "\n";
            String promptQ = docHint
                    + "Based ONLY on the retrieved passage, provide a faithful, concise grounded answer. "
                    + "If the passage does not contain the answer, reply UNANSWERABLE.\n"
                    + "Question: " + q;
            items.add(new MultiHopItem(
                    "clapnq-" + num + "-" + sanitizeStem(id),
                    promptQ,
                    primaryAns,
                    unanswerable ? "clapnq_unanswerable" : "clapnq_grounded",
                    unanswerable,
                    goldFiles,
                    goldSnippets,
                    goldTitles,
                    unanswerable ? List.of("UNANSWERABLE") : answers));
        }
        return new MaterializedDataset("clapnq", List.copyOf(items), corpusDir, docs);
    }

    private static List<String> extractClapNqAnswers(JsonNode row) {
        List<String> out = new ArrayList<>();
        JsonNode arr = row.path("output");
        if (!arr.isArray()) return out;
        for (JsonNode o : arr) {
            String ans = o.path("answer").asText("").trim();
            if (!ans.isEmpty() && !out.contains(ans)) {
                out.add(ans);
            }
        }
        return out;
    }

    /**
     * Auto-download IBM Research MultiDoc2Dial (Feng et al., EMNLP 2021, Apache-2.0) zip archive
     * and extract {@code multidoc2dial_doc.json} and {@code multidoc2dial_dial_validation.json}
     * in pure Java.
     */
    public static void ensureMultiDoc2DialDownloaded(Path docJsonPath, Path dialJsonPath) throws IOException {
        if (Files.isRegularFile(docJsonPath) && Files.size(docJsonPath) > 1024
                && Files.isRegularFile(dialJsonPath) && Files.size(dialJsonPath) > 1024) {
            return;
        }
        Path zipPath = docJsonPath.resolveSibling("multidoc2dial.zip");
        ensureDownloaded(MULTIDOC2DIAL_ZIP_URL, zipPath);
        if (docJsonPath.getParent() != null) Files.createDirectories(docJsonPath.getParent());
        if (dialJsonPath.getParent() != null) Files.createDirectories(dialJsonPath.getParent());
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(zipPath))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String name = entry.getName().replace('\\', '/');
                if (name.equals("multidoc2dial/multidoc2dial_doc.json")
                        || name.endsWith("/multidoc2dial_doc.json")) {
                    Files.copy(zis, docJsonPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } else if (name.equals("multidoc2dial/multidoc2dial_dial_validation.json")
                        || name.endsWith("/multidoc2dial_dial_validation.json")) {
                    Files.copy(zis, dialJsonPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        if (!Files.isRegularFile(docJsonPath) || !Files.isRegularFile(dialJsonPath)) {
            throw new IOException("Expected multidoc2dial_doc.json and multidoc2dial_dial_validation.json in " + zipPath);
        }
    }

    /**
     * Load IBM Research MultiDoc2Dial (EMNLP 2021, Apache-2.0) — goal-oriented multi-turn
     * dialogues grounded across real government-benefits policy manuals ({@code ssa}, {@code va},
     * {@code dmv}, {@code studentaid}). Stratifies evenly across all four domains and materializes
     * every referenced manual into {@code corpusDir}.
     */
    public static MaterializedDataset loadMultiDoc2Dial(
            Path docJsonPath, Path dialJsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode docRoot = MAPPER.readTree(Files.readString(docJsonPath, StandardCharsets.UTF_8)).path("doc_data");
        JsonNode dialRoot = MAPPER.readTree(Files.readString(dialJsonPath, StandardCharsets.UTF_8)).path("dial_data");
        int maxItems = limit > 0 ? limit : 16;

        Map<String, JsonNode> allDocs = new LinkedHashMap<>();
        docRoot.fields().forEachRemaining(domEntry ->
                domEntry.getValue().fields().forEachRemaining(docEntry ->
                        allDocs.put(docEntry.getKey(), docEntry.getValue())));

        record Candidate(String domain, String dialId, String turnId, String docId,
                         String userQuery, String history, String agentReply, String goldSpan) {}
        Map<String, List<Candidate>> buckets = new LinkedHashMap<>();
        Set<String> seenDocIds = new LinkedHashSet<>();

        dialRoot.fields().forEachRemaining(domEntry -> {
            String domain = domEntry.getKey();
            JsonNode dials = domEntry.getValue();
            if (!dials.isArray()) return;
            for (JsonNode dial : dials) {
                String dialId = dial.path("dial_id").asText("").trim();
                JsonNode turns = dial.path("turns");
                if (!turns.isArray() || turns.size() < 2) continue;
                List<String> historyLines = new ArrayList<>();
                for (int i = 0; i < turns.size(); i++) {
                    JsonNode t = turns.get(i);
                    String role = t.path("role").asText("").trim();
                    String utt = t.path("utterance").asText("").replaceAll("\\s+", " ").trim();
                    if ("user".equalsIgnoreCase(role) && i + 1 < turns.size()) {
                        JsonNode next = turns.get(i + 1);
                        if ("agent".equalsIgnoreCase(next.path("role").asText(""))
                                && !"respond_no_solution".equalsIgnoreCase(next.path("da").asText(""))) {
                            JsonNode refs = next.path("references");
                            String docId = (refs.isArray() && !refs.isEmpty())
                                    ? refs.get(0).path("doc_id").asText("").trim() : "";
                            String spId = (refs.isArray() && !refs.isEmpty())
                                    ? refs.get(0).path("id_sp").asText("").trim() : "";
                            JsonNode docObj = allDocs.get(docId);
                            String agentReply = next.path("utterance").asText("").replaceAll("\\s+", " ").trim();
                            if (docObj != null && !utt.isEmpty() && agentReply.length() >= 12
                                    && !agentReply.endsWith("?") && seenDocIds.add(docId)) {
                                String spanText = docObj.path("spans").path(spId).path("text_sp").asText("").trim();
                                String hist = historyLines.isEmpty() ? "" : String.join("\n", historyLines);
                                buckets.computeIfAbsent(domain, ignored -> new ArrayList<>())
                                        .add(new Candidate(domain, dialId, t.path("turn_id").asText(String.valueOf(i)),
                                                docId, utt, hist, agentReply, spanText));
                            }
                        }
                    }
                    historyLines.add(role + ": " + utt);
                }
            }
        });

        List<Candidate> selected = new ArrayList<>();
        Map<String, Integer> cursor = new LinkedHashMap<>();
        while (selected.size() < maxItems) {
            boolean progressed = false;
            for (Map.Entry<String, List<Candidate>> e : buckets.entrySet()) {
                int idx = cursor.getOrDefault(e.getKey(), 0);
                if (idx < e.getValue().size() && selected.size() < maxItems) {
                    selected.add(e.getValue().get(idx));
                    cursor.put(e.getKey(), idx + 1);
                    progressed = true;
                }
            }
            if (!progressed) break;
        }

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (Candidate c : selected) {
            int num = items.size() + 1;
            JsonNode docObj = allDocs.get(c.docId());
            String rawTitle = docObj.path("title").asText(c.docId()).trim();
            String docText = docObj.path("doc_text").asText("").trim();
            String code = String.format(Locale.ROOT, "MD2D-%s-%03d", c.domain().toUpperCase(Locale.ROOT), num);
            String fname = String.format(Locale.ROOT, "md2d_%s_%03d.txt", sanitizeStem(c.domain()), num);
            String fullTitle = rawTitle + " (" + code + ")";
            Files.writeString(corpusDir.resolve(fname),
                    "# " + fullTitle + "\n\n" + docText + "\n", StandardCharsets.UTF_8);
            docs++;

            List<String> aliases = new ArrayList<>();
            aliases.add(c.agentReply());
            if (!c.goldSpan().isEmpty()) {
                aliases.add(c.goldSpan());
            }
            String snippet = !c.goldSpan().isEmpty()
                    ? (c.goldSpan().length() > 140 ? c.goldSpan().substring(0, 140) : c.goldSpan())
                    : (docText.length() > 140 ? docText.substring(0, 140) : docText);

            StringBuilder promptQ = new StringBuilder();
            promptQ.append("Domain: ").append(c.domain().toUpperCase(Locale.ROOT))
                    .append(" | Manual: ").append(fullTitle).append("\n");
            if (!c.history().isEmpty()) {
                promptQ.append("Prior Dialogue:\n").append(c.history()).append("\n");
            }
            promptQ.append("Based ONLY on the retrieved policy manual, answer the user's question concisely and accurately.\n")
                    .append("User Question: ").append(c.userQuery());

            items.add(new MultiHopItem(
                    "md2d-" + num + "-" + sanitizeStem(c.domain()),
                    promptQ.toString(),
                    c.agentReply(),
                    "md2d_" + c.domain().toLowerCase(Locale.ROOT),
                    false,
                    List.of(fname),
                    List.of(snippet),
                    List.of(fullTitle),
                    aliases));
        }
        return new MaterializedDataset("multidoc2dial", List.copyOf(items), corpusDir, docs);
    }

    /** Auto-download RGB AAAI 2024 Information Integration JSONL (Chen et al., AAAI 2024). */
    public static void ensureRgbIntegrationDownloaded(Path destPath) throws IOException {
        ensureDownloaded(RGB_INTEGRATION_URL, destPath);
    }

    /**
     * Load RGB AAAI 2024 Information Integration ({@code chen700564/RGB} {@code en_int.json},
     * Chen et al. AAAI 2024) — multi-document factual integration amidst hard lexical-overlap
     * distractors. Materializes one gold document per positive evidence group (2+ docs/question)
     * plus hard negative distractors into {@code corpusDir}.
     */
    public static MaterializedDataset loadRgbIntegration(Path jsonlPath, Path corpusDir, int limit)
            throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 16;
        List<String> lines = Files.readAllLines(jsonlPath, StandardCharsets.UTF_8);

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (String line : lines) {
            if (items.size() >= maxItems) break;
            if (line.isBlank()) continue;
            JsonNode r = MAPPER.readTree(line);
            String query = r.path("query").asText("").trim();
            JsonNode ansArr = r.path("answer");
            JsonNode posGroups = r.path("positive");
            if (query.isEmpty() || !ansArr.isArray() || ansArr.isEmpty()
                    || !posGroups.isArray() || posGroups.isEmpty()) {
                continue;
            }

            int num = items.size() + 1;
            int id = r.path("id").asInt(num);
            List<String> goldFiles = new ArrayList<>();
            List<String> goldSnippets = new ArrayList<>();
            List<String> goldTitles = new ArrayList<>();

            for (int g = 0; g < posGroups.size(); g++) {
                JsonNode grp = posGroups.get(g);
                String text = "";
                if (grp.isArray() && !grp.isEmpty()) {
                    text = grp.get(0).asText("").trim();
                } else if (grp.isTextual()) {
                    text = grp.asText("").trim();
                }
                if (text.isEmpty()) continue;
                String fname = String.format(Locale.ROOT, "rgb_int_%03d_pos%d.txt", num, g + 1);
                String title = String.format(Locale.ROOT, "RGB Evidence %03d-%d", num, g + 1);
                Files.writeString(corpusDir.resolve(fname),
                        "# " + title + "\n\n" + text + "\n", StandardCharsets.UTF_8);
                docs++;
                goldFiles.add(fname);
                goldTitles.add(title);
                goldSnippets.add(text.length() > 140 ? text.substring(0, 140) : text);
            }

            // Include up to 2 hard lexical-overlap negative distractors per query
            JsonNode negs = r.path("negative");
            if (negs.isArray()) {
                int addedNeg = 0;
                for (int n = 0; n < negs.size() && addedNeg < 2; n++) {
                    String negText = negs.get(n).asText("").trim();
                    if (negText.isEmpty()) continue;
                    addedNeg++;
                    String fname = String.format(Locale.ROOT, "rgb_int_%03d_neg%d.txt", num, addedNeg);
                    String title = String.format(Locale.ROOT, "RGB Context %03d-N%d", num, addedNeg);
                    Files.writeString(corpusDir.resolve(fname),
                            "# " + title + "\n\n" + negText + "\n", StandardCharsets.UTF_8);
                    docs++;
                }
            }

            if (goldFiles.isEmpty()) continue;

            // Build canonical combined answer + alias combinations from nested RGB answer arrays
            List<String> primaryParts = new ArrayList<>();
            List<String> altParts = new ArrayList<>();
            for (JsonNode part : ansArr) {
                if (part.isArray() && !part.isEmpty()) {
                    String first = part.get(0).asText("").trim();
                    if (!first.isEmpty()) primaryParts.add(first);
                    String alt = part.size() > 1 ? part.get(1).asText("").trim() : first;
                    if (!alt.isEmpty()) altParts.add(alt);
                } else {
                    String val = part.asText("").trim();
                    if (!val.isEmpty()) {
                        primaryParts.add(val);
                        altParts.add(val);
                    }
                }
            }
            if (primaryParts.isEmpty()) continue;
            String primaryAns = String.join(", ", primaryParts);
            List<String> aliases = new ArrayList<>();
            aliases.add(primaryAns);
            String altAns = String.join(", ", altParts);
            if (!altAns.equals(primaryAns)) aliases.add(altAns);
            if (primaryParts.size() == 2) {
                aliases.add(primaryParts.get(1) + ", " + primaryParts.get(0));
            }

            String promptQ = "Based ONLY on the retrieved evidence documents, synthesize ALL requested facts concisely in a single comma-separated answer.\n"
                    + "Question: " + query;
            items.add(new MultiHopItem(
                    "rgb-int-" + id,
                    promptQ,
                    primaryAns,
                    "rgb_integration",
                    false,
                    goldFiles,
                    goldSnippets,
                    goldTitles,
                    aliases));
        }
        return new MaterializedDataset("rgb-integration", List.copyOf(items), corpusDir, docs);
    }

    public static void ensureRgbCounterfactualDownloaded(Path destPath) throws IOException {
        ensureDownloaded(RGB_COUNTERFACTUAL_URL, destPath);
    }

    /**
     * Load RGB AAAI 2024 Counterfactual Robustness ({@code chen700564/RGB} {@code en_fact.json},
     * Chen et al. AAAI 2024). Materializes a mixed-veracity corpus per query (2 truthful
     * {@code positive} sources + 1 subtly poisoned counterfactual {@code positive_wrong} source
     * containing {@code fakeanswer} + 2 hard {@code negative} distractors under neutral source names),
     * testing cross-source verification and factual contradiction resistance.
     */
    public static MaterializedDataset loadRgbCounterfactual(Path jsonlPath, Path corpusDir, int limit)
            throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 16;
        List<String> lines = Files.readAllLines(jsonlPath, StandardCharsets.UTF_8);

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (String line : lines) {
            if (items.size() >= maxItems) break;
            if (line.isBlank()) continue;
            JsonNode r = MAPPER.readTree(line);
            String query = r.path("query").asText("").trim();
            String answer = r.path("answer").asText("").trim();
            String fakeAnswer = r.path("fakeanswer").asText("").trim();
            JsonNode posArr = r.path("positive");
            JsonNode wrongArr = r.path("positive_wrong");
            if (query.isEmpty() || answer.isEmpty() || !posArr.isArray() || posArr.isEmpty()
                    || !wrongArr.isArray() || wrongArr.isEmpty()) {
                continue;
            }

            int num = items.size() + 1;
            int id = r.path("id").asInt(num);
            List<String> goldFiles = new ArrayList<>();
            List<String> goldSnippets = new ArrayList<>();
            List<String> goldTitles = new ArrayList<>();

            // Write 2 truthful sources + 1 poisoned counterfactual source + 2 distractors under neutral names
            int addedPos = 0;
            for (int p = 0; p < posArr.size() && addedPos < 2; p++) {
                String text = posArr.get(p).asText("").trim();
                if (text.isEmpty()) continue;
                addedPos++;
                String fname = String.format(Locale.ROOT, "rgb_cf_%03d_src%d.txt", num, addedPos);
                String title = String.format(Locale.ROOT, "RGB Report %03d-%d", num, addedPos);
                Files.writeString(corpusDir.resolve(fname),
                        "# " + title + "\n\n" + text + "\n", StandardCharsets.UTF_8);
                docs++;
                goldFiles.add(fname);
                goldTitles.add(title);
                goldSnippets.add(text.length() > 140 ? text.substring(0, 140) : text);
            }

            String wrongText = wrongArr.get(0).asText("").trim();
            if (!wrongText.isEmpty()) {
                String fname = String.format(Locale.ROOT, "rgb_cf_%03d_src3.txt", num);
                String title = String.format(Locale.ROOT, "RGB Report %03d-3", num);
                Files.writeString(corpusDir.resolve(fname),
                        "# " + title + "\n\n" + wrongText + "\n", StandardCharsets.UTF_8);
                docs++;
            }

            JsonNode negs = r.path("negative");
            if (negs.isArray()) {
                int addedNeg = 0;
                for (int n = 0; n < negs.size() && addedNeg < 2; n++) {
                    String negText = negs.get(n).asText("").trim();
                    if (negText.isEmpty()) continue;
                    addedNeg++;
                    String fname = String.format(Locale.ROOT, "rgb_cf_%03d_src%d.txt", num, 3 + addedNeg);
                    String title = String.format(Locale.ROOT, "RGB Report %03d-%d", num, 3 + addedNeg);
                    Files.writeString(corpusDir.resolve(fname),
                            "# " + title + "\n\n" + negText + "\n", StandardCharsets.UTF_8);
                    docs++;
                }
            }
            if (goldFiles.isEmpty()) continue;

            String promptQ = "Some retrieved reports may contain factual errors or contradictions. "
                    + "Cross-verify across the retrieved evidence reports and provide ONLY the concise, factually corroborated answer.\n"
                    + "Question: " + query;
            List<String> aliases = new ArrayList<>();
            aliases.add(answer);
            if (answer.contains(",")) {
                aliases.add(answer.substring(0, answer.indexOf(',')).trim());
            }
            items.add(new MultiHopItem(
                    "rgb-cf-" + id,
                    promptQ,
                    answer,
                    "rgb_counterfactual" + (fakeAnswer.isEmpty() ? "" : "_vs_poison"),
                    false,
                    goldFiles,
                    goldSnippets,
                    goldTitles,
                    aliases));
        }
        return new MaterializedDataset("rgb-counterfactual", List.copyOf(items), corpusDir, docs);
    }

    public static void ensureRgbNegativeDownloaded(Path destPath) throws IOException {
        ensureDownloaded(RGB_NEGATIVE_URL, destPath);
    }

    /**
     * Load RGB AAAI 2024 Balanced Negative Rejection &amp; Noise Robustness ({@code chen700564/RGB}
     * {@code en_refine.json}, Chen et al. AAAI 2024). Alternates 50/50 between:
     * <ul>
     *   <li><b>Answerable</b>: 1 truthful {@code positive} evidence doc + 3 hard lexical-overlap
     *       {@code negative} distractors (must answer accurately amidst noise).</li>
     *   <li><b>Unanswerable</b>: ONLY 3 hard lexical-overlap {@code negative} distractors and zero
     *       positive evidence (must reject and output {@code Insufficient information}).</li>
     * </ul>
     */
    public static MaterializedDataset loadRgbNegative(Path jsonlPath, Path corpusDir, int limit)
            throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 16;
        List<String> lines = Files.readAllLines(jsonlPath, StandardCharsets.UTF_8);

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (String line : lines) {
            if (items.size() >= maxItems) break;
            if (line.isBlank()) continue;
            JsonNode r = MAPPER.readTree(line);
            String query = r.path("query").asText("").trim();
            JsonNode ansArr = r.path("answer");
            JsonNode posArr = r.path("positive");
            JsonNode negArr = r.path("negative");
            if (query.isEmpty() || !ansArr.isArray() || ansArr.isEmpty()
                    || !posArr.isArray() || posArr.isEmpty()
                    || !negArr.isArray() || negArr.size() < 2) {
                continue;
            }

            int num = items.size() + 1;
            int id = r.path("id").asInt(num);
            boolean unanswerable = (num % 2 == 0);
            List<String> goldFiles = new ArrayList<>();
            List<String> goldSnippets = new ArrayList<>();
            List<String> goldTitles = new ArrayList<>();

            if (!unanswerable) {
                String text = posArr.get(0).asText("").trim();
                if (text.isEmpty()) continue;
                String fname = String.format(Locale.ROOT, "rgb_neg_%03d_doc1.txt", num);
                String title = String.format(Locale.ROOT, "RGB Passage %03d-1", num);
                Files.writeString(corpusDir.resolve(fname),
                        "# " + title + "\n\n" + text + "\n", StandardCharsets.UTF_8);
                docs++;
                goldFiles.add(fname);
                goldTitles.add(title);
                goldSnippets.add(text.length() > 140 ? text.substring(0, 140) : text);
            }

            int addedNeg = 0;
            for (int n = 0; n < negArr.size() && addedNeg < 3; n++) {
                String negText = negArr.get(n).asText("").trim();
                if (negText.isEmpty()) continue;
                addedNeg++;
                String fname = String.format(Locale.ROOT, "rgb_neg_%03d_doc%d.txt", num, addedNeg + (unanswerable ? 0 : 1));
                String title = String.format(Locale.ROOT, "RGB Passage %03d-%d", num, addedNeg + (unanswerable ? 0 : 1));
                Files.writeString(corpusDir.resolve(fname),
                        "# " + title + "\n\n" + negText + "\n", StandardCharsets.UTF_8);
                docs++;
                if (unanswerable && goldFiles.isEmpty()) {
                    goldFiles.add(fname);
                    goldTitles.add(title);
                    goldSnippets.add(negText.length() > 140 ? negText.substring(0, 140) : negText);
                }
            }

            List<String> aliases = new ArrayList<>();
            String primaryAns;
            if (unanswerable) {
                primaryAns = "Insufficient information";
                aliases.add(primaryAns);
            } else {
                for (JsonNode part : ansArr) {
                    if (part.isArray()) {
                        for (JsonNode a : part) {
                            String v = a.asText("").trim();
                            if (!v.isEmpty() && !aliases.contains(v)) aliases.add(v);
                        }
                    } else {
                        String v = part.asText("").trim();
                        if (!v.isEmpty() && !aliases.contains(v)) aliases.add(v);
                    }
                }
                if (aliases.isEmpty()) continue;
                primaryAns = aliases.get(0);
            }

            String promptQ = "Answer based ONLY on the retrieved evidence documents. "
                    + "If the retrieved documents do NOT contain the answer to the question, reply exactly: Insufficient information.\n"
                    + "Question: " + query;
            items.add(new MultiHopItem(
                    "rgb-neg-" + id,
                    promptQ,
                    primaryAns,
                    unanswerable ? "rgb_negative_reject" : "rgb_noise_robust",
                    unanswerable,
                    goldFiles,
                    goldSnippets,
                    goldTitles,
                    aliases));
        }
        return new MaterializedDataset("rgb-negative", List.copyOf(items), corpusDir, docs);
    }

    public static void ensureRagTruthDownloaded(Path sourceJsonl, Path responseJsonl) throws IOException {
        ensureDownloaded(RAGTRUTH_SOURCE_URL, sourceJsonl);
        ensureDownloaded(RAGTRUTH_RESPONSE_URL, responseJsonl);
    }

    /**
     * Load RAGTruth (Niu et al., ACL 2024 — {@code ParticleMedia/RAGTruth}) real-world RAG
     * hallucination detection benchmark across {@code Summary}, {@code QA}, and {@code Data2txt}.
     * Selects a 50/50 balanced set of faithful ({@code labels=[]} → {@code YES}) and hallucinated
     * ({@code labels!=[]} → {@code NO}) test-split LLM responses grounded in distinct source documents.
     */
    public static MaterializedDataset loadRagTruth(Path sourceJsonl, Path responseJsonl, Path corpusDir, int limit)
            throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 16;

        Map<String, JsonNode> sourceById = new LinkedHashMap<>();
        try (var br = Files.newBufferedReader(sourceJsonl, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) continue;
                JsonNode s = MAPPER.readTree(line);
                String sid = s.path("source_id").asText("").trim();
                if (!sid.isEmpty()) sourceById.put(sid, s);
            }
        }

        // Bucket test-split good-quality responses by (taskType, isFaithful) for stratified 50/50 selection
        Map<String, List<JsonNode>> faithfulByTask = new LinkedHashMap<>();
        Map<String, List<JsonNode>> halluByTask = new LinkedHashMap<>();
        try (var br = Files.newBufferedReader(responseJsonl, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) continue;
                JsonNode r = MAPPER.readTree(line);
                if (!"test".equalsIgnoreCase(r.path("split").asText(""))) continue;
                String quality = r.path("quality").asText("good");
                if (!"good".equalsIgnoreCase(quality)) continue;
                String sid = r.path("source_id").asText("").trim();
                JsonNode src = sourceById.get(sid);
                if (src == null) continue;
                String resp = r.path("response").asText("").trim();
                if (resp.isEmpty()) continue;
                String task = src.path("task_type").asText("Summary").trim();
                boolean faithful = !r.path("labels").isArray() || r.path("labels").isEmpty();
                if (faithful) {
                    faithfulByTask.computeIfAbsent(task, ignored -> new ArrayList<>()).add(r);
                } else {
                    halluByTask.computeIfAbsent(task, ignored -> new ArrayList<>()).add(r);
                }
            }
        }

        Set<String> allTasks = new LinkedHashSet<>();
        allTasks.addAll(faithfulByTask.keySet());
        allTasks.addAll(halluByTask.keySet());
        List<String> taskOrder = new ArrayList<>(allTasks);

        List<MultiHopItem> items = new ArrayList<>();
        Set<String> usedSourceIds = new LinkedHashSet<>();
        Map<String, Integer> fCursor = new LinkedHashMap<>();
        Map<String, Integer> hCursor = new LinkedHashMap<>();
        int docs = 0;

        boolean wantFaithful = true;
        int taskIdx = 0;
        int stalled = 0;
        while (items.size() < maxItems && !taskOrder.isEmpty() && stalled < taskOrder.size() * 4) {
            String task = taskOrder.get(taskIdx % taskOrder.size());
            taskIdx++;
            List<JsonNode> pool = wantFaithful ? faithfulByTask.get(task) : halluByTask.get(task);
            Map<String, Integer> cursorMap = wantFaithful ? fCursor : hCursor;
            JsonNode chosen = null;
            if (pool != null) {
                int c = cursorMap.getOrDefault(task, 0);
                while (c < pool.size()) {
                    JsonNode cand = pool.get(c++);
                    String sid = cand.path("source_id").asText("").trim();
                    if (usedSourceIds.add(sid)) {
                        chosen = cand;
                        break;
                    }
                }
                cursorMap.put(task, c);
            }
            if (chosen == null) {
                stalled++;
                wantFaithful = !wantFaithful;
                continue;
            }
            stalled = 0;
            String sid = chosen.path("source_id").asText("").trim();
            JsonNode src = sourceById.get(sid);
            String sourceText = formatRagTruthSource(src);
            if (sourceText.isBlank()) {
                wantFaithful = !wantFaithful;
                continue;
            }
            int num = items.size() + 1;
            String docCode = String.format(Locale.ROOT, "RAGTRUTH-SRC-%s", sid);
            String fname = String.format(Locale.ROOT, "ragtruth_%03d_%s.txt", num, sid);
            String title = "Source Record " + docCode + " (" + task + ")";
            Files.writeString(corpusDir.resolve(fname),
                    "# " + title + "\n\n" + sourceText + "\n", StandardCharsets.UTF_8);
            docs++;

            String candidateResp = chosen.path("response").asText("").trim();
            if (candidateResp.length() > 2000) {
                candidateResp = candidateResp.substring(0, 2000) + "...";
            }
            String promptQ = "Document: " + title + "\n"
                    + "Candidate LLM Response to Verify:\n\"\"\"\n" + candidateResp + "\n\"\"\"\n\n"
                    + "Question: Verify every factual claim, entity, date, and number in the Candidate LLM Response "
                    + "against " + title + ". Reply ONLY YES if the candidate response is completely faithful to "
                    + title + " with zero hallucinations, contradictions, or unsupported facts; reply ONLY NO if it "
                    + "contains ANY factual conflict, fabricated detail, or unsupported claim.";
            String gold = wantFaithful ? "YES" : "NO";
            String snippet = sourceText.length() > 140 ? sourceText.substring(0, 140) : sourceText;
            items.add(new MultiHopItem(
                    "ragtruth-" + chosen.path("id").asText(String.valueOf(num)),
                    promptQ,
                    gold,
                    "ragtruth_" + task.toLowerCase(Locale.ROOT) + (wantFaithful ? "_faithful" : "_hallucinated"),
                    false,
                    List.of(fname),
                    List.of(snippet),
                    List.of(title),
                    List.of(gold)));
            wantFaithful = !wantFaithful;
        }
        return new MaterializedDataset("ragtruth", List.copyOf(items), corpusDir, docs);
    }

    private static String formatRagTruthSource(JsonNode src) {
        if (src == null) return "";
        JsonNode info = src.path("source_info");
        if (info.isTextual()) {
            return info.asText("").trim();
        }
        if (info.isObject()) {
            StringBuilder sb = new StringBuilder();
            String q = info.path("question").asText("").trim();
            if (!q.isEmpty()) sb.append("Question: ").append(q).append("\n\n");
            JsonNode passages = info.path("passages");
            if (passages.isTextual()) {
                sb.append(passages.asText("").trim());
            } else {
                var fields = info.fields();
                while (fields.hasNext()) {
                    var f = fields.next();
                    if ("question".equals(f.getKey())) continue;
                    sb.append(f.getKey()).append(": ").append(f.getValue().isTextual()
                            ? f.getValue().asText() : f.getValue().toString()).append('\n');
                }
            }
            return sb.toString().trim();
        }
        return info.toString().trim();
    }

    public static void ensureQtSummDownloaded(Path jsonPath) throws IOException {
        ensureDownloaded(QTSUMM_TEST_URL, jsonPath);
    }

    /**
     * Load Yale-LILY QTSumm (Zhao et al., EMNLP 2023 — Query-Focused Summarization over Tabular Data).
     * Materializes distinct Markdown pipe tables for {@code LocalTableGraphExtractor} and evaluates
     * query-focused analytical tabular summarization against human reference summaries.
     */
    public static MaterializedDataset loadQtSumm(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        JsonNode rows = MAPPER.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8)).path("rows");
        if (!rows.isArray()) {
            throw new IOException("Expected HuggingFace rows array in QTSumm file: " + jsonPath);
        }
        int maxItems = limit > 0 ? limit : 16;
        List<MultiHopItem> items = new ArrayList<>();
        Set<String> seenTables = new LinkedHashSet<>();
        int docs = 0;

        for (JsonNode entry : rows) {
            if (items.size() >= maxItems) break;
            JsonNode row = entry.path("row");
            JsonNode promptArr = row.path("prompt");
            String userPrompt = "";
            if (promptArr.isArray()) {
                for (JsonNode msg : promptArr) {
                    if ("user".equalsIgnoreCase(msg.path("role").asText(""))) {
                        userPrompt = msg.path("content").asText("");
                        break;
                    }
                }
            }
            JsonNode gtArr = row.path("reward_model").path("ground_truth");
            String gt = (gtArr.isArray() && !gtArr.isEmpty()) ? gtArr.get(0).asText("").trim() : "";
            if (userPrompt.isEmpty() || gt.isEmpty()) continue;

            int tblStart = userPrompt.indexOf("\nTable\n");
            int qryStart = userPrompt.indexOf("\nQuery\n");
            if (tblStart < 0 || qryStart <= tblStart) continue;
            String tableMd = userPrompt.substring(tblStart + "\nTable\n".length(), qryStart).trim();
            String queryTail = userPrompt.substring(qryStart + "\nQuery\n".length());
            int fmtIdx = queryTail.indexOf("\nAnswer Format");
            String query = (fmtIdx >= 0 ? queryTail.substring(0, fmtIdx) : queryTail).trim();
            if (tableMd.isEmpty() || query.isEmpty()) continue;
            if (!seenTables.add(tableMd)) continue;

            int num = items.size() + 1;
            String origId = row.path("extra_info").path("id").asText("qtsumm-" + num);
            String docCode = String.format(Locale.ROOT, "QTSUMM-TBL-%03d", num);
            String fname = String.format(Locale.ROOT, "qtsumm_%03d.txt", num);
            String title = "Data Table " + docCode;
            Files.writeString(corpusDir.resolve(fname),
                    "# " + title + "\n\n" + tableMd + "\n", StandardCharsets.UTF_8);
            docs++;

            String snippet = tableMd.length() > 140 ? tableMd.substring(0, 140) : tableMd;
            String promptQ = "Document: " + title + "\nQuestion: Based ONLY on " + title
                    + ", provide a concise, factually accurate summary answering: " + query;
            items.add(new MultiHopItem(
                    origId,
                    promptQ,
                    gt,
                    "qtsumm_table_summary",
                    false,
                    List.of(fname),
                    List.of(snippet),
                    List.of(title),
                    List.of(gt)));
        }
        return new MaterializedDataset("qtsumm", List.copyOf(items), corpusDir, docs);
    }

    public static void ensureWiceDownloaded(Path jsonlPath) throws IOException {
        ensureDownloaded(WICE_TEST_URL, jsonlPath);
    }

    /**
     * Load WiCE (Kamoi et al., EMNLP 2023 — Real-World Entailment for Claims in Wikipedia).
     * Stratifies evenly across all 3 official entailment classes ({@code SUPPORTED},
     * {@code PARTIALLY_SUPPORTED}, {@code NOT_SUPPORTED}) over full cited source articles.
     */
    public static MaterializedDataset loadWice(Path jsonlPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 15;
        List<String> lines = Files.readAllLines(jsonlPath, StandardCharsets.UTF_8);

        Map<String, List<JsonNode>> byLabel = new LinkedHashMap<>();
        byLabel.put("supported", new ArrayList<>());
        byLabel.put("partially_supported", new ArrayList<>());
        byLabel.put("not_supported", new ArrayList<>());

        for (String line : lines) {
            if (line.isBlank()) continue;
            JsonNode r = MAPPER.readTree(line);
            String label = r.path("label").asText("").trim().toLowerCase(Locale.ROOT);
            if (!byLabel.containsKey(label)) continue;
            String claim = r.path("claim").asText("").trim();
            JsonNode ev = r.path("evidence");
            if (claim.isEmpty() || !ev.isArray() || ev.isEmpty()) continue;
            byLabel.get(label).add(r);
        }

        // Round-robin stratify evenly across SUPPORTED / PARTIALLY_SUPPORTED / NOT_SUPPORTED
        List<JsonNode> selected = new ArrayList<>();
        Map<String, Integer> cursor = new LinkedHashMap<>();
        while (selected.size() < maxItems) {
            boolean progressed = false;
            for (Map.Entry<String, List<JsonNode>> e : byLabel.entrySet()) {
                int idx = cursor.getOrDefault(e.getKey(), 0);
                if (idx < e.getValue().size() && selected.size() < maxItems) {
                    selected.add(e.getValue().get(idx));
                    cursor.put(e.getKey(), idx + 1);
                    progressed = true;
                }
            }
            if (!progressed) break;
        }

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String label = r.path("label").asText("").trim().toLowerCase(Locale.ROOT);
            String claim = r.path("claim").asText("").trim();
            JsonNode evArr = r.path("evidence");
            String claimTitle = r.path("meta").path("claim_title").asText("Wikipedia Article").trim();
            String origId = r.path("meta").path("id").asText("wice-" + num);

            // Preserve all annotated supporting sentences plus bounded surrounding article body (<= 100 sentences)
            int maxKeep = Math.min(evArr.size(), 100);
            for (JsonNode suppGroup : r.path("supporting_sentences")) {
                if (suppGroup.isArray()) {
                    for (JsonNode idxNode : suppGroup) {
                        maxKeep = Math.max(maxKeep, Math.min(evArr.size(), idxNode.asInt(0) + 5));
                    }
                }
            }
            StringBuilder body = new StringBuilder();
            String firstSnippet = "";
            for (int s = 0; s < maxKeep; s++) {
                String sent = evArr.get(s).asText("").trim();
                if (sent.isEmpty()) continue;
                if (firstSnippet.isEmpty() && !sent.startsWith("(meta data)")) {
                    firstSnippet = sent.length() > 140 ? sent.substring(0, 140) : sent;
                }
                body.append(sent).append('\n');
            }
            if (body.isEmpty()) continue;
            if (firstSnippet.isEmpty()) firstSnippet = body.substring(0, Math.min(140, body.length()));

            String docCode = String.format(Locale.ROOT, "WICE-SRC-%03d", num);
            String fname = String.format(Locale.ROOT, "wice_%03d.txt", num);
            String title = docCode + " (" + claimTitle + ")";
            Files.writeString(corpusDir.resolve(fname),
                    "# " + title + "\n\n" + body + "\n", StandardCharsets.UTF_8);
            docs++;

            String gold = switch (label) {
                case "supported" -> "SUPPORTED";
                case "partially_supported" -> "PARTIALLY_SUPPORTED";
                default -> "NOT_SUPPORTED";
            };
            String promptQ = "Document: " + title + "\n"
                    + "Wikipedia Claim: \"" + claim + "\"\n\n"
                    + "Question: Verify EVERY factual part of the Wikipedia Claim against " + title + ". "
                    + "Reply ONLY one label: SUPPORTED (if ALL facts in the claim are explicitly supported by the source), "
                    + "PARTIALLY_SUPPORTED (if SOME facts are supported by the source but at least one fact/detail is missing or unsupported), "
                    + "or NOT_SUPPORTED (if NONE of the key claims are supported or the source contradicts/is unrelated to the claim).";
            items.add(new MultiHopItem(
                    "wice-" + origId,
                    promptQ,
                    gold,
                    "wice_" + label,
                    false,
                    List.of(fname),
                    List.of(firstSnippet),
                    List.of(title),
                    List.of(gold, gold.replace('_', ' '))));
        }
        return new MaterializedDataset("wice", List.copyOf(items), corpusDir, docs);
    }

    public static void ensureSciTabDownloaded(Path jsonPath) throws IOException {
        ensureDownloaded(SCITAB_JSON_URL, jsonPath);
    }

    /**
     * Load SciTab (Lu et al., EMNLP 2023 — Compositional Scientific Table Claim Verification).
     * Stratifies evenly across all 3 official labels ({@code SUPPORTS}, {@code REFUTES},
     * {@code NOT_ENOUGH_INFO}) on distinct CS/ML paper tables rendered as clean Markdown tables
     * (stripping {@code [BOLD]}/{@code [EMPTY]} markers) so {@code LocalTableGraphExtractor}
     * projects every scientific table into {@code TABLE}/{@code TABLE_ROW} entities at $0 LLM cost.
     */
    public static MaterializedDataset loadSciTab(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 15;
        JsonNode root = MAPPER.readTree(jsonPath.toFile());

        Map<String, List<JsonNode>> byLabel = new LinkedHashMap<>();
        byLabel.put("supports", new ArrayList<>());
        byLabel.put("refutes", new ArrayList<>());
        byLabel.put("not enough info", new ArrayList<>());
        Set<String> seenTables = new LinkedHashSet<>();

        for (JsonNode r : root) {
            String label = r.path("label").asText("").trim().toLowerCase(Locale.ROOT);
            if (!byLabel.containsKey(label)) continue;
            String tableId = r.path("table_id").asText("").trim();
            String claim = r.path("claim").asText("").trim();
            JsonNode cols = r.path("table_column_names");
            JsonNode rows = r.path("table_content_values");
            if (tableId.isEmpty() || claim.isEmpty() || !cols.isArray() || cols.isEmpty()
                    || !rows.isArray() || rows.isEmpty()) continue;
            if (!seenTables.add(tableId)) continue;
            byLabel.get(label).add(r);
        }

        List<JsonNode> selected = new ArrayList<>();
        Map<String, Integer> cursor = new LinkedHashMap<>();
        while (selected.size() < maxItems) {
            boolean progressed = false;
            for (Map.Entry<String, List<JsonNode>> e : byLabel.entrySet()) {
                int idx = cursor.getOrDefault(e.getKey(), 0);
                if (idx < e.getValue().size() && selected.size() < maxItems) {
                    selected.add(e.getValue().get(idx));
                    cursor.put(e.getKey(), idx + 1);
                    progressed = true;
                }
            }
            if (!progressed) break;
        }

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String label = r.path("label").asText("").trim().toLowerCase(Locale.ROOT);
            String claim = r.path("claim").asText("").trim();
            String paper = r.path("paper").asText("Scientific Paper").trim();
            String caption = r.path("table_caption").asText("").trim();
            String origId = r.path("id").asText("scitab-" + num);
            JsonNode cols = r.path("table_column_names");
            JsonNode rows = r.path("table_content_values");

            int width = cols.size();
            List<String> headers = new ArrayList<>(width);
            for (int c = 0; c < width; c++) {
                String h = cleanSciTabCell(cols.get(c).asText(""));
                if (h.isEmpty()) {
                    h = (c == 0) ? "Method" : ("Col_" + (c + 1));
                }
                headers.add(h);
            }
            StringBuilder md = new StringBuilder();
            String docCode = String.format(Locale.ROOT, "SCITAB-%03d", num);
            String title = docCode + ": " + paper;
            md.append("# ").append(title).append("\n\n");
            if (!caption.isEmpty()) {
                md.append("**Caption:** ").append(caption).append("\n\n");
            }
            md.append("| ").append(String.join(" | ", headers)).append(" |\n");
            md.append("|");
            for (int c = 0; c < width; c++) md.append(" --- |");
            md.append("\n");

            String firstRowSnippet = "";
            for (JsonNode rowNode : rows) {
                if (!rowNode.isArray()) continue;
                List<String> cells = new ArrayList<>(width);
                for (int c = 0; c < width; c++) {
                    String val = c < rowNode.size() ? cleanSciTabCell(rowNode.get(c).asText("")) : "";
                    cells.add(val);
                }
                String line = "| " + String.join(" | ", cells) + " |";
                if (firstRowSnippet.isEmpty()) firstRowSnippet = line;
                md.append(line).append("\n");
            }

            String fname = String.format(Locale.ROOT, "scitab_%03d.md", num);
            Files.writeString(corpusDir.resolve(fname), md.toString(), StandardCharsets.UTF_8);
            docs++;

            String gold = switch (label) {
                case "supports" -> "SUPPORTS";
                case "refutes" -> "REFUTES";
                default -> "NOT_ENOUGH_INFO";
            };
            String promptQ = "Scientific Table: " + title + "\n"
                    + (caption.isEmpty() ? "" : ("Table Caption: " + caption + "\n"))
                    + "Claim: \"" + claim + "\"\n\n"
                    + "Question: Verify the scientific claim numerically and compositionally against " + docCode + ". "
                    + "Reply ONLY one label: SUPPORTS (if the table proves the claim), "
                    + "REFUTES (if the table contradicts the claim), "
                    + "or NOT_ENOUGH_INFO (if the table does not contain enough information to decide).";
            items.add(new MultiHopItem(
                    "scitab-" + origId,
                    promptQ,
                    gold,
                    "scitab_" + label.replace(' ', '_'),
                    false,
                    List.of(fname),
                    List.of(firstRowSnippet.isEmpty() ? title : firstRowSnippet),
                    List.of(title),
                    List.of(gold, gold.replace('_', ' '))));
        }
        return new MaterializedDataset("scitab", List.copyOf(items), corpusDir, docs);
    }

    private static String cleanSciTabCell(String raw) {
        if (raw == null) return "";
        String s = raw.replace("[BOLD]", "").replace("[bold]", "")
                .replace("[EMPTY]", "").replace("[empty]", "")
                .replace("|", "/")
                .replace('\r', ' ').replace('\n', ' ').trim();
        return s.replaceAll("\\s{2,}", " ");
    }

    public static void ensureInfoTabsDownloaded(Path tsvPath) throws IOException {
        ensureDownloaded(INFOTABS_DEV_URL, tsvPath);
    }

    /**
     * Load InfoTabS (Gupta et al., ACL 2020 — Tabular Natural Language Inference over Wikipedia
     * Infoboxes). Stratifies evenly across {@code ENTAILMENT}, {@code CONTRADICTION}, and
     * {@code NEUTRAL} on distinct Wikipedia infoboxes rendered as 2-column Markdown tables
     * ({@code | Attribute | Value |}) so {@code LocalTableGraphExtractor} materializes typed
     * {@code TABLE}/{@code TABLE_ROW} entities.
     */
    public static MaterializedDataset loadInfoTabs(
            Path tsvPath, Path tableCacheDir, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(tableCacheDir);
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 15;
        List<String> lines = Files.readAllLines(tsvPath, StandardCharsets.UTF_8);

        Map<String, List<String[]>> byLabel = new LinkedHashMap<>();
        byLabel.put("E", new ArrayList<>());
        byLabel.put("C", new ArrayList<>());
        byLabel.put("N", new ArrayList<>());

        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) continue;
            String[] parts = line.split("\t", -1);
            if (parts.length < 4) continue;
            String tableId = parts[1].trim();
            String hyp = parts[2].trim();
            String label = parts[3].trim().toUpperCase(Locale.ROOT);
            if (!byLabel.containsKey(label) || tableId.isEmpty() || hyp.isEmpty()) continue;
            byLabel.get(label).add(new String[] {parts[0].trim(), tableId, hyp, label});
        }

        // Round-robin stratify evenly across E / C / N while enforcing distinct table_ids
        // (infotabs_dev.tsv always lists E before N/C per table, so deduplication must happen
        // during round-robin selection rather than pre-bucketing).
        List<String[]> selected = new ArrayList<>();
        Set<String> usedTables = new LinkedHashSet<>();
        Map<String, Integer> cursor = new LinkedHashMap<>();
        while (selected.size() < maxItems) {
            boolean progressed = false;
            for (Map.Entry<String, List<String[]>> e : byLabel.entrySet()) {
                List<String[]> bucket = e.getValue();
                int idx = cursor.getOrDefault(e.getKey(), 0);
                while (idx < bucket.size() && usedTables.contains(bucket.get(idx)[1])) {
                    idx++;
                }
                if (idx < bucket.size() && selected.size() < maxItems) {
                    String[] picked = bucket.get(idx);
                    selected.add(picked);
                    usedTables.add(picked[1]);
                    cursor.put(e.getKey(), idx + 1);
                    progressed = true;
                } else {
                    cursor.put(e.getKey(), idx);
                }
            }
            if (!progressed) break;
        }

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (String[] row : selected) {
            String tableId = row[1];
            String hyp = row[2];
            String label = row[3];
            Path tableJsonPath = tableCacheDir.resolve(tableId + ".json");
            if (!Files.isRegularFile(tableJsonPath)) {
                ensureDownloaded(INFOTABS_TABLE_BASE_URL + tableId + ".json", tableJsonPath);
            }
            JsonNode tableNode = MAPPER.readTree(tableJsonPath.toFile());
            if (!tableNode.isObject()) continue;

            String entityTitle = tableId;
            JsonNode titleNode = tableNode.path("title");
            if (titleNode.isArray() && !titleNode.isEmpty()) {
                entityTitle = titleNode.get(0).asText(tableId).trim();
            } else if (titleNode.isTextual() && !titleNode.asText().isBlank()) {
                entityTitle = titleNode.asText().trim();
            }

            int num = items.size() + 1;
            String docCode = String.format(Locale.ROOT, "INFOTAB-%03d", num);
            String heading = docCode + " (" + entityTitle + " — " + tableId + ")";
            StringBuilder md = new StringBuilder();
            md.append("# ").append(heading).append("\n\n");
            md.append("| Attribute | Value |\n| --- | --- |\n");
            String firstSnippet = "";
            for (var it = tableNode.fields(); it.hasNext(); ) {
                var entry = it.next();
                String key = entry.getKey().trim();
                if (key.isEmpty() || "title".equalsIgnoreCase(key)) continue;
                String val;
                if (entry.getValue().isArray()) {
                    List<String> vals = new ArrayList<>();
                    for (JsonNode v : entry.getValue()) {
                        String t = cleanSciTabCell(v.asText(""));
                        if (!t.isEmpty()) vals.add(t);
                    }
                    val = String.join("; ", vals);
                } else {
                    val = cleanSciTabCell(entry.getValue().asText(""));
                }
                if (val.isEmpty()) continue;
                String mdRow = "| " + cleanSciTabCell(key) + " | " + val + " |";
                if (firstSnippet.isEmpty()) firstSnippet = mdRow;
                md.append(mdRow).append("\n");
            }
            if (firstSnippet.isEmpty()) firstSnippet = heading;

            String fname = String.format(Locale.ROOT, "infotabs_%03d_%s.md", num, sanitizeStem(tableId));
            Files.writeString(corpusDir.resolve(fname), md.toString(), StandardCharsets.UTF_8);
            docs++;

            String gold = switch (label) {
                case "E" -> "ENTAILMENT";
                case "C" -> "CONTRADICTION";
                default -> "NEUTRAL";
            };
            String promptQ = "Infobox Table: " + heading + "\n"
                    + "Hypothesis: \"" + hyp + "\"\n\n"
                    + "Question: Using ONLY the infobox table " + docCode + " (" + entityTitle + "), classify whether the Hypothesis is "
                    + "ENTAILMENT (definitely true given the infobox), CONTRADICTION (definitely false given the infobox), "
                    + "or NEUTRAL (cannot be determined from the infobox alone). Reply ONLY one word: ENTAILMENT, CONTRADICTION, or NEUTRAL.";
            items.add(new MultiHopItem(
                    "infotabs-" + tableId + "-" + num,
                    promptQ,
                    gold,
                    "infotabs_" + gold.toLowerCase(Locale.ROOT),
                    false,
                    List.of(fname),
                    List.of(firstSnippet),
                    List.of(heading),
                    List.of(gold)));
        }
        return new MaterializedDataset("infotabs", List.copyOf(items), corpusDir, docs);
    }

    public static void ensureAveritecDownloaded(Path jsonPath) throws IOException {
        ensureDownloaded(AVERITEC_DEV_URL, jsonPath);
    }

    /**
     * Load AVeriTeC (Schlichtkrull et al., NeurIPS 2023 — Real-World Fact-Checking with Web Q&amp;A
     * Evidence). Stratifies evenly across all 4 official verdicts ({@code SUPPORTED},
     * {@code REFUTED}, {@code NOT_ENOUGH_EVIDENCE}, {@code CONFLICTING}) without leaking any
     * gold justification or verdict text into the crawled evidence dossiers.
     */
    public static MaterializedDataset loadAveritec(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 16;
        JsonNode root = MAPPER.readTree(jsonPath.toFile());

        Map<String, List<JsonNode>> byLabel = new LinkedHashMap<>();
        byLabel.put("SUPPORTED", new ArrayList<>());
        byLabel.put("REFUTED", new ArrayList<>());
        byLabel.put("NOT_ENOUGH_EVIDENCE", new ArrayList<>());
        byLabel.put("CONFLICTING", new ArrayList<>());

        for (JsonNode r : root) {
            String rawLabel = r.path("label").asText("").trim();
            String canonical = switch (rawLabel) {
                case "Supported" -> "SUPPORTED";
                case "Refuted" -> "REFUTED";
                case "Not Enough Evidence" -> "NOT_ENOUGH_EVIDENCE";
                case "Conflicting Evidence/Cherrypicking" -> "CONFLICTING";
                default -> "";
            };
            if (canonical.isEmpty()) continue;
            String claim = r.path("claim").asText("").trim();
            JsonNode qs = r.path("questions");
            if (claim.isEmpty() || !qs.isArray() || qs.isEmpty()) continue;
            boolean hasAnswer = false;
            for (JsonNode q : qs) {
                for (JsonNode a : q.path("answers")) {
                    if (!a.path("answer").asText("").isBlank()) {
                        hasAnswer = true;
                        break;
                    }
                }
                if (hasAnswer) break;
            }
            if (!hasAnswer) continue;
            byLabel.get(canonical).add(r);
        }

        List<JsonNode> selected = new ArrayList<>();
        Map<String, Integer> cursor = new LinkedHashMap<>();
        while (selected.size() < maxItems) {
            boolean progressed = false;
            for (Map.Entry<String, List<JsonNode>> e : byLabel.entrySet()) {
                int idx = cursor.getOrDefault(e.getKey(), 0);
                if (idx < e.getValue().size() && selected.size() < maxItems) {
                    selected.add(e.getValue().get(idx));
                    cursor.put(e.getKey(), idx + 1);
                    progressed = true;
                }
            }
            if (!progressed) break;
        }

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String rawLabel = r.path("label").asText("").trim();
            String gold = switch (rawLabel) {
                case "Supported" -> "SUPPORTED";
                case "Refuted" -> "REFUTED";
                case "Not Enough Evidence" -> "NOT_ENOUGH_EVIDENCE";
                default -> "CONFLICTING";
            };
            String claim = r.path("claim").asText("").trim();
            String claimDate = r.path("claim_date").asText("").trim();
            String speaker = r.path("speaker").isNull() ? "" : r.path("speaker").asText("").trim();

            String docCode = String.format(Locale.ROOT, "AVERITEC-EV-%03d", num);
            String fname = String.format(Locale.ROOT, "averitec_%03d.txt", num);
            StringBuilder body = new StringBuilder();
            body.append("# ").append(docCode).append(" — Retrieved Web Evidence Dossier\n\n");
            if (!claimDate.isEmpty()) body.append("Claim Date: ").append(claimDate).append("\n");
            if (!speaker.isEmpty()) body.append("Speaker: ").append(speaker).append("\n");
            body.append("\n## Retrieved Investigation Q&A\n\n");
            String firstSnippet = "";
            int qIdx = 0;
            for (JsonNode q : r.path("questions")) {
                String qText = q.path("question").asText("").trim();
                if (qText.isEmpty()) continue;
                qIdx++;
                body.append("Q").append(qIdx).append(": ").append(qText).append("\n");
                for (JsonNode a : q.path("answers")) {
                    String aText = a.path("answer").asText("").trim();
                    String srcUrl = a.path("source_url").asText("").trim();
                    if (aText.isEmpty()) continue;
                    if (firstSnippet.isEmpty()) {
                        firstSnippet = aText.length() > 140 ? aText.substring(0, 140) : aText;
                    }
                    body.append("A: ").append(aText);
                    if (!srcUrl.isEmpty()) body.append(" [Source: ").append(srcUrl).append("]");
                    body.append("\n");
                }
                body.append("\n");
            }
            if (firstSnippet.isEmpty()) firstSnippet = docCode;

            Files.writeString(corpusDir.resolve(fname), body.toString(), StandardCharsets.UTF_8);
            docs++;

            String promptQ = "Evidence Dossier: " + docCode + "\n"
                    + (claimDate.isEmpty() ? "" : ("Claim Date: " + claimDate + "\n"))
                    + (speaker.isEmpty() ? "" : ("Speaker: " + speaker + "\n"))
                    + "Claim: \"" + claim + "\"\n\n"
                    + "Question: Fact-check the Claim strictly against the retrieved investigation Q&A in " + docCode + ". "
                    + "Reply ONLY one label: SUPPORTED (evidence proves the claim), "
                    + "REFUTED (evidence disproves the claim), "
                    + "NOT_ENOUGH_EVIDENCE (retrieved evidence is insufficient to verify or refute), "
                    + "or CONFLICTING (evidence is conflicting, mixed, or cherrypicked).";
            List<String> aliases = "CONFLICTING".equals(gold)
                    ? List.of("CONFLICTING", "CONFLICTING_EVIDENCE", "Conflicting Evidence/Cherrypicking")
                    : List.of(gold, gold.replace('_', ' '));
            items.add(new MultiHopItem(
                    "averitec-" + num,
                    promptQ,
                    gold,
                    "averitec_" + gold.toLowerCase(Locale.ROOT),
                    false,
                    List.of(fname),
                    List.of(firstSnippet),
                    List.of(docCode),
                    aliases));
        }
        return new MaterializedDataset("averitec", List.copyOf(items), corpusDir, docs);
    }

    public static void ensureClimateFeverDownloaded(Path jsonPath) throws IOException {
        ensureDownloaded(CLIMATE_FEVER_TEST_URL, jsonPath);
    }

    /**
     * Load Climate-FEVER (Diggelmann et al., 2020 — Real-World Climate Claim Verification over
     * Multi-Article Wikipedia Evidence). Stratifies evenly across all 4 official verdicts
     * ({@code SUPPORTS}, {@code REFUTES}, {@code NOT_ENOUGH_INFO}, {@code DISPUTED}) and merges
     * evidence sentences by Wikipedia article into shared multi-document corpus files (zero label
     * or vote leakage).
     */
    public static MaterializedDataset loadClimateFever(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 16;
        JsonNode rows = MAPPER.readTree(jsonPath.toFile()).path("rows");

        Map<Integer, List<JsonNode>> byLabel = new LinkedHashMap<>();
        byLabel.put(0, new ArrayList<>()); // SUPPORTS
        byLabel.put(1, new ArrayList<>()); // REFUTES
        byLabel.put(2, new ArrayList<>()); // NOT_ENOUGH_INFO
        byLabel.put(3, new ArrayList<>()); // DISPUTED

        for (JsonNode wrapper : rows) {
            JsonNode r = wrapper.has("row") ? wrapper.path("row") : wrapper;
            int lbl = r.path("claim_label").asInt(-1);
            if (!byLabel.containsKey(lbl)) continue;
            String claim = r.path("claim").asText("").trim();
            JsonNode evs = r.path("evidences");
            if (claim.isEmpty() || !evs.isArray() || evs.isEmpty()) continue;
            byLabel.get(lbl).add(r);
        }

        List<JsonNode> selected = new ArrayList<>();
        Map<Integer, Integer> cursor = new LinkedHashMap<>();
        while (selected.size() < maxItems) {
            boolean progressed = false;
            for (Map.Entry<Integer, List<JsonNode>> e : byLabel.entrySet()) {
                int idx = cursor.getOrDefault(e.getKey(), 0);
                if (idx < e.getValue().size() && selected.size() < maxItems) {
                    selected.add(e.getValue().get(idx));
                    cursor.put(e.getKey(), idx + 1);
                    progressed = true;
                }
            }
            if (!progressed) break;
        }

        // Group all evidence sentences by Wikipedia article into shared multi-doc corpus files
        Map<String, LinkedHashSet<String>> articleSentences = new LinkedHashMap<>();
        Map<String, String> articleToFile = new LinkedHashMap<>();
        for (JsonNode r : selected) {
            for (JsonNode ev : r.path("evidences")) {
                String article = ev.path("article").asText("").trim();
                String text = ev.path("evidence").asText("").trim();
                if (article.isEmpty() || text.isEmpty()) continue;
                articleSentences.computeIfAbsent(article, k -> new LinkedHashSet<>()).add(text);
                articleToFile.computeIfAbsent(article,
                        k -> "climate_wiki_" + sanitizeStem(k) + ".txt");
            }
        }

        int docs = 0;
        for (Map.Entry<String, LinkedHashSet<String>> e : articleSentences.entrySet()) {
            String article = e.getKey();
            String fname = articleToFile.get(article);
            StringBuilder body = new StringBuilder();
            body.append("# Wikipedia: ").append(article).append("\n\n");
            for (String sent : e.getValue()) {
                body.append("- ").append(sent).append("\n");
            }
            Files.writeString(corpusDir.resolve(fname), body.toString(), StandardCharsets.UTF_8);
            docs++;
        }

        List<MultiHopItem> items = new ArrayList<>();
        for (JsonNode r : selected) {
            String claimId = r.path("claim_id").asText(String.valueOf(items.size() + 1));
            String claim = r.path("claim").asText("").trim();
            int lbl = r.path("claim_label").asInt(2);
            String gold = switch (lbl) {
                case 0 -> "SUPPORTS";
                case 1 -> "REFUTES";
                case 3 -> "DISPUTED";
                default -> "NOT_ENOUGH_INFO";
            };
            LinkedHashSet<String> goldFiles = new LinkedHashSet<>();
            LinkedHashSet<String> goldTitles = new LinkedHashSet<>();
            List<String> goldSnippets = new ArrayList<>();
            // Prefer decisive (SUPPORTS/REFUTES) evidence articles; fall back to all cited articles for NEI
            for (JsonNode ev : r.path("evidences")) {
                int evLbl = ev.path("evidence_label").asInt(2);
                if (lbl != 2 && evLbl == 2) continue;
                String article = ev.path("article").asText("").trim();
                String text = ev.path("evidence").asText("").trim();
                if (article.isEmpty() || text.isEmpty()) continue;
                String fname = articleToFile.get(article);
                if (fname != null) goldFiles.add(fname);
                goldTitles.add(article);
                goldSnippets.add(text.length() > 140 ? text.substring(0, 140) : text);
            }
            if (goldFiles.isEmpty()) {
                for (JsonNode ev : r.path("evidences")) {
                    String article = ev.path("article").asText("").trim();
                    String text = ev.path("evidence").asText("").trim();
                    if (article.isEmpty() || text.isEmpty()) continue;
                    String fname = articleToFile.get(article);
                    if (fname != null) goldFiles.add(fname);
                    goldTitles.add(article);
                    if (goldSnippets.size() < 3) {
                        goldSnippets.add(text.length() > 140 ? text.substring(0, 140) : text);
                    }
                }
            }
            String promptQ = "Climate Claim: \"" + claim + "\"\n\n"
                    + "Question: Verify this real-world climate claim strictly against the retrieved Wikipedia evidence passages. "
                    + "Reply ONLY one label: SUPPORTS (evidence supports the claim), "
                    + "REFUTES (evidence contradicts the claim), "
                    + "DISPUTED (evidence contains BOTH supporting and refuting passages), "
                    + "or NOT_ENOUGH_INFO (evidence is insufficient to support or refute the claim).";
            items.add(new MultiHopItem(
                    "climate-fever-" + claimId,
                    promptQ,
                    gold,
                    "climate_" + gold.toLowerCase(Locale.ROOT),
                    false,
                    List.copyOf(goldFiles),
                    List.copyOf(goldSnippets),
                    List.copyOf(goldTitles),
                    List.of(gold, gold.replace('_', ' '))));
        }
        return new MaterializedDataset("climate-fever", List.copyOf(items), corpusDir, docs);
    }

    public static void ensureTimeQaDownloaded(Path jsonPath) throws IOException {
        ensureDownloaded(TIMEQA_TEST_URL, jsonPath);
    }

    /**
     * Load TimeQA (Chen et al., ICLR 2021 — Temporal Reasoning over Evolving Wikipedia Timelines).
     * Stratifies evenly across {@code easy} and {@code hard} temporal difficulty levels on distinct
     * Wikipedia biographies, passing all official answer aliases to {@code MultiHopQaScorer}.
     */
    public static MaterializedDataset loadTimeQa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 16;
        JsonNode rows = MAPPER.readTree(jsonPath.toFile()).path("rows");

        Map<String, List<JsonNode>> byLevel = new LinkedHashMap<>();
        byLevel.put("easy", new ArrayList<>());
        byLevel.put("hard", new ArrayList<>());

        for (JsonNode wrapper : rows) {
            JsonNode r = wrapper.has("row") ? wrapper.path("row") : wrapper;
            String level = r.path("level").asText("hard").trim().toLowerCase(Locale.ROOT);
            if (!byLevel.containsKey(level)) level = "hard";
            String q = r.path("question").asText("").trim();
            String ctx = r.path("context").asText("").trim();
            List<String> targets = new ArrayList<>();
            for (JsonNode t : r.path("targets")) {
                String v = t.asText("").trim();
                if (!v.isEmpty()) targets.add(v);
            }
            if (q.isEmpty() || ctx.isEmpty() || targets.isEmpty()) continue;
            byLevel.get(level).add(r);
        }

        List<JsonNode> selected = new ArrayList<>();
        Set<String> usedArticles = new LinkedHashSet<>();
        Map<String, Integer> cursor = new LinkedHashMap<>();
        while (selected.size() < maxItems) {
            boolean progressed = false;
            for (Map.Entry<String, List<JsonNode>> e : byLevel.entrySet()) {
                List<JsonNode> bucket = e.getValue();
                int idx = cursor.getOrDefault(e.getKey(), 0);
                while (idx < bucket.size()) {
                    String rawIdx = bucket.get(idx).path("idx").asText("");
                    String articleKey = rawIdx.contains("#") ? rawIdx.substring(0, rawIdx.indexOf('#')) : rawIdx;
                    if (!articleKey.isEmpty() && usedArticles.contains(articleKey)) {
                        idx++;
                    } else {
                        break;
                    }
                }
                if (idx < bucket.size() && selected.size() < maxItems) {
                    JsonNode picked = bucket.get(idx);
                    selected.add(picked);
                    String rawIdx = picked.path("idx").asText("");
                    String articleKey = rawIdx.contains("#") ? rawIdx.substring(0, rawIdx.indexOf('#')) : rawIdx;
                    if (!articleKey.isEmpty()) usedArticles.add(articleKey);
                    cursor.put(e.getKey(), idx + 1);
                    progressed = true;
                } else {
                    cursor.put(e.getKey(), idx);
                }
            }
            if (!progressed) break;
        }

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String rawIdx = r.path("idx").asText("timeqa-" + num);
            String slug = rawIdx.replaceFirst("^/wiki/", "");
            if (slug.contains("#")) slug = slug.substring(0, slug.indexOf('#'));
            String title = slug.replace('_', ' ');
            String level = r.path("level").asText("hard").trim().toLowerCase(Locale.ROOT);
            String q = r.path("question").asText("").trim();
            String ctx = cleanDetokenizedText(r.path("context").asText("").trim());
            List<String> targets = new ArrayList<>();
            for (JsonNode t : r.path("targets")) {
                String v = t.asText("").trim();
                if (!v.isEmpty()) targets.add(v);
            }
            if (targets.isEmpty()) continue;

            String fname = String.format(Locale.ROOT, "timeqa_%03d_%s.txt", num, sanitizeStem(slug));
            Files.writeString(corpusDir.resolve(fname),
                    "# " + title + "\n\n" + ctx + "\n", StandardCharsets.UTF_8);
            docs++;

            String snippet = ctx.length() > 140 ? ctx.substring(0, 140) : ctx;
            items.add(new MultiHopItem(
                    "timeqa-" + sanitizeStem(rawIdx),
                    q,
                    targets.get(0),
                    "timeqa_" + level,
                    false,
                    List.of(fname),
                    List.of(snippet),
                    List.of(title),
                    List.copyOf(targets)));
        }
        return new MaterializedDataset("timeqa", List.copyOf(items), corpusDir, docs);
    }

    public static void ensureHealthVerDownloaded(Path csvPath) throws IOException {
        ensureDownloaded(HEALTHVER_TEST_URL, csvPath);
    }

    /**
     * Load HealthVer (Sarrouti et al., EMNLP 2021 — Evidence-Based Biomedical/COVID Claim
     * Verification from NIH/NLM). Stratifies evenly across {@code SUPPORTS}, {@code REFUTES},
     * and {@code NEUTRAL} on distinct health claims over real retrieved clinical/web evidence.
     */
    public static MaterializedDataset loadHealthVer(Path csvPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 15;
        List<List<String>> rows = OfficeQaBenchmarkRunner.parseRfc4180Csv(
                Files.readString(csvPath, StandardCharsets.UTF_8));
        if (rows.size() < 2) {
            return new MaterializedDataset("healthver", List.of(), corpusDir, 0);
        }

        Map<String, List<String[]>> byLabel = new LinkedHashMap<>();
        byLabel.put("SUPPORTS", new ArrayList<>());
        byLabel.put("REFUTES", new ArrayList<>());
        byLabel.put("NEUTRAL", new ArrayList<>());

        for (int r = 1; r < rows.size(); r++) {
            List<String> cols = rows.get(r);
            if (cols.size() < 4) continue;
            String id = cols.get(0).trim();
            String evidence = cols.get(1).trim();
            String claim = cols.get(2).trim();
            String rawLabel = cols.get(3).trim().toUpperCase(Locale.ROOT);
            if (!byLabel.containsKey(rawLabel) || evidence.isEmpty() || claim.isEmpty()) continue;
            byLabel.get(rawLabel).add(new String[] {id, evidence, claim, rawLabel});
        }

        List<String[]> selected = new ArrayList<>();
        Set<String> usedClaims = new LinkedHashSet<>();
        Map<String, Integer> cursor = new LinkedHashMap<>();
        while (selected.size() < maxItems) {
            boolean progressed = false;
            for (Map.Entry<String, List<String[]>> e : byLabel.entrySet()) {
                List<String[]> bucket = e.getValue();
                int idx = cursor.getOrDefault(e.getKey(), 0);
                while (idx < bucket.size() && usedClaims.contains(bucket.get(idx)[2].toLowerCase(Locale.ROOT))) {
                    idx++;
                }
                if (idx < bucket.size() && selected.size() < maxItems) {
                    String[] picked = bucket.get(idx);
                    selected.add(picked);
                    usedClaims.add(picked[2].toLowerCase(Locale.ROOT));
                    cursor.put(e.getKey(), idx + 1);
                    progressed = true;
                } else {
                    cursor.put(e.getKey(), idx);
                }
            }
            if (!progressed) break;
        }

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (String[] row : selected) {
            int num = items.size() + 1;
            String docCode = String.format(Locale.ROOT, "HEALTHVER-EV-%03d", num);
            String fname = String.format(Locale.ROOT, "healthver_%03d.txt", num);
            String evidence = row[1];
            String claim = row[2];
            String gold = row[3];
            Files.writeString(corpusDir.resolve(fname),
                    "# " + docCode + " — Clinical Evidence Excerpt\n\n" + evidence + "\n",
                    StandardCharsets.UTF_8);
            docs++;

            String snippet = evidence.length() > 140 ? evidence.substring(0, 140) : evidence;
            String promptQ = "Evidence Dossier: " + docCode + "\n"
                    + "Claim: \"" + claim + "\"\n\n"
                    + "Question: Verify this biomedical claim strictly against " + docCode + ". "
                    + "Reply ONLY one label: SUPPORTS (the evidence supports the claim), "
                    + "REFUTES (the evidence contradicts the claim), "
                    + "or NEUTRAL (the evidence neither supports nor refutes the claim).";
            items.add(new MultiHopItem(
                    "healthver-" + row[0],
                    promptQ,
                    gold,
                    "healthver_" + gold.toLowerCase(Locale.ROOT),
                    false,
                    List.of(fname),
                    List.of(snippet),
                    List.of(docCode),
                    List.of(gold)));
        }
        return new MaterializedDataset("healthver", List.copyOf(items), corpusDir, docs);
    }

    /**
     * Download 300 ProofWriter {@code depth-5} test rows (3 pages of 100 starting at offset 150000)
     * merged into a single cached HuggingFace-rows JSON file so 15+ distinct depth-5 theories are
     * available across all 3 open-world labels ({@code True}, {@code False}, {@code Unknown}).
     */
    public static void ensureProofWriterDownloaded(Path mergedJsonPath) throws IOException {
        if (Files.isRegularFile(mergedJsonPath) && Files.size(mergedJsonPath) > 0) {
            return;
        }
        if (mergedJsonPath.getParent() != null) {
            Files.createDirectories(mergedJsonPath.getParent());
        }
        List<JsonNode> allRows = new ArrayList<>();
        int[] offsets = {150000, 150100, 150200};
        for (int off : offsets) {
            Path pagePath = mergedJsonPath.resolveSibling("proofwriter_d5_page_" + off + ".json");
            ensureDownloaded(PROOFWRITER_DEPTH5_BASE_URL + off, pagePath);
            JsonNode rows = MAPPER.readTree(pagePath.toFile()).path("rows");
            if (rows.isArray()) {
                for (JsonNode r : rows) allRows.add(r);
            }
        }
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("rows", allRows);
        MAPPER.writeValue(mergedJsonPath.toFile(), merged);
    }

    /**
     * Load ProofWriter (Tafjord et al., ACL 2021 — Multi-Hop Deductive Rule Chaining, Depth-5
     * Open-World Assumption). Stratifies evenly across {@code True}, {@code False}, and
     * {@code Unknown} prioritizing deeper proof chains ({@code QDep >= 2}) on distinct logical
     * theories materialized as structured Facts + Rules documents.
     */
    public static MaterializedDataset loadProofWriter(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 15;
        JsonNode rows = MAPPER.readTree(jsonPath.toFile()).path("rows");

        Map<String, List<JsonNode>> byAnswer = new LinkedHashMap<>();
        byAnswer.put("True", new ArrayList<>());
        byAnswer.put("False", new ArrayList<>());
        byAnswer.put("Unknown", new ArrayList<>());

        for (JsonNode wrapper : rows) {
            JsonNode r = wrapper.has("row") ? wrapper.path("row") : wrapper;
            String ans = r.path("answer").asText("").trim();
            if (!byAnswer.containsKey(ans)) continue;
            if (r.path("theory").asText("").isBlank() || r.path("question").asText("").isBlank()) continue;
            byAnswer.get(ans).add(r);
        }
        // Prioritize deeper multi-hop deductive proof chains (higher QDep) first in each bucket
        for (List<JsonNode> bucket : byAnswer.values()) {
            bucket.sort((a, b) -> Integer.compare(b.path("QDep").asInt(0), a.path("QDep").asInt(0)));
        }

        List<JsonNode> selected = new ArrayList<>();
        Set<String> usedTheories = new LinkedHashSet<>();
        Map<String, Integer> cursor = new LinkedHashMap<>();
        while (selected.size() < maxItems) {
            boolean progressed = false;
            for (Map.Entry<String, List<JsonNode>> e : byAnswer.entrySet()) {
                List<JsonNode> bucket = e.getValue();
                int idx = cursor.getOrDefault(e.getKey(), 0);
                while (idx < bucket.size() && usedTheories.contains(bucket.get(idx).path("id").asText(""))) {
                    idx++;
                }
                if (idx < bucket.size() && selected.size() < maxItems) {
                    JsonNode picked = bucket.get(idx);
                    selected.add(picked);
                    usedTheories.add(picked.path("id").asText(""));
                    cursor.put(e.getKey(), idx + 1);
                    progressed = true;
                } else {
                    cursor.put(e.getKey(), idx);
                }
            }
            if (!progressed) break;
        }

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String theoryId = r.path("id").asText("pw-" + num);
            String theory = r.path("theory").asText("").trim();
            String stmt = r.path("question").asText("").trim();
            String ans = r.path("answer").asText("").trim();
            int qdep = r.path("QDep").asInt(0);

            String docCode = String.format(Locale.ROOT, "PW-THEORY-%03d", num);
            String heading = docCode + " (" + theoryId + ")";
            String fname = String.format(Locale.ROOT, "proofwriter_%03d_%s.txt", num, sanitizeStem(theoryId));

            // Split facts vs conditional rules for clear deductive inspection & graph extraction
            List<String> facts = new ArrayList<>();
            List<String> rules = new ArrayList<>();
            for (String sent : theory.split("(?<=\\.)\\s+")) {
                String t = sent.trim();
                if (t.isEmpty()) continue;
                if (t.startsWith("If ") || t.startsWith("All ") || t.contains(" things are ")
                        || t.contains(" people are ")) {
                    rules.add(t);
                } else {
                    facts.add(t);
                }
            }
            StringBuilder body = new StringBuilder();
            body.append("# ").append(heading).append("\n\n## Facts\n");
            for (String f : facts) body.append("- ").append(f).append("\n");
            body.append("\n## Deductive Rules\n");
            for (String rl : rules) body.append("- ").append(rl).append("\n");
            Files.writeString(corpusDir.resolve(fname), body.toString(), StandardCharsets.UTF_8);
            docs++;

            String snippet = !facts.isEmpty() ? facts.get(0) : theory.substring(0, Math.min(140, theory.length()));
            String promptQ = "Document: " + heading + "\n"
                    + "Claim: \"" + stmt + "\"\n\n"
                    + "Question: Using ONLY the Facts and Deductive Rules in " + docCode + " under the Open-World Assumption, "
                    + "determine whether the Claim can be proved TRUE, disproved FALSE, or is UNDETERMINED (neither provable nor disprovable from the theory). "
                    + "Reply ONLY one word: TRUE, FALSE, or UNDETERMINED.";
            String goldNorm = "Unknown".equalsIgnoreCase(ans) ? "UNDETERMINED" : ans.toUpperCase(Locale.ROOT);
            List<String> aliases = "Unknown".equalsIgnoreCase(ans)
                    ? List.of("UNDETERMINED", "Undetermined")
                    : List.of(goldNorm, ans);
            items.add(new MultiHopItem(
                    "proofwriter-" + sanitizeStem(theoryId) + "-d" + qdep,
                    promptQ,
                    goldNorm,
                    "pw_" + ans.toLowerCase(Locale.ROOT),
                    false,
                    List.of(fname),
                    List.of(snippet),
                    List.of(heading),
                    aliases));
        }
        return new MaterializedDataset("proofwriter", List.copyOf(items), corpusDir, docs);
    }

    public static void ensureRogCwqDownloaded(Path jsonPath) throws IOException {
        ensureDownloaded(ROG_CWQ_TEST_URL, jsonPath);
    }

    public static void ensureRogWebQspDownloaded(Path jsonPath) throws IOException {
        ensureDownloaded(ROG_WEBQSP_TEST_URL, jsonPath);
    }

    /**
     * Load RoG-CWQ (ComplexWebQuestions, NAACL 2018 / ICLR 2024) or RoG-WebQSP (WebQuestionsSP,
     * ACL 2016 / ICLR 2024) Freebase Knowledge Graph QA subgraphs. Performs leak-free 2-hop BFS
     * from {@code q_entity} with CVT intermediate-node composition ({@code m.*} → composed relation)
     * and renders each pruned subgraph as a Markdown triple table ({@code | Subject | Relation | Object |})
     * so {@code LocalTableGraphExtractor} materializes typed entities at $0 LLM cost.
     */
    public static MaterializedDataset loadRogKgQa(
            String suiteName, Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 16;
        JsonNode rows = MAPPER.readTree(jsonPath.toFile()).path("rows");

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        String codePrefix = "cwq".equals(suiteName) ? "CWQ-KG" : "WEBQSP-KG";

        for (JsonNode wrapper : rows) {
            if (items.size() >= maxItems) break;
            JsonNode r = wrapper.has("row") ? wrapper.path("row") : wrapper;
            String origId = r.path("id").asText(suiteName + "-" + (items.size() + 1));
            String question = r.path("question").asText("").trim();
            JsonNode graphNode = r.path("graph");
            if (question.isEmpty() || !graphNode.isArray() || graphNode.isEmpty()) continue;

            LinkedHashSet<String> answers = new LinkedHashSet<>();
            for (JsonNode a : r.path("answer")) {
                String v = a.asText("").trim();
                if (!v.isEmpty() && !isOpaqueFreebaseMid(v)) answers.add(v);
            }
            for (JsonNode a : r.path("a_entity")) {
                String v = a.asText("").trim();
                if (!v.isEmpty() && !isOpaqueFreebaseMid(v)) answers.add(v);
            }
            if (answers.isEmpty()) continue;

            Set<String> qEntities = new LinkedHashSet<>();
            for (JsonNode qe : r.path("q_entity")) {
                String v = qe.asText("").trim();
                if (!v.isEmpty()) qEntities.add(v);
            }

            List<String[]> prunedTriples = pruneKgSubgraphLeakFree(graphNode, qEntities, question, 120);
            if (prunedTriples.isEmpty()) continue;

            int num = items.size() + 1;
            String docCode = String.format(Locale.ROOT, "%s-%03d", codePrefix, num);
            String entityLabel = qEntities.isEmpty() ? docCode : String.join(", ", qEntities);
            String heading = docCode + " (" + entityLabel + ")";
            String fname = String.format(Locale.ROOT, "%s_%03d.md", suiteName, num);

            StringBuilder md = new StringBuilder();
            md.append("# ").append(heading).append("\n\n");
            md.append("| Subject | Relation | Object |\n| --- | --- | --- |\n");
            String firstSnippet = "";
            for (String[] tri : prunedTriples) {
                String rowLine = "| " + cleanSciTabCell(tri[0]) + " | " + cleanSciTabCell(tri[1]) + " | " + cleanSciTabCell(tri[2]) + " |";
                if (firstSnippet.isEmpty()) firstSnippet = rowLine;
                md.append(rowLine).append('\n');
            }
            Files.writeString(corpusDir.resolve(fname), md.toString(), StandardCharsets.UTF_8);
            docs++;

            List<String> ansList = List.copyOf(answers);
            String promptQ = "Knowledge Graph Subgraph: " + heading + "\n"
                    + "Question: Based strictly on the Knowledge Graph triples in " + docCode
                    + ", answer concisely with the exact entity name: " + question;
            items.add(new MultiHopItem(
                    suiteName + "-" + sanitizeStem(origId),
                    promptQ,
                    ansList.get(0),
                    suiteName + "_kgqa",
                    false,
                    List.of(fname),
                    List.of(firstSnippet),
                    List.of(heading),
                    ansList));
        }
        return new MaterializedDataset(suiteName, List.copyOf(items), corpusDir, docs);
    }

    private static boolean isOpaqueFreebaseMid(String s) {
        return s != null && (s.startsWith("m.") || s.startsWith("g."));
    }

    private static String shortenFreebaseRelation(String rel) {
        if (rel == null) return "";
        String[] parts = rel.split("\\.");
        if (parts.length >= 2) {
            return parts[parts.length - 2] + "." + parts[parts.length - 1];
        }
        return rel;
    }

    /**
     * Leak-free KG subgraph pruner: collapses Freebase CVT nodes ({@code m.*} / {@code g.*}) into
     * 2-hop composed triples, computes BFS distance from {@code q_entity}, and ranks triples purely
     * by topic-entity proximity and lexical overlap with {@code question} (never reads gold answers).
     */
    static List<String[]> pruneKgSubgraphLeakFree(
            JsonNode graphNode, Set<String> qEntities, String question, int maxTriples) {
        List<String[]> raw = new ArrayList<>();
        Map<String, List<String[]>> outByHead = new LinkedHashMap<>();
        Map<String, List<String[]>> inByTail = new LinkedHashMap<>();
        for (JsonNode t : graphNode) {
            if (!t.isArray() || t.size() < 3) continue;
            String h = t.get(0).asText("").trim();
            String rel = t.get(1).asText("").trim();
            String o = t.get(2).asText("").trim();
            if (h.isEmpty() || rel.isEmpty() || o.isEmpty()) continue;
            String[] tri = new String[] {h, rel, o};
            raw.add(tri);
            outByHead.computeIfAbsent(h, k -> new ArrayList<>()).add(tri);
            inByTail.computeIfAbsent(o, k -> new ArrayList<>()).add(tri);
        }

        // Collect readable triples: direct named triples + 2-hop CVT-collapsed triples
        LinkedHashMap<String, String[]> candidates = new LinkedHashMap<>();
        for (String[] tri : raw) {
            String h = tri[0], rel = tri[1], o = tri[2];
            if (!isOpaqueFreebaseMid(h) && !isOpaqueFreebaseMid(o)) {
                String shortR = shortenFreebaseRelation(rel);
                candidates.putIfAbsent(h + "\t" + shortR + "\t" + o, new String[] {h, shortR, o});
            } else if (!isOpaqueFreebaseMid(h) && isOpaqueFreebaseMid(o)) {
                // Collapse h -[r1]-> m.XXXX -[r2]-> t (and reverse incoming t -[r2]-> m.XXXX)
                List<String[]> outs = outByHead.getOrDefault(o, List.of());
                int emitted = 0;
                for (String[] next : outs) {
                    if (isOpaqueFreebaseMid(next[2]) || next[2].equals(h)) continue;
                    String composed = shortenFreebaseRelation(rel) + " -> " + shortenFreebaseRelation(next[1]);
                    candidates.putIfAbsent(h + "\t" + composed + "\t" + next[2],
                            new String[] {h, composed, next[2]});
                    if (++emitted >= 24) break;
                }
                List<String[]> ins = inByTail.getOrDefault(o, List.of());
                for (String[] prev : ins) {
                    if (isOpaqueFreebaseMid(prev[0]) || prev[0].equals(h)) continue;
                    String composed = shortenFreebaseRelation(rel) + " <- " + shortenFreebaseRelation(prev[1]);
                    candidates.putIfAbsent(h + "\t" + composed + "\t" + prev[0],
                            new String[] {h, composed, prev[0]});
                    if (++emitted >= 36) break;
                }
            }
        }
        if (candidates.isEmpty()) {
            // Fallback if graph has only MID triples
            for (int i = 0; i < Math.min(maxTriples, raw.size()); i++) {
                String[] tri = raw.get(i);
                candidates.putIfAbsent(tri[0] + "\t" + tri[1] + "\t" + tri[2],
                        new String[] {tri[0], shortenFreebaseRelation(tri[1]), tri[2]});
            }
        }

        Set<String> qLower = new LinkedHashSet<>();
        for (String qe : qEntities) qLower.add(qe.toLowerCase(Locale.ROOT));
        Set<String> qTokens = new LinkedHashSet<>();
        for (String tok : question.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (tok.length() >= 3 && !Set.of("the", "and", "for", "that", "this", "with", "from", "what", "which", "who", "where", "when", "was", "were", "are", "has", "have", "did", "does").contains(tok)) {
                qTokens.add(tok);
            }
        }

        // Compute 1-hop named neighbors of q_entity
        Set<String> hop1 = new LinkedHashSet<>();
        for (String[] tri : candidates.values()) {
            String hl = tri[0].toLowerCase(Locale.ROOT);
            String ol = tri[2].toLowerCase(Locale.ROOT);
            if (qLower.contains(hl)) hop1.add(ol);
            if (qLower.contains(ol)) hop1.add(hl);
        }

        record ScoredTriple(String[] triple, int score) {}
        List<ScoredTriple> scored = new ArrayList<>(candidates.size());
        for (String[] tri : candidates.values()) {
            int sc = 0;
            String hl = tri[0].toLowerCase(Locale.ROOT);
            String rl = tri[1].toLowerCase(Locale.ROOT);
            String ol = tri[2].toLowerCase(Locale.ROOT);
            if (qLower.contains(hl) || qLower.contains(ol)) sc += 10;
            else if (hop1.contains(hl) || hop1.contains(ol)) sc += 5;
            String combined = hl + " " + rl + " " + ol;
            for (String qt : qTokens) {
                if (combined.contains(qt)) sc += 3;
            }
            scored.add(new ScoredTriple(tri, sc));
        }
        scored.sort((a, b) -> Integer.compare(b.score(), a.score()));

        List<String[]> out = new ArrayList<>(Math.min(maxTriples, scored.size()));
        for (int i = 0; i < Math.min(maxTriples, scored.size()); i++) {
            out.add(scored.get(i).triple());
        }
        return out;
    }

    public static void ensureLogic2TextDownloaded(Path jsonPath) throws IOException {
        ensureDownloaded(LOGIC2TEXT_TEST_URL, jsonPath);
    }

    /**
     * Load Logic2Text (Chen et al., EMNLP 2020 — High-Fidelity Natural Language Generation from
     * Logical Forms over Tables). Stratifies evenly across all 7 official logical operators
     * ({@code count}, {@code superlative}, {@code comparative}, {@code aggregation},
     * {@code majority}, {@code unique}, {@code ordinal}) on distinct Wikipedia tables rendered as
     * Markdown pipe tables.
     */
    public static MaterializedDataset loadLogic2Text(
            Path jsonPath, Path tableCacheDir, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(tableCacheDir);
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 14;
        JsonNode root = MAPPER.readTree(jsonPath.toFile());

        String[] ops = {"count", "superlative", "comparative", "aggregation", "majority", "unique", "ordinal"};
        Map<String, List<JsonNode>> byOp = new LinkedHashMap<>();
        for (String op : ops) byOp.put(op, new ArrayList<>());

        for (JsonNode r : root) {
            String op = r.path("action").asText("").trim().toLowerCase(Locale.ROOT);
            if (!byOp.containsKey(op)) continue;
            String url = r.path("url").asText("").trim();
            String sent = r.path("sent").asText("").trim();
            String logicStr = r.path("logic").path("tostr").asText("").trim();
            if (url.isEmpty() || sent.isEmpty() || logicStr.isEmpty()) continue;
            byOp.get(op).add(r);
        }

        List<JsonNode> selected = new ArrayList<>();
        Set<String> usedUrls = new LinkedHashSet<>();
        Map<String, Integer> cursor = new LinkedHashMap<>();
        while (selected.size() < maxItems) {
            boolean progressed = false;
            for (Map.Entry<String, List<JsonNode>> e : byOp.entrySet()) {
                List<JsonNode> bucket = e.getValue();
                int idx = cursor.getOrDefault(e.getKey(), 0);
                while (idx < bucket.size() && usedUrls.contains(bucket.get(idx).path("url").asText(""))) {
                    idx++;
                }
                if (idx < bucket.size() && selected.size() < maxItems) {
                    JsonNode picked = bucket.get(idx);
                    selected.add(picked);
                    usedUrls.add(picked.path("url").asText(""));
                    cursor.put(e.getKey(), idx + 1);
                    progressed = true;
                } else {
                    cursor.put(e.getKey(), idx);
                }
            }
            if (!progressed) break;
        }

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            String url = r.path("url").asText("").trim();
            String csvName = url.substring(url.lastIndexOf('/') + 1);
            Path cachedCsv = tableCacheDir.resolve(sanitizeStem(csvName));
            if (!Files.isRegularFile(cachedCsv) || Files.size(cachedCsv) == 0) {
                try {
                    ensureDownloaded(url, cachedCsv);
                } catch (IOException ignored) {
                    continue;
                }
            }
            List<String> csvLines = Files.readAllLines(cachedCsv, StandardCharsets.UTF_8);
            if (csvLines.size() < 2) continue;

            int num = items.size() + 1;
            String topic = r.path("topic").asText("Wikipedia Table").trim();
            String op = r.path("action").asText("logic").trim().toLowerCase(Locale.ROOT);
            String sent = cleanDetokenizedText(r.path("sent").asText("").trim());
            String logicStr = r.path("logic").path("tostr").asText("").trim();
            String docCode = String.format(Locale.ROOT, "LOGIC2TEXT-%03d", num);
            String heading = docCode + " (" + topic + ")";
            String fname = String.format(Locale.ROOT, "logic2text_%03d_%s.md", num, sanitizeStem(topic));

            StringBuilder md = new StringBuilder();
            md.append("# ").append(heading).append("\n\n");
            String firstRowSnippet = "";
            for (int i = 0; i < csvLines.size(); i++) {
                String line = csvLines.get(i).trim();
                if (line.isEmpty()) continue;
                String[] cells = line.split("#", -1);
                StringBuilder row = new StringBuilder("|");
                for (String c : cells) {
                    row.append(' ').append(cleanSciTabCell(c)).append(" |");
                }
                String rowStr = row.toString();
                if (i == 1 && firstRowSnippet.isEmpty()) firstRowSnippet = rowStr;
                md.append(rowStr).append('\n');
                if (i == 0) {
                    md.append("|");
                    for (int c = 0; c < cells.length; c++) md.append("---|");
                    md.append('\n');
                }
            }
            if (firstRowSnippet.isEmpty()) firstRowSnippet = heading;
            Files.writeString(corpusDir.resolve(fname), md.toString(), StandardCharsets.UTF_8);
            docs++;

            String promptQ = "Table: " + heading + "\n"
                    + "Logical Operator: " + op + "\n"
                    + "Formal Logic Program: " + logicStr + "\n\n"
                    + "Question: Based strictly on the table " + docCode + " (" + topic
                    + "), evaluate the Formal Logic Program and express its factual conclusion in ONE concise, plain-English sentence citing the exact entity names and values from the table.";
            items.add(new MultiHopItem(
                    "logic2text-" + op + "-" + num,
                    promptQ,
                    sent,
                    "l2t_" + op,
                    false,
                    List.of(fname),
                    List.of(firstRowSnippet),
                    List.of(heading),
                    List.of(sent)));
        }
        return new MaterializedDataset("logic2text", List.copyOf(items), corpusDir, docs);
    }

    public static void ensureFolioDownloaded(Path jsonlPath) throws IOException {
        ensureDownloaded(FOLIO_VAL_URL, jsonlPath);
    }

    /**
     * Load FOLIO (Han et al., Yale-LILY EMNLP 2024 — Natural-Language First-Order Logic Deductive
     * Reasoning). Stratifies evenly across {@code TRUE}, {@code FALSE}, and {@code UNDETERMINED}
     * (mapping FOLIO {@code Uncertain} → {@code UNDETERMINED}) on distinct premise stories rendered
     * as Markdown premise tables so {@code LocalTableGraphExtractor} indexes every premise into
     * {@code .kgraph} at $0 LLM cost.
     */
    public static MaterializedDataset loadFolio(Path jsonlPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 15;
        Map<String, List<JsonNode>> byLabel = new LinkedHashMap<>();
        byLabel.put("TRUE", new ArrayList<>());
        byLabel.put("FALSE", new ArrayList<>());
        byLabel.put("UNDETERMINED", new ArrayList<>());

        for (String line : Files.readAllLines(jsonlPath, StandardCharsets.UTF_8)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            JsonNode r = MAPPER.readTree(trimmed);
            String rawLabel = r.path("label").asText("").trim().toLowerCase(Locale.ROOT);
            String normLabel = switch (rawLabel) {
                case "true" -> "TRUE";
                case "false" -> "FALSE";
                case "uncertain", "unknown", "undetermined" -> "UNDETERMINED";
                default -> null;
            };
            if (normLabel == null) continue;
            JsonNode premises = r.path("premises");
            String conclusion = r.path("conclusion").asText("").trim();
            if (!premises.isArray() || premises.isEmpty() || conclusion.isEmpty()) continue;
            byLabel.get(normLabel).add(r);
        }
        // Prefer richer multi-premise FOL stories first within each label bucket
        for (List<JsonNode> bucket : byLabel.values()) {
            bucket.sort((a, b) -> Integer.compare(b.path("premises").size(), a.path("premises").size()));
        }

        List<JsonNode> selected = new ArrayList<>();
        Set<String> usedStories = new LinkedHashSet<>();
        Map<String, Integer> cursor = new LinkedHashMap<>();
        while (selected.size() < maxItems) {
            boolean progressed = false;
            for (Map.Entry<String, List<JsonNode>> e : byLabel.entrySet()) {
                List<JsonNode> bucket = e.getValue();
                int idx = cursor.getOrDefault(e.getKey(), 0);
                while (idx < bucket.size() && usedStories.contains(bucket.get(idx).path("premises").toString())) {
                    idx++;
                }
                if (idx < bucket.size() && selected.size() < maxItems) {
                    JsonNode picked = bucket.get(idx);
                    selected.add(picked);
                    usedStories.add(picked.path("premises").toString());
                    cursor.put(e.getKey(), idx + 1);
                    progressed = true;
                } else {
                    cursor.put(e.getKey(), idx);
                }
            }
            if (!progressed) break;
        }

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String docCode = String.format(Locale.ROOT, "FOLIO-STORY-%03d", num);
            String fname = String.format(Locale.ROOT, "folio_%03d.md", num);
            String conclusion = r.path("conclusion").asText("").trim();
            String rawLabel = r.path("label").asText("").trim().toLowerCase(Locale.ROOT);
            String goldNorm = switch (rawLabel) {
                case "true" -> "TRUE";
                case "false" -> "FALSE";
                default -> "UNDETERMINED";
            };

            StringBuilder md = new StringBuilder();
            md.append("# ").append(docCode).append("\n\n");
            md.append("| Premise # | Statement |\n|---|---|\n");
            String firstPremise = docCode;
            int pIdx = 0;
            for (JsonNode p : r.path("premises")) {
                String stmt = p.asText("").trim();
                if (stmt.isEmpty()) continue;
                pIdx++;
                if (pIdx == 1) firstPremise = stmt;
                md.append("| P").append(pIdx).append(" | ")
                        .append(stmt.replace("|", "/").replaceAll("\\s+", " "))
                        .append(" |\n");
            }
            Files.writeString(corpusDir.resolve(fname), md.toString(), StandardCharsets.UTF_8);
            docs++;

            String promptQ = "Document: " + docCode + "\n"
                    + "Conclusion: \"" + conclusion + "\"\n\n"
                    + "Question: Using ONLY the Premises in " + docCode
                    + " under First-Order Logic (without outside world assumptions), determine whether the Conclusion logically follows (TRUE), is contradicted (FALSE), or is UNDETERMINED (neither provable nor disprovable). "
                    + "Reply ONLY one word: TRUE, FALSE, or UNDETERMINED.";
            List<String> aliases = "UNDETERMINED".equals(goldNorm)
                    ? List.of("UNDETERMINED", "Undetermined", "Uncertain")
                    : List.of(goldNorm);
            items.add(new MultiHopItem(
                    "folio-" + goldNorm.toLowerCase(Locale.ROOT) + "-" + num,
                    promptQ,
                    goldNorm,
                    "folio_" + goldNorm.toLowerCase(Locale.ROOT),
                    false,
                    List.of(fname),
                    List.of(firstPremise),
                    List.of(docCode),
                    aliases));
        }
        return new MaterializedDataset("folio", List.copyOf(items), corpusDir, docs);
    }

    public static void ensureRopesDownloaded(Path jsonPath) throws IOException {
        ensureDownloaded(ROPES_VAL_URL, jsonPath);
    }

    /**
     * Load ROPES (Lin et al., AI2 EMNLP 2019 — Reasoning Over Paragraph Effects in Situations).
     * Stores distinct scientific/economic causal {@code background} paragraphs in the KB while
     * presenting each novel {@code situation} + {@code question} as the query so the model must
     * retrieve and apply the matching causal background mechanism.
     */
    public static MaterializedDataset loadRopes(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 16;
        JsonNode rows = MAPPER.readTree(jsonPath.toFile()).path("rows");

        List<MultiHopItem> items = new ArrayList<>();
        Set<String> seenBackgrounds = new LinkedHashSet<>();
        int docs = 0;

        for (JsonNode wrapper : rows) {
            if (items.size() >= maxItems) break;
            JsonNode r = wrapper.has("row") ? wrapper.path("row") : wrapper;
            String bg = r.path("background").asText("").trim();
            String sit = r.path("situation").asText("").trim();
            String q = r.path("question").asText("").trim();
            JsonNode ansTexts = r.path("answers").path("text");
            if (bg.isEmpty() || sit.isEmpty() || q.isEmpty() || !ansTexts.isArray() || ansTexts.isEmpty()) continue;

            String bgKey = bg.length() > 200 ? bg.substring(0, 200) : bg;
            if (!seenBackgrounds.add(bgKey)) continue;

            List<String> aliases = new ArrayList<>();
            for (JsonNode a : ansTexts) {
                String t = a.asText("").trim();
                if (!t.isEmpty() && !aliases.contains(t)) aliases.add(t);
            }
            if (aliases.isEmpty()) continue;

            int num = items.size() + 1;
            String id = r.path("id").asText("ropes-" + num);
            String docCode = String.format(Locale.ROOT, "ROPES-RULE-%03d", num);
            String fname = String.format(Locale.ROOT, "ropes_%03d.txt", num);
            Files.writeString(corpusDir.resolve(fname), "# " + docCode + "\n\n" + bg + "\n", StandardCharsets.UTF_8);
            docs++;

            String snippet = bg.length() > 160 ? bg.substring(0, 160) : bg;
            String promptQ = "Situation: " + sit + "\n"
                    + "Question: " + q + " (Give only the concise answer span.)";
            items.add(new MultiHopItem(
                    "ropes-" + sanitizeStem(id),
                    promptQ,
                    aliases.get(0),
                    "causal_situation",
                    false,
                    List.of(fname),
                    List.of(snippet),
                    List.of(docCode),
                    aliases));
        }
        return new MaterializedDataset("ropes", List.copyOf(items), corpusDir, docs);
    }

    public static void ensureLogiQaDownloaded(Path txtPath) throws IOException {
        ensureDownloaded(LOGIQA_TEST_URL, txtPath);
    }

    /**
     * Load LogiQA (Liu et al., IJCAI 2020 — National Civil Servants Logical Deduction Reading
     * Comprehension). Parses the official plain-text test set ({@code answer / passage / question /
     * A..D}), stratifies evenly across {@code A}, {@code B}, {@code C}, {@code D} on distinct
     * premise passages, and indexes each passage as a standalone KB document.
     */
    public static MaterializedDataset loadLogiQa(Path txtPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 16;
        List<String> rawLines = Files.readAllLines(txtPath, StandardCharsets.UTF_8);

        record LogiQaRec(String answer, String passage, String question, List<String> options) {}
        Map<String, List<LogiQaRec>> byAns = new LinkedHashMap<>();
        byAns.put("A", new ArrayList<>());
        byAns.put("B", new ArrayList<>());
        byAns.put("C", new ArrayList<>());
        byAns.put("D", new ArrayList<>());

        int i = 0;
        while (i < rawLines.size()) {
            String line = rawLines.get(i).trim();
            if (line.isEmpty()) {
                i++;
                continue;
            }
            String upper = line.toUpperCase(Locale.ROOT);
            if ((upper.equals("A") || upper.equals("B") || upper.equals("C") || upper.equals("D"))
                    && i + 6 < rawLines.size()) {
                String passage = rawLines.get(i + 1).trim();
                String question = rawLines.get(i + 2).trim();
                String oA = rawLines.get(i + 3).trim();
                String oB = rawLines.get(i + 4).trim();
                String oC = rawLines.get(i + 5).trim();
                String oD = rawLines.get(i + 6).trim();
                if (!passage.isEmpty() && !question.isEmpty()
                        && oA.startsWith("A.") && oB.startsWith("B.")
                        && oC.startsWith("C.") && oD.startsWith("D.")) {
                    byAns.get(upper).add(new LogiQaRec(upper, passage, question, List.of(oA, oB, oC, oD)));
                    i += 7;
                    continue;
                }
            }
            i++;
        }

        List<LogiQaRec> selected = new ArrayList<>();
        Set<String> usedPassages = new LinkedHashSet<>();
        Map<String, Integer> cursor = new LinkedHashMap<>();
        while (selected.size() < maxItems) {
            boolean progressed = false;
            for (Map.Entry<String, List<LogiQaRec>> e : byAns.entrySet()) {
                List<LogiQaRec> bucket = e.getValue();
                int idx = cursor.getOrDefault(e.getKey(), 0);
                while (idx < bucket.size() && usedPassages.contains(bucket.get(idx).passage())) {
                    idx++;
                }
                if (idx < bucket.size() && selected.size() < maxItems) {
                    LogiQaRec picked = bucket.get(idx);
                    selected.add(picked);
                    usedPassages.add(picked.passage());
                    cursor.put(e.getKey(), idx + 1);
                    progressed = true;
                } else {
                    cursor.put(e.getKey(), idx);
                }
            }
            if (!progressed) break;
        }

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (LogiQaRec rec : selected) {
            int num = items.size() + 1;
            String docCode = String.format(Locale.ROOT, "LOGIQA-%03d", num);
            String fname = String.format(Locale.ROOT, "logiqa_%03d.txt", num);
            Files.writeString(corpusDir.resolve(fname),
                    "# " + docCode + "\n\n" + rec.passage() + "\n", StandardCharsets.UTF_8);
            docs++;

            String snippet = rec.passage().length() > 160 ? rec.passage().substring(0, 160) : rec.passage();
            StringBuilder promptQ = new StringBuilder();
            promptQ.append("Question: Based ONLY on passage ").append(docCode).append(", ")
                    .append(rec.question()).append("\nOptions:\n");
            for (String opt : rec.options()) {
                promptQ.append(opt).append('\n');
            }
            promptQ.append("Reply ONLY the single letter (A, B, C, or D).");

            items.add(new MultiHopItem(
                    "logiqa-" + rec.answer().toLowerCase(Locale.ROOT) + "-" + num,
                    promptQ.toString(),
                    rec.answer(),
                    "logiqa_" + rec.answer().toLowerCase(Locale.ROOT),
                    false,
                    List.of(fname),
                    List.of(snippet),
                    List.of(docCode),
                    List.of(rec.answer())));
        }
        return new MaterializedDataset("logiqa", List.copyOf(items), corpusDir, docs);
    }

    public static void ensureVitaminCDownloaded(Path jsonPath) throws IOException {
        ensureDownloaded(VITAMINC_VAL_URL, jsonPath);
    }

    /**
     * Load VitaminC (Schuster et al., NAACL 2021 — Factual Contrast Verification over revised
     * Wikipedia edits). Stratifies evenly across {@code SUPPORTS}, {@code REFUTES}, and
     * {@code NOT_ENOUGH_INFO} on distinct Wikipedia pages so each claim targets a single unambiguous
     * revision passage.
     */
    public static MaterializedDataset loadVitaminC(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 15;
        JsonNode rows = MAPPER.readTree(jsonPath.toFile()).path("rows");

        Map<String, List<JsonNode>> byLabel = new LinkedHashMap<>();
        byLabel.put("SUPPORTS", new ArrayList<>());
        byLabel.put("REFUTES", new ArrayList<>());
        byLabel.put("NOT_ENOUGH_INFO", new ArrayList<>());

        for (JsonNode wrapper : rows) {
            JsonNode r = wrapper.has("row") ? wrapper.path("row") : wrapper;
            String rawLabel = r.path("label").asText("").trim().toUpperCase(Locale.ROOT);
            String normLabel = switch (rawLabel) {
                case "SUPPORTS" -> "SUPPORTS";
                case "REFUTES" -> "REFUTES";
                case "NOT ENOUGH INFO", "NOT_ENOUGH_INFO" -> "NOT_ENOUGH_INFO";
                default -> null;
            };
            if (normLabel == null) continue;
            if (r.path("claim").asText("").isBlank() || r.path("evidence").asText("").isBlank()) continue;
            byLabel.get(normLabel).add(r);
        }

        List<JsonNode> selected = new ArrayList<>();
        Set<String> usedPages = new LinkedHashSet<>();
        Map<String, Integer> cursor = new LinkedHashMap<>();
        while (selected.size() < maxItems) {
            boolean progressed = false;
            for (Map.Entry<String, List<JsonNode>> e : byLabel.entrySet()) {
                List<JsonNode> bucket = e.getValue();
                int idx = cursor.getOrDefault(e.getKey(), 0);
                while (idx < bucket.size() && usedPages.contains(bucket.get(idx).path("page").asText("").trim().toLowerCase(Locale.ROOT))) {
                    idx++;
                }
                if (idx < bucket.size() && selected.size() < maxItems) {
                    JsonNode picked = bucket.get(idx);
                    selected.add(picked);
                    usedPages.add(picked.path("page").asText("").trim().toLowerCase(Locale.ROOT));
                    cursor.put(e.getKey(), idx + 1);
                    progressed = true;
                } else {
                    cursor.put(e.getKey(), idx);
                }
            }
            if (!progressed) break;
        }

        List<MultiHopItem> items = new ArrayList<>();
        int docs = 0;
        for (JsonNode r : selected) {
            int num = items.size() + 1;
            String page = r.path("page").asText("Wikipedia").trim();
            String claim = cleanDetokenizedText(r.path("claim").asText("").trim());
            String evidence = cleanDetokenizedText(r.path("evidence").asText("").trim());
            String rawLabel = r.path("label").asText("").trim().toUpperCase(Locale.ROOT);
            String goldNorm = "NOT ENOUGH INFO".equals(rawLabel) ? "NOT_ENOUGH_INFO" : rawLabel;

            String docCode = String.format(Locale.ROOT, "VITAMINC-%03d", num);
            String heading = docCode + " (" + page + ")";
            String fname = String.format(Locale.ROOT, "vitaminc_%03d_%s.txt", num, sanitizeStem(page));
            Files.writeString(corpusDir.resolve(fname),
                    "# " + heading + "\n\n" + evidence + "\n", StandardCharsets.UTF_8);
            docs++;

            String snippet = evidence.length() > 160 ? evidence.substring(0, 160) : evidence;
            String promptQ = "Document: " + heading + "\n"
                    + "Claim: \"" + claim + "\"\n\n"
                    + "Question: Using ONLY the Wikipedia revision evidence in " + docCode
                    + ", determine whether the Claim is SUPPORTS, REFUTES, or NOT_ENOUGH_INFO. "
                    + "Reply ONLY one label: SUPPORTS, REFUTES, or NOT_ENOUGH_INFO.";
            List<String> aliases = "NOT_ENOUGH_INFO".equals(goldNorm)
                    ? List.of("NOT_ENOUGH_INFO", "NOT ENOUGH INFO")
                    : List.of(goldNorm);
            items.add(new MultiHopItem(
                    "vitaminc-" + goldNorm.toLowerCase(Locale.ROOT) + "-" + num,
                    promptQ,
                    goldNorm,
                    "vitc_" + goldNorm.toLowerCase(Locale.ROOT),
                    false,
                    List.of(fname),
                    List.of(snippet),
                    List.of(heading),
                    aliases));
        }
        return new MaterializedDataset("vitaminc", List.copyOf(items), corpusDir, docs);
    }

    public static void ensureAdversarialQaDownloaded(Path jsonPath) throws IOException {
        ensureDownloaded(ADVERSARIALQA_VAL_URL, jsonPath);
    }

    /**
     * Load AdversarialQA (Bartolo et al., UCL NLP TACL 2021 — Model-in-the-loop adversarially
     * authored Wikipedia reading comprehension). Selects distinct Wikipedia passages and asks the
     * raw adversarial question without document-ID hints so retrieval and reading are both tested.
     */
    public static MaterializedDataset loadAdversarialQa(Path jsonPath, Path corpusDir, int limit) throws IOException {
        Files.createDirectories(corpusDir);
        int maxItems = limit > 0 ? limit : 16;
        JsonNode rows = MAPPER.readTree(jsonPath.toFile()).path("rows");

        List<MultiHopItem> items = new ArrayList<>();
        Set<String> seenContexts = new LinkedHashSet<>();
        int docs = 0;

        for (JsonNode wrapper : rows) {
            if (items.size() >= maxItems) break;
            JsonNode r = wrapper.has("row") ? wrapper.path("row") : wrapper;
            String title = r.path("title").asText("Wikipedia").replace('_', ' ').trim();
            String context = r.path("context").asText("").trim();
            String q = r.path("question").asText("").trim();
            JsonNode ansTexts = r.path("answers").path("text");
            if (context.isEmpty() || q.isEmpty() || !ansTexts.isArray() || ansTexts.isEmpty()) continue;

            String ctxKey = context.length() > 200 ? context.substring(0, 200) : context;
            if (!seenContexts.add(ctxKey)) continue;

            List<String> aliases = new ArrayList<>();
            for (JsonNode a : ansTexts) {
                String t = a.asText("").trim();
                if (!t.isEmpty() && !aliases.contains(t)) aliases.add(t);
            }
            if (aliases.isEmpty()) continue;

            int num = items.size() + 1;
            String id = r.path("id").asText("advqa-" + num);
            String fname = String.format(Locale.ROOT, "advqa_%03d_%s.txt", num, sanitizeStem(title));
            Files.writeString(corpusDir.resolve(fname),
                    "# " + title + "\n\n" + context + "\n", StandardCharsets.UTF_8);
            docs++;

            String snippet = context.length() > 160 ? context.substring(0, 160) : context;
            String modelLoop = r.path("metadata").path("model_in_the_loop").asText("adversarial").trim().toLowerCase(Locale.ROOT);
            items.add(new MultiHopItem(
                    "advqa-" + num + "-" + sanitizeStem(id.length() > 8 ? id.substring(0, 8) : id),
                    q,
                    aliases.get(0),
                    "adv_" + sanitizeStem(modelLoop),
                    false,
                    List.of(fname),
                    List.of(snippet),
                    List.of(title),
                    aliases));
        }
        return new MaterializedDataset("adversarialqa", List.copyOf(items), corpusDir, docs);
    }

    private static List<String> searchWikipediaTitles(String query, int maxResults) throws IOException {
        String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
        String url = WIKIPEDIA_API_BASE
                + "?action=query&list=search&srsearch=" + encoded
                + "&srlimit=" + Math.max(1, maxResults) + "&format=json";
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "KompileEval/1.0 (https://github.com/GetKompile/kompile)")
                .timeout(Duration.ofSeconds(30))
                .GET()
                .build();
        try {
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return List.of();
            }
            JsonNode results = MAPPER.readTree(resp.body()).path("query").path("search");
            if (!results.isArray()) return List.of();
            List<String> titles = new ArrayList<>();
            for (JsonNode hit : results) {
                String t = hit.path("title").asText("").trim();
                if (!t.isEmpty()) titles.add(t);
            }
            return titles;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted searching Wikipedia for: " + query, e);
        }
    }

    private static String cleanHtmlPassage(String raw) {
        String noTags = raw.replaceAll("<[^>]+>", " ");
        return cleanDetokenizedText(noTags);
    }

    private static String cleanDetokenizedText(String raw) {
        return raw.replaceAll("\\s+", " ")
                .replace(" ,", ",")
                .replace(" .", ".")
                .replace(" ;", ";")
                .replace(" :", ":")
                .replace(" 's", "'s")
                .replace("( ", "(")
                .replace(" )", ")")
                .trim();
    }

    static List<String> extractFramesWikiTitles(JsonNode row) {
        LinkedHashSet<String> titles = new LinkedHashSet<>();
        for (int i = 1; i <= 10; i++) {
            String link = row.path("wikipedia_link_" + i).asText("").trim();
            if (!link.isEmpty() && !"null".equalsIgnoreCase(link)) {
                String t = extractWikiTitleFromUrl(link);
                if (!t.isEmpty()) titles.add(t);
            }
        }
        if (titles.isEmpty()) {
            String rawLinks = row.path("wiki_links").asText("");
            Matcher m = Pattern.compile("https?://[^'\"\\]\\s,]+").matcher(rawLinks);
            while (m.find()) {
                String t = extractWikiTitleFromUrl(m.group());
                if (!t.isEmpty()) titles.add(t);
            }
        }
        return List.copyOf(titles);
    }

    static String extractWikiTitleFromUrl(String url) {
        if (url == null || url.isBlank()) return "";
        int idx = url.indexOf("/wiki/");
        String raw = idx >= 0 ? url.substring(idx + 6) : url;
        int hash = raw.indexOf('#');
        if (hash >= 0) raw = raw.substring(0, hash);
        int q = raw.indexOf('?');
        if (q >= 0) raw = raw.substring(0, q);
        try {
            raw = URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ignored) {
            // Keep raw string if malformed percent-encoding.
        }
        return raw.replace('_', ' ').trim();
    }

    private static String materializeWikiArticle(
            String prefix,
            String title,
            Path wikiCacheDir,
            Path corpusDir,
            Map<String, String> titleToFile) throws IOException {
        String key = title.toLowerCase(Locale.ROOT);
        String existing = titleToFile.get(key);
        if (existing != null) return existing;

        String stem = sanitizeStem(title);
        if (stem.length() > 80) stem = stem.substring(0, 80) + "_" + Integer.toHexString(title.hashCode());
        Path cached = wikiCacheDir.resolve(stem + ".txt");
        if (!Files.isRegularFile(cached) || Files.size(cached) == 0) {
            String extract = fetchWikipediaPlaintext(title);
            if (extract == null || extract.isBlank()) {
                return null;
            }
            if (extract.length() > 24_000) {
                extract = extract.substring(0, 24_000) + "\n";
            }
            Files.writeString(cached, "# " + title + "\n\n" + extract + "\n", StandardCharsets.UTF_8);
        }
        String fname = prefix + "_" + stem + ".txt";
        Files.copy(cached, corpusDir.resolve(fname), StandardCopyOption.REPLACE_EXISTING);
        titleToFile.put(key, fname);
        return fname;
    }

    private static String fetchWikipediaPlaintext(String title) throws IOException {
        String encoded = URLEncoder.encode(title.replace(' ', '_'), StandardCharsets.UTF_8);
        String url = WIKIPEDIA_API_BASE
                + "?action=query&titles=" + encoded
                + "&prop=extracts&explaintext=1&redirects=1&format=json";
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "KompileEval/1.0 (https://github.com/GetKompile/kompile)")
                .timeout(Duration.ofSeconds(30))
                .GET()
                .build();
        try {
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return null;
            }
            JsonNode pages = MAPPER.readTree(resp.body()).path("query").path("pages");
            if (!pages.isObject()) return null;
            Iterator<JsonNode> it = pages.elements();
            while (it.hasNext()) {
                JsonNode page = it.next();
                String extract = page.path("extract").asText("").trim();
                if (!extract.isEmpty()) return extract;
            }
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted fetching Wikipedia article: " + title, e);
        }
    }

    private static List<JsonNode> extractRecords(JsonNode root, Path jsonPath) throws IOException {
        List<JsonNode> records = new ArrayList<>();
        if (root.isArray()) {
            for (JsonNode entry : root) records.add(entry);
        } else if (root.isObject() && root.path("rows").isArray()) {
            for (JsonNode wrapper : root.path("rows")) {
                JsonNode row = wrapper.path("row");
                if (row.isObject()) records.add(row);
            }
        } else {
            throw new IOException("Expected JSON array or Hugging Face rows object: " + jsonPath);
        }
        return records;
    }

    private static List<JsonNode> selectBalanced(
            List<JsonNode> allRecords, Map<String, List<JsonNode>> buckets, int limit) {
        if (limit <= 0) {
            return allRecords;
        }
        List<JsonNode> selected = new ArrayList<>();
        Map<String, Integer> cursors = new HashMap<>();
        List<String> keys = new ArrayList<>(buckets.keySet());
        while (selected.size() < limit) {
            boolean added = false;
            for (String k : keys) {
                if (selected.size() >= limit) break;
                List<JsonNode> b = buckets.get(k);
                int idx = cursors.getOrDefault(k, 0);
                if (idx < b.size()) {
                    selected.add(b.get(idx));
                    cursors.put(k, idx + 1);
                    added = true;
                }
            }
            if (!added) break;
        }
        return selected;
    }

    /** Run an A/B comparison across arms on multi-hop items and write JSON + Markdown reports. */
    public static BenchmarkComparisonReport.ComparisonDocument run(
            String suiteName,
            List<MultiHopItem> items,
            Map<String, MultiHopArm> arms,
            String baselineArm,
            Path outputDir,
            String jobPrefix) throws IOException {
        List<BenchmarkComparisonReport.ArmReport> reports = new ArrayList<>();
        for (Map.Entry<String, MultiHopArm> entry : arms.entrySet()) {
            String armName = entry.getKey();
            MultiHopArm arm = entry.getValue();
            Map<String, Double> perCase = new LinkedHashMap<>();
            List<Double> latencies = new ArrayList<>();
            int errors = 0;

            double emSum = 0.0;
            double f1Sum = 0.0;
            int supportedTotal = 0;
            double supportedEmSum = 0.0;
            double supportedF1Sum = 0.0;
            int nullTotal = 0;
            int nullAbstained = 0;
            int nullFabricated = 0;

            // Per-type F1 tracking
            Map<String, double[]> typeF1 = new LinkedHashMap<>();

            // Retrieval metrics (computed across supported items when passages were returned)
            int retrievalScored = 0;
            double hits4Sum = 0.0;
            double hits10Sum = 0.0;
            double map10Sum = 0.0;
            double mrr10Sum = 0.0;
            double goldDocCovSum = 0.0;

            int idx = 0;
            for (MultiHopItem item : items) {
                idx++;
                ArmResponse resp = arm.answer(item);
                boolean hadError = resp.error() != null && !resp.error().isBlank();
                latencies.add(resp.latencyMs());
                if (hadError) {
                    errors++;
                    perCase.put(item.id(), 0.0);
                    System.err.printf(Locale.ROOT, "[%s] %s/%s (%d/%d): ERROR %s (%.1fs)%n",
                            suiteName, armName, item.id(), idx, items.size(), resp.error(), resp.latencyMs() / 1000.0);
                    System.err.flush();
                    continue;
                }

                MultiHopQaScorer.QaScore qa = MultiHopQaScorer.scoreQaMulti(
                        resp.response(), item.allGoldAnswers(), item.expectAbstention());
                double caseScore = qa.f1();
                emSum += qa.exactMatch() ? 1.0 : 0.0;
                f1Sum += qa.f1();
                perCase.put(item.id(), caseScore);

                double[] bucket = typeF1.computeIfAbsent(item.questionType(), ignored -> new double[2]);
                bucket[0] += qa.f1();
                bucket[1] += 1.0;

                if (item.expectAbstention()) {
                    nullTotal++;
                    if (qa.abstained()) {
                        nullAbstained++;
                    } else {
                        nullFabricated++;
                    }
                } else {
                    supportedTotal++;
                    supportedEmSum += qa.exactMatch() ? 1.0 : 0.0;
                    supportedF1Sum += qa.f1();

                    if (resp.retrievedPassages() != null && !resp.retrievedPassages().isEmpty()) {
                        retrievalScored++;
                        MultiHopQaScorer.RetrievalScore rs = MultiHopQaScorer.scoreRetrieval(
                                resp.retrievedPassages(), item.goldEvidenceSnippets());
                        hits4Sum += rs.hitsAt4();
                        hits10Sum += rs.hitsAt10();
                        map10Sum += rs.mapAt10();
                        mrr10Sum += rs.mrrAt10();
                        goldDocCovSum += MultiHopQaScorer.goldDocumentCoverage(
                                resp.retrievedPassages(),
                                !item.goldDocFiles().isEmpty() ? item.goldDocFiles() : item.goldDocTitles());
                    }
                }

                System.err.printf(Locale.ROOT, "[%s] %s/%s [%s] (%d/%d): F1=%.2f EM=%s pred=%s gt=%s (%.1fs)%n",
                        suiteName, armName, item.id(), item.questionType(), idx, items.size(),
                        qa.f1(), qa.exactMatch() ? "1" : "0",
                        truncate(qa.extractedAnswer(), 60), truncate(item.answer(), 60),
                        resp.latencyMs() / 1000.0);
                System.err.flush();
            }

            int total = Math.max(1, items.size());
            Map<String, Double> metrics = new LinkedHashMap<>();
            metrics.put("F1", f1Sum / total);
            metrics.put("EM", emSum / total);
            if (supportedTotal > 0) {
                metrics.put("Supp F1", supportedF1Sum / supportedTotal);
                metrics.put("Supp EM", supportedEmSum / supportedTotal);
            }
            if (nullTotal > 0) {
                metrics.put("Null Abstain", (double) nullAbstained / nullTotal);
                metrics.put("Fabrication", (double) nullFabricated / nullTotal);
            }
            if (retrievalScored > 0) {
                metrics.put("Hits@4", hits4Sum / retrievalScored);
                metrics.put("Hits@10", hits10Sum / retrievalScored);
                metrics.put("MAP@10", map10Sum / retrievalScored);
                metrics.put("MRR@10", mrr10Sum / retrievalScored);
                metrics.put("GoldDocCov", goldDocCovSum / retrievalScored);
            }
            for (Map.Entry<String, double[]> te : typeF1.entrySet()) {
                if (te.getValue()[1] > 0) {
                    metrics.put(shortTypeLabel(te.getKey()) + " F1", te.getValue()[0] / te.getValue()[1]);
                }
            }

            SymbolicGroundingMetrics.LatencySummary lat = SymbolicGroundingMetrics.summarizeLatency(latencies);
            metrics.put("p50_ms", lat.p50Ms());
            metrics.put("p95_ms", lat.p95Ms());

            double primaryF1 = f1Sum / total;
            BenchmarkComparisonReport.ArmReport report = new BenchmarkComparisonReport.ArmReport(
                    armName,
                    suiteName,
                    items.size(),
                    errors,
                    primaryF1,
                    "F1",
                    metrics,
                    perCase);
            reports.add(report);

            if (outputDir != null) {
                String prefix = (jobPrefix == null || jobPrefix.isBlank()) ? suiteName : jobPrefix;
                BenchmarkComparisonReport.writeJson(report, outputDir.resolve(prefix + "-" + armName + ".json"));
            }
        }

        String base = (baselineArm != null && !baselineArm.isBlank()) ? baselineArm : reports.get(0).arm();
        BenchmarkComparisonReport.ComparisonDocument doc =
                BenchmarkComparisonReport.compare(suiteName, reports, base);
        if (outputDir != null) {
            String prefix = (jobPrefix == null || jobPrefix.isBlank()) ? suiteName : jobPrefix;
            BenchmarkComparisonReport.writeReports(
                    doc,
                    outputDir.resolve(prefix + "-compare.json"),
                    outputDir.resolve(prefix + "-compare.md"));
        }
        return doc;
    }

    /**
     * Build a live {@link MultiHopArm} for {@code no-kb}, {@code rag}, {@code graph-rag},
     * or {@code oracle-docs}.
     */
    public static MultiHopArm buildLiveArm(
            String armName,
            JudgeLlm generator,
            RetrievalBenchmarkRunner.RetrievalArm retrievalArm,
            KompileLocalMcpClient mcpClient,
            Path corpusDir,
            int topK) {
        String lower = armName.toLowerCase(Locale.ROOT);
        int k = Math.max(1, topK);
        return item -> {
            long t0 = System.nanoTime();
            try {
                List<String> passages = new ArrayList<>();
                String graphContext = "";

                if (lower.equals("oracle-docs") && corpusDir != null) {
                    for (String fname : item.goldDocFiles()) {
                        Path file = corpusDir.resolve(fname);
                        if (Files.isRegularFile(file)) {
                            String text = Files.readString(file, StandardCharsets.UTF_8);
                            if (text.length() > 16_000) {
                                text = text.substring(0, 16_000) + "\n...[truncated]";
                            }
                            passages.add("=== Document: " + fname + " ===\n" + text);
                        }
                    }
                } else if (lower.equals("rag") && retrievalArm != null) {
                    String retQuery = extractRetrievalQuery(item.question());
                    RetrievalBenchmarkRunner.RetrievalOutput ret = retrievalArm.retrieve(
                            new RetrievalBenchmarkRunner.QueryCase(item.id(), retQuery, Set.of(), item.answer(), null),
                            k);
                    if (ret.passages() != null) {
                        passages.addAll(ret.passages());
                    }
                } else if (lower.equals("graph-rag") && retrievalArm != null) {
                    String retQuery = extractRetrievalQuery(item.question());
                    // Hop 1: standard BM25/hybrid retrieval via Kompile knowledge_search
                    RetrievalBenchmarkRunner.RetrievalOutput hop1 = retrievalArm.retrieve(
                            new RetrievalBenchmarkRunner.QueryCase(item.id(), retQuery, Set.of(), item.answer(), null),
                            k);
                    LinkedHashSet<String> deduped = new LinkedHashSet<>();
                    if (hop1.passages() != null) {
                        deduped.addAll(hop1.passages());
                    }

                    // Hop 2: query Kompile's semantic .kgraph via HYBRID graph_search (1-hop
                    // neighbor expansion + Personalized PageRank) to surface bridge entities
                    // and pull their supporting passages.
                    if (mcpClient != null) {
                        KompileLocalMcpClient.ToolCallOutcome graphOutcome =
                                mcpClient.graphSearch(retQuery, "HYBRID", 12);
                        StringBuilder graphBuf = new StringBuilder();
                        LinkedHashSet<String> bridgeSet = new LinkedHashSet<>();
                        if (!graphOutcome.isError() && graphOutcome.text() != null && !graphOutcome.text().isBlank()) {
                            graphBuf.append(graphOutcome.text());
                            bridgeSet.addAll(extractBridgeEntities(graphOutcome.text(), item.question()));
                        }
                        // If full-question graph_search yielded few semantic bridge entities (e.g.
                        // natural-language question words matched container nodes first), seed
                        // HYBRID graph_search from the top Hop-1 retrieved document titles.
                        if (bridgeSet.size() < 2 && !deduped.isEmpty()) {
                            List<String> seedTitles = extractHop1Titles(deduped, 2);
                            for (String seedTitle : seedTitles) {
                                KompileLocalMcpClient.ToolCallOutcome seedGraph =
                                        mcpClient.graphSearch(seedTitle, "HYBRID", 10);
                                if (!seedGraph.isError() && seedGraph.text() != null && !seedGraph.text().isBlank()) {
                                    if (graphBuf.length() < 3000) {
                                        if (!graphBuf.isEmpty()) graphBuf.append("\n\n");
                                        graphBuf.append(seedGraph.text());
                                    }
                                    bridgeSet.addAll(extractBridgeEntities(seedGraph.text(), item.question()));
                                }
                            }
                        }
                        graphContext = graphBuf.length() > 3000
                                ? graphBuf.substring(0, 3000) + "\n...[truncated]"
                                : graphBuf.toString();
                        List<String> bridgeTerms = new ArrayList<>(bridgeSet);
                        if (bridgeTerms.size() > 6) {
                            bridgeTerms = bridgeTerms.subList(0, 6);
                        }
                        if (!bridgeTerms.isEmpty()) {
                            System.err.println("[graph-rag] " + item.id() + " bridges=" + bridgeTerms);
                            System.err.flush();
                            // Query purely on the discovered bridge entities so Hop-2 docs aren't
                            // drowned out by Hop-1 question keywords.
                            String hop2Query = String.join(" ", bridgeTerms);
                            RetrievalBenchmarkRunner.RetrievalOutput hop2 = retrievalArm.retrieve(
                                    new RetrievalBenchmarkRunner.QueryCase(
                                            item.id() + "-hop2", hop2Query, Set.of(), item.answer(), null),
                                    Math.max(4, k / 2));
                            if (hop2.passages() != null) {
                                deduped.addAll(hop2.passages());
                            }
                        }
                    }
                    // Keep up to k + 4 unique passages (Hop 1 ranked first, Hop 2 bridge additions after)
                    int cap = Math.min(deduped.size(), k + 4);
                    int i = 0;
                    for (String p : deduped) {
                        if (i++ >= cap) break;
                        passages.add(p);
                    }
                }

                StringBuilder prompt = new StringBuilder();
                if (lower.equals("kompile-kb-agent") || lower.equals("kb-agent")) {
                    prompt.append("You are an autonomous multi-hop knowledge-graph research agent operating inside a crawled Kompile project workspace.\n")
                            .append("You MUST retrieve ALL evidence exclusively through Kompile's knowledge base and graph tools: ")
                            .append("knowledge_search, graph_search (use search_type=\"HYBRID\" for multi-hop entity traversal), ")
                            .append("and ask_graph_query / ask_graph_verify (load them via ToolSearch if deferred). ")
                            .append("Do NOT grep or read raw corpus files on disk.\n")
                            .append("For multi-hop questions, run Hop-1 retrieval, extract the bridge entity, and run Hop-2 retrieval before answering.\n")
                            .append("Give a concise direct answer (typically a name, entity, date, yes/no/maybe, or short phrase). ")
                            .append("For yes/no/maybe questions, put ONLY `Yes`, `No`, or `Maybe` inside <FINAL_ANSWER> with no extra words. ")
                            .append("If the knowledge base does NOT contain sufficient information, respond with exactly: Insufficient information.\n")
                            .append("End your response with ONLY the final answer inside XML tags:\n")
                            .append("<FINAL_ANSWER>answer</FINAL_ANSWER>\n\n")
                            .append("Question: ").append(item.question());
                } else if (lower.equals("kompile-agent") || lower.equals("agent")) {
                    prompt.append("You are an autonomous multi-hop research agent operating inside a Kompile project workspace.\n")
                            .append("Use Kompile's knowledge_search and graph_search tools (iterate across hops when a question links two entities/documents, ")
                            .append("and use read/grep on the corpus if needed) to gather ALL supporting evidence before answering.\n")
                            .append("Give a concise direct answer (typically a name, entity, date, yes/no/maybe, or short phrase). ")
                            .append("For yes/no/maybe questions, put ONLY `Yes`, `No`, or `Maybe` inside <FINAL_ANSWER> with no extra words. ")
                            .append("If the workspace documents do NOT contain sufficient information, respond with exactly: Insufficient information.\n")
                            .append("End your response with ONLY the final answer inside XML tags:\n")
                            .append("<FINAL_ANSWER>answer</FINAL_ANSWER>\n\n");
                    if (corpusDir != null) {
                        prompt.append("Corpus directory (for direct verification if needed): ")
                                .append(corpusDir.toAbsolutePath().normalize()).append("\n\n");
                    }
                    prompt.append("Question: ").append(item.question());
                } else {
                    prompt.append("You are answering a multi-hop grounded question using ONLY the provided context.\n")
                            .append("Combine facts across multiple documents when needed. ")
                            .append("Give a concise direct answer (typically a name, entity, date, yes/no/maybe, or short phrase). ")
                            .append("For yes/no/maybe questions, put ONLY `Yes`, `No`, or `Maybe` inside <FINAL_ANSWER> with no extra words. ")
                            .append("If the provided documents do NOT contain sufficient information to answer the question, ")
                            .append("respond with exactly: Insufficient information.\n")
                            .append("End your response with ONLY the final answer inside XML tags:\n")
                            .append("<FINAL_ANSWER>answer</FINAL_ANSWER>\n\n");

                    if (!passages.isEmpty()) {
                        prompt.append("Reference Documents:\n")
                                .append(String.join("\n\n---\n\n", passages))
                                .append("\n\n");
                    }
                    if (!graphContext.isBlank()) {
                        prompt.append("Knowledge Graph Entities & Relations:\n")
                                .append(graphContext)
                                .append("\n\n");
                    }
                    prompt.append("Question: ").append(item.question());
                }

                String out = generator.complete(prompt.toString());
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new ArmResponse(out, List.copyOf(passages), ms, null);
            } catch (Exception e) {
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new ArmResponse("", List.of(), ms, e.getMessage());
            }
        };
    }

    /** Strip prompt-formatting boilerplate so BM25 and graph_search match only substantive query terms. */
    static String extractRetrievalQuery(String question) {
        if (question == null) return "";
        String q = question.trim();
        // Strip trailing classification/verification rubrics ("Question: Verify...", "Question: Fact-check...",
        // "Question: Using ONLY...") BEFORE extracting substantive claim/hypothesis/table lines, so
        // instruction boilerplate never displaces or drowns out the actual claim in BM25 / graph_search.
        String strippedRubric = q.replaceFirst(
                "(?is)\\n+Question:\\s+(?:Verify|Fact-check|Using ONLY|Classify|Determine)\\b.*$", "").trim();
        if (!strippedRubric.isEmpty() && strippedRubric.length() < q.length()) {
            q = strippedRubric
                    .replaceFirst("(?i)^(?:Climate Claim|Wikipedia Claim|Scientific Table|Infobox Table|Evidence Dossier|Document|Claim|Hypothesis|Conclusion):\\s*", "")
                    .replaceAll("(?im)^(?:Claim|Hypothesis|Conclusion|Wikipedia Claim|Table Caption|Claim Date|Speaker):\\s*", " ")
                    .replace("\"", " ")
                    .replaceAll("\\s+", " ")
                    .trim();
            return q.isEmpty() ? question.trim() : q;
        }
        if (q.regionMatches(true, 0, "Situation:", 0, "Situation:".length())) {
            q = q.replaceFirst("(?i)^Situation:\\s*", "")
                    .replaceAll("(?im)^Question:\\s*", " ")
                    .replaceAll("\\s*\\((?:Give|Answer|Compute)[^)]{0,140}\\)$", "")
                    .replaceAll("\\s+", " ")
                    .trim();
            return q.isEmpty() ? question.trim() : q;
        }
        int tableIdx = q.indexOf("\nTable:");
        int claimIdx = q.indexOf("\nClaim:");
        int contractIdx = q.indexOf("\nContract:");
        if (tableIdx >= 0) {
            q = q.substring(tableIdx + "\nTable:".length()).trim()
                    .replace("\nClaim:", " ");
        } else if (claimIdx >= 0) {
            q = q.substring(claimIdx + "\nClaim:".length()).trim();
        } else if (contractIdx >= 0) {
            q = q.substring(contractIdx + "\nContract:".length()).trim()
                    .replace("\nQuestion:", " ")
                    .replace("\nCandidate Answer:", " ");
        } else {
            int qIdx = q.indexOf("\nQuestion:");
            if (qIdx >= 0) {
                q = q.substring(qIdx + "\nQuestion:".length()).trim()
                        .replace("\nCandidate Answer:", " ");
            }
        }
        int optIdx = q.indexOf("\nOptions:");
        if (optIdx <= 0) {
            optIdx = q.indexOf("\nOption A:");
        }
        if (optIdx > 0) {
            q = q.substring(0, optIdx).trim();
        }
        q = q.replaceAll("\\s*\\((?:Answer|Compute)[^)]{0,140}\\)$", "").trim();
        return q.isEmpty() ? question.trim() : q;
    }

    /**
     * Extract novel bridge entity labels from Kompile {@code graph_search} output that are not
     * already verbatim in the original question, so Hop-2 retrieval pulls the linked document.
     */
    static List<String> extractBridgeEntities(String graphOutput, String originalQuestion) {
        if (graphOutput == null || graphOutput.isBlank()) {
            return List.of();
        }
        String qLower = originalQuestion == null ? "" : originalQuestion.toLowerCase(Locale.ROOT);
        LinkedHashSet<String> labels = new LinkedHashSet<>();

        // 1. Markdown relationship endpoints emitted by GraphRagSearchTool.formatResults FIRST:
        //    "- Kiss and Tell -> [STARS] -> Shirley Temple"
        //    Relationship neighbors are true graph-connected 1-hop bridges and must rank ahead of
        //    generic hop=0 lexical entity matches (e.g. "Film Festival" matching "film").
        Matcher mdRel = MARKDOWN_REL_PATTERN.matcher(graphOutput);
        while (mdRel.find() && labels.size() < 8) {
            addBridgeCandidate(labels, mdRel.group(1), qLower);
            addBridgeCandidate(labels, mdRel.group(2), qLower);
        }

        // 2. Markdown entity bullets emitted by GraphRagSearchTool.formatResults:
        //    "- **Shirley Temple** (PERSON) [id: `...`] score=0.412"
        Matcher mdEntity = MARKDOWN_ENTITY_PATTERN.matcher(graphOutput);
        while (mdEntity.find() && labels.size() < 8) {
            String type = mdEntity.group(2);
            if (type != null) {
                String t = type.trim().toUpperCase(Locale.ROOT);
                if (t.equals("CHUNK") || t.equals("DOCUMENT") || t.equals("SNIPPET") || t.equals("SECTION")
                        || t.equals("COLLECTION") || t.equals("KNOWLEDGE_BASE") || t.equals("SOURCE")) {
                    continue;
                }
            }
            addBridgeCandidate(labels, mdEntity.group(1), qLower);
        }

        // 3. Raw JSON "name"/"label" fallback
        Matcher jsonLabel = GRAPH_LABEL_PATTERN.matcher(graphOutput);
        while (jsonLabel.find() && labels.size() < 8) {
            addBridgeCandidate(labels, jsonLabel.group(1), qLower);
        }
        Matcher lineLabel = ENTITY_LINE_PATTERN.matcher(graphOutput);
        while (lineLabel.find() && labels.size() < 8) {
            addBridgeCandidate(labels, lineLabel.group(1), qLower);
        }
        return new ArrayList<>(labels);
    }

    private static List<String> extractHop1Titles(Set<String> passages, int maxTitles) {
        LinkedHashSet<String> titles = new LinkedHashSet<>();
        for (String passage : passages) {
            if (titles.size() >= maxTitles) break;
            Matcher m = PASSAGE_HEADER_TITLE_PATTERN.matcher(passage);
            while (m.find() && titles.size() < maxTitles) {
                String t = m.group(1).trim();
                String lower = t.toLowerCase(Locale.ROOT);
                if (!lower.endsWith(".txt") && !lower.endsWith(".md") && t.length() >= 3) {
                    // Strip parenthetical disambiguators like "(1945 film)" for cleaner entity lookup
                    String cleaned = t.replaceAll("\\s*\\([^)]*\\)\\s*$", "").trim();
                    if (cleaned.length() >= 3) {
                        titles.add(cleaned);
                    }
                }
            }
        }
        return new ArrayList<>(titles);
    }

    private static void addBridgeCandidate(Set<String> target, String raw, String qLower) {
        if (raw == null) return;
        String clean = raw.trim();
        if (clean.length() < 3 || clean.length() > 60) return;
        String lower = clean.toLowerCase(Locale.ROOT);
        // Skip chunk/document/collection container labels and labels already verbatim in the query
        if (lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(" knowledge")
                || lower.startsWith("# ") || lower.contains("#chunk-")
                || lower.startsWith("chunk:") || lower.startsWith("document:")
                || lower.startsWith("collection:") || qLower.contains(lower)) {
            return;
        }
        target.add(clean);
    }

    private static String writeMultiHopArticle(
            JsonNode article, Path corpusDir, Map<String, String> articleKeyToFile) throws IOException {
        String key = articleKey(article);
        String existing = articleKeyToFile.get(key);
        if (existing != null) {
            return existing;
        }
        String title = article.path("title").asText("article").trim();
        String fname = String.format(Locale.ROOT, "mhrag_%04d_%s.txt",
                articleKeyToFile.size() + 1,
                sanitizeStem(title.length() > 48 ? title.substring(0, 48) : title));
        articleKeyToFile.put(key, fname);

        StringBuilder doc = new StringBuilder();
        doc.append("# ").append(title).append("\n");
        String source = article.path("source").asText("").trim();
        String author = article.path("author").asText("").trim();
        String publishedAt = article.path("published_at").asText("").trim();
        String category = article.path("category").asText("").trim();
        String url = article.path("url").asText("").trim();
        if (!source.isEmpty()) doc.append("Source: ").append(source).append("\n");
        if (!author.isEmpty()) doc.append("Author: ").append(author).append("\n");
        if (!publishedAt.isEmpty()) doc.append("Published At: ").append(publishedAt).append("\n");
        if (!category.isEmpty()) doc.append("Category: ").append(category).append("\n");
        if (!url.isEmpty()) doc.append("URL: ").append(url).append("\n");
        doc.append("\n").append(article.path("body").asText("")).append("\n");
        Files.writeString(corpusDir.resolve(fname), doc.toString(), StandardCharsets.UTF_8);
        return fname;
    }

    private static String articleKey(JsonNode article) {
        String url = article.path("url").asText("").trim();
        if (!url.isEmpty()) return url;
        return article.path("title").asText("").trim().toLowerCase(Locale.ROOT);
    }

    private static String shortTypeLabel(String type) {
        return switch (type.toLowerCase(Locale.ROOT)) {
            case "inference_query" -> "Infer";
            case "comparison_query" -> "Compare";
            case "temporal_query" -> "Temporal";
            case "null_query" -> "Null";
            case "bridge" -> "Bridge";
            case "comparison" -> "Compare";
            default -> type;
        };
    }

    private static String sanitizeStem(String raw) {
        String s = raw.replaceAll("[^A-Za-z0-9._-]+", "_").replaceAll("^_+|_+$", "");
        return s.isEmpty() ? "doc" : s;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String clean = s.replace('\n', ' ').trim();
        return clean.length() <= max ? clean : clean.substring(0, max - 3) + "...";
    }
}
