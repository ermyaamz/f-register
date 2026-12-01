import Foundation
import Observation
import UIKit

/// Glue between Bluetooth, the secure link and the Store. Everything runs on the main queue.
@Observable
final class Bridge: BLECentralDelegate, LinkDelegate {
    static let shared = Bridge()

    enum Conn: Equatable {
        case starting, off, unauthorized, unsupported
        case searching, connecting, securing, pairing, connected
        case rejected, keyChanged, cancelled
    }

    private(set) var conn: Conn = .starting
    private(set) var pairCode: String?
    private(set) var pairWaiting = false
    private(set) var peerName: String = Trust.name ?? "Android phone"
    private(set) var paired: Bool = Trust.pk != nil
    private(set) var synced = false

    @ObservationIgnored private var ble: BLECentral?
    @ObservationIgnored private var link: SecureLink?
    @ObservationIgnored private var identity: Identity?
    private var store: Store { Store.shared }

    var fingerprint: String { identity?.fingerprint ?? "—" }

    var androidFingerprint: String {
        guard let pk = Trust.pk else { return "—" }
        return FCrypto.sha256(pk).prefix(4).map { String(format: "%02X", $0) }.joined()
    }

    var statusLine: String {
        switch conn {
        case .starting: return "Starting…"
        case .off: return "Bluetooth is off"
        case .unauthorized: return "Allow Bluetooth for F register in Settings"
        case .unsupported: return "Bluetooth isn't available"
        case .searching: return paired ? "Looking for \(peerName)…" : "Looking for your Android phone…"
        case .connecting, .securing: return "Connecting…"
        case .pairing: return "Pairing…"
        case .connected: return "Connected to \(peerName)"
        case .rejected: return "Tap Pair iPhone in F register on Android"
        case .keyChanged: return "Android phone key changed. Pair again"
        case .cancelled: return "Pairing cancelled"
        }
    }

    var isConnected: Bool { conn == .connected }

    // MARK: - Control

    func start() {
        guard ble == nil else { return }
        identity = Identity.load()
        ble = BLECentral(delegate: self)
    }

    /// App came to the foreground.
    func wake() {
        switch conn {
        case .connected:
            link?.send(["t": "status"])
        case .searching, .rejected, .starting:
            ble?.reconnect(after: 0)
        default:
            break
        }
    }

    func reconnectNow() {
        if conn == .cancelled || conn == .keyChanged || conn == .rejected { conn = .searching }
        link?.close()
        link = nil
        ble?.disconnect(retryAfter: 0.5)
    }

    func forget() {
        Log.i("forgot \(peerName)")
        Trust.clear()
        paired = false
        synced = false
        peerName = "Android phone"
        store.clearAll()
        link?.close()
        link = nil
        conn = .searching
        ble?.disconnect(retryAfter: 1)
    }

    /// Drop the trusted key (keeps the message cache) and wait for pairing mode on Android.
    func pairAgain() {
        Log.i("pairing again")
        Trust.clear()
        paired = false
        synced = false
        link?.close()
        link = nil
        conn = .searching
        ble?.disconnect(retryAfter: 0.5)
    }

    func pairConfirm(_ ok: Bool) {
        guard let l = link, l.state == .pairing else {
            pairCode = nil
            return
        }
        if ok { pairWaiting = true }
        l.userConfirm(ok)
    }

    func refresh() {
        guard conn == .connected else {
            wake()
            return
        }
        link?.send(["t": "sync", "since": store.maxId])
    }

    func requestThread(_ tid: Int64, before: Int64 = 0) {
        guard conn == .connected, let l = link else { return }
        if before != 0 {
            guard !store.loading.contains(tid) else { return }
            store.setLoading(tid)
        }
        l.send(["t": "thread", "tid": tid, "before": before, "limit": 60])
    }

    /// Returns false if it could not be handed to the Android phone.
    @discardableResult
    func sendSMS(to: String, body: String, sim: Int = -1) -> Bool {
        let text = body.trimmingCharacters(in: .whitespacesAndNewlines)
        let dest = to.trimmingCharacters(in: .whitespaces)
        guard !text.isEmpty, !dest.isEmpty else { return false }
        let req = UUID().uuidString
        store.addPending(req: req, to: dest, body: text, sim: sim)
        guard conn == .connected, let l = link,
              l.send(["t": "send_sms", "req": req, "to": dest, "body": text, "sim": sim])
        else {
            store.sendResult(req: req, ok: false, error: "Not connected to the Android phone")
            return false
        }
        return true
    }

    func retry(_ p: Pending) {
        store.removePending(p.id)
        sendSMS(to: p.to, body: p.body, sim: p.sim)
    }

    // MARK: - BLECentralDelegate

