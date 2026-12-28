import SwiftUI

/// Full web-harness Session Config & Safety sheet:
/// Subagents, Failover Ladders, Permissions, Hooks, Enforcers, Session/Auto-Compact,
/// Reminders, Scheduled Loops, Message Queue, Skills, and Roles.
struct SessionConfigView: View {
    @EnvironmentObject var harnessVm: HarnessViewModel
    @Environment(\.dismiss) private var dismiss

    @State private var selectedSection: String = "session"
    @State private var newLeadEntry = ""
    @State private var newChildEntry = ""
    @State private var newPermTool = ""
    @State private var newPermDecision = "allow"
    @State private var newPermPattern = "*"
    @State private var newHookEvent = "pre_tool"
    @State private var newHookCmd = ""
    @State private var newReminder = ""
    @State private var newLoopName = ""
    @State private var newLoopSchedule = "*/15 * * * *"
    @State private var newLoopPrompt = ""
    @State private var newQueueText = ""
    @State private var newRoleName = ""
    @State private var newRolePrompt = ""

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        sectionChip("Session", "session")
                        sectionChip("Subagents", "subagents")
                        sectionChip("Failover", "failover")
                        sectionChip("Permissions", "permissions")
                        sectionChip("Hooks", "hooks")
                        sectionChip("Enforcers", "enforcers")
                        sectionChip("Reminders", "reminders")
                        sectionChip("Loops", "loops")
                        sectionChip("Queue", "queue")
                        sectionChip("Skills", "skills")
                        sectionChip("Roles", "roles")
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                }

                Form {
                    switch selectedSection {
                    case "subagents": subagentsSection
                    case "failover": failoverSection
                    case "permissions": permissionsSection
                    case "hooks": hooksSection
                    case "enforcers": enforcersSection
                    case "reminders": remindersSection
                    case "loops": loopsSection
                    case "queue": queueSection
                    case "skills": skillsSection
                    case "roles": rolesSection
                    default: sessionSection
                    }
                }
                .scrollDismissesKeyboard(.interactively)
            }
            .navigationTitle("Harness Config & Safety")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
                }
            }
            .task { await harnessVm.refreshSessionConfig() }
        }
    }

    private func sectionChip(_ title: String, _ id: String) -> some View {
        Button(title) { selectedSection = id }
            .buttonStyle(.bordered)
            .tint(selectedSection == id ? .accentColor : .secondary)
            .font(.caption)
    }

    @ViewBuilder
    private var sessionSection: some View {
        Section("Session State & Auto-Compact") {
            Picker("Mode", selection: $harnessVm.sessionSettings.mode) {
                Text("Normal").tag("normal")
                Text("Plan").tag("plan")
                Text("Auto").tag("auto")
            }
            Toggle("Plan Mode", isOn: $harnessVm.sessionSettings.planMode)
            Picker("Thinking", selection: $harnessVm.sessionSettings.thinking) {
                Text("Off").tag("off")
                Text("Low").tag("low")
                Text("Medium").tag("medium")
                Text("High").tag("high")
            }
            Toggle("Auto-Compact", isOn: $harnessVm.sessionSettings.autoCompactEnabled)
            Stepper("Compact Threshold: \(harnessVm.sessionSettings.autoCompactThresholdPct)%",
                    value: $harnessVm.sessionSettings.autoCompactThresholdPct, in: 50...95, step: 5)
            Picker("Local Compaction", selection: $harnessVm.sessionSettings.localMode) {
                Text("Tiered").tag("tiered")
                Text("Fast").tag("fast")
            }
            HStack {
                Text("Context Window")
                Spacer()
                TextField("auto (0)", value: $harnessVm.sessionSettings.contextWindowTokens, format: .number)
                    .keyboardType(.numberPad)
                    .multilineTextAlignment(.trailing)
                    .frame(width: 110)
            }
            HStack {
                Text("Max Output")
                Spacer()
                TextField("auto (0)", value: $harnessVm.sessionSettings.maxOutputTokens, format: .number)
                    .keyboardType(.numberPad)
                    .multilineTextAlignment(.trailing)
                    .frame(width: 110)
            }
            if harnessVm.sessionSettings.modelMaxContextWindow > 0 {
                Text("Active: \(harnessVm.sessionSettings.effectiveContextWindow) · Model max: \(harnessVm.sessionSettings.modelMaxContextWindow) tokens (0 = auto)")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
            if let err = harnessVm.errorBanner, !err.isEmpty {
                Text(err)
                    .font(.caption)
                    .foregroundStyle(.red)
            }
            HStack {
                Button("Save Session Settings") {
                    Task { await harnessVm.saveSessionSettings(harnessVm.sessionSettings) }
                }
                Spacer()
                Button("Compact Now") {
                    Task { await harnessVm.compactActiveSession() }
                }
                .buttonStyle(.bordered)
            }
        }
    }

    @ViewBuilder
    private var subagentsSection: some View {
        Section("Subagent Policy") {
            Stepper("Max Concurrent: \(harnessVm.subagentSettings.maxConcurrent)",
                    value: $harnessVm.subagentSettings.maxConcurrent, in: 1...16)
            TextField("Default Model", text: $harnessVm.subagentSettings.defaultModel)
                .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            TextField("Child Provider", text: $harnessVm.subagentSettings.childProvider)
                .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            TextField("Child Model", text: $harnessVm.subagentSettings.childModel)
                .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            Toggle("Allow Nested Subagents", isOn: $harnessVm.subagentSettings.allowNested)
            Button("Save Subagent Policy") {
                Task { await harnessVm.saveSubagentSettings(harnessVm.subagentSettings) }
            }
        }
    }

    @ViewBuilder
    private var failoverSection: some View {
        Section("Lead Model Failover Ladder") {
            ForEach(harnessVm.failoverLadders.leadLadder, id: \.self) { entry in
                Text(entry).font(.system(.caption, design: .monospaced))
            }
            .onDelete { idxs in
                harnessVm.failoverLadders.leadLadder.remove(atOffsets: idxs)
            }
            HStack {
                TextField("provider/model", text: $newLeadEntry)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                    .fixedSize(horizontal: false, vertical: true)
                    .layoutPriority(1)
                Button("Add") {
                    guard !newLeadEntry.isEmpty else { return }
                    harnessVm.failoverLadders.leadLadder.append(newLeadEntry)
                    newLeadEntry = ""
                }
            }
        }
        Section("Child Model Failover Ladder") {
            ForEach(harnessVm.failoverLadders.childLadder, id: \.self) { entry in
                Text(entry).font(.system(.caption, design: .monospaced))
            }
            .onDelete { idxs in
                harnessVm.failoverLadders.childLadder.remove(atOffsets: idxs)
            }
            HStack {
                TextField("provider/model", text: $newChildEntry)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                    .fixedSize(horizontal: false, vertical: true)
                    .layoutPriority(1)
                Button("Add") {
                    guard !newChildEntry.isEmpty else { return }
                    harnessVm.failoverLadders.childLadder.append(newChildEntry)
                    newChildEntry = ""
                }
            }
            Button("Save Failover Ladders") {
                Task { await harnessVm.saveFailoverLadders(harnessVm.failoverLadders) }
            }
        }
    }

    @ViewBuilder
    private var permissionsSection: some View {
        Section("Default Policy") {
            Picker("Default", selection: $harnessVm.permissionsState.defaultPolicy) {
                Text("Ask").tag("ask")
                Text("Allow").tag("allow")
                Text("Deny").tag("deny")
            }
        }
        Section("Rules") {
            ForEach(harnessVm.permissionsState.rules) { rule in
                Text("\(rule.decision.uppercased()) \(rule.tool) (\(rule.pattern))")
                    .font(.caption)
            }
            TextField("Tool name", text: $newPermTool)
                .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            Picker("Decision", selection: $newPermDecision) {
                Text("Allow").tag("allow")
                Text("Ask").tag("ask")
                Text("Deny").tag("deny")
            }
            TextField("Pattern", text: $newPermPattern)
                .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            Button("Add & Save Permissions") {
                if !newPermTool.isEmpty {
                    harnessVm.permissionsState.rules.append(
                        HarnessPermissionRule(tool: newPermTool, decision: newPermDecision, pattern: newPermPattern)
                    )
                    newPermTool = ""
                }
                Task { await harnessVm.savePermissions(harnessVm.permissionsState) }
            }
        }
    }

    @ViewBuilder
    private var hooksSection: some View {
        Section("Lifecycle Hooks") {
            ForEach(harnessVm.hooks) { hook in
                HStack {
                    VStack(alignment: .leading) {
                        Text(hook.event).font(.caption.bold())
                        Text(hook.command).font(.system(.caption2, design: .monospaced))
                    }
                    Spacer()
                    Button("Delete", role: .destructive) {
                        Task { await harnessVm.deleteHook(id: hook.id) }
                    }
                    .font(.caption)
                }
            }
            TextField("Event (e.g. pre_tool, post_turn)", text: $newHookEvent)
                .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            TextField("Command", text: $newHookCmd)
                .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            Button("Add Hook") {
                guard !newHookCmd.isEmpty else { return }
                let ev = newHookEvent
                let cmd = newHookCmd
                newHookCmd = ""
                Task { await harnessVm.addHook(event: ev, command: cmd) }
            }
        }
    }

    @ViewBuilder
    private var enforcersSection: some View {
        Section("Local Harness Enforcers") {
            Toggle("Process Enforcer", isOn: $harnessVm.enforcerState.processEnforcementEnabled)
            Toggle("Build Enforcer", isOn: $harnessVm.enforcerState.buildEnforcementEnabled)
            Toggle("Judge Enforcer", isOn: $harnessVm.enforcerState.judgeEnforcementEnabled)
            if !harnessVm.enforcerState.summary.isEmpty {
                Text(harnessVm.enforcerState.summary).font(.caption).foregroundStyle(.secondary)
            }
            Button("Save Enforcers") {
                Task { await harnessVm.saveEnforcers(harnessVm.enforcerState) }
            }
        }
    }

    @ViewBuilder
    private var remindersSection: some View {
        Section("Session Reminders") {
            ForEach(harnessVm.reminders) { rem in
                HStack {
                    Text(rem.text).font(.caption)
                    Spacer()
                    Button("Delete", role: .destructive) {
                        Task { await harnessVm.deleteReminder(id: rem.id) }
                    }
                    .font(.caption)
                }
            }
            TextField("New reminder", text: $newReminder)
                .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            Button("Add Reminder") {
                guard !newReminder.isEmpty else { return }
                let text = newReminder
                newReminder = ""
                Task { await harnessVm.addReminder(text: text) }
            }
        }
    }

    @ViewBuilder
    private var loopsSection: some View {
        Section("Scheduled Loops") {
            ForEach(harnessVm.scheduledLoops) { loop in
                VStack(alignment: .leading, spacing: 4) {
                    Text("\(loop.name) • \(loop.schedule)").font(.subheadline.bold())
                    Text(loop.prompt).font(.caption).foregroundStyle(.secondary)
                    HStack {
                        Button(loop.paused ? "Resume" : "Pause") {
                            Task { await harnessVm.toggleScheduledLoop(id: loop.id, paused: !loop.paused) }
                        }
                        Button("Delete", role: .destructive) {
                            Task { await harnessVm.deleteScheduledLoop(id: loop.id) }
                        }
                    }
                    .buttonStyle(.bordered)
                    .font(.caption)
                }
            }
            TextField("Loop name", text: $newLoopName)
                .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            TextField("Cron expression", text: $newLoopSchedule)
                .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            TextField("Prompt", text: $newLoopPrompt)
                .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            Button("Create Loop") {
                guard !newLoopName.isEmpty, !newLoopPrompt.isEmpty else { return }
                let n = newLoopName; let s = newLoopSchedule; let p = newLoopPrompt
                newLoopName = ""; newLoopPrompt = ""
                Task { await harnessVm.createScheduledLoop(name: n, schedule: s, prompt: p) }
            }
        }
    }

    @ViewBuilder
    private var queueSection: some View {
        Section("Message Queue") {
            ForEach(harnessVm.queuedMessages) { msg in
                Text(msg.text).font(.caption)
            }
            TextField("Queue prompt for next turn", text: $newQueueText)
                .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            HStack {
                Button("Enqueue") {
                    guard !newQueueText.isEmpty else { return }
                    let text = newQueueText
                    newQueueText = ""
                    Task { await harnessVm.enqueueMessage(text: text) }
                }
                Button("Clear Queue", role: .destructive) {
                    Task { await harnessVm.clearQueuedMessages() }
                }
            }
        }
    }

    @ViewBuilder
    private var skillsSection: some View {
        Section("Available Skills") {
            if harnessVm.skills.isEmpty {
                Text("No skills discovered.").font(.caption).foregroundStyle(.secondary)
            }
            ForEach(harnessVm.skills) { skill in
                VStack(alignment: .leading) {
                    Text(skill.name).font(.subheadline.bold())
                    Text(skill.description).font(.caption).foregroundStyle(.secondary)
                }
            }
        }
    }

    @ViewBuilder
    private var rolesSection: some View {
        Section("Agent Roles") {
            ForEach(harnessVm.roles) { role in
                VStack(alignment: .leading) {
                    HStack {
                        Text(role.name).font(.subheadline.bold())
                        Spacer()
                        Button("Delete", role: .destructive) {
                            Task { await harnessVm.deleteRole(name: role.name) }
                        }
                        .font(.caption)
                    }
                    Text(role.description.isEmpty ? role.systemPrompt : role.description)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
            TextField("Role name", text: $newRoleName)
                .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            TextField("System prompt", text: $newRolePrompt)
                .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            Button("Save Role") {
                guard !newRoleName.isEmpty else { return }
                let role = HarnessRole(name: newRoleName, description: "", systemPrompt: newRolePrompt, model: "")
                newRoleName = ""; newRolePrompt = ""
                Task { await harnessVm.saveRole(role) }
            }
        }
    }
}
