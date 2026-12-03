/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.sources;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Uniform abstraction for reading, writing, listing, and searching agent harness components
 * (memories, transcripts, skills, roles, prompts, agents, portable configs, extensions)
 * across heterogeneous backends: TLS peers, blob stores (S3/R2/MinIO, filesystem, kompile-http),
 * local/shared directories, and external CLI harness transcript stores.
 */
public interface HarnessSource extends AutoCloseable {

    record SourceItem(
            String sourceId,
            String sourceType,
            HarnessComponent component,
            String path,
            long size,
            Instant modifiedAt,
            String sha256,
            String scope) { }

    record SourceHit(
            String sourceId,
            String sourceType,
            HarnessComponent component,
            String path,
            String title,
            String snippet,
            int line,
            double score,
            String scope) { }

    record SourceContent(
            String sourceId,
            String sourceType,
            HarnessComponent component,
            String path,
            String content,
            int offset,
            int returnedLines,
            int totalLines,
            boolean truncated) { }

    /** Unique configured source identifier (e.g. {@code team-r2}, {@code gpu-box}, {@code claude-code}). */
    String id();

    /** Backend type: {@code peer}, {@code blob-store}, {@code local-dir}, or {@code external-harness}. */
    String type();

    /** Component families enabled and supported on this source. */
    Set<HarnessComponent> supportedComponents();

    boolean isReadable();

    boolean isWritable();

    /** Lists available items for a component, optionally filtered by relative path prefix. */
    List<SourceItem> list(HarnessComponent component, String prefix) throws IOException;

    /** Searches across one or more components on this source. */
    List<SourceHit> search(String query, Set<HarnessComponent> components, int limit) throws IOException;

    /** Reads paged text lines (1-based {@code offset}, up to {@code limit} lines) from a component item. */
    SourceContent read(HarnessComponent component, String path, int offset, int limit) throws IOException;

    /** Writes a UTF-8 component item to this source (throws {@link UnsupportedOperationException} if read-only). */
    SourceItem write(HarnessComponent component, String path, String content) throws IOException;

    /** Deletes a component item if supported and writable; returns true if removed. */
    default boolean delete(HarnessComponent component, String path) throws IOException {
        throw new UnsupportedOperationException("Source '" + id() + "' (" + type() + ") does not support delete.");
    }

    /** Lightweight zero-secret health & capability report. */
    ObjectNode health();

    @Override
    default void close() throws IOException {
        // Most implementations require no teardown.
    }
}
