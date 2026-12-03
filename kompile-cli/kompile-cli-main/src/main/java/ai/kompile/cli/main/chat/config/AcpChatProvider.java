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
package ai.kompile.cli.main.chat.config;

/**
 * Direct-chat provider descriptor for connecting Kompile CLI chat to any external
 * Agent Client Protocol (ACP) v1 coding agent over stdio JSON-RPC.
 */
public final class AcpChatProvider extends StaticChatProvider {

    public static final String ID = "acp";

    public AcpChatProvider() {
        super(ID, "ACP Agent", null, null);
    }

    @Override
    public boolean supportsApiKey() {
        return false;
    }

    @Override
    public boolean modelDiscoveryRequiresBaseUrl() {
        return false;
    }
}
