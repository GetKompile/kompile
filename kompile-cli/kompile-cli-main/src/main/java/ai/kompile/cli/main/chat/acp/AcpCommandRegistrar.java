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
package ai.kompile.cli.main.chat.acp;

import ai.kompile.cli.plugin.api.CliCommandRegistrar;
import picocli.CommandLine;

/** Registers the top-level {@code kompile acp} subcommand via ServiceLoader. */
public final class AcpCommandRegistrar implements CliCommandRegistrar {
    @Override
    public void registerCommands(CommandLine mainAppCommandLine) {
        if (mainAppCommandLine != null && !mainAppCommandLine.getSubcommands().containsKey("acp")) {
            mainAppCommandLine.addSubcommand("acp", new AcpCommand());
        }
    }
}
