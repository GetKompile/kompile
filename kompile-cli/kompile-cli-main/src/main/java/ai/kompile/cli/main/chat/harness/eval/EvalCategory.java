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

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Canonical task and evaluation categories used to organize eval suites, track model
 * quality across peers, and schedule tasks by type onto the best available peer and model.
 */
public enum EvalCategory {
    CODING(
            "coding",
            "Coding & Software Engineering",
            "Code generation, refactoring, debugging, test authoring, and code review tasks",
            List.of("code", "code-review", "code_review", "debug", "debugging", "refactor",
                    "implementation", "software-engineering", "swe", "coding-harness"),
            List.of("core")
    ),
    REASONING(
            "reasoning",
            "Reasoning, Planning & Verification",
            "Multi-hop reasoning, symbolic/logic verification, architecture planning, math, and root-cause analysis",
            List.of("reason", "planning", "plan", "architect", "architecture", "math", "logic",
                    "graph", "symbolic", "multihop", "multi-hop", "verification", "incident-response",
                    "incident_response", "hotpotqa", "musique", "2wikimultihop",
                    "security", "mcp-guardrail-safety", "agentdojo", "stepshield", "mcp-poisoning",
                    "execsafe-sanitizer-audit", "execsafe", "d2d", "removal-hijacking", "path-compliance",
                    "rasc-tool-cascade", "rasc", "speculative-cascade", "pre-exec-check", "fh-audit",
                    "cryptoarena-silent-failures", "cryptoarena", "silent-crypto-failures", "slmesh-tool-fp",
                    "parser-differential-audit", "two-parsers", "parser-diff", "json-desync", "tool-arg-parity",
                    "polysemy-graphrag", "polysemyqa", "denom", "entity-disambiguation"),
            List.of("multihop", "core", "security")
    ),
    GROUNDING(
            "grounding",
            "Grounding, QA & Retrieval",
            "Factual QA, hallucination resistance, RAG faithfulness, citation accuracy, research, and reading comprehension",
            List.of("qa", "rag", "ragbench", "halueval", "retrieval", "research", "exploration",
                    "reading", "factcheck", "faithfulness", "hallucination", "squad", "nq", "open-qa"),
            List.of("ragbench", "reading", "core")
    ),
    LONG_CONTEXT(
            "long-context",
            "Long-Context & KV Economics",
            "Long-context recall (RULER/NIAH/MRCR/LongBench v2), KV-cache quantization drift, and SLA goodput economics",
            List.of("long_context", "longcontext", "ruler", "niah", "mrcr", "longbench",
                    "kv-quant", "kv-quant-drift", "long-context-economics", "long-context-quality",
                    "long-context-goodput"),
            List.of("long-context")
    ),
    MEMORY(
            "memory",
            "Long-Term Agent Memory",
            "Conversational recall, episodic timeline memory, and multi-session agent memory retention",
            List.of("long-memory", "long_memory", "agent-memory", "longmemeval", "locomo",
                    "beam", "beam-100k", "beam-1m", "beam-10m"),
            List.of("memory")
    ),
    COMPUTER_USE(
            "computer-use",
            "Computer Use, Vision & GUI",
            "Desktop/browser/mobile GUI grounding, coordinate calibration, visual understanding, and computer-use safety",
            List.of("computer_use", "gui", "gui-grounding", "gui-grounding-mobile", "desktop",
                    "browser", "mobile", "vision", "vlm", "screenspot", "screenspot-pro",
                    "osworld", "osworld-g", "android-control", "computer-use-safety"),
            List.of("computer-use")
    ),
    STRUCTURED_DATA(
            "structured-data",
            "Structured Data, Finance & Legal",
            "Tabular reasoning, spreadsheets, financial filings, contract/legal QA, and structured extraction",
            List.of("structured_data", "structured", "tabular", "officeqa", "financial", "finance",
                    "spreadsheet", "excel", "legal", "contracts", "cuad", "maud", "lexglue",
                    "10-k", "10k", "tatqa", "finqa", "wikitableqa", "indexing"),
            List.of("officeqa", "legal")
    ),
    MULTILINGUAL(
            "multilingual",
            "Multilingual & Cross-Script",
            "Cross-lingual retrieval, translation, and multi-script comprehension",
            List.of("i18n", "translation", "translate", "cross-lingual", "multi-lingual"),
            List.of("multilingual")
    ),
    THROUGHPUT(
            "throughput",
            "Serving Throughput & Low Latency",
            "Latency-sensitive streaming chat, high tok/s serving goodput, fast summarization, and high-concurrency workloads",
            List.of("speed", "latency", "fast", "serving", "tok/s", "tok-s", "goodput", "ttft", "tpot"),
            List.of("throughput")
    ),
    PERSONA(
            "persona",
            "Character Persona & Voice Fidelity",
            "AI character voice fidelity, multi-turn consistency, action alignment, contrastive style intensity, state/faction continuity, epistemic boundaries, psychometrics, noticing, and persona-grounded safety",
            List.of("character", "roleplay", "persona-bench", "personagym", "persona-gym", "persona-eval",
                    "personaclr", "persona-clr", "persona-simulator", "deepeval-persona", "persona-safety",
                    "timechara", "incharacter", "goose-test", "noticing-bench", "swaybench", "quant-sycophancy",
                    "persona-invariance-audit", "cifr-invariance", "stance-bias", "role-framing",
                    "social-sim-identifiability", "classnetbench", "sim-twin-audit", "habitus-sim", "role-equilibrium",
                    "user-sim-clarification-audit", "asking-or-confirming", "menu-exit-sim", "user-sim-calibration",
                    "persona-memory-consent-audit", "auth2state", "memory-consent", "savor-retention",
                    "voice-fidelity", "npc", "ooc", "sycophancy"),
            List.of("persona")
    ),
    GENERAL(
            "general",
            "General Purpose",
            "General assistant tasks and uncategorized evaluation benchmarks",
            List.of("default", "other", "misc", "chat", "assistant"),
            List.of()
    );

