import SwiftUI

/// Root view. Mirrors the Kompile Web App's compact mobile bottom bar:
/// Chat / Chats / Settings / More (with Peers, Providers, Sources, Kourier & tools in More).
struct ContentView: View {

    @EnvironmentObject var appSettings: AppSettings
    @EnvironmentObject var inferenceRouter: InferenceRouter
    @EnvironmentObject var graphReasoningService: GraphReasoningService
    @EnvironmentObject var harnessViewModel: HarnessViewModel
    @ObservedObject private var kourierNotifications = KourierNotificationService.shared
    @State private var showKourierFromNotification = false
    @State private var showPeerChatFromBrowser = false
    @State private var openByIdInput = ""

    var body: some View {
        TabView(selection: $harnessViewModel.selectedTab) {
            ChatView()
                .tabItem {
                    Label("Chat", systemImage: "bubble.left.and.bubble.right.fill")
                }
                .tag(0)

            ChatHistorySidebarView(
                isPresented: .constant(true),
                showCloseButton: false,
                onSessionActivated: {
                    harnessViewModel.selectedTab = 0
                },
                onOpenPeerChat: { chat in
                    showPeerChatFromBrowser = true
                    Task { await harnessViewModel.openPeerChat(chat) }
                },
                onOpenPeersTab: {
                    harnessViewModel.showPeersSheet = true
                }
            )
            .tabItem {
                Label("Chats", systemImage: "bubble.left.and.text.bubble.right.fill")
            }
            .tag(1)

            SettingsView()
                .tabItem {
                    Label("Settings", systemImage: "gearshape.fill")
                }
                .tag(2)

            MoreHubView()
                .tabItem {
                    Label("More", systemImage: "ellipsis.circle.fill")
                }
                .badge(harnessViewModel.kourierSnapshot.unreadCount)
                .tag(3)
        }
        .onAppear {
            graphReasoningService.initialise()
            harnessViewModel.initialise()
            // If a kgraph path was persisted from a previous session, reload it.
            if appSettings.hasKgraph {
                graphReasoningService.openGraph(at: appSettings.kgraphPath)
            }
        }
        .onChange(of: kourierNotifications.pendingDeepLink) { link in
            guard let link else { return }
            _ = kourierNotifications.consumeDeepLink()
            showKourierFromNotification = true
            Task {
                await harnessViewModel.refreshKourier()
                if !link.peer.isEmpty && !link.sessionId.isEmpty {
                    await harnessViewModel.openPeerChatByIds(
                        peer: link.peer,
                        sessionId: link.sessionId,
                        source: link.source
                    )
                }
            }
        }
        .sheet(
            isPresented: Binding(
                get: { showPeerChatFromBrowser || harnessViewModel.showPeerChatFromDeepLink },
                set: { next in
                    if !next {
                        showPeerChatFromBrowser = false
                        harnessViewModel.showPeerChatFromDeepLink = false
                    }
                }
            ),
            onDismiss: {
                harnessViewModel.closePeerChat()
                harnessViewModel.showPeerChatFromDeepLink = false
            }
        ) {
            PeerChatTranscriptSheet()
                .environmentObject(harnessViewModel)
        }
        .alert("Open Chat by ID or Link", isPresented: $harnessViewModel.showOpenByIdPrompt) {
            TextField("kompile://chat/… or chat-id", text: $openByIdInput)
                .autocorrectionDisabled()
                .textInputAutocapitalization(.never)
            Button("Open") {
                let raw = openByIdInput.trimmingCharacters(in: .whitespacesAndNewlines)
                openByIdInput = ""
                if !raw.isEmpty {
                    let accepted = harnessViewModel.handleIncomingDeepLink(raw)
                    if !accepted {
                        Task { await harnessViewModel.openChatById(chatId: raw) }
                    }
                }
            }
            Button("Cancel", role: .cancel) {
                openByIdInput = ""
            }
        } message: {
            Text("Paste a chat ID, kompile://chat/<id> link, or Web Harness URL.")
        }
        .sheet(isPresented: $harnessViewModel.showPeersSheet) {
            NavigationStack {
                PeersView()
                    .environmentObject(harnessViewModel)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("Done") { harnessViewModel.showPeersSheet = false }
                        }
                    }
            }
        }
        .sheet(isPresented: $showKourierFromNotification) {
            NavigationStack {
                KourierView()
                    .environmentObject(harnessViewModel)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("Done") { showKourierFromNotification = false }
                        }
                    }
            }
        }
    }
}

#Preview {
    ContentView()
        .environmentObject(AppSettings())
        .environmentObject(InferenceRouter())
        .environmentObject(GraphReasoningService())
        .environmentObject(HarnessViewModel())
}
