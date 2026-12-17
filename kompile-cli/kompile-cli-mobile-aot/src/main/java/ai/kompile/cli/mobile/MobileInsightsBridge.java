/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.mobile;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.insights.DiskInsights;
import ai.kompile.cli.insights.InsightReport;
import ai.kompile.cli.insights.Insights;
import ai.kompile.cli.insights.InsightsConfig;
import ai.kompile.cli.insights.InsightsQuery;
import ai.kompile.cli.insights.JudgeInsights;
import ai.kompile.cli.insights.MessageInsights;
import ai.kompile.cli.insights.MilestoneInsights;
import ai.kompile.cli.insights.TestMilestoneReader;
import ai.kompile.cli.insights.ToolUsageInsights;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.VendorUsageService;
import ai.kompile.cli.main.chat.enforcer.JudgementLog;
import ai.kompile.cli.main.chat.exec.WebCommandResolver;
import ai.kompile.cli.main.chat.exec.WebTaskReports;
import ai.kompile.cli.main.chat.tools.CostTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java mobile bridge for Web Harness Dashboard, Insights, Cost, Vendor Quota ({@code /usage}),
 * and per-session token/cost metrics.
 *
 * <p>Registers only mobile-AOT-safe {@code kompile-cli-insights} sources (zero desktop graph/crawl
 * engine dependency).</p>
 */
final class MobileInsightsBridge {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private final Path kompileHome;
    private final Path workDir;

    MobileInsightsBridge(Path kompileHome, Path workDir) {
        this.kompileHome = kompileHome;
        this.workDir = workDir;
    }

    ObjectNode queryInsights(JsonNode params, ToolContext context) {
        String topic = params.path("topic").asText(Insights.OVERVIEW).trim().toLowerCase(Locale.ROOT);
        String question = params.path("question").asText("").trim();
        String sessionId = params.path("sessionId").asText("").trim();
        int days = Math.max(1, Math.min(params.path("days").asInt(7), 365));
        if (question.isEmpty()) {
            question = "last " + days + " days";
        }
        try {
            InsightsConfig cfg = InsightsConfig.load(kompileHome.resolve("insights-config.json"));
            Insights engine = new Insights()
                    .register(new JudgeInsights(JudgementLog.sessionsRoot(), cfg))
                    .register(new ToolUsageInsights(ToolUsageInsights.defaultToolCallsDir(), cfg))
                    .register(new MilestoneInsights(
                            TestMilestoneReader.storeDir(workDir),
                            TestMilestoneReader.storeDir(kompileHome.getParent() != null ? kompileHome.getParent() : kompileHome),
                            cfg))
                    .register(new DiskInsights(kompileHome, null, workDir, cfg))
                    .register(new MessageInsights(kompileHome.resolve("coordination"), cfg));

            List<String> sessionIds = sessionId.isEmpty() ? List.of() : List.of(sessionId);
            String effectiveTopic = (topic.isEmpty() || Insights.OVERVIEW.equals(topic)) ? Insights.OVERVIEW : topic;
            InsightsQuery query = InsightsQuery.parse(
                    effectiveTopic, question, sessionIds, Instant.now(), ZoneId.systemDefault(), days);
            InsightReport report = engine.answer(query);

            ObjectNode out = ok();
            out.put("topic", report.getTopic() != null ? report.getTopic() : effectiveTopic);
            out.put("headline", report.getHeadline() != null ? report.getHeadline() : "");
            out.put("rendered", report.getText() != null ? report.getText() : "");
            out.set("topics", MAPPER.valueToTree(engine.topics()));
            if (report.getChart() != null) {
                out.set("chart", report.getChart());
            }
            if (report.getUsage() != null) {
                out.set("usage", report.getUsage());
            }
            return out;
        } catch (Exception e) {
            return errorNode("Insights query failed: " + e.getMessage());
        }
    }

    ObjectNode getInsightsConfig() {
        Path file = kompileHome.resolve("insights-config.json");
        InsightsConfig cfg = InsightsConfig.load(file);
        ObjectNode out = ok();
        out.set("config", MAPPER.valueToTree(cfg));
        return out;
    }

