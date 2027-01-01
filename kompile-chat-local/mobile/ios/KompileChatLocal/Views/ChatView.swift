import SwiftUI
import UniformTypeIdentifiers

/// Main chat screen supporting both on-device SDX local inference and the embedded
/// Kompile Mobile Harness (`kmh_*` C ABI) with full web-harness controls:
/// slash-command autocomplete, sessions (create/rename/clear-context/delete),
/// plan mode, thinking level, context budget + manual compaction, attachments,
/// Session Config & Safety sheet, and Session Insights sheet.
struct ChatView: View {

    @EnvironmentObject var appSettings: AppSettings
    @EnvironmentObject var inferenceRouter: InferenceRouter
    @EnvironmentObject var graphReasoningService: GraphReasoningService
    @EnvironmentObject var harnessVm: HarnessViewModel

    // MARK: - Local SDX State
    @State private var messages: [ChatMessage] = []
    @State private var toolRoundsByTurn: [UUID: [ToolRound]] = [:]
    @State private var inputText: String = ""
    @State private var isGenerating: Bool = false
    @State private var localGenerationStartedAt: Date? = nil
    @State private var errorMessage: String? = nil
    @State private var chatEngine: ChatEngine? = nil

    // MARK: - Harness Sheets & Pickers
    @State private var showSessionConfig = false
    @State private var showChatSidebar = false
    @State private var showPeerChatSheet = false
    @State private var showSessionInsights = false
    @State private var showAttachmentImporter = false
    @FocusState private var isInputFocused: Bool

    private var useHarnessRoute: Bool {
        !harnessVm.activeConfig.isLocalRoute || inputText.trimmingCharacters(in: .whitespaces).hasPrefix("/")
    }

    private var slashSuggestions: [HarnessSlashCommand] {
        harnessVm.matchingSlashCommands(for: inputText)
    }

