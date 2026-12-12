import XCTest
import TetherCore
@testable import Tether

/// Link › SIM for texts and the conversation's own SIM: which SIM a text takes.
final class TextSimTests: XCTestCase {
    private let two = [3, 2]

    func testTheSettingStoresDefaultOrASim() {
        XCTAssertNil(TextSim.setting(stored: nil), "never set: the phone's default, as before the setting")
        XCTAssertNil(TextSim.setting(stored: TextSim.phoneDefault))
        XCTAssertNil(TextSim.setting(stored: "someday"))
        XCTAssertEqual(TextSim.setting(stored: "2"), 2)
    }

    /// The conversation's SIM wins over the setting, which wins over the phone's default.
    func testOrderOfChoice() {
        XCTAssertEqual(TextSim.resolve(conversation: 2, setting: 3, phoneDefault: 3, sims: two), 2)
        XCTAssertEqual(TextSim.resolve(conversation: nil, setting: 2, phoneDefault: 3, sims: two), 2)
        XCTAssertEqual(TextSim.resolve(conversation: nil, setting: nil, phoneDefault: 3, sims: two), 3)
        XCTAssertNil(TextSim.resolve(conversation: nil, setting: nil, phoneDefault: nil, sims: two))
    }

    /// A SIM that is not in the Android phone is skipped; with no SIM list yet a choice stands.
    func testASimThatIsGoneFallsThrough() {
        XCTAssertEqual(TextSim.resolve(conversation: 7, setting: 2, phoneDefault: 3, sims: two), 2)
        XCTAssertEqual(TextSim.resolve(conversation: 7, setting: 9, phoneDefault: 3, sims: two), 3)
        XCTAssertEqual(TextSim.resolve(conversation: 7, setting: nil, phoneDefault: nil, sims: []), 7)
        XCTAssertEqual(TextSim.resolve(conversation: -1, setting: nil, phoneDefault: 3, sims: two), 3, "a negative id names no SIM")
    }

    func testLastIncomingIsTheNewestTextFromTheOtherSide() {
        let texts = [sms(1, thread: 1, date: 1000, sub: 3),
                     sms(2, thread: 1, date: 3000, sub: 2),
                     sms(3, thread: 1, incoming: false, date: 4000, sub: 3),   // our own text says nothing
                     sms(4, thread: 2, addr: "+10000000002", date: 5000, sub: 3)]
        XCTAssertEqual(TextSim.lastIncoming(texts, address: "(000) 000-0001"), 2, "any notation of the number, the newest text")
        XCTAssertEqual(TextSim.lastIncoming(texts, address: "+10000000002"), 3)
        XCTAssertNil(TextSim.lastIncoming(texts, address: "+10000000009"))
        XCTAssertNil(TextSim.lastIncoming(texts, address: ""))
        XCTAssertNil(TextSim.lastIncoming([sms(5, thread: 1, sub: nil), sms(6, thread: 1, sub: -1)], address: "+10000000001"))
    }
}

/// Through the app: the SIM a text from the other side came in on becomes the conversation's SIM.
@MainActor
final class TextSimModelTests: XCTestCase {
    var m: AppModel { AppModel.shared }
    private let sims = [SimInfo(slot: 0, sub: 3, name: "A", carrier: "C"), SimInfo(slot: 1, sub: 2, name: "B", carrier: "D")]

    override func setUp() async throws {
        await MainActor.run {
            AppModel.shared.resetForTests()
            UserDefaults.standard.removeObject(forKey: TextSim.key)
        }
        feed(m, wire(MsgType.status, status(sims: sims, defaultSub: 3)))
    }

    override func tearDown() async throws {
        await MainActor.run { UserDefaults.standard.removeObject(forKey: TextSim.key) }
    }

    private func live(_ s: Sms) { feed(m, wire(MsgType.smsNew, SmsNewW(item: s))) }

    func testNoHistoryAndNoSettingTakesThePhonesDefault() {
        XCTAssertEqual(m.preferredSim(for: "+10000000005"), 3)
    }

    /// A new message to a number without history starts on the setting's SIM.
    func testTheSettingDecidesForANewMessage() {
        UserDefaults.standard.set("2", forKey: TextSim.key)
        XCTAssertEqual(m.preferredSim(for: "+10000000005"), 2)
        UserDefaults.standard.set("9", forKey: TextSim.key)   // a SIM that is not in the phone
        XCTAssertEqual(m.preferredSim(for: "+10000000005"), 3)
    }

