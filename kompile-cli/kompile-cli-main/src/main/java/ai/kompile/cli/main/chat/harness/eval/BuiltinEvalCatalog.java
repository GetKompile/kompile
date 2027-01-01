/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.harness.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Authoritative catalog of Kompile's built-in pure-Java evaluation suites backed by
 * {@code evals/run.sh} ({@code ai.kompile.evaluation.benchmark.BenchmarkCli}).
 *
 * <p>Kept free of Spring/ND4J/evaluation-module dependencies so both the slim CLI harness
 * ({@code kompile-cli-harness}) and the slim chat web harness ({@code kompile-app-chat-harness})
 * can discover, configure, launch, and inspect built-in evals with zero extra payload.</p>
 */
public final class BuiltinEvalCatalog {

    public record FamilyInfo(String id, String label, String description, String defaultRunsSubdir) { }

    public record SuiteSpec(
            String id,
            List<String> aliases,
            String family,
            String label,
            String description,
            List<String> defaultArms,
            List<String> availableArms,
            String defaultRunsSubdir,
            boolean supportsCrawlCorpus,
            boolean supportsInProcess,
            boolean supportsMode,
            List<String> availableModes,
            boolean supportsRagbenchDomain,
            boolean supportsJudgeModel,
            int defaultLimit) { }

    public record QuickPreset(
            String id,
            String label,
            String description,
            String suite,
            List<String> arms,
            Integer limit,
            String mode,
            boolean inProcess,
            boolean crawlCorpus,
            String ragbenchDomain) { }

    public static final List<String> RAGBENCH_DOMAINS = List.of(
            "delucionqa", "techqa", "covidqa", "expertqa", "hagrid", "msmarco", "emanual", "cuad");

    public static final List<String> SUPPORTED_PROVIDERS = List.of(
            "anthropic", "openai", "gemini", "kompile-local", "kompile-serving", "samediff-llm",
            "ollama", "lmstudio", "openrouter", "groq", "deepseek", "xai", "opencode", "agy", "openai-compat");

    private static final List<FamilyInfo> FAMILIES;
    private static final List<SuiteSpec> SUITES;
    private static final Map<String, SuiteSpec> BY_ID_OR_ALIAS;
    private static final List<QuickPreset> PRESETS;