    var body: some View {
        ZStack(alignment: .leading) {
            NavigationStack {
                VStack(spacing: 0) {
                    harnessControlBar

                    LocalModelLoadBannerView(
                        sdxService: inferenceRouter.sdxService,
                        isGenerating: isGenerating
                    )

                    if graphReasoningService.isLoaded, let overview = graphReasoningService.overviewSummary {
                        graphBannerView(overview: overview)
                    }

                    if harnessVm.activeConfig.isPeerRoute && harnessVm.activeConfig.model.isEmpty {
                        HStack(spacing: 8) {
                            Image(systemName: "exclamationmark.triangle.fill")
                                .foregroundStyle(.orange)
                            Text("Pick a peer model (<peer>/<model>) before chatting via Kompile Peer.")
                                .font(.caption)
                            Spacer()
                            Button("Pick Model") {
                                harnessVm.showPeersSheet = true
                            }
                            .buttonStyle(.borderedProminent)
                            .font(.caption)
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                        .background(Color.orange.opacity(0.12))
                    }

                    if let err = errorMessage ?? harnessVm.errorBanner {
                        errorBannerView(message: err)
                    }

                    messageListView
                }
                .safeAreaInset(edge: .bottom, spacing: 0) {
                    composerBarView
                }
                .toolbar(isInputFocused ? .hidden : .visible, for: .tabBar)
                .navigationTitle("Kompile Chat")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .navigationBarLeading) {
                        HStack(spacing: 6) {
                            Button {
                                isInputFocused = false
                                withAnimation(.spring(response: 0.28, dampingFraction: 0.88)) {
                                    showChatSidebar.toggle()
                                }
                            } label: {
                                Image(systemName: "sidebar.left")
                            }
                            .accessibilityLabel("Open chat sidebar")
                            routeBadgeView
                        }
                    }
                    ToolbarItem(placement: .navigationBarTrailing) {
                        Menu {
                            let chatLink = ChatDeepLink.buildDeepLink(chatId: harnessVm.activeSessionId)
                            ShareLink(item: chatLink) {
                                Label("Share Chat Link", systemImage: "square.and.arrow.up")
                            }
                            Button {
                                UIPasteboard.general.string = chatLink
                                harnessVm.statusBanner = "Copied chat link"
                            } label: {
                                Label("Copy Chat Link", systemImage: "link")
                            }
                            Button {
                                UIPasteboard.general.string = harnessVm.activeSessionId
                                harnessVm.statusBanner = "Copied chat ID (\(harnessVm.activeSessionId))"
                            } label: {
                                Label("Copy Chat ID", systemImage: "doc.on.doc")
                            }
                            Button {
                                harnessVm.showOpenByIdPrompt = true
                            } label: {
                                Label("Open Chat by ID or Link…", systemImage: "arrow.up.forward.app")
                            }
                            Divider()
                            Button(role: .destructive) {
                                clearHistory()
                            } label: {
                                Label("Clear Chat", systemImage: "trash")
                            }
                            .disabled((messages.isEmpty && harnessVm.harnessMessages.isEmpty) || isGenerating || harnessVm.isStreamingTurn)
                        } label: {
                            Image(systemName: "ellipsis.circle")
                        }
                        .accessibilityLabel("Chat actions")
                    }
                    ToolbarItemGroup(placement: .keyboard) {
                        Spacer()
                        Button("Done") {
                            isInputFocused = false
                        }
                    }
                }
            }

            if showChatSidebar {
                Color.black.opacity(0.38)
                    .ignoresSafeArea()
                    .onTapGesture {
                        withAnimation(.spring(response: 0.28, dampingFraction: 0.88)) {
                            showChatSidebar = false
                        }
                    }
                    .transition(.opacity)
                    .zIndex(1)

                ChatHistorySidebarView(
                    isPresented: $showChatSidebar,
                    onOpenPeerChat: { chat in
                        withAnimation(.spring(response: 0.28, dampingFraction: 0.88)) {
                            showChatSidebar = false
                        }
                        showPeerChatSheet = true
                        Task { await harnessVm.openPeerChat(chat) }
                    },
                    onOpenPeersTab: {
                        harnessVm.showPeersSheet = true
                    }
                )
                .frame(maxWidth: 320)
                .shadow(color: .black.opacity(0.25), radius: 12, x: 4, y: 0)
                .gesture(
                    DragGesture(minimumDistance: 24).onEnded { value in
                        if value.translation.width < -60 {
                            withAnimation(.spring(response: 0.28, dampingFraction: 0.88)) {
                                showChatSidebar = false
                            }
                        }
                    }
                )
                .transition(.move(edge: .leading))
                .zIndex(2)
            }
        }
        .onAppear {
            ensureChatEngine()
        }
        .sheet(isPresented: $showSessionConfig) {
            SessionConfigView()
        }
        .sheet(isPresented: $showPeerChatSheet, onDismiss: {
            harnessVm.closePeerChat()
        }) {
            PeerChatTranscriptSheet()
                .environmentObject(harnessVm)
        }
        .sheet(isPresented: $showSessionInsights) {
            SessionInsightsSheet()
        }
        .fileImporter(
            isPresented: $showAttachmentImporter,
            allowedContentTypes: [.plainText, .json, .sourceCode, .pdf, .image, .data],
            allowsMultipleSelection: false
        ) { result in
            handleAttachmentImport(result)
        }
    }

    // MARK: - Harness Control Bar

    private var harnessControlBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                Button {
                    isInputFocused = false
                    withAnimation(.spring(response: 0.28, dampingFraction: 0.88)) {
                        showChatSidebar = true
                    }
                } label: {
                    Label("Chats (\(harnessVm.sessions.count))", systemImage: "sidebar.left")
                }
                .buttonStyle(.bordered)

                Button {
                    showSessionConfig = true
                } label: {
                    Label("Config & Safety", systemImage: "slider.horizontal.3")
                }
                .buttonStyle(.bordered)

                Button {
                    Task { await harnessVm.togglePlanMode() }
                } label: {
                    Label(harnessVm.activeConfig.planMode ? "Plan: ON" : "Plan: OFF", systemImage: "list.bullet.clipboard")
                }
                .buttonStyle(.bordered)
                .tint(harnessVm.activeConfig.planMode ? .accentColor : .secondary)

                Button {
                    Task { await harnessVm.cycleThinkingLevel() }
                } label: {
                    Label("Think: \(harnessVm.activeConfig.thinking)", systemImage: "sparkles")
                }
                .buttonStyle(.bordered)

                Button {
                    Task { await harnessVm.compactActiveSession() }
                } label: {
                    let b = harnessVm.contextBudget
                    let usedK = b.usedTokens >= 1000 ? String(format: "%.1fk", Double(b.usedTokens) / 1000.0) : "\(b.usedTokens)"
                    let maxK = b.maxTokens >= 1000 ? "\(b.maxTokens / 1000)k" : "\(b.maxTokens)"
                    Label(String(format: "Ctx %.0f%% (%@/%@)", b.percentUsed, usedK, maxK),
                          systemImage: "arrow.down.right.and.arrow.up.left")
                }
                .buttonStyle(.bordered)
                .tint(harnessVm.contextBudget.percentUsed >= 80 ? .orange : .secondary)

                Button {
                    showSessionInsights = true
                } label: {
                    Label("Insights", systemImage: "chart.bar")
                }
                .buttonStyle(.bordered)

                Button {
                    showAttachmentImporter = true
                } label: {
                    Label("Attach", systemImage: "paperclip")
                }
                .buttonStyle(.bordered)
            }
            .font(.caption)
            .padding(.horizontal, 12)
            .padding(.vertical, 6)
        }
        .background(Color(.secondarySystemBackground).opacity(0.6))
    }

    // MARK: - Message List

    private var totalMessageCount: Int {
        messages.count + harnessVm.harnessMessages.count
    }

    private var isAnyTurnActive: Bool {
        isGenerating || harnessVm.isStreamingTurn
    }

    private var messageListView: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 12) {
                    messageListContent
                    Color.clear
                        .frame(height: 1)
                        .id("chat_bottom_anchor")
                }
                .padding(.vertical, 12)
            }
            .scrollDismissesKeyboard(.interactively)
            .onChange(of: totalMessageCount) { _ in
                withAnimation { scrollToLast(proxy: proxy) }
            }
            .onChange(of: harnessVm.harnessMessages.last?.content.count ?? 0) { _ in
                scrollToLast(proxy: proxy)
            }
            .onChange(of: messages.last?.content.count ?? 0) { _ in
                scrollToLast(proxy: proxy)
            }
            .onChange(of: isAnyTurnActive) { generating in
                if generating {
                    withAnimation { scrollToLast(proxy: proxy) }
                }
            }
            .onChange(of: isInputFocused) { focused in
                if focused {
                    withAnimation { scrollToLast(proxy: proxy) }
                }
            }
        }
    }

    @ViewBuilder
    private var messageListContent: some View {
        if !harnessVm.activeConfig.isLocalRoute {
            harnessOnlyMessageStack
        } else if messages.isEmpty && harnessVm.harnessMessages.isEmpty {
            emptyStateView
        } else {
            localAndHarnessMessageStack
        }
    }

    @ViewBuilder
    private var harnessOnlyMessageStack: some View {
        if harnessVm.harnessMessages.isEmpty {
            emptyStateView
        } else {
            ForEach(harnessVm.harnessMessages) { msg in
                harnessMessageBubble(msg)
            }
            if harnessVm.isStreamingTurn {
                typingIndicatorView.id("typing")
            }
        }
    }

    @ViewBuilder
    private var localAndHarnessMessageStack: some View {
        ForEach(messages) { msg in
            localMessageRow(msg)
        }
        ForEach(harnessVm.harnessMessages) { msg in
            harnessMessageBubble(msg)
        }
        if isAnyTurnActive {
            typingIndicatorView.id("typing")
        }
    }

    @ViewBuilder
    private func localMessageRow(_ msg: ChatMessage) -> some View {
        if msg.role != .system && msg.role != .tool {
            messageBubble(msg)
            if msg.role == .assistant,
               let rounds = toolRoundsByTurn[msg.id],
               !rounds.isEmpty {
                ForEach(rounds) { round in
                    ToolRoundCard(round: round)
                        .padding(.horizontal, 16)
                }
            }
        }
    }

    @ViewBuilder
    private func messageBubble(_ msg: ChatMessage) -> some View {
        let isUser = msg.role == .user
        let speakId = "local-\(msg.id.uuidString)"
        let isSpeaking = harnessVm.speakingMessageId == speakId
        HStack(alignment: .bottom, spacing: 6) {
            if isUser { Spacer(minLength: 60) }
            FormattedChatMarkdownView(
                text: msg.content,
                font: .body,
                foregroundColor: isUser ? Color.white : Color.primary
            )
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
                .background(isUser ? Color.accentColor : Color(.secondarySystemBackground))
                .foregroundStyle(isUser ? Color.white : Color.primary)
                .clipShape(RoundedRectangle(cornerRadius: 16))
            if !isUser && !msg.content.isEmpty {
                Button {
                    harnessVm.toggleSpeakMessage(
                        id: speakId,
                        text: msg.content,
                        stagingBaseURL: appSettings.modelStagingBaseUrl
                    )
                } label: {
                    Image(systemName: isSpeaking ? "stop.circle.fill" : "speaker.wave.2")
                        .font(.subheadline)
                        .foregroundStyle(isSpeaking ? Color.accentColor : .secondary)
                }
                .buttonStyle(.plain)
                .accessibilityLabel(isSpeaking ? "Stop speaking" : "Speak message")
            }
            if !isUser { Spacer(minLength: 36) }
        }
        .padding(.horizontal, 16)
    }

    @ViewBuilder
    private func harnessMessageBubble(_ msg: HarnessChatTurnMessage) -> some View {
        if msg.role == "compaction" {
            HStack(spacing: 8) {
                Rectangle().fill(Color.secondary.opacity(0.3)).frame(height: 1)
                Label(msg.content.isEmpty ? "Context compacted" : msg.content, systemImage: "arrow.down.right.and.arrow.up.left")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .lineLimit(2)
                    .multilineTextAlignment(.center)
                Rectangle().fill(Color.secondary.opacity(0.3)).frame(height: 1)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 4)
        } else {
        let isUser = msg.role == "user"
        let speakId = "harness-\(msg.id.uuidString)"
        let isSpeaking = harnessVm.speakingMessageId == speakId
        HStack(alignment: .bottom, spacing: 6) {
            if isUser { Spacer(minLength: 60) }
            VStack(alignment: .leading, spacing: 6) {
                if !msg.thinking.isEmpty {
                    Text(msg.thinking)
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                        .padding(6)
                        .background(Color(.tertiarySystemBackground))
                        .clipShape(RoundedRectangle(cornerRadius: 8))
                }
                FormattedChatMarkdownView(
                    text: msg.content.isEmpty ? "…" : msg.content,
                    font: .body,
                    foregroundColor: isUser ? Color.white : Color.primary
                )
                if msg.inputTokens > 0 || msg.outputTokens > 0 {
                    Text("tokens: \(msg.inputTokens) in / \(msg.outputTokens) out")
                        .font(.caption2)
                        .foregroundStyle(isUser ? Color.white.opacity(0.8) : Color.secondary)
                }
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 10)
            .background(isUser ? Color.accentColor : Color(.secondarySystemBackground))
            .foregroundStyle(isUser ? Color.white : Color.primary)
            .clipShape(RoundedRectangle(cornerRadius: 16))
            if !isUser && !msg.content.isEmpty {
                Button {
                    harnessVm.toggleSpeakMessage(
                        id: speakId,
                        text: msg.content,
                        stagingBaseURL: appSettings.modelStagingBaseUrl
                    )
                } label: {
                    Image(systemName: isSpeaking ? "stop.circle.fill" : "speaker.wave.2")
                        .font(.subheadline)
                        .foregroundStyle(isSpeaking ? Color.accentColor : .secondary)
                }
                .buttonStyle(.plain)
                .accessibilityLabel(isSpeaking ? "Stop speaking" : "Speak message")
            }
            if !isUser { Spacer(minLength: 36) }
        }
        .padding(.horizontal, 16)
        }
    }

    private var attachmentsBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                ForEach(harnessVm.pendingAttachments) { att in
                    HStack(spacing: 4) {
                        Text(att.name).font(.caption2)
                        Button {
                            harnessVm.pendingAttachments.removeAll { $0.id == att.id }
                        } label: {
                            Image(systemName: "xmark.circle.fill").font(.caption2)
                        }
                    }
                    .padding(.horizontal, 8)
                    .padding(.vertical, 4)
                    .background(Color.accentColor.opacity(0.15))
                    .clipShape(Capsule())
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 4)
        }
    }

    private var slashAutocompleteBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(slashSuggestions.prefix(8)) { cmd in
                    Button {
                        let prefix = cmd.name.hasPrefix("/") ? cmd.name : "/\(cmd.name)"
                        inputText = prefix + " "
                    } label: {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(cmd.name.hasPrefix("/") ? cmd.name : "/\(cmd.name)")
                                .font(.caption.bold())
                            if !cmd.description.isEmpty {
                                Text(cmd.description)
                                    .font(.caption2)
                                    .lineLimit(1)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        .padding(.horizontal, 8)
                        .padding(.vertical, 5)
                        .background(Color(.secondarySystemBackground))
                        .clipShape(RoundedRectangle(cornerRadius: 8))
                    }
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 6)
        }
    }

    private var typingIndicatorView: some View {
        let startedAt = harnessVm.isStreamingTurn
            ? (harnessVm.turnStartedAt ?? Date())
            : (localGenerationStartedAt ?? Date())
        let isLocalTurn = isGenerating && !harnessVm.isStreamingTurn

        return Group {
            if isLocalTurn {
                LocalLivePhaseCard(
                    sdxService: inferenceRouter.sdxService,
                    fallbackStartedAt: startedAt
                )
            } else {
                TimelineView(.periodic(from: .now, by: 1.0)) { context in
                    let elapsedSeconds = max(0, Int(context.date.timeIntervalSince(startedAt)))
                    let elapsedText = Self.formatElapsed(seconds: elapsedSeconds)
                    HStack {
                        HStack(alignment: .center, spacing: 10) {
                            ProgressView()
                                .controlSize(.small)
                            Text("\(harnessVm.activeTurnPhase) · \(elapsedText)")
                                .font(.caption.weight(.medium))
                                .foregroundStyle(.primary)
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 9)
                        .background(Color(.secondarySystemBackground))
                        .clipShape(RoundedRectangle(cornerRadius: 14))
                        Spacer(minLength: 40)
                    }
                    .padding(.horizontal, 16)
                }
            }
        }
    }

    private static func formatElapsed(seconds: Int) -> String {
        if seconds < 60 {
            return "\(seconds)s"
        }
        return String(format: "%d:%02d", seconds / 60, seconds % 60)
    }

    private var emptyStateView: some View {
        VStack(spacing: 16) {
            Spacer(minLength: 60)
            Image(systemName: "brain.head.profile")
                .font(.system(size: 56))
                .foregroundStyle(.secondary)
            Text("Ask about your knowledge graph or run /commands")
                .font(.title3.weight(.semibold))
                .multilineTextAlignment(.center)
            Text(inferenceRouter.activeRoute == .unavailable && harnessVm.activeConfig.isLocalRoute
                 ? "Import a compatible local model in Settings to get started."
                 : "Type a message or /slash command below.")
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 40)
            Spacer()
        }
        .frame(maxWidth: .infinity)
    }

    private var composerBarView: some View {
        VStack(spacing: 0) {
            if !harnessVm.pendingAttachments.isEmpty {
                attachmentsBar
            }

            if !slashSuggestions.isEmpty {
                slashAutocompleteBar
            }

            Divider()

            inputRowView
        }
        .background(Color(.systemBackground))
        .fixedSize(horizontal: false, vertical: true)
    }

    private var inputRowView: some View {
        HStack(alignment: .bottom, spacing: 10) {
            TextField("Message or /command…", text: $inputText, axis: .vertical)
                .focused($isInputFocused)
                .lineLimit(1...5)
                .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .background(Color(.secondarySystemBackground))
                .clipShape(RoundedRectangle(cornerRadius: 12))
                .disabled(isGenerating)

            if harnessVm.isStreamingTurn {
                Button {
                    Task { await harnessVm.cancelActiveTurn() }
                } label: {
                    Image(systemName: "stop.circle.fill")
                        .font(.system(size: 30))
                        .foregroundStyle(.red)
                }
            } else {
                Button {
                    sendMessage()
                } label: {
                    Image(systemName: isGenerating ? "stop.circle.fill" : "arrow.up.circle.fill")
                        .font(.system(size: 30))
                        .foregroundStyle(inputText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && !isGenerating
                                         ? Color.secondary : Color.accentColor)
                }
                .disabled(inputText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || isGenerating)
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
    }

    private var routeBadgeView: some View {
        let (label, color): (String, Color) = {
            if !harnessVm.activeConfig.isLocalRoute {
                return (harnessVm.activeConfig.provider.uppercased(), .blue)
            }
            switch inferenceRouter.activeRoute {
            case .local: return ("METAL GPU", .green)
            case .unavailable: return ("METAL · NO MODEL", .red)
            }
        }()
        return Text(label)
            .font(.caption2.weight(.bold))
            .padding(.horizontal, 7)
            .padding(.vertical, 3)
            .background(color.opacity(0.15))
            .foregroundStyle(color)
            .clipShape(Capsule())
    }

    private func graphBannerView(overview: String) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Image(systemName: "brain")
                .foregroundStyle(.purple)
            Text("Graph loaded")
                .font(.caption.weight(.semibold))
                .foregroundStyle(.purple)
            Spacer()
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 6)
        .background(Color.purple.opacity(0.08))
    }

    private func errorBannerView(message: String) -> some View {
        HStack {
            Image(systemName: "exclamationmark.triangle.fill")
                .foregroundStyle(.orange)
            Text(message)
                .font(.caption)
                .foregroundStyle(.primary)
                .lineLimit(3)
            Spacer()
            Button {
                errorMessage = nil
                harnessVm.errorBanner = nil
            } label: {
                Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary)
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 6)
        .background(Color.orange.opacity(0.1))
    }

    // MARK: - Actions

    private func sendMessage() {
        let trimmed = inputText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !isGenerating, !harnessVm.isStreamingTurn else { return }

        if useHarnessRoute {
            inputText = ""
            errorMessage = nil
            Task {
                await harnessVm.sendHarnessPrompt(trimmed) { tool, argsJson in
                    await graphReasoningService.dispatch(tool: tool, argsJson: argsJson)
                }
            }
            return
        }

        guard let engine = chatEngine else {
            errorMessage = "Chat engine not ready. Check Settings."
            return
        }

        let userMsg = ChatMessage.user(trimmed)
        messages.append(userMsg)
        inputText = ""
        errorMessage = nil
        isGenerating = true
        localGenerationStartedAt = Date()

        let historySnapshot = messages.dropLast().map { $0 }
        let options = GenOptions.from(appSettings)

        Task {
            do {
                let result = try await engine.chat(
                    history: Array(historySnapshot),
                    userInput: trimmed,
                    options: options
                )
                await MainActor.run {
                    let assistantMsg = ChatMessage.assistant(result.answer)
                    messages.append(assistantMsg)
                    if !result.rounds.isEmpty {
                        toolRoundsByTurn[assistantMsg.id] = result.rounds
                    }
                    isGenerating = false
                    localGenerationStartedAt = nil
                }
            } catch {
                await MainActor.run {
                    errorMessage = error.localizedDescription
                    isGenerating = false
                    localGenerationStartedAt = nil
                }
            }
        }
    }

    private func handleAttachmentImport(_ result: Result<[URL], Error>) {
        guard case .success(let urls) = result, let url = urls.first else { return }
        let accessed = url.startAccessingSecurityScopedResource()
        defer { if accessed { url.stopAccessingSecurityScopedResource() } }
        guard let data = try? Data(contentsOf: url) else { return }
        let maxBytes = 1024 * 1024
        let clipped = data.prefix(maxBytes)
        let textContent = String(data: clipped, encoding: .utf8) ?? ""
        let b64 = textContent.isEmpty ? clipped.base64EncodedString() : ""
        let mime = UTType(filenameExtension: url.pathExtension)?.preferredMIMEType ?? "application/octet-stream"
        let attachment = HarnessChatAttachment(
            name: url.lastPathComponent,
            mimeType: mime,
            textContent: textContent,
            base64Content: b64,
            byteCount: clipped.count
        )
        harnessVm.pendingAttachments.append(attachment)
    }

    private func clearHistory() {
        messages = []
        toolRoundsByTurn = [:]
        harnessVm.harnessMessages = []
        errorMessage = nil
    }

    private func scrollToLast(proxy: ScrollViewProxy) {
        proxy.scrollTo("chat_bottom_anchor", anchor: .bottom)
    }

    private func ensureChatEngine() {
        guard chatEngine == nil else { return }
        chatEngine = ChatEngine(
            router: inferenceRouter,
            graphService: graphReasoningService,
            maxToolRounds: appSettings.maxToolRounds
        )
    }
}