    func blePower(_ power: BLECentral.Power) {
        switch power {
        case .on:
            if [.starting, .off, .unauthorized, .unsupported].contains(conn) { conn = .searching }
        case .off: conn = .off
        case .unauthorized: conn = .unauthorized
        case .unsupported: conn = .unsupported
        case .unknown: break
        }
    }

    func bleSearching() { setConn(.searching) }

    func bleConnecting() { setConn(.connecting) }

    func bleReady() {
        if identity == nil { identity = Identity.load() }
        guard let id = identity else {
            ble?.disconnect(retryAfter: 30)
            return
        }
        link?.close()
        let l = SecureLink(identity: id, trustedPk: Trust.pk) { [weak self] rec in self?.ble?.send(rec) }
        l.delegate = self
        link = l
        setConn(.securing)
        l.start(name: UIDevice.current.name)
    }

    func bleRecord(_ record: Data) {
        link?.onRecord(record)
    }

    func bleDisconnected() {
        link?.close()
        link = nil
        pairCode = nil
        pairWaiting = false
        synced = false
        store.connectionLost()
        if [.connected, .connecting, .securing, .pairing, .starting].contains(conn) { conn = .searching }
    }

    /// Sticky states stay until something real happens.
    private func setConn(_ c: Conn) {
        if [.off, .unauthorized, .unsupported, .keyChanged, .cancelled].contains(conn) { return }
        if conn == .rejected, [.searching, .connecting, .securing].contains(c) { return }
        conn = c
    }

    // MARK: - LinkDelegate

    func linkNeedsConfirm(_ link: SecureLink, code: String) {
        guard link === self.link else { return }
        peerName = link.peerName
        pairWaiting = false
        pairCode = code
        conn = .pairing
    }

    func linkReady(_ link: SecureLink, newlyPaired: Bool) {
        guard link === self.link else { return }
        if newlyPaired, let pk = link.peerPk {
            if let old = Trust.pk, old != pk { store.clearAll() }
            Trust.save(pk: pk, name: link.peerName)
            paired = true
        } else {
            Trust.updateName(link.peerName)
        }
        peerName = link.peerName
        pairCode = nil
        pairWaiting = false
        conn = .connected
        link.send(["t": "sync", "since": store.maxId])
        link.send(["t": "contacts"])
        if let tid = store.viewingTid { requestThread(tid) }
    }

    func linkMessage(_ link: SecureLink, _ json: Data) {
        guard link === self.link, let m = (try? JSONSerialization.jsonObject(with: json)) as? JSON else { return }
        let t = m.str("t") ?? ""
        switch t {
        case "status":
            store.status = DeviceStatus(m)
        case "threads":
            store.applyThreads(m.arr("items"), maxId: m.i64("max_id"))
            synced = true
            Log.i("synced \(store.threads.count) conversations")
        case "sms_batch":
            let list = store.applyBatch(m.arr("items"))
            Log.i("caught up on \(list.count) messages")
            let since = Date().ms - 3 * 3_600_000
            let missed = list.filter { $0.incoming && !$0.read && $0.date > since }.suffix(5)
            for s in missed where !(store.active && store.viewingTid == s.tid) {
                Notifier.shared.notify(s, title: store.title(addr: s.addr, name: s.name))
            }
            if list.count >= 300, let tid = store.viewingTid { requestThread(tid) }
        case "sms":
            guard let item = m["item"] as? JSON, let s = SMS(item) else { return }
            let isNew = store.applyLive(s)
            if isNew, s.incoming, !(store.active && store.viewingTid == s.tid) {
                Notifier.shared.notify(s, title: store.title(addr: s.addr, name: s.name))
            }
        case "thread":
            store.applyThreadPage(tid: m.i64("tid"), before: m.i64("before"), items: m.arr("items"), more: m.bool("more"))
        case "contacts":
            store.setContacts(m.arr("items"))
            Log.i("\(store.contacts.count) contacts")
        case "send_result":
            let ok = m.bool("ok")
            store.sendResult(req: m.str("req") ?? "", ok: ok, error: m.str("error"))
            if !ok { Log.i("SMS failed: \(m.str("error") ?? "unknown")") }
        case "pong":
            break
        default:
            Log.i("unknown message \(t)")
        }
    }

    func linkFailed(_ link: SecureLink, reason: String, kind: SecureLink.FailKind) {
        guard link === self.link else { return }
        self.link = nil
        pairCode = nil
        pairWaiting = false
        switch kind {
        case .rejected:
            conn = .rejected
            ble?.disconnect(retryAfter: 8)
        case .identityChanged:
            conn = .keyChanged
            ble?.pause()
        case .cancelled:
            conn = .cancelled
            ble?.pause()
        case .other:
            ble?.disconnect(retryAfter: 3)
        }
    }
}
