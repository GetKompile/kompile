import SwiftUI

/// Root view. Hosts the 5-tab Kompile Harness navigation (Chat, Providers, Sources, Peers, More).
/// Initialises the GraphReasoningService and embedded KompileHarnessRuntime on appear.
struct ContentView: View {

    @EnvironmentObject var appSettings: AppSettings
    @EnvironmentObject var inferenceRouter: InferenceRouter
    @EnvironmentObject var graphReasoningService: GraphReasoningService
    @EnvironmentObject var harnessViewModel: HarnessViewModel

    var body: some View {
        TabView {
            ChatView()
                .tabItem {
                    Label("Chat", systemImage: "bubble.left.and.bubble.right.fill")
                }

            ProvidersView()
                .tabItem {
                    Label("Providers", systemImage: "key.fill")
                }

            SourcesView()
                .tabItem {
                    Label("Sources", systemImage: "folder.fill")
                }

            PeersView()
                .tabItem {
                    Label("Peers", systemImage: "network")
                }

            MoreHubView()
                .tabItem {
                    Label("More", systemImage: "ellipsis.circle.fill")
                }
        }
        .onAppear {
            graphReasoningService.initialise()
            harnessViewModel.initialise()
            // If a kgraph path was persisted from a previous session, reload it.
            if appSettings.hasKgraph {
                graphReasoningService.openGraph(at: appSettings.kgraphPath)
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
