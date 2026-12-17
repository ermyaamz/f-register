import Foundation
import Photos
import SwiftUI
import UIKit
import UniformTypeIdentifiers
import TetherCore

/// `x.tether.files` (Twin "Transfer Files", owner 2026-12-13): the link only says where the Galaxy's small file
/// server is (`open` → `{port, token, addrs}`); photos, videos and files then go over Wi-Fi (the same network, or the
/// Galaxy's hotspot), with no internet. Bluetooth would take minutes for one video.
final class FilesExtension: TetherExtension {
    let id = "x.tether.files"
    var types: Set<String> { [id, id + ".open"] }

    struct Empty: Encodable {}
    struct Addr: Decodable { var iface: String?; var ip: String }
    struct Opened: Decodable { var port: Int?; var token: String?; var addrs: [Addr]?; var err: String? }

    private var waiting: [Int: (Opened?) -> Void] = [:]
    private let lock = NSLock()

    /// Asks the Galaxy to start its server; `done` gets the answer, or nil (no answer within 8 s, or refused).
    func open(_ s: ExtensionSession, _ done: @escaping (Opened?) -> Void) {
        guard let rid = s.request(id + ".open", Empty()) else { done(nil); return }
        lock.lock(); waiting[rid] = done; lock.unlock()
        DispatchQueue.global().asyncAfter(deadline: .now() + 8) { [weak self] in self?.finish(rid, nil) }
    }

    private func finish(_ rid: Int, _ o: Opened?) {
        lock.lock(); let f = waiting.removeValue(forKey: rid); lock.unlock()
        f?(o)
    }

    func received(_ message: ExtensionMessage, on session: ExtensionSession) throws {
        guard let re = message.re else { return }
        finish(re, message.t == MsgType.error ? nil : try? message.body(Opened.self))
    }
}

@MainActor final class FileTransfer: ObservableObject {
    /// One for the app: a transfer goes on when the page is left, and the page shows it again when opened.
    static let shared = FileTransfer()
    enum Kind: String, CaseIterable, Identifiable {
        case image, video, file
        var id: String { rawValue }
        var title: LocalizedStringKey { switch self { case .image: "Photos"; case .video: "Videos"; case .file: "Files" } }
    }
    struct Item: Decodable, Identifiable, Hashable {
        var id: String; var name: String; var size: Int64; var date: Int64; var mime: String; var dur: Int64?
    }
    /// One picked item and the tab it was picked in: picks stay while the page shows Photos, Videos or Files
    /// (owner, 2026-12-17), and one Transfer brings them all.
    struct Pick: Hashable { var kind: Kind; var item: Item }
    enum Phase: Equatable { case connecting, ready, noNetwork, unsupported, failed(String) }

    @Published var phase: Phase = .connecting
    @Published var items: [Item] = []
    @Published var loading = false
    /// "Receiving 2 of 5", "Sending video.mp4"… nil when idle.
    @Published var busy: String?
    /// The progress bar's value, apart: its many small steps redraw only the bar, not the page and its grid.
    let meter = TransferMeter()
    @Published var notice: String?
    /// The notice is a failure (red toast), not a success.
    @Published var noticeIsError = false
    private func fail(_ e: Error) { noticeIsError = true; notice = e.localizedDescription }
    private let hold = BackgroundHold()
    /// How many times the app went to the background (a transfer broken while away is tried again once back).
    private var away = 0

