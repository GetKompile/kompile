import SwiftUI

enum ChatSidebarScope: String, CaseIterable, Identifiable {
    case all
    case local
    case peers

    var id: String { rawValue }
}

private struct PeerChatGroupSection: Identifiable {
    let peerName: String
    let address: String
    let chats: [HarnessPeerChatSummary]
    let error: String?
    let isConnected: Bool

    var id: String { peerName }
}

private struct SidebarPageSlice<Item> {
    let items: [Item]
    let page: Int
    let totalPages: Int
    let totalItems: Int
    let startIndex: Int
    let endIndex: Int

    var hasPrev: Bool { page > 1 }
    var hasNext: Bool { page < totalPages }

    static func slice(_ all: [Item], page: Int, pageSize: Int = 10) -> SidebarPageSlice<Item> {
        let safeSize = max(pageSize, 1)
        let total = all.count
        guard total > 0 else {
            return SidebarPageSlice(items: [], page: 1, totalPages: 1, totalItems: 0, startIndex: 0, endIndex: 0)
        }
        let totalPages = ((total - 1) / safeSize) + 1
        let clampedPage = min(max(page, 1), totalPages)
        let start = (clampedPage - 1) * safeSize
        let end = min(start + safeSize, total)
        return SidebarPageSlice(
            items: Array(all[start..<end]),
            page: clampedPage,
            totalPages: totalPages,
            totalItems: total,
            startIndex: start + 1,
            endIndex: end
        )
    }
}

/// Slide-out Conversations sidebar mirroring the Kompile Web App's left chat browser:
/// New Chat, live local + server-backed search across paired peers, collapsible On This Device
/// and per-peer menus, inline session rename/clear/delete, and per-section pagination.
struct ChatHistorySidebarView: View {
    private static let pageSize = 10

    @EnvironmentObject var harnessVm: HarnessViewModel
    @Binding var isPresented: Bool
    var showCloseButton: Bool = true
    var onSessionActivated: () -> Void = {}
    var onOpenPeerChat: (HarnessPeerChatSummary) -> Void
    var onOpenPeersTab: () -> Void

    @State private var searchQuery: String = ""
    @State private var editingSessionId: String? = nil
    @State private var editingTitle: String = ""
    @State private var localExpanded: Bool = true
    @State private var localPage: Int = 1
    @State private var expandedPeers: Set<String> = []
    @State private var hasAutoExpandedDefaultPeer: Bool = false
    @State private var peerPages: [String: Int] = [:]
    @State private var searchTask: Task<Void, Never>? = nil

