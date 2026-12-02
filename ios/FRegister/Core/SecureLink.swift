import CryptoKit
import Foundation

protocol LinkDelegate: AnyObject {
    func linkNeedsConfirm(_ link: SecureLink, code: String)
    func linkReady(_ link: SecureLink, newlyPaired: Bool)
    func linkMessage(_ link: SecureLink, _ json: Data)
    func linkFailed(_ link: SecureLink, reason: String, kind: SecureLink.FailKind)
}

/// Protocol for one Bluetooth connection to the Android phone.
///
/// Record = [kind][body]. kind 1 = plain JSON (handshake only), kind 2 = sealed:
/// [8-byte counter][AES-GCM ciphertext+tag].
/// Handshake: our hello {pk, c=commit(nI), pair} -> Android hello {pk, n, mode} -> our reveal {n}.
/// Keys: HKDF(ECDH, salt nI||nA, "FREG v1 i2a" for us -> Android, "FREG v1 a2i" for Android -> us).
final class SecureLink {
    enum State { case idle, hello, pairing, session, closed }
    enum FailKind { case rejected, identityChanged, cancelled, other }

    weak var delegate: LinkDelegate?
    private(set) var state = State.idle
    private(set) var peerName = "Android"
    private(set) var peerPk: Data?
    private(set) var sas: String?

    private let identity: Identity
    private let trustedPk: Data?
    private let out: (Data) -> Void
    private let nI = FCrypto.random(16)
    private var kTx: SymmetricKey?
    private var kRx: SymmetricKey?
    private var txCounter: UInt64 = 0
    private var rxCounter: UInt64?
    private var localOk = false
    private var remoteOk = false

    init(identity: Identity, trustedPk: Data?, out: @escaping (Data) -> Void) {
        self.identity = identity
        self.trustedPk = trustedPk
        self.out = out
    }

    func start(name: String) {
        let c = FCrypto.commit(pkI: identity.pub, nI: nI)
        sendPlain([
            "t": "hello", "v": 1,
            "pk": identity.pub.base64EncodedString(),
            "c": c.base64EncodedString(),
            "pair": trustedPk == nil,
            "name": name,
        ])
        state = .hello
    }

    func onRecord(_ record: Data) {
        let rec = Data(record)
        guard let kind = rec.first, state != .closed else { return }
        do {
            switch kind {
            case 1: try onPlain(rec.subdata(in: 1..<rec.count))
            case 2: try onSealed(rec)
            default: Log.i("unknown record kind \(kind)")
            }
        } catch {
            fail("protocol error (\(error))", .other)
        }
    }

    private func onPlain(_ body: Data) throws {
        guard let m = try JSONSerialization.jsonObject(with: body) as? [String: Any] else { throw LinkError.bad }
        switch m["t"] as? String {
        case "reject":
            fail("Android says this iPhone is not paired", .rejected)

        case "hello":
            guard state == .hello else { return fail("unexpected hello", .other) }
            guard (m["v"] as? Int) == 1 else { return fail("protocol version mismatch", .other) }
            guard let pkS = m["pk"] as? String, let pk = Data(base64Encoded: pkS),
                  let nS = m["n"] as? String, let nA = Data(base64Encoded: nS), nA.count == 16
            else { throw LinkError.bad }
            let peerKey = try P256.KeyAgreement.PublicKey(x963Representation: pk)
            if let n = m["name"] as? String, !n.isEmpty { peerName = n }
            peerPk = pk
            let pairMode = (m["mode"] as? String) == "pair"
            if !pairMode {
                guard let t = trustedPk, t == pk else {
                    return fail("This Android phone's key changed", .identityChanged)
                }
            }
            let shared = try identity.priv.sharedSecretFromKeyAgreement(with: peerKey)
            let salt = nI + nA
            kTx = shared.hkdfDerivedSymmetricKey(using: SHA256.self, salt: salt, sharedInfo: Data("FREG v1 i2a".utf8), outputByteCount: 32)
            kRx = shared.hkdfDerivedSymmetricKey(using: SHA256.self, salt: salt, sharedInfo: Data("FREG v1 a2i".utf8), outputByteCount: 32)
            sendPlain(["t": "reveal", "n": nI.base64EncodedString()])
            if pairMode {
                state = .pairing
                let code = FCrypto.sas(pkI: identity.pub, pkA: pk, nI: nI, nA: nA)
                sas = code
                Log.i("pairing with \(peerName)")
                delegate?.linkNeedsConfirm(self, code: code)
            } else {
                state = .session
                Log.i("secure session with \(peerName)")
                delegate?.linkReady(self, newlyPaired: false)
            }

        default:
            Log.i("unknown plain message")
        }
    }

    private func onSealed(_ rec: Data) throws {
        guard let key = kRx else { return Log.i("sealed record before handshake, ignored") }
        guard rec.count >= 1 + 8 + 16 else { throw LinkError.bad }
        var ctr: UInt64 = 0
        for i in 1...8 { ctr = (ctr << 8) | UInt64(rec[i]) }
        if let last = rxCounter, ctr <= last { return fail("replayed record", .other) }
        let plain: Data
        do { plain = try FCrypto.open(key: key, counter: ctr, sealed: rec.subdata(in: 9..<rec.count)) }
        catch { return fail("could not decrypt record #\(ctr) (\(rec.count) bytes)", .other) }
        rxCounter = ctr
        let json: Data
        do { json = try Pack.unpack(plain) }
        catch { return fail("could not unzip record #\(ctr) (\(plain.count) bytes)", .other) }
        switch state {
        case .pairing:
            guard let m = try JSONSerialization.jsonObject(with: json) as? [String: Any],
                  (m["t"] as? String) == "pair_confirm" else { return }
            if (m["ok"] as? Bool) != true {
                return fail("Pairing was cancelled on the Android phone", .cancelled)
            }
            remoteOk = true
            finishPairing()
        case .session:
            delegate?.linkMessage(self, json)
        default:
            break
        }
    }

    /// The user tapped Confirm / Cancel on this iPhone.
    func userConfirm(_ ok: Bool) {
        guard state == .pairing else { return }
        send(["t": "pair_confirm", "ok": ok])
        if !ok { return fail("Pairing cancelled", .cancelled) }
        localOk = true
        finishPairing()
    }

    private func finishPairing() {
        guard localOk, remoteOk else { return }
        state = .session
        Log.i("paired with \(peerName)")
        delegate?.linkReady(self, newlyPaired: true)
    }

    @discardableResult
    func send(_ obj: [String: Any]) -> Bool {
        guard let key = kTx, state == .session || state == .pairing else { return false }
        do {
            let json = try JSONSerialization.data(withJSONObject: obj)
            let sealed = try FCrypto.seal(key: key, counter: txCounter, plain: Pack.pack(json))
            var rec = Data([2])
            withUnsafeBytes(of: txCounter.bigEndian) { rec.append(contentsOf: $0) }
            rec.append(sealed)
            txCounter += 1
            out(rec)
            return true
        } catch {
            Log.i("send failed: \(error)")
            return false
        }
    }

    private func sendPlain(_ obj: [String: Any]) {
        guard let json = try? JSONSerialization.data(withJSONObject: obj) else { return }
        out(Data([1]) + json)
    }

    private func fail(_ reason: String, _ kind: FailKind) {
        guard state != .closed else { return }
        state = .closed
        Log.i("link closed: \(reason)")
        delegate?.linkFailed(self, reason: reason, kind: kind)
    }

    func close() { state = .closed }
}
