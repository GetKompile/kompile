import SwiftUI

struct SourcesView: View {
    @EnvironmentObject var harnessVm: HarnessViewModel
    @State private var showAddSheet = false
    @State private var browsingSourceName: String?

    var body: some View {
        NavigationStack {
            List {
                if let banner = harnessVm.statusBanner {
                    Section { Text(banner).font(.caption).foregroundStyle(.green) }
                }
                if let err = harnessVm.errorBanner {
                    Section { Text(err).font(.caption).foregroundStyle(.red) }
                }

                Section("Discovery & Auto-Attach") {
                    HStack {
                        Button("Discover Backends") {
                            Task { await harnessVm.discoverSources() }
                        }
                        .buttonStyle(.bordered)
                        Button("Auto-Attach") {
                            Task { await harnessVm.autoAttachSources() }
                        }
                        .buttonStyle(.borderedProminent)
                    }
                    if !harnessVm.discoveredSources.isEmpty {
                        ForEach(harnessVm.discoveredSources) { item in
                            VStack(alignment: .leading) {
                                Text(item.name).font(.subheadline.bold())
                                Text("\(item.kind) • \(item.pathOrUrl)")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }
                }

                Section("Connected Sources") {
                    if harnessVm.sources.isEmpty {
                        Text("No sources configured yet.").font(.caption).foregroundStyle(.secondary)
                    }
                    ForEach(harnessVm.sources) { source in
                        VStack(alignment: .leading, spacing: 6) {
                            HStack {
                                Text(source.name).font(.headline)
                                Spacer()
                                Text(source.status).font(.caption).foregroundStyle(.secondary)
                            }
                            Text("\(source.kind) • \(source.pathOrUrl)")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    Button("Sync") { Task { await harnessVm.syncSource(id: source.id) } }
                                    Button("Test") { Task { await harnessVm.testSource(id: source.id) } }
                                    Button("Browse") {
                                        browsingSourceName = source.name
                                        Task { await harnessVm.browseSource(id: source.id) }
                                    }
                                    Button("Push") { Task { await harnessVm.pushSource(id: source.id) } }
                                    Button("Remove", role: .destructive) {
                                        Task { await harnessVm.removeSource(id: source.id) }
                                    }
                                }
                                .buttonStyle(.bordered)
                                .font(.caption)
                            }
                        }
                        .padding(.vertical, 4)
                    }
                }

                if let browseTitle = browsingSourceName {
                    Section("Browse: \(browseTitle)") {
                        if harnessVm.sourceBrowseEntries.isEmpty {
                            Text("No entries.").font(.caption).foregroundStyle(.secondary)
                        } else {
                            ForEach(harnessVm.sourceBrowseEntries, id: \.self) { entry in
                                Text(entry).font(.system(.caption, design: .monospaced))
                            }
                        }
                    }
                }

                Section("Blob Stores") {
                    if harnessVm.blobBackends.isEmpty {
                        Text("No blob backends configured.").font(.caption).foregroundStyle(.secondary)
                    }
                    ForEach(harnessVm.blobBackends) { blob in
                        HStack {
                            VStack(alignment: .leading) {
                                Text(blob.name).font(.subheadline.bold())
                                Text("\(blob.provider) • \(blob.localPath)")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            Button("Test") {
                                Task { await harnessVm.testBlobBackend(name: blob.name) }
                            }
                            .buttonStyle(.bordered)
                            .font(.caption)
                        }
                    }
                }
            }
            .navigationTitle("Sources & Blobs")
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button { showAddSheet = true } label: { Image(systemName: "plus") }
                }
                ToolbarItem(placement: .navigationBarLeading) {
                    Button { Task { await harnessVm.refreshSources() } } label: { Image(systemName: "arrow.clockwise") }
                }
            }
            .task { await harnessVm.refreshSources() }
            .sheet(isPresented: $showAddSheet) {
                AddSourceSheet { name, kind, pathOrUrl in
                    Task { await harnessVm.addSource(name: name, kind: kind, pathOrUrl: pathOrUrl) }
                }
            }
        }
    }
}

private struct AddSourceSheet: View {
    let onAdd: (String, String, String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var kind = "local"
    @State private var pathOrUrl = ""

    var body: some View {
        NavigationStack {
            Form {
                TextField("Source name", text: $name)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
                Picker("Kind", selection: $kind) {
                    Text("Local").tag("local")
                    Text("Git").tag("git")
                    Text("S3 / R2").tag("s3")
                    Text("WebDAV / Nextcloud").tag("webdav")
                    Text("Peer").tag("peer")
                }
                TextField("Path or URI", text: $pathOrUrl)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .leading)
            }
            .scrollDismissesKeyboard(.interactively)
            .navigationTitle("Add Source")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Add") {
                        onAdd(name, kind, pathOrUrl)
                        dismiss()
                    }
                    .disabled(name.isEmpty || pathOrUrl.isEmpty)
                }
            }
        }
    }
}
