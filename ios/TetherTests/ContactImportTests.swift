import Contacts
import XCTest
import TetherCore
@testable import Tether

/// Contacts › Import from iPhone: which contacts go to the Android phone, and how they are sent.
@MainActor
final class ContactImportTests: XCTestCase {
    var m: AppModel { AppModel.shared }

    override func setUp() async throws {
        await MainActor.run { AppModel.shared.resetForTests() }
    }

    private func contact(_ id: String, _ numbers: [String] = [], _ emails: [String] = []) -> ImportContact {
        ImportContact(id: id, name: id, phones: numbers.map { Phone(n: $0) }, emails: emails)
    }

    /// A number the Android phone already has, written another way, is a duplicate; so is a second copy in the import.
    func testDuplicatesAreSkipped() {
        let existing = [Contact(id: 1, name: "A", phones: [Phone(n: "+1 (000) 000-0001")], emails: ["a@example.com"])]
        let new = ContactImport.new([
            contact("known number", ["10000000001"]),
            contact("known e-mail, no number", [], ["A@example.com"]),
            contact("fresh", ["+10000000002"]),
            contact("same number again", ["+10000000002"]),
            contact("nothing to reach"),
            contact("new e-mail only", [], ["b@example.com"]),
        ], existing: existing)
        XCTAssertEqual(new.map(\.id), ["fresh", "new e-mail only"])
    }

    func testLabelsBecomeAndroidKinds() {
        XCTAssertEqual(ContactImport.phone(" +10000000001 ", label: CNLabelPhoneNumberiPhone), Phone(n: "+10000000001", type: "mobile"))
        XCTAssertEqual(ContactImport.phone("+10000000001", label: CNLabelWork).type, "work")
        XCTAssertEqual(ContactImport.phone("+10000000001", label: CNLabelPhoneNumberHomeFax), Phone(n: "+10000000001", type: "other"))
        XCTAssertEqual(ContactImport.phone("+10000000001", label: "Satellite"), Phone(n: "+10000000001", type: "other", label: "Satellite"))
        XCTAssertEqual(ContactImport.phone("+10000000001", label: nil).type, "other")
    }

    func testNameFallsBackToCompanyThenNumber() {
        let company = CNMutableContact()
        company.organizationName = "Test Co"
        XCTAssertEqual(ContactImport.contact(company).name, "Test Co")
        let unnamed = CNMutableContact()
        unnamed.phoneNumbers = [CNLabeledValue(label: CNLabelHome, value: CNPhoneNumber(stringValue: "+10000000003"))]
        XCTAssertEqual(ContactImport.contact(unnamed).name, "+10000000003")
    }

    /// One at a time: only the answer to the request in flight moves the import on.
    func testRunSendsOneAtATime() {
        var run = ContactImportRun([contact("1", ["+10000000001"]), contact("2", ["+10000000002"])])
        XCTAssertEqual(run.takeNext()?.id, "1")
        run.sent(41)
        XCTAssertNil(run.takeNext(), "the first is not answered yet")
        XCTAssertFalse(run.answered(40, ok: true))
        XCTAssertFalse(run.answered(nil, ok: true))
        XCTAssertTrue(run.answered(41, ok: true))
        XCTAssertEqual(run.takeNext()?.id, "2")
        run.sent(42)
        XCTAssertTrue(run.answered(42, ok: false))
        XCTAssertTrue(run.finished)
        XCTAssertEqual(run.imported, 1)
        XCTAssertEqual(run.unsaved, 1)
    }

    /// Stopped (link lost, no answer): the one in flight and the rest count as not saved.
    func testStoppedRunReportsTheRest() {
        var run = ContactImportRun([contact("1", ["+10000000001"]), contact("2", ["+10000000002"])])
        _ = run.takeNext()
        run.sent(7)
        run.stop()
        XCTAssertTrue(run.finished)
        XCTAssertNil(run.takeNext())
        XCTAssertEqual(run.unsaved, 2)
    }

    /// With the link down nothing starts.
    func testImportNeedsTheLink() {
        m.importContacts([contact("1", ["+10000000001"])])
        XCTAssertNil(m.contactImport)
        XCTAssertNotNil(m.lastError)
    }
}
