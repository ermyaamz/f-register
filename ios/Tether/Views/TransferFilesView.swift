import Network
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
    /// Shared: a transfer goes on when this page is left, and shows here again when it is opened.
    @ObservedObject private var ft = FileTransfer.shared
    @State private var kind: FileTransfer.Kind = FileTransfer.shared.kind
    /// Picks by "kind/id", kept across Photos, Videos and Files (owner, 2026-12-17: switching tabs dropped them).
    @State private var selected: [String: FileTransfer.Pick] = [:]
    @State private var pickPhotos = false
    @State private var pickFiles = false
    @State private var picked: [PhotosPickerItem] = []
    @State private var toastTask: Task<Void, Never>?
    @State private var toast: (text: String, error: Bool)?
    /// Quiet tries while the iPhone joins the hotspot (step 2 spins meanwhile).
    @State private var joinTask: Task<Void, Never>?
    /// Step 1 was tapped here: once the hotspot is on and the iPhone hasn't joined it, Settings › Wi-Fi opens by itself.
    @State private var askedHotspot = false
    @State private var drag = DragPick()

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
            .task { await ft.resume(model) }
            // Its own bottom bar (progress, Send from iPhone) replaces the tab bar, which covered it (owner, 2026-12-16).
            .onAppear { Router.shared.selectingIn = .link }
            // Back from Settings › Wi-Fi: a few quiet tries while Wi-Fi settles.
            .onReceive(NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)) { _ in
                if ft.phase == .noNetwork { watchForJoin(openSettings: false) }
            }
            .onChangeCompat(of: model.net?.hotspot == true) { on in
                if on && askedHotspot && ft.phase == .noNetwork { askedHotspot = false; watchForJoin(openSettings: true) }
            }
            // The iPhone joined a Wi-Fi by itself (a hotspot it knows): look for the Galaxy there.
            .task(id: ft.phase == .noNetwork) {
                guard ft.phase == .noNetwork else { return }
                for await _ in Self.wifiJoins() where joinTask == nil && ft.phase == .noNetwork {
                    watchForJoin(openSettings: false)
                }
            }
            .onDisappear {
                joinTask?.cancel(); joinTask = nil
                if Router.shared.selectingIn == .link { Router.shared.selectingIn = nil }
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
                        askedHotspot = true
                        model.setNet("hotspot", on: true)
                    }
                    .disabled(on || turning || !model.linkState.isConnected)
                    .accessibilityIdentifier("transfer.hotspot")
                    TransferStep(number: 2, title: joinTask == nil ? "Join It in iPhone Wi-Fi" : "Looking for the Galaxy…",
                                 icon: "wifi", done: false, working: joinTask != nil, action: Self.openWiFiSettings)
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

    /// A few quiet tries while the iPhone joins (iOS joins a hotspot it already knows by itself when it has no other
    /// Wi-Fi). `openSettings`: the hotspot just came on here; still no Galaxy after a few seconds: Settings › Wi-Fi.
    /// (Joining a network from the app itself needs Apple's Hotspot entitlement, which a sideloaded build doesn't get.)
    fileprivate func watchForJoin(openSettings: Bool) {
        joinTask?.cancel()
        joinTask = Task {
            for wait in openSettings ? [1.5, 2.0] : [0.8, 1.5, 2, 2.5, 3] {
                try? await Task.sleep(nanoseconds: UInt64(wait * 1_000_000_000))
                if Task.isCancelled || ft.phase != .noNetwork { break }
                await ft.connect(model, quiet: true)
            }
            guard !Task.isCancelled else { return }
            if ft.phase == .ready { show(String(localized: "Connected to the Galaxy"), error: false) }
            else if openSettings && UIApplication.shared.applicationState == .active { Self.openWiFiSettings() }
            joinTask = nil
        }
    }

    /// Each time the iPhone gets onto a Wi-Fi after this starts (not the state it starts in).
    static func wifiJoins() -> AsyncStream<Void> {
        AsyncStream { c in
            let seen = FirstPath()
            let m = NWPathMonitor(requiredInterfaceType: .wifi)
            m.pathUpdateHandler = { p in
                if seen.first { seen.first = false; return }
                if p.status == .satisfied { c.yield(()) }
            }
            m.start(queue: DispatchQueue(label: "twin.wifiJoins"))
            c.onTermination = { _ in m.cancel() }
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
            HStack(spacing: 12) {
                Picker("Kind", selection: $kind) {
                    ForEach(FileTransfer.Kind.allCases) { Text($0.title).tag($0) }
                }
                .pickerStyle(.segmented)
                let all = !ft.items.isEmpty && ft.items.allSatisfy { isPicked($0) }
                Button {
                    // Select All / Deselect All: only this tab's items; picks in the other tabs stay.
                    for i in ft.items { if all { selected[key(i)] = nil } else { selected[key(i)] = FileTransfer.Pick(kind: kind, item: i) } }
                    UISelectionFeedbackGenerator().selectionChanged()
                } label: {
                    Text(all ? LocalizedStringKey("Deselect All") : LocalizedStringKey("Select All"))
                        .font(.subheadline.weight(.semibold)).fixedSize()
                }
                .disabled(ft.items.isEmpty || ft.busy != nil)
                .accessibilityIdentifier("transfer.all")
            }
            .padding(.horizontal, 16).padding(.vertical, 8)
            .onChangeCompat(of: kind) { k in ft.kind = k; Task { await ft.reload() } }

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
                            TransferTile(url: ft.thumb(i), key: ft.thumbKey(i), duration: i.dur.map(Self.duration), picked: isPicked(i))
                                .onTapGesture { toggle(i) }
                                .onAppear { if i == ft.items.last { Task { await ft.more() } } }
                        }
                    }
                    .background(DragSelectInstaller(begin: dragBegin, move: dragMove, end: { drag.anchor = nil }))
                    if ft.loading { ProgressView().padding() }
                }
                .refreshable { await ft.reload() }
            }
        }
    }

    fileprivate func fileRow(_ i: FileTransfer.Item) -> some View {
        let on = isPicked(i)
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
        selected[key(i)] = isPicked(i) ? nil : FileTransfer.Pick(kind: kind, item: i)
        UISelectionFeedbackGenerator().selectionChanged()
    }

    fileprivate func key(_ i: FileTransfer.Item) -> String { kind.rawValue + "/" + i.id }
    fileprivate func isPicked(_ i: FileTransfer.Item) -> Bool { selected[key(i)] != nil }

    /// The tile under a point of the grid (3 columns, 2 pt apart).
    fileprivate func tileIndex(_ p: CGPoint, _ width: CGFloat) -> Int? {
        guard !ft.items.isEmpty, width > 0 else { return nil }
        let step = (width - 4) / 3 + 2
        let col = min(2, max(0, Int(p.x / step))), row = max(0, Int(p.y / step))
        return min(ft.items.count - 1, row * 3 + col)
    }

    /// Like Photos: the first tile decides pick or unpick, and every tile between it and the finger follows.
    fileprivate func dragBegin(_ p: CGPoint, _ width: CGFloat) -> Bool {
        guard ft.busy == nil, let i = tileIndex(p, width) else { return false }
        drag.anchor = i; drag.base = selected; drag.adding = !isPicked(ft.items[i]); drag.last = -1
        drag.haptic.prepare()
        return true
    }

    fileprivate func dragMove(_ p: CGPoint, _ width: CGFloat) {
        guard let a = drag.anchor, let i = tileIndex(p, width), i != drag.last, a < ft.items.count else { return }
        drag.last = i
        var s = drag.base
        for k in min(a, i)...max(a, i) { let it = ft.items[k]; s[key(it)] = drag.adding ? FileTransfer.Pick(kind: kind, item: it) : nil }
        if s != selected { selected = s; drag.haptic.selectionChanged() }
    }

    fileprivate func transfer() {
        // Photos, then videos, then files; newest first in each, as the tabs show them.
        let order = FileTransfer.Kind.allCases
        let list = selected.values.sorted {
            $0.kind != $1.kind ? order.firstIndex(of: $0.kind)! < order.firstIndex(of: $1.kind)! : $0.item.date > $1.item.date
        }
        guard !list.isEmpty, ft.busy == nil else { return }
        selected = [:]
        Task { await ft.receive(list) }
    }

    static func duration(_ ms: Int64) -> String {
        let s = Int(ms / 1000)
        return s >= 3600 ? String(format: "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String(format: "%d:%02d", s / 60, s % 60)
    }
}

