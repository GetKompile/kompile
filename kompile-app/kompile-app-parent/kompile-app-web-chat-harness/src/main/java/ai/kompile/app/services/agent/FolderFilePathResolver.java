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

import java.util.List;

/**
 * Optional SPI resolving file paths for a server-managed chat folder.
 *
 * <p>Full {@code kompile-app-chat} binds this to {@code FolderService}; the slim
 * {@code kompile-app-chat-harness} omits JPA/Hibernate folder storage and falls
 * back to an empty list.</p>
 */
@FunctionalInterface
public interface FolderFilePathResolver {
    List<String> getFolderFilePaths(String folderId);
}
