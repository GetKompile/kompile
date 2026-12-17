import SwiftUI

struct PeersView: View {
    @EnvironmentObject var harnessVm: HarnessViewModel
    @State private var selectedTab: Int = 0
    @State private var showAddPeer = false

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                Picker("Peers View", selection: $selectedTab) {
                    Text("Peers").tag(0)
                    Text("Artifacts").tag(1)
                    Text("Logs").tag(2)
                    Text("Agents").tag(3)
                    Text("Inbox").tag(4)
                }
                .pickerStyle(.segmented)
                .padding(.horizontal, 12)
                .padding(.vertical, 8)

                List {
                    if let banner = harnessVm.statusBanner {
                        Section { Text(banner).font(.caption).foregroundStyle(.green) }
                    }
                    if let err = harnessVm.errorBanner {
                        Section { Text(err).font(.caption).foregroundStyle(.red) }
                    }

                    if !harnessVm.peers.isEmpty {
                        Section("Active Peer") {
                            Picker("Selected Peer", selection: $harnessVm.selectedPeerName) {
                                ForEach(harnessVm.peers) { peer in
                                    Text("\(peer.name) (\(peer.host):\(peer.port))").tag(peer.name)
                                }
                            }
                            .onChange(of: harnessVm.selectedPeerName) { name in
                                if !name.isEmpty {
                                    Task { await harnessVm.refreshPeerDetails(peerName: name) }
                                }
                            }
                        }
                    }

                    switch selectedTab {
                    case 0:
                        peersListSection
                    case 1:
                        artifactsSection
                    case 2:
                        logsSection
                    case 3:
                        agentsSection
                    default:
                        inboxSection
                    }
                }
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
                if !harnessVm.selectedPeerName.isEmpty {
                    await harnessVm.refreshPeerDetails(peerName: harnessVm.selectedPeerName)
                }
            }
            .sheet(isPresented: $showAddPeer) {
                AddPeerSheet { name, host, port in
                    Task { await harnessVm.addPeer(name: name, host: host, port: port) }
                }
            }
        }
    }

    @ViewBuilder
    private var peersListSection: some View {
        Section("Peer Status") {
            Text(harnessVm.peerStatusSummary).font(.caption)
        }
        Section("Configured Peers") {
            if harnessVm.peers.isEmpty {
                Text("No peers added. Tap + or Discover.").font(.caption).foregroundStyle(.secondary)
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
                    HStack {
                        Button("Test") { Task { await harnessVm.testPeer(name: peer.name) } }
                        Button("Inspect") { Task { await harnessVm.refreshPeerDetails(peerName: peer.name) } }
                        Button("Remove", role: .destructive) { Task { await harnessVm.removePeer(name: peer.name) } }
                    }
                    .buttonStyle(.bordered)
                    .font(.caption)
                }
                .padding(.vertical, 4)
            }
        }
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

private struct AddPeerSheet: View {
    let onAdd: (String, String, Int) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var host = ""
    @State private var port = "8742"

    var body: some View {
        NavigationStack {
            Form {
                TextField("Peer name", text: $name)
                TextField("Host / IP", text: $host)
                TextField("Port", text: $port)
                    .keyboardType(.numberPad)
            }
            .navigationTitle("Add Desktop Peer")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Add") {
                        onAdd(name, host, Int(port) ?? 8742)
                        dismiss()
                    }
                    .disabled(name.isEmpty || host.isEmpty)
                }
            }
        }
    }
}
