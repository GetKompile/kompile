/*
 *   Copyright 2025 Kompile Inc.
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package ai.kompile.cli.main.usage;

import picocli.CommandLine;

import java.util.concurrent.Callable;

/**
 * Per-request model usage and cost, from every recorder: Kompile's own chats and subagents,
 * outside agent harnesses that send their OpenTelemetry usage events to Kompile, and
 * harness session logs imported after the fact. All of it lands in the same per-session
 * token journals ({@code ~/.kompile/conversations/<session>.token-usage.jsonl}).
 */
@CommandLine.Command(
        name = "usage",
        description = "Record and report model usage and cost per request, across agent harnesses",
        subcommands = {
                UsageAlarmsCommand.class,
                UsageCostCommand.class,
                UsageImportCommand.class,
                UsagePricesCommand.class,
                UsageTelemetryCommand.class
        },
        mixinStandardHelpOptions = true
)
public class UsageCommand implements Callable<Integer> {

    @Override
    public Integer call() {
        new CommandLine(this).usage(System.out);
        return 0;
    }
}
