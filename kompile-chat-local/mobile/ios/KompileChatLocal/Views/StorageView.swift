import SwiftUI

struct StorageView: View {
    @EnvironmentObject var harnessVm: HarnessViewModel
    @State private var gcDays: Int = 14
    @State private var logDays: Int = 7

    var body: some View {
        List {
            if let banner = harnessVm.statusBanner {
                Section { Text(banner).font(.caption).foregroundStyle(.green) }
            }
            if let err = harnessVm.errorBanner {
                Section { Text(err).font(.caption).foregroundStyle(.red) }
            }

            Section("Disk Usage Summary") {
                LabeledContent("Total Harness Storage", value: formatBytes(harnessVm.storageState.totalBytes))
                ForEach(harnessVm.storageState.subsystems) { item in
                    Button {
                        Task { await harnessVm.browseStorage(path: item.path) }
                    } label: {
                        HStack {
                            Text(item.label)
                            Spacer()
                            Text(formatBytes(item.sizeBytes))
                                .foregroundStyle(.secondary)
                        }
                    }
                }
            }

            Section("Maintenance & Garbage Collection") {
                HStack {
                    Button("GC Dry-Run") { Task { await harnessVm.runStorageGc(dryRun: true) } }
                    Button("Run GC") { Task { await harnessVm.runStorageGc(dryRun: false) } }
                }
                .buttonStyle(.bordered)
                HStack {
                    Button("Clear Caches") { Task { await harnessVm.clearStorageCaches() } }
                    Button("Clear Temp") { Task { await harnessVm.clearStorageTmp() } }
                }
                .buttonStyle(.bordered)
                if let gc = harnessVm.lastGcSummary {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(gc.dryRun ? "Last GC Dry-Run" : "Last GC Run").font(.caption.bold())
                        Text("Items: \(gc.itemsAffected) • Reclaimed: \(formatBytes(gc.reclaimedBytes))")
                            .font(.caption)
                        Text(gc.report).font(.caption2).foregroundStyle(.secondary)
                    }
                }
            }

            Section("Retention Policy") {
                Stepper("GC Retention: \(gcDays) days", value: $gcDays, in: 1...365)
                Stepper("Log Retention: \(logDays) days", value: $logDays, in: 1...90)
                Button("Save Retention Config") {
                    Task { await harnessVm.saveStorageConfig(gcRetentionDays: gcDays, logRetentionDays: logDays) }
                }
            }

            Section("Largest Entries Browser") {
                if harnessVm.storageBrowseItems.isEmpty {
                    Text("Tap any subsystem above to inspect files.").font(.caption).foregroundStyle(.secondary)
                }
                ForEach(harnessVm.storageBrowseItems) { entry in
                    HStack {
                        Image(systemName: entry.isDirectory ? "folder" : "doc")
                            .foregroundStyle(.secondary)
                        VStack(alignment: .leading) {
                            Text(entry.name).font(.caption)
                            Text(entry.path).font(.caption2).foregroundStyle(.secondary)
                        }
                        Spacer()
                        Text(formatBytes(entry.sizeBytes)).font(.caption2).foregroundStyle(.secondary)
                    }
                }
            }
        }
        .navigationTitle("Storage & GC")
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button { Task { await harnessVm.refreshStorage() } } label: {
                    Image(systemName: "arrow.clockwise")
                }
            }
        }
        .task {
            await harnessVm.refreshStorage()
            gcDays = harnessVm.storageState.gcRetentionDays
            logDays = harnessVm.storageState.logRetentionDays
        }
    }

    private func formatBytes(_ bytes: Int64) -> String {
        ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file)
    }
}
