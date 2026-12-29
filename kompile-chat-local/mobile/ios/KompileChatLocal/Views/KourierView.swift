import SwiftUI

/// Embedded iOS Kourier surface: real-time peer agent feed, shared notification inbox with
/// Ack/Snooze/Archive/Reply, and multi-peer recurring reminders & schedules.
struct KourierView: View {
    @EnvironmentObject var harnessVm: HarnessViewModel
    @ObservedObject private var notificationService = KourierNotificationService.shared

    @State private var selectedTab: Int = 0
    @State private var showScheduleEditor = false
    @State private var editingSchedule: HarnessKourierSchedule? = nil
    @State private var replyTarget: (peer: String, sessionId: String, source: String)? = nil
    @State private var replyPrompt: String = ""

    var body: some View {
        VStack(spacing: 0) {
            peerStatusStrip

            Picker("Kourier Section", selection: $selectedTab) {
                Text("Feed (\(harnessVm.kourierSnapshot.events.count))").tag(0)
                Text("Inbox (\(harnessVm.kourierSnapshot.unreadCount))").tag(1)
                Text("Schedules (\(harnessVm.kourierSnapshot.schedules.count))").tag(2)
            }
            .pickerStyle(.segmented)
            .padding(.horizontal, 12)
            .padding(.vertical, 8)

            List {
                if let banner = harnessVm.statusBanner, !banner.isEmpty {
                    Section { Text(banner).font(.caption).foregroundStyle(.green) }
                }
                if let err = harnessVm.kourierError, !err.isEmpty {
                    Section { Text(err).font(.caption).foregroundStyle(.red) }
                }

                switch selectedTab {
                case 0:
                    feedSection
                case 1:
                    inboxSection
                default:
                    schedulesSection
                }
            }
            .refreshable {
                await harnessVm.refreshKourier()
            }
        }
        .navigationTitle("Kourier")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement: .navigationBarTrailing) {
                Button {
                    Task {
                        if !notificationService.notificationsEnabled || notificationService.authorizationStatus == .notDetermined {
                            let granted = await notificationService.requestAuthorization()
                            if !granted {
                                harnessVm.errorBanner = "Enable notifications in iOS Settings to receive peer alerts."
                            }
                        } else {
                            notificationService.notificationsEnabled.toggle()
                        }
                    }
                } label: {
                    Image(systemName: notificationService.notificationsEnabled ? "bell.badge.fill" : "bell.slash")
                }

                if selectedTab == 2 {
                    Button {
                        editingSchedule = nil
                        showScheduleEditor = true
                    } label: {
                        Image(systemName: "plus")
                    }
                }

                Button {
                    Task { await harnessVm.refreshKourier() }
                } label: {
                    Image(systemName: "arrow.clockwise")
                }
                .disabled(harnessVm.kourierLoading)
            }
        }
        .task {
            await harnessVm.refreshKourier()
            await harnessVm.refreshKourierModels()
        }
        .sheet(isPresented: $showScheduleEditor) {
            KourierScheduleEditorSheet(
                initial: editingSchedule,
                peerNames: ["local"] + harnessVm.peers.map(\.name),
                models: harnessVm.kourierModels
            ) { payload, previousPeer in
                Task {
                    await harnessVm.upsertKourierSchedule(payload: payload, previousPeer: previousPeer)
                }
            }
        }
        .sheet(isPresented: Binding(
            get: { replyTarget != nil },
            set: { if !$0 { replyTarget = nil } }
        )) {
            if let target = replyTarget {
                NavigationStack {
                    Form {
                        Section("Target Session") {
                            LabeledContent("Peer", value: target.peer)
                            LabeledContent("Session", value: target.sessionId)
                        }
                        Section("Reply / Unblock Prompt") {
                            TextEditor(text: $replyPrompt)
                                .frame(minHeight: 110)
                        }
                    }
                    .navigationTitle("Send to Peer Agent")
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("Cancel") { replyTarget = nil }
                        }
                        ToolbarItem(placement: .confirmationAction) {
                            Button("Send") {
                                let text = replyPrompt
                                replyTarget = nil
                                Task {
                                    await harnessVm.replyKourierSession(
                                        peer: target.peer,
                                        sessionId: target.sessionId,
                                        prompt: text,
                                        source: target.source
                                    )
                                }
                            }
                            .disabled(replyPrompt.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                        }
                    }
                }
            }
        }
        .sheet(isPresented: Binding(
            get: { harnessVm.activePeerChat != nil },
            set: { if !$0 { harnessVm.closePeerChat() } }
        )) {
            PeerChatTranscriptSheet()
                .environmentObject(harnessVm)
        }
    }

    @ViewBuilder
    private var peerStatusStrip: some View {
        let snap = harnessVm.kourierSnapshot
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                Text("\(snap.connectedPeerCount)/\(snap.totalPeerCount) peers")
                    .font(.caption.bold())
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(Color.secondary.opacity(0.15))
                    .clipShape(Capsule())

                ForEach(snap.peers) { peer in
                    HStack(spacing: 4) {
                        Circle()
                            .fill(peer.reachable ? Color.green : Color.red)
                            .frame(width: 7, height: 7)
                        Text(peer.peer)
                            .font(.caption)
                        if peer.blockedCount > 0 {
                            Text("\(peer.blockedCount)")
                                .font(.caption2.bold())
                                .padding(.horizontal, 5)
                                .background(Color.red.opacity(0.2))
                                .foregroundStyle(.red)
                                .clipShape(Capsule())
                        }
                    }
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(Color.secondary.opacity(0.12))
                    .clipShape(Capsule())
                }
            }
            .padding(.horizontal, 12)
            .padding(.top, 8)
        }
    }

    @ViewBuilder
    private var feedSection: some View {
        let events = harnessVm.kourierSnapshot.events
        if events.isEmpty {
            Section {
                Text("No peer agent events yet. Pair a Tailscale or LAN peer in the Peers tab to stream live, blocked, and concluded agents.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        } else {
            Section("Real-Time Peer Feed (Newest First)") {
                ForEach(events) { ev in
                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            Text(ev.title.isEmpty ? ev.sessionId : ev.title)
                                .font(.subheadline.bold())
                                .lineLimit(1)
                            Spacer()
                            statusBadge(ev.status)
                        }
                        Text([ev.peer, ev.projectName, ev.model].filter { !$0.isEmpty }.joined(separator: " • "))
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                        if !ev.blockedReason.isEmpty {
                            Text(ev.blockedReason)
                                .font(.caption)
                                .foregroundStyle(.red)
                        } else if !ev.summary.isEmpty {
                            Text(ev.summary)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .lineLimit(3)
                        }
                        if !ev.sessionId.isEmpty {
                            HStack(spacing: 12) {
                                Button("Open Chat") {
                                    Task {
                                        await harnessVm.openPeerChatByIds(
                                            peer: ev.peer,
                                            sessionId: ev.sessionId,
                                            source: ev.source
                                        )
                                    }
                                }
                                .buttonStyle(.bordered)
                                .font(.caption)

                                if ev.status.uppercased() == "BLOCKED" || ev.status.uppercased() == "ACTIVE" {
                                    Button("Reply") {
                                        replyPrompt = ""
                                        replyTarget = (ev.peer, ev.sessionId, ev.source)
                                    }
                                    .buttonStyle(.borderedProminent)
                                    .font(.caption)
                                }
                            }
                        }
                    }
                    .padding(.vertical, 4)
                }
            }
        }
    }

    @ViewBuilder
    private var inboxSection: some View {
        let items = harnessVm.kourierSnapshot.inbox
        if items.isEmpty {
            Section {
                Text("Inbox clear. Blocked peer agents, fired reminders, completed recurring tasks, and peer messages will appear here and trigger native iOS notifications.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        } else {
            Section("Shared Notification Inbox") {
                ForEach(items) { item in
                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            Text(item.title.isEmpty ? item.kind : item.title)
                                .font(item.triageState == "UNREAD" ? .subheadline.bold() : .subheadline)
                            Spacer()
                            Text(item.priority)
                                .font(.caption2.bold())
                                .foregroundStyle(item.priority == "URGENT" ? .red : .orange)
                        }
                        Text([item.peer, item.kind, item.triageState].filter { !$0.isEmpty }.joined(separator: " • "))
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                        if !item.body.isEmpty {
                            Text(item.body)
                                .font(.caption)
                                .lineLimit(4)
                        }
                        HStack(spacing: 8) {
                            if item.triageState == "UNREAD" {
                                Button("Ack") {
                                    Task { await harnessVm.ackKourierInbox(item: item, state: "ACKED") }
                                }
                                .buttonStyle(.bordered)
                                .font(.caption)
                            }
                            Button("Snooze 1h") {
                                let until = Int64(Date().timeIntervalSince1970 * 1000) + 3_600_000
                                Task { await harnessVm.ackKourierInbox(item: item, state: "SNOOZED", snoozeUntilMs: until) }
                            }
                            .buttonStyle(.bordered)
                            .font(.caption)

                            Button("Archive", role: .destructive) {
                                Task { await harnessVm.ackKourierInbox(item: item, state: "ARCHIVED") }
                            }
                            .buttonStyle(.bordered)
                            .font(.caption)

                            if !item.sessionId.isEmpty {
                                Button("Chat") {
                                    Task {
                                        await harnessVm.openPeerChatByIds(
                                            peer: item.peer,
                                            sessionId: item.sessionId,
                                            source: item.source
                                        )
                                    }
                                }
                                .buttonStyle(.bordered)
                                .font(.caption)
                            }
                        }
                    }
                    .padding(.vertical, 4)
                }
            }
        }
    }

    @ViewBuilder
    private var schedulesSection: some View {
        let schedules = harnessVm.kourierSnapshot.schedules
        if schedules.isEmpty {
            Section {
                Text("No reminders or recurring tasks yet. Tap + to schedule one on any connected peer or locally.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        } else {
            Section("Reminders & Recurring Tasks") {
                ForEach(schedules) { sched in
                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            Text(sched.title).font(.subheadline.bold())
                            Spacer()
                            Text(sched.status).font(.caption2.bold()).foregroundStyle(.secondary)
                        }
                        Text([
                            "Peer: \(sched.targetPeer)",
                            sched.schedule.isEmpty ? sched.dueAt : sched.schedule,
                            sched.model.isEmpty ? "" : "Model: \(sched.model)"
                        ].filter { !$0.isEmpty }.joined(separator: " • "))
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                        if !sched.prompt.isEmpty {
                            Text(sched.prompt)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .lineLimit(2)
                        }
                        HStack(spacing: 8) {
                            Button("Run Now") {
                                Task { await harnessVm.actionKourierSchedule(peer: sched.targetPeer, scheduleId: sched.id, action: "run-now") }
                            }
                            .buttonStyle(.borderedProminent)
                            .font(.caption)

                            let isPaused = sched.status.uppercased() == "PAUSED"
                            Button(isPaused ? "Resume" : "Pause") {
                                Task { await harnessVm.actionKourierSchedule(peer: sched.targetPeer, scheduleId: sched.id, action: isPaused ? "resume" : "pause") }
                            }
                            .buttonStyle(.bordered)
                            .font(.caption)

                            Button("Edit") {
                                editingSchedule = sched
                                showScheduleEditor = true
                            }
                            .buttonStyle(.bordered)
                            .font(.caption)

                            Button("Delete", role: .destructive) {
                                Task { await harnessVm.actionKourierSchedule(peer: sched.targetPeer, scheduleId: sched.id, action: "delete") }
                            }
                            .buttonStyle(.bordered)
                            .font(.caption)
                        }
                    }
                    .padding(.vertical, 4)
                }
            }
        }
    }

    @ViewBuilder
    private func statusBadge(_ status: String) -> some View {
        let upper = status.uppercased()
        let color: Color = upper == "BLOCKED" ? .red : (upper == "ACTIVE" ? .green : .secondary)
        Text(upper)
            .font(.caption2.bold())
            .padding(.horizontal, 6)
            .padding(.vertical, 2)
            .background(color.opacity(0.18))
            .foregroundStyle(color)
            .clipShape(Capsule())
    }
}

