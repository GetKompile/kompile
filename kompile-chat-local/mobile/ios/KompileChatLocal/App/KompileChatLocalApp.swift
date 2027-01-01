import SwiftUI

@main
struct KompileChatLocalApp: App {

    @StateObject private var appSettings = AppSettings()
    @StateObject private var inferenceRouter = InferenceRouter()
    @StateObject private var graphReasoningService = GraphReasoningService()
    @StateObject private var harnessViewModel = HarnessViewModel()

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(appSettings)
                .environmentObject(inferenceRouter)
                .environmentObject(graphReasoningService)
                .environmentObject(harnessViewModel)
                .onAppear {
                    inferenceRouter.configure(settings: appSettings)
                    KourierNotificationService.shared.installDelegateIfNeeded()
                    KourierNotificationService.shared.registerBackgroundRefresh {
                        await harnessViewModel.performBackgroundKourierRefresh()
                    }
                }
                .onOpenURL { url in
                    harnessViewModel.handleIncomingURL(url)
                }
        }
    }
}
