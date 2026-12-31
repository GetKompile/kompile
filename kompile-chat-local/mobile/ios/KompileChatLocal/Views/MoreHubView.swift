import SwiftUI

/// Navigation hub giving one-tap access to every web-harness surface on iOS.
struct MoreHubView: View {
    @EnvironmentObject var harnessVm: HarnessViewModel
    @State private var showSessionConfig = false

    var body: some View {
        NavigationStack {
            List {
                Section("Peers, Providers & Sources") {
                    NavigationLink {
                        PeersView()
                    } label: {
                        HStack {
                            Label("Peers & Models", systemImage: "network")
                            Spacer()
                            if !harnessVm.peers.isEmpty {
                                Text("\(harnessVm.peers.count)")
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }
                    NavigationLink {
                        ProvidersView()
                    } label: {
                        Label("Providers & Auth", systemImage: "key.fill")
                    }
                    NavigationLink {
                        SourcesView()
                    } label: {
                        Label("Sources & Files", systemImage: "folder.fill")
                    }
                }

                Section("Kourier · Real-Time Alerts & Schedules") {
                    NavigationLink {
                        KourierView()
                    } label: {
                        HStack {
                            Label("Kourier Feed, Inbox & Reminders", systemImage: "bell.badge.fill")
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

                Section("Observability & Operations") {
                    NavigationLink {
                        InsightsView()
                    } label: {
                        Label("Insights & Cost", systemImage: "chart.bar.xaxis")
                    }
                    NavigationLink {
                        ProcessesAndLogsView()
                    } label: {
                        Label("Tasks, Subagents & Logs", systemImage: "checklist")
                    }
                    NavigationLink {
                        RemoteTerminalView()
                    } label: {
                        Label("Host Terminal & Companions", systemImage: "terminal")
                    }
                }

                Section("Ecosystem & Storage") {
                    NavigationLink {
                        IntegrationsView()
                    } label: {
                        Label("Integrations & OAuth Apps", systemImage: "puzzlepiece.extension")
                    }
                    NavigationLink {
                        ChannelsView()
                    } label: {
                        Label("Channels", systemImage: "bubble.left.and.exclamationmark.bubble.right")
                    }
                    NavigationLink {
                        StorageView()
                    } label: {
                        Label("Storage & Garbage Collection", systemImage: "internaldrive")
                    }
                }

                Section("Configuration") {
                    Button {
                        showSessionConfig = true
                    } label: {
                        Label("Harness Config, Safety & Automation", systemImage: "slider.horizontal.3")
                    }
                    NavigationLink {
                        SettingsView()
                    } label: {
                        Label("On-Device SDX Model & Graph Settings", systemImage: "cpu")
                    }
                }

                Section("Embedded Harness Runtime") {
                    LabeledContent("AOT Bridge", value: harnessVm.isHarnessAvailable ? "Linked" : "Not linked")
                    LabeledContent("Active Route", value: harnessVm.activeConfig.isLocalRoute ? "Local SDX" : harnessVm.activeConfig.provider)
                    LabeledContent("Active Session", value: harnessVm.activeSessionId)
                }
            }
            .navigationTitle("Harness Hub")
            .sheet(isPresented: $showSessionConfig) {
                SessionConfigView()
            }
        }
    }
}