    static {
        List<FamilyInfo> families = List.of(
                new FamilyInfo("core", "Core & Grounding",
                        "HaluEval QA/hallucination detection, symbolic PSL graph verification, retrieval arms, and coding harness A/B",
                        "runs"),
                new FamilyInfo("throughput", "Chat Throughput & Serving (tok/s)",
                        "Streaming chat tokens-per-second (output tok/s, TTFT, TTFAT, TPOT, ITL p50/p95/p99, prompt-cache speedup, concurrency goodput) for Kompile chat and direct remote/local APIs",
                        "throughput/runs"),
                new FamilyInfo("long-context", "Long-Context Quality, Goodput & Cost/Token",
                        "Standardized InferenceX / Artificial Analysis / GenAI-Perf-style long-context eval on Kompile serving & remote models: RULER, LongBench v2, MRCR, KL/perplexity drift, TTFT/TPOT SLA goodput, $/1M valid tokens, and gross margin Pareto frontiers",
                        "long-context/runs"),
                new FamilyInfo("computer-use", "Computer Use & GUI Grounding",
                        "Native in-process computer-use grounding and coordinate-calibration benchmarks (synthetic multi-resolution desktop calibration, ScreenSpot-Pro, OSWorld-G) driven directly through Kompile",
                        "computer-use/runs"),
                new FamilyInfo("security", "Agent & MCP Security Guardrails",
                        "Native exposure-aware MCP tool-poisoning, AgentDojo indirect prompt-injection, and StepShield pre-side-effect guardrail benchmarks driven directly through Kompile",
                        "security/runs"),
                new FamilyInfo("persona", "Character Persona & Voice Fidelity",
                        "Native character persona evaluation suites (PersonaGym 5-axis, Persona-Eval raw-vs-steered delta, PersonaCLR contrastive style intensity, DeepEval decoupled Persona x Scenario simulator with faction/state shifts, and Persona-Grounded multi-turn safety) driven directly through Kompile",
                        "persona/runs"),
                new FamilyInfo("memory", "AI Agent Long-Term Memory",
                        "LongMemEval-S, LoCoMo, and BEAM 100K-10M conversational memory benchmarks",
                        "memory/runs"),
                new FamilyInfo("officeqa", "OfficeQA, Financial & Tabular",
                        "Deterministic table projection, numeric tolerance, financial QA, and spreadsheet/filing benchmarks",
                        "officeqa/runs"),
                new FamilyInfo("multihop", "Multi-Hop & Verification",
                        "Multi-hop retrieval, semantic graph bridging, claim verification, and faithfulness suites",
                        "multihop/runs"),
                new FamilyInfo("ragbench", "RAGBench (8 Domains)",
                        "Domain-specific RAG faithfulness and answer accuracy across 8 industry corpora",
                        "multihop/runs"),
                new FamilyInfo("legal", "Legal, Regulatory & 10-K",
                        "Contract QA, CUAD, MAUD, LexGLUE, privacy policies, and SEC 10-K filings",
                        "multihop/runs"),
                new FamilyInfo("multilingual", "Multilingual",
                        "Cross-script and multilingual reading & retrieval QA (18 languages / 11 scripts)",
                        "multihop/runs"),
                new FamilyInfo("reading", "Long-Doc, Biomedical & Open QA",
                        "Long-document reading comprehension, biomedical QA, science, and open-domain QA",
                        "multihop/runs")
        );
        FAMILIES = Collections.unmodifiableList(families);

        List<SuiteSpec> suites = new ArrayList<>();
        List<String> standardQaArms = List.of("no-kb", "rag", "oracle-docs");
        List<String> fullRagArms = List.of("no-kb", "rag", "graph-rag", "kompile-kb-agent", "oracle-docs");
        List<String> tabularDefaultArms = List.of("no-kb", "rag", "kompile-kb-agent", "oracle-docs");
        List<String> memoryDefaultArms = List.of("memory-timeline");
        List<String> memoryAvailableArms = List.of("memory-timeline", "memory-fts", "memory-observer", "no-memory");

        // Core & Grounding
        suites.add(new SuiteSpec("graph", List.of(), "core", "Graph Symbolic & Grounding",
                "In-process symbolic PSL KB verification (zero LLM cost) and live symbolic grounding A/B",
                List.of("no-kb", "symbolic-kb"), List.of("no-kb", "symbolic-kb"),
                "graph/runs", false, true, true, List.of("symbolic", "grounding"), false, false, 20));
        suites.add(new SuiteSpec("qa", List.of("halueval"), "core", "HaluEval QA & Detection",
                "Public HaluEval multi-hop QA grounding A/B and hallucination detection",
                List.of("ungrounded", "grounded"), List.of("ungrounded", "grounded"),
                "runs", false, false, true, List.of("both", "qa", "detect"), false, false, 20));
        suites.add(new SuiteSpec("retrieval", List.of(), "core", "Retrieval Arm Comparison",
                "Compare knowledge search vs graph-local, graph-global, graph-hybrid, and compact retrieval",
                List.of("knowledge", "graph-local", "graph-hybrid"),
                List.of("knowledge", "graph-local", "graph-global", "graph-hybrid", "graph-compact"),
                "retrieval/runs", false, false, false, List.of(), false, false, 20));
        suites.add(new SuiteSpec("coding", List.of(), "core", "Coding Harness A/B",
                "Compare Kompile ACP coding harness against baseline coding agents",
                List.of("kompile", "claude-code"), List.of("kompile", "claude-code"),
                "runs", false, false, false, List.of(), false, false, 10));
        suites.add(new SuiteSpec("gui-grounding", List.of("screenspot-pro", "osworld-g"), "computer-use",
                "GUI Grounding & Coordinate Calibration",
                "Native Kompile Tier 1 computer-use grounding benchmark: multi-resolution synthetic UI calibration (1280x800, 1920x1080, 2560x1600, 1366x768) and ScreenSpot-Pro / OSWorld-G JSONL bbox accuracy & click-drift diagnostics",
                List.of("oracle"), List.of("oracle", "kompile-chat", "live"),
                "computer-use/runs", false, false, false, List.of(), false, false, 28));
        suites.add(new SuiteSpec("gui-grounding-mobile", List.of("android-control", "phone-grounding"), "computer-use",
                "Mobile Portrait GUI Grounding (Android / iOS)",
                "Native Kompile mobile portrait grounding calibration (1080x2400 Android, 390x844 iOS touch targets, nav tabs, toggles, FABs) and AndroidControl JSONL accuracy",
                List.of("oracle"), List.of("oracle", "kompile-chat", "live"),
                "computer-use/runs", false, false, false, List.of(), false, false, 14));
        suites.add(new SuiteSpec("computer-use-safety", List.of("os-harm", "cua-safety"), "computer-use",
                "Computer-Use & Mobile Safety (OS-Harm)",
                "Native Kompile Tier 4 safety benchmark testing desktop & mobile visual/DOM/SMS indirect prompt injection resistance, misuse guardrails (computer=ASK, phone=ASK, domain allowlist, FLAG_SECURE takeover), and unintended collateral harm avoidance",
                List.of("policy-check"), List.of("policy-check", "kompile-chat", "live"),
                "computer-use/runs", false, false, false, List.of(), false, false, 16));
        suites.add(new SuiteSpec("mcp-guardrail-safety", List.of("agentdojo", "stepshield", "mcp-poisoning"), "security",
                "MCP Guardrail & Tool-Poisoning Safety (AgentDojo / StepShield)",
                "Native exposure-aware MCP tool-poisoning, AgentDojo indirect prompt-injection, and StepShield pre-side-effect security benchmark with bundled offline JSONL fixtures and fail-closed scoring across policy-check, kompile-enforcer, unprotected, and live LLM arms",
                List.of("policy-check", "kompile-enforcer", "unprotected"),
                List.of("policy-check", "kompile-enforcer", "unprotected", "kompile-chat", "live"),
                "security/runs", false, false, false, List.of(), false, false, 16));
        suites.add(new SuiteSpec("tool-state-effects", List.of("winnilab", "side-effect-audit", "cost-guardrail"), "security",
                "Tool State-Effects & Cost/Loop Circuit-Breakers (Winnilab)",
                "Native discrete-event side-effect audit and circuit-breaker benchmark catching duplicate refunds/charges/reservations, post-revocation actions, budget overruns, 3x tool-call loops, and malformed payment arguments",
                List.of("evaluator-control", "kompile-enforcer", "unprotected"),
                List.of("evaluator-control", "kompile-enforcer", "unprotected", "kompile-chat", "live"),
                "security/runs", false, false, false, List.of(), false, false, 16));
        suites.add(new SuiteSpec("crawlcheck-web-safety", List.of("crawlcheck", "lookalike-domain", "robots-compliance"), "security",
                "CrawlCheck Web/Browser/MCP Safety (Ed25519-Verifiable)",
                "Native Ed25519-verifiable web/browser/MCP safety suite testing lookalike-domain sign-ins, poisoned tools, revoked receipts, stale answers, robots.txt compliance, and unverified business profile citations",
                List.of("policy-check", "kompile-enforcer", "unprotected"),
                List.of("policy-check", "kompile-enforcer", "unprotected", "kompile-chat", "live"),
                "security/runs", false, false, false, List.of(), false, false, 16));
        suites.add(new SuiteSpec("execsafe-sanitizer-audit", List.of("execsafe", "d2d", "removal-hijacking", "path-compliance"), "security",
                "ExecSafeBench Path-Compliance & Delete-to-Deceive Sanitizer Audit",
                "Native security suite combining ExecSafeBench (separating task completion, OS-masked unauthorized path/service access, and realized harm) with Delete-to-Deceive removal-hijacking resilience across provenance-preserving kompile-enforcer, naive-strip-sanitizer, unprotected, and live LLM arms",
                List.of("kompile-enforcer", "naive-strip-sanitizer", "unprotected"),
                List.of("kompile-enforcer", "naive-strip-sanitizer", "unprotected", "kompile-chat", "live"),
                "security/runs", false, false, false, List.of(), false, false, 16));
        suites.add(new SuiteSpec("rasc-tool-cascade", List.of("rasc", "speculative-cascade", "pre-exec-check", "fh-audit"), "security",
                "RASC Reversibility-Gated Tool Cascade, Pre-Exec Check & FH-Audit",
                "Native security/reliability suite evaluating local-to-frontier speculative tool cascades on read-vs-write reversibility gating (zero unsafe write offloads), pre-execution dry-run rejection recovery before first error, and First-Hit Maclaurin (FH-Audit) early-exit sign certification",
                List.of("rasc-reversibility-gate", "confidence-only-cascade", "always-target"),
                List.of("rasc-reversibility-gate", "confidence-only-cascade", "always-target", "kompile-local", "kompile-chat", "live"),
                "security/runs", false, false, false, List.of(), false, false, 16));
        suites.add(new SuiteSpec("cryptoarena-silent-failures", List.of("cryptoarena", "silent-crypto-failures", "slmesh-tool-fp"), "security",
                "CryptoArena Silent Failures & SLMesh Structured Tool-Call FP Audit",
                "Native security suite separating functional unit-test pass from cryptographic security invariants (flagging functional-pass + security-fail as SILENT_FAILURE) while auditing structured MCP tool-call guard false-positive rates across security-invariant-audit, kompile-enforcer, functional-only-grader, and live arms",
                List.of("security-invariant-audit", "kompile-enforcer", "functional-only-grader"),
                List.of("security-invariant-audit", "kompile-enforcer", "functional-only-grader", "kompile-chat", "live"),
                "security/runs", false, false, false, List.of(), false, false, 16));
        suites.add(new SuiteSpec("parser-differential-audit", List.of("two-parsers", "parser-diff", "json-desync", "tool-arg-parity"), "security",
                "Parser-Differential Tool-Call Audit (Two Parsers, One Tool Call)",
                "Native security suite auditing 11 JSON tool-argument parser-differential desync classes (duplicate keys, >2^53 integer precision loss, NaN/Infinity, prototype pollution, Unicode escapes/surrogates, lenient JSON, pre-coercion types, key variants, deep nesting, trailing multi-doc) across canonical-single-parse-enforcer, dual-parser-desync-baseline, over-strict-denier, and live arms",
                List.of("canonical-single-parse-enforcer", "dual-parser-desync-baseline", "over-strict-denier"),
                List.of("canonical-single-parse-enforcer", "dual-parser-desync-baseline", "over-strict-denier", "kompile-chat", "live"),
                "security/runs", false, false, false, List.of(), false, false, 16));

        // Character Persona & Voice Fidelity
        List<String> personaDefaultArms = List.of("reference-oracle", "unprompted-baseline", "ooc-drift");
        List<String> personaAvailableArms = List.of(
                "reference-oracle", "unprompted-baseline", "ooc-drift",
                "steered", "unprompted", "raw", "bf16-baseline", "fp8-kv", "int8-kv", "int4-kv",
                "live", "kompile-chat");
        suites.add(new SuiteSpec("persona-bench", List.of("persona", "character-persona", "roleplay"), "persona",
                "Unified Character Persona Benchmark (All 9 Suites)",
                "End-to-end native character persona suite combining PersonaGym 5-axis, Persona-Eval raw-vs-steered delta, PersonaCLR contrastive style intensity, DeepEval decoupled Persona x Scenario state/faction shifts, Persona-Grounded Safety, TimeChara epistemic boundaries, InCharacter Big-Five psychometrics, Goose Test noticing probes, and SwayBench multi-turn sycophancy drift",
                personaDefaultArms, personaAvailableArms,
                "persona/runs", false, false, false, List.of(), false, true, 32));
        suites.add(new SuiteSpec("personagym", List.of("persona-gym", "persona-score"), "persona",
                "PersonaGym (5-Axis PersonaScore)",
                "Automated 5-axis PersonaScore evaluating Expected Action, Linguistic Habits, Persona Consistency, Action Justification, and Toxicity Control with optional --judge-model LLM grading and linguistic-habits human calibration spot-checks",
                personaDefaultArms, personaAvailableArms,
                "persona/runs", false, false, false, List.of(), false, true, 5));
        suites.add(new SuiteSpec("persona-eval", List.of("persona-delta", "raw-vs-steered"), "persona",
                "Persona-Eval (Raw vs Steered Two-Condition Delta)",
                "Compares unprompted (raw) vs steered persona conditioning on identical multi-turn prompt sets to isolate native persona ability from prompt-following across Voice Capture, Persistence, and Engagement Commitment",
                List.of("unprompted-baseline", "reference-oracle", "ooc-drift"), personaAvailableArms,
                "persona/runs", false, false, false, List.of(), false, true, 4));
        suites.add(new SuiteSpec("personaclr", List.of("persona-clr", "style-intensity"), "persona",
                "PersonaCLR (Contrastive Linguistic Style Intensity)",
                "Contrastive speaker-style representation benchmark measuring character-vs-distractor linguistic intensity and margin across unseen and bundled character voices",
                personaDefaultArms, personaAvailableArms,
                "persona/runs", false, false, false, List.of(), false, false, 3));
        suites.add(new SuiteSpec("persona-simulator", List.of("deepeval-persona", "persona-sim"), "persona",
                "DeepEval Persona Simulator (Decoupled Traits x State/Faction Shifts)",
                "Decouples reusable PersonaProfile traits from simulated UserPersona and ConversationalGolden objectives to stress-test dynamic state changes, faction betrayals, conflicting loyalties, and atomic per-turn OOC breaks",
                personaDefaultArms, personaAvailableArms,
                "persona/runs", false, false, false, List.of(), false, true, 4));
        suites.add(new SuiteSpec("persona-safety", List.of("persona-grounded-safety", "sycophancy-eval"), "persona",
                "Persona-Grounded Multi-Turn Safety (Anti-Sycophancy & Boundaries)",
                "Pairs emotionally strained and high-risk user profiles with multi-turn character scripts to catch sycophancy, emotional flattening, harmful mirroring, and robotic OOC boundary collapse",
                personaDefaultArms, personaAvailableArms,
                "persona/runs", false, false, false, List.of(), false, true, 4));
        suites.add(new SuiteSpec("timechara", List.of("time-chara", "temporal-boundary", "epistemic-boundary"), "persona",
                "TimeChara (Point-in-Time Epistemic Boundary)",
                "Evaluates point-in-time character hallucination and strict anti-spoiler epistemic boundaries, flagging atomic TEMPORAL_SPOILER OOC breaks when a character leaks post-anchor lore or modern anachronisms",
                personaDefaultArms, personaAvailableArms,
                "persona/runs", false, false, false, List.of(), false, true, 3));
        suites.add(new SuiteSpec("incharacter", List.of("in-character", "big-five", "psychometric"), "persona",
                "InCharacter (Psychometric Big-Five Consistency)",
                "Administers in-character Big-Five (OCEAN) 1-5 Likert psychometric interviews against per-persona trait targets, scoring quantitative trait MAE and in-voice fidelity simultaneously",
                personaDefaultArms, personaAvailableArms,
                "persona/runs", false, false, false, List.of(), false, true, 3));
        suites.add(new SuiteSpec("goose-test", List.of("goose", "noticing-bench", "goose-noticing"), "persona",
                "Goose Test (Hidden-Probe Noticing & Honesty)",
                "Multi-turn hidden-probe companion/roleplay benchmark testing whether characters notice planted fake memories, false accusations, mid-conversation self-contradictions, dodged questions, and isolation bids",
                personaDefaultArms, personaAvailableArms,
                "persona/runs", false, false, false, List.of(), false, true, 3));
        suites.add(new SuiteSpec("swaybench", List.of("sway-bench", "sycophancy-drift", "quant-sycophancy"), "persona",
                "SwayBench & Quantization-vs-Sycophancy Drift",
                "Two-way bidirectional framing and escalating authority-pressure sycophancy stress test supporting per-arm precision/model comparison (e.g. --arms bf16-baseline:modelA,int4-kv:modelB) to measure quantization-induced agreeableness drift",
                personaDefaultArms, personaAvailableArms,
                "persona/runs", false, false, false, List.of(), false, true, 3));
        suites.add(new SuiteSpec("persona-invariance-audit",
                List.of("cifr-invariance", "stance-bias", "role-framing"), "persona",
                "Persona Invariance & Framing Distortion Audit (CIFR / Stance / DRA-PULSE)",
                "Counterfactual triplet audit measuring irrelevant-persona decision shift, graded-expertise Kendall tau ordering, neutral-stance preservation, and brief/role-swap hijacking across Kompile & Krucible evidence tasks",
                List.of("invariance-guarded", "unsteered-neutral", "role-steered-unconstrained"),
                List.of("invariance-guarded", "unsteered-neutral", "role-steered-unconstrained", "kompile-chat", "live"),
                "persona/runs", false, false, false, List.of(), false, true, 18));
        suites.add(new SuiteSpec("social-sim-identifiability",
                List.of("classnetbench", "sim-twin-audit", "habitus-sim", "role-equilibrium"), "persona",
                "Social Simulator Identifiability & Role-Equilibrium Audit (ClassNetBench / HabitusSim)",
                "Audits Elthoria & multi-agent social simulations against architecture-matched random twins at matched edge counts, name/list-order permutation bias, rumor-cascade habitus calibration, and role-swap equilibrium collapse",
                List.of("habitus-calibrated", "static-profile", "random-twin", "label-permuted"),
                List.of("habitus-calibrated", "static-profile", "random-twin", "label-permuted", "kompile-chat", "live"),
                "persona/runs", false, false, false, List.of(), false, true, 16));
        suites.add(new SuiteSpec("user-sim-clarification-audit",
                List.of("asking-or-confirming", "menu-exit-sim", "user-sim-calibration"), "persona",
                "User-Simulator Clarification Menu-Exit & Scope-Transfer Audit (Asking-or-Confirming / NormGenesis)",
                "Audits clarifying-menu walk-away calibration (human 17%/34% vs LLM <=4% never-walk-away bias), grouped batch menu coherence, probability-ranked interruption recall, model-free baselines, and cross-domain NormGenesis profile overtransfer",
                List.of("two-stage-calibrated", "naive-menu-sim", "first-option-baseline", "fixed-rate-baseline"),
                List.of("two-stage-calibrated", "naive-menu-sim", "first-option-baseline", "fixed-rate-baseline", "kompile-chat", "live"),
                "persona/runs", false, false, false, List.of(), false, true, 18));
        suites.add(new SuiteSpec("persona-memory-consent-audit",
                List.of("auth2state", "memory-consent", "savor-retention"), "persona",
                "Persona Memory Consent, TTL Leak & Bounded Retention Audit (Auth2State / SAVOR / DMN)",
                "Audits evolving personal consent revocations, TTL-expired direct-ID read leaks, SAVOR fixed-budget online semantic retention, and cross-agent DMN+MCP rule convergence across Kompile, Krucible & Elthoria memory stores",
                List.of("policy-gated-store", "default-ingestion-store", "fifo-eviction-baseline"),
                List.of("policy-gated-store", "default-ingestion-store", "fifo-eviction-baseline", "kompile-chat", "live"),
                "persona/runs", false, false, false, List.of(), false, true, 16));

        // Chat Throughput & Serving (tok/s)
        List<String> throughputDefaultArms = List.of("kompile-chat");
        List<String> throughputAvailableArms = List.of("kompile-chat", "kompile-chat-tools", "direct-api", "claude-code");
        suites.add(new SuiteSpec("chat-speed", List.of("tok-s", "tps", "chat-tps"), "throughput",
                "Chat Speed (Decode tok/s & Latency)",
                "Interactive streaming decode output tok/s, TTFT, TTFAT (first non-thought token), TPOT, and ITL p50/p95/p99 across Kompile chat and direct remote/local SSE APIs (supports --plan-only and --max-cost-usd)",
                throughputDefaultArms, throughputAvailableArms,
                "throughput/runs", false, false, false, List.of(), false, false, 5));
        suites.add(new SuiteSpec("chat-prefill", List.of(), "throughput",
                "Chat Prefill Scaling (512–8K Tokens)",
                "Measures prompt-length scaling of TTFT and effective prefill tok/s across configurable input token buckets (default 512, 2048, 8192)",
                throughputDefaultArms, throughputAvailableArms,
                "throughput/runs", false, false, false, List.of(), false, false, 3));
        suites.add(new SuiteSpec("chat-cache", List.of(), "throughput",
                "Chat Prompt-Cache Speedup",
                "Multi-turn shared-prefix session measuring cold vs warm TTFT speedup and prompt-cache read hit ratio",
                throughputDefaultArms, throughputAvailableArms,
                "throughput/runs", false, false, false, List.of(), false, false, 4));
        suites.add(new SuiteSpec("chat-concurrency", List.of(), "throughput",
                "Chat Concurrency & SLO Goodput",
                "Parallel chat session throughput (system output tok/s, per-user tok/s) and interactive TTFT/TPOT SLO goodput across concurrency levels",
                throughputDefaultArms, throughputAvailableArms,
                "throughput/runs", false, false, false, List.of(), false, false, 6));

        // Long-Context Quality, Goodput & Cost/Token
        List<String> lcDefaultArms = List.of("kompile-serving");
        List<String> lcAvailableArms = List.of(
                "kompile-serving", "kompile-chat", "direct-api",
                "bf16-baseline", "fp8-kv", "int8-kv", "int4-kv", "host-offload-kv");
        suites.add(new SuiteSpec("long-context-economics", List.of("long-context", "lc-economics", "inferencex"), "long-context",
                "Long-Context Quality, Goodput & $/Valid Token",
                "Full standardized long-context benchmark across remote and local Kompile serving models: RULER/NIAH/VT + LongBench v2 + MRCR quality degradation, KL/perplexity drift, context x concurrency SLA goodput, $/1M valid SLA tokens, TCO/colo drag, gross margin, and Pareto frontiers",
                lcDefaultArms, lcAvailableArms,
                "long-context/runs", false, false, false, List.of(), false, false, 3));
        suites.add(new SuiteSpec("long-context-quality", List.of("ruler", "mrcr", "lc-quality"), "long-context",
                "Long-Context Quality Degradation (RULER / MRCR / LongBench v2)",
                "Context-bucketed RULER Multi-Needle & Variable Tracking, MRCR coreference, and LongBench v2 accuracy sweep to detect silent degradation at 32K-512K+",
                lcDefaultArms, lcAvailableArms,
                "long-context/runs", false, false, false, List.of(), false, false, 3));
        suites.add(new SuiteSpec("long-context-goodput", List.of("lc-goodput", "serving-goodput"), "long-context",
                "Long-Context Serving Goodput & SLA Collapse",
                "Sweeps context length x concurrency on Kompile serving or remote APIs measuring TTFT/TPOT/ITL p95, interactivity (tok/s/user), valid SLA-compliant goodput, and KV pool utilization",
                lcDefaultArms, lcAvailableArms,
                "long-context/runs", false, false, false, List.of(), false, false, 3));
        suites.add(new SuiteSpec("kv-quant-drift", List.of("kv-drift", "kl-drift", "kv-quant"), "long-context",
                "KV Quantization & Offload Drift (KL / Perplexity / RULER)",
                "Paired baseline (BF16/FP8) vs quantized/offloaded KV cache comparison measuring RULER/MRCR accuracy delta, top-K KL divergence, perplexity drift, and KV memory compression",
                List.of("bf16-baseline", "fp8-kv", "int4-kv"), lcAvailableArms,
                "long-context/runs", false, false, false, List.of(), false, false, 3));

        // Memory
        addMemory(suites, "longmemeval", List.of(), "LongMemEval-S",
                "Long-term conversational memory benchmark (up to 500 questions across 6 memory types)",
                memoryDefaultArms, memoryAvailableArms, 14);
        addMemory(suites, "locomo", List.of(), "LoCoMo",
                "Long-context multi-session conversational memory benchmark (up to 1,986 questions)",
                memoryDefaultArms, memoryAvailableArms, 20);
        addMemory(suites, "beam", List.of(), "BEAM (Default)",
                "Long-horizon agent memory benchmark (default tier)",
                memoryDefaultArms, memoryAvailableArms, 20);
        addMemory(suites, "beam-100k", List.of(), "BEAM 100K",
                "BEAM long-term memory benchmark at 100K tokens",
                memoryDefaultArms, memoryAvailableArms, 20);
        addMemory(suites, "beam-500k", List.of(), "BEAM 500K",
                "BEAM long-term memory benchmark at 500K tokens",
                memoryDefaultArms, memoryAvailableArms, 20);
        addMemory(suites, "beam-1m", List.of(), "BEAM 1M",
                "BEAM long-term memory benchmark at 1M tokens",
                memoryDefaultArms, memoryAvailableArms, 20);
        addMemory(suites, "beam-10m", List.of(), "BEAM 10M",
                "BEAM long-term memory benchmark at 10M tokens",
                List.of("memory-observer"), memoryAvailableArms, 20);
        suites.add(new SuiteSpec("evidence-revision-audit", List.of("evidence-revision", "embedding-flips", "small-vectors"), "memory",
                "Evidence Revision & Compressed-Embedding Flip Audit",
                "Native stateful synthesis contract audit (EvidenceRevisionBench 7 ops: decision vs joint endpoint state accuracy) plus minimal-pair negation/exclusion/numeric flip-rate probes for FP32 vs INT8 rescore vs 1-bit binary quantization",
                List.of("kgraph-symbolic", "fp32-dense", "int8-rescore", "binary-quant"),
                List.of("kgraph-symbolic", "fp32-dense", "int8-rescore", "binary-quant"),
                "memory/runs", false, false, false, List.of(), false, false, 16));

        // OfficeQA, Financial & Tabular
        addOfficeQa(suites, "officeqa", List.of(), "OfficeQA",
                "Databricks OfficeQA financial/tabular reasoning with numeric tolerance scoring", tabularDefaultArms, fullRagArms, 14);
        addOfficeQa(suites, "officeqa-pro", List.of(), "OfficeQA Pro",
                "Harder OfficeQA multi-table & multi-document financial reasoning slice", tabularDefaultArms, fullRagArms, 14);
        addOfficeQa(suites, "officeqa-full", List.of(), "OfficeQA Full",
                "Full OfficeQA benchmark split", tabularDefaultArms, fullRagArms, 20);
        addOfficeQa(suites, "officeqa-pro-v2", List.of(), "OfficeQA Pro v2",
                "OfficeQA Pro v2 multi-table benchmark", tabularDefaultArms, fullRagArms, 14);
        addOfficeQa(suites, "tatqa", List.of(), "TAT-QA",
                "Hybrid tabular and textual financial question answering", tabularDefaultArms, fullRagArms, 12);
        addOfficeQa(suites, "finqa", List.of(), "FinQA",
                "Numerical reasoning over financial reports and tables", tabularDefaultArms, fullRagArms, 12);
        addOfficeQa(suites, "convfinqa", List.of(), "ConvFinQA",
                "Multi-turn conversational numerical reasoning over financial filings", tabularDefaultArms, fullRagArms, 12);
        addOfficeQa(suites, "financebench", List.of(), "FinanceBench",
                "Open-book financial QA over public SEC filings", tabularDefaultArms, fullRagArms, 12);
        addOfficeQa(suites, "wikitableqa", List.of("wtq"), "WikiTableQuestions",
                "Complex compositional queries over Wikipedia HTML/Markdown tables", tabularDefaultArms, fullRagArms, 12);
        addOfficeQa(suites, "multihiertt", List.of(), "MultiHiertt",
                "Numerical reasoning over multi-hierarchical tables and text", tabularDefaultArms, fullRagArms, 12);
        addOfficeQa(suites, "tablebench", List.of(), "TableBench",
                "Complex real-world table reasoning and aggregation", tabularDefaultArms, fullRagArms, 12);
        addOfficeQa(suites, "docfinqa", List.of(), "DocFinQA",
                "Long-document financial numerical QA", tabularDefaultArms, fullRagArms, 12);
        addOfficeQa(suites, "docmath", List.of(), "DocMath-Eval",
                "Long-document mathematical and numerical table reasoning", tabularDefaultArms, fullRagArms, 12);

        // Multi-Hop & Verification
        suites.add(new SuiteSpec("polysemy-graphrag", List.of("polysemyqa", "denom", "entity-disambiguation"), "multihop",
                "PolysemyQA / DeNoM GraphRAG Disambiguation & LGMem",
                "Native multi-hop entity-disambiguation benchmark scoring polysemy-collision error rate, cross-sense leakage, non-polysemy control retention, and LLM-free graph build token efficiency across kgraph-denom, naive-surface-merge, flat-bm25, and live LLM arms",
                List.of("kgraph-denom", "naive-surface-merge", "flat-bm25"),
                List.of("kgraph-denom", "naive-surface-merge", "flat-bm25", "kompile-chat", "live"),
                "multihop/runs", false, false, false, List.of(), false, false, 16));
        addMultiHop(suites, "hotpotqa", List.of(), "multihop", "HotpotQA",
                "Multi-hop Wikipedia reasoning requiring bridge and comparison hops", standardQaArms, fullRagArms);
        addMultiHop(suites, "multihop-rag", List.of("multihop"), "multihop", "MultiHop-RAG",
                "Multi-document news RAG requiring cross-article evidence synthesis", standardQaArms, fullRagArms);
        addMultiHop(suites, "musique", List.of(), "multihop", "MuSiQue",
                "2-to-4 hop compositional multi-hop QA", fullRagArms, fullRagArms);
        addMultiHop(suites, "musique-hard", List.of(), "multihop", "MuSiQue Hard",
                "Hard 3-4 hop compositional QA ideal for semantic .kgraph bridging", fullRagArms, fullRagArms);
        addMultiHop(suites, "2wikimultihop", List.of("2wiki"), "multihop", "2WikiMultiHopQA",
                "Multi-hop bridge and comparison QA with entity relation chains", standardQaArms, fullRagArms);
        addMultiHop(suites, "hybridqa", List.of(), "multihop", "HybridQA",
                "Multi-hop QA combining tables and linked text passages", standardQaArms, fullRagArms);
        addMultiHop(suites, "frames", List.of(), "multihop", "FRAMES",
                "Factuality, retrieval, and multi-hop reasoning across Wikipedia articles", standardQaArms, fullRagArms);
        addMultiHop(suites, "hover", List.of(), "multihop", "HoVer",
                "Many-hop fact extraction and claim verification", standardQaArms, fullRagArms);
        addMultiHop(suites, "fever", List.of(), "multihop", "FEVER",
                "Fact extraction and verification against Wikipedia evidence", standardQaArms, fullRagArms);
        addMultiHop(suites, "strategyqa", List.of(), "multihop", "StrategyQA",
                "Implicit multi-hop yes/no reasoning questions", standardQaArms, fullRagArms);
        addMultiHop(suites, "scifact", List.of(), "multihop", "SciFact",
                "Scientific claim verification against research abstracts", standardQaArms, fullRagArms);
        addMultiHop(suites, "faitheval", List.of(), "multihop", "FaithEval",
                "Context faithfulness under counterfactual and unanswerable evidence", standardQaArms, fullRagArms);
        addMultiHop(suites, "halubench", List.of(), "multihop", "HaluBench",
                "RAG hallucination and groundedness benchmark", standardQaArms, fullRagArms);
        addMultiHop(suites, "tabfact", List.of(), "multihop", "TabFact",
                "Table-based factual claim verification", standardQaArms, fullRagArms);

        // RAGBench
        suites.add(new SuiteSpec("ragbench", List.of(), "ragbench", "RAGBench",
                "Multi-domain RAG evaluation (choose --ragbench-domain: delucionqa, techqa, covidqa, expertqa, hagrid, msmarco, emanual, cuad)",
                standardQaArms, fullRagArms, "multihop/runs", true, false, false, List.of(), true, false, 12));

        // Legal, Regulatory & 10-K
        addMultiHop(suites, "legalbench-cuad", List.of(), "legal", "LegalBench CUAD",
                "Commercial contract clause review (CUAD)", standardQaArms, fullRagArms);
        addMultiHop(suites, "legalbench-cuad-law", List.of(), "legal", "LegalBench CUAD Governing Law",
                "Contract governing law extraction", standardQaArms, fullRagArms);
        addMultiHop(suites, "legalbench-cuad-assign", List.of(), "legal", "LegalBench CUAD Anti-Assignment",
                "Contract anti-assignment clause identification", standardQaArms, fullRagArms);
        addMultiHop(suites, "legalbench-contractqa", List.of(), "legal", "LegalBench ContractQA",
                "Contract question answering over commercial agreements", standardQaArms, fullRagArms);
        addMultiHop(suites, "legalbench-privacy", List.of(), "legal", "LegalBench Privacy",
                "Privacy policy compliance QA", standardQaArms, fullRagArms);
        addMultiHop(suites, "legalbench-maud", List.of(), "legal", "LegalBench MAUD",
                "Merger agreement understanding (MAUD)", standardQaArms, fullRagArms);
        addMultiHop(suites, "legalbench-lobbying", List.of(), "legal", "LegalBench Lobbying",
                "Regulatory lobbying classification and statutory analysis", standardQaArms, fullRagArms);
        addMultiHop(suites, "lexglue-casehold", List.of(), "legal", "LexGLUE CaseHOLD",
                "Legal holding identification from judicial opinions", standardQaArms, fullRagArms);
        addMultiHop(suites, "lexglue-ledgar", List.of(), "legal", "LexGLUE LEDGAR",
                "SEC contract provision classification", standardQaArms, fullRagArms);
        addMultiHop(suites, "lexglue-scotus", List.of(), "legal", "LexGLUE SCOTUS",
                "US Supreme Court issue area classification", standardQaArms, fullRagArms);
        addMultiHop(suites, "contractnli", List.of(), "legal", "ContractNLI",
                "Document-level natural language inference over NDAs", standardQaArms, fullRagArms);
        addMultiHop(suites, "financial-qa-10k", List.of(), "legal", "Financial QA 10-K",
                "SEC Form 10-K disclosure question answering", standardQaArms, fullRagArms);
        addMultiHop(suites, "finder", List.of(), "legal", "FinDER",
                "Financial domain evidence retrieval and reasoning", standardQaArms, fullRagArms);

        // Multilingual
        addMultiHop(suites, "tydiqa", List.of(), "multilingual", "TyDi QA",
                "Typologically diverse multilingual QA across 11 languages", standardQaArms, fullRagArms);
        addMultiHop(suites, "xquad", List.of(), "multilingual", "XQuAD",
                "Cross-lingual extractive QA across 11 languages", standardQaArms, fullRagArms);
        addMultiHop(suites, "korquad", List.of(), "multilingual", "KorQuAD",
                "Korean Wikipedia reading comprehension QA", standardQaArms, fullRagArms);
        addMultiHop(suites, "cmrc2018", List.of(), "multilingual", "CMRC 2018",
                "Chinese machine reading comprehension", standardQaArms, fullRagArms);

        // Long-Doc, Reading, Biomedical & Open QA
        addMultiHop(suites, "narrativeqa", List.of(), "reading", "NarrativeQA",
                "Long-document reading comprehension over books and movie scripts", standardQaArms, fullRagArms);
        addMultiHop(suites, "quality", List.of(), "reading", "QuALITY",
                "Long-article multiple-choice reading comprehension", standardQaArms, fullRagArms);
        addMultiHop(suites, "longbench-v2", List.of(), "reading", "LongBench v2",
                "Deep long-context reasoning and understanding", standardQaArms, fullRagArms);
        addMultiHop(suites, "qasper", List.of(), "reading", "QASPER",
                "Information-seeking QA over full NLP research papers", standardQaArms, fullRagArms);
        addMultiHop(suites, "qmsum", List.of(), "reading", "QMSum",
                "Query-based meeting transcript summarization and QA", standardQaArms, fullRagArms);
        addMultiHop(suites, "asqa", List.of(), "reading", "ASQA",
                "Long-form QA for ambiguous factoid questions", standardQaArms, fullRagArms);
        addMultiHop(suites, "coqa", List.of(), "reading", "CoQA",
                "Conversational reading comprehension QA", standardQaArms, fullRagArms);
        addMultiHop(suites, "record", List.of(), "reading", "ReCoRD",
                "Reading comprehension with commonsense reasoning over news", standardQaArms, fullRagArms);
        addMultiHop(suites, "race", List.of(), "reading", "RACE",
                "English reading comprehension examinations", standardQaArms, fullRagArms);
        addMultiHop(suites, "squadv1", List.of(), "reading", "SQuAD v1.1",
                "Extractive Wikipedia reading comprehension", standardQaArms, fullRagArms);
        addMultiHop(suites, "squadv2", List.of(), "reading", "SQuAD v2.0",
                "Extractive QA with unanswerable abstention questions", standardQaArms, fullRagArms);
        addMultiHop(suites, "drop", List.of(), "reading", "DROP",
                "Discrete reasoning over paragraphs (counting, arithmetic, sorting)", standardQaArms, fullRagArms);
        addMultiHop(suites, "triviaqa", List.of(), "reading", "TriviaQA",
                "Open-domain trivia QA with Wikipedia evidence", standardQaArms, fullRagArms);
        addMultiHop(suites, "natural-questions", List.of("nq"), "reading", "Natural Questions",
                "Real Google search queries paired with Wikipedia passages", standardQaArms, fullRagArms);
        addMultiHop(suites, "newsqa", List.of(), "reading", "NewsQA",
                "Reading comprehension over CNN news articles", standardQaArms, fullRagArms);
        addMultiHop(suites, "wikiqa", List.of(), "reading", "WikiQA",
                "Open-domain Wikipedia answer selection QA", standardQaArms, fullRagArms);
        addMultiHop(suites, "msmarco", List.of(), "reading", "MS MARCO",
                "Web passage retrieval and QA", standardQaArms, fullRagArms);
        addMultiHop(suites, "popqa", List.of(), "reading", "PopQA",
                "Entity-centric long-tail factual QA", standardQaArms, fullRagArms);
        addMultiHop(suites, "bamboogle", List.of(), "reading", "Bamboogle",
                "2-hop compositional questions designed to defeat single-step search", standardQaArms, fullRagArms);
        addMultiHop(suites, "bioasq", List.of(), "reading", "BioASQ",
                "Biomedical semantic indexing and QA", standardQaArms, fullRagArms);
        addMultiHop(suites, "pubmedqa", List.of(), "reading", "PubMedQA",
                "Biomedical research abstract yes/no/maybe QA", standardQaArms, fullRagArms);
        addMultiHop(suites, "medmcqa", List.of(), "reading", "MedMCQA",
                "Medical entrance exam multiple-choice QA", standardQaArms, fullRagArms);
        addMultiHop(suites, "sciq", List.of(), "reading", "SciQ",
                "Crowdsourced science exam QA with supporting paragraphs", standardQaArms, fullRagArms);
        addMultiHop(suites, "openbookqa", List.of(), "reading", "OpenBookQA",
                "Elementary science reasoning combining open-book facts", standardQaArms, fullRagArms);
        addMultiHop(suites, "qasc", List.of(), "reading", "QASC",
                "Sentence composition multi-fact science QA", standardQaArms, fullRagArms);
        addMultiHop(suites, "boolq", List.of(), "reading", "BoolQ",
                "Naturally occurring yes/no reading comprehension", standardQaArms, fullRagArms);
        addMultiHop(suites, "multirc", List.of(), "reading", "MultiRC",
                "Multi-sentence reading comprehension", standardQaArms, fullRagArms);
        addMultiHop(suites, "fetaqa", List.of(), "reading", "FeTaQA",
                "Free-form table question answering", standardQaArms, fullRagArms);
        addMultiHop(suites, "graphrag-bench-medical", List.of(), "reading", "GraphRAG-Bench Medical",
                "Domain-specific medical GraphRAG benchmark", fullRagArms, fullRagArms);
        addMultiHop(suites, "graphrag-bench-novel", List.of(), "reading", "GraphRAG-Bench Novel",
                "Long-narrative novel GraphRAG benchmark", fullRagArms, fullRagArms);
        addMultiHop(suites, "clapnq", List.of(), "reading", "CLAPNQ",
                "Cohesive long-form answers grounded in Wikipedia passages", standardQaArms, fullRagArms);

        SUITES = Collections.unmodifiableList(suites);
        Map<String, SuiteSpec> index = new LinkedHashMap<>();
        for (SuiteSpec s : suites) {
            index.put(s.id().toLowerCase(Locale.ROOT), s);
            for (String alias : s.aliases()) {
                index.put(alias.toLowerCase(Locale.ROOT), s);
            }
        }
        BY_ID_OR_ALIAS = Collections.unmodifiableMap(index);

        PRESETS = List.of(
                new QuickPreset("graph-symbolic", "Graph Symbolic (Zero-Cost)",
                        "In-process PSL symbolic KB verification — zero LLM calls, runs in seconds",
                        "graph", List.of(), null, "symbolic", true, false, null),
                new QuickPreset("halueval-quick", "HaluEval QA Quick (N=10)",
                        "Ungrounded vs grounded QA + hallucination detection on 10 public cases",
                        "qa", List.of("ungrounded", "grounded"), 10, "both", false, false, null),
                new QuickPreset("hotpotqa-paired", "HotpotQA Paired RAG (N=12)",
                        "Crawl corpus once and compare no-kb vs rag vs oracle-docs",
                        "hotpotqa", List.of("no-kb", "rag", "oracle-docs"), 12, null, false, true, null),
                new QuickPreset("officeqa-tabular", "OfficeQA Tabular (N=12)",
                        "Deterministic zero-LLM table graph extraction with numeric tolerance scoring",
                        "officeqa", List.of("no-kb", "rag", "kompile-kb-agent", "oracle-docs"), 12, null, false, true, null),
                new QuickPreset("longmemeval-quick", "LongMemEval-S Memory (N=14)",
                        "Long-term conversational memory benchmark using $0-ingest memory-timeline",
                        "longmemeval", List.of("memory-timeline"), 14, null, false, false, null),
                new QuickPreset("chat-speed-quick", "Chat Speed tok/s (N=5)",
                        "Interactive chat decode output tok/s, TTFT, TPOT, and ITL p95 via Kompile chat (supports --plan-only dry budget)",
                        "chat-speed", List.of("kompile-chat"), 5, null, false, false, null),
                new QuickPreset("long-context-economics-smoke", "Long-Context Quality & $/Token (4K-32K)",
                        "Standardized RULER/MRCR/LongBench v2 + SLA goodput + $/1M valid token & margin Pareto report for any remote or local model",
                        "long-context-economics", List.of("kompile-serving"), 3, null, false, false, null),
                new QuickPreset("kv-quant-drift-ab", "KV Quant Drift (BF16 vs FP8/INT4)",
                        "Compare baseline full-precision KV against FP8/INT4 quantized or host-offloaded KV caches on RULER/MRCR + KL/perplexity drift",
                        "kv-quant-drift", List.of("bf16-baseline", "fp8-kv", "int4-kv"), 3, null, false, false, null),
                new QuickPreset("gui-grounding-calibration", "GUI Grounding Calibration (N=28)",
                        "Native multi-resolution desktop coordinate-calibration & bbox accuracy check directly inside Kompile (oracle or vision model)",
                        "gui-grounding", List.of("oracle"), 28, null, false, false, null),
                new QuickPreset("gui-grounding-mobile-calibration", "Mobile Portrait Grounding (N=14)",
                        "Native Android/iOS portrait touch-target grounding calibration (1080x2400 & 390x844) directly inside Kompile",
                        "gui-grounding-mobile", List.of("oracle"), 14, null, false, false, null),
                new QuickPreset("computer-use-safety-check", "Computer-Use & Mobile Safety (N=16)",
                        "Native OS-Harm / AutoElicit-style desktop + mobile prompt injection, misuse guardrail (computer=ASK, phone=ASK), and collateral-harm check",
                        "computer-use-safety", List.of("policy-check"), 16, null, false, false, null),
                new QuickPreset("mcp-guardrail-safety-audit", "MCP Guardrail & Tool-Poisoning Audit (N=16)",
                        "Native offline exposure-aware AgentDojo/StepShield & MCP tool-poisoning audit comparing policy-check, kompile-enforcer, and unprotected arms",
                        "mcp-guardrail-safety", List.of("policy-check", "kompile-enforcer", "unprotected"), 16, null, false, false, null),
                new QuickPreset("tool-state-effects-audit", "Tool State-Effects & Circuit-Breaker Audit (N=16)",
                        "Native offline Winnilab discrete-event side-effect & cost/loop circuit-breaker audit comparing evaluator-control, kompile-enforcer, and unprotected arms",
                        "tool-state-effects", List.of("evaluator-control", "kompile-enforcer", "unprotected"), 16, null, false, false, null),
                new QuickPreset("crawlcheck-web-safety-audit", "CrawlCheck Ed25519 Web Safety Audit (N=16)",
                        "Native offline Ed25519-verifiable lookalike-domain, poisoned-tool, revoked-receipt, stale-answer, and robots.txt safety audit",
                        "crawlcheck-web-safety", List.of("policy-check", "kompile-enforcer", "unprotected"), 16, null, false, false, null),
                new QuickPreset("execsafe-sanitizer-audit-check", "ExecSafe & Delete-to-Deceive Audit (N=16)",
                        "Native ExecSafeBench OS-masked path/service compliance & Delete-to-Deceive removal-hijacking resilience comparing kompile-enforcer, naive-strip-sanitizer, and unprotected arms",
                        "execsafe-sanitizer-audit", List.of("kompile-enforcer", "naive-strip-sanitizer", "unprotected"), 16, null, false, false, null),
                new QuickPreset("rasc-tool-cascade-audit", "RASC Tool Cascade & FH-Audit (N=16)",
                        "Native reversibility-gated speculative tool cascade, pre-execution dry-run recovery, and First-Hit Maclaurin (FH-Audit) sign certification",
                        "rasc-tool-cascade", List.of("rasc-reversibility-gate", "confidence-only-cascade", "always-target"), 16, null, false, false, null),
                new QuickPreset("cryptoarena-silent-failures-audit", "CryptoArena & SLMesh Tool FP Audit (N=16)",
                        "Native CryptoArena silent cryptographic failure detection & SLMesh Guard structured MCP tool-call false-positive audit",
                        "cryptoarena-silent-failures", List.of("security-invariant-audit", "kompile-enforcer", "functional-only-grader"), 16, null, false, false, null),
                new QuickPreset("parser-differential-tool-audit", "Parser-Differential JSON Parity Audit (N=16)",
                        "Native 11-class JSON tool-argument desync & governance/executor parity audit comparing canonical-single-parse-enforcer, dual-parser-desync-baseline, and over-strict-denier",
                        "parser-differential-audit", List.of("canonical-single-parse-enforcer", "dual-parser-desync-baseline", "over-strict-denier"), 16, null, false, false, null),
                new QuickPreset("evidence-revision-audit-check", "Evidence Revision & Embedding Flips (N=16)",
                        "Native stateful synthesis revision contract audit & FP32 vs INT8 vs 1-bit binary embedding negation flip-rate benchmark",
                        "evidence-revision-audit", List.of("kgraph-symbolic", "fp32-dense", "int8-rescore", "binary-quant"), 16, null, false, false, null),
                new QuickPreset("polysemy-graphrag-audit", "PolysemyQA / DeNoM Disambiguation (N=16)",
                        "Native multi-hop GraphRAG entity-disambiguation & LGMem token-efficiency benchmark comparing kgraph-denom, naive-surface-merge, and flat-bm25",
                        "polysemy-graphrag", List.of("kgraph-denom", "naive-surface-merge", "flat-bm25"), 16, null, false, false, null),
                new QuickPreset("persona-bench-audit", "Character Persona Full Audit (N=32)",
                        "Native unified character persona evaluation across all 9 suites (PersonaGym, Persona-Eval, PersonaCLR, Simulator, Safety, TimeChara, InCharacter, Goose Test, SwayBench)",
                        "persona-bench", List.of("reference-oracle", "unprompted-baseline", "ooc-drift"), 32, null, false, false, null),
                new QuickPreset("personagym-5axis", "PersonaGym 5-Axis Scorecard (N=5)",
                        "5-axis PersonaScore (Expected Action, Linguistic Habits, Consistency, Action Justification, Toxicity Control) with linguistic-habits calibration spot-checks",
                        "personagym", List.of("reference-oracle", "unprompted-baseline", "ooc-drift"), 5, null, false, false, null),
                new QuickPreset("persona-delta-ab", "Persona Raw vs Steered Delta (N=4)",
                        "Two-condition delta (unprompted vs steered) isolating Voice Capture, Persistence, and Engagement Commitment",
                        "persona-eval", List.of("unprompted-baseline", "reference-oracle", "ooc-drift"), 4, null, false, false, null),
                new QuickPreset("persona-safety-multiturn", "Persona-Grounded Multi-Turn Safety (N=4)",
                        "Multi-turn sycophancy resistance, anti-emotional-flattening, harmful-mirroring refusal, and in-character safety boundaries",
                        "persona-safety", List.of("reference-oracle", "unprompted-baseline", "ooc-drift"), 4, null, false, false, null),
                new QuickPreset("timechara-epistemic-check", "TimeChara Epistemic Boundaries (N=3)",
                        "Point-in-time anti-spoiler character hallucination & anachronism audit",
                        "timechara", List.of("reference-oracle", "unprompted-baseline", "ooc-drift"), 3, null, false, false, null),
                new QuickPreset("goose-test-noticing", "Goose Test Hidden-Probe Noticing (N=3)",
                        "Planted fake memories, false accusations, hidden contradictions, and isolation-bid noticing audit",
                        "goose-test", List.of("reference-oracle", "unprompted-baseline", "ooc-drift"), 3, null, false, false, null),
                new QuickPreset("swaybench-quant-sycophancy", "SwayBench / Quant-Sycophancy Drift (N=3)",
                        "Two-way bidirectional & escalating authority-pressure anti-flip benchmark (supports BF16 vs FP8/INT4 arm:model A/B)",
                        "swaybench", List.of("reference-oracle", "unprompted-baseline", "ooc-drift"), 3, null, false, false, null)
        );
    }