private struct KourierScheduleEditorSheet: View {
    let initial: HarnessKourierSchedule?
    let peerNames: [String]
    let models: [HarnessKourierModel]
    let onSave: ([String: Any], String) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var title: String
    @State private var kind: String
    @State private var scheduleType: String
    @State private var schedule: String
    @State private var dueAt: String
    @State private var targetPeer: String
    @State private var model: String
    @State private var provider: String
    @State private var prompt: String

    init(
        initial: HarnessKourierSchedule?,
        peerNames: [String],
        models: [HarnessKourierModel],
        onSave: @escaping ([String: Any], String) -> Void
    ) {
        self.initial = initial
        self.peerNames = peerNames.isEmpty ? ["local"] : peerNames
        self.models = models
        self.onSave = onSave
        _title = State(initialValue: initial?.title ?? "")
        _kind = State(initialValue: initial?.kind ?? "RECURRING_TASK")
        _scheduleType = State(initialValue: initial?.scheduleType ?? "INTERVAL")
        _schedule = State(initialValue: (initial?.schedule.isEmpty == false ? initial!.schedule : "1h"))
        _dueAt = State(initialValue: initial?.dueAt ?? "")
        _targetPeer = State(initialValue: initial?.targetPeer ?? (peerNames.last ?? "local"))
        _model = State(initialValue: initial?.model ?? "")
        _provider = State(initialValue: initial?.provider ?? "")
        _prompt = State(initialValue: initial?.prompt ?? "")
    }

