import SwiftUI

struct IntegrationsView: View {
    @EnvironmentObject var harnessVm: HarnessViewModel
    @State private var connectTarget: HarnessIntegrationItem?
    @State private var showOAuthAppSheet = false

    var body: some View {
        List {
            if let banner = harnessVm.statusBanner {
                Section { Text(banner).font(.caption).foregroundStyle(.green) }
            }
            if let err = harnessVm.errorBanner {
                Section { Text(err).font(.caption).foregroundStyle(.red) }
            }

            Section("OAuth Applications") {
                Button("Register OAuth App Client") {
                    showOAuthAppSheet = true
                }
            }

            Section("External Integrations") {
                if harnessVm.integrations.isEmpty {
                    Text("No integrations discovered.").font(.caption).foregroundStyle(.secondary)
                }
                ForEach(harnessVm.integrations) { item in
                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            Text(item.displayName).font(.headline)
                            Spacer()
                            Text(item.connected ? "Connected" : "Disconnected")
                                .font(.caption.bold())
                                .foregroundStyle(item.connected ? .green : .secondary)
                        }
                        if !item.account.isEmpty {
                            Text("Account: \(item.account)").font(.caption).foregroundStyle(.secondary)
                        }
                        HStack(spacing: 8) {
                            if item.connected {
                                Button("Test") { Task { await harnessVm.testIntegration(name: item.name) } }
                                Button("Disconnect", role: .destructive) {
                                    Task { await harnessVm.disconnectIntegration(name: item.name) }
                                }
                            } else {
                                Button("Connect") { connectTarget = item }
                            }
                        }
                        .buttonStyle(.bordered)
                        .font(.caption)
                    }
                    .padding(.vertical, 4)
                }
            }
        }
        .navigationTitle("Integrations")
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button { Task { await harnessVm.refreshIntegrations() } } label: {
                    Image(systemName: "arrow.clockwise")
                }
            }
        }
        .task { await harnessVm.refreshIntegrations() }
        .sheet(item: $connectTarget) { item in
            ConnectIntegrationSheet(item: item) { secret in
                Task { await harnessVm.connectIntegration(name: item.name, secret: secret) }
            }
        }
        .sheet(isPresented: $showOAuthAppSheet) {
            OAuthAppRegistrationSheet { provider, clientId, clientSecret, redirectUri in
                Task {
                    await harnessVm.saveOAuthClient(
                        provider: provider,
                        clientId: clientId,
                        clientSecret: clientSecret,
                        redirectUri: redirectUri
                    )
                }
            }
        }
    }
}

private struct ConnectIntegrationSheet: View {
    let item: HarnessIntegrationItem
    let onConnect: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var secret = ""

    var body: some View {
        NavigationStack {
            Form {
                SecureField("Access token or secret", text: $secret)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            }
            .scrollDismissesKeyboard(.interactively)
            .navigationTitle("Connect \(item.displayName)")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Connect") {
                        onConnect(secret)
                        dismiss()
                    }
                    .disabled(secret.isEmpty)
                }
            }
        }
    }
}
