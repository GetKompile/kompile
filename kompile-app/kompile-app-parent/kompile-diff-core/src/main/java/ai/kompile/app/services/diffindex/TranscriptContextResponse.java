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
 * Windowed conversation transcript surrounding the turn where a diff/change occurred,
 * supporting progressive browsing earlier and later in the transcript.
 */
public record TranscriptContextResponse(
        boolean available,
        String unavailableReason,
        String sessionId,
        String transcriptId,
        String conversationTitle,
        String source,
        String anchorEntryId,
        String anchorFilePath,
        String anchorTimestamp,
        int totalTurns,
        int windowStart,
        int windowEnd,
        int anchorTurnIndex,
        int precedingPromptIndex,
        String anchorReason,
        boolean hasEarlier,
        boolean hasLater,
        List<TranscriptContextTurn> turns
) {

    public static TranscriptContextResponse unavailable(String sessionId,
                                                        String transcriptId,
                                                        String conversationTitle,
                                                        String source,
                                                        String anchorEntryId,
                                                        String anchorFilePath,
                                                        String anchorTimestamp,
                                                        String reason) {
        return new TranscriptContextResponse(
                false,
                reason,
                sessionId,
                transcriptId,
                conversationTitle,
                source,
                anchorEntryId,
                anchorFilePath,
                anchorTimestamp,
                0,
                0,
                -1,
                -1,
                -1,
                null,
                false,
                false,
                List.of());
    }
}
