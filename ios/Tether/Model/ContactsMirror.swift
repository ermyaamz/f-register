import Contacts
import Foundation
import TetherCore

/// The Android phone's contacts copied into this iPhone's Contacts (Link › Numbers in other apps, off by default), so
/// the Phone app's Recents, Siri and caller ID show names as they would with the SIM in the iPhone (owner, 2026-12-01).
///
/// It only ever touches contacts it created itself: their identifiers are kept in `contacts-mirror.json`, they are put
/// in a "F register" group, and a number already on one of the owner's own iPhone contacts is never copied again.
/// Switching it off deletes exactly those contacts and the group.
@MainActor
final class ContactsMirror {
    static let enabledKey = "contactsToIPhone"
    static var enabled: Bool { UserDefaults.standard.bool(forKey: enabledKey) }

    /// What the mirror knows of one copied contact: its iPhone identifier and the fingerprint it was written with.
    struct Entry: Codable, Equatable { var cn: String; var print: String }
    struct State: Codable, Equatable { var group: String?; var entries: [String: Entry] = [:] }

    /// What to change on the iPhone (pure, for tests).
    struct Plan: Equatable {
        var add: [Contact] = []
        var update: [Contact] = []
        var remove: [String] = []   // Android contact ids
        var isEmpty: Bool { add.isEmpty && update.isEmpty && remove.isEmpty }
    }

    /// Last nine digits of a number: "+98 912 345 6789", "09123456789" and "9123456789" are one number.
    nonisolated static func key(_ number: String) -> String { String(number.filter(\.isNumber).suffix(9)) }

    /// Name, numbers and e-mails: a contact is written again only when one of them changed.
    nonisolated static func fingerprint(_ c: Contact) -> String {
        ([c.name] + c.phones.map { "\($0.type):\($0.label ?? ""):\($0.n)" }.sorted() + c.emails.sorted()
         + [c.photo.map { "photo:\($0.count):\($0.suffix(24))" } ?? ""]).joined(separator: "|")
    }

    /// The changes that make the iPhone's copies match [contacts]. The owner's own iPhone contacts come first (owner,
    /// 2026-12-12): a contact is copied only when none of its numbers is already in another contact (an own iPhone contact,
    /// [ownNumbers], or one copied before it) and its name is not taken either ([ownNames]). A contact with no number is not
    /// copied; a copy whose contact is gone, lost its numbers or now duplicates another contact is removed.
    nonisolated static func plan(_ contacts: [Contact], entries: [String: Entry], ownNumbers: Set<String>, ownNames: Set<String> = []) -> Plan {
        var p = Plan()
        var wanted = Set<String>()
        var takenNumbers = ownNumbers
        var takenNames = ownNames
        // Starred and longer-known (lower id) contacts win a shared number.
        for c in contacts.sorted(by: { ($0.starred ? 0 : 1, $0.id) < ($1.starred ? 0 : 1, $1.id) }) {
            let keys = Set(c.phones.map { key($0.n) }.filter { !$0.isEmpty })
            let name = normName(c.name)
            guard !keys.isEmpty, keys.isDisjoint(with: takenNumbers), name.isEmpty || !takenNames.contains(name) else { continue }
            takenNumbers.formUnion(keys)
            if !name.isEmpty { takenNames.insert(name) }
            let id = String(c.id)
            wanted.insert(id)
            if let e = entries[id] {
                if e.print != fingerprint(c) { p.update.append(c) }
            } else {
                p.add.append(c)
            }
        }
        p.remove = entries.keys.filter { !wanted.contains($0) }.sorted()
        return p
    }

    private let store = CNContactStore()
    private let queue = DispatchQueue(label: "app.tether.contacts-mirror")
    private var lastHash: Int?
    /// One line for Link: how many are copied, or why not.
    private(set) var status: String?
    var onStatus: (() -> Void)?

    nonisolated private static var file: URL {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        return dir.appendingPathComponent("contacts-mirror.json")
    }
    /// The iPhone identifiers of F register's own copies (so lookups of the owner's contacts can skip them).
    nonisolated static var copyIdentifiers: Set<String> { Set(load().entries.values.map(\.cn)) }
    nonisolated private static func load() -> State { (try? JSONDecoder().decode(State.self, from: Data(contentsOf: file))) ?? State() }
    private static func save(_ s: State) {
        try? FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? JSONEncoder().encode(s).write(to: file, options: .atomic)
    }

    /// After every change to the synced contacts (cheap when nothing changed): copies them when the switch is on.
    func contactsChanged(_ contacts: [Contact]) {
        guard Self.enabled else { return }
        let h = contacts.hashValue
        guard h != lastHash else { return }
        lastHash = h
        run(contacts)
    }

    /// The switch was turned on: ask for access, then copy everything.
    func turnOn(_ contacts: [Contact], done: @escaping (Bool) -> Void) {
        store.requestAccess(for: .contacts) { granted, _ in
            Task { @MainActor in
                if granted { self.lastHash = nil; self.run(contacts) } else { self.setStatus(String(localized: "Contacts access was refused: allow it in Settings › Cellular › Contacts.")) }
                done(granted)
            }
        }
    }

    /// The switch was turned off: the copies Tether made, and its group, are deleted.
    func turnOff() {
        lastHash = nil
        queue.async {
            var state = Self.load()
            let req = CNSaveRequest()
            let ids = state.entries.values.map(\.cn)
            let found = (try? self.store.unifiedContacts(matching: CNContact.predicateForContacts(withIdentifiers: ids), keysToFetch: [])) ?? []
            for c in found { if let m = c.mutableCopy() as? CNMutableContact { req.delete(m) } }
            if let g = state.group, let group = try? self.store.groups(matching: CNGroup.predicateForGroups(withIdentifiers: [g])).first,
               let mg = group.mutableCopy() as? CNMutableGroup { req.delete(mg) }
            do { try self.store.execute(req); state = State(); Self.save(state) } catch {}
            Task { @MainActor in self.setStatus(nil) }
        }
    }

