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
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.scripts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Manifest of one registered script component. Scripts live under kompile configuration —
 * {@code ~/.kompile/scripts/<name>/} (user scope) or {@code <project>/.kompile/scripts/<name>/}
 * (project scope) — decoupled from any source repository, like skills. Each script directory
 * holds this manifest plus the executable source in {@code script.<ext>}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ScriptConfig(
        String name,
        String description,
        String interpreter,
        Integer timeoutSeconds,
        Boolean cacheResults) {

    /** Default run timeout in seconds when the manifest omits one. */
    public static final int DEFAULT_TIMEOUT_SECONDS = 120;

    /** Four-argument form kept for existing call sites; caching stays unset (off). */
    public ScriptConfig(String name, String description, String interpreter, Integer timeoutSeconds) {
        this(name, description, interpreter, timeoutSeconds, null);
    }

    /**
     * True when the {@code script} tool may answer a repeat run from the verification
     * ledger: same script content, same args, unchanged file inputs, within the TTL.
     * Opt-in because only the script's author knows it is a pure check; a build or a
     * benchmark must declare nothing (or {@code false}) and always really run.
     */
    public boolean cachesResults() {
        return Boolean.TRUE.equals(cacheResults);
    }

    public int effectiveTimeoutSeconds() {
        return timeoutSeconds == null || timeoutSeconds <= 0 ? DEFAULT_TIMEOUT_SECONDS : timeoutSeconds;
    }
}
