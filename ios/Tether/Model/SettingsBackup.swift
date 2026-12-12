import Foundation
import Security

/// The app's own settings (pinned conversations, spam choices, SIM choices, switches) copied to the Keychain, which an
/// iOS app keeps even when it is deleted. A free Apple ID's app is re-installed every 7 days: if that ever starts from a
/// clean app (deleted first, or another bundle ID), the settings come back on the first launch instead of being lost.
enum SettingsBackup {
    private static let service = "app.fregister.settings"
    private static let marker = "settingsBackupMarker"

    /// Saved when the app goes to the background.
    static func save() {
        guard let id = Bundle.main.bundleIdentifier,
              var all = UserDefaults.standard.persistentDomain(forName: id) else { return }
        all = all.filter { k, v in !k.hasPrefix("Apple") && !k.hasPrefix("NS") && !k.hasPrefix("com.apple") && isSimple(v) }
        guard let data = try? PropertyListSerialization.data(fromPropertyList: all, format: .binary, options: 0) else { return }
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
                                kSecAttrAccount as String: "defaults"]
        SecItemDelete(q as CFDictionary)
        var add = q
        add[kSecValueData as String] = data
        add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlock
        SecItemAdd(add as CFDictionary, nil)
    }

    /// A first launch (no marker in the settings) with a Keychain copy: the copy is put back.
    static func restoreIfFresh() {
        let d = UserDefaults.standard
        defer { d.set(true, forKey: marker) }
        guard !d.bool(forKey: marker) else { return }
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
                                kSecAttrAccount as String: "defaults", kSecReturnData as String: true,
                                kSecMatchLimit as String: kSecMatchLimitOne]
        var out: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let data = out as? Data,
              let all = try? PropertyListSerialization.propertyList(from: data, format: nil) as? [String: Any] else { return }
        for (k, v) in all where d.object(forKey: k) == nil { d.set(v, forKey: k) }
    }

    private static func isSimple(_ v: Any) -> Bool {
        switch v {
        case is String, is Bool, is Int, is Double, is Date, is Data: return true
        case let a as [Any]: return a.allSatisfy(isSimple)
        case let m as [String: Any]: return m.values.allSatisfy(isSimple)
        default: return false
        }
    }
}