    /// The contact wrote to SIM 3: the reply goes out on SIM 3, whatever the setting says.
    func testAReplyGoesOutOnTheSimTheTextCameIn() {
        UserDefaults.standard.set("2", forKey: TextSim.key)
        live(sms(1, thread: 1, date: ms(minutesAgo: 1), sub: 3))
        XCTAssertEqual(m.preferredSim(for: "+10000000001"), 3)
        XCTAssertEqual(m.preferredSim(for: "+10000000005"), 2, "another number keeps following the setting")
    }

    /// A newer text on the other SIM moves the conversation, also over a SIM chosen in it.
    func testTheNewestTextWins() {
        live(sms(1, thread: 1, date: ms(minutesAgo: 5), sub: 2))
        m.setPreferredSim(3, for: "+10000000001")
        XCTAssertEqual(m.preferredSim(for: "+10000000001"), 3, "chosen in the conversation")
        live(sms(2, thread: 1, date: ms(minutesAgo: 1), sub: 2))
        XCTAssertEqual(m.preferredSim(for: "+10000000001"), 2, "the contact wrote again on SIM 2")
        live(sms(3, thread: 1, incoming: false, date: ms(minutesAgo: 0), sub: 3))
        XCTAssertEqual(m.preferredSim(for: "+10000000001"), 2, "our own text does not change it")
    }

    /// Texts of a first sync are history: a conversation takes its SIM from its newest incoming text, and a SIM
    /// chosen in a conversation is not overwritten by it.
    func testAFirstSyncDoesNotOverwriteAChoice() {
        m.setPreferredSim(3, for: "+10000000002")
        feed(m, wire(MsgType.smsBatch, SmsBatchW(items: [sms(1, thread: 1, date: 1000, sub: 3), sms(2, thread: 1, date: 2000, sub: 2),
                                                       sms(3, thread: 2, addr: "+10000000002", date: 3000, sub: 2)], more: false)))
        XCTAssertEqual(m.preferredSim(for: "+10000000001"), 2, "newest incoming text of the conversation")
        XCTAssertEqual(m.preferredSim(for: "+10000000002"), 3, "the choice made in the conversation stands")
    }

    /// Texts that arrived while the link was down count as live ones, oldest first, so the newest one decides.
    func testTextsMissedWhileAwayFollowTheirSim() {
        feed(m, wire(MsgType.smsBatch, SmsBatchW(items: [sms(1, thread: 1, date: ms(minutesAgo: 60), sub: 3)], more: false)))
        m.setPreferredSim(3, for: "+10000000001")
        linkUp(m)   // the sync that follows has history to build on: an incremental one
        feed(m, wire(MsgType.smsBatch, SmsBatchW(items: [sms(3, thread: 1, date: ms(minutesAgo: 2), sub: 2),
                                                       sms(2, thread: 1, date: ms(minutesAgo: 9), sub: 3)], more: false)))
        XCTAssertEqual(m.preferredSim(for: "+10000000001"), 2)
    }

    /// Texts move a conversation's texts, never its calls: with SIM for calls on Phone's default a call takes only a
    /// SIM picked in the conversation, as in 1.3.5 (#81).
    func testATextDoesNotMoveCalls() {
        UserDefaults.standard.removeObject(forKey: CallSimSetting.key)
        live(sms(1, thread: 1, date: ms(minutesAgo: 5), sub: 2))
        XCTAssertEqual(m.preferredSim(for: "+10000000001"), 2, "the reply goes out on SIM 2")
        XCTAssertEqual(m.callSim(rememberedFor: "+10000000001"), .dial(3), "nothing picked: the phone's default for calls")
        m.setPreferredSim(2, for: "+10000000001")
        live(sms(2, thread: 1, date: ms(minutesAgo: 1), sub: 3))
        XCTAssertEqual(m.preferredSim(for: "+10000000001"), 3, "texts follow the newest text")
        XCTAssertEqual(m.callSim(rememberedFor: "+10000000001"), .dial(2), "calls keep the SIM picked in the conversation")
    }

    /// A file from 1.3.5 or older: a SIM picked in a conversation (threadSim, no textSim) still holds for its texts.
    func testASimPickedBeforeTheUpdateStands() {
        var s = Snapshot()
        s.sms = [sms(1, thread: 1, date: 1000, sub: 3)]
        s.threadSim = [PhoneNumber.matchKey("+10000000001"): 2]
        m.resetForTests(s)
        feed(m, wire(MsgType.status, status(sims: sims, defaultSub: 3)))
        XCTAssertNil(m.data.textSim)
        XCTAssertEqual(m.preferredSim(for: "+10000000001"), 2)
    }

    func testAnUnnamedSimChangesNothing() {
        m.setPreferredSim(3, for: "+10000000001")
        live(sms(1, thread: 1, date: ms(minutesAgo: 1), sub: nil))
        XCTAssertEqual(m.preferredSim(for: "+10000000001"), 3)
    }
}
