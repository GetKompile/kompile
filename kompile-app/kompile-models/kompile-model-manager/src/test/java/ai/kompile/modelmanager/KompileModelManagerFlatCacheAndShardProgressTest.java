/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.modelmanager;

import ai.kompile.cli.common.models.Dl4jFlatCacheSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KompileModelManagerFlatCacheAndShardProgressTest {

    private static final String SHA = "0893e1606ff3d5f97a441f405d5fc541a6bdf404";

    @Test
    void discoversAndMaterializesCompleteFlatSafetensorsBundleWithZeroCopySymlinks(@TempDir Path tmp) throws Exception {
        Path dl4jCache = tmp.resolve("dl4j-llm-models");
        Files.createDirectories(dl4jCache);
        String prefix = "nvidia-Qwen3.6-27B-NVFP4-" + SHA + "-";

        Files.writeString(dl4jCache.resolve(prefix + "config.json"), "{\"model_type\":\"qwen3\"}", StandardCharsets.UTF_8);
        Files.writeString(dl4jCache.resolve(prefix + "tokenizer.json"), "{\"version\":\"1.0\"}", StandardCharsets.UTF_8);
        Files.writeString(dl4jCache.resolve(prefix + "tokenizer.json.download.lock"), "", StandardCharsets.UTF_8);
        Files.writeString(dl4jCache.resolve(prefix + "model.safetensors.index.json"),
                "{\"weight_map\":{\"a\":\"model-00001-of-00002.safetensors\",\"b\":\"model-00002-of-00002.safetensors\"}}",
                StandardCharsets.UTF_8);
        Files.write(dl4jCache.resolve(prefix + "model-00001-of-00002.safetensors"), new byte[128]);
        Files.write(dl4jCache.resolve(prefix + "model-00002-of-00002.safetensors"), new byte[256]);

        List<Dl4jFlatCacheSupport.FlatBundle> bundles = Dl4jFlatCacheSupport.discoverFlatBundles(dl4jCache);
        assertEquals(1, bundles.size());
        Dl4jFlatCacheSupport.FlatBundle bundle = bundles.get(0);
        assertEquals("nvidia/Qwen3.6-27B-NVFP4", bundle.repoId());
        assertFalse(bundle.filesByOriginalName().containsKey("tokenizer.json.download.lock"));
        assertTrue(bundle.totalBytes() >= 384L);

        Path kompileCache = tmp.resolve("kompile-cache");
        String prevProp = System.getProperty(Dl4jFlatCacheSupport.CACHE_DIR_PROP);
        System.setProperty(Dl4jFlatCacheSupport.CACHE_DIR_PROP, dl4jCache.toString());
        try {
            KompileModelManager manager = new KompileModelManager(kompileCache);
            assertTrue(manager.isPipelineModelCached("nvidia/Qwen3.6-27B-NVFP4"));
            Path pipelineDir = manager.getPipelineModelDirectory("nvidia/Qwen3.6-27B-NVFP4");
            assertTrue(Files.isSymbolicLink(pipelineDir.resolve("model-00001-of-00002.safetensors")));
            assertTrue(Files.isRegularFile(pipelineDir.resolve("model-00001-of-00002.safetensors")));
            assertTrue(Files.isRegularFile(pipelineDir.resolve("config.json")));
            assertTrue(Files.isRegularFile(pipelineDir.resolve("tokenizer.json")));
            assertFalse(Files.exists(pipelineDir.resolve("tokenizer.json.download.lock")));
        } finally {
            if (prevProp == null) {
                System.clearProperty(Dl4jFlatCacheSupport.CACHE_DIR_PROP);
            } else {
                System.setProperty(Dl4jFlatCacheSupport.CACHE_DIR_PROP, prevProp);
            }
        }
    }

    @Test
    void rejectsIncompleteFlatShardedBundleAndMatchesHyphenatedOrg(@TempDir Path tmp) throws Exception {
        Path dl4jCache = tmp.resolve("dl4j-llm-models");
        Files.createDirectories(dl4jCache);

        // Incomplete sharded bundle (missing shard 2 of 2) must NOT be discovered.
        String incomplete = "org-BrokenModel-" + SHA + "-";
        Files.writeString(dl4jCache.resolve(incomplete + "config.json"), "{}", StandardCharsets.UTF_8);
        Files.writeString(dl4jCache.resolve(incomplete + "model.safetensors.index.json"),
                "{\"weight_map\":{\"a\":\"model-00001-of-00002.safetensors\",\"b\":\"model-00002-of-00002.safetensors\"}}",
                StandardCharsets.UTF_8);
        Files.write(dl4jCache.resolve(incomplete + "model-00001-of-00002.safetensors"), new byte[64]);

        assertNull(Dl4jFlatCacheSupport.findFlatBundle("org/BrokenModel", dl4jCache));

        // Complete bundle with hyphenated organization name must match exact repoId.
        String hyphenated = "meta-models-Muse-Glimmer-1.5-30B-" + SHA + "-";
        Files.writeString(dl4jCache.resolve(hyphenated + "config.json"), "{}", StandardCharsets.UTF_8);
        Files.write(dl4jCache.resolve(hyphenated + "model.safetensors"), new byte[512]);
        assertNotNull(Dl4jFlatCacheSupport.findFlatBundle("meta-models/Muse-Glimmer-1.5-30B", dl4jCache));
    }

    @Test
    void concurrentShardProgressAggregatorIsMonotonicAcrossInterleavedShards() {
        List<KompileModelManager.DownloadProgress> events = Collections.synchronizedList(new ArrayList<>());
        KompileModelManager.ConcurrentShardProgressAggregator agg =
                new KompileModelManager.ConcurrentShardProgressAggregator(
                        1_000L, 1_000L + 300_000L, events::add);

        Consumer<KompileModelManager.DownloadProgress> s1 = agg.forShard("model-00001-of-00003.safetensors");
        Consumer<KompileModelManager.DownloadProgress> s2 = agg.forShard("model-00002-of-00003.safetensors");
        Consumer<KompileModelManager.DownloadProgress> s3 = agg.forShard("model-00003-of-00003.safetensors");

        // Interleave shard updates where shard 2 and shard 3 have smaller per-file progress than shard 1.
        s1.accept(new KompileModelManager.DownloadProgress(
                "downloading", "model-00001-of-00003.safetensors", 142_000L, 150_000L, 142_000L, 301_000L, 1, 3, "Downloading"));
        s2.accept(new KompileModelManager.DownloadProgress(
                "downloading", "model-00002-of-00003.safetensors", 16_000L, 100_000L, 16_000L, 301_000L, 2, 3, "Downloading"));
        s3.accept(new KompileModelManager.DownloadProgress(
                "downloading", "model-00003-of-00003.safetensors", 80_000L, 50_000L, 80_000L, 301_000L, 3, 3, "Downloading"));
        s2.accept(new KompileModelManager.DownloadProgress(
                "downloading", "model-00002-of-00003.safetensors", 60_000L, 100_000L, 60_000L, 301_000L, 2, 3, "Downloading"));

        assertEquals(4, events.size());
        assertEquals(1_000L + 142_000L, events.get(0).bytesDownloaded());
        assertEquals(1_000L + 142_000L + 16_000L, events.get(1).bytesDownloaded());
        assertEquals(1_000L + 142_000L + 16_000L + 80_000L, events.get(2).bytesDownloaded());
        assertEquals(1_000L + 142_000L + 60_000L + 80_000L, events.get(3).bytesDownloaded());
        for (int i = 1; i < events.size(); i++) {
            assertTrue(events.get(i).bytesDownloaded() >= events.get(i - 1).bytesDownloaded(),
                    "Aggregate bytesDownloaded must never regress");
        }
    }
}
