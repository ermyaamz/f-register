import Foundation
import Observation
import UserNotifications

/// Everything the UI shows. Android is the source of truth; this is a cache plus
/// a few things only the iPhone knows (what you've read here, messages being sent).
@Observable
final class Store {
    static let shared = Store()

    private(set) var threads: [ThreadSummary] = []
    private(set) var messages: [Int64: [SMS]] = [:]
    private(set) var more: [Int64: Bool] = [:]
    private(set) var loading: Set<Int64> = []
    private(set) var contacts: [Contact] = []
    private(set) var names: [String: String] = [:]
    private(set) var pending: [Pending] = []
    private(set) var seen: [Int64: Int64] = [:]
    private(set) var forcedUnread: Set<Int64> = []
    private(set) var threadByKey: [String: Int64] = [:]
    private(set) var maxId: Int64 = 0
    var status: DeviceStatus?

    /// Conversation to open (set by notifications / contacts).
    var route: String?
    /// Conversation on screen right now.
    var viewingKey: String?
    var active = true

    @ObservationIgnored private var reqInfo: [String: (key: String, body: String)] = [:]
    @ObservationIgnored private var saveWork: DispatchWorkItem?
    @ObservationIgnored private var lastBadge = -1
    @ObservationIgnored private let file: URL

    init() {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        file = dir.appendingPathComponent("store.json")
        load()
    }

    // MARK: - Lookups

    func thread(forKey key: String) -> ThreadSummary? {
        guard let tid = threadByKey[key] else { return nil }
        return threads.first { $0.tid == tid }
    }

    func title(addr: String, name: String? = nil) -> String {
        if let n = name, !n.isEmpty { return n }
        if let n = names[Phones.key(addr)] { return n }
        return addr
    }

    func title(_ t: ThreadSummary) -> String { title(addr: t.addr, name: t.name) }

    func isUnread(_ t: ThreadSummary) -> Bool {
        if forcedUnread.contains(t.tid) { return true }
        return t.unreadDate > (seen[t.tid] ?? 0)
    }

    var unreadCount: Int { threads.reduce(0) { $0 + (isUnread($1) ? 1 : 0) } }

    var viewingTid: Int64? { viewingKey.flatMap { threadByKey[$0] } }

    func pending(forKey key: String) -> [Pending] { pending.filter { $0.key == key } }

    // MARK: - From Android

    func applyThreads(_ items: [JSON], maxId newMax: Int64) {
        threads = items.compactMap(ThreadSummary.init).sorted { $0.last.date > $1.last.date }
        for t in threads where messages[t.tid] != nil { merge([t.last], into: t.tid) }
        maxId = max(maxId, newMax)
        let hourAgo = Date().ms - 3_600_000
        pending.removeAll { $0.state == .sent && $0.date < hourAgo }
        reindex()
        changed()
    }

    /// Messages missed while disconnected. Thread summaries already include them.
    func applyBatch(_ items: [JSON]) -> [SMS] {
        let list = items.compactMap(SMS.init)
        if list.count >= 300 {
            // too big a gap, reload conversations when they are opened
            messages.removeAll()
            more.removeAll()
        } else {
            for (tid, group) in Dictionary(grouping: list, by: \.tid) where messages[tid] != nil {
                merge(group, into: tid)
            }
        }
        for m in list {
            matchPending(m)
            maxId = max(maxId, m.id)
        }
        changed()
        return list
    }

    /// A new message on Android (received, or sent by anyone). Returns false for duplicates.
    @discardableResult
    func applyLive(_ m: SMS) -> Bool {
        maxId = max(maxId, m.id)
        if messages[m.tid]?.contains(where: { $0.id == m.id }) == true {
            merge([m], into: m.tid)
            changed()
            return false
        }
        matchPending(m)
        if messages[m.tid] != nil { merge([m], into: m.tid) }
        let fresh = m.incoming && !m.read
        if let i = threads.firstIndex(where: { $0.tid == m.tid }) {
            var t = threads[i]
            if m.date >= t.last.date { t.last = m }
            t.count += 1
            if fresh {
                t.unread += 1
                t.unreadDate = max(t.unreadDate, m.date)
            }
            if t.name == nil { t.name = m.name }
            threads[i] = t
        } else {
            threads.append(ThreadSummary(
                tid: m.tid, addr: m.addr, name: m.name, last: m, count: 1,
                unread: fresh ? 1 : 0, unreadDate: fresh ? m.date : 0
            ))
        }
        threads.sort { $0.last.date > $1.last.date }
        reindex()
        if active, viewingKey == Phones.key(m.addr) { markSeen(m.tid) }
        changed()
        return true
    }

