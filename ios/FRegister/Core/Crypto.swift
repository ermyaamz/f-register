import CryptoKit
import Foundation
import Security

/// Crypto that must match the Android side byte for byte:
/// P-256 keys in X9.63 form (65 bytes), ECDH, HKDF-SHA256,
/// AES-256-GCM with a 12-byte nonce = 4 zero bytes + 8-byte big-endian counter.
enum FCrypto {
    static func random(_ n: Int) -> Data {
        var d = Data(count: n)
        let ok = d.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, n, $0.baseAddress!) }
        precondition(ok == errSecSuccess, "no randomness")
        return d
    }

    static func sha256(_ parts: Data...) -> Data {
        var h = SHA256()
        for p in parts { h.update(data: p) }
        return Data(h.finalize())
    }

    /// The iPhone commits to its nonce before it sees Android's, so nobody can grind the 6-digit code.
    static func commit(pkI: Data, nI: Data) -> Data {
        sha256(Data("FREG-C".utf8), pkI, nI)
    }

    /// 6-digit code both phones show while pairing.
    static func sas(pkI: Data, pkA: Data, nI: Data, nA: Data) -> String {
        let h = sha256(Data("FREG-SAS".utf8), pkI, pkA, nI, nA)
        var v: UInt64 = 0
        for i in 0..<4 { v = (v << 8) | UInt64(h[i]) }
        return String(format: "%06d", Int(v % 1_000_000))
    }

    static func nonce(_ counter: UInt64) throws -> AES.GCM.Nonce {
        var n = Data(count: 4)
        withUnsafeBytes(of: counter.bigEndian) { n.append(contentsOf: $0) }
        return try AES.GCM.Nonce(data: n)
    }

    static func seal(key: SymmetricKey, counter: UInt64, plain: Data) throws -> Data {
        let box = try AES.GCM.seal(plain, using: key, nonce: nonce(counter))
        return box.ciphertext + box.tag
    }

    static func open(key: SymmetricKey, counter: UInt64, sealed: Data) throws -> Data {
        let s = Data(sealed)
        guard s.count >= 16 else { throw LinkError.bad }
        let box = try AES.GCM.SealedBox(nonce: nonce(counter), ciphertext: s.prefix(s.count - 16), tag: s.suffix(16))
        return try AES.GCM.open(box, using: key)
    }
}

/// Sealed plaintext = [0][JSON] or [1][raw DEFLATE of JSON] (big messages only).
enum Pack {
    static func pack(_ json: Data) throws -> Data {
        if json.count < 256 { return Data([0]) + json }
        let c = try (json as NSData).compressed(using: .zlib) as Data
        return Data([1]) + c
    }

    static func unpack(_ p: Data) throws -> Data {
        let p = Data(p)
        guard let flag = p.first else { throw LinkError.bad }
        let body = p.subdata(in: 1..<p.count)
        if flag == 0 { return body }
        return try (body as NSData).decompressed(using: .zlib) as Data
    }
}

enum LinkError: Error {
    case bad
}

// MARK: - Keys

enum Keychain {
    private static let service = "com.fregister"

    /// nil + errSecItemNotFound means "not there"; other statuses mean "can't read right now" (e.g. locked).
    static func get(_ account: String) -> (Data?, OSStatus) {
        let q: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var out: CFTypeRef?
        let st = SecItemCopyMatching(q as CFDictionary, &out)
        return (out as? Data, st)
    }

    @discardableResult
    static func set(_ account: String, _ data: Data) -> Bool {
        let q: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        SecItemDelete(q as CFDictionary)
        var a = q
        a[kSecValueData as String] = data
        a[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        return SecItemAdd(a as CFDictionary, nil) == errSecSuccess
    }
}

/// Long-term identity key of this iPhone.
struct Identity {
    let priv: P256.KeyAgreement.PrivateKey
    var pub: Data { priv.publicKey.x963Representation }

    /// nil when the keychain can't be read yet (phone not unlocked since boot).
    static func load() -> Identity? {
        let (raw, st) = Keychain.get("identity")
        if let raw, let k = try? P256.KeyAgreement.PrivateKey(rawRepresentation: raw) {
            return Identity(priv: k)
        }
        guard st == errSecItemNotFound else {
            Log.i("keychain not readable yet (\(st))")
            return nil
        }
        let k = P256.KeyAgreement.PrivateKey()
        if !Keychain.set("identity", k.rawRepresentation) { Log.i("could not save this iPhone's key") }
        Log.i("created this iPhone's key")
        return Identity(priv: k)
    }

    var fingerprint: String {
        FCrypto.sha256(pub).prefix(4).map { String(format: "%02X", $0) }.joined()
    }
}

/// The one Android phone this iPhone trusts.
enum Trust {
    private static let d = UserDefaults.standard

    static var pk: Data? { d.data(forKey: "trust.pk") }
    static var name: String? { d.string(forKey: "trust.name") }

    static func save(pk: Data, name: String) {
        d.set(pk, forKey: "trust.pk")
        d.set(name, forKey: "trust.name")
    }

    static func updateName(_ name: String) {
        if pk != nil { d.set(name, forKey: "trust.name") }
    }

    static func clear() {
        d.removeObject(forKey: "trust.pk")
        d.removeObject(forKey: "trust.name")
    }
}
