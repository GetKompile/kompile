import SwiftUI

struct ProcessesAndLogsView: View {
    @EnvironmentObject var harnessVm: HarnessViewModel
    @State private var tab = 0
    @State private var newTodoTitle = ""
    @State private var launchCommand = ""

    var body: some View {
        VStack(spacing: 0) {
            Picker("Section", selection: $tab) {
                Text("Tasks").tag(0)
                Text("Subagents").tag(1)
                Text("Logs").tag(2)
                Text("Host").tag(3)
            }
            .pickerStyle(.segmented)
            .padding(.horizontal, 12)
            .padding(.vertical, 8)

            List {
                switch tab {
                case 0: tasksSection
                case 1: subagentsSection
                case 2: logsSection
                default: hostControlSection
                }
            }
            .scrollDismissesKeyboard(.interactively)
        }
        .navigationTitle("Tasks, Processes & Logs")
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button {
                    Task {
                        await harnessVm.refreshTasksAndLogs()
                        if tab == 3 {
                            await harnessVm.refreshHostProcessesAndEnforcers()
                        }
                    }
                } label: {
                    Image(systemName: "arrow.clockwise")
                }
            }
        }
        .task {
            await harnessVm.refreshTasksAndLogs()
        }
    }

    @ViewBuilder
    private var tasksSection: some View {
        Section("Todos") {
            HStack {
                TextField("Add todo", text: $newTodoTitle)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                    .fixedSize(horizontal: false, vertical: true)
                    .layoutPriority(1)
                Button("Add") {
                    guard !newTodoTitle.isEmpty else { return }
                    let t = newTodoTitle
                    newTodoTitle = ""
                    Task { await harnessVm.addTodo(title: t) }
                }
            }
            ForEach(harnessVm.todos) { item in
                HStack {
                    VStack(alignment: .leading) {
                        Text(item.title).font(.subheadline)
                        Text("\(item.status) • \(item.priority)").font(.caption2).foregroundStyle(.secondary)
                    }
                    Spacer()
                    Button(item.status == "done" ? "Reopen" : "Done") {
                        Task { await harnessVm.updateTodoStatus(id: item.id, status: item.status == "done" ? "pending" : "done") }
                    }
                    .buttonStyle(.bordered)
                    .font(.caption)
                }
            }
        }

        Section("Progress Reports") {
            if harnessVm.progressReports.isEmpty {
                Text("No progress reports recorded.").font(.caption).foregroundStyle(.secondary)
            }
            ForEach(harnessVm.progressReports) { report in
                VStack(alignment: .leading, spacing: 4) {
                    Text(report.title).font(.subheadline.bold())
                    Text(report.summary).font(.caption)
                    Text("\(report.agent) • \(report.timestamp)").font(.caption2).foregroundStyle(.secondary)
                }
            }
        }

        Section("Timeline") {
            if harnessVm.timeline.isEmpty {
                Text("No timeline events.").font(.caption).foregroundStyle(.secondary)
            }
            ForEach(harnessVm.timeline) { item in
                VStack(alignment: .leading) {
                    Text("[\(item.kind)] \(item.label)").font(.caption.bold())
                    if !item.detail.isEmpty {
                        Text(item.detail).font(.caption2).foregroundStyle(.secondary)
                    }
                }
            }
        }
    }

    @ViewBuilder
    private var subagentsSection: some View {
        Section("Durable Subagents") {
            if harnessVm.durableSubagents.isEmpty {
                Text("No durable subagent runs.").font(.caption).foregroundStyle(.secondary)
            }
            ForEach(harnessVm.durableSubagents) { run in
                VStack(alignment: .leading, spacing: 4) {
                    HStack {
                        Text(run.role).font(.subheadline.bold())
                        Spacer()
                        Text(run.status).font(.caption).foregroundStyle(.secondary)
                    }
                    Text("\(run.id) • \(run.model)").font(.caption2).foregroundStyle(.secondary)
                    if !run.summary.isEmpty {
                        Text(run.summary).font(.caption)
                    }
                }
            }
        }
    }

    @ViewBuilder
    private var logsSection: some View {
        Section("Local Harness Logs") {
            ForEach(harnessVm.logSources) { source in
                Button {
                    Task { await harnessVm.readLog(name: source.name) }
                } label: {
                    HStack {
                        Text(source.name).font(.subheadline)
                        Spacer()
                        Text("\(source.sizeBytes) B").font(.caption).foregroundStyle(.secondary)
                    }
                }
            }
        }
        if !harnessVm.selectedLogContent.isEmpty {
            Section("Log Output") {
                Text(harnessVm.selectedLogContent)
                    .font(.system(.caption2, design: .monospaced))
                    .textSelection(.enabled)
            }
        }
    }

    @ViewBuilder
    private var hostControlSection: some View {
        Section("Desktop Peer Bridge (Fail-Closed)") {
            Text("Peer-delegated host control requires the desktop peer to be started with --allow-host-control.")
                .font(.caption)
                .foregroundStyle(.secondary)
            Button("Refresh Host Processes & Enforcers") {
                Task { await harnessVm.refreshHostProcessesAndEnforcers() }
            }
            if let err = harnessVm.hostControlError {
                Text(err).font(.caption).foregroundStyle(.orange)
            }
        }

        Section("Launch Host Process") {
            HStack {
                TextField("Command on desktop peer", text: $launchCommand)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                    .fixedSize(horizontal: false, vertical: true)
                    .layoutPriority(1)
                Button("Launch") {
                    guard !launchCommand.isEmpty else { return }
                    let cmd = launchCommand
                    launchCommand = ""
                    Task { await harnessVm.controlHostProcess(action: "launch", command: cmd) }
                }
            }
        }

        Section("Host Processes") {
            ForEach(harnessVm.hostProcesses) { proc in
                HStack {
                    VStack(alignment: .leading) {
                        Text(proc.command).font(.system(.caption, design: .monospaced))
                        Text("PID \(proc.pid) • \(proc.status)").font(.caption2).foregroundStyle(.secondary)
                    }
                    Spacer()
                    Button("Kill", role: .destructive) {
                        Task { await harnessVm.controlHostProcess(action: "kill", processId: proc.id) }
                    }
                    .buttonStyle(.bordered)
                    .font(.caption)
                }
            }
        }

        Section("Host Enforcers") {
            ForEach(harnessVm.hostEnforcers) { enf in
                Toggle(isOn: Binding(
                    get: { enf.enabled },
                    set: { val in Task { await harnessVm.setHostEnforcer(name: enf.name, enabled: val) } }
                )) {
                    VStack(alignment: .leading) {
                        Text(enf.name).font(.subheadline)
                        Text(enf.status).font(.caption2).foregroundStyle(.secondary)
                    }
                }
            }
        }
    }
}
