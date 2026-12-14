/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.app.subprocess;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.util.Collections;

class ServingSubprocessDiagnosticsTest {

    @Test
    void servingModuleUsesDedicatedLogbackResourceWithoutRootLogbackXml() throws Exception {
        ClassLoader cl = ServingSubprocessMain.class.getClassLoader();
        assertNotNull(cl.getResource("kompile-serving-logback.xml"),
                "Serving subprocess must ship kompile-serving-logback.xml");
        for (URL url : Collections.list(cl.getResources("logback.xml"))) {
            assertTrue(!url.toString().contains("kompile-app-subprocess-serving"),
                    "Serving subprocess must not ship a root logback.xml that collides on companion classpaths: " + url);
        }
    }

    @Test
    void applyServingLogLevelRaisesDl4jAndServingLoggersWithoutHardcoding() {
        String prevProp = System.getProperty("kompile.serving.logLevel");
        LoggerContext ctx = (LoggerContext) LoggerFactory.getILoggerFactory();
        Level prevDl4j = ctx.getLogger("org.eclipse.deeplearning4j").getLevel();
        Level prevLlm = ctx.getLogger("ai.kompile.app.llm").getLevel();
        Level prevSub = ctx.getLogger("ai.kompile.app.subprocess").getLevel();
        try {
            ServingSubprocessMain.applyServingLogLevel("{\"servingLogLevel\":\"info\"}");
            assertEquals("INFO", System.getProperty("kompile.serving.logLevel"));
            assertEquals(Level.INFO, ctx.getLogger("org.eclipse.deeplearning4j").getLevel());
            assertEquals(Level.INFO, ctx.getLogger("ai.kompile.app.llm").getLevel());
            assertEquals(Level.INFO, ctx.getLogger("ai.kompile.app.subprocess").getLevel());

            ServingSubprocessMain.applyServingLogLevel("{\"servingLogLevel\":\"WARN\"}");
            assertEquals("WARN", System.getProperty("kompile.serving.logLevel"));
            assertEquals(Level.WARN, ctx.getLogger("org.eclipse.deeplearning4j").getLevel());
        } finally {
            if (prevProp == null) {
                System.clearProperty("kompile.serving.logLevel");
            } else {
                System.setProperty("kompile.serving.logLevel", prevProp);
            }
            ctx.getLogger("org.eclipse.deeplearning4j").setLevel(prevDl4j);
            ctx.getLogger("ai.kompile.app.llm").setLevel(prevLlm);
            ctx.getLogger("ai.kompile.app.subprocess").setLevel(prevSub);
        }
    }
}
