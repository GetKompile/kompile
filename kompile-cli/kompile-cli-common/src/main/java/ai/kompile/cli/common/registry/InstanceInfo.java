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

package ai.kompile.cli.common.registry;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * Describes a running Kompile application instance.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class InstanceInfo {
    private String name;
    private String type;  // "app", "chat", "chat-harness", "staging", "agent"
    private int port;
    private long pid;
    private String jarPath;
    private String projectDir;
    private Instant startedAt;
    /** Canonical path of the Kompile home directory this instance is operating against. */
    private String kompileHome;
    /** Persistent UUID of the Kompile home directory (from {@code <home>/peer/home-id}). */
    private String homeId;
    /** Transport scheme ({@code "http"} or {@code "https"}); null defaults to {@code "http"}. */
    private String scheme;

    public InstanceInfo(String name, String type, int port, long pid, String jarPath,
                        String projectDir, Instant startedAt) {
        this(name, type, port, pid, jarPath, projectDir, startedAt, null, null, null);
    }

    public InstanceInfo(String name, String type, int port, long pid, String jarPath,
                        String projectDir, Instant startedAt, String kompileHome, String homeId) {
        this(name, type, port, pid, jarPath, projectDir, startedAt, kompileHome, homeId, null);
    }

    public String getUrl() {
        String effectiveScheme = "https".equalsIgnoreCase(scheme) ? "https" : "http";
        return effectiveScheme + "://localhost:" + port;
    }

    @Override
    public String toString() {
        return String.format("%s [%s] port=%d pid=%d", name, type, port, pid);
    }
}