    init() {
        NotificationCenter.default.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor in self?.away += 1 }
        }
    }

    private(set) var base: URL?
    private var token = ""
    private var end = false
    var kind: Kind = .image

    private var trying = false

    /// `quiet`: a retry while the two-step guide shows (the iPhone may just have joined the hotspot): the page only
    /// changes when the Galaxy answers, no "Connecting" flash in between.
    func connect(_ model: AppModel, quiet: Bool = false) async {
        if quiet && trying { return }
        trying = true; defer { trying = false }
        func settle(_ p: Phase) { if !quiet || p == .ready { phase = p } }
        if !quiet { phase = .connecting }
        guard let s = model.extensions.session(for: model.files) else { settle(.unsupported); return }
        let o: FilesExtension.Opened? = await withCheckedContinuation { c in model.files.open(s) { c.resume(returning: $0) } }
        guard let o, let port = o.port, let tok = o.token else {
            settle(.failed(o?.err ?? String(localized: "The Galaxy did not answer."))); return
        }
        token = tok
        for a in o.addrs ?? [] {
            guard let u = URL(string: "http://\(a.ip):\(port)") else { continue }
            if await ping(u) { base = u; settle(.ready); await reload(); return }
        }
        settle(.noNetwork)
    }

    private func ping(_ u: URL) async -> Bool {
        var r = URLRequest(url: u.appendingPathComponent("ping")); r.timeoutInterval = 2.5
        guard let (d, resp) = try? await URLSession.shared.data(for: r) else { return false }
        return (resp as? HTTPURLResponse)?.statusCode == 200 && String(decoding: d, as: UTF8.self) == "ok"
    }

    /// The same address every time for the same thing (sorted: a dictionary's order changes from call to call, and
    /// every thumbnail looked new to the grid and loaded again on each tap, 2026-12-16).
    func url(_ path: String, _ q: [String: String] = [:]) -> URL? {
        guard let base, var c = URLComponents(url: base.appendingPathComponent(path), resolvingAgainstBaseURL: false) else { return nil }
        c.queryItems = q.merging(["t": token]) { a, _ in a }.sorted { $0.key < $1.key }.map { URLQueryItem(name: $0.key, value: $0.value) }
        return c.url
    }

    /// Opening the page again: the same Galaxy still answering keeps the list as it was, with no reload.
    func resume(_ model: AppModel) async {
        if base != nil, phase == .ready {
            if busy != nil { return }
            if let u = url("list", ["kind": kind.rawValue, "offset": "0", "limit": "1"]) {
                var r = URLRequest(url: u); r.timeoutInterval = 2.5
                if let (_, resp) = try? await URLSession.shared.data(for: r), (resp as? HTTPURLResponse)?.statusCode == 200 { return }
            }
        }
        await connect(model)
    }

    func thumb(_ i: Item) -> URL? { url("thumb", ["kind": kind.rawValue, "id": i.id]) }
    func thumbKey(_ i: Item) -> String { kind.rawValue + "/" + i.id }

    func reload() async { items = []; end = false; await more() }

    func more() async {
        guard !loading, !end, let u = url("list", ["kind": kind.rawValue, "offset": "\(items.count)", "limit": "60"]) else { return }
        loading = true; defer { loading = false }
        let k = kind
        guard let (d, _) = try? await URLSession.shared.data(from: u), let page = try? JSONDecoder().decode([Item].self, from: d) else { return }
        guard k == kind else { Task { await self.more() }; return }
        items += page.filter { p in !items.contains { $0.id == p.id } }
        if page.count < 60 { end = true }
    }

    // MARK: Galaxy → iPhone

    /// Each file's share of the progress bar while several come at once.
    private var parts: [Double] = []
    private func part(_ n: Int, _ f: Double) {
        guard n < parts.count else { return }
        parts[n] = f
        meter.set(parts.reduce(0, +) / Double(parts.count))
    }

    /// Downloads the items, three at a time (on the hotspot much of a photo's time is the request, not the bytes);
    /// photos and videos go to Photos in the order picked, other files to the share sheet (Save to Files).
    func receive(_ list: [Pick]) async {
        guard !list.isEmpty, busy == nil else { return }
        hold.begin(); defer { hold.end() }
        parts = Array(repeating: 0, count: list.count)
        meter.reset()
        var got = [URL?](repeating: nil, count: list.count)
        var done = 0
        var failure: Error?
        func status() {
            busy = list.count == 1 ? String(localized: "Receiving \(list[0].item.name)")
                                   : String(localized: "Receiving \(min(done + 1, list.count)) of \(list.count)")
        }
        status()
        await withTaskGroup(of: (Int, Result<URL, Error>).self) { g in
            var next = 0, running = 0
            while true {
                while failure == nil && next < list.count && running < 3 {
                    let n = next, it = list[n]
                    next += 1; running += 1
                    g.addTask { [weak self] in
                        guard let self else { return (n, .failure(CancellationError())) }
                        return (n, await self.fetchResult(it.item, it.kind, part: n))
                    }
                }
                guard let res = await g.next() else { break }
                let (n, r) = res
                running -= 1
                switch r {
                case .success(let f): got[n] = f; done += 1; part(n, 1); status()
                case .failure(let e): if failure == nil { failure = e }
                }
            }
        }
        busy = nil
        if let failure { fail(failure) }
        // Photos and videos go to Photos, files to the share sheet (picks from several tabs come in one Transfer).
        var media: [(url: URL, video: Bool)] = [], files: [URL] = []
        for n in got.indices {
            guard let u = got[n] else { continue }
            if list[n].kind == .file { files.append(u) } else { media.append((u, list[n].kind == .video)) }
        }
        if !media.isEmpty {
            do {
                try await saveToPhotos(media)
                if failure == nil {
                    noticeIsError = false
                    notice = media.count == 1 ? String(localized: "Saved to Photos") : String(localized: "\(media.count) saved to Photos")
                }
            } catch { fail(error); share(media.map { $0.url } + files); return }
        }
        if !files.isEmpty { share(files) }
    }

    private func fetchResult(_ i: Item, _ k: Kind, part n: Int) async -> Result<URL, Error> {
        guard let u = url("file", ["kind": k.rawValue, "id": i.id]) else { return .failure(URLError(.badURL)) }
        do { return .success(try await fetch(u, name: i.name, part: n)) } catch { return .failure(error) }
    }

    /// A download; one that broke while the iPhone was away from the app (iOS pauses it after a while) goes again once
    /// the app is back in front.
    private func fetch(_ u: URL, name: String, part n: Int) async throws -> URL {
        let before = away
        do { return try await download(u, name: name, part: n) } catch {
            guard !Task.isCancelled, away != before || (error as? URLError)?.code == .networkConnectionLost else { throw error }
            await Self.untilActive()
            part(n, 0)
            return try await download(u, name: name, part: n)
        }
    }

    static func untilActive() async {
        while UIApplication.shared.applicationState != .active { try? await Task.sleep(nanoseconds: 400_000_000) }
    }

    private func download(_ u: URL, name: String, part n: Int) async throws -> URL {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("recv-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let dst = dir.appendingPathComponent(name.isEmpty ? "file" : name)
        return try await withCheckedThrowingContinuation { c in
            var obs: NSKeyValueObservation?
            let t = URLSession.shared.downloadTask(with: u) { tmp, resp, err in
                obs?.invalidate()
                if let err { c.resume(throwing: err); return }
                guard let tmp, (resp as? HTTPURLResponse)?.statusCode == 200 else {
                    c.resume(throwing: URLError(.badServerResponse)); return
                }
                do { try FileManager.default.moveItem(at: tmp, to: dst); c.resume(returning: dst) } catch { c.resume(throwing: error) }
            }
            obs = t.progress.observe(\.fractionCompleted) { p, _ in
                let f = p.fractionCompleted
                Task { @MainActor [weak self] in self?.part(n, f) }
            }
            t.resume()
        }
    }

    private func saveToPhotos(_ media: [(url: URL, video: Bool)]) async throws {
        let s = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
        guard s == .authorized || s == .limited else { throw CocoaError(.userCancelled) }
        try await PHPhotoLibrary.shared().performChanges {
            for (u, video) in media {
                let o = PHAssetResourceCreationOptions(); o.originalFilename = u.lastPathComponent; o.shouldMoveFile = true
                PHAssetCreationRequest.forAsset().addResource(with: video ? .video : .photo, fileURL: u, options: o)
            }
        }
    }

    func share(_ urls: [URL]) {
        guard let top = Self.topController() else { return }
        let vc = UIActivityViewController(activityItems: urls, applicationActivities: nil)
        vc.popoverPresentationController?.sourceView = top.view
        top.present(vc, animated: true)
    }

    static func topController() -> UIViewController? {
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first { $0.activationState == .foregroundActive }
            ?? UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        var top = scene?.windows.first { $0.isKeyWindow }?.rootViewController
        while let p = top?.presentedViewController { top = p }
        return top
    }

    // MARK: iPhone → Galaxy

    /// Sends the files (copies in this app's temporary folder; removed after).
    func send(_ files: [URL]) async {
        guard !files.isEmpty, busy == nil else { return }
        hold.begin(); defer { hold.end() }
        var sent = 0
        for (n, f) in files.enumerated() {
            busy = files.count == 1 ? String(localized: "Sending \(f.lastPathComponent)") : String(localized: "Sending \(n + 1) of \(files.count)")
            meter.reset()
            guard let u = url("upload", ["name": f.lastPathComponent]) else { break }
            let before = away
            do { try await upload(f, to: u); sent += 1 } catch {
                // Broken while away from the app: once more when back.
                if away != before || (error as? URLError)?.code == .networkConnectionLost {
                    await Self.untilActive()
                    meter.reset()
                    if (try? await upload(f, to: u)) != nil { sent += 1; try? FileManager.default.removeItem(at: f.deletingLastPathComponent()); continue }
                }
                fail(error); break
            }
            try? FileManager.default.removeItem(at: f.deletingLastPathComponent())
        }
        busy = nil
        if sent > 0 {
            noticeIsError = false; notice = sent == 1 ? String(localized: "Sent to the Galaxy") : String(localized: "\(sent) sent to the Galaxy")
            if kind != .file { await reload() }
        }
    }

    private func upload(_ f: URL, to u: URL) async throws {
        var r = URLRequest(url: u); r.httpMethod = "POST"; r.timeoutInterval = 120
        try await withCheckedThrowingContinuation { (c: CheckedContinuation<Void, Error>) in
            var obs: NSKeyValueObservation?
            let t = URLSession.shared.uploadTask(with: r, fromFile: f) { _, resp, err in
                obs?.invalidate()
                if let err { c.resume(throwing: err); return }
                guard (resp as? HTTPURLResponse)?.statusCode == 200 else { c.resume(throwing: URLError(.badServerResponse)); return }
                c.resume()
            }
            obs = t.progress.observe(\.fractionCompleted) { p, _ in
                let v = p.fractionCompleted
                Task { @MainActor [weak self] in self?.meter.set(v) }
            }
            t.resume()
        }
    }

    /// A copy of a picked file in this app's temporary folder, under its own name.
    nonisolated static func copyForSending(_ src: URL) throws -> URL {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("send-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let dst = dir.appendingPathComponent(src.lastPathComponent)
        try FileManager.default.copyItem(at: src, to: dst)
        return dst
    }
}

/// A photo or video from the Photos picker, as a file with its own name.
struct PickedMedia: Transferable {
    let url: URL
    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .movie) { r in PickedMedia(url: try FileTransfer.copyForSending(r.file)) }
        FileRepresentation(importedContentType: .image) { r in PickedMedia(url: try FileTransfer.copyForSending(r.file)) }
    }
}

