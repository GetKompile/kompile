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

package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.permission.PermissionService;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Configuration for an agent (primary or subagent).
 *
 * Primary agents (user-facing):
 *   - coder: Full tool access for development work
 *   - planner: Read-only, edit tools denied, bash set to ask
 *
 * Subagents (invoked by primary agents via TaskTool):
 *   - general: Full tool access for multi-step delegation
 *   - explorer: Read-only, restricted to grep/glob/list/bash/webfetch
 */
public class AgentConfig {
    private final String name;
    private final String displayName;
    private final String description;
    private final String systemPrompt;
    private final Set<String> enabledTools;
    private final Map<String, PermissionService.PermissionLevel> permissionOverrides;
    private final boolean isSubagent;
    private final boolean canSpawnSubagents;
    private final String modelHint; // e.g. "fast", "default", "powerful" - guides model selection
    private final List<String> allowedModels; // models this agent is allowed to use (empty = all)
    private final String modelOverride; // explicit model override for this agent (null = use default)
    private final String thinkingOverride; // explicit provider-native thinking/effort override
    private final String providerOverride; // explicit Kompile chat provider override (null = configured route)
    private final String authenticationMethodOverride; // request-local auth route, not a credential
    private final String credentialOverride; // stored credential NAME this subagent bills (never a secret)
    private final boolean isCustom; // loaded from .kompile/agents/ file
    private final String roleName; // optional role to apply to this agent
    private final String workflowParticipant; // workflow participant this subagent runs as (null = none)
    /** E1: cumulative billed-equivalent token ceiling for this subagent run (null = harness default). */
    private final Long tokenBudget;
    /** Dollar ceiling on priced spend for this subagent run (null = harness default; 0 = off). */
    private final Double costBudgetUsd;
    /** E1: max request-context size before a forced checkpoint (null = harness default). */
    private final Long contextCeilingTok;
    /** E1: BILLED_EQUIVALENT (default) or RAW usage accounting. */
    private final String budgetComponents;
    /**
     * Tools the dispatcher chose to have loaded from the first request (null = the configured
     * default, {@code /subagent-config preload-tools}). Every other tool stays behind the route's
     * tool loader. See {@link SubagentToolPreload}.
     */
    private final List<String> preloadTools;

    private AgentConfig(Builder builder) {
        this.name = builder.name;
        this.displayName = builder.displayName;
        this.description = builder.description;
        this.systemPrompt = builder.systemPrompt;
        this.enabledTools = builder.enabledTools;
        this.permissionOverrides = builder.permissionOverrides;
        this.isSubagent = builder.isSubagent;
        this.canSpawnSubagents = builder.canSpawnSubagents;
        this.modelHint = builder.modelHint;
        this.allowedModels = builder.allowedModels;
        this.modelOverride = builder.modelOverride;
        this.thinkingOverride = builder.thinkingOverride;
        this.providerOverride = builder.providerOverride;
        this.authenticationMethodOverride = builder.authenticationMethodOverride;
        this.credentialOverride = builder.credentialOverride;
        this.isCustom = builder.isCustom;
        this.roleName = builder.roleName;
        this.workflowParticipant = builder.workflowParticipant;
        this.tokenBudget = builder.tokenBudget;
        this.costBudgetUsd = builder.costBudgetUsd;
        this.contextCeilingTok = builder.contextCeilingTok;
        this.budgetComponents = builder.budgetComponents;
        this.preloadTools = builder.preloadTools;
    }

    public String getName() { return name; }
    public String getDisplayName() { return displayName; }
    public String getDescription() { return description; }
    public String getSystemPrompt() { return systemPrompt; }
    public Set<String> getEnabledTools() { return enabledTools; }
    public Map<String, PermissionService.PermissionLevel> getPermissionOverrides() { return permissionOverrides; }
    public boolean isSubagent() { return isSubagent; }
    public boolean canSpawnSubagents() { return canSpawnSubagents; }
    public String getModelHint() { return modelHint; }
    public List<String> getAllowedModels() { return allowedModels; }
    public String getModelOverride() { return modelOverride; }
    public String getThinkingOverride() { return thinkingOverride; }
    public String getProviderOverride() { return providerOverride; }
    public String getAuthenticationMethodOverride() { return authenticationMethodOverride; }
    public String getCredentialOverride() { return credentialOverride; }
    public boolean isCustom() { return isCustom; }
    public String getRoleName() { return roleName; }
    public String getWorkflowParticipant() { return workflowParticipant; }
    public Long getTokenBudget() { return tokenBudget; }
    public Double getCostBudgetUsd() { return costBudgetUsd; }
    public Long getContextCeilingTok() { return contextCeilingTok; }
    public String getBudgetComponents() { return budgetComponents; }
    public List<String> getPreloadTools() { return preloadTools; }

    /**
     * Check if a specific model is allowed for this agent.
     * If allowedModels is empty, all models are allowed.
     */
    public boolean isModelAllowed(String model) {
        if (allowedModels == null || allowedModels.isEmpty()) return true;
        return allowedModels.contains(model);
    }

    /**
     * Resolve the model to use: explicit override > default config model.
     */
    public String resolveModel(String defaultModel) {
        if (modelOverride != null && !modelOverride.isBlank()) return modelOverride;
        return defaultModel;
    }

