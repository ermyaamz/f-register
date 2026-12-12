import SwiftUI
import XCTest
import TetherCore
@testable import Tether

/// Message bubbles (Views/RichText.swift): what in a text becomes tappable and what a tap does. A one-time code is
/// copied, never dialled; a phone number asks before calling (our own scheme, not tel:); sender formatting shows; a
/// right-to-left text keeps its left-to-right items whole.
@MainActor
final class RichTextTests: XCTestCase {
    private func links(_ text: String, mine: Bool = false) -> [URL] {
        RichTextCache.render(MessageText.parse(text), mine: mine).runs.compactMap(\.link)
    }

    func testLinksEmailAndPhonesBecomeTappable() {
        let l = links("Mail support@example.com or call +1 (555) 010-0123, see https://example.com/a?b=1 now")
        XCTAssertTrue(l.contains(URL(string: "mailto:support@example.com")!), "\(l)")
        XCTAssertTrue(l.contains(URL(string: "\(RichTextCache.phoneScheme):+15550100123")!), "\(l)")
        XCTAssertTrue(l.contains(URL(string: "https://example.com/a?b=1")!), "\(l)")
        XCTAssertFalse(l.contains { $0.scheme == "tel" }, "a number never dials straight from a bubble")
    }

    /// A one-time code is a copy action, shown bold, on both bubble colours.
    func testOneTimeCodeCopies() throws {
        for mine in [false, true] {
            let a = RichTextCache.render(MessageText.parse("Your verification code is 482913. Do not share it."), mine: mine)
            let run = try XCTUnwrap(a.runs.first { $0.link != nil })
            XCTAssertEqual(run.link, URL(string: "\(RichTextCache.codeScheme):482913"))
            XCTAssertTrue(run.inlinePresentationIntent?.contains(.stronglyEmphasized) == true)
            XCTAssertEqual(String(a[run.range].characters), "482913")
            guard case .copyCode(let c) = RichTextAction(run.link!) else { return XCTFail("a code must be copied") }
            XCTAssertEqual(c, "482913")
        }
    }

    func testTapActions() {
        guard case .phone(let n) = RichTextAction(URL(string: "\(RichTextCache.phoneScheme):+10000000001")!) else { return XCTFail() }
        XCTAssertEqual(n, "+10000000001")
        var c = URLComponents(); c.scheme = RichTextCache.addressScheme; c.path = "1 Test Street"
        guard case .system(let maps) = RichTextAction(c.url!) else { return XCTFail() }
        XCTAssertEqual(maps.host, "maps.apple.com")
        XCTAssertEqual(URLComponents(url: maps, resolvingAgainstBaseURL: false)?.queryItems?.first?.value, "1 Test Street")
        guard case .system(let web) = RichTextAction(URL(string: "https://example.com")!) else { return XCTFail() }
        XCTAssertEqual(web, URL(string: "https://example.com"))
    }

    /// *bold*, _italic_ and `code` show as such, without their markers.
    func testSenderFormatting() {
        let a = RichTextCache.render(MessageText.parse("Sale *50% off* today, _only_ online. Use `SAVE10`"), mine: false)
        XCTAssertEqual(String(a.characters), "Sale 50% off today, only online. Use SAVE10")
        func intent(_ s: String) -> InlinePresentationIntent? {
            a.runs.first { String(a[$0.range].characters) == s }?.inlinePresentationIntent
        }
        XCTAssertTrue(intent("50% off")?.contains(.stronglyEmphasized) == true)
        XCTAssertTrue(intent("only")?.contains(.emphasized) == true)
        XCTAssertTrue(intent("SAVE10")?.contains(.code) == true)
    }

    /// In a Persian text a link is wrapped in a left-to-right isolate; an English text gets none.
    func testRightToLeftIsolates() {
        let rtl = String(RichTextCache.render(MessageText.parse("سلام، لینک: https://example.com/pay"), mine: false).characters)
        XCTAssertTrue(rtl.contains("\u{2066}https://example.com/pay\u{2069}"), rtl.debugDescription)
        let ltr = String(RichTextCache.render(MessageText.parse("Hello, link: https://example.com/pay"), mine: false).characters)
        XCTAssertFalse(ltr.contains("\u{2066}"))
    }

    /// The cache follows the message: an edited body (same id) is parsed again.
    func testCacheFollowsTheBody() {
        let c = RichTextCache()
        let a = c.entry(for: sms(901, thread: 1, body: "see https://example.com"), mine: false)
        XCTAssertEqual(a.parsed.entities.count, 1)
        let b = c.entry(for: sms(901, thread: 1, body: "plain text"), mine: false)
        XCTAssertTrue(b.parsed.entities.isEmpty)
        XCTAssertEqual(String(b.text.characters), "plain text")
    }
}
