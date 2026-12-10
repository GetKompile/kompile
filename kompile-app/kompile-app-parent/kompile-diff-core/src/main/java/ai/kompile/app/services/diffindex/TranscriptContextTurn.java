/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.diffindex;

import java.util.List;

/**
 * One turn inside a windowed conversation transcript slice anchored to a diff/change.
 */
public record TranscriptContextTurn(
        int index,
        String role,
        String content,
        String timestamp,
        boolean anchor,
        boolean precedingPrompt,
        boolean truncated,
        List<String> relatedEntryIds,
        List<String> touchedFiles
) {
}
