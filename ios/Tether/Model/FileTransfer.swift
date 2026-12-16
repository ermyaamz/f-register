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
    enum Kind: String, CaseIterable, Identifiable {
        case image, video, file
        var id: String { rawValue }
        var title: LocalizedStringKey { switch self { case .image: "Photos"; case .video: "Videos"; case .file: "Files" } }
    }
    struct Item: Decodable, Identifiable, Hashable {
        var id: String; var name: String; var size: Int64; var date: Int64; var mime: String; var dur: Int64?
    }
    enum Phase: Equatable { case connecting, ready, noNetwork, unsupported, failed(String) }

    @Published var phase: Phase = .connecting
    @Published var items: [Item] = []
    @Published var loading = false
    /// "Receiving 2 of 5", "Sending video.mp4"… nil when idle.
    @Published var busy: String?
    @Published var progress: Double = 0
    @Published var notice: String?
    /// The notice is a failure (red toast), not a success.
    @Published var noticeIsError = false
    private func fail(_ e: Error) { noticeIsError = true; notice = e.localizedDescription }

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

    func url(_ path: String, _ q: [String: String] = [:]) -> URL? {
        guard let base, var c = URLComponents(url: base.appendingPathComponent(path), resolvingAgainstBaseURL: false) else { return nil }
        c.queryItems = (q.merging(["t": token]) { a, _ in a }).map { URLQueryItem(name: $0.key, value: $0.value) }
        return c.url
    }

    func thumb(_ i: Item) -> URL? { url("thumb", ["kind": kind.rawValue, "id": i.id]) }

    func reload() async { items = []; end = false; await more() }

    func more() async {
        guard !loading, !end, let u = url("list", ["kind": kind.rawValue, "offset": "\(items.count)", "limit": "60"]) else { return }
        loading = true; defer { loading = false }
        let k = kind
        guard let (d, _) = try? await URLSession.shared.data(from: u), let page = try? JSONDecoder().decode([Item].self, from: d) else { return }
        guard k == kind else { return }
        items += page.filter { p in !items.contains { $0.id == p.id } }
        if page.count < 60 { end = true }
    }

    // MARK: Galaxy → iPhone

    /// Downloads the items; photos and videos go to Photos, other files to the share sheet (Save to Files).
    func receive(_ list: [Item]) async {
        guard !list.isEmpty, busy == nil else { return }
        let k = kind
        var got: [URL] = []
        for (n, i) in list.enumerated() {
            busy = list.count == 1 ? String(localized: "Receiving \(i.name)") : String(localized: "Receiving \(n + 1) of \(list.count)")
            progress = 0
            guard let u = url("file", ["kind": k.rawValue, "id": i.id]) else { break }
            do { got.append(try await download(u, name: i.name)) } catch { fail(error); break }
        }
        busy = nil
        guard !got.isEmpty else { return }
        if k == .file { share(got); return }
        do {
            try await saveToPhotos(got, video: k == .video)
            noticeIsError = false; notice = got.count == 1 ? String(localized: "Saved to Photos") : String(localized: "\(got.count) saved to Photos")
        } catch { fail(error); share(got) }
    }

    private func download(_ u: URL, name: String) async throws -> URL {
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
                Task { @MainActor [weak self] in self?.progress = f }
            }
            t.resume()
        }
    }

    private func saveToPhotos(_ urls: [URL], video: Bool) async throws {
        let s = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
        guard s == .authorized || s == .limited else { throw CocoaError(.userCancelled) }
        try await PHPhotoLibrary.shared().performChanges {
            for u in urls {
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
        var sent = 0
        for (n, f) in files.enumerated() {
            busy = files.count == 1 ? String(localized: "Sending \(f.lastPathComponent)") : String(localized: "Sending \(n + 1) of \(files.count)")
            progress = 0
            guard let u = url("upload", ["name": f.lastPathComponent]) else { break }
            do { try await upload(f, to: u); sent += 1 } catch { fail(error); break }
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
                Task { @MainActor [weak self] in self?.progress = v }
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
