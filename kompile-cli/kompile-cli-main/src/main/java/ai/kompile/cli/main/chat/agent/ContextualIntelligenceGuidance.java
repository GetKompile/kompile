/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.cli.main.chat.agent;

import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Dynamic prompt / MCP initialize guidance for Contextual Intelligence (knowledge-graph, logic,
 * reasoning, ontology, and question-answering tools).
 *
 * <p>Pure string helper with zero ML or Spring dependencies so slim harness sessions remain
 * completely agnostic: when logic/graph tools are absent from the active tool catalog this emits
 * nothing; when they are present (via Contextual Intelligence at {@code :8083}, a connected
 * server, or {@code local-runtime}) it informs the agent so it proactively grounds domain
 * answers in the logic and knowledge graph.</p>
 */
public final class ContextualIntelligenceGuidance {

    private static final List<String> HIGHLIGHTED_TOOLS = List.of(
            "graph_search",
            "ask_graph_verify",
            "ask_graph_query",
            "ask_graph_explain",
            "graph_reason",
            "graph_psl",
            "ask_graph_mebn",
            "knowledge_graph",
            "graph_extraction"
    );

    private ContextualIntelligenceGuidance() {
    }

    /**
     * Build a concise guidance block when logic/graph tools are registered in {@code activeToolIds},
     * or an empty string when no logic/graph tools are active in this session.
     */
    public static String forActiveTools(Collection<String> activeToolIds, String contextualIntelligenceUrl) {
        if (activeToolIds == null || activeToolIds.isEmpty()) {
            return "";
        }
        List<String> present = HIGHLIGHTED_TOOLS.stream()
                .filter(activeToolIds::contains)
                .collect(Collectors.toList());
        if (present.isEmpty()) {
            return "";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Contextual Intelligence & Logic Tools: knowledge-graph, logic, and question-answering ")
                .append("tools are active in this session (")
                .append(String.join(", ", present))
                .append("). When answering questions about domain facts, relationships, policies, ")
                .append("ontologies, or entailment, query and verify against these tools rather than guessing ")
                .append("(activate `graph_query` / `graph_analysis` / `graph_write` via `activate_tools` if progressive tool loading is on).");
        if (contextualIntelligenceUrl != null && !contextualIntelligenceUrl.isBlank()) {
            sb.append(" Dedicated Contextual Intelligence UI: ").append(contextualIntelligenceUrl).append(".");
        }
        return sb.toString();
    }
}