    var body: some View {
        NavigationStack {
            Form {
                Section("Basics") {
                    TextField("Title", text: $title)
                    Picker("Run on Peer", selection: $targetPeer) {
                        ForEach(peerNames, id: \.self) { peer in
                            Text(peer).tag(peer)
                        }
                    }
                    Picker("Kind", selection: $kind) {
                        Text("Reminder").tag("REMINDER")
                        Text("Recurring Task").tag("RECURRING_TASK")
                    }
                    Picker("Schedule Type", selection: $scheduleType) {
                        Text("Interval").tag("INTERVAL")
                        Text("Cron").tag("CRON")
                        Text("One-time").tag("ONCE")
                    }
                    if scheduleType == "ONCE" {
                        TextField("Due At (ISO-8601)", text: $dueAt)
                    } else {
                        TextField(scheduleType == "CRON" ? "Cron (e.g. 0 9 * * *)" : "Interval (e.g. 30m, 2h)", text: $schedule)
                    }
                }

                Section("Model Override (Optional)") {
                    TextField("Model ID (blank = peer default)", text: $model)
                    if !models.isEmpty {
                        Picker("Pick Peer Model", selection: $model) {
                            Text("Peer default").tag("")
                            ForEach(models) { m in
                                Text("\(m.name)\(m.peer.isEmpty ? "" : " (\(m.peer))")").tag(m.model.isEmpty ? m.id : m.model)
                            }
                        }
                    }
                }

                Section("Prompt / Reminder Body") {
                    TextEditor(text: $prompt)
                        .frame(minHeight: 90)
                }
            }
            .navigationTitle(initial == nil ? "New Schedule" : "Edit Schedule")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") {
                        var payload: [String: Any] = [
                            "peer": targetPeer,
                            "targetPeer": targetPeer,
                            "title": title.trimmingCharacters(in: .whitespacesAndNewlines),
                            "kind": kind,
                            "scheduleType": scheduleType,
                            "timezone": TimeZone.current.identifier,
                            "prompt": prompt.trimmingCharacters(in: .whitespacesAndNewlines),
                            "actionMode": kind == "RECURRING_TASK" ? "RUN_PROMPT" : "NOTIFY_INBOX"
                        ]
                        if let existingId = initial?.id, !existingId.isEmpty {
                            payload["id"] = existingId
                        }
                        if scheduleType == "ONCE" {
                            payload["dueAt"] = dueAt.trimmingCharacters(in: .whitespacesAndNewlines)
                        } else {
                            payload["schedule"] = schedule.trimmingCharacters(in: .whitespacesAndNewlines)
                        }
                        let trimmedModel = model.trimmingCharacters(in: .whitespacesAndNewlines)
                        if !trimmedModel.isEmpty {
                            payload["model"] = trimmedModel
                            if !provider.isEmpty { payload["provider"] = provider }
                        }
                        onSave(payload, initial?.targetPeer ?? "")
                        dismiss()
                    }
                    .disabled(title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }
        }
    }
}
