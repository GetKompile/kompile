import SwiftUI

struct PeersView: View {
    @EnvironmentObject var harnessVm: HarnessViewModel
    @State private var selectedTab: Int = 0
    @State private var showAddPeer = false
    @State private var chatSearchQuery = ""

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                Picker("Peers View", selection: $selectedTab) {
                    Text("Peers").tag(0)
                    Text("Models").tag(1)
                    Text("Chats").tag(2)
                    Text("Artifacts").tag(3)
                    Text("Logs").tag(4)
                    Text("Agents").tag(5)
                    Text("Inbox").tag(6)
                }
                .pickerStyle(.segmented)
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .onChange(of: selectedTab) { tab in
                    if tab == 1 && harnessVm.peerModels.isEmpty && !harnessVm.peerModelsLoading {
                        Task { await harnessVm.refreshPeerModels() }
                    } else if tab == 2 && harnessVm.peerChats.isEmpty && !harnessVm.peerChatsLoading {
                        Task { await harnessVm.refreshPeerChats(query: chatSearchQuery) }
                    } else if tab >= 3 && !harnessVm.selectedPeerName.isEmpty {
                        Task { await harnessVm.refreshPeerDetails(peerName: harnessVm.selectedPeerName) }
                    }
                }

                List {
                    if let banner = harnessVm.statusBanner {
                        Section { Text(banner).font(.caption).foregroundStyle(.green) }
                    }
                    if let err = harnessVm.errorBanner {
                        Section { Text(err).font(.caption).foregroundStyle(.red) }
                    }

                    if !harnessVm.peers.isEmpty && selectedTab != 0 {
                        Section("Active Peer") {
                            Picker("Selected Peer", selection: $harnessVm.selectedPeerName) {
                                ForEach(harnessVm.peers) { peer in
                                    Text("\(peer.name) (\(peer.host):\(peer.port))").tag(peer.name)
                                }
                            }
                            .onChange(of: harnessVm.selectedPeerName) { name in
                                guard !name.isEmpty else { return }
                                Task {
                                    if selectedTab == 1 && !harnessVm.peerModelsScopeAll {
                                        await harnessVm.refreshPeerModels(peerName: name)
                                    } else if selectedTab == 2 && !harnessVm.peerChatsScopeAll {
                                        await harnessVm.refreshPeerChats(peerName: name, query: chatSearchQuery)
                                    } else if selectedTab >= 3 {
                                        await harnessVm.refreshPeerDetails(peerName: name)
                                    }
                                }
                            }
                        }
                    }

                    switch selectedTab {
                    case 0:
                        peersListSection
                    case 1:
                        modelsSection
                    case 2:
                        chatsSection
                    case 3:
                        artifactsSection
                    case 4:
                        logsSection
                    case 5:
                        agentsSection
                    default:
                        inboxSection
                    }
                }
                .scrollDismissesKeyboard(.interactively)
            }
            .navigationTitle("Peers & Sync")
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    Button { Task { await harnessVm.discoverPeers() } } label: {
                        Image(systemName: "antenna.radiowaves.left.and.right")
                    }
                }
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button { showAddPeer = true } label: { Image(systemName: "plus") }
                }
            }
            .task {
                await harnessVm.refreshPeers()
            }
            .sheet(isPresented: $showAddPeer) {
                AddPeerSheet { name, host, port, fingerprint, token in
                    Task { await harnessVm.addPeer(name: name, host: host, port: port, fingerprint: fingerprint, token: token) }
                }
            }
            .sheet(isPresented: Binding(
                get: { harnessVm.activePeerChat != nil },
                set: { presented in
                    if !presented { harnessVm.closePeerChat() }
                }
            )) {
                PeerChatTranscriptSheet()
                    .environmentObject(harnessVm)
            }
            .sheet(isPresented: Binding(
                get: { harnessVm.remoteComputerPeer != nil },
                set: { presented in
                    if !presented { harnessVm.closeRemoteComputer() }
                }
            )) {
                PeerRemoteComputerSheet()
                    .environmentObject(harnessVm)
            }
        }
    }

    @ViewBuilder
    private var peersListSection: some View {
        Section("Kourier Peer Feed & Alerts") {
            NavigationLink {
                KourierView()
            } label: {
                HStack {
                    Label("Open Kourier Events, Inbox & Reminders", systemImage: "bell.badge.fill")
                    Spacer()
                    if harnessVm.kourierSnapshot.unreadCount > 0 {
                        Text("\(harnessVm.kourierSnapshot.unreadCount)")
                            .font(.caption2.bold())
                            .padding(.horizontal, 7)
                            .padding(.vertical, 2)
                            .background(Color.red)
                            .foregroundStyle(.white)
                            .clipShape(Capsule())
                    }
                }
            }
        }
        Section("Peer Status") {
            Text(harnessVm.peerStatusSummary).font(.caption)
        }
        if !harnessVm.discoveredPeers.isEmpty {
            Section("Discovered on LAN (\(harnessVm.discoveredPeers.count))") {
                ForEach(harnessVm.discoveredPeers) { found in
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(found.name.isEmpty ? found.host : found.name).font(.subheadline.bold())
                            Text(found.address.isEmpty ? "\(found.host):\(found.port)" : found.address)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
                        Button("Pair") {
                            Task {
                                await harnessVm.addPeer(
                                    name: found.name.isEmpty ? found.host : found.name,
                                    host: found.address.isEmpty ? found.host : found.address,
                                    port: found.port,
                                    fingerprint: found.fingerprint
                                )
                            }
                        }
                        .buttonStyle(.borderedProminent)
                        .font(.caption)
                    }
                }
            }
        }
        Section("Configured Peers") {
            if harnessVm.peers.isEmpty {
                Text("No peers added. Start `kompile peer listen --bind 0.0.0.0 --port 7337 --allow-models --only skills,memories,roles,transcripts --yes` on your desktop, then tap + or Discover.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            ForEach(harnessVm.peers) { peer in
                VStack(alignment: .leading, spacing: 6) {
                    HStack {
                        Text(peer.name).font(.headline)
                        Spacer()
                        Text(peer.allowHostControl ? "Host Control ON" : "Sync Only")
                            .font(.caption2.bold())
                            .foregroundStyle(peer.allowHostControl ? .green : .secondary)
                    }
                    Text("\(peer.host):\(peer.port) • \(peer.status)")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            Button("Models") {
                                harnessVm.selectedPeerName = peer.name
                                harnessVm.peerModelsScopeAll = false
                                selectedTab = 1
                                Task { await harnessVm.refreshPeerModels(peerName: peer.name) }
                            }
                            .buttonStyle(.borderedProminent)
                            Button("Chats") {
                                harnessVm.selectedPeerName = peer.name
                                harnessVm.peerChatsScopeAll = false
                                selectedTab = 2
                                Task { await harnessVm.refreshPeerChats(peerName: peer.name, query: chatSearchQuery) }
                            }
                            Button("Screen") {
                                harnessVm.selectedPeerName = peer.name
                                Task { await harnessVm.openRemoteComputer(peerName: peer.name) }
                            }
                            Button("Test") { Task { await harnessVm.testPeer(name: peer.name) } }
                            Button("Inspect") {
                                selectedTab = 3
                                Task { await harnessVm.refreshPeerDetails(peerName: peer.name) }
                            }
                            Button("Remove", role: .destructive) { Task { await harnessVm.removePeer(name: peer.name) } }
                        }
                        .buttonStyle(.bordered)
                        .font(.caption)
                    }
                }
                .padding(.vertical, 4)
            }
        }
    }

    @ViewBuilder
    private var modelsSection: some View {
        Section("Peer Models Scope") {
            Picker("Scope", selection: $harnessVm.peerModelsScopeAll) {
                Text("All Peers").tag(true)
                Text(harnessVm.selectedPeerName.isEmpty ? "Selected Peer" : harnessVm.selectedPeerName).tag(false)
            }
            .pickerStyle(.segmented)
            .onChange(of: harnessVm.peerModelsScopeAll) { _ in
                Task { await harnessVm.refreshPeerModels() }
            }

            HStack {
                if harnessVm.activeConfig.isPeerRoute && !harnessVm.activeConfig.model.isEmpty {
                    Text("Active: \(harnessVm.activeConfig.model)")
                        .font(.caption)
                        .foregroundStyle(.blue)
                } else {
                    Text("Pick a model below to start a peer chat.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                if harnessVm.peerModelsLoading {
                    ProgressView()
                } else {
                    Button {
                        Task { await harnessVm.refreshPeerModels() }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .buttonStyle(.borderless)
                }
            }
        }

        if !harnessVm.peerModelsErrors.isEmpty {
            Section("Peer Model Notices") {
                ForEach(harnessVm.peerModelsErrors, id: \.self) { err in
                    Text(err)
                        .font(.caption)
                        .foregroundStyle(.orange)
                }
            }
        }

        Section("Available Peer Models (\(harnessVm.peerModels.count))") {
            if harnessVm.peerModels.isEmpty && !harnessVm.peerModelsLoading {
                Text(
                    harnessVm.peerModelsMessage
                        ?? "No peer models found. Start your desktop peer with `kompile peer listen --bind 0.0.0.0 --port 7337 --allow-models --only skills,memories,roles,transcripts --yes` and ensure at least one local/staged model is installed."
                )
                .font(.caption)
                .foregroundStyle(.secondary)
            }
            ForEach(harnessVm.peerModels) { model in
                VStack(alignment: .leading, spacing: 6) {
                    HStack {
                        Text(model.name)
                            .font(.subheadline.bold())
                        Spacer()
                        if !model.peer.isEmpty {
                            Text(model.peer)
                                .font(.caption2.bold())
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(Color.blue.opacity(0.15))
                                .foregroundStyle(.blue)
                                .clipShape(Capsule())
                        }
                    }
                    Text(model.contextWindow > 0 ? "\(model.id) • ctx \(model.contextWindow)" : model.id)
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                    HStack(spacing: 8) {
                        Button("New Peer Chat") {
                            Task { await harnessVm.startPeerChat(model: model, startNewSession: true) }
                        }
                        .buttonStyle(.borderedProminent)
                        Button("Use in Current Chat") {
                            Task { await harnessVm.startPeerChat(model: model, startNewSession: false) }
                        }
                        .buttonStyle(.bordered)
                    }
                    .font(.caption)
                }
                .padding(.vertical, 4)
            }
        }
    }

    @ViewBuilder
    private var chatsSection: some View {
        Section("Filter") {
            Picker("Scope", selection: $harnessVm.peerChatsScopeAll) {
                Text("All Peers").tag(true)
                Text(harnessVm.selectedPeerName.isEmpty ? "Selected Peer" : harnessVm.selectedPeerName).tag(false)
            }
            .pickerStyle(.segmented)
            .onChange(of: harnessVm.peerChatsScopeAll) { _ in
                Task { await harnessVm.refreshPeerChats(query: chatSearchQuery) }
            }

            HStack(spacing: 8) {
                TextField("Filter peer chats...", text: $chatSearchQuery)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                    .fixedSize(horizontal: false, vertical: true)
                    .layoutPriority(1)
                    .textInputAutocapitalization(.never)
                    .disableAutocorrection(true)
                    .onSubmit {
                        Task { await harnessVm.refreshPeerChats(query: chatSearchQuery) }
                    }
                if harnessVm.peerChatsLoading || harnessVm.peerChatLoading {
                    ProgressView()
                } else {
                    Button {
                        Task { await harnessVm.refreshPeerChats(query: chatSearchQuery) }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .buttonStyle(.borderless)
                }
            }
        }

        if !harnessVm.peerChatsErrors.isEmpty {
            Section("Peer Notices") {
                ForEach(harnessVm.peerChatsErrors, id: \.self) { err in
                    Text(err)
                        .font(.caption)
                        .foregroundStyle(.orange)
                }
                if harnessVm.peerChatsErrors.contains(where: { $0.localizedCaseInsensitiveContains("disabled") || $0.localizedCaseInsensitiveContains("transcripts") }) {
                    Text("Tip: start your peer listener with `--only skills,memories,roles,transcripts` (or `--search-components transcripts`) to expose peer chats.")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
            }
        }

        Section("Peer Chats (\(harnessVm.peerChats.count))") {
            if harnessVm.peerChats.isEmpty && !harnessVm.peerChatsLoading {
                Text("No peer chats found. Ensure your paired desktop peer exposes transcripts and tap refresh.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            ForEach(harnessVm.peerChats) { chat in
                Button {
                    Task { await harnessVm.openPeerChat(chat) }
                } label: {
                    VStack(alignment: .leading, spacing: 4) {
                        HStack(alignment: .top, spacing: 6) {
                            Text(chat.title.isEmpty ? chat.sessionId : chat.title)
                                .font(.subheadline.bold())
                                .foregroundStyle(.primary)
                                .lineLimit(2)
                            Spacer()
                            if chat.liveActive {
                                Text("LIVE")
                                    .font(.caption2.bold())
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 2)
                                    .background(Color.green.opacity(0.2))
                                    .foregroundStyle(.green)
                                    .clipShape(Capsule())
                            }
                        }

                        HStack(spacing: 6) {
                            if !chat.peer.isEmpty {
                                Text(chat.peer)
                                    .font(.caption2.bold())
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 2)
                                    .background(Color.blue.opacity(0.15))
                                    .foregroundStyle(.blue)
                                    .clipShape(Capsule())
                            }
                            Text(chat.sourceDisplayName.isEmpty ? chat.source : chat.sourceDisplayName)
                                .font(.caption2)
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(Color.secondary.opacity(0.15))
                                .foregroundStyle(.secondary)
                                .clipShape(Capsule())
                            if !chat.projectName.isEmpty {
                                Text(chat.projectName)
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                                    .lineLimit(1)
                            }
                        }

                        Text(Self.peerChatMetadataLine(chat))
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 2)
                }
            }
        }
    }

    private static let relativeDateFormatter: RelativeDateTimeFormatter = {
        let f = RelativeDateTimeFormatter()
        f.unitsStyle = .abbreviated
        return f
    }()

    private static func peerChatMetadataLine(_ chat: HarnessPeerChatSummary) -> String {
        var parts: [String] = []
        if !chat.model.isEmpty { parts.append(chat.model) }
        parts.append("\(chat.messageCount) turn\(chat.messageCount == 1 ? "" : "s")")
        if chat.lastModifiedMillis > 0 {
            let date = Date(timeIntervalSince1970: TimeInterval(chat.lastModifiedMillis) / 1000.0)
            parts.append(relativeDateFormatter.localizedString(for: date, relativeTo: Date()))
        }
        return parts.joined(separator: " • ")
    }

    @ViewBuilder
    private var artifactsSection: some View {
        Section("Peer Artifacts") {
            if harnessVm.peerArtifacts.isEmpty {
                Text("No artifacts listed.").font(.caption).foregroundStyle(.secondary)
            }
            ForEach(harnessVm.peerArtifacts) { art in
                VStack(alignment: .leading) {
                    Text(art.path).font(.system(.caption, design: .monospaced))
                    Text("\(art.sizeBytes) bytes • \(art.sha256.prefix(12))")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
            }
        }
    }

    @ViewBuilder
    private var logsSection: some View {
        Section("Peer Logs") {
            Text(harnessVm.peerLogsText.isEmpty ? "No peer logs fetched." : harnessVm.peerLogsText)
                .font(.system(.caption2, design: .monospaced))
                .textSelection(.enabled)
        }
    }

    @ViewBuilder
    private var agentsSection: some View {
        Section("Peer Agents") {
            if harnessVm.peerAgents.isEmpty {
                Text("No agents reported by peer.").font(.caption).foregroundStyle(.secondary)
            }
            ForEach(harnessVm.peerAgents) { agent in
                VStack(alignment: .leading) {
                    Text(agent.name).font(.subheadline.bold())
                    Text("\(agent.status) • \(agent.model)").font(.caption).foregroundStyle(.secondary)
                }
            }
        }
    }

    @ViewBuilder
    private var inboxSection: some View {
        Section("Peer Inbox") {
            if harnessVm.peerInbox.isEmpty {
                Text("Inbox empty.").font(.caption).foregroundStyle(.secondary)
            }
            ForEach(harnessVm.peerInbox) { msg in
                VStack(alignment: .leading, spacing: 2) {
                    Text(msg.from).font(.caption.bold())
                    Text(msg.body).font(.caption)
                    Text(msg.timestamp).font(.caption2).foregroundStyle(.secondary)
                }
            }
        }
    }
}

struct PeerChatTranscriptSheet: View {
    @EnvironmentObject var harnessVm: HarnessViewModel
    @Environment(\.dismiss) private var dismiss
    @State private var replyText: String = ""
    @State private var pinnedToBottom: Bool = true
    @State private var lastStartIndex: Int? = nil

    private func tailFingerprint(_ transcript: HarnessPeerChatTranscript) -> String {
        let last = transcript.turns.last
        return "\(transcript.peer):\(transcript.sessionId):\(transcript.turns.count):\(transcript.totalTurns):\(last?.content.count ?? 0):\(last?.thinking.count ?? 0):\(last?.toolUses.count ?? 0):\(last?.streaming ?? false)"
    }

    var body: some View {
        NavigationStack {
            Group {
                if let transcript = harnessVm.activePeerChat {
                    ScrollViewReader { proxy in
                        ZStack(alignment: .bottomTrailing) {
                            ScrollView {
                                LazyVStack(alignment: .leading, spacing: 10) {
                                    metadataHeader(transcript)

                                    if let err = harnessVm.peerChatError, !err.isEmpty {
                                        Text(err)
                                            .font(.caption)
                                            .foregroundStyle(.red)
                                            .padding(10)
                                            .frame(maxWidth: .infinity, alignment: .leading)
                                            .background(Color.red.opacity(0.1))
                                            .clipShape(RoundedRectangle(cornerRadius: 8))
                                    }

                                    if transcript.hasMore && transcript.nextBefore != nil {
                                        Button {
                                            pinnedToBottom = false
                                            Task { await harnessVm.loadOlderPeerChatTurns() }
                                        } label: {
                                            HStack {
                                                Spacer()
                                                if harnessVm.peerChatLoading {
                                                    ProgressView()
                                                } else {
                                                    Text("Load older messages (\(transcript.startIndex) earlier)")
                                                        .font(.caption.bold())
                                                }
                                                Spacer()
                                            }
                                            .padding(.vertical, 8)
                                        }
                                        .buttonStyle(.bordered)
                                        .disabled(harnessVm.peerChatLoading)
                                    }

                                    if transcript.turns.isEmpty && !harnessVm.peerChatLoading {
                                        Text("No messages recorded in this peer chat yet.")
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                            .padding(.vertical, 16)
                                    } else {
                                        ForEach(transcript.turns) { turn in
                                            PeerChatTurnRow(turn: turn)
                                        }
                                    }

                                    Color.clear
                                        .frame(height: 1)
                                        .id("transcript_bottom_anchor")
                                        .onAppear {
                                            pinnedToBottom = true
                                        }
                                }
                                .padding(12)
                            }
                            .simultaneousGesture(
                                DragGesture(minimumDistance: 12).onChanged { value in
                                    if value.translation.height > 12 {
                                        pinnedToBottom = false
                                    }
                                }
                            )
                            .scrollDismissesKeyboard(.interactively)
                            .onAppear {
                                lastStartIndex = transcript.startIndex
                                pinnedToBottom = true
                                DispatchQueue.main.async {
                                    proxy.scrollTo("transcript_bottom_anchor", anchor: .bottom)
                                }
                            }
                            .onChange(of: tailFingerprint(transcript)) { _ in
                                if let prev = lastStartIndex, transcript.startIndex < prev {
                                    lastStartIndex = transcript.startIndex
                                    pinnedToBottom = false
                                    return
                                }
                                lastStartIndex = transcript.startIndex
                                guard pinnedToBottom else { return }
                                DispatchQueue.main.async {
                                    withAnimation(.easeOut(duration: 0.2)) {
                                        proxy.scrollTo("transcript_bottom_anchor", anchor: .bottom)
                                    }
                                }
                            }

                            if !pinnedToBottom && !transcript.turns.isEmpty {
                                Button {
                                    pinnedToBottom = true
                                    withAnimation(.easeOut(duration: 0.2)) {
                                        proxy.scrollTo("transcript_bottom_anchor", anchor: .bottom)
                                    }
                                } label: {
                                    Image(systemName: "arrow.down")
                                        .font(.caption.bold())
                                        .padding(10)
                                        .background(.ultraThinMaterial)
                                        .clipShape(Circle())
                                        .shadow(radius: 3)
                                }
                                .padding(14)
                                .accessibilityLabel("Jump to latest message")
                            }
                        }
                        .safeAreaInset(edge: .bottom, spacing: 0) {
                            VStack(spacing: 0) {
                                Divider()
                                HStack(spacing: 8) {
                                    TextField("Send follow-up to \(transcript.peer) session…", text: $replyText)
                                        .textFieldStyle(.roundedBorder)
                                        .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                                    if harnessVm.peerChatReplying {
                                        ProgressView()
                                    } else {
                                        Button {
                                            let text = replyText.trimmingCharacters(in: .whitespacesAndNewlines)
                                            guard !text.isEmpty else { return }
                                            replyText = ""
                                            pinnedToBottom = true
                                            withAnimation {
                                                proxy.scrollTo("transcript_bottom_anchor", anchor: .bottom)
                                            }
                                            Task { await harnessVm.replyToActivePeerChat(prompt: text) }
                                        } label: {
                                            Image(systemName: "arrow.up.circle.fill")
                                                .font(.title2)
                                        }
                                        .disabled(replyText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                                    }
                                }
                                .padding(.horizontal, 12)
                                .padding(.vertical, 8)
                                .background(.bar)
                            }
                        }
                    }
                    .navigationTitle(transcript.title.isEmpty ? transcript.sessionId : transcript.title)
                    .navigationBarTitleDisplayMode(.inline)
                } else {
                    ProgressView("Loading peer chat...")
                }
            }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Done") {
                        harnessVm.closePeerChat()
                        dismiss()
                    }
                }
                ToolbarItemGroup(placement: .primaryAction) {
                    if let transcript = harnessVm.activePeerChat {
                        ShareLink(
                            item: ChatDeepLink.buildDeepLink(
                                chatId: transcript.sessionId,
                                peer: transcript.peer,
                                source: transcript.source
                            )
                        ) {
                            Image(systemName: "square.and.arrow.up")
                        }
                        .accessibilityLabel("Share peer chat link")
                        Button(harnessVm.peerChatResuming ? "Opening…" : "Continue in Chat") {
                            Task {
                                await harnessVm.resumePeerChat(
                                    peer: transcript.peer,
                                    sessionId: transcript.sessionId,
                                    source: transcript.source
                                )
                                dismiss()
                            }
                        }
                        .disabled(harnessVm.peerChatResuming || harnessVm.peerChatLoading)
                    }
                    if harnessVm.peerChatLoading {
                        ProgressView()
                    } else {
                        Button {
                            Task { await harnessVm.refreshActivePeerChat() }
                        } label: {
                            Image(systemName: "arrow.clockwise")
                        }
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func metadataHeader(_ transcript: HarnessPeerChatTranscript) -> some View {
        let subtitleParts: [String] = [
            transcript.peer,
            transcript.sourceDisplayName.isEmpty ? transcript.source : transcript.sourceDisplayName,
            transcript.projectName,
            transcript.model
        ].filter { !$0.isEmpty }

        HStack(spacing: 8) {
            Text(subtitleParts.joined(separator: " • "))
                .font(.caption)
                .foregroundStyle(.secondary)
                .lineLimit(2)
            Spacer()
            Button {
                harnessVm.setPeerChatLiveTailing(!harnessVm.peerChatLiveTailing)
            } label: {
                let isLive = transcript.externallyActive || (transcript.turns.last?.streaming == true)
                let labelText: String = {
                    if isLive && harnessVm.peerChatLiveTailing { return "● LIVE" }
                    if isLive { return "LIVE (paused)" }
                    if harnessVm.peerChatLiveTailing { return "Auto-tail" }
                    return "Tail off"
                }()
                let tint: Color = (isLive && harnessVm.peerChatLiveTailing) ? .green : (harnessVm.peerChatLiveTailing ? .accentColor : .secondary)
                Text(labelText)
                    .font(.caption2.bold())
                    .padding(.horizontal, 6)
                    .padding(.vertical, 2)
                    .background(tint.opacity(0.18))
                    .foregroundStyle(tint)
                    .clipShape(Capsule())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(harnessVm.peerChatLiveTailing ? "Pause live tailing" : "Resume live tailing")
        }
        .padding(.bottom, 4)
    }
}

private struct PeerChatTurnRow: View {
    let turn: HarnessPeerChatTurn

    private var isUser: Bool { turn.role.lowercased() == "user" }
    private var isSystem: Bool { turn.role.lowercased() == "system" }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(turn.role.capitalized + (turn.streaming ? " (streaming)" : ""))
                    .font(.caption2.bold())
                    .foregroundStyle(isUser ? .blue : .secondary)
                Spacer()
                if !turn.timestamp.isEmpty {
                    Text(String(turn.timestamp.prefix(19)).replacingOccurrences(of: "T", with: " "))
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
            }

            if !turn.thinking.isEmpty {
                DisclosureGroup("Thinking") {
                    Text(turn.thinking)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .textSelection(.enabled)
                        .padding(.top, 4)
                }
                .font(.caption.bold())
            }

            if !turn.content.isEmpty {
                FormattedChatMarkdownView(
                    text: turn.content,
                    font: .subheadline
                )
            }

            if !turn.toolUses.isEmpty {
                DisclosureGroup("\(turn.toolUses.count) tool call\(turn.toolUses.count == 1 ? "" : "s")") {
                    VStack(alignment: .leading, spacing: 6) {
                        ForEach(turn.toolUses) { tc in
                            let label = tc.displayName.isEmpty ? (tc.toolName.isEmpty ? tc.tool : tc.toolName) : tc.displayName
                            let badge: String = {
                                if tc.ok == false { return " [ERR]" }
                                if tc.ok == true { return " [OK]" }
                                return tc.status.isEmpty ? "" : " [\(tc.status)]"
                            }()
                            VStack(alignment: .leading, spacing: 2) {
                                Text("• \(label)\(badge)")
                                    .font(.system(.caption2, design: .monospaced))
                                if !tc.error.isEmpty {
                                    Text(tc.error)
                                        .font(.caption2)
                                        .foregroundStyle(.red)
                                } else if !tc.preview.isEmpty {
                                    Text(tc.preview)
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                        .lineLimit(4)
                                }
                            }
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.top, 4)
                }
                .font(.caption.bold())
            }
        }
        .padding(10)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(
            isUser
                ? Color.blue.opacity(0.12)
                : (isSystem ? Color.orange.opacity(0.10) : Color.secondary.opacity(0.12))
        )
        .clipShape(RoundedRectangle(cornerRadius: 10))
    }
}

private struct PeerRemoteComputerSheet: View {
    @EnvironmentObject var harnessVm: HarnessViewModel
    @State private var controlEnabled: Bool = false
    @State private var typeText: String = ""

    private var peerName: String { harnessVm.remoteComputerPeer ?? harnessVm.selectedPeerName }

    private var decodedImage: UIImage? {
        guard let b64 = harnessVm.remoteComputer?.imageBase64, !b64.isEmpty,
              let data = Data(base64Encoded: b64, options: .ignoreUnknownCharacters) else {
            return nil
        }
        return UIImage(data: data)
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    if let err = harnessVm.remoteComputerError, !err.isEmpty {
                        Text(err)
                            .font(.caption)
                            .foregroundStyle(.red)
                            .padding(10)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .background(Color.red.opacity(0.10))
                            .clipShape(RoundedRectangle(cornerRadius: 8))
                    }

                    if let resp = harnessVm.remoteComputer {
                        HStack {
                            Text(resp.backend.isEmpty ? "Remote Host" : resp.backend)
                                .font(.caption.bold())
                            if resp.screenWidth > 0 && resp.screenHeight > 0 {
                                Text("\(resp.screenWidth)×\(resp.screenHeight)")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            if resp.sandboxed {
                                Text("SANDBOX")
                                    .font(.caption2.bold())
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 2)
                                    .background(Color.green.opacity(0.2))
                                    .foregroundStyle(.green)
                                    .clipShape(Capsule())
                            }
                            Spacer()
                        }
                    }

                    Toggle("Tap-to-Click Control", isOn: $controlEnabled)
                        .font(.subheadline)

                    Group {
                        if let uiImage = decodedImage {
                            GeometryReader { geo in
                                Image(uiImage: uiImage)
                                    .resizable()
                                    .scaledToFit()
                                    .frame(width: geo.size.width, height: geo.size.height)
                                    .contentShape(Rectangle())
                                    .gesture(
                                        DragGesture(minimumDistance: 0)
                                            .onEnded { value in
                                                guard controlEnabled, geo.size.width > 0, geo.size.height > 0 else { return }
                                                let nx = Int(max(0, min(1000, (value.location.x / geo.size.width) * 1000)))
                                                let ny = Int(max(0, min(1000, (value.location.y / geo.size.height) * 1000)))
                                                Task {
                                                    await harnessVm.sendRemoteComputerAction(
                                                        peerName: peerName,
                                                        subAction: "click",
                                                        extra: ["x": nx, "y": ny, "coord_mode": "normalized-1000"]
                                                    )
                                                }
                                            }
                                    )
                            }
                            .frame(height: 280)
                        } else {
                            VStack(spacing: 8) {
                                if harnessVm.remoteComputerLoading {
                                    ProgressView()
                                }
                                Text(harnessVm.remoteComputerLoading ? "Capturing remote screen…" : "Tap Refresh to capture \(peerName).")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            .frame(maxWidth: .infinity)
                            .frame(height: 200)
                        }
                    }
                    .background(Color.secondary.opacity(0.08))
                    .clipShape(RoundedRectangle(cornerRadius: 10))
                }
                .padding(14)
            }
            .scrollDismissesKeyboard(.interactively)
            .safeAreaInset(edge: .bottom, spacing: 0) {
                if controlEnabled {
                    VStack(spacing: 8) {
                        Divider()
                        HStack(spacing: 8) {
                            TextField("Type text on \(peerName)…", text: $typeText)
                                .textFieldStyle(.roundedBorder)
                                .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                                .fixedSize(horizontal: false, vertical: true)
                                .layoutPriority(1)
                            Button("Type") {
                                let text = typeText
                                typeText = ""
                                Task {
                                    await harnessVm.sendRemoteComputerAction(
                                        peerName: peerName,
                                        subAction: "type",
                                        extra: ["text": text]
                                    )
                                }
                            }
                            .buttonStyle(.borderedProminent)
                            .disabled(typeText.isEmpty || harnessVm.remoteComputerLoading)
                        }
                        .padding(.horizontal, 14)

                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                Button("Enter") {
                                    Task { await harnessVm.sendRemoteComputerAction(peerName: peerName, subAction: "key", extra: ["key": "Return"]) }
                                }
                                Button("Tab") {
                                    Task { await harnessVm.sendRemoteComputerAction(peerName: peerName, subAction: "key", extra: ["key": "Tab"]) }
                                }
                                Button("Esc") {
                                    Task { await harnessVm.sendRemoteComputerAction(peerName: peerName, subAction: "key", extra: ["key": "Escape"]) }
                                }
                                Button("Backspace") {
                                    Task { await harnessVm.sendRemoteComputerAction(peerName: peerName, subAction: "key", extra: ["key": "BackSpace"]) }
                                }
                                Button("Scroll Up") {
                                    Task { await harnessVm.sendRemoteComputerAction(peerName: peerName, subAction: "scroll", extra: ["delta_y": -3]) }
                                }
                                Button("Scroll Down") {
                                    Task { await harnessVm.sendRemoteComputerAction(peerName: peerName, subAction: "scroll", extra: ["delta_y": 3]) }
                                }
                            }
                            .buttonStyle(.bordered)
                            .font(.caption)
                            .disabled(harnessVm.remoteComputerLoading)
                            .padding(.horizontal, 14)
                        }
                        .padding(.bottom, 10)
                    }
                    .background(Color(.systemBackground))
                    .fixedSize(horizontal: false, vertical: true)
                }
            }
            .navigationTitle("Remote Screen — \(peerName)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { harnessVm.closeRemoteComputer() }
                }
                ToolbarItem(placement: .primaryAction) {
                    Button {
                        Task { await harnessVm.refreshRemoteComputerScreenshot(peerName: peerName) }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .disabled(harnessVm.remoteComputerLoading)
                }
            }
        }
    }
}

private struct AddPeerSheet: View {
    let onAdd: (String, String, Int, String, String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var host = ""
    @State private var port = "7337"
    @State private var fingerprint = ""
    @State private var token = ""

    var body: some View {
        NavigationStack {
            Form {
                Section("Tailscale / LAN Peer Address") {
                    TextField("Peer name (e.g. workstation)", text: $name)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                        .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                    TextField("Host or Tailscale IP (e.g. fedora.tail883e56.ts.net)", text: $host)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                        .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                    TextField("Port (default 7337)", text: $port)
                        .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                        .keyboardType(.numberPad)
                }
                Section {
                    TextField("SHA-256 fingerprint (optional if discoverable)", text: $fingerprint)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                    SecureField("Pairing token (optional if discoverable)", text: $token)
                } header: {
                    Text("TLS Pinning (Optional)")
                } footer: {
                    Text("Connects directly over encrypted mTLS (works over Tailscale MagicDNS, 100.x.y.z IPs, or LAN). Leave fingerprint & token blank if your desktop peer has discovery enabled.")
                }
            }
            .scrollDismissesKeyboard(.interactively)
            .navigationTitle("Add Desktop Peer")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Add & Pair") {
                        onAdd(name, host, Int(port) ?? 7337, fingerprint, token)
                        dismiss()
                    }
                    .disabled(name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || host.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }
        }
    }
}