private struct LocalModelLoadBannerView: View {
    @ObservedObject var sdxService: SdxLlmService
    let isGenerating: Bool

    var body: some View {
        if !isGenerating, let state = sdxService.liveState {
            LocalLivePhaseCard(
                sdxService: sdxService,
                fallbackStartedAt: state.startedAt
            )
            .padding(.vertical, 6)
        }
    }
}

private struct LocalLivePhaseCard: View {
    @ObservedObject var sdxService: SdxLlmService
    let fallbackStartedAt: Date

    var body: some View {
        let state = sdxService.liveState
        let startedAt = state?.startedAt ?? fallbackStartedAt

        TimelineView(.periodic(from: .now, by: 1.0)) { context in
            let now = context.date
            let elapsedSeconds = max(0, Int(now.timeIntervalSince(startedAt)))
            let elapsedText = Self.formatElapsed(seconds: elapsedSeconds)
            let stage = state?.stage ?? .prefill
            let title = Self.buildTitle(state: state, elapsedSeconds: elapsedSeconds, elapsedText: elapsedText, now: now)
            let detail = Self.buildDetail(state: state, elapsedSeconds: elapsedSeconds)
            let metrics = Self.buildMetrics(state: state)

            VStack(alignment: .leading, spacing: 6) {
                if let text = state?.streamingText, !text.isEmpty {
                    HStack {
                        Text(text)
                            .padding(.horizontal, 14)
                            .padding(.vertical, 10)
                            .background(Color(.secondarySystemBackground))
                            .foregroundStyle(Color.primary)
                            .clipShape(RoundedRectangle(cornerRadius: 16))
                            .textSelection(.enabled)
                        Spacer(minLength: 40)
                    }
                }

                HStack {
                    HStack(alignment: .center, spacing: 10) {
                        ProgressView()
                            .controlSize(.small)
                        VStack(alignment: .leading, spacing: 3) {
                            HStack(spacing: 6) {
                                Text(stage.badge)
                                    .font(.caption2.weight(.bold))
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 2)
                                    .background(Self.badgeBackground(for: stage))
                                    .foregroundStyle(Self.badgeForeground(for: stage))
                                    .clipShape(RoundedRectangle(cornerRadius: 5))
                                Text(title)
                                    .font(.caption.weight(.medium))
                                    .foregroundStyle(.primary)
                            }
                            if let detail {
                                Text(detail)
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                            if let metrics {
                                Text(metrics)
                                    .font(.caption2)
                                    .foregroundStyle(Color.accentColor)
                            }
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 9)
                    .background(Color(.secondarySystemBackground))
                    .clipShape(RoundedRectangle(cornerRadius: 14))
                    Spacer(minLength: 32)
                }
            }
            .padding(.horizontal, 16)
        }
    }

    private static func badgeBackground(for stage: LocalInferenceStage) -> Color {
        switch stage {
        case .dspCompile, .planWarmup: return Color.orange.opacity(0.2)
        case .prefill: return Color.blue.opacity(0.18)
        case .decode: return Color.green.opacity(0.2)
        default: return Color.secondary.opacity(0.18)
        }
    }

    private static func badgeForeground(for stage: LocalInferenceStage) -> Color {
        switch stage {
        case .dspCompile, .planWarmup: return .orange
        case .prefill: return .blue
        case .decode: return .green
        default: return .secondary
        }
    }

    private static func buildTitle(
        state: LocalInferenceLiveState?,
        elapsedSeconds: Int,
        elapsedText: String,
        now: Date
    ) -> String {
        guard let state else {
            return elapsedSeconds < 3
                ? "Preparing prompt… · \(elapsedText)"
                : "Running prompt prefill… · \(elapsedText)"
        }
        if state.stage == .decode && !state.streamingText.isEmpty {
            let chars = state.streamingText.count
            var ratePart = ""
            if let first = state.firstTokenAt, state.generatedChunks > 1 {
                let decodeSec = max(0.1, now.timeIntervalSince(first))
                let rate = Double(state.generatedChunks) / decodeSec
                ratePart = String(format: " · %.1f tok/s", rate)
            }
            return "\(state.generatedChunks) tok (\(chars) chars)\(ratePart) · \(elapsedText)"
        }
        return "\(state.title) · \(elapsedText)"
    }

    private static func buildDetail(
        state: LocalInferenceLiveState?,
        elapsedSeconds: Int
    ) -> String? {
        if let state {
            if state.stage == .decode && !state.streamingText.isEmpty {
                return nil
            }
            if let detail = state.detail, !detail.isEmpty {
                return detail
            }
            switch state.stage {
            case .modelLoad:
                return "Loading model weights and initializing Metal buffers"
            case .dspCompile:
                return "Compiling Metal/SDX shaders and pipelines (cached for later turns)"
            case .planWarmup:
                return "Freezing tensor shapes and capturing Metal replay plan"
            case .prefill:
                return "Evaluating prompt tokens into KV cache before first output token"
            default:
                return nil
            }
        }
        if elapsedSeconds >= 3 {
            return "Evaluating prompt tokens into KV cache before first output token"
        }
        return nil
    }

    private static func buildMetrics(state: LocalInferenceLiveState?) -> String? {
        guard let state else { return nil }
        var parts: [String] = []
        if state.dspCompileElapsedMs >= 1_000 {
            let shaderInfo = state.compiledShaders > 0 ? " (\(state.compiledShaders))" : ""
            parts.append("DSP \(formatElapsed(seconds: Int(state.dspCompileElapsedMs / 1_000)))\(shaderInfo)")
        } else if state.compiledShaders > 0 || state.cachedShaders > 0 {
            parts.append("Shaders \(state.compiledShaders) new/\(state.cachedShaders) cached")
        }
        if state.prefillElapsedMs >= 1_000 {
            let tokInfo = state.promptTokens.map { " \($0)t" } ?? ""
            parts.append("Prefill \(formatElapsed(seconds: Int(state.prefillElapsedMs / 1_000)))\(tokInfo)")
        } else if let promptTokens = state.promptTokens, let first = state.firstTokenAt {
            let ttft = max(0, Int(first.timeIntervalSince(state.startedAt)))
            parts.append("TTFT \(formatElapsed(seconds: ttft)) (\(promptTokens)t)")
        }
        if let mem = state.memorySummary, !mem.isEmpty {
            parts.append(mem)
        }
        return parts.isEmpty ? nil : parts.joined(separator: " · ")
    }

    private static func formatElapsed(seconds: Int) -> String {
        if seconds < 60 { return "\(seconds)s" }
        return String(format: "%d:%02d", seconds / 60, seconds % 60)
    }
}

#Preview {
    ChatView()
        .environmentObject(AppSettings())
        .environmentObject(InferenceRouter())
        .environmentObject(GraphReasoningService())
        .environmentObject(HarnessViewModel())
}