    /**
     * Resolve the request's Kompile chat provider: explicit override > configured route.
     * Unlike the model this has no fallback hierarchy — the provider is the credential
     * and wire route, so only a caller-supplied value can change it.
     */
    public String resolveProvider(String configuredProvider) {
        if (providerOverride != null && !providerOverride.isBlank()) return providerOverride.trim();
        return configuredProvider;
    }

    public static Builder builder(String name) {
        return new Builder(name);
    }

    /** Copy a profile for request-scoped overrides without mutating the registry. */
    public Builder toBuilder() {
        return builder(name).displayName(displayName).description(description)
                .systemPrompt(systemPrompt).enabledTools(enabledTools)
                .permissionOverrides(permissionOverrides).isSubagent(isSubagent)
                .canSpawnSubagents(canSpawnSubagents).modelHint(modelHint)
                .allowedModels(allowedModels).modelOverride(modelOverride)
                .thinkingOverride(thinkingOverride).providerOverride(providerOverride)
                .authenticationMethodOverride(authenticationMethodOverride)
                .credentialOverride(credentialOverride)
                .isCustom(isCustom).roleName(roleName)
                .workflowParticipant(workflowParticipant)
                .tokenBudget(tokenBudget).costBudgetUsd(costBudgetUsd).contextCeilingTok(contextCeilingTok)
                .budgetComponents(budgetComponents)
                .preloadTools(preloadTools);
    }

    public static class Builder {
        private final String name;
        private String displayName;
        private String description = "";
        private String systemPrompt = "";
        private Set<String> enabledTools = Set.of("*");
        private Map<String, PermissionService.PermissionLevel> permissionOverrides = Map.of();
        private boolean isSubagent = false;
        private boolean canSpawnSubagents = false;
        private String modelHint = "default";
        private List<String> allowedModels = List.of();
        private String modelOverride = null;
        private String thinkingOverride = null;
        private String providerOverride = null;
        private String authenticationMethodOverride = null;
        private String credentialOverride = null;
        private boolean isCustom = false;
        private String roleName = null;
        private String workflowParticipant = null;
        private Long tokenBudget = null;
        private Double costBudgetUsd = null;
        private Long contextCeilingTok = null;
        private String budgetComponents = null;
        private List<String> preloadTools = null;

        public Builder(String name) {
            this.name = name;
            this.displayName = name;
        }

        public Builder displayName(String displayName) {
            this.displayName = displayName;
            return this;
        }

        public Builder description(String description) {
            this.description = description;
            return this;
        }

        public Builder systemPrompt(String systemPrompt) {
            this.systemPrompt = systemPrompt;
            return this;
        }

        public Builder enabledTools(Set<String> enabledTools) {
            this.enabledTools = enabledTools;
            return this;
        }

        public Builder permissionOverrides(Map<String, PermissionService.PermissionLevel> overrides) {
            this.permissionOverrides = overrides;
            return this;
        }

        public Builder isSubagent(boolean isSubagent) {
            this.isSubagent = isSubagent;
            return this;
        }

        public Builder canSpawnSubagents(boolean canSpawnSubagents) {
            this.canSpawnSubagents = canSpawnSubagents;
            return this;
        }

        public Builder modelHint(String modelHint) {
            this.modelHint = modelHint;
            return this;
        }

        public Builder allowedModels(List<String> allowedModels) {
            this.allowedModels = allowedModels;
            return this;
        }

        public Builder modelOverride(String modelOverride) {
            this.modelOverride = modelOverride;
            return this;
        }

        public Builder thinkingOverride(String thinkingOverride) {
            this.thinkingOverride = thinkingOverride;
            return this;
        }

        public Builder providerOverride(String providerOverride) {
            this.providerOverride = providerOverride;
            return this;
        }

        public Builder authenticationMethodOverride(String method) {
            this.authenticationMethodOverride = method;
            return this;
        }

        public Builder credentialOverride(String credentialName) {
            this.credentialOverride = credentialName == null || credentialName.isBlank() ? null : credentialName.trim();
            return this;
        }

        public Builder isCustom(boolean isCustom) {
            this.isCustom = isCustom;
            return this;
        }

        public Builder roleName(String roleName) {
            this.roleName = roleName;
            return this;
        }

        public Builder workflowParticipant(String workflowParticipant) {
            this.workflowParticipant = workflowParticipant;
            return this;
        }

        /** E1 dispatch fields: null values fall back to the harness config defaults. */
        public Builder tokenBudget(Long tokenBudget) {
            this.tokenBudget = tokenBudget;
            return this;
        }

        /** Dollar ceiling dispatch field: null falls back to the harness default; can only lower it. */
        public Builder costBudgetUsd(Double costBudgetUsd) {
            this.costBudgetUsd = costBudgetUsd;
            return this;
        }

        public Builder contextCeilingTok(Long contextCeilingTok) {
            this.contextCeilingTok = contextCeilingTok;
            return this;
        }

        public Builder budgetComponents(String budgetComponents) {
            this.budgetComponents = budgetComponents;
            return this;
        }

        /** The dispatcher's preload choice; null keeps the configured default. */
        public Builder preloadTools(List<String> preloadTools) {
            this.preloadTools = preloadTools == null ? null : List.copyOf(preloadTools);
            return this;
        }


        public AgentConfig build() {
            return new AgentConfig(this);
        }
    }
}
