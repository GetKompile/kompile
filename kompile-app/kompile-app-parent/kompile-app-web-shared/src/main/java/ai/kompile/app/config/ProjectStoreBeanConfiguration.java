/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.config;

import ai.kompile.project.KompileProjectStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Registers the local {@link KompileProjectStore} bean for apps mounting {@code kompile-app-web-shared}. */
@Configuration(proxyBeanMethods = false)
public class ProjectStoreBeanConfiguration {

    @Bean
    public KompileProjectStore kompileProjectStore() {
        return new KompileProjectStore();
    }
}
