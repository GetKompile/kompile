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
 *  limitations under the License.
 */

package ai.kompile.cli.common.gc;

import java.io.IOException;
import java.util.List;

/**
 * Reports the size of a directory under the Kompile home and never deletes from it, in any
 * mode. It exists so a report shows where the space is even for stores gc does not own.
 */
public final class DirectorySizeGcTarget implements GcTarget {

    private final String id;
    private final String relativePath;
    private final String description;

    public DirectorySizeGcTarget(String id, String relativePath, String description) {
        this.id = id;
        this.relativePath = relativePath;
        this.description = description;
    }

    @Override public String id() { return id; }

    @Override public String description() { return description + " (report only)"; }

    @Override public boolean reversible() { return true; }

    @Override public boolean defaultSelected() { return false; }

    @Override public GcResult run(GcOptions options, boolean dryRun) throws IOException {
        long bytes = GcFiles.size(options.getKompileHome().resolve(relativePath));
        return new GcResult(id, dryRun, bytes, 0, 0, List.of("report only: gc never deletes from this store"), List.of());
    }
}