    func applyThreadPage(tid: Int64, before: Int64, items: [JSON], more hasMore: Bool) {
        let list = items.compactMap(SMS.init).sorted { ($0.date, $0.id) < ($1.date, $1.id) }
        loading.remove(tid)
        if before != 0 {
            merge(list, into: tid)
            more[tid] = hasMore
        } else if let old = messages[tid], !old.isEmpty {
            if list.count >= 60, let first = list.first, let lastOld = old.last, lastOld.date < first.date {
                // a gap between what we had and the newest page: start over from the newest page
                messages[tid] = list
                more[tid] = hasMore
            } else {
                merge(list, into: tid)
                if let o = old.first, let f = list.first, f.date <= o.date { more[tid] = hasMore }
            }
        } else {
            messages[tid] = list
            more[tid] = hasMore
        }
        if active, viewingTid == tid { markSeen(tid) }
        changed()
    }

    func setLoading(_ tid: Int64) { loading.insert(tid) }

    func setContacts(_ items: [JSON]) {
        contacts = items.compactMap(Contact.init).sorted {
            $0.name.localizedStandardCompare($1.name) == .orderedAscending
        }
        rebuildNames()
        changed()
    }

    // MARK: - Sending

    func addPending(req: String, to: String, body: String, sim: Int) {
        let p = Pending(id: req, to: to, key: Phones.key(to), body: body, date: Date().ms, sim: sim, state: .sending)
        pending.append(p)
        reqInfo[req] = (p.key, body)
        DispatchQueue.main.asyncAfter(deadline: .now() + 90) { [weak self] in
            guard let self, let i = self.pending.firstIndex(where: { $0.id == req && $0.state == .sending }) else { return }
            self.pending[i].state = .failed
            self.pending[i].error = "No answer from the Android phone"
            self.changed()
        }
        changed()
    }

    func sendResult(req: String, ok: Bool, error: String?) {
        if let i = pending.firstIndex(where: { $0.id == req }) {
            pending[i].state = ok ? .sent : .failed
            pending[i].error = ok ? nil : (error ?? "Not sent")
        } else if !ok, let info = reqInfo[req] {
            // Android already stored it as outgoing; show it as failed
            for (tid, arr) in messages {
                if let j = arr.lastIndex(where: { !$0.incoming && $0.body == info.body && Phones.key($0.addr) == info.key }) {
                    messages[tid]?[j].type = 5
                }
            }
            if let i = threads.firstIndex(where: { Phones.key($0.addr) == info.key && $0.last.body == info.body && !$0.last.incoming }) {
                threads[i].last.type = 5
            }
        }
        if ok { reqInfo[req] = nil }
        changed()
    }

    func removePending(_ id: String) {
        pending.removeAll { $0.id == id }
        changed()
    }

    func connectionLost() {
        var touched = false
        for i in pending.indices where pending[i].state == .sending {
            pending[i].state = .failed
            pending[i].error = "Connection to the Android phone was lost"
            touched = true
        }
        loading.removeAll()
        if touched { changed() }
    }

    /// The real stored copy of something we sent replaces the local one.
    private func matchPending(_ m: SMS) {
        guard !m.incoming, !m.draft else { return }
        let k = Phones.key(m.addr)
        if let i = pending.firstIndex(where: { $0.key == k && $0.body == m.body && m.date >= $0.date - 120_000 }) {
            pending.remove(at: i)
        }
    }

    // MARK: - Read state (this iPhone only)