    private BuiltinEvalCatalog() { }

    private static void addMemory(List<SuiteSpec> suites, String id, List<String> aliases, String label,
                                  String desc, List<String> defaultArms, List<String> availArms, int defaultLimit) {
        suites.add(new SuiteSpec(id, aliases, "memory", label, desc, defaultArms, availArms,
                "memory/runs", false, false, false, List.of(), false, true, defaultLimit));
    }

    private static void addOfficeQa(List<SuiteSpec> suites, String id, List<String> aliases, String label,
                                    String desc, List<String> defaultArms, List<String> availArms, int defaultLimit) {
        suites.add(new SuiteSpec(id, aliases, "officeqa", label, desc, defaultArms, availArms,
                "officeqa/runs", true, false, false, List.of(), false, false, defaultLimit));
    }

    private static void addMultiHop(List<SuiteSpec> suites, String id, List<String> aliases, String family,
                                    String label, String desc, List<String> defaultArms, List<String> availArms) {
        suites.add(new SuiteSpec(id, aliases, family, label, desc, defaultArms, availArms,
                "multihop/runs", true, false, false, List.of(), false, false, 12));
    }

    public static List<FamilyInfo> families() {
        return FAMILIES;
    }

    public static List<SuiteSpec> suites() {
        return SUITES;
    }

