import SwiftUI

/// Root view. Hosts the 5-tab Kompile Harness navigation (Chat, Providers, Sources, Peers, More).
/// Initialises the GraphReasoningService and embedded KompileHarnessRuntime on appear.
struct ContentView: View {

    @EnvironmentObject var appSettings: AppSettings
    @EnvironmentObject var inferenceRouter: InferenceRouter
    @EnvironmentObject var graphReasoningService: GraphReasoningService
    @EnvironmentObject var harnessViewModel: HarnessViewModel
    @ObservedObject private var kourierNotifications = KourierNotificationService.shared
    @State private var showKourierFromNotification = false

    var body: some View {
        TabView(selection: $harnessViewModel.selectedTab) {
            ChatView()
                .tabItem {
                    Label("Chat", systemImage: "bubble.left.and.bubble.right.fill")
                }
                .tag(0)

            ProvidersView()
                .tabItem {
                    Label("Providers", systemImage: "key.fill")
                }
                .tag(1)

            SourcesView()
                .tabItem {
                    Label("Sources", systemImage: "folder.fill")
                }
                .tag(2)

            PeersView()
                .tabItem {
                    Label("Peers", systemImage: "network")
                }
                .tag(3)

            MoreHubView()
                .tabItem {
                    Label("More", systemImage: "ellipsis.circle.fill")
                }
                .badge(harnessViewModel.kourierSnapshot.unreadCount)
                .tag(4)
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