    func markSeen(_ tid: Int64) {
        guard let t = threads.first(where: { $0.tid == tid }) else { return }
        let v = max(t.last.date, t.unreadDate)
        if (seen[tid] ?? 0) < v || forcedUnread.contains(tid) {
            seen[tid] = v
            forcedUnread.remove(tid)
            changed()
        }
        Notifier.shared.clear(tid: tid)
    }

    func markUnread(_ tid: Int64) {
        forcedUnread.insert(tid)
        changed()
    }

    func markAllSeen() {
        for t in threads { seen[t.tid] = max(t.last.date, t.unreadDate) }
        forcedUnread.removeAll()
        changed()
    }

    // MARK: - Reset

    func clearAll() {
        threads = []
        messages = [:]
        more = [:]
        loading = []
        contacts = []
        names = [:]
        pending = []
        seen = [:]
        forcedUnread = []
        threadByKey = [:]
        maxId = 0
        status = nil
        reqInfo = [:]
        saveWork?.cancel()
        try? FileManager.default.removeItem(at: file)
        updateBadge()
    }

    // MARK: - Internals

    private func merge(_ list: [SMS], into tid: Int64) {
        var arr = messages[tid] ?? []
        var index: [Int64: Int] = [:]
        for (i, m) in arr.enumerated() { index[m.id] = i }
        for m in list {
            if let i = index[m.id] {
                arr[i] = m
            } else {
                index[m.id] = arr.count
                arr.append(m)
            }
        }
        arr.sort { ($0.date, $0.id) < ($1.date, $1.id) }
        messages[tid] = arr
    }

    private func reindex() {
        var map: [String: Int64] = [:]
        // threads are newest first; keep the newest thread for a number
        for t in threads where map[Phones.key(t.addr)] == nil { map[Phones.key(t.addr)] = t.tid }
        threadByKey = map
    }

    private func rebuildNames() {
        var n: [String: String] = [:]
        for c in contacts {
            for p in c.phones { n[Phones.key(p.n)] = c.name }
        }
        names = n
    }

    private func changed() {
        updateBadge()
        saveWork?.cancel()
        let w = DispatchWorkItem { [weak self] in self?.save() }
        saveWork = w
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.5, execute: w)
    }

    private func updateBadge() {
        let n = unreadCount
        guard n != lastBadge else { return }
        lastBadge = n
        UNUserNotificationCenter.current().setBadgeCount(n) { _ in }
    }

    private struct Snapshot: Codable {
        var threads: [ThreadSummary]
        var messages: [Int64: [SMS]]
        var more: [Int64: Bool]
        var contacts: [Contact]
        var pending: [Pending]
        var seen: [Int64: Int64]
        var forcedUnread: [Int64]
        var maxId: Int64
        var status: DeviceStatus?
    }

    private func save() {
        var msgs: [Int64: [SMS]] = [:]
        var mr = more
        for (tid, arr) in messages {
            if arr.count > 200 {
                msgs[tid] = Array(arr.suffix(200))
                mr[tid] = true
            } else {
                msgs[tid] = arr
            }
        }
        let s = Snapshot(
            threads: threads, messages: msgs, more: mr, contacts: contacts, pending: pending,
            seen: seen, forcedUnread: Array(forcedUnread), maxId: maxId, status: status
        )
        do {
            let d = try JSONEncoder().encode(s)
            try d.write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        } catch {
            Log.i("save failed: \(error.localizedDescription)")
        }
    }

    private func load() {
        guard let d = try? Data(contentsOf: file), let s = try? JSONDecoder().decode(Snapshot.self, from: d) else { return }
        threads = s.threads
        messages = s.messages
        more = s.more
        contacts = s.contacts
        pending = s.pending
        seen = s.seen
        forcedUnread = Set(s.forcedUnread)
        maxId = s.maxId
        status = s.status
        for i in pending.indices where pending[i].state == .sending {
            pending[i].state = .failed
            pending[i].error = "The app was closed while sending"
        }
        rebuildNames()
        reindex()
    }
}
