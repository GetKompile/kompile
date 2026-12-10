/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.web.controllers.grounding;

import java.util.List;

/**
 * Paginated, filterable snapshot of KB facts (observed + inferred) for the Grounding Console
 * fact browser ({@code GET /api/kb-grounding/facts}).
 */
public record FactsResponse(
        List<FactEntry> facts,
        int total,
        int observedCount,
        int inferredCount,
        int offset,
        int limit,
        boolean hasMore
) {
    /**
     * One browsable ground atom in the knowledge base.
     *
     * @param atom        canonical ground atom key (e.g. {@code "isEmployedBy(Alice, Acme)"})
     * @param predicate   relation / predicate name
     * @param args        parsed raw argument tokens
     * @param displayArgs human-readable labels parallel to {@link #args}
     * @param value       truth value in [0, 1]
     * @param confidence  posterior/observation confidence in [0, 1]
     * @param inferred    true when backed by inferred store rather than direct observed fact
     * @param hard        true when observed fact is marked hard
     * @param source      provenance/source identifier (or inference run id)
     */
    public record FactEntry(
            String atom,
            String predicate,
            List<String> args,
            List<String> displayArgs,
            double value,
            double confidence,
            boolean inferred,
            boolean hard,
            String source
    ) {}
}