    private func setStatus(_ s: String?) { status = s; onStatus?() }

    private func run(_ contacts: [Contact]) {
        queue.async {
            let status = CNContactStore.authorizationStatus(for: .contacts)
            guard status == .authorized || Self.isLimited(status) else { return }
            var state = Self.load()
            do {
                let own = try self.own(excluding: Set(state.entries.values.map(\.cn)))
                let plan = Self.plan(contacts, entries: state.entries, ownNumbers: own.numbers, ownNames: own.names)
                if !plan.isEmpty { state = try self.apply(plan, state: state) }
                Self.save(state)
                let n = state.entries.count
                Task { @MainActor in self.setStatus(String(localized: "\(n) contacts from the Android phone in the F register group")) }
            } catch {
                Task { @MainActor in self.setStatus(String(localized: "Could not copy contacts: \(error.localizedDescription)")) }
            }
        }
    }

    nonisolated private static func isLimited(_ s: CNAuthorizationStatus) -> Bool {
        if #available(iOS 18, *) { return s == .limited }
        return false
    }

    /// A name as compared for duplicates: case, spacing and Arabic/Persian letter forms do not count.
    nonisolated static func normName(_ s: String) -> String {
        s.replacingOccurrences(of: "ي", with: "ی").replacingOccurrences(of: "ك", with: "ک").replacingOccurrences(of: "\u{200C}", with: " ")
            .lowercased().split(whereSeparator: \.isWhitespace).joined(separator: " ")
    }

    /// Number keys and names of the owner's own iPhone contacts (everything but the copies).
    nonisolated private func own(excluding copies: Set<String>) throws -> (numbers: Set<String>, names: Set<String>) {
        var numbers = Set<String>(), names = Set<String>()
        let keys = [CNContactPhoneNumbersKey, CNContactGivenNameKey, CNContactFamilyNameKey].map { $0 as CNKeyDescriptor }
        try store.enumerateContacts(with: CNContactFetchRequest(keysToFetch: keys)) { c, _ in
            guard !copies.contains(c.identifier) else { return }
            for p in c.phoneNumbers { let k = Self.key(p.value.stringValue); if !k.isEmpty { numbers.insert(k) } }
            let n = Self.normName("\(c.givenName) \(c.familyName)")
            if !n.isEmpty { names.insert(n) }
        }
        return (numbers, names)
    }

    nonisolated private func apply(_ plan: Plan, state: State) throws -> State {
        var state = state
        let group = try ensureGroup(&state)
        let req = CNSaveRequest()
        var added: [(String, CNMutableContact, String)] = []
        for c in plan.add {
            let m = CNMutableContact()
            Self.fill(m, from: c)
            req.add(m, toContainerWithIdentifier: nil)
            req.addMember(m, to: group)
            added.append((String(c.id), m, Self.fingerprint(c)))
        }
        let keys: [CNKeyDescriptor] = [CNContactGivenNameKey, CNContactFamilyNameKey, CNContactPhoneNumbersKey, CNContactEmailAddressesKey,
                                       CNContactImageDataKey].map { $0 as CNKeyDescriptor }
        for c in plan.update {
            guard let e = state.entries[String(c.id)],
                  let found = try? store.unifiedContact(withIdentifier: e.cn, keysToFetch: keys),
                  let m = found.mutableCopy() as? CNMutableContact else { continue }
            Self.fill(m, from: c)
            req.update(m)
            state.entries[String(c.id)] = Entry(cn: e.cn, print: Self.fingerprint(c))
        }
        for id in plan.remove {
            if let e = state.entries[id], let found = try? store.unifiedContact(withIdentifier: e.cn, keysToFetch: []),
               let m = found.mutableCopy() as? CNMutableContact { req.delete(m) }
            state.entries[id] = nil
        }
        try store.execute(req)
        for (id, m, print) in added { state.entries[id] = Entry(cn: m.identifier, print: print) }
        return state
    }

    nonisolated private func ensureGroup(_ state: inout State) throws -> CNGroup {
        if let g = state.group, let found = try? store.groups(matching: CNGroup.predicateForGroups(withIdentifiers: [g])).first { return found }
        let g = CNMutableGroup()
        g.name = "F register"
        let req = CNSaveRequest()
        req.add(g, toContainerWithIdentifier: nil)
        try store.execute(req)
        state.group = g.identifier
        return g
    }

    nonisolated static func fill(_ m: CNMutableContact, from c: Contact) {
        m.givenName = c.name
        m.familyName = ""
        m.phoneNumbers = c.phones.map { p in
            let label: String = switch p.type {
            case "home": CNLabelHome
            case "work": CNLabelWork
            case "main": CNLabelPhoneNumberMain
            case "custom": p.label ?? CNLabelOther
            default: CNLabelPhoneNumberMobile
            }
            return CNLabeledValue(label: label, value: CNPhoneNumber(stringValue: p.n))
        }
        m.emailAddresses = c.emails.map { CNLabeledValue(label: CNLabelOther, value: $0 as NSString) }
        // The Android photo, so an incoming call (CallKit) shows the caller's picture.
        m.imageData = c.photo.flatMap { Data(base64Encoded: $0) }
    }
}