/// One photo or video: the Galaxy's thumbnail, its length, and a Photos-like pick mark.
/// The thumbnail is loaded once and kept (AsyncImage loaded it again whenever the grid redrew: on every tap to
/// pick, and all through a transfer, owner 2026-12-16).
private struct TransferTile: View {
    let url: URL?
    let key: String
    let duration: String?
    let picked: Bool
    @State private var loaded: UIImage?

    var body: some View {
        Color(.secondarySystemFill)
            .aspectRatio(1, contentMode: .fit)
            .overlay {
                if let img = loaded ?? ThumbCache.image(key) {
                    Image(uiImage: img).resizable().scaledToFill().transition(.opacity)
                }
            }
            .clipped()
            .task(id: key) {
                guard loaded == nil, ThumbCache.image(key) == nil, let url else { return }
                let img = await ThumbCache.load(url, key: key)
                withAnimation(.easeOut(duration: 0.2)) { loaded = img }
            }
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
                MeterBar(meter: ft.meter)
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

/// The path monitor's first answer is the state it starts in, not a join.
private final class FirstPath: @unchecked Sendable { var first = true }

/// Drag-to-pick state (a class: changing it doesn't redraw the page).
private final class DragPick {
    var anchor: Int?
    var base: [String: FileTransfer.Pick] = [:]
    var adding = true
    var last = -1
    let haptic = UISelectionFeedbackGenerator()
}

/// Photos-like drag to pick, on the grid's own scroll view: a sideways drag picks (or unpicks) every tile it passes,
/// an up or down drag still scrolls, and near the top or bottom edge the grid scrolls by itself. Points are in the
/// grid's coordinates (this view is the grid's background, so it has the grid's frame).
private struct DragSelectInstaller: UIViewRepresentable {
    var begin: (CGPoint, CGFloat) -> Bool
    var move: (CGPoint, CGFloat) -> Void
    var end: () -> Void

    func makeUIView(context: Context) -> Host { Host() }
    func updateUIView(_ v: Host, context: Context) { v.begin = begin; v.move = move; v.end = end }

    final class Host: UIView, UIGestureRecognizerDelegate {
        var begin: (CGPoint, CGFloat) -> Bool = { _, _ in false }
        var move: (CGPoint, CGFloat) -> Void = { _, _ in }
        var end: () -> Void = {}
        private weak var scroll: UIScrollView?
        private weak var pan: UIPanGestureRecognizer?
        private var link: CADisplayLink?
        private var finger: CGPoint = .zero   // in the window
        private static let name = "twin.dragSelect"

        override init(frame: CGRect) { super.init(frame: frame); isUserInteractionEnabled = false; backgroundColor = .clear }
        required init?(coder: NSCoder) { nil }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            guard window != nil else {
                stop()
                if let p = pan { p.view?.removeGestureRecognizer(p) }
                return
            }
            guard pan == nil else { return }
            var v = superview
            while let s = v, !(s is UIScrollView) { v = s.superview }
            guard let sv = v as? UIScrollView else { return }
            sv.gestureRecognizers?.filter { $0.name == Self.name }.forEach { sv.removeGestureRecognizer($0) }
            let g = UIPanGestureRecognizer(target: self, action: #selector(panned(_:)))
            g.name = Self.name
            g.delegate = self
            g.maximumNumberOfTouches = 1
            sv.addGestureRecognizer(g)
            sv.panGestureRecognizer.require(toFail: g)
            scroll = sv; pan = g
        }

        // UIView already has this selector; overriding it answers as the pan's delegate too.
        override func gestureRecognizerShouldBegin(_ g: UIGestureRecognizer) -> Bool {
            guard g.name == Self.name, let p = g as? UIPanGestureRecognizer, let w = window else { return false }
            let v = p.velocity(in: w), t = p.translation(in: w), at = p.location(in: w)
            let start = CGPoint(x: at.x - t.x, y: at.y - t.y)
            // Sideways only, and not from the screen's left edge (the back swipe).
            guard abs(v.x) > abs(v.y) * 1.2, start.x > 30 else { return false }
            return begin(convert(start, from: w), bounds.width)
        }

        @objc private func panned(_ g: UIPanGestureRecognizer) {
            guard let w = window else { return }
            switch g.state {
            case .began, .changed:
                finger = g.location(in: w)
                move(convert(finger, from: w), bounds.width)
                if link == nil {
                    let l = CADisplayLink(target: self, selector: #selector(tick))
                    l.add(to: .main, forMode: .common)
                    link = l
                }
            default:
                stop()
                end()
            }
        }

        private func stop() { link?.invalidate(); link = nil }

        /// Near the top or bottom edge: scroll, faster the closer the finger, and keep picking.
        @objc private func tick() {
            guard let sv = scroll, let w = window else { return }
            let f = sv.convert(sv.bounds, to: w)
            let top = f.minY + sv.adjustedContentInset.top, bottom = f.maxY - sv.adjustedContentInset.bottom
            let zone: CGFloat = 80, fastest: CGFloat = 16
            var dy: CGFloat = 0
            if finger.y < top + zone { dy = -min(1, (top + zone - finger.y) / zone) * fastest }
            else if finger.y > bottom - zone { dy = min(1, (finger.y - (bottom - zone)) / zone) * fastest }
            guard dy != 0 else { return }
            let lo = -sv.adjustedContentInset.top
            let hi = max(lo, sv.contentSize.height - sv.bounds.height + sv.adjustedContentInset.bottom)
            let y = min(hi, max(lo, sv.contentOffset.y + dy))
            guard y != sv.contentOffset.y else { return }
            sv.contentOffset.y = y
            move(convert(finger, from: w), bounds.width)
        }
    }
}

/// The transfer's progress bar; it alone redraws as the bytes come (the page and its grid stay still).
private struct MeterBar: View {
    @ObservedObject var meter: TransferMeter
    var body: some View { ProgressView(value: meter.value).tint(.accentColor) }
}

