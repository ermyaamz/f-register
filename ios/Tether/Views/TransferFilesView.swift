import PhotosUI
import SwiftUI
import UniformTypeIdentifiers
import TetherCore

/// Link › Transfer Files (owner, 2026-12-13): the Galaxy's photos, videos and Download folder, and sending from this
/// iPhone to the Galaxy, over Wi-Fi with no internet (see `FilesExtension`).
struct TransferFilesView: View {
    @Environment(\.appModel) private var model
    @StateObject private var ft = FileTransfer()
    @State private var kind: FileTransfer.Kind = .image
    @State private var selecting = false
    @State private var selected: Set<String> = []
    @State private var pickPhotos = false
    @State private var pickFiles = false
    @State private var picked: [PhotosPickerItem] = []

    var body: some View {
        content
            .navigationTitle("Transfer Files")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if ft.phase == .ready {
                    ToolbarItem(placement: .navigationBarTrailing) {
                        Menu {
                            Button { pickPhotos = true } label: { Label("Photos & Videos", systemImage: "photo.on.rectangle") }
                            Button { pickFiles = true } label: { Label("Files", systemImage: "folder") }
                        } label: {
                            Label("Send to Galaxy", systemImage: "square.and.arrow.up")
                        }
                        .disabled(ft.busy != nil)
                    }
                    ToolbarItem(placement: .navigationBarLeading) {
                        Button(selecting ? "Cancel" : "Select") { selecting.toggle(); selected = [] }
                            .disabled(ft.items.isEmpty)
                    }
                }
            }
            .safeAreaInset(edge: .bottom, spacing: 0) { bottomBar }
            .photosPicker(isPresented: $pickPhotos, selection: $picked, maxSelectionCount: 30, matching: .any(of: [.images, .videos]))
            .fileImporter(isPresented: $pickFiles, allowedContentTypes: [.item], allowsMultipleSelection: true) { r in
                guard case .success(let urls) = r else { return }
                let copies = urls.compactMap { u -> URL? in
                    let ok = u.startAccessingSecurityScopedResource(); defer { if ok { u.stopAccessingSecurityScopedResource() } }
                    return try? FileTransfer.copyForSending(u)
                }
                Task { await ft.send(copies) }
            }
            .onChangeCompat(of: picked) { items in
                guard !items.isEmpty else { return }
                picked = []
                Task {
                    ft.busy = String(localized: "Preparing…")
                    var urls: [URL] = []
                    for i in items { if let m = try? await i.loadTransferable(type: PickedMedia.self) { urls.append(m.url) } }
                    ft.busy = nil
                    await ft.send(urls)
                }
            }
            .task { if ft.base == nil { await ft.connect(model) } }
            .alert(ft.notice ?? "", isPresented: Binding(get: { ft.notice != nil }, set: { if !$0 { ft.notice = nil } })) {
                Button("OK", role: .cancel) {}
            }
    }

    @ViewBuilder private var content: some View {
        switch ft.phase {
        case .connecting:
            VStack(spacing: 12) { ProgressView(); Text("Connecting to the Galaxy…").foregroundStyle(.secondary) }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        case .unsupported:
            message("iphone.and.arrow.forward", "Update the Galaxy app",
                    "The Twin app on the Galaxy doesn't know file transfer yet. Install the new Android build, then come back.")
        case .failed(let why):
            message("exclamationmark.triangle", "Couldn't start", why)
        case .noNetwork:
            noNetwork
        case .ready:
            browser
        }
    }

    private func message(_ icon: String, _ title: LocalizedStringKey, _ text: String, retry: Bool = true) -> some View {
        VStack(spacing: 14) {
            Image(systemName: icon).font(.system(size: 40)).foregroundStyle(.secondary)
            Text(title).font(.title3.weight(.semibold))
            Text(verbatim: text).multilineTextAlignment(.center).foregroundStyle(.secondary)
            if retry { Button("Try Again") { Task { await ft.connect(model) } }.buttonStyle(.borderedProminent) }
        }
        .padding(32)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private var noNetwork: some View {
        VStack(spacing: 14) {
            Image(systemName: "wifi.exclamationmark").font(.system(size: 40)).foregroundStyle(.secondary)
            Text("Join the Galaxy's Wi-Fi").font(.title3.weight(.semibold))
            Text("Files go over Wi-Fi (no internet needed). Put both phones on the same Wi-Fi, or turn on the Galaxy's hotspot and join it in Settings › Wi-Fi on this iPhone.")
                .multilineTextAlignment(.center).foregroundStyle(.secondary)
            Button { model.setNet("hotspot", on: true) } label: { Label("Turn On Galaxy Hotspot", systemImage: "personalhotspot") }
                .buttonStyle(.bordered)
            Button { if let u = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(u) } } label: {
                Label("Open Settings", systemImage: "gear")
            }
            .buttonStyle(.bordered)
            Button("Try Again") { Task { await ft.connect(model) } }.buttonStyle(.borderedProminent)
        }
        .padding(32)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private var browser: some View {
        VStack(spacing: 0) {
            Picker("Kind", selection: $kind) {
                ForEach(FileTransfer.Kind.allCases) { Text($0.title).tag($0) }
            }
            .pickerStyle(.segmented)
            .padding(.horizontal, 16).padding(.vertical, 8)
            .onChangeCompat(of: kind) { k in ft.kind = k; selected = []; Task { await ft.reload() } }

            if ft.items.isEmpty && !ft.loading {
                Text(kind == .file ? "No files in the Galaxy's Download folder." : "Nothing here yet.")
                    .foregroundStyle(.secondary).frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if kind == .file {
                List(ft.items) { i in
                    fileRow(i).contentShape(Rectangle()).onTapGesture { tap(i) }
                        .onAppear { if i == ft.items.last { Task { await ft.more() } } }
                }
                .listStyle(.plain)
                .refreshable { await ft.reload() }
            } else {
                ScrollView {
                    LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 2), count: 3), spacing: 2) {
                        ForEach(ft.items) { i in
                            tile(i).onTapGesture { tap(i) }
                                .onAppear { if i == ft.items.last { Task { await ft.more() } } }
                        }
                    }
                    if ft.loading { ProgressView().padding() }
                }
                .refreshable { await ft.reload() }
            }
        }
    }

    private func tile(_ i: FileTransfer.Item) -> some View {
        Color(.secondarySystemFill)
            .aspectRatio(1, contentMode: .fit)
            .overlay {
                AsyncImage(url: ft.thumb(i)) { img in img.resizable().scaledToFill() } placeholder: { Color.clear }
            }
            .clipped()
            .overlay(alignment: .bottomTrailing) {
                if let d = i.dur {
                    Text(verbatim: Self.duration(d)).font(.caption2.weight(.semibold)).foregroundStyle(.white)
                        .shadow(radius: 2).padding(5)
                }
            }
            .overlay(alignment: .topTrailing) {
                if selecting {
                    Image(systemName: selected.contains(i.id) ? "checkmark.circle.fill" : "circle")
                        .font(.system(size: 22)).foregroundStyle(.white, selected.contains(i.id) ? Color.accentColor : .clear)
                        .shadow(radius: 2).padding(5)
                }
            }
            .contentShape(Rectangle())
    }

    private func fileRow(_ i: FileTransfer.Item) -> some View {
        HStack(spacing: 12) {
            if selecting {
                Image(systemName: selected.contains(i.id) ? "checkmark.circle.fill" : "circle")
                    .font(.system(size: 22)).foregroundStyle(selected.contains(i.id) ? Color.accentColor : .secondary)
            }
            Image(systemName: "doc.fill").font(.system(size: 26)).foregroundStyle(.secondary).frame(width: 34)
            VStack(alignment: .leading, spacing: 2) {
                Text(verbatim: i.name).lineLimit(1)
                Text(verbatim: ByteCountFormatter.string(fromByteCount: i.size, countStyle: .file) + " · "
                     + Date(timeIntervalSince1970: Double(i.date) / 1000).formatted(date: .abbreviated, time: .shortened))
                    .font(.caption).foregroundStyle(.secondary)
            }
            Spacer()
        }
        .padding(.vertical, 2)
    }

    private func tap(_ i: FileTransfer.Item) {
        guard ft.busy == nil else { return }
        if selecting {
            if selected.contains(i.id) { selected.remove(i.id) } else { selected.insert(i.id) }
        } else {
            Task { await ft.receive([i]) }
        }
    }

    @ViewBuilder private var bottomBar: some View {
        if let b = ft.busy {
            VStack(spacing: 6) {
                Text(verbatim: b).font(.subheadline).lineLimit(1)
                ProgressView(value: ft.progress)
            }
            .padding(14)
            .background(.bar)
        } else if selecting && !selected.isEmpty {
            Button {
                let list = ft.items.filter { selected.contains($0.id) }
                selecting = false; selected = []
                Task { await ft.receive(list) }
            } label: {
                Text(kind == .file ? "Receive \(selected.count)" : "Save \(selected.count) to iPhone")
                    .font(.headline).frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .padding(14)
            .background(.bar)
        }
    }

    static func duration(_ ms: Int64) -> String {
        let s = Int(ms / 1000)
        return s >= 3600 ? String(format: "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String(format: "%d:%02d", s / 60, s % 60)
    }
}
