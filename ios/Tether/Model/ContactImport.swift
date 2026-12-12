import Contacts
import Foundation
import TetherCore

/// A contact of this iPhone on its way to the Android phone: what `contact.add` carries.
struct ImportContact: Identifiable, Equatable, Sendable {
    let id: String   // CNContact.identifier
    var name: String
    var phones: [Phone]
    var emails: [String]
}

enum ContactImport {
    /// The contacts the Android phone does not have yet. One that shares a phone number with a contact there (or,
    /// without any number, an e-mail address) is a duplicate and left out, and so is a second copy within the import.
    static func new(_ candidates: [ImportContact], existing: [Contact]) -> [ImportContact] {
        var numbers = Set(existing.flatMap(\.phones).map { PhoneNumber.matchKey($0.n) }.filter { !$0.isEmpty })
        var mails = Set(existing.flatMap(\.emails).map { $0.lowercased() })
        return candidates.filter { c in
            let ownNumbers = c.phones.map { PhoneNumber.matchKey($0.n) }.filter { !$0.isEmpty }
            let ownMails = c.emails.map { $0.lowercased() }
            if ownNumbers.isEmpty && ownMails.isEmpty { return false }   // nothing to call, text or write to
            let known = ownNumbers.isEmpty ? ownMails.contains { mails.contains($0) } : ownNumbers.contains { numbers.contains($0) }
            if known { return false }
            numbers.formUnion(ownNumbers)
            mails.formUnion(ownMails)
            return true
        }
    }

    /// An iPhone number as one of the Android phone's kinds (protocol §5); a label the user typed is kept.
    static func phone(_ number: String, label: String?) -> Phone {
        let n = number.replacingOccurrences(of: "\u{00A0}", with: " ").trimmingCharacters(in: .whitespacesAndNewlines)
        switch label {
        case CNLabelPhoneNumberMobile, CNLabelPhoneNumberiPhone: return Phone(n: n, type: "mobile")
        case CNLabelHome: return Phone(n: n, type: "home")
        case CNLabelWork: return Phone(n: n, type: "work")
        case CNLabelPhoneNumberMain: return Phone(n: n, type: "main")
        // The system's other labels are internal codes ("_$!<HomeFAX>!$_"), not words to store.
        case let custom? where !custom.isEmpty && !custom.hasPrefix("_$!<"): return Phone(n: n, type: "other", label: custom)
        default: return Phone(n: n, type: "other")
        }
    }

    static func contact(_ c: CNContact) -> ImportContact {
        let phones = c.phoneNumbers.map { phone($0.value.stringValue, label: $0.label) }.filter { !$0.n.isEmpty }
        let emails = c.emailAddresses.map { $0.value as String }.filter { !$0.isEmpty }
        let full = CNContactFormatter.string(from: c, style: .fullName) ?? ""
        let name = [full, c.organizationName, phones.first?.n ?? "", emails.first ?? ""].first { !$0.isEmpty } ?? ""
        return ImportContact(id: c.identifier, name: name, phones: phones, emails: emails)
    }

    /// Every contact this app may read: all of them, or the ones chosen with iOS 18's limited access.
    /// Call it off the main thread.
    static func readFromThisPhone() throws -> [ImportContact] {
        let keys: [CNKeyDescriptor] = [
            CNContactFormatter.descriptorForRequiredKeys(for: .fullName),
            CNContactOrganizationNameKey as CNKeyDescriptor,
            CNContactPhoneNumbersKey as CNKeyDescriptor,
            CNContactEmailAddressesKey as CNKeyDescriptor,
        ]
        let request = CNContactFetchRequest(keysToFetch: keys)
        request.sortOrder = .userDefault
        var out: [ImportContact] = []
        try CNContactStore().enumerateContacts(with: request) { c, _ in out.append(contact(c)) }
        return out
    }
}

/// An import in progress: one `contact.add` at a time, each answered by its `contact.result`, so the Android
/// phone's contacts are fetched once at the end instead of after every contact.
struct ContactImportRun: Equatable {
    private var queue: [ImportContact]
    let total: Int
    private(set) var imported = 0
    private(set) var failed = 0
    /// The request id of the `contact.add` in flight.
    private(set) var waiting: Int?
    private(set) var stopped = false

    init(_ contacts: [ImportContact]) {
        queue = contacts
        total = contacts.count
    }

    var done: Int { imported + failed }
    var finished: Bool { waiting == nil && (queue.isEmpty || stopped) }
    /// Not saved: refused by the Android phone, or never answered before the import stopped.
    var unsaved: Int { finished ? total - imported : failed }

    mutating func takeNext() -> ImportContact? {
        guard waiting == nil, !stopped, !queue.isEmpty else { return nil }
        return queue.removeFirst()
    }

    mutating func sent(_ id: Int) { waiting = id }

    /// True when this answer is the one the import waits for.
    mutating func answered(_ re: Int?, ok: Bool) -> Bool {
        guard let re, re == waiting else { return false }
        waiting = nil
        if ok { imported += 1 } else { failed += 1 }
        return true
    }

    /// The link dropped, no answer came, or the user stopped it: what is left is not sent.
    mutating func stop() {
        stopped = true
        waiting = nil
    }
}
