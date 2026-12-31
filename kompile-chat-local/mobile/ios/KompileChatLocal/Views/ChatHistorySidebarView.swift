import SwiftUI

enum ChatSidebarScope: String, CaseIterable, Identifiable {
    case all
    case local
    case peers

    var id: String { rawValue }
}

/// Slide-out Conversations sidebar mirroring the Kompile Web App's left chat browser:
/// New Chat, instant search across local & paired-peer chats, scope/peer filters,
/// inline session rename/clear/delete, and direct browsing + resuming of peer chats.
struct ChatHistorySidebarView: View {
    @EnvironmentObject var harnessVm: HarnessViewModel
    @Binding var isPresented: Bool
    var showCloseButton: Bool = true
    var onSessionActivated: () -> Void = {}
    var onOpenPeerChat: (HarnessPeerChatSummary) -> Void
    var onOpenPeersTab: () -> Void

    @State private var searchQuery: String = ""
    @State private var scope: ChatSidebarScope = .all
    @State private var selectedPeer: String = "all"
    @State private var editingSessionId: String? = nil
    @State private var editingTitle: String = ""

    private var filteredLocalSessions: [HarnessSessionSummary] {
        guard scope != .peers else { return [] }
        let q = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if q.isEmpty { return harnessVm.sessions }
        return harnessVm.sessions.filter { s in
            s.title.lowercased().contains(q)
                || s.id.lowercased().contains(q)
                || s.updatedAt.lowercased().contains(q)
        }
    }

    private var filteredPeerChats: [HarnessPeerChatSummary] {
        guard scope != .local else { return [] }
        let q = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let peerFilter = selectedPeer.trimmingCharacters(in: .whitespacesAndNewlines)
        return harnessVm.peerChats.filter { chat in
            let peerOk = peerFilter.isEmpty
                || peerFilter.caseInsensitiveCompare("all") == .orderedSame
                || chat.peer.caseInsensitiveCompare(peerFilter) == .orderedSame
            guard peerOk else { return false }
            if q.isEmpty { return true }
            return chat.title.lowercased().contains(q)
                || chat.peer.lowercased().contains(q)
                || chat.projectName.lowercased().contains(q)
                || chat.source.lowercased().contains(q)
                || chat.sourceDisplayName.lowercased().contains(q)
                || chat.sessionId.lowercased().contains(q)
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            // Header
            HStack(spacing: 8) {
                Text("Conversations")
                    .font(.headline)
                Spacer()
                Button {
                    refreshAll()
                } label: {
                    if harnessVm.peerChatsLoading {
                        ProgressView()
                            .controlSize(.small)
                    } else {
                        Image(systemName: "arrow.clockwise")
                    }
                }
                .disabled(harnessVm.peerChatsLoading)
                .accessibilityLabel("Refresh conversations")

                if showCloseButton {
                    Button {
                        withAnimation(.spring(response: 0.28, dampingFraction: 0.88)) {
                            isPresented = false
                        }
                    } label: {
                        Image(systemName: "xmark")
                    }
                    .accessibilityLabel("Close sidebar")
                }
            }
            .padding(.horizontal, 16)
            .padding(.top, 14)
            .padding(.bottom, 10)

            // Primary "+ New conversation" button
            Button {
                editingSessionId = nil
                Task {
                    await harnessVm.createSession(title: "New Chat")
                    withAnimation(.spring(response: 0.28, dampingFraction: 0.88)) {
                        isPresented = false
                    }
                    onSessionActivated()
                }
            } label: {
                Label("New conversation", systemImage: "plus")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .padding(.horizontal, 16)

            // Search bar
            HStack(spacing: 6) {
                Image(systemName: "magnifyingglass")
                    .foregroundStyle(.secondary)
                    .font(.caption)
                TextField("Search chats…", text: $searchQuery)
                    .textFieldStyle(.plain)
                    .font(.subheadline)
                if !searchQuery.isEmpty {
                    Button {
                        searchQuery = ""
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .foregroundStyle(.secondary)
                            .font(.caption)
                    }
                }
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 8)
            .background(Color(.tertiarySystemFill))
            .clipShape(RoundedRectangle(cornerRadius: 8))
            .padding(.horizontal, 16)
            .padding(.top, 10)

            // Scope & per-peer filter chips
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 6) {
                    filterChip("All", selected: scope == .all && selectedPeer == "all") {
                        scope = .all
                        selectedPeer = "all"
                    }
                    filterChip("On Device (\(harnessVm.sessions.count))", selected: scope == .local) {
                        scope = .local
                        selectedPeer = "all"
                    }
                    filterChip("Peers (\(harnessVm.peerChats.count))", selected: scope == .peers && selectedPeer == "all") {
                        scope = .peers
                        selectedPeer = "all"
                        if harnessVm.peerChats.isEmpty && !harnessVm.peers.isEmpty && !harnessVm.peerChatsLoading {
                            Task { await harnessVm.refreshPeerChats(peerName: nil) }
                        }
                    }
                    ForEach(harnessVm.peers) { peer in
                        filterChip(peer.name, selected: scope != .local && selectedPeer == peer.name) {
                            scope = .peers
                            selectedPeer = peer.name
                            if !harnessVm.peerChats.contains(where: { $0.peer.caseInsensitiveCompare(peer.name) == .orderedSame }) && !harnessVm.peerChatsLoading {
                                Task { await harnessVm.refreshPeerChats(peerName: peer.name) }
                            }
                        }
                    }
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 8)
            }

            Divider()

            // Scrollable conversations list
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 8) {
                    if scope != .peers {
                        sectionHeader("On this device", count: filteredLocalSessions.count)

                        if filteredLocalSessions.isEmpty {
                            Text(searchQuery.isEmpty
                                 ? "No saved conversations on this device yet."
                                 : "No local conversations match \"\(searchQuery)\".")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .padding(.horizontal, 4)
                                .padding(.vertical, 6)
                        } else {
                            ForEach(filteredLocalSessions) { session in
                                localSessionRow(session)
                            }
                        }
                    }

                    if scope != .local {
                        sectionHeader(
                            selectedPeer == "all" ? "Paired peers" : "Peer · \(selectedPeer)",
                            count: filteredPeerChats.count
                        )
                        .padding(.top, scope == .all ? 6 : 0)

                        if !harnessVm.peerChatsErrors.isEmpty && filteredPeerChats.isEmpty {
                            Text(harnessVm.peerChatsErrors.joined(separator: "\n"))
                                .font(.caption2)
                                .foregroundStyle(.red)
                                .padding(.horizontal, 4)
                        }

                        if harnessVm.peers.isEmpty {
                            VStack(alignment: .leading, spacing: 6) {
                                Text("Pair a desktop or workstation peer to browse and continue its chats here.")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                Button {
                                    isPresented = false
                                    onOpenPeersTab()
                                } label: {
                                    Label("Pair a Peer", systemImage: "network")
                                        .font(.caption)
                                }
                                .buttonStyle(.bordered)
                            }
                            .padding(.horizontal, 4)
                            .padding(.vertical, 6)
                        } else if filteredPeerChats.isEmpty {
                            Text(harnessVm.peerChatsLoading
                                 ? "Connecting to paired peers…"
                                 : (searchQuery.isEmpty
                                    ? "No conversations returned from connected peers yet. Tap refresh to retry."
                                    : "No peer conversations match \"\(searchQuery)\"."))
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .padding(.horizontal, 4)
                                .padding(.vertical, 6)
                        } else {
                            ForEach(filteredPeerChats) { chat in
                                peerChatRow(chat)
                            }
                            if !harnessVm.peerChatsErrors.isEmpty {
                                Text("Some peers offline: \(harnessVm.peerChatsErrors.joined(separator: " · "))")
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                                    .padding(.horizontal, 4)
                                    .padding(.top, 2)
                            }
                        }
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 10)
            }
            .scrollDismissesKeyboard(.interactively)

