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

package ai.kompile.cli.common.chat.sources;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Adapter for reading chat/transcript data from a single external agent CLI.
 * Implementations are discovered via {@link java.util.ServiceLoader}; the unified
 * identifier string (e.g. {@code claude-code}, {@code cursor}) is used everywhere
 * the source needs to be named in APIs, logs, and storage metadata.
 */
public interface ChatSourceAdapter {

    String id();

    String displayName();

    SourceInfo discover();

    List<ChatSessionSummary> list() throws IOException;

    default List<ChatSessionSummary> list(int limit) throws IOException {
        List<ChatSessionSummary> sessions = list();
        if (limit < 0 || sessions.size() <= limit) {
            return sessions;
        }
        return sessions.subList(0, limit);
    }

    /**
     * List sessions relevant to a working directory. Implementations with a native
     * project index should override this so callers do not enumerate every project
     * and discard unrelated sessions afterwards.
     *
     * <p>The default deliberately returns the unfiltered list; callers still apply
     * their normal path check, preserving adapters that cannot filter efficiently.</p>
     */
    default List<ChatSessionSummary> list(Path workingDirectory) throws IOException {
        return list();
    }

    /**
     * Whether {@link #list(Path)} already applies the provider's native local scope.
     *
     * <p>Most adapters still rely on the caller's exact-directory safety filter. Providers
     * such as OpenCode define "local" as the containing VCS project, so their filtered
     * result must remain authoritative even when individual sessions were started in a
     * nested directory.</p>
     */
    default boolean isWorkingDirectoryScopeAuthoritative() {
        return false;
    }

    List<ChatTurn> readTurns(String sessionId) throws IOException;

    default Optional<Path> resolveWorkingDirectory(String sessionId) throws IOException {
        return Optional.empty();
    }

    default String resolveTitle(String sessionId) throws IOException {
        return sessionId;
    }

    /** Cheap version token + last-modified timestamp for polling a live transcript without reparsing it. */
    record SessionFingerprint(String token, long lastModifiedMillis) { }

    /**
     * Lightweight O(1) change fingerprint for a single session (typically file mtime + byte size).
     * Returns empty when an adapter does not have a fast stat path.
     */
    default Optional<SessionFingerprint> sessionFingerprint(String sessionId) throws IOException {
        return Optional.empty();
    }
}