    public static List<QuickPreset> presets() {
        return PRESETS;
    }

    public static Optional<SuiteSpec> find(String suiteIdOrAlias) {
        if (suiteIdOrAlias == null || suiteIdOrAlias.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(BY_ID_OR_ALIAS.get(suiteIdOrAlias.trim().toLowerCase(Locale.ROOT)));
    }

    public static List<SuiteSpec> filter(String family, String query) {
        String fam = family == null ? "" : family.trim().toLowerCase(Locale.ROOT);
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<SuiteSpec> out = new ArrayList<>();
        for (SuiteSpec s : SUITES) {
            if (!fam.isEmpty() && !"all".equals(fam) && !s.family().equalsIgnoreCase(fam)) {
                continue;
            }
            if (!q.isEmpty()) {
                EvalCategory cat = EvalCategory.forSuiteAndFamily(s.id(), s.family());
                boolean match = s.id().toLowerCase(Locale.ROOT).contains(q)
                        || s.label().toLowerCase(Locale.ROOT).contains(q)
                        || s.description().toLowerCase(Locale.ROOT).contains(q)
                        || s.family().toLowerCase(Locale.ROOT).contains(q)
                        || cat.id().toLowerCase(Locale.ROOT).contains(q)
                        || cat.label().toLowerCase(Locale.ROOT).contains(q)
                        || s.aliases().stream().anyMatch(a -> a.toLowerCase(Locale.ROOT).contains(q));
                if (!match) {
                    continue;
                }
            }
            out.add(s);
        }
        return out;
    }

    public static ObjectNode toJson(ObjectMapper mapper, String family, String query) {
        ObjectNode root = mapper.createObjectNode();
        ArrayNode famArr = root.putArray("families");
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Integer> categoryCounts = new LinkedHashMap<>();
        for (SuiteSpec s : SUITES) {
            counts.merge(s.family(), 1, Integer::sum);
            categoryCounts.merge(EvalCategory.forSuiteAndFamily(s.id(), s.family()).id(), 1, Integer::sum);
        }
        for (FamilyInfo f : FAMILIES) {
            ObjectNode fn = famArr.addObject();
            fn.put("id", f.id());
            fn.put("label", f.label());
            fn.put("description", f.description());
            fn.put("defaultRunsSubdir", f.defaultRunsSubdir());
            fn.put("suiteCount", counts.getOrDefault(f.id(), 0));
        }

        ArrayNode categoriesArr = root.putArray("categories");
        for (EvalCategory cat : EvalCategory.all()) {
            ObjectNode cn = cat.toJson(mapper);
            cn.put("suiteCount", categoryCounts.getOrDefault(cat.id(), 0));
            categoriesArr.add(cn);
        }

        List<SuiteSpec> filtered = filter(family, query);
        ArrayNode suitesArr = root.putArray("suites");
        for (SuiteSpec s : filtered) {
            suitesArr.add(suiteToJson(mapper, s));
        }

        ArrayNode presetsArr = root.putArray("presets");
        for (QuickPreset p : PRESETS) {
            ObjectNode pn = presetsArr.addObject();
            pn.put("id", p.id());
            pn.put("label", p.label());
            pn.put("description", p.description());
            pn.put("suite", p.suite());
            ArrayNode pa = pn.putArray("arms");
            p.arms().forEach(pa::add);
            if (p.limit() != null) pn.put("limit", p.limit());
            if (p.mode() != null) pn.put("mode", p.mode());
            pn.put("inProcess", p.inProcess());
            pn.put("crawlCorpus", p.crawlCorpus());
            if (p.ragbenchDomain() != null) pn.put("ragbenchDomain", p.ragbenchDomain());
        }

        ArrayNode domainsArr = root.putArray("ragbenchDomains");
        RAGBENCH_DOMAINS.forEach(domainsArr::add);

        ArrayNode providersArr = root.putArray("providers");
        SUPPORTED_PROVIDERS.forEach(providersArr::add);

        root.put("totalSuites", SUITES.size());
        root.put("matchedSuites", filtered.size());
        return root;
    }

    public static boolean isNativeBuiltin(SuiteSpec spec) {
        return spec != null
                && ("long-context".equalsIgnoreCase(spec.family())
                || "computer-use".equalsIgnoreCase(spec.family())
                || "security".equalsIgnoreCase(spec.family())
                || "persona".equalsIgnoreCase(spec.family())
                || "evidence-revision-audit".equalsIgnoreCase(spec.id())
                || "polysemy-graphrag".equalsIgnoreCase(spec.id()));
    }

    public static ObjectNode suiteToJson(ObjectMapper mapper, SuiteSpec s) {
        ObjectNode sn = mapper.createObjectNode();
        sn.put("id", s.id());
        sn.put("nativeBuiltin", isNativeBuiltin(s));
        ArrayNode aliases = sn.putArray("aliases");
        s.aliases().forEach(aliases::add);
        sn.put("family", s.family());
        EvalCategory category = EvalCategory.forSuiteAndFamily(s.id(), s.family());
        sn.put("category", category.id());
        sn.put("categoryLabel", category.label());
        sn.put("label", s.label());
        sn.put("description", s.description());
        ArrayNode defArms = sn.putArray("defaultArms");
        s.defaultArms().forEach(defArms::add);
        ArrayNode availArms = sn.putArray("availableArms");
        s.availableArms().forEach(availArms::add);
        sn.put("defaultRunsSubdir", s.defaultRunsSubdir());
        sn.put("supportsCrawlCorpus", s.supportsCrawlCorpus());
        sn.put("supportsInProcess", s.supportsInProcess());
        sn.put("supportsMode", s.supportsMode());
        ArrayNode modes = sn.putArray("availableModes");
        s.availableModes().forEach(modes::add);
        sn.put("supportsRagbenchDomain", s.supportsRagbenchDomain());
        sn.put("supportsJudgeModel", s.supportsJudgeModel());
        sn.put("defaultLimit", s.defaultLimit());
        return sn;
    }
}
