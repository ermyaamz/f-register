import Perception
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers
import TetherCore

/// Link › Transfer Files (owner, 2026-12-13): the Galaxy's photos, videos and Download folder, and sending from this
/// iPhone to the Galaxy, over Wi-Fi with no internet (see `FilesExtension`).
/// v17 (owner, 2026-12-16): always in selection mode (tap to pick, Transfer at the top right), no share menu at the top,
/// a two-step hotspot guide, and an in-page progress card and toast instead of alerts.
struct TransferFilesView: View {
    @Environment(\.appModel) private var model
    @StateObject private var ft = FileTransfer()
    @State private var kind: FileTransfer.Kind = .image
    @State private var selected: Set<String> = []
    @State private var pickPhotos = false
    @State private var pickFiles = false
    @State private var picked: [PhotosPickerItem] = []
    @State private var toastTask: Task<Void, Never>?
    @State private var toast: (text: String, error: Bool)?

    var body: some View { WithPerceptionTracking { page } }

    private var page: some View {
        content
            .navigationTitle("Transfer Files")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if ft.phase == .ready {
                    ToolbarItem(placement: .navigationBarTrailing) {
                        Button(action: transfer) {
                            Text(selected.isEmpty ? "Transfer" : "Transfer (\(selected.count))").fontWeight(.semibold)
                        }
                        .disabled(selected.isEmpty || ft.busy != nil)
                        .accessibilityIdentifier("transfer.go")
                    }
                }
            }
            .safeAreaInset(edge: .bottom, spacing: 0) { bottomBar }
            .overlay(alignment: .top) { toastView }
            .animation(.spring(response: 0.38, dampingFraction: 0.86), value: ft.busy != nil)
            .animation(.spring(response: 0.38, dampingFraction: 0.86), value: toast?.text)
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
            // Back from Settings › Wi-Fi: try again on its own.
            .onReceive(NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)) { _ in
                if ft.phase == .noNetwork { Task { await ft.connect(model) } }
            }
            .onReceive(ft.$notice) { n in
                guard let n else { return }
                ft.notice = nil
                show(n, error: ft.noticeIsError)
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

    private func message(_ icon: String, _ title: LocalizedStringKey, _ text: String) -> some View {
        VStack(spacing: 14) {
            Image(systemName: icon).font(.system(size: 40)).foregroundStyle(.secondary)
            Text(title).font(.title3.weight(.semibold))
            Text(verbatim: text).multilineTextAlignment(.center).foregroundStyle(.secondary)
            Button("Try Again") { Task { await ft.connect(model) } }.buttonStyle(.borderedProminent)
        }
        .padding(32)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

// MARK: - No shared Wi-Fi: two steps

extension TransferFilesView {
    fileprivate var noNetwork: some View {
        let on = model.net?.hotspot == true
        let turning = model.netPending == "hotspot"
        return ScrollView {
            VStack(spacing: 18) {
                Image(systemName: "wifi.exclamationmark").font(.system(size: 44)).foregroundStyle(.secondary).padding(.top, 24)
                Text("Connect the Phones").font(.title3.weight(.semibold))
                Text("Files go over Wi-Fi, no internet needed.")
                    .multilineTextAlignment(.center).foregroundStyle(.secondary)
                VStack(spacing: 10) {
                    TransferStep(number: 1, title: on ? "Android's Hotspot Is On" : "Turn On Android's Hotspot",
                                 icon: "personalhotspot", done: on, working: turning) {
                        model.setNet("hotspot", on: true)
                    }
                    .disabled(on || turning || !model.linkState.isConnected)
                    .accessibilityIdentifier("transfer.hotspot")
                    TransferStep(number: 2, title: "Join It in iPhone Wi-Fi", icon: "wifi", done: false, working: false,
                                 action: Self.openWiFiSettings)
                        .accessibilityIdentifier("transfer.wifi")
                }
                .animation(.spring(response: 0.35, dampingFraction: 0.85), value: on)
                .animation(.spring(response: 0.35, dampingFraction: 0.85), value: turning)
                Button { Task { await ft.connect(model) } } label: {
                    Text("Try Again").font(.headline).frame(maxWidth: .infinity).padding(.vertical, 4)
                }
                .buttonStyle(.borderedProminent)
                Text("Already on the same Wi-Fi? Just tap Try Again.")
                    .font(.footnote).foregroundStyle(.secondary).multilineTextAlignment(.center)
            }
            .padding(24)
        }
    }

    /// Settings › Wi-Fi itself (not Twin's page in Settings); Settings' main page where that link is refused.
    static func openWiFiSettings() {
        let app = UIApplication.shared
        guard let wifi = URL(string: "App-Prefs:WIFI") else { return }
        app.open(wifi) { ok in
            if !ok, let root = URL(string: "App-Prefs:") { app.open(root) }
        }
    }
}

private struct TransferStep: View {
    let number: Int
    let title: LocalizedStringKey
    let icon: String
    let done: Bool
    let working: Bool
    let action: () -> Void
    @Environment(\.isEnabled) private var enabled

    var body: some View {
        Button(action: action) {
            HStack(spacing: 14) {
                ZStack {
                    Circle().fill(done ? Color.green : Color.accentColor.opacity(0.15))
                    if done {
                        Image(systemName: "checkmark").font(.system(size: 14, weight: .bold)).foregroundStyle(.white)
                            .transition(.scale.combined(with: .opacity))
                    } else {
                        Text(verbatim: "\(number)").font(.subheadline.weight(.bold)).foregroundStyle(Color.accentColor)
                    }
                }
                .frame(width: 30, height: 30)
                Label(title, systemImage: icon)
                    .font(.body.weight(.semibold))
                    .foregroundStyle(done ? Color.secondary : Color.primary)
                Spacer(minLength: 0)
                if working { ProgressView() }
                else if !done { Image(systemName: "chevron.right").font(.footnote.weight(.semibold)).foregroundStyle(.tertiary) }
            }
            .padding(.horizontal, 16).padding(.vertical, 14)
            .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 16, style: .continuous))
            .opacity(enabled || done ? 1 : 0.5)
            .contentShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
        }
        .buttonStyle(.plain)
    }
}

