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
package ai.kompile.cli.main;

import java.util.Locale;

/**
 * Release channels for Kompile distribution updates and startup update checks.
 */
public enum UpdateChannel {
    /**
     * Includes prerelease and stable releases (highest compatible version wins).
     * Currently the default channel while Kompile is shipping release candidates.
     */
    PRERELEASE("prerelease", true),

    /**
     * Stable non-prerelease releases only.
     */
    STABLE("stable", false);

    public static final UpdateChannel DEFAULT = PRERELEASE;

    private final String id;
    private final boolean includesPrereleases;

    UpdateChannel(String id, boolean includesPrereleases) {
        this.id = id;
        this.includesPrereleases = includesPrereleases;
    }

    public String id() {
        return id;
    }

    public boolean includesPrereleases() {
        return includesPrereleases;
    }

    public static UpdateChannel parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(
                    "Release channel cannot be blank (supported: prerelease, stable).");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (UpdateChannel channel : values()) {
            if (channel.id.equals(normalized)) {
                return channel;
            }
        }
        throw new IllegalArgumentException(
                "Unsupported release channel '" + raw.trim() + "' (supported: prerelease, stable).");
    }

    public static boolean isPrereleaseVersion(String normalizedVersion) {
        return normalizedVersion != null && normalizedVersion.indexOf('-') >= 0;
    }

    @Override
    public String toString() {
        return id;
    }
}