/// The progress bar's value; only steps of a percent or more are passed on (a download reports hundreds a second).
@MainActor final class TransferMeter: ObservableObject {
    @Published private(set) var value: Double = 0
    func set(_ v: Double) { if abs(v - value) >= 0.01 || (v >= 1 && value < 1) { value = v } }
    func reset() { value = 0 }
}

/// Asks iOS for time to finish a transfer when the app goes to the background (about half a minute; iOS decides).
@MainActor final class BackgroundHold {
    private var id: UIBackgroundTaskIdentifier = .invalid
    func begin() {
        guard id == .invalid else { return }
        // Ended right in the handler: one left running when the time is up gets the app closed by iOS.
        id = UIApplication.shared.beginBackgroundTask(withName: "Twin transfer") { [weak self] in
            MainActor.assumeIsolatedCompat { self?.end() }
        }
    }
    func end() {
        guard id != .invalid else { return }
        UIApplication.shared.endBackgroundTask(id)
        id = .invalid
    }
}

/// The grid's thumbnails, each loaded once (kept while the app runs; iOS empties it when memory is short).
enum ThumbCache {
    static let images: NSCache<NSString, UIImage> = { let c = NSCache<NSString, UIImage>(); c.countLimit = 800; return c }()

    static func image(_ key: String) -> UIImage? { images.object(forKey: key as NSString) }

    /// Loads, decodes off the main thread (no hitch while scrolling) and keeps it.
    static func load(_ u: URL, key: String) async -> UIImage? {
        if let i = image(key) { return i }
        guard let (d, r) = try? await URLSession.shared.data(from: u), (r as? HTTPURLResponse)?.statusCode == 200,
              let raw = UIImage(data: d) else { return nil }
        let img = await raw.byPreparingForDisplay() ?? raw
        images.setObject(img, forKey: key as NSString)
        return img
    }
}

