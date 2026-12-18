import SwiftUI

struct InsightsView: View {
    @EnvironmentObject var harnessVm: HarnessViewModel
    @State private var selectedTopic: String = "overview"

    var body: some View {
        List {
            Section("Harness Overview") {
                Text(harnessVm.insights.summaryText)
                    .font(.caption)
                HStack {
                    Label("Tools: \(harnessVm.insights.toolCallsTotal)", systemImage: "wrench")
                    Spacer()
                    Label("Milestones: \(harnessVm.insights.milestonesCompleted)", systemImage: "flag.checkered")
                }
                .font(.caption)
                Text(String(format: "Estimated Cost: $%.4f", harnessVm.insights.estimatedCostUsd))
                    .font(.caption.bold())
                if !harnessVm.insights.vendorUsageText.isEmpty {
                    Text(harnessVm.insights.vendorUsageText)
                        .font(.system(.caption2, design: .monospaced))
                }
            }

            Section("Active Session Metrics") {
                Text("Session: \(harnessVm.sessionInsights.sessionId)").font(.caption.bold())
                Text("Tokens: \(harnessVm.sessionInsights.totalTokens) (in \(harnessVm.sessionInsights.inputTokens) / out \(harnessVm.sessionInsights.outputTokens))")
                    .font(.caption)
                Text(String(format: "Turns: %d • Cost: $%.4f", harnessVm.sessionInsights.turns, harnessVm.sessionInsights.estimatedCostUsd))
                    .font(.caption)
            }

            Section("Dashboard Topics") {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(harnessVm.insights.topics, id: \.self) { topic in
                            Button(topic.capitalized) {
                                selectedTopic = topic
                                Task { await harnessVm.loadDashboardTopic(topic) }
                            }
                            .buttonStyle(.bordered)
                            .tint(selectedTopic == topic ? .accentColor : .secondary)
                            .font(.caption)
                        }
                    }
                }
                if !harnessVm.dashboardReport.isEmpty {
                    Text(harnessVm.dashboardReport)
                        .font(.system(.caption2, design: .monospaced))
                        .textSelection(.enabled)
                }
            }
        }
        .navigationTitle("Insights & Cost")
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button {
                    Task {
                        await harnessVm.refreshInsights()
                        await harnessVm.loadDashboardTopic(selectedTopic)
                    }
                } label: {
                    Image(systemName: "arrow.clockwise")
                }
            }
        }
        .task {
            await harnessVm.refreshInsights()
            await harnessVm.loadDashboardTopic(selectedTopic)
        }
    }
}

struct SessionInsightsSheet: View {
    @EnvironmentObject var harnessVm: HarnessViewModel
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section("Session \(harnessVm.sessionInsights.sessionId)") {
                    LabeledContent("Model", value: harnessVm.sessionInsights.model.isEmpty ? harnessVm.activeConfig.model : harnessVm.sessionInsights.model)
                    LabeledContent("Turns", value: "\(harnessVm.sessionInsights.turns)")
                    LabeledContent("Input Tokens", value: "\(harnessVm.sessionInsights.inputTokens)")
                    LabeledContent("Output Tokens", value: "\(harnessVm.sessionInsights.outputTokens)")
                    LabeledContent("Total Tokens", value: "\(harnessVm.sessionInsights.totalTokens)")
                    LabeledContent("Estimated Cost", value: String(format: "$%.4f", harnessVm.sessionInsights.estimatedCostUsd))
                }
                Section("Context Budget") {
                    LabeledContent("Used", value: "\(harnessVm.contextBudget.usedTokens) / \(harnessVm.contextBudget.maxTokens)")
                    LabeledContent("Utilization", value: String(format: "%.1f%%", harnessVm.contextBudget.percentUsed))
                    Button("Compact Session Context") {
                        Task { await harnessVm.compactActiveSession() }
                    }
                }
            }
            .navigationTitle("Session Insights")
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
                }
            }
            .task { await harnessVm.refreshInsights() }
        }
    }
}
