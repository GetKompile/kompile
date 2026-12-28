/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.interop;

import ai.kompile.cli.common.routing.CompanionModuleDetector;
import ai.kompile.cli.common.routing.WebHarnessLauncher;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Canonical descriptor for every Kompile web application surface participating in
 * cross-application discovery, on-demand launching, and deep-linking.
 */
public enum KompileAppId {

    CHAT_HARNESS(
            "chat-harness",
            "Web Harness",
            "Chat",
            "chat_bubble_outline",
            0,
            "kompile",
            "kompile-chat-harness.jar",
            List.of("chat", "harness", "web-harness", "kompile-chat-harness", "kompile-app-chat", "kompile-app-chat-harness"),
            Map.of(
                    "home", "/#/chat",
                    "chat", "/#/chat",
                    "settings", "/#/settings",
                    "sources", "/#/sources"
            ),
            "kompile install chat-harness",
            "kompile chat --web"
    ),

    CONTEXTUAL_INTELLIGENCE(
            CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_MODULE,
            "Contextual Intelligence",
            "Graphs",
            "hub",
            CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_DEFAULT_PORT,
            "kompile-contextual-intelligence",
            CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_JAR,
            List.of("ci", "graphs", "knowledge-graph", "kompile-contextual-intelligence", "kompile-app-contextual-intelligence"),
            Map.of(
                    "home", "/#/kgraph",
                    "kgraph", "/#/kgraph",
                    "fact-sheets", "/#/fact-sheets",
                    "ask", "/#/ask",
                    "ontology", "/#/ontology"
            ),
            "kompile install contextual-intelligence",
            "kompile web --app contextual-intelligence"
    ),

    CODING_TOOLS(
            CompanionModuleDetector.CODING_TOOLS_MODULE,
            "Coding Tools",
            "Code",
            "difference",
            CompanionModuleDetector.CODING_TOOLS_DEFAULT_PORT,
            "kompile-coding-tools",
            CompanionModuleDetector.CODING_TOOLS_JAR,
            List.of("code", "diff-index", "kompile-coding-tools", "kompile-app-coding-tools"),
            Map.of(
                    "home", "/#/diffs",
                    "diffs", "/#/diffs",
                    "builds", "/#/builds",
                    "milestones", "/#/milestones",
                    "scripts", "/#/scripts"
            ),
            "kompile install coding-tools",
            "kompile web --app coding-tools"
    ),

    KOURIER(
            CompanionModuleDetector.KOURIER_MODULE,
            "Kourier",
            "Kourier",
            "inbox",
            CompanionModuleDetector.KOURIER_DEFAULT_PORT,
            "kompile-kourier",
            CompanionModuleDetector.KOURIER_JAR,
            List.of("inbox", "schedule", "calendar", "schedule-inbox", "kompile-kourier", "kompile-app-kourier"),
            Map.of(
                    "home", "/#/inbox",
                    "inbox", "/#/inbox",
                    "calendar", "/#/calendar",
                    "schedules", "/#/schedules"
            ),
            "kompile install kourier",
            "kompile web --app kourier"
    ),

    CRAWL_MANAGER(
            CompanionModuleDetector.CRAWL_MANAGER_MODULE,
            "Crawl Manager",
            "Crawl",
            "travel_explore",
            CompanionModuleDetector.CRAWL_MANAGER_DEFAULT_PORT,
            "kompile-crawl-manager",
            CompanionModuleDetector.CRAWL_MANAGER_JAR,
            List.of("crawl", "kompile-crawl-manager", "kompile-app-crawl-manager"),
            Map.of(
                    "home", "/#/sources",
                    "sources", "/#/sources"
            ),
            "kompile install crawl-manager",
            "kompile web --app crawl-manager"
    ),

    MODEL_STAGING(
            "model-staging",
            "Model Staging",
            "Models",
            "model_training",
            8090,
            "kompile-model-staging",
            "kompile-model-staging.jar",
            List.of("staging", "models", "kompile-model-staging"),
            Map.of(
                    "home", "/dashboard",
                    "dashboard", "/dashboard",
                    "catalog", "/catalog",
                    "download", "/download",
                    "staging", "/staging",
                    "registry", "/registry",
                    "connections", "/connections",
                    "experiments", "/experiments",
                    "config", "/config"
            ),
            "kompile install model-staging",
            "kompile-model-staging"
    );

    private final String id;
    private final String displayName;
    private final String shortLabel;
    private final String icon;
    private final int defaultPort;
    private final String binName;
    private final String jarName;
    private final List<String> aliases;
    private final Map<String, String> deepLinkTemplates;
    private final String installCommand;
    private final String launchCommand;

    KompileAppId(
            String id,
            String displayName,
            String shortLabel,
            String icon,
            int defaultPort,
            String binName,
            String jarName,
            List<String> aliases,
            Map<String, String> deepLinkTemplates,
            String installCommand,
            String launchCommand) {
        this.id = id;
        this.displayName = displayName;
        this.shortLabel = shortLabel;
        this.icon = icon;
        this.defaultPort = defaultPort;
        this.binName = binName;
        this.jarName = jarName;
        this.aliases = aliases;
        this.deepLinkTemplates = deepLinkTemplates;
        this.installCommand = installCommand;
        this.launchCommand = launchCommand;
    }

    public String id() {
        return id;
    }

    public String displayName() {
        return displayName;
    }

    public String shortLabel() {
        return shortLabel;
    }

    public String icon() {
        return icon;
    }

    public int defaultPort() {
        return defaultPort;
    }

    public String binName() {
        return binName;
    }

    public String jarName() {
        return jarName;
    }

    public String installCommand() {
        return installCommand;
    }

    public String launchCommand() {
        return launchCommand;
    }

    /**
     * Resolves an application identifier, alias, or Spring {@code spring.application.name}
     * to its canonical {@link KompileAppId}, or {@code null} if unknown.
     */
    public static KompileAppId fromString(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        for (KompileAppId app : values()) {
            if (app.id.equals(norm) || app.name().toLowerCase(Locale.ROOT).equals(norm)) {
                return app;
            }
            for (String alias : app.aliases) {
                if (alias.equals(norm)) {
                    return app;
                }
            }
        }
        if (norm.contains("contextual-intelligence")) {
            return CONTEXTUAL_INTELLIGENCE;
        }
        if (norm.contains("coding-tools")) {
            return CODING_TOOLS;
        }
        if (norm.contains("kourier")) {
            return KOURIER;
        }
        if (norm.contains("crawl-manager")) {
            return CRAWL_MANAGER;
        }
        if (norm.contains("chat-harness") || norm.contains("app-chat")) {
            return CHAT_HARNESS;
        }
        if (norm.contains("model-staging")) {
            return MODEL_STAGING;
        }
        return null;
    }

    /**
     * Builds concrete deep-link URLs for this surface given its live base URL, or an empty
     * map when {@code baseUrl} is blank.
     */
    public Map<String, String> resolveDeepLinks(String baseUrl) {
        String normalized = WebHarnessLauncher.normalizeBaseUrl(baseUrl);
        if (normalized == null) {
            return Map.of();
        }
        Map<String, String> links = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : deepLinkTemplates.entrySet()) {
            links.put(entry.getKey(), normalized + entry.getValue());
        }
        return Map.copyOf(links);
    }
}
