/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.diffindex;

import ai.kompile.app.services.difftracker.DiffTrackerService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Async;

/**
 * Registers the Spring-free {@link DiffIndexService} and {@link DiffTrackerService}
 * from {@code kompile-diff-core} as Spring beans for Kompile server apps, preserving
 * {@code init()} lifecycle and {@code @Async reindexAll()}.
 */
@Configuration
public class DiffServicesConfiguration {

    @Bean(initMethod = "init")
    public DiffIndexService diffIndexService() {
        return new AsyncDiffIndexService();
    }

    @Bean(initMethod = "init")
    public DiffTrackerService diffTrackerService() {
        return new DiffTrackerService();
    }

    static class AsyncDiffIndexService extends DiffIndexService {
        @Override
        public void init() {
            initNonBlockingIfCold();
        }

        @Override
        @Async
        public void reindexAll() {
            super.reindexAll();
        }
    }
}
