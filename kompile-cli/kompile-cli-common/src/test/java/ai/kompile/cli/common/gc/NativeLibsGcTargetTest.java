/*
 *   Copyright 2026 Kompile Inc.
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

import ai.kompile.utils.NativeLibraryResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NativeLibsGcTargetTest {

    @TempDir
    Path home;

    @Test
    void dryRunReportsReclaimableBytesAndRealRunPrunesStaleCachesWhileProtectingLockedAndNewest() throws Exception {
        Path platformDir = Files.createDirectories(home.resolve("native-libs/linux-x86_64"));
        Path sideLoaded = Files.writeString(platformDir.resolve("libcustom.so"), "x".repeat(256));

        Path oldestDead = Files.createDirectories(platformDir.resolve("classpath-aaaa"));
        Files.writeString(oldestDead.resolve("libnd4j.so"), "a".repeat(1024));
        setMtime(oldestDead, 1_000_000L);

        Path lockedOld = Files.createDirectories(platformDir.resolve("classpath-bbbb"));
        Files.writeString(lockedOld.resolve("libnd4j.so"), "b".repeat(2048));
        setMtime(lockedOld, 2_000_000L);

        Path middleDead = Files.createDirectories(platformDir.resolve("classpath-cccc"));
        Files.writeString(middleDead.resolve("libnd4j.so"), "c".repeat(4096));
        setMtime(middleDead, 3_000_000L);

        Path newest = Files.createDirectories(platformDir.resolve("classpath-dddd"));
        Files.writeString(newest.resolve("libnd4j.so"), "d".repeat(8192));
        setMtime(newest, 4_000_000L);

        Path lockFile = lockedOld.resolve(NativeLibraryResolver.IN_USE_LOCK_FILE);
        try (FileChannel ch = FileChannel.open(
                lockFile, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
             FileLock ignored = ch.lock(0L, Long.MAX_VALUE, true)) {
            Files.setLastModifiedTime(lockFile, FileTime.fromMillis(2_000_000L));
            Files.setLastModifiedTime(lockedOld, FileTime.fromMillis(2_000_000L));

            GcOptions opts = GcOptions.builder().kompileHome(home).nativeLibsKeep(1).build();
            NativeLibsGcTarget target = new NativeLibsGcTarget();

            GcResult dry = target.run(opts, true);
            assertTrue(dry.failures().isEmpty());
            assertEquals(256L + 1024L + 2048L + 4096L + 8192L, dry.scannedBytes());
            // Keeps newest (dddd) AND lockedOld (bbbb); reclaims oldestDead (1024) + middleDead (4096).
            assertEquals(1024L + 4096L, dry.reclaimedBytes());
            assertEquals(2, dry.items());
            assertTrue(Files.exists(oldestDead));
            assertTrue(Files.exists(middleDead));

            GcResult real = target.run(opts, false);
            assertTrue(real.failures().isEmpty(), real.failures().toString());
            assertEquals(1024L + 4096L, real.reclaimedBytes());
            assertEquals(2, real.items());

            assertFalse(Files.exists(oldestDead));
            assertFalse(Files.exists(middleDead));
            assertTrue(Files.exists(lockedOld));
            assertTrue(Files.exists(newest));
            assertTrue(Files.exists(sideLoaded));
        }
    }

    @Test
    void keepZeroDisablesPruningWhileStillReportingScannedSize() throws Exception {
        Path platformDir = Files.createDirectories(home.resolve("native-libs/linux-x86_64"));
        Path oldCache = Files.createDirectories(platformDir.resolve("classpath-old"));
        Files.writeString(oldCache.resolve("libnd4j.so"), "a".repeat(512));
        Path newCache = Files.createDirectories(platformDir.resolve("classpath-new"));
        Files.writeString(newCache.resolve("libnd4j.so"), "b".repeat(512));

        GcOptions opts = GcOptions.builder().kompileHome(home).nativeLibsKeep(0).build();
        GcResult result = new NativeLibsGcTarget().run(opts, false);

        assertEquals(1024L, result.scannedBytes());
        assertEquals(0L, result.reclaimedBytes());
        assertEquals(0, result.items());
        assertTrue(Files.exists(oldCache));
        assertTrue(Files.exists(newCache));
    }

    private static void setMtime(Path dir, long millis) throws Exception {
        FileTime ft = FileTime.fromMillis(millis);
        try (var stream = Files.walk(dir)) {
            for (Path p : stream.toList()) {
                Files.setLastModifiedTime(p, ft);
            }
        }
    }
}