            Divider()

            // Footer link to Peers & Models tab
            Button {
                withAnimation(.spring(response: 0.28, dampingFraction: 0.88)) {
                    isPresented = false
                }
                onOpenPeersTab()
            } label: {
                HStack(spacing: 8) {
                    Image(systemName: "network")
                    Text("Manage Peers & Models")
                        .font(.subheadline.weight(.medium))
                    Spacer()
                    Image(systemName: "chevron.right")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 12)
            }
        }
        .background(Color(.systemBackground))
        .onAppear {
            Task {
                await harnessVm.ensurePeersAndChatsLoaded(forcePeerRefresh: harnessVm.peerChats.isEmpty)
            }
        }
    }

    private func refreshAll() {
        Task {
            await harnessVm.refreshSessions()
            if harnessVm.peers.isEmpty {
                await harnessVm.ensurePeersAndChatsLoaded(forcePeerRefresh: true)
            } else {
                let targetPeer = selectedPeer == "all" ? "all" : selectedPeer
                await harnessVm.refreshPeerChats(peerName: targetPeer, query: searchQuery)
            }
        }
    }

    @ViewBuilder
    private func filterChip(_ title: String, selected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .font(.caption.weight(selected ? .semibold : .regular))
                .lineLimit(1)
                .padding(.horizontal, 10)
                .padding(.vertical, 5)
                .background(selected ? Color.accentColor : Color(.secondarySystemFill))
                .foregroundStyle(selected ? .white : .primary)
                .clipShape(Capsule())
        }
        .buttonStyle(.plain)
    }

    @ViewBuilder
    private func sectionHeader(_ title: String, count: Int) -> some View {
        HStack {
            Text(title.uppercased())
                .font(.caption2.weight(.semibold))
                .foregroundStyle(.secondary)
            Spacer()
            Text("\(count)")
                .font(.caption2)
                .foregroundStyle(.secondary)
        }
        .padding(.horizontal, 4)
        .padding(.top, 2)
    }

    @ViewBuilder
    private func localSessionRow(_ session: HarnessSessionSummary) -> some View {
        let isActive = session.id == harnessVm.activeSessionId
        let isEditing = editingSessionId == session.id

        VStack(alignment: .leading, spacing: 6) {
            if isEditing {
                HStack(spacing: 6) {
                    TextField("Conversation name", text: $editingTitle)
                        .textFieldStyle(.roundedBorder)
                        .font(.subheadline)
                    Button {
                        let next = editingTitle.trimmingCharacters(in: .whitespacesAndNewlines)
                        editingSessionId = nil
                        if !next.isEmpty {
                            Task { await harnessVm.renameSession(sessionId: session.id, title: next) }
                        }
                    } label: {
                        Image(systemName: "checkmark.circle.fill")
                    }
                    Button {
                        editingSessionId = nil
                    } label: {
                        Image(systemName: "xmark.circle")
                    }
                }
            } else {
                Button {
                    Task {
                        await harnessVm.selectSession(session.id)
                        withAnimation(.spring(response: 0.28, dampingFraction: 0.88)) {
                            isPresented = false
                        }
                        onSessionActivated()
                    }
                } label: {
                    VStack(alignment: .leading, spacing: 3) {
                        HStack(spacing: 6) {
                            Image(systemName: "bubble.left.fill")
                                .font(.caption2)
                                .foregroundStyle(isActive ? Color.accentColor : .secondary)
                            Text(session.title.isEmpty ? session.id : session.title)
                                .font(.subheadline.weight(isActive ? .semibold : .medium))
                                .foregroundStyle(.primary)
                                .lineLimit(1)
                            Spacer()
                            if isActive {
                                Text("ACTIVE")
                                    .font(.caption2.bold())
                                    .padding(.horizontal, 5)
                                    .padding(.vertical, 1)
                                    .background(Color.accentColor)
                                    .foregroundStyle(.white)
                                    .clipShape(RoundedRectangle(cornerRadius: 4))
                            }
                        }
                        HStack {
                            Text("\(session.messageCount) msgs • \(session.updatedAt)")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                            Spacer()
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .buttonStyle(.plain)

                HStack(spacing: 12) {
                    Button {
                        editingSessionId = session.id
                        editingTitle = session.title
                    } label: {
                        Label("Rename", systemImage: "pencil")
                            .font(.caption2)
                    }
                    Button {
                        Task { await harnessVm.clearSessionContext(sessionId: session.id) }
                    } label: {
                        Label("Clear", systemImage: "eraser")
                            .font(.caption2)
                    }
                    Spacer()
                    Button(role: .destructive) {
                        Task { await harnessVm.deleteSession(sessionId: session.id) }
                    } label: {
                        Image(systemName: "trash")
                            .font(.caption2)
                    }
                }
                .buttonStyle(.plain)
                .foregroundStyle(.secondary)
            }
        }
        .padding(10)
        .background(isActive ? Color.accentColor.opacity(0.14) : Color(.secondarySystemBackground))
        .overlay(
            RoundedRectangle(cornerRadius: 10)
                .stroke(isActive ? Color.accentColor.opacity(0.55) : Color.clear, lineWidth: 1)
        )
        .clipShape(RoundedRectangle(cornerRadius: 10))
    }

    @ViewBuilder
    private func peerChatRow(_ chat: HarnessPeerChatSummary) -> some View {
        Button {
            onOpenPeerChat(chat)
        } label: {
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Text(chat.title.isEmpty ? chat.sessionId : chat.title)
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(.primary)
                        .lineLimit(1)
                    Spacer()
                    if chat.liveActive {
                        Text("LIVE")
                            .font(.caption2.bold())
                            .padding(.horizontal, 5)
                            .padding(.vertical, 1)
                            .background(Color.accentColor)
                            .foregroundStyle(.white)
                            .clipShape(RoundedRectangle(cornerRadius: 4))
                    }
                }
                let metaParts = [
                    chat.peer,
                    chat.sourceDisplayName.isEmpty ? chat.source : chat.sourceDisplayName,
                    chat.projectName
                ].filter { !$0.isEmpty }
                Text(metaParts.joined(separator: " · "))
                    .font(.caption2)
                    .foregroundStyle(Color.accentColor)
                    .lineLimit(1)
                if chat.messageCount > 0 {
                    Text("\(chat.messageCount) turns")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(10)
            .background(Color(.secondarySystemBackground))
            .clipShape(RoundedRectangle(cornerRadius: 10))
        }
        .buttonStyle(.plain)
    }
}