    ObjectNode saveInsightsConfig(JsonNode params) throws IOException {
        Path file = kompileHome.resolve("insights-config.json");
        InsightsConfig current = InsightsConfig.load(file);
        ObjectNode merged = MAPPER.valueToTree(current);
        JsonNode patch = params.has("config") && params.get("config").isObject() ? params.get("config") : params;
        if (patch.isObject()) {
            var fields = patch.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> e = fields.next();
                if (!"ok".equals(e.getKey())) {
                    merged.set(e.getKey(), e.getValue().deepCopy());
                }
            }
        }
        InsightsConfig updated = MAPPER.treeToValue(merged, InsightsConfig.class);
        updated.save(file);
        ObjectNode out = ok();
        out.set("config", MAPPER.valueToTree(updated));
        return out;
    }

    ObjectNode getCostReport(JsonNode params, ToolContext context) {
        try {
            CostTool tool = new CostTool(MAPPER);
            ObjectNode toolParams = MAPPER.createObjectNode();
            String period = params.path("period").asText("7d").trim();
            if (!period.isEmpty()) toolParams.put("period", period);
            String groupBy = params.path("groupBy").asText("").trim();
            if (!groupBy.isEmpty()) toolParams.put("group_by", groupBy);
            String sessionId = params.path("sessionId").asText("").trim();
            if (!sessionId.isEmpty()) toolParams.put("session_id", sessionId);
            ToolResult res = tool.execute(toolParams, context);
            ObjectNode out = ok();
            out.put("period", period);
            out.put("rendered", res.getOutput() != null ? res.getOutput() : "");
            out.put("isError", res.isError());
            return out;
        } catch (Exception e) {
            return errorNode("Cost report failed: " + e.getMessage());
        }
    }

    ObjectNode getUsageQuota(ChatConfig cfg) {
        ObjectNode out = ok();
        try {
            VendorUsageService.Report report = new VendorUsageService().fetch(cfg);
            out.put("provider", cfg.getProvider() != null ? cfg.getProvider() : "");
            if (report != null) {
                out.put("status", report.status() != null ? report.status().name() : "");
                out.put("text", report.text() != null ? report.text() : "");
                if (report.reading() != null) {
                    out.set("reading", MAPPER.valueToTree(report.reading()));
                }
            } else {
                out.put("note", "No live vendor quota snapshot available for current provider.");
            }
        } catch (Exception e) {
            out.put("note", "Vendor quota unavailable: " + e.getMessage());
        }
        return out;
    }

    ObjectNode getDashboard(JsonNode params, ToolContext context) {
        String topic = params.path("topic").asText("summary").trim().toLowerCase(Locale.ROOT);
        String sessionId = params.path("sessionId").asText("default").trim();
        if ("tasks".equals(topic) || "todos".equals(topic)) {
            WebCommandResolver.Resolution res = WebTaskReports.todos("todos", "", sessionId, workDir, context);
            return MobileSettingsBridge.fromResolution(res);
        }
        if ("tokens".equals(topic) || "cost".equals(topic)) {
            return getCostReport(params, context);
        }
        if ("timeline".equals(topic)) {
            WebCommandResolver.Resolution res = WebTaskReports.timeline("/timeline", params.path("arguments").asText(""), sessionId, workDir, context);
            return MobileSettingsBridge.fromResolution(res);
        }
        ObjectNode queryParams = MAPPER.createObjectNode();
        String insightTopic = switch (topic) {
            case "", "summary", "overview" -> Insights.OVERVIEW;
            case "tests", "milestones" -> "milestones";
            default -> topic;
        };
        queryParams.put("topic", insightTopic);
        queryParams.put("sessionId", sessionId);
        queryParams.put("days", params.path("days").asInt(7));
        ObjectNode res = queryInsights(queryParams, context);
        res.put("command", "/dashboard" + (topic.isEmpty() || "summary".equals(topic) ? "" : "-" + topic));
        return res;
    }

    ObjectNode getSessionMetrics(JsonNode params) {
        String sessionId = params.path("sessionId").asText("").trim();
        ObjectNode out = ok();
        TokenUsageJournal.Scan scan = TokenUsageJournal.read(kompileHome.resolve("conversations"), null, null, null);
        long totalPrompt = 0;
        long totalCompletion = 0;
        long totalCached = 0;
        double totalCost = 0.0;
        int turns = 0;
        ArrayNode recent = out.putArray("entries");
        if (scan != null && scan.entries() != null) {
            for (TokenUsageJournal.Entry e : scan.entries()) {
                if (!sessionId.isEmpty() && !sessionId.equals(e.sessionId())) {
                    continue;
                }
                totalPrompt += e.input();
                totalCompletion += e.output();
                totalCached += e.cacheRead();
                Double cost = e.costUsd();
                if (cost != null) {
                    totalCost += cost;
                }
                turns++;
                if (recent.size() < 100) {
                    ObjectNode item = recent.addObject();
                    item.put("sessionId", e.sessionId() != null ? e.sessionId() : "");
                    item.put("provider", e.provider() != null ? e.provider() : "");
                    item.put("model", e.model() != null ? e.model() : "");
                    item.put("inputTokens", e.input());
                    item.put("outputTokens", e.output());
                    item.put("cacheReadTokens", e.cacheRead());
                    item.put("estimatedCostUsd", cost != null ? cost : 0.0);
                    if (e.at() != null) item.put("timestamp", e.at().toString());
                }
            }
        }
        out.put("sessionId", sessionId);
        out.put("turns", turns);
        out.put("inputTokens", totalPrompt);
        out.put("outputTokens", totalCompletion);
        out.put("cacheReadTokens", totalCached);
        out.put("totalTokens", totalPrompt + totalCompletion);
        out.put("estimatedCostUsd", totalCost);
        return out;
    }

    private static ObjectNode ok() {
        return MAPPER.createObjectNode().put("ok", true);
    }

    private static ObjectNode errorNode(String msg) {
        return MAPPER.createObjectNode().put("ok", false).put("error", msg == null ? "Unknown error" : msg);
    }
}
