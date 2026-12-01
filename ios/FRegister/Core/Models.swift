import Foundation

typealias JSON = [String: Any]

extension Dictionary where Key == String, Value == Any {
    func str(_ k: String) -> String? { self[k] as? String }
    func i64(_ k: String) -> Int64 { (self[k] as? NSNumber)?.int64Value ?? 0 }
    func int(_ k: String) -> Int { (self[k] as? NSNumber)?.intValue ?? 0 }
    func bool(_ k: String) -> Bool { (self[k] as? NSNumber)?.boolValue ?? false }
    func arr(_ k: String) -> [JSON] { self[k] as? [JSON] ?? [] }
}

/// One SMS row from Android. type: 1 inbox, 2 sent, 3 draft, 4 outbox, 5 failed, 6 queued.
struct SMS: Codable, Hashable, Identifiable {
    var id: Int64
    var tid: Int64
    var addr: String
    var name: String?
    var body: String
    var date: Int64
    var type: Int
    var read: Bool
    var sub: Int

    var incoming: Bool { type == 1 }
    var failed: Bool { type == 5 }
    var draft: Bool { type == 3 }
}

extension SMS {
    init?(_ j: JSON) {
        guard j["id"] != nil, j["tid"] != nil else { return nil }
        self.init(
            id: j.i64("id"), tid: j.i64("tid"), addr: j.str("addr") ?? "",
            name: j.str("name").flatMap { $0.isEmpty ? nil : $0 },
            body: j.str("body") ?? "", date: j.i64("date"), type: j.int("type"),
            read: j.bool("read"), sub: j.int("sub")
        )
    }
}

struct ThreadSummary: Codable, Hashable, Identifiable {
    var tid: Int64
    var addr: String
    var name: String?
    var last: SMS
    var count: Int
    var unread: Int
    var unreadDate: Int64

    var id: Int64 { tid }
}

extension ThreadSummary {
    init?(_ j: JSON) {
        guard j["tid"] != nil, let lj = j["last"] as? JSON, let last = SMS(lj) else { return nil }
        self.init(
            tid: j.i64("tid"), addr: j.str("addr") ?? last.addr,
            name: j.str("name").flatMap { $0.isEmpty ? nil : $0 } ?? last.name,
            last: last, count: j.int("count"), unread: j.int("unread"), unreadDate: j.i64("unread_date")
        )
    }
}

struct Phone: Codable, Hashable {
    var n: String
    var l: String
}

struct Contact: Codable, Hashable, Identifiable {
    var id: Int64
    var name: String
    var fav: Bool
    var phones: [Phone]
}

extension Contact {
    init?(_ j: JSON) {
        let name = (j.str("name") ?? "").trimmingCharacters(in: .whitespaces)
        let phones = j.arr("phones").compactMap { p -> Phone? in
            guard let n = p.str("n"), !n.isEmpty else { return nil }
            return Phone(n: n, l: p.str("l") ?? "")
        }
        guard !phones.isEmpty else { return nil }
        self.init(id: j.i64("id"), name: name.isEmpty ? phones[0].n : name, fav: j.bool("fav"), phones: phones)
    }
}

struct SimInfo: Codable, Hashable, Identifiable {
    var id: Int
    var slot: Int
    var name: String
    var carrier: String
    var signal: Int = -1
}

struct DeviceStatus: Codable, Hashable {
    var device: String
    var model: String
    var battery: Int
    var charging: Bool = false
    var sims: [SimInfo]
}

extension DeviceStatus {
    init(_ j: JSON) {
        self.init(
            device: j.str("device") ?? "Android", model: j.str("model") ?? "", battery: j.int("battery"),
            charging: j.bool("charging"),
            sims: j.arr("sims").map {
                SimInfo(id: $0.int("id"), slot: $0.int("slot"), name: $0.str("name") ?? "SIM", carrier: $0.str("carrier") ?? "",
                        signal: $0["signal"] == nil ? -1 : $0.int("signal"))
            }
        )
    }
}

/// A message typed on this iPhone that Android hasn't stored yet.
struct Pending: Codable, Hashable, Identifiable {
    enum State: String, Codable { case sending, sent, failed }
    var id: String
    var to: String
    var key: String
    var body: String
    var date: Int64
    var sim: Int
    var state: State
    var error: String?
}

enum Phones {
    /// Same person, different formats (+98912..., 0912..., Persian digits) -> same key.
    static func key(_ addr: String) -> String {
        var digits = ""
        for s in addr.unicodeScalars where s.properties.numericType == .decimal {
            if let v = s.properties.numericValue { digits.append(String(Int(v))) }
        }
        if digits.count >= 7 { return String(digits.suffix(10)) }
        return addr.lowercased().trimmingCharacters(in: .whitespaces)
    }

    static func looksLikeNumber(_ s: String) -> Bool {
        let t = s.trimmingCharacters(in: .whitespaces)
        guard !t.isEmpty else { return false }
        let allowed = CharacterSet(charactersIn: "+0123456789 ()-۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩")
        return t.unicodeScalars.allSatisfy { allowed.contains($0) } && key(t).count >= 3
    }
}

extension Date {
    init(ms: Int64) { self.init(timeIntervalSince1970: Double(ms) / 1000) }
    var ms: Int64 { Int64(timeIntervalSince1970 * 1000) }
}
