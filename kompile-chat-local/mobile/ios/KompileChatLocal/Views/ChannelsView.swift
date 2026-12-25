import SwiftUI

struct ChannelsView: View {
    @EnvironmentObject var harnessVm: HarnessViewModel
    @State private var showConnectSheet = false
    @State private var selectedChannelId: String = ""
    @State private var outgoingMessage: String = ""

    var body: some View {
        List {
            if let banner = harnessVm.statusBanner {
                Section { Text(banner).font(.caption).foregroundStyle(.green) }
            }
            if let err = harnessVm.errorBanner {
                Section { Text(err).font(.caption).foregroundStyle(.red) }
            }

            Section("Connected Channels") {
                if harnessVm.channels.isEmpty {
                    Text("No channels connected yet. Tap + to add one.").font(.caption).foregroundStyle(.secondary)
                }
                ForEach(harnessVm.channels) { ch in
                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            Text(ch.name).font(.headline)
                            Spacer()
                            Text("\(ch.kind) • \(ch.status)")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        HStack(spacing: 8) {
                            Button("Messages") {
                                selectedChannelId = ch.id
                                Task { await harnessVm.loadChannelMessages(id: ch.id) }
                            }
                            Button("Test") { Task { await harnessVm.testChannel(id: ch.id) } }
                            Button("Disconnect", role: .destructive) {
                                Task { await harnessVm.disconnectChannel(id: ch.id) }
                            }
                        }
                        .buttonStyle(.bordered)
                        .font(.caption)
                    }
                    .padding(.vertical, 4)
                }
            }

            if !selectedChannelId.isEmpty {
                Section("Channel Messages") {
                    if harnessVm.channelMessages.isEmpty {
                        Text("No messages.").font(.caption).foregroundStyle(.secondary)
                    }
                    ForEach(harnessVm.channelMessages) { msg in
                        VStack(alignment: .leading, spacing: 2) {
                            Text(msg.sender).font(.caption.bold())
                            Text(msg.body).font(.caption)
                            Text(msg.timestamp).font(.caption2).foregroundStyle(.secondary)
                        }
                    }
                    HStack {
                        TextField("Send message", text: $outgoingMessage)
                            .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                            .fixedSize(horizontal: false, vertical: true)
                            .layoutPriority(1)
                        Button("Send") {
                            guard !outgoingMessage.isEmpty else { return }
                            let body = outgoingMessage
                            outgoingMessage = ""
                            Task { await harnessVm.sendChannelMessage(id: selectedChannelId, body: body) }
                        }
                        .buttonStyle(.borderedProminent)
                    }
                }
            }
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle("Channels")
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button { showConnectSheet = true } label: { Image(systemName: "plus") }
            }
            ToolbarItem(placement: .navigationBarLeading) {
                Button { Task { await harnessVm.refreshChannels() } } label: { Image(systemName: "arrow.clockwise") }
            }
        }
        .task { await harnessVm.refreshChannels() }
        .sheet(isPresented: $showConnectSheet) {
            ConnectChannelSheet { kind, name, endpoint, token in
                Task { await harnessVm.connectChannel(kind: kind, name: name, endpoint: endpoint, token: token) }
            }
        }
    }
}

private struct ConnectChannelSheet: View {
    let onConnect: (String, String, String, String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var kind = "slack"
    @State private var name = ""
    @State private var endpoint = ""
    @State private var token = ""

    var body: some View {
        NavigationStack {
            Form {
                Picker("Channel Type", selection: $kind) {
                    Text("Slack").tag("slack")
                    Text("Discord").tag("discord")
                    Text("Telegram").tag("telegram")
                    Text("Webhook").tag("webhook")
                    Text("Local Relay").tag("local")
                }
                TextField("Channel Name", text: $name)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                TextField("Control-plane URL (optional)", text: $endpoint)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                SecureField("Channel credential", text: $token)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            }
            .scrollDismissesKeyboard(.interactively)
            .navigationTitle("Connect Channel")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Connect") {
                        onConnect(kind, name, endpoint, token)
                        dismiss()
                    }
                    .disabled(name.isEmpty)
                }
            }
        }
    }
}
