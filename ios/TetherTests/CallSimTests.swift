import XCTest
import TetherCore
@testable import Tether

/// Link › SIM for calls (#81): which SIM a call takes when its screen has none of its own.
@MainActor
final class CallSimTests: XCTestCase {
    var m: AppModel { AppModel.shared }
    private let two = [3, 2]   // subscription ids of SIM 1 and SIM 2

    override func setUp() async throws {
        await MainActor.run { AppModel.shared.resetForTests() }
        UserDefaults.standard.removeObject(forKey: CallSimSetting.key)
        Router.shared.simRequest = nil
    }

    override func tearDown() async throws {
        UserDefaults.standard.removeObject(forKey: CallSimSetting.key)
        await MainActor.run { Router.shared.simRequest = nil }
    }

    func testStoredValuesRoundTripAndUnknownReadsAsPhoneDefault() {
        for s in [CallSimSetting.phoneDefault, .ask, .sim(3)] { XCTAssertEqual(CallSimSetting(stored: s.stored), s) }
        XCTAssertEqual(CallSimSetting(stored: nil), .phoneDefault)   // never set: as before the setting
        XCTAssertEqual(CallSimSetting(stored: "someday"), .phoneDefault)
        XCTAssertEqual(CallSimSetting.saved, .phoneDefault)
    }

    /// The default changes nothing: the conversation's SIM, else the Android phone's default.
    func testPhoneDefaultKeepsTheConversationSimThenThePhones() {
        XCTAssertEqual(CallSim.decide(.phoneDefault, remembered: 2, phoneDefault: 3, sims: two), .dial(2))
        XCTAssertEqual(CallSim.decide(.phoneDefault, remembered: nil, phoneDefault: 3, sims: two), .dial(3))
        XCTAssertEqual(CallSim.decide(.phoneDefault, remembered: nil, phoneDefault: nil, sims: two), .dial(nil))
    }

    /// The setting's SIM wins over a SIM picked for texts in one conversation.
    func testTheSettingsSimWinsOverTheConversations() {
        XCTAssertEqual(CallSim.decide(.sim(3), remembered: 2, phoneDefault: 2, sims: two), .dial(3))
        XCTAssertEqual(CallSim.decide(.sim(2), remembered: nil, phoneDefault: 3, sims: two), .dial(2))
    }

    func testAskEveryTimeAsksWhateverWasRemembered() {
        XCTAssertEqual(CallSim.decide(.ask, remembered: 2, phoneDefault: 3, sims: two), .ask)
        XCTAssertEqual(CallSim.decide(.ask, remembered: nil, phoneDefault: nil, sims: two), .ask)
    }

    /// One SIM: nothing to choose, so neither a SIM nor a question.
    func testOneSimIgnoresTheSetting() {
        XCTAssertEqual(CallSim.decide(.ask, remembered: nil, phoneDefault: 3, sims: [3]), .dial(3))
        XCTAssertEqual(CallSim.decide(.sim(2), remembered: nil, phoneDefault: 3, sims: [3]), .dial(3))
        XCTAssertEqual(CallSim.decide(.ask, remembered: nil, phoneDefault: nil, sims: []), .dial(nil))
    }

    /// A SIM taken out of the Android phone: the phone's default, also for a conversation that remembered it.
    func testAMissingSimFallsBackToThePhonesDefault() {
        XCTAssertEqual(CallSim.decide(.sim(7), remembered: nil, phoneDefault: 3, sims: two), .dial(3))
        XCTAssertEqual(CallSim.decide(.sim(7), remembered: 2, phoneDefault: 3, sims: two), .dial(2))
        XCTAssertEqual(CallSim.decide(.phoneDefault, remembered: 7, phoneDefault: 3, sims: two), .dial(3))
        XCTAssertEqual(CallSimSetting.sim(7).effective(sims: two), .phoneDefault)
        XCTAssertEqual(CallSimSetting.sim(2).effective(sims: two), .sim(2))
    }

    func testTheKeypadStartsOnTheSettingsSim() {
        XCTAssertEqual(CallSim.keypadStart(.sim(2), phoneDefault: 3, sims: two), 2)
        XCTAssertEqual(CallSim.keypadStart(.ask, phoneDefault: 3, sims: two), 3)
        XCTAssertEqual(CallSim.keypadStart(.phoneDefault, phoneDefault: 3, sims: two), 3)
        XCTAssertEqual(CallSim.keypadStart(.sim(7), phoneDefault: 3, sims: two), 3)
    }

    /// The model reads the stored setting and the Android phone's SIMs: with "Ask every time" a call waits for the
    /// SIM question instead of dialing.
    func testAskEveryTimeWaitsForTheQuestion() {
        let sims = [SimInfo(slot: 0, sub: 3, name: "Personal", carrier: "A", signal: 4),
                    SimInfo(slot: 1, sub: 2, name: "Work", carrier: "B", signal: 3)]
        feed(m, wire(MsgType.status, status(sims: sims, defaultSub: 3)))
        UserDefaults.standard.set(CallSimSetting.ask.stored, forKey: CallSimSetting.key)
        XCTAssertEqual(m.keypadSim, 3)
        m.call("+10000000001", rememberedFor: "+10000000001")
        XCTAssertEqual(Router.shared.simRequest?.number, "+10000000001")
        XCTAssertNil(m.callScreen, "dialed before the SIM was chosen")
        XCTAssertEqual(m.simLabel(sims[1]), "SIM 2 · Work")
        UserDefaults.standard.set(CallSimSetting.sim(2).stored, forKey: CallSimSetting.key)
        XCTAssertEqual(m.keypadSim, 2)
    }
}
