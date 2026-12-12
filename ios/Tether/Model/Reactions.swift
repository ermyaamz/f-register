import Foundation
import TetherCore

/// SMS has no reactions. An iPhone tells a text-message recipient about a Tapback with a plain text that quotes the
/// message (`Loved “see you”`, `Reacted 🎉 to “we won”`), in the wording of Apple's own strings. The iPhone app reads
/// those texts as reactions on the message they quote, and sends its own the same way.
enum Tapback: CaseIterable {
    case love, like, dislike, laugh, emphasize, question

    var emoji: String {
        switch self {
        case .love: "❤️"
        case .like: "👍"
        case .dislike: "👎"
        case .laugh: "😂"
        case .emphasize: "‼️"
        case .question: "❓"
        }
    }

    private var verb: String {
        switch self {
        case .love: "Loved"
        case .like: "Liked"
        case .dislike: "Disliked"
        case .laugh: "Laughed at"
        case .emphasize: "Emphasized"
        case .question: "Questioned"
        }
    }

    private var removalVerb: String {
        switch self {
        case .love: "Removed a heart from"
        case .like: "Removed a like from"
        case .dislike: "Removed a dislike from"
        case .laugh: "Removed a laugh from"
        case .emphasize: "Removed an exclamation from"
        case .question: "Removed a question mark from"
        }
    }

    /// The text that gives (or takes back) this reaction on `quoted`.
    func text(on quoted: String, removing: Bool = false) -> String {
        "\(removing ? removalVerb : verb) “\(quoted)”"
    }

    /// A reaction read from a received or sent text.
    struct Parsed: Equatable {
        let emoji: String
        let quoted: String
        let removes: Bool
    }

    static func parse(_ body: String) -> Parsed? {
        let text = body.trimmingCharacters(in: .whitespacesAndNewlines)
        guard text.hasSuffix("”") || text.hasSuffix("\"") else { return nil }
        for t in allCases {
            if let q = quote(in: text, after: t.verb + " ") { return Parsed(emoji: t.emoji, quoted: q, removes: false) }
            if let q = quote(in: text, after: t.removalVerb + " ") { return Parsed(emoji: t.emoji, quoted: q, removes: true) }
        }
        // Any other emoji: "Reacted 🎉 to “…”" and "Removed 🎉 from “…”".
        for (start, middle, removes) in [("Reacted ", " to ", false), ("Removed ", " from ", true)] {
            guard text.hasPrefix(start), let gap = text.range(of: middle) else { continue }
            guard gap.lowerBound >= text.index(text.startIndex, offsetBy: start.count) else { continue }
            let emoji = String(text[text.index(text.startIndex, offsetBy: start.count) ..< gap.lowerBound])
            guard isOneEmoji(emoji), let q = quote(in: String(text[gap.upperBound...]), after: "") else { continue }
            return Parsed(emoji: emoji, quoted: q, removes: removes)
        }
        return nil
    }

    private static func quote(in text: String, after prefix: String) -> String? {
        guard text.hasPrefix(prefix) else { return nil }
        let rest = text.dropFirst(prefix.count)
        guard rest.count > 2, rest.first == "“" || rest.first == "\"" else { return nil }
        return String(rest.dropFirst().dropLast())
    }

    private static func isOneEmoji(_ s: String) -> Bool {
        // Digits and "#" count as emoji to Unicode; real ones are above U+2000.
        s.count == 1 && s.unicodeScalars.contains { $0.properties.isEmoji && $0.value > 0x2000 }
    }
}

/// A reaction shown on a bubble: one per side, the latest.
struct ReactionMark: Equatable {
    let emoji: String
    let mine: Bool
    /// The text that carries it is still being sent.
    let sending: Bool
}

/// A conversation with its reaction texts folded into the messages they quote.
struct ReactedThread {
    /// The messages to show as bubbles, in order.
    let messages: [Sms]
    /// By message id.
    let reactions: [Int64: [ReactionMark]]
    /// By message id: the reaction texts folded into it (deleting the message deletes them too).
    let folded: [Int64: [Int64]]

    /// `ordered` is one conversation, oldest first. A reaction text whose quoted message is not found stays a normal
    /// message, and so does one that could not be sent (it shows Not Delivered).
    init(_ ordered: [Sms]) {
        var shown: [Sms] = []
        var marks: [Int64: [ReactionMark]] = [:]
        var carriers: [Int64: [Int64]] = [:]
        for m in ordered {
            guard m.box != 5, let reaction = Tapback.parse(m.body), let target = Self.target(of: reaction.quoted, in: shown) else {
                shown.append(m)
                continue
            }
            carriers[target, default: []].append(m.id)
            let mine = !m.incoming
            var list = marks[target] ?? []
            if reaction.removes {
                list.removeAll { $0.mine == mine && $0.emoji == reaction.emoji }
            } else {
                list.removeAll { $0.mine == mine }
                list.append(ReactionMark(emoji: reaction.emoji, mine: mine, sending: m.box == 4 || m.box == 6))
            }
            marks[target] = list.isEmpty ? nil : list
        }
        messages = shown
        reactions = marks
        folded = carriers
    }

    /// The latest earlier message with exactly the quoted text, or starting with it when the quote was cut short.
    private static func target(of quoted: String, in earlier: [Sms]) -> Int64? {
        let q = quoted.trimmingCharacters(in: .whitespacesAndNewlines)
        let cut = q.hasSuffix("…") ? String(q.dropLast()) : nil
        return earlier.last { m in
            let body = m.body.trimmingCharacters(in: .whitespacesAndNewlines)
            if body == q { return true }
            if let cut, !cut.isEmpty { return body.hasPrefix(cut) }
            return false
        }?.id
    }
}

/// How many SMS a text takes (3GPP TS 23.038): 160 characters in the GSM alphabet (153 each when split), otherwise
/// 70 UTF-16 units (67 each). The carrier has the last word.
enum SmsLength {
    private static let basic = Set("@£$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà".unicodeScalars)
    private static let extended = Set("^{}\\[~]|€".unicodeScalars)

    static func parts(_ text: String) -> Int {
        var septets = 0
        for s in text.unicodeScalars {
            if basic.contains(s) { septets += 1 }
            else if extended.contains(s) { septets += 2 }
            else {
                let units = text.utf16.count
                return units <= 70 ? 1 : (units + 66) / 67
            }
        }
        return septets <= 160 ? 1 : (septets + 152) / 153
    }
}