    private var isSearching: Bool {
        !searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    private var canLoadMorePeerChats: Bool {
        harnessVm.peerChats.count < harnessVm.peerChatsTotal && harnessVm.peerChatsLimit < 200
    }

    private var filteredLocalSessions: [HarnessSessionSummary] {
        let q = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if q.isEmpty { return harnessVm.sessions }
        return harnessVm.sessions.filter { s in
            s.title.lowercased().contains(q)
                || s.id.lowercased().contains(q)
                || s.updatedAt.lowercased().contains(q)
        }
    }

    private var peerGroups: [PeerChatGroupSection] {
        let q = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let filteredChats = harnessVm.peerChats.filter { chat in
            if q.isEmpty { return true }
            return chat.title.lowercased().contains(q)
                || chat.peer.lowercased().contains(q)
                || chat.projectName.lowercased().contains(q)
                || chat.source.lowercased().contains(q)
                || chat.sourceDisplayName.lowercased().contains(q)
                || chat.sessionId.lowercased().contains(q)
        }

        var orderedNames: [String] = []
        var addressByPeer: [String: String] = [:]
        var chatsByPeer: [String: [HarnessPeerChatSummary]] = [:]

        for peer in harnessVm.peers {
            orderedNames.append(peer.name)
            addressByPeer[peer.name] = peer.address
            chatsByPeer[peer.name] = []
        }

        for chat in filteredChats {
            let key = chat.peer.isEmpty ? "peer" : chat.peer
            if let existing = orderedNames.first(where: { $0.caseInsensitiveCompare(key) == .orderedSame }) {
                chatsByPeer[existing, default: []].append(chat)
            } else {
                orderedNames.append(key)
                chatsByPeer[key, default: []].append(chat)
            }
        }

        let groups: [PeerChatGroupSection] = orderedNames.compactMap { peerName in
            let chats = (chatsByPeer[peerName] ?? []).sorted { $0.lastModifiedMillis > $1.lastModifiedMillis }
            let matchedError = harnessVm.peerChatsErrors.first { err in
                err.lowercased().hasPrefix("\(peerName.lowercased()):") || err.localizedCaseInsensitiveContains(peerName)
            }
            if !q.isEmpty && chats.isEmpty && !peerName.lowercased().contains(q) {
                return nil
            }
            let connected = !chats.isEmpty || (matchedError == nil && harnessVm.peerChats.contains {
                $0.peer.caseInsensitiveCompare(peerName) == .orderedSame
            })
            return PeerChatGroupSection(
                peerName: peerName,
                address: addressByPeer[peerName] ?? "",
                chats: chats,
                error: matchedError,
                isConnected: connected
            )
        }

        return groups.sorted { lhs, rhs in
            if lhs.chats.isEmpty != rhs.chats.isEmpty {
                return !lhs.chats.isEmpty
            }
            let lTime = lhs.chats.first?.lastModifiedMillis ?? 0
            let rTime = rhs.chats.first?.lastModifiedMillis ?? 0
            if lTime != rTime {
                return lTime > rTime
            }
            if (lhs.error != nil) != (rhs.error != nil) {
                return lhs.error == nil
            }
            return lhs.peerName.localizedCaseInsensitiveCompare(rhs.peerName) == .orderedAscending
        }
    }

    var body: some View {
        let localSlice = SidebarPageSlice.slice(filteredLocalSessions, page: localPage, pageSize: Self.pageSize)
        let groups = peerGroups

        VStack(spacing: 0) {
            // Header
            HStack(spacing: 8) {
                Text("Conversations")
                    .font(.headline)
                Spacer()
                Button {
                    withAnimation(.spring(response: 0.28, dampingFraction: 0.88)) {
                        isPresented = false
                    }
                    harnessVm.showOpenByIdPrompt = true
                } label: {
                    Image(systemName: "link")
                }
                .accessibilityLabel("Open chat by ID or link")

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

            // Live local + server-backed search bar
            HStack(spacing: 6) {
                Image(systemName: "magnifyingglass")
                    .foregroundStyle(.secondary)
                    .font(.caption)
                TextField("Search chats & peers…", text: $searchQuery)
                    .textFieldStyle(.plain)
                    .font(.subheadline)
                    .submitLabel(.search)
                    .onSubmit {
                        triggerRemoteSearch(immediate: true)
                    }
                if harnessVm.peerChatsLoading && isSearching {
                    ProgressView()
                        .controlSize(.mini)
                }
                if !searchQuery.isEmpty {
                    Button {
                        searchQuery = ""
                        triggerRemoteSearch(immediate: true)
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
            .padding(.bottom, 10)

            Divider()

            // Scrollable collapsible sections + paginated conversation lists
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 8) {
                    // Collapsible "On This Device" section
                    let showLocalExpanded = isSearching || localExpanded
                    collapsibleGroupHeader(
                        title: "On this device",
                        subtitle: nil,
                        countLabel: "\(filteredLocalSessions.count)",
                        expanded: showLocalExpanded,
                        connected: true
                    ) {
                        withAnimation(.easeInOut(duration: 0.18)) {
                            localExpanded.toggle()
                        }
                    }

                    if showLocalExpanded {
                        if localSlice.items.isEmpty {
                            Text(isSearching
                                 ? "No local conversations match \"\(searchQuery.trimmingCharacters(in: .whitespacesAndNewlines))\"."
                                 : "No saved conversations on this device yet.")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .padding(.horizontal, 8)
                                .padding(.vertical, 4)
                        } else {
                            ForEach(localSlice.items) { session in
                                localSessionRow(session)
                            }
                            if localSlice.totalPages > 1 {
                                paginationBar(
                                    page: localSlice,
                                    showLoadMore: false,
                                    onPrev: { localPage = max(1, localSlice.page - 1) },
                                    onNext: { localPage = min(localSlice.totalPages, localSlice.page + 1) },
                                    onLoadMore: {}
                                )
                            }
                        }
                    }

                    // Paired peers collapsible menus
                    sectionHeader(
                        "Paired peers",
                        countLabel: harnessVm.peerChatsTotal > harnessVm.peerChats.count
                            ? "\(harnessVm.peerChats.count)/\(harnessVm.peerChatsTotal)"
                            : "\(harnessVm.peerChats.count)"
                    )
                    .padding(.top, 6)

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
                        .padding(.horizontal, 6)
                        .padding(.vertical, 6)
                    } else if groups.isEmpty && isSearching {
                        Text(harnessVm.peerChatsLoading
                             ? "Searching paired peers for \"\(searchQuery.trimmingCharacters(in: .whitespacesAndNewlines))\"…"
                             : "No peer conversations match \"\(searchQuery.trimmingCharacters(in: .whitespacesAndNewlines))\".")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 6)
                    } else {
                        ForEach(groups) { group in
                            let isExpanded = isSearching
                                ? !group.chats.isEmpty
                                : expandedPeers.contains(group.peerName)
                            let currentPage = peerPages[group.peerName] ?? 1
                            let pageSlice = SidebarPageSlice.slice(group.chats, page: currentPage, pageSize: Self.pageSize)
                            let badge: String = {
                                if !group.chats.isEmpty { return "\(group.chats.count)" }
                                if harnessVm.peerChatsLoading { return "…" }
                                if group.error != nil { return "offline" }
                                return "0"
                            }()

                            collapsibleGroupHeader(
                                title: group.peerName,
                                subtitle: isExpanded || group.address.isEmpty ? nil : group.address,
                                countLabel: badge,
                                expanded: isExpanded,
                                connected: group.isConnected
                            ) {
                                withAnimation(.easeInOut(duration: 0.18)) {
                                    if expandedPeers.contains(group.peerName) {
                                        expandedPeers.remove(group.peerName)
                                    } else {
                                        expandedPeers.insert(group.peerName)
                                        if group.chats.isEmpty && !harnessVm.peerChatsLoading {
                                            Task {
                                                await harnessVm.refreshPeerChats(
                                                    peerName: group.peerName,
                                                    query: searchQuery
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            if isExpanded {
                                if pageSlice.items.isEmpty {
                                    HStack {
                                        Text(harnessVm.peerChatsLoading
                                             ? "Connecting to \(group.peerName)…"
                                             : (group.error != nil
                                                ? "Unreachable (\(group.error!))"
                                                : "No chats returned from this peer."))
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                            .lineLimit(2)
                                        Spacer()
                                        if !harnessVm.peerChatsLoading {
                                            Button("Retry") {
                                                Task {
                                                    await harnessVm.refreshPeerChats(
                                                        peerName: group.peerName,
                                                        query: searchQuery
                                                    )
                                                }
                                            }
                                            .font(.caption)
                                        }
                                    }
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 4)
                                } else {
                                    ForEach(pageSlice.items) { chat in
                                        peerChatRow(chat)
                                    }
                                    let showLoadMore = canLoadMorePeerChats && !pageSlice.hasNext
                                    if pageSlice.totalPages > 1 || showLoadMore {
                                        paginationBar(
                                            page: pageSlice,
                                            showLoadMore: showLoadMore,
                                            onPrev: {
                                                peerPages[group.peerName] = max(1, pageSlice.page - 1)
                                            },
                                            onNext: {
                                                peerPages[group.peerName] = min(pageSlice.totalPages, pageSlice.page + 1)
                                            },
                                            onLoadMore: {
                                                Task { await harnessVm.loadMorePeerChats() }
                                            }
                                        )
                                    }
                                }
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
            autoExpandConnectedPeerIfNeeded()
            Task {
                await harnessVm.ensurePeersAndChatsLoaded(forcePeerRefresh: harnessVm.peerChats.isEmpty)
                autoExpandConnectedPeerIfNeeded()
            }
        }
        .task(id: isPresented) {
            guard isPresented else { return }
            while !Task.isCancelled && isPresented {
                try? await Task.sleep(nanoseconds: 8_000_000_000)
                if Task.isCancelled || !isPresented || harnessVm.peers.isEmpty { break }
                await harnessVm.refreshPeerChats(
                    peerName: "all",
                    query: searchQuery.trimmingCharacters(in: .whitespacesAndNewlines),
                    silent: true
                )
            }
        }
        .onChange(of: harnessVm.peerChats.count) { _ in
            autoExpandConnectedPeerIfNeeded()
        }
        .onChange(of: searchQuery) { _ in
            localPage = 1
            peerPages.removeAll()
            triggerRemoteSearch(immediate: false)
        }
    }

    private func autoExpandConnectedPeerIfNeeded() {
        guard !hasAutoExpandedDefaultPeer else { return }
        if let firstConnected = peerGroups.first(where: { !$0.chats.isEmpty }) {
            expandedPeers.insert(firstConnected.peerName)
            hasAutoExpandedDefaultPeer = true
        }
    }

    private func triggerRemoteSearch(immediate: Bool) {
        searchTask?.cancel()
        guard !harnessVm.peers.isEmpty else { return }
        let query = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        searchTask = Task {
            if !immediate {
                try? await Task.sleep(nanoseconds: 350_000_000)
                if Task.isCancelled { return }
            }
            await harnessVm.searchPeerChats(query: query)
        }
    }

    private func refreshAll() {
        Task {
            await harnessVm.refreshSessions()
            if harnessVm.peers.isEmpty {
                await harnessVm.ensurePeersAndChatsLoaded(forcePeerRefresh: true)
            } else {
                await harnessVm.refreshPeerChats(peerName: "all", query: searchQuery)
            }
            autoExpandConnectedPeerIfNeeded()
        }
    }

    @ViewBuilder
    private func sectionHeader(_ title: String, countLabel: String) -> some View {
        HStack {
            Text(title.uppercased())
                .font(.caption2.weight(.semibold))
                .foregroundStyle(.secondary)
            Spacer()
            Text(countLabel)
                .font(.caption2)
                .foregroundStyle(.secondary)
        }
        .padding(.horizontal, 4)
        .padding(.top, 2)
    }

    @ViewBuilder
    private func collapsibleGroupHeader(
        title: String,
        subtitle: String?,
        countLabel: String,
        expanded: Bool,
        connected: Bool,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            HStack(spacing: 8) {
                Circle()
                    .fill(connected ? Color.accentColor : Color.secondary.opacity(0.45))
                    .frame(width: 8, height: 8)
                VStack(alignment: .leading, spacing: 1) {
                    Text(title)
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(.primary)
                        .lineLimit(1)
                    if let subtitle, !subtitle.isEmpty {
                        Text(subtitle)
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                }
                Spacer()
                Text(countLabel)
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .padding(.horizontal, 7)
                    .padding(.vertical, 2)
                    .background(Color(.systemBackground))
                    .clipShape(Capsule())
                Image(systemName: expanded ? "chevron.up" : "chevron.down")
                    .font(.caption2.weight(.semibold))
                    .foregroundStyle(.secondary)
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 9)
            .background(Color(.secondarySystemBackground).opacity(expanded ? 1.0 : 0.65))
            .clipShape(RoundedRectangle(cornerRadius: 10))
        }
        .buttonStyle(.plain)
    }

    @ViewBuilder
    private func paginationBar<Item>(
        page: SidebarPageSlice<Item>,
        showLoadMore: Bool,
        onPrev: @escaping () -> Void,
        onNext: @escaping () -> Void,
        onLoadMore: @escaping () -> Void
    ) -> some View {
        VStack(spacing: 6) {
            if page.totalPages > 1 {
                HStack {
                    Button(action: onPrev) {
                        Label("Prev", systemImage: "chevron.left")
                            .font(.caption)
                    }
                    .disabled(!page.hasPrev)

                    Spacer()

                    Text("\(page.startIndex)–\(page.endIndex) of \(page.totalItems) · \(page.page)/\(page.totalPages)")
                        .font(.caption2)
                        .foregroundStyle(.secondary)

                    Spacer()

                    Button(action: onNext) {
                        HStack(spacing: 3) {
                            Text("Next")
                            Image(systemName: "chevron.right")
                        }
                        .font(.caption)
                    }
                    .disabled(!page.hasNext)
                }
                .padding(.horizontal, 6)
                .padding(.vertical, 2)
            }
            if showLoadMore {
                Button(action: onLoadMore) {
                    Text(harnessVm.peerChatsLoading ? "Loading more…" : "Load more from peer…")
                        .font(.caption)
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.bordered)
                .disabled(harnessVm.peerChatsLoading)
            }
        }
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
                    ShareLink(item: ChatDeepLink.buildDeepLink(chatId: session.id)) {
                        Label("Share", systemImage: "square.and.arrow.up")
                            .font(.caption2)
                    }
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
        VStack(alignment: .leading, spacing: 4) {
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
                        chat.sourceDisplayName.isEmpty ? chat.source : chat.sourceDisplayName,
                        chat.projectName
                    ].filter { !$0.isEmpty }
                    Text(metaParts.joined(separator: " · "))
                        .font(.caption2)
                        .foregroundStyle(Color.accentColor)
                        .lineLimit(1)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .buttonStyle(.plain)

            HStack {
                if chat.messageCount > 0 {
                    Text("\(chat.messageCount) turns")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                ShareLink(
                    item: ChatDeepLink.buildDeepLink(
                        chatId: chat.sessionId,
                        peer: chat.peer,
                        source: chat.source
                    )
                ) {
                    Image(systemName: "square.and.arrow.up")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
                .buttonStyle(.plain)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(10)
        .background(Color(.secondarySystemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 10))
    }
}
