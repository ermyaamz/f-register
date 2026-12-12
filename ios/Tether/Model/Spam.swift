import Foundation
import TetherCore

/// F register: promotional texts (ads from service lines, "لغو۱۱" offers) go to a Spam folder, out of the main list,
/// the badge and notifications. Contacts, conversations the owner has written in, and codes or bank texts never do.
/// Long-press › Move to Spam / Not Spam overrides the guess per conversation.
enum SpamFilter {
    static let spamKey = "spamThreads"
    static let notSpamKey = "notSpamThreads"

    static func ids(_ raw: String) -> Set<Int64> { Set(raw.split(separator: ",").compactMap { Int64($0) }) }
    static func raw(_ ids: Set<Int64>) -> String { ids.sorted().map(String.init).joined(separator: ",") }

    static var manualSpam: Set<Int64> { ids(UserDefaults.standard.string(forKey: spamKey) ?? "") }
    static var manualNotSpam: Set<Int64> { ids(UserDefaults.standard.string(forKey: notSpamKey) ?? "") }

    static func mark(_ thread: Int64, spam: Bool) {
        var s = manualSpam, n = manualNotSpam
        if spam { s.insert(thread); n.remove(thread) } else { s.remove(thread); n.insert(thread) }
        UserDefaults.standard.set(raw(s), forKey: spamKey)
        UserDefaults.standard.set(raw(n), forKey: notSpamKey)
        rev &+= 1
    }
    /// Bumped by every manual mark (keys the unread-count cache).
    nonisolated(unsafe) static var rev = 0

    /// An Iranian or international mobile number (a person), not a service line or a name.
    static func isMobile(_ address: String) -> Bool {
        let d = address.filter(\.isNumber).map { $0.wholeNumberValue.map(String.init) ?? "" }.joined()
        if address.contains(where: \.isLetter) { return false }
        if d.hasPrefix("09") && d.count == 11 { return true }
        if d.hasPrefix("989") && d.count == 12 { return true }
        if d.hasPrefix("00989") && d.count == 14 { return true }
        // Other countries: a full international number (+…) of usual length is a person.
        return address.hasPrefix("+") && !d.hasPrefix("98") && (10...15).contains(d.count)
    }

    private static let keep = ["کد", "رمز", "تایید", "تأیید", "واریز", "برداشت", "مانده", "موجودی", "code", "otp", "password",
                               "verification", "verify"]
    private static let optOut = ["انصراف", "unsubscribe", "stop"]

    /// A one-time code or a bank/transaction text: always kept in the main list.
    static func isImportant(_ body: String) -> Bool {
        let b = body.lowercased()
        return keep.contains { b.contains($0) }
    }

    /// "لغو۱۱" / "لغو 11": the opt-out every Iranian ad ends with.
    static func hasOptOut(_ body: String) -> Bool {
        let b = body.lowercased()
        if b.range(of: #"لغو\s*[0-9۰-۹]"#, options: .regularExpression) != nil { return true }
        return optOut.contains { b.contains($0) }
    }

    private static let codeWords = #"(کد|رمز|code|otp|password|passcode|pin|verification|verify|تایید|تأیید|ورود|یکبار|یک بار|login)"#
    private static let adWords = ["تخفیف", "discount", "جایزه", "قرعه", "٪", "%", "off ", "سود ", "هدیه"]
    private static let bankWords = ["واریز", "برداشت", "مانده", "تراکنش", "رمز پویا", "رمز دوم", "انتقال", "خرید از"]

    /// A one-time code (login, verification, payment): a code word and a 4–8 digit number, and no ad wording. Kept
    /// even when the line also appends an opt-out (owner, 2026-12-12: never lose a site code to spam).
    static func isOneTimeCode(_ body: String) -> Bool {
        let b = body.lowercased()
        guard b.range(of: codeWords, options: .regularExpression) != nil,
              b.range(of: #"(?<![0-9۰-۹])[0-9۰-۹]{4,8}(?![0-9۰-۹])"#, options: .regularExpression) != nil else { return false }
        return !adWords.contains { b.contains($0) }
    }

    /// A bank transaction text (deposit, withdrawal, balance): banks never add an opt-out.
    static func isBank(_ body: String) -> Bool {
        let b = body.lowercased()
        return bankWords.contains { b.contains($0) } && !hasOptOut(b) && !adWords.contains { b.contains($0) }
    }

    static func guess(address: String, body: String, known: Bool, wrote: Bool) -> Bool {
        if known || wrote { return false }
        if isOneTimeCode(body) || isBank(body) { return false }
        // An ad with a "کد تخفیف" ends with its opt-out; codes and bank texts are kept above.
        if hasOptOut(body) { return true }
        if isImportant(body) || isMobile(address) { return false }
        // A service line (short number or a name): an ad unless it is a code or bank text (above).
        return true
    }
}

extension AppModel {
    func isSpam(_ c: Conversation, written: Set<Int64>? = nil) -> Bool {
        if SpamFilter.manualNotSpam.contains(c.thread) { return false }
        if SpamFilter.manualSpam.contains(c.thread) { return true }
        let wrote = (written ?? writtenThreads).contains(c.thread)
        return SpamFilter.guess(address: c.address, body: c.last.body, known: name(for: c.address) != nil, wrote: wrote)
    }

    /// For a text that just arrived (no notification for spam).
    func isSpam(_ m: Sms) -> Bool {
        if SpamFilter.manualNotSpam.contains(m.thread) { return false }
        if SpamFilter.manualSpam.contains(m.thread) { return true }
        return SpamFilter.guess(address: m.addr, body: m.body, known: name(for: m.addr) != nil, wrote: writtenThreads.contains(m.thread))
    }
}
