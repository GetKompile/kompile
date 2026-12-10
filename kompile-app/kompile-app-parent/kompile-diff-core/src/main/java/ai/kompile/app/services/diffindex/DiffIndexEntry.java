/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.app.services.diffindex;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

@Data
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class DiffIndexEntry {
    private String id;
    private String agent;
    private String source;
    private String sessionId;
    private String sessionFingerprint;
    private String sourceCallId;
    private String transcriptId;
    private String projectDirectory;
    private String filePath;
    private String toolName;
    private String diffType;
    private String oldString;
    private String newString;
    private String unifiedDiff;
    private String timestamp;
    private long linesAdded;
    private long linesRemoved;
    /** Model that produced the change, when the producer knows it (drafts record it; transcripts may not). */
    private String model;
    /** Version-controlled draft this entry belongs to (diffType draft, draft-apply, draft-revert). */
    private String draftId;
    /** Draft-store commit that records this entry: a draft revision, an apply or a revert. */
    private String commitId;
    /** Human-readable title of the conversation/session that produced this change, when known. */
    private String conversationTitle;

    @JsonIgnore
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private transient long cachedEpochMillis;

    @JsonIgnore
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private transient volatile byte epochMillisState;

    public DiffIndexEntry(String id, String agent, String source, String sessionId,
                          String sessionFingerprint, String sourceCallId, String transcriptId,
                          String projectDirectory, String filePath, String toolName, String diffType,
                          String oldString, String newString, String unifiedDiff, String timestamp,
                          long linesAdded, long linesRemoved, String model, String draftId, String commitId) {
        this(id, agent, source, sessionId, sessionFingerprint, sourceCallId, transcriptId,
                projectDirectory, filePath, toolName, diffType, oldString, newString, unifiedDiff,
                timestamp, linesAdded, linesRemoved, model, draftId, commitId, null);
    }

    @Builder
    public DiffIndexEntry(String id, String agent, String source, String sessionId,
                          String sessionFingerprint, String sourceCallId, String transcriptId,
                          String projectDirectory, String filePath, String toolName, String diffType,
                          String oldString, String newString, String unifiedDiff, String timestamp,
                          long linesAdded, long linesRemoved, String model, String draftId, String commitId,
                          String conversationTitle) {
        this.id = id;
        this.agent = agent;
        this.source = source;
        this.sessionId = sessionId;
        this.sessionFingerprint = sessionFingerprint;
        this.sourceCallId = sourceCallId;
        this.transcriptId = transcriptId;
        this.projectDirectory = projectDirectory;
        this.filePath = filePath;
        this.toolName = toolName;
        this.diffType = diffType;
        this.oldString = oldString;
        this.newString = newString;
        this.unifiedDiff = unifiedDiff;
        this.timestamp = timestamp;
        this.linesAdded = linesAdded;
        this.linesRemoved = linesRemoved;
        this.model = model;
        this.draftId = draftId;
        this.commitId = commitId;
        this.conversationTitle = conversationTitle;
    }

    public void setTimestamp(String timestamp) {
        this.timestamp = timestamp;
        this.epochMillisState = 0;
    }

    /**
     * Returns the parsed epoch-millisecond timestamp, cached lazily after the first parse.
     * Avoids reparsing ISO timestamps millions of times when sorting or filtering large indexes.
     */
    @JsonIgnore
    public Long cachedEpochMillis() {
        byte state = this.epochMillisState;
        if (state == 1) {
            return this.cachedEpochMillis;
        }
        if (state == -1) {
            return null;
        }
        Long parsed = parseEpochMillis(this.timestamp);
        if (parsed == null) {
            this.epochMillisState = -1;
            return null;
        }
        this.cachedEpochMillis = parsed;
        this.epochMillisState = 1;
        return parsed;
    }

    /**
     * Tolerant timestamp -> epoch-millis parse. Handles ISO instants ({@code ...Z}),
     * offset date-times, local date-times (e.g. an HTML {@code datetime-local} value
     * like {@code 2026-06-20T13:14}), and bare dates.
     */
    public static Long parseEpochMillis(String ts) {
        if (ts == null || ts.isBlank()) {
            return null;
        }
        String s = ts.trim();
        try {
            return Instant.parse(s).toEpochMilli();
        } catch (Exception ignore) {
            // fall through to other ISO variants
        }
        try {
            return OffsetDateTime.parse(s).toInstant().toEpochMilli();
        } catch (Exception ignore) {
            // fall through
        }
        try {
            return LocalDateTime.parse(s).toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (Exception ignore) {
            // fall through
        }
        try {
            return LocalDate.parse(s).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (Exception ignore) {
            return null;
        }
    }
}