// MARK: - Browser: tap to pick, Transfer at the top right

extension TransferFilesView {
    fileprivate var browser: some View {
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
                    fileRow(i).contentShape(Rectangle()).onTapGesture { toggle(i) }
                        .onAppear { if i == ft.items.last { Task { await ft.more() } } }
                }
                .listStyle(.plain)
                .refreshable { await ft.reload() }
            } else {
                ScrollView {
                    LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 2), count: 3), spacing: 2) {
                        ForEach(ft.items) { i in
                            TransferTile(url: ft.thumb(i), duration: i.dur.map(Self.duration), picked: selected.contains(i.id))
                                .onTapGesture { toggle(i) }
                                .onAppear { if i == ft.items.last { Task { await ft.more() } } }
                        }
                    }
                    if ft.loading { ProgressView().padding() }
                }
                .refreshable { await ft.reload() }
            }
        }
    }

    fileprivate func fileRow(_ i: FileTransfer.Item) -> some View {
        let on = selected.contains(i.id)
        return HStack(spacing: 12) {
            Image(systemName: on ? "checkmark.circle.fill" : "circle")
                .font(.system(size: 22)).foregroundStyle(on ? Color.accentColor : Color.secondary)
                .animation(.spring(response: 0.25, dampingFraction: 0.7), value: on)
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

    fileprivate func toggle(_ i: FileTransfer.Item) {
        guard ft.busy == nil else { return }
        if selected.contains(i.id) { selected.remove(i.id) } else { selected.insert(i.id) }
        UISelectionFeedbackGenerator().selectionChanged()
    }

    fileprivate func transfer() {
        let list = ft.items.filter { selected.contains($0.id) }
        guard !list.isEmpty, ft.busy == nil else { return }
        selected = []
        Task { await ft.receive(list) }
    }

    static func duration(_ ms: Int64) -> String {
        let s = Int(ms / 1000)
        return s >= 3600 ? String(format: "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String(format: "%d:%02d", s / 60, s % 60)
    }
}

/// One photo or video: the Galaxy's thumbnail, its length, and a Photos-like pick mark.
private struct TransferTile: View {
    let url: URL?
    let duration: String?
    let picked: Bool

    var body: some View {
        Color(.secondarySystemFill)
            .aspectRatio(1, contentMode: .fit)
            .overlay {
                AsyncImage(url: url, transaction: Transaction(animation: .easeOut(duration: 0.2))) { phase in
                    if let img = phase.image { img.resizable().scaledToFill().transition(.opacity) } else { Color.clear }
                }
            }
            .clipped()
            .overlay { if picked { Color.white.opacity(0.22) } }
            .overlay(alignment: .bottomLeading) {
                if let duration {
                    Text(verbatim: duration).font(.caption2.weight(.semibold)).foregroundStyle(.white)
                        .shadow(radius: 2).padding(5)
                }
            }
            .overlay(alignment: .bottomTrailing) {
                ZStack {
                    Circle().strokeBorder(.white, lineWidth: 1.5).background(Circle().fill(picked ? Color.accentColor : Color.black.opacity(0.15)))
                    if picked { Image(systemName: "checkmark").font(.system(size: 11, weight: .bold)).foregroundStyle(.white) }
                }
                .frame(width: 22, height: 22)
                .shadow(color: .black.opacity(0.25), radius: 2)
                .scaleEffect(picked ? 1 : 0.9)
                .padding(5)
            }
            .scaleEffect(picked ? 0.94 : 1)
            .animation(.spring(response: 0.28, dampingFraction: 0.72), value: picked)
            .contentShape(Rectangle())
    }
}

// MARK: - Progress card, send pill, toast

extension TransferFilesView {
    @ViewBuilder fileprivate var bottomBar: some View {
        if let b = ft.busy {
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 8) {
                    ProgressView().controlSize(.small)
                    Text(verbatim: b).font(.subheadline.weight(.medium)).lineLimit(1)
                }
                ProgressView(value: ft.progress).tint(.accentColor)
            }
            .padding(14)
            .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
            .padding(.horizontal, 14).padding(.bottom, 8)
            .transition(.move(edge: .bottom).combined(with: .opacity))
        } else if ft.phase == .ready {
            Menu {
                Button { pickPhotos = true } label: { Label("Photos & Videos", systemImage: "photo.on.rectangle") }
                Button { pickFiles = true } label: { Label("Files", systemImage: "folder") }
            } label: {
                Label("Send from iPhone", systemImage: "arrow.up.circle.fill")
                    .font(.subheadline.weight(.semibold))
                    .padding(.horizontal, 16).padding(.vertical, 10)
                    .background(.regularMaterial, in: Capsule())
            }
            .padding(.bottom, 8)
            .accessibilityIdentifier("transfer.send")
            .transition(.opacity)
        }
    }

    @ViewBuilder fileprivate var toastView: some View {
        if let t = toast {
            Label(t.text, systemImage: t.error ? "exclamationmark.triangle.fill" : "checkmark.circle.fill")
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(t.error ? Color.red : Color.green)
                .lineLimit(2)
                .padding(.horizontal, 16).padding(.vertical, 10)
                .background(.regularMaterial, in: Capsule())
                .shadow(color: .black.opacity(0.12), radius: 10, y: 4)
                .padding(.top, 8).padding(.horizontal, 20)
                .transition(.move(edge: .top).combined(with: .opacity))
                .onTapGesture { toast = nil }
        }
    }

    fileprivate func show(_ text: String, error: Bool) {
        toastTask?.cancel()
        toast = (text, error)
        if !error { UINotificationFeedbackGenerator().notificationOccurred(.success) }
        toastTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: error ? 4_000_000_000 : 2_200_000_000)
            if !Task.isCancelled { toast = nil }
        }
    }
}
