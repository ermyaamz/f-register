import XCTest
import TetherCore
@testable import Tether

/// The conversation keeps its end in view when its last text changes, not only when the count does: a sent text's
/// placeholder replaced by the Android phone's row keeps the count, and the "Sending…" / "Sent" line under it changes.
final class ThreadEndTests: XCTestCase {
    private func sms(_ id: Int64, box: Int) -> Sms {
        Sms(id: id, thread: 1, addr: "+10000000001", body: "hi", date: 1_000, box: box, read: true)
    }

    func testTailKeyChangesWithTheLastTextsIdAndState() {
        let incoming = sms(1, box: 1)
        let sending = [incoming, sms(-5, box: 4)]
        let confirmed = [incoming, sms(7, box: 2)]
        let failed = [incoming, sms(-5, box: 5)]
        XCTAssertNotEqual(ThreadView.tailKey([incoming]), ThreadView.tailKey(sending), "a text added")
        XCTAssertNotEqual(ThreadView.tailKey(sending), ThreadView.tailKey(confirmed), "same count, the placeholder replaced")
        XCTAssertNotEqual(ThreadView.tailKey(sending), ThreadView.tailKey(failed), "same text, now Not Delivered")
        XCTAssertEqual(ThreadView.tailKey(confirmed), ThreadView.tailKey(confirmed))
        XCTAssertEqual(ThreadView.tailKey([]), "0")
    }
}
