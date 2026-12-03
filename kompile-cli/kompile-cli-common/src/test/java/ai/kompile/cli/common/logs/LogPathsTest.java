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
package ai.kompile.cli.common.logs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LogPathsTest {

    @TempDir
    Path temp;

    @Test
    void ensureTranscriptDirectoryCreatesNestedTreeAndIncludesCauseOnFailure() throws Exception {
        String previous = System.getProperty("user.home");
        try {
            Path fakeHome = Files.createDirectories(temp.resolve("home-dir"));
            System.setProperty("user.home", fakeHome.toString());

            File dir = LogPaths.ensureTranscriptDirectory("12345678-1234-1234-1234-123456789abc");
            assertTrue(dir.isDirectory());
            assertEquals(fakeHome.resolve(".kompile/logs/transcripts/12345678-1234-1234-1234-123456789abc")
                    .toAbsolutePath().normalize(), dir.toPath().toAbsolutePath().normalize());

            // Calling again when directory already exists must succeed.
            assertEquals(dir, LogPaths.ensureTranscriptDirectory("12345678-1234-1234-1234-123456789abc"));

            // If an ancestor is a regular file, failure must preserve the underlying IOException cause.
            Path blockedHome = Files.createDirectories(temp.resolve("blocked-home"));
            Files.createDirectories(blockedHome.resolve(".kompile"));
            Files.writeString(blockedHome.resolve(".kompile/logs"), "not-a-directory");
            System.setProperty("user.home", blockedHome.toString());

            IOException failure = assertThrows(IOException.class,
                    () -> LogPaths.ensureTranscriptDirectory("12345678-1234-1234-1234-123456789abc"));
            assertTrue(failure.getMessage().contains("Failed to create directory:"), failure.getMessage());
            assertNotNull(failure.getCause(), "underlying OS failure cause should be preserved");
        } finally {
            if (previous == null) System.clearProperty("user.home");
            else System.setProperty("user.home", previous);
        }
    }
}
