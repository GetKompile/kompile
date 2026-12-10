/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.coding;

import ai.kompile.app.services.diffindex.DiffIndexService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;

/**
 * Provides a standalone {@link DiffIndexService} bean when {@code kompile-app-diff} is not on
 * the classpath (e.g. inside the slim {@code kompile-app-coding-tools} companion app), while
 * yielding to {@code DiffServicesConfiguration} inside the full {@code kompile-app-main} server.
 */
@Configuration
public class CodingToolsWebAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(DiffIndexService.class)
    public DiffIndexService codingToolsDiffIndexService() {
        String prop = System.getProperty("kompile.diff.index.dir");
        DiffIndexService service = (prop != null && !prop.isBlank())
                ? new DiffIndexService(Path.of(prop.trim()))
                : new DiffIndexService();
        service.init();
        return service;
    }
}
