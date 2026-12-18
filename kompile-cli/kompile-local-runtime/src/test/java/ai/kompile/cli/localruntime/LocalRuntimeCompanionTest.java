/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.localruntime;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.SemanticMemoryEngine;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolRegistryFactory;
import ai.kompile.cli.main.codeindex.CodeGraphLearningProvider;
import ai.kompile.cli.main.extensions.InstalledCliExtensions;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that combining {@code kompile-cli-harness} + {@code kompile-local-runtime}
 * restores the full local runtime passively (no native/ML initialization triggered).
 */
class LocalRuntimeCompanionTest {

    private final ObjectMapper mapper = JsonUtils.newStandardMapper();

    @Test
    void harnessPlusLocalRuntimeCompanionRestoresAllLocalToolsAndCapabilities(@TempDir Path tempDir) throws Exception {
        assertTrue(InstalledCliExtensions.isLocalRuntimePresent());
        assertTrue(SemanticMemoryEngine.isDenseRuntimeInstalled());
        assertTrue(CodeGraphLearningProvider.load().isPresent());

        PermissionService perms = new PermissionService();
        perms.setAutoApproveAll(true);
        ToolRegistry registry = ToolRegistryFactory.create(
                mapper, null, new AgentRegistry(), perms, null,
                null, null, null, null, tempDir, null);

        assertNotNull(registry.get("rag_search"));
        assertNotNull(registry.get("knowledge_search"));
        assertNotNull(registry.get("knowledge_status"));
        assertNotNull(registry.get("crawl_source"));
        assertNotNull(registry.get("graph_embeddings"));
        assertNotNull(registry.get("pipeline"));
        assertNotNull(registry.get("model_runtime"));

        ClassLoader cl = LocalRuntimeCompanionTest.class.getClassLoader();
        assertNotNull(cl.getResource("ai/kompile/app/subprocess/ServingSubprocessMain.class"),
                "kompile-local-runtime must carry ServingSubprocessMain on the harness classpath");
        assertNotNull(cl.getResource("ai/kompile/app/subprocess/StagedConvertMain.class"),
                "kompile-local-runtime must carry StagedConvertMain on the harness classpath");
        assertNotNull(cl.getResource("ai/kompile/app/subprocess/ModelWorkflowSubprocessMain.class"),
                "kompile-local-runtime must carry ModelWorkflowSubprocessMain on the harness classpath");
        assertNotNull(cl.getResource("ai/kompile/pipeline/serving/subprocess/PipelineServingSubprocessMain.class"),
                "kompile-local-runtime must carry PipelineServingSubprocessMain on the harness classpath");
        assertNotNull(cl.getResource("META-INF/services/org.nd4j.linalg.factory.Nd4jBackend"),
                "kompile-local-runtime must carry an Nd4jBackend service registration");

        // Regression guard: combining cli-harness + local-runtime must expose at most ONE
        // root logback.xml. A second logback.xml causes Logback to print a status banner to
        // System.out before main() runs, corrupting JSON-on-stdout CLI calls.
        java.util.List<java.net.URL> logbackConfigs = java.util.Collections.list(cl.getResources("logback.xml"));
        assertTrue(logbackConfigs.size() <= 1,
                "Duplicate logback.xml on harness + local-runtime classpath pollutes stdout: " + logbackConfigs);
    }
}