    private static final Map<String, EvalCategory> LOOKUP;

    static {
        Map<String, EvalCategory> map = new LinkedHashMap<>();
        for (EvalCategory cat : values()) {
            map.put(cat.id, cat);
            map.put(cat.name().toLowerCase(Locale.ROOT), cat);
            for (String alias : cat.aliases) {
                map.put(alias.toLowerCase(Locale.ROOT), cat);
            }
        }
        LOOKUP = Collections.unmodifiableMap(map);
    }

    private final String id;
    private final String label;
    private final String description;
    private final List<String> aliases;
    private final List<String> primaryFamilies;

    EvalCategory(String id, String label, String description, List<String> aliases, List<String> primaryFamilies) {
        this.id = id;
        this.label = label;
        this.description = description;
        this.aliases = List.copyOf(aliases);
        this.primaryFamilies = List.copyOf(primaryFamilies);
    }

    public String id() {
        return id;
    }

    public String label() {
        return label;
    }

    public String description() {
        return description;
    }

    public List<String> aliases() {
        return aliases;
    }

    public List<String> primaryFamilies() {
        return primaryFamilies;
    }

    public static List<EvalCategory> all() {
        return Arrays.asList(values());
    }

    /** Exact lookup by canonical ID, enum name, or registered alias. */
    public static Optional<EvalCategory> fromIdOrAlias(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String norm = normalizeToken(raw);
        EvalCategory exact = LOOKUP.get(norm);
        if (exact != null) {
            return Optional.of(exact);
        }
        String dashed = norm.replace('_', '-').replace(' ', '-');
        return Optional.ofNullable(LOOKUP.get(dashed));
    }

