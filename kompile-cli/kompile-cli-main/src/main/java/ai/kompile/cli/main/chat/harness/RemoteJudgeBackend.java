/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.harness;

import ai.kompile.cli.main.chat.ChatSessionMetrics;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.ProviderActivityListener;
import ai.kompile.cli.main.usage.UsageCostCommand;

import java.nio.file.Path;
import java.util.UUID;

/**
 * Judge backend that calls a remote LLM provider via HTTP.
 * <p>
 * Wraps {@link DirectLlmClient#streamOneShot(String, String, String)} for
 * providers like Anthropic, OpenAI, Gemini, OpenRouter, etc.
 */
public class RemoteJudgeBackend implements JudgeBackend {

    private final DirectLlmClient client;
    private final String modelOverride;
    private final String providerName;
    private final ChatSessionMetrics metrics;

    /**
     * @param client        the HTTP LLM client (dedicated judge client or main chat fallback)
     * @param modelOverride model to use if overriding the client's default (null = use client default)
     * @param providerName  human-readable provider name for diagnostics
     */
    public RemoteJudgeBackend(DirectLlmClient client, String modelOverride, String providerName) {
        this.client = client;
        this.modelOverride = modelOverride;
        this.providerName = providerName != null ? providerName : "remote";
        if (client != null) {
            String effectiveModel = modelOverride == null || modelOverride.isBlank()
                    ? client.getConfiguredModel() : modelOverride;
            ChatSessionMetrics m = new ChatSessionMetrics("judge-remote-" + UUID.randomUUID());
            m.setAgentName("Judge (remote)");
            m.setProvider(client.getConfiguredProvider());
            m.setModel(effectiveModel);
            m.setUsageSource(client.getChatConfig() != null && client.getChatConfig().isClaudeCliNative()
                    ? "claude-code" : TokenUsageJournal.Detail.SOURCE_KOMPILE);
            Path workDir = client.getWorkingDirectory();
            Path conversations = UsageCostCommand.defaultConversations();
            if (conversations != null) {
                m.enableChildUsageJournal(
                        TokenUsageJournal.judgePathFor(conversations, "remote"),
                        workDir,
                        null,
                        TokenUsageJournal.Detail.QUERY_SOURCE_JUDGE + ":remote",
                        null);
            }
            client.setProviderActivityListener(new ProviderActivityListener() {
                @Override
                public void onToolStart(String callId, String name, String input) { }

                @Override
                public void onToolComplete(String callId, String name, String output, int exitCode, boolean error) { }

                @Override
                public void onCacheWriteTtl(long cacheWrite5m, long cacheWrite1h) {
                    m.recordCacheWriteTtl(cacheWrite5m, cacheWrite1h);
                }

                @Override
                public void onVendorCost(double usd) {
                    m.recordVendorCost(usd);
                }

                @Override
                public void onUsageAccount(String account) {
                    m.setUsageAccount(account);
                }

                @Override
                public void onTokenUsage(long input, long output, long cacheRead, long cacheCreation) {
                    m.recordTokenUsage(input, output, cacheRead, cacheCreation);
                    m.recordJudgeCall();
                }
            });
            this.metrics = m;
        } else {
            this.metrics = null;
        }
    }

    /** Non-secret credential route description for diagnostics. */
    public String authRoute() {
        return client != null && client.getChatConfig() != null
                ? client.getChatConfig().describeAuthRoute() : "none";
    }

    public ChatSessionMetrics metrics() {
        return metrics;
    }

    @Override
    public String generate(String userPrompt, String systemPrompt) throws Exception {
        DirectLlmClient.StreamResult result = client.streamOneShot(
                userPrompt, systemPrompt, modelOverride);
        return result.text;
    }

    @Override
    public String generateJson(
            String userPrompt, String systemPrompt, JsonSchema outputSchema) throws Exception {
        DirectLlmClient.StreamResult result = client.streamOneShotJson(
                userPrompt, systemPrompt, modelOverride,
                outputSchema.name(), outputSchema.schema(), outputSchema.strict());
        return result.text;
    }

    @Override
    public boolean isAvailable() {
        return client != null;
    }

    @Override
    public boolean startsProviderProcess() {
        return client != null && client.startsProviderProcess();
    }

    @Override
    public void close() {
        if (client != null) {
            client.close();
        }
    }

    @Override
    public String describe() {
        return "remote(" + providerName + (modelOverride != null ? "/" + modelOverride : "") + ")";
    }
}
