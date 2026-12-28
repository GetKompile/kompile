import SwiftUI

struct RemoteTerminalView: View {
    @EnvironmentObject var harnessVm: HarnessViewModel
    @State private var activeTerminalId: String = ""
    @State private var commandInput: String = ""

    var body: some View {
        List {
            Section("Desktop Peer Host Bridge (Fail-Closed)") {
                Text("Interactive terminal sessions and companion webapps delegate to your paired desktop peer only when started with --allow-host-control.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                if !harnessVm.peers.isEmpty {
                    Picker("Target Peer", selection: $harnessVm.selectedPeerName) {
                        ForEach(harnessVm.peers) { peer in
                            Text(peer.name).tag(peer.name)
                        }
                    }
                }
                HStack {
                    Button("Refresh") {
                        Task { await harnessVm.refreshHostTerminalsAndCompanions() }
                    }
                    .buttonStyle(.bordered)
                    Button("New Terminal") {
                        Task { await harnessVm.hostTerminalAction(action: "open") }
                    }
                    .buttonStyle(.borderedProminent)
                }
                if let err = harnessVm.hostControlError {
                    Text(err).font(.caption).foregroundStyle(.orange)
                }
            }

            Section("Active Host Terminals") {
                if harnessVm.hostTerminals.isEmpty {
                    Text("No active terminal sessions.").font(.caption).foregroundStyle(.secondary)
                }
                ForEach(harnessVm.hostTerminals) { term in
                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            Text(term.title).font(.subheadline.bold())
                            Spacer()
                            Text(term.status).font(.caption2).foregroundStyle(.secondary)
                        }
                        if !term.outputTail.isEmpty {
                            Text(term.outputTail)
                                .font(.system(.caption2, design: .monospaced))
                                .padding(8)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .background(Color(.secondarySystemBackground))
                                .clipShape(RoundedRectangle(cornerRadius: 8))
                                .textSelection(.enabled)
                        }
                        HStack {
                            Button("Select") { activeTerminalId = term.id }
                            Button("Close", role: .destructive) {
                                Task { await harnessVm.hostTerminalAction(action: "close", terminalId: term.id) }
                            }
                        }
                        .buttonStyle(.bordered)
                        .font(.caption)
                    }
                    .padding(.vertical, 4)
                }
            }

            if !activeTerminalId.isEmpty {
                Section("Send Input (\(activeTerminalId))") {
                    HStack {
                        TextField("Command line", text: $commandInput)
                            .font(.system(.body, design: .monospaced))
                            .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                            .fixedSize(horizontal: false, vertical: true)
                            .layoutPriority(1)
                        Button("Send") {
                            guard !commandInput.isEmpty else { return }
                            let cmd = commandInput + "\n"
                            commandInput = ""
                            Task {
                                await harnessVm.hostTerminalAction(
                                    action: "write",
                                    terminalId: activeTerminalId,
                                    input: cmd
                                )
                            }
                        }
                        .buttonStyle(.borderedProminent)
                    }
                }
            }

            Section("Desktop Companion Webapps") {
                if harnessVm.hostCompanions.isEmpty {
                    Text("No companion apps discovered on peer.").font(.caption).foregroundStyle(.secondary)
                }
                ForEach(harnessVm.hostCompanions) { comp in
                    HStack {
                        VStack(alignment: .leading) {
                            Text(comp.name).font(.subheadline.bold())
                            Text(comp.running ? "Running on :\(comp.port)" : "Stopped")
                                .font(.caption2)
                                .foregroundStyle(comp.running ? .green : .secondary)
                        }
                        Spacer()
                        Button(comp.running ? "Stop" : "Start") {
                            Task {
                                await harnessVm.controlHostCompanion(
                                    name: comp.name,
                                    action: comp.running ? "stop" : "start"
                                )
                            }
                        }
                        .buttonStyle(.bordered)
                        .font(.caption)
                    }
                }
            }
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle("Host Terminal & Apps")
        .task { await harnessVm.refreshHostTerminalsAndCompanions() }
    }
}