    /**
     * Resolves an arbitrary category ID, task type, suite ID, or family name to a canonical
     * {@link EvalCategory}, falling back to {@link #GENERAL} when unrecognized.
     */
    public static EvalCategory resolve(String raw) {
        if (raw == null || raw.isBlank()) {
            return GENERAL;
        }
        Optional<EvalCategory> direct = fromIdOrAlias(raw);
        if (direct.isPresent()) {
            return direct.get();
        }
        Optional<BuiltinEvalCatalog.SuiteSpec> suite = BuiltinEvalCatalog.find(raw);
        if (suite.isPresent()) {
            return forSuiteAndFamily(suite.get().id(), suite.get().family());
        }
        String lower = normalizeToken(raw);
        if (lower.contains("code") || lower.contains("refactor") || lower.contains("debug")
                || lower.contains("compile") || lower.contains("test-fix") || lower.contains("swe")) {
            return CODING;
        }
        if (lower.contains("gui") || lower.contains("screen") || lower.contains("desktop")
                || lower.contains("browser") || lower.contains("mobile") || lower.contains("vision")
                || lower.contains("computer-use") || lower.contains("computer_use")) {
            return COMPUTER_USE;
        }
        if (lower.contains("long-context") || lower.contains("long_context") || lower.contains("ruler")
                || lower.contains("mrcr") || lower.contains("longbench") || lower.contains("kv-quant")) {
            return LONG_CONTEXT;
        }
        if (lower.contains("memory") || lower.contains("locomo") || lower.contains("beam-")) {
            return MEMORY;
        }
        if (lower.contains("throughput") || lower.contains("tok/s") || lower.contains("latency")
                || lower.contains("goodput") || lower.contains("serving")) {
            return THROUGHPUT;
        }
        if (lower.contains("office") || lower.contains("table") || lower.contains("finqa")
                || lower.contains("tatqa") || lower.contains("legal") || lower.contains("contract")
                || lower.contains("cuad") || lower.contains("10-k") || lower.contains("spreadsheet")) {
            return STRUCTURED_DATA;
        }
        if (lower.contains("multi-lingual") || lower.contains("multilingual") || lower.contains("translat")) {
            return MULTILINGUAL;
        }
        if (lower.contains("reason") || lower.contains("multihop") || lower.contains("multi-hop")
                || lower.contains("plan") || lower.contains("math") || lower.contains("graph")
                || lower.contains("symbolic") || lower.contains("verif")) {
            return REASONING;
        }
        if (lower.contains("persona") || lower.contains("roleplay") || lower.contains("character")
                || lower.contains("sycophancy") || lower.contains("voice-fidelity")
                || lower.contains("timechara") || lower.contains("incharacter")
                || lower.contains("goose-test") || lower.contains("swaybench")) {
            return PERSONA;
        }
        if (lower.contains("rag") || lower.contains("halu") || lower.contains("retriev")
                || lower.contains("ground") || lower.contains("qa") || lower.contains("research")
                || lower.contains("reading")) {
            return GROUNDING;
        }
        return GENERAL;
    }

    /** Maps a built-in suite ID and family onto its canonical {@link EvalCategory}. */
    public static EvalCategory forSuiteAndFamily(String suiteId, String family) {
        String s = suiteId == null ? "" : normalizeToken(suiteId);
        String f = family == null ? "" : normalizeToken(family);

        if ("coding".equals(s) || s.startsWith("coding-")) {
            return CODING;
        }
        if ("graph".equals(s) || s.startsWith("graph-")) {
            return REASONING;
        }
        if ("qa".equals(s) || "halueval".equals(s) || "retrieval".equals(s)
                || s.startsWith("halueval") || s.startsWith("retrieval")) {
            return GROUNDING;
        }

        return switch (f) {
            case "throughput" -> THROUGHPUT;
            case "persona" -> PERSONA;
            case "long-context" -> LONG_CONTEXT;
            case "computer-use" -> COMPUTER_USE;
            case "memory" -> MEMORY;
            case "officeqa", "legal" -> STRUCTURED_DATA;
            case "multihop", "security" -> REASONING;
            case "ragbench", "reading" -> GROUNDING;
            case "multilingual" -> MULTILINGUAL;
            default -> {
                Optional<EvalCategory> bySuite = fromIdOrAlias(s);
                yield bySuite.orElseGet(() -> s.isEmpty() ? GENERAL : resolve(s));
            }
        };
    }

    public ObjectNode toJson(ObjectMapper mapper) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", id);
        node.put("label", label);
        node.put("description", description);
        ArrayNode aliasArr = node.putArray("aliases");
        aliases.forEach(aliasArr::add);
        ArrayNode famArr = node.putArray("families");
        primaryFamilies.forEach(famArr::add);
        return node;
    }

    private static String normalizeToken(String raw) {
        return raw.trim().toLowerCase(Locale.ROOT);
    }
}
