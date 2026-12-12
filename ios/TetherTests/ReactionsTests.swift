import XCTest
import TetherCore
@testable import Tether

/// Reaction texts (Apple's wording) read as reactions, and the ones the iPhone sends.
final class ReactionsTests: XCTestCase {
    private func msg(_ id: Int64, _ body: String, incoming: Bool, box: Int? = nil) -> Sms {
        Sms(id: id, thread: 1, addr: "+10000000001", body: body, date: id, box: box ?? (incoming ? 1 : 2), read: true)
    }

    /// What the app sends reads back as the same reaction, given and taken back.
    func testRoundTrip() {
        for t in Tapback.allCases {
            for removing in [false, true] {
                XCTAssertEqual(Tapback.parse(t.text(on: "see you", removing: removing)),
                               Tapback.Parsed(emoji: t.emoji, quoted: "see you", removes: removing))
            }
        }
    }

    func testAppleWording() {
        XCTAssertEqual(Tapback.parse("Laughed at “سلام به همه”")?.quoted, "سلام به همه")
        XCTAssertEqual(Tapback.parse("Removed an exclamation from “x”")?.removes, true)
        XCTAssertEqual(Tapback.parse("Reacted 🎉 to “we won”"), Tapback.Parsed(emoji: "🎉", quoted: "we won", removes: false))
        XCTAssertEqual(Tapback.parse("Removed 🎉 from “we won”")?.removes, true)
        XCTAssertEqual(Tapback.parse("Liked \"straight quotes\"")?.quoted, "straight quotes")
        XCTAssertEqual(Tapback.parse("Loved “he said “hi” to me”")?.quoted, "he said “hi” to me")
    }

    func testOrdinaryTextsAreNotReactions() {
        for body in ["Liked your idea", "Removed the files from “Downloads”", "Reacted badly to “the news”",
                     "Reacted 1 to “x”", "I Loved “it”", "Loved “”", "Loved “unclosed"] {
            XCTAssertNil(Tapback.parse(body), body)
        }
    }

    /// The reaction hides in the message it quotes: the latest one with that text, one per side, the latest wins.
    func testFoldingOntoTheQuotedMessage() {
        let t = ReactedThread([msg(1, "ok", incoming: false), msg(2, "ok", incoming: false),
                               msg(3, "Loved “ok”", incoming: true), msg(4, "Liked “ok”", incoming: true),
                               msg(5, "Questioned “ok”", incoming: false)])
        XCTAssertEqual(t.messages.map(\.id), [1, 2])
        XCTAssertEqual(t.reactions[2], [ReactionMark(emoji: "👍", mine: false, sending: false),
                                        ReactionMark(emoji: "❓", mine: true, sending: false)])
        XCTAssertNil(t.reactions[1])
    }

    /// The reaction texts folded into a message are known, so deleting the message takes them along.
    func testFoldedTextsAreKnown() {
        let t = ReactedThread([msg(1, "hi", incoming: true), msg(2, "Loved “hi”", incoming: false),
                               msg(3, "Liked “hi”", incoming: true), msg(4, "Liked “nothing”", incoming: true)])
        XCTAssertEqual(t.folded[1], [2, 3])
        XCTAssertNil(t.folded[4])
    }

    func testRemovalClearsOnlyThatSide() {
        let t = ReactedThread([msg(1, "hi", incoming: true), msg(2, "Loved “hi”", incoming: false),
                               msg(3, "Loved “hi”", incoming: true), msg(4, "Removed a heart from “hi”", incoming: false)])
        XCTAssertEqual(t.reactions[1], [ReactionMark(emoji: "❤️", mine: false, sending: false)])
        XCTAssertEqual(t.messages.map(\.id), [1])
    }

    /// Unknown quotes and unsent reaction texts stay visible; a cut-short quote matches by its start.
    func testWhatStaysAMessage() {
        let t = ReactedThread([msg(1, "a long message that goes on and on", incoming: false),
                               msg(2, "Liked “something else”", incoming: true),
                               msg(3, "Liked “a long message that…”", incoming: true),
                               msg(4, "Loved “a long message that goes on and on”", incoming: false, box: 5)])
        XCTAssertEqual(t.messages.map(\.id), [1, 2, 4])
        XCTAssertEqual(t.reactions[1]?.map(\.emoji), ["👍"])
    }

    func testSendingMarked() {
        let t = ReactedThread([msg(1, "hi", incoming: true), msg(2, "Liked “hi”", incoming: false, box: 4)])
        XCTAssertEqual(t.reactions[1]?.first?.sending, true)
    }

    /// The curly quotes are outside the GSM alphabet, so a reaction text is counted as UCS-2.
    func testSmsParts() {
        XCTAssertEqual(SmsLength.parts(String(repeating: "a", count: 160)), 1)
        XCTAssertEqual(SmsLength.parts(String(repeating: "a", count: 161)), 2)
        XCTAssertEqual(SmsLength.parts(Tapback.love.text(on: String(repeating: "a", count: 62))), 1)   // 70 units
        XCTAssertEqual(SmsLength.parts(Tapback.love.text(on: String(repeating: "a", count: 63))), 2)
        XCTAssertEqual(SmsLength.parts(String(repeating: "{", count: 81)), 2)   // two septets each
    }
}
