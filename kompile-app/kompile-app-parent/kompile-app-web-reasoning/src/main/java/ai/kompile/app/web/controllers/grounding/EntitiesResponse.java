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
 * Paginated, searchable catalog of distinct entities/constants appearing across KB facts
 * ({@code GET /api/kb-grounding/entities}).
 */
public record EntitiesResponse(
        List<EntityEntry> entities,
        int total,
        int offset,
        int limit,
        boolean hasMore
) {
    /**
     * One entity/constant discovered in KB atoms.
     *
     * @param name        canonical argument token as stored in KB atoms
     * @param displayName humanized title resolved from the graph when available
     * @param factCount   number of KB facts referencing this entity
     * @param predicates  distinct predicates/relations referencing this entity (top slice)
     */
    public record EntityEntry(
            String name,
            String displayName,
            int factCount,
            List<String> predicates
    ) {}
}
