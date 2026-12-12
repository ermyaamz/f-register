import XCTest
@_spi(TetherApp) import TetherCore
@testable import Tether

/// The Android phone's contacts copied into this iPhone's Contacts: what is added, updated and removed, and that the
/// owner's own iPhone contacts are never duplicated (or touched: only copies the mirror made are in `entries`).
final class ContactsMirrorTests: XCTestCase {
    private func c(_ id: Int64, _ name: String, _ numbers: String...) -> Contact {
        Contact(id: id, name: name, phones: numbers.map { Phone(n: $0) })
    }

    func testOneNumberWrittenThreeWaysIsOneKey() {
        XCTAssertEqual(ContactsMirror.key("+98 912 345 6789"), ContactsMirror.key("09123456789"))
        XCTAssertEqual(ContactsMirror.key("(912) 345-6789"), ContactsMirror.key("+989123456789"))
        XCTAssertEqual(ContactsMirror.key("*140#"), "140")
    }

    func testAddsNewSkipsOwnAndNumberlessContacts() {
        let own: Set<String> = [ContactsMirror.key("+98 912 000 0001")]
        let p = ContactsMirror.plan([c(1, "Ada", "+10000000001"),
                                     c(2, "Own Bob", "09120000001"),        // already in the owner's iPhone contacts
                                     c(3, "No Number"),
                                     c(4, "Both", "09120000001", "+10000000004")],   // one number is new: copied
                                    entries: [:], ownNumbers: own)
        XCTAssertEqual(p.add.map(\.id), [1, 4])
        XCTAssertTrue(p.update.isEmpty)
        XCTAssertTrue(p.remove.isEmpty)
    }

    func testUpdatesOnlyWhatChangedAndRemovesWhatIsGone() {
        let ada = c(1, "Ada", "+10000000001"), bob = c(2, "Bob", "+10000000002")
        let entries: [String: ContactsMirror.Entry] = [
            "1": .init(cn: "cn-1", print: ContactsMirror.fingerprint(ada)),
            "2": .init(cn: "cn-2", print: ContactsMirror.fingerprint(bob)),
            "3": .init(cn: "cn-3", print: "old"),
        ]
        var renamed = bob; renamed.name = "Bob Test"
        let p = ContactsMirror.plan([ada, renamed], entries: entries, ownNumbers: [])
        XCTAssertTrue(p.add.isEmpty)
        XCTAssertEqual(p.update.map(\.id), [2], "only the renamed one is written again")
        XCTAssertEqual(p.remove, ["3"], "a contact deleted on the Android phone loses its copy")
        XCTAssertTrue(ContactsMirror.plan([ada, bob], entries: entries.filter { $0.key != "3" }, ownNumbers: []).isEmpty)
    }

    func testACopyThatNowDuplicatesAnOwnContactIsRemoved() {
        let ada = c(1, "Ada", "+10000000001")
        let entries = ["1": ContactsMirror.Entry(cn: "cn-1", print: ContactsMirror.fingerprint(ada))]
        let p = ContactsMirror.plan([ada], entries: entries, ownNumbers: [ContactsMirror.key("+10000000001")])
        XCTAssertEqual(p.remove, ["1"])
    }
}
