import SwiftUI

struct ProvidersView: View {
    @EnvironmentObject var harnessVm: HarnessViewModel
    @State private var credentialTarget: HarnessProvider?
    @State private var routeTarget: HarnessProvider?
    @State private var showOAuthAppSheet: Bool = false

    var body: some View {
        NavigationStack {
            List {
                Section("Active Chat Route") {
                    VStack(alignment: .leading, spacing: 6) {
                        Text(harnessVm.activeConfig.isLocalRoute
                             ? "On-Device Local Model (SDX)"
                             : "\(harnessVm.activeConfig.provider)\(harnessVm.activeConfig.model.isEmpty ? "" : " / \(harnessVm.activeConfig.model)")")
                            .font(.headline)
                        if !harnessVm.activeConfig.credentialName.isEmpty {
                            Text("Account: \(harnessVm.activeConfig.credentialName)")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        HStack {
                            Button("Use On-Device Local") {
                                Task { await harnessVm.setActiveRoute(provider: "kompile-local", model: "") }
                            }
                            .buttonStyle(.bordered)
                            Button("OAuth App Config") {
                                showOAuthAppSheet = true
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                    .padding(.vertical, 4)
                }

                if let banner = harnessVm.statusBanner {
                    Section {
                        Text(banner).font(.caption).foregroundStyle(.green)
                    }
                }
                if let err = harnessVm.errorBanner {
                    Section {
                        Text(err).font(.caption).foregroundStyle(.red)
                    }
                }

                if let oauth = harnessVm.oauthSession {
                    Section("Active OAuth Login (\(oauth.provider))") {
                        Text("Status: \(oauth.status)").font(.subheadline.bold())
                        if !oauth.userCode.isEmpty {
                            Text("Code: \(oauth.userCode)")
                                .font(.system(.body, design: .monospaced))
                                .textSelection(.enabled)
                        }
                        if !oauth.verificationUri.isEmpty, let url = URL(string: oauth.verificationUri) {
                            Link("Open Verification Page", destination: url)
                        } else if !oauth.authorizeUrl.isEmpty, let url = URL(string: oauth.authorizeUrl) {
                            Link("Open Authorization Page", destination: url)
                        }
                        HStack {
                            Button("Check Status") {
                                Task { await harnessVm.pollOAuth() }
                            }
                            .buttonStyle(.borderedProminent)
                            Button("Cancel", role: .destructive) {
                                Task { await harnessVm.cancelOAuth() }
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                }

                Section("Providers") {
                    if harnessVm.providers.isEmpty {
                        Text("Link KompileHarness.xcframework or refresh to configure providers.")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    ForEach(harnessVm.providers) { provider in
                        VStack(alignment: .leading, spacing: 6) {
                            HStack {
                                Text(provider.displayName).font(.headline)
                                Spacer()
                                Text(provider.hasCredentials ? "Configured" : "Not configured")
                                    .font(.caption.bold())
                                    .foregroundStyle(provider.hasCredentials ? .green : .secondary)
                            }
                            if !provider.statusText.isEmpty {
                                Text(provider.statusText)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            if !provider.accounts.isEmpty {
                                Text("Accounts: \(provider.accounts.joined(separator: ", "))")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            HStack(spacing: 8) {
                                if provider.name == "kompile-local" {
                                    Button("Use Local SDX") {
                                        Task {
                                            await harnessVm.setActiveRoute(provider: "kompile-local", model: "")
                                            harnessVm.selectedTab = 0
                                        }
                                    }
                                    .buttonStyle(.borderedProminent)
                                } else {
                                    if provider.supportsApiKey {
                                        Button("Set Key") {
                                            credentialTarget = provider
                                        }
                                        .buttonStyle(.bordered)
                                    }
                                    if provider.supportsOAuth {
                                        Button("OAuth Login") {
                                            Task { await harnessVm.startOAuth(provider: provider.name) }
                                        }
                                        .buttonStyle(.bordered)
                                    }
                                    Button(provider.name == "kompile-peer" ? "Select Peer Model" : "Select Model") {
                                        routeTarget = provider
                                        Task { await harnessVm.discoverModels(provider: provider.name) }
                                    }
                                    .buttonStyle(.borderedProminent)
                                }
                            }
                            .font(.caption)
                        }
                        .padding(.vertical, 4)
                    }
                }
            }
            .navigationTitle("Providers & Auth")
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button {
                        Task { await harnessVm.refreshProvidersAndConfig() }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                }
            }
            .task {
                await harnessVm.refreshProvidersAndConfig()
            }
            .sheet(item: $credentialTarget) { provider in
                ProviderCredentialSheet(provider: provider) { account, secret in
                    Task { await harnessVm.saveProviderCredential(provider: provider.name, account: account, secret: secret) }
                }
            }
            .sheet(item: $routeTarget) { provider in
                ProviderModelPickerSheet(provider: provider)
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
}

private struct ProviderCredentialSheet: View {
    let provider: HarnessProvider
    let onSave: (String, String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var account: String = "default"
    @State private var secret: String = ""

    var body: some View {
        NavigationStack {
            Form {
                TextField("Account label", text: $account)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                SecureField("Provider credential", text: $secret)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            }
            .scrollDismissesKeyboard(.interactively)
            .navigationTitle("Credential: \(provider.displayName)")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") {
                        onSave(account, secret)
                        dismiss()
                    }
                    .disabled(secret.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }
        }
    }
}

private struct ProviderModelPickerSheet: View {
    let provider: HarnessProvider
    @EnvironmentObject var harnessVm: HarnessViewModel
    @Environment(\.dismiss) private var dismiss
    @State private var customModel: String = ""

    var body: some View {
        NavigationStack {
            List {
                Section("Custom Model ID") {
                    TextField(provider.name == "kompile-peer" ? "Peer Model ID (<peer>/<model>)" : "Model ID", text: $customModel)
                        .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                        .textInputAutocapitalization(.never)
                        .disableAutocorrection(true)
                    Button("Use Custom Model") {
                        Task {
                            await harnessVm.setActiveRoute(
                                provider: provider.name,
                                model: customModel.trimmingCharacters(in: .whitespacesAndNewlines),
                                credentialName: provider.activeAccount
                            )
                            harnessVm.selectedTab = 0
                            dismiss()
                        }
                    }
                    .disabled(customModel.trimmingCharacters(in: .whitespaces).isEmpty)
                }

                if !harnessVm.modelsErrors.isEmpty {
                    Section("Discovery Notices") {
                        ForEach(harnessVm.modelsErrors, id: \.self) { err in
                            Text(err)
                                .font(.caption)
                                .foregroundStyle(.orange)
                        }
                    }
                }

                Section("Discovered Models") {
                    if harnessVm.modelsLoading {
                        ProgressView()
                    } else if harnessVm.discoveredModels.isEmpty {
                        Text(
                            harnessVm.modelsMessage
                                ?? (provider.name == "kompile-peer"
                                    ? "No peer models found. Start your peer with `kompile peer listen --bind 0.0.0.0 --port 7337 --allow-models --only skills,memories,roles,transcripts --yes`."
                                    : "No models returned.")
                        )
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    } else {
                        ForEach(harnessVm.discoveredModels) { model in
                            Button {
                                Task {
                                    await harnessVm.setActiveRoute(
                                        provider: provider.name,
                                        model: model.id,
                                        credentialName: provider.activeAccount
                                    )
                                    harnessVm.selectedTab = 0
                                    dismiss()
                                }
                            } label: {
                                VStack(alignment: .leading, spacing: 2) {
                                    HStack {
                                        Text(model.name).font(.body)
                                        if !model.peer.isEmpty {
                                            Spacer()
                                            Text(model.peer)
                                                .font(.caption2.bold())
                                                .padding(.horizontal, 6)
                                                .padding(.vertical, 2)
                                                .background(Color.blue.opacity(0.15))
                                                .foregroundStyle(.blue)
                                                .clipShape(Capsule())
                                        }
                                    }
                                    Text(model.contextWindow > 0 ? "\(model.id) • ctx \(model.contextWindow)" : model.id)
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                }
            }
            .scrollDismissesKeyboard(.interactively)
            .navigationTitle("Select \(provider.displayName) Model")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
                }
                ToolbarItem(placement: .primaryAction) {
                    Button {
                        Task { await harnessVm.discoverModels(provider: provider.name) }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .disabled(harnessVm.modelsLoading)
                }
            }
        }
    }
}

struct OAuthAppRegistrationSheet: View {
    let onSave: (String, String, String, String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var provider: String = "google"
    @State private var clientId: String = ""
    @State private var clientSecret: String = ""
    @State private var redirectUri: String = "http://localhost:8743/oauth/callback"

    var body: some View {
        NavigationStack {
            Form {
                TextField("Provider (e.g. google, github, openai)", text: $provider)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                TextField("Client ID", text: $clientId)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                SecureField("Client secret", text: $clientSecret)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                TextField("Redirect URI", text: $redirectUri)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            }
            .scrollDismissesKeyboard(.interactively)
            .navigationTitle("Register OAuth App")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") {
                        onSave(provider, clientId, clientSecret, redirectUri)
                        dismiss()
                    }
                    .disabled(provider.isEmpty || clientId.isEmpty)
                }
            }
        }
    }
}
