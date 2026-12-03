/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.agent;

import ai.kompile.chat.history.service.FolderService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * Bridges full-app {@link FolderService} into the slim {@link FolderFilePathResolver} SPI.
 */
@Configuration
public class FolderFilePathResolverConfiguration {

    @Bean
    public FolderFilePathResolver folderFilePathResolver(ObjectProvider<FolderService> folderServices) {
        return folderId -> {
            FolderService service = folderServices.getIfAvailable();
            return service == null ? List.of() : service.getFolderFilePaths(folderId);
        };
    }
}
