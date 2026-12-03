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
package ai.kompile.cli.common.agent.acp;

import java.util.List;

/**
 * Session-level ACP {@code session/update} notifications beyond the core turn events in
 * {@link AcpEvent} (plans, modes, config options, slash commands, session info, context usage,
 * and replayed user messages during {@code session/load}).
 */
public sealed interface AcpSessionUpdate {

    record PlanUpdated(List<AcpProtocol.PlanEntry> entries) implements AcpSessionUpdate {
        public PlanUpdated {
            entries = entries == null ? List.of() : List.copyOf(entries);
        }
    }

    record CurrentModeChanged(String modeId) implements AcpSessionUpdate {}

    record ConfigOptionsUpdated(List<AcpProtocol.ConfigOption> configOptions) implements AcpSessionUpdate {
        public ConfigOptionsUpdated {
            configOptions = configOptions == null ? List.of() : List.copyOf(configOptions);
        }
    }

    record AvailableCommandsUpdated(List<AcpProtocol.AvailableCommand> commands) implements AcpSessionUpdate {
        public AvailableCommandsUpdated {
            commands = commands == null ? List.of() : List.copyOf(commands);
        }
    }

    record SessionInfoUpdated(String title, String updatedAt) implements AcpSessionUpdate {}

    record UsageUpdated(long usedTokens, long contextSizeTokens, Double costAmount, String costCurrency)
            implements AcpSessionUpdate {}

    record UserMessageChunk(String text) implements AcpSessionUpdate {}
}
