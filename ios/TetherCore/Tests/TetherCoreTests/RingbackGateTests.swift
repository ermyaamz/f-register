import XCTest
@testable import TetherCore

/// The ringback rule (protocol §5 `Call.alerting`). The Android client runs the same cases (RingbackGateTest.kt).
final class RingbackGateTests: XCTestCase {
    private func dialed(at t: Double = 0) -> RingbackGate { var g = RingbackGate(); g.dialed(now: t); return g }

    func testSilentUntilThePhoneSaysTheFarEndRings() {
        var g = dialed()
        XCTAssertFalse(g.plays(now: 0.1), "nothing before the phone reports the call")
        g.update(cid: "c1", state: "connecting", outgoing: true, alerting: nil, now: 0.4)
        g.update(cid: "c1", state: "dialing", outgoing: true, alerting: false, now: 0.5)
        XCTAssertTrue(g.armed)
        XCTAssertFalse(g.plays(now: 0.5))
        XCTAssertFalse(g.plays(now: 8), "the phone reports the progress: no fallback, silent as a real phone")
        g.update(cid: "c1", state: "dialing", outgoing: true, alerting: true, now: 8.8)
        XCTAssertTrue(g.plays(now: 8.8), "ALERTING: ringback")
        g.update(cid: "c1", state: "active", outgoing: true, alerting: nil, now: 17.6)
        XCTAssertFalse(g.plays(now: 17.6))
        XCTAssertFalse(g.armed)
    }

    func testAPhoneThatNeverSaysFallsBackAfterThreeSeconds() {
        XCTAssertEqual(RingbackGate.fallbackSeconds, 3)
        var g = dialed(at: 100)
        g.update(cid: "c1", state: "connecting", outgoing: true, alerting: nil, now: 100.4)
        g.update(cid: "c1", state: "dialing", outgoing: true, alerting: nil, now: 100.8)
        XCTAssertFalse(g.plays(now: 102.9))
        XCTAssertTrue(g.plays(now: 103), "counted from the dial")
        XCTAssertTrue(g.plays(now: 109))
    }

    func testACallDialedOnThePhoneCountsFromItsFirstState() {
        var g = RingbackGate()
        XCTAssertFalse(g.plays(now: 50))
        g.update(cid: "c7", state: "dialing", outgoing: true, alerting: nil, now: 10)
        XCTAssertFalse(g.plays(now: 12.9))
        XCTAssertTrue(g.plays(now: 13))
    }

    func testAlertingAlreadyTrueAtAReconnectPlaysAtOnce() {
        var g = RingbackGate()
        g.update(cid: "c2", state: "dialing", outgoing: true, alerting: true, now: 5)
        XCTAssertTrue(g.plays(now: 5))
    }

    func testAlertingStaysOnceTheFarEndRang() {
        var g = dialed()
        g.update(cid: "c1", state: "dialing", outgoing: true, alerting: true, now: 2)
        g.update(cid: "c1", state: "dialing", outgoing: true, alerting: false, now: 3)
        g.update(cid: "c1", state: "dialing", outgoing: true, alerting: nil, now: 4)
        XCTAssertTrue(g.plays(now: 4))
    }

    func testALateFirstReportDoesNotStopAFallbackThatAlreadyPlays() {
        var g = dialed()
        g.update(cid: "c1", state: "dialing", outgoing: true, alerting: nil, now: 0.5)
        XCTAssertTrue(g.plays(now: 3.5))
        g.update(cid: "c1", state: "dialing", outgoing: true, alerting: false, now: 3.5)
        XCTAssertTrue(g.plays(now: 3.6), "no stop and restart")
        // An early first report does silence it.
        var h = dialed()
        h.update(cid: "c1", state: "dialing", outgoing: true, alerting: false, now: 2.9)
        XCTAssertFalse(h.plays(now: 3.5))
    }

    func testRepeatedDialingAfterTheFarEndWasHeardStaysSilent() {
        // #64: a repeated "dialing" after the far end became audible switched the local ringback on over its audio.
        var g = dialed()
        g.update(cid: "c1", state: "dialing", outgoing: true, alerting: true, now: 1)
        XCTAssertTrue(g.plays(now: 1))
        g.farEndHeard()
        XCTAssertFalse(g.plays(now: 1.1))
        XCTAssertFalse(g.armed, "the far end is no longer watched")
        g.update(cid: "c1", state: "dialing", outgoing: true, alerting: true, now: 2)
        g.update(cid: "c1", state: "connecting", outgoing: true, alerting: nil, now: 3)
        XCTAssertFalse(g.plays(now: 9))
        // Without alerting info (fallback) likewise.
        var f = dialed()
        f.update(cid: "c1", state: "dialing", outgoing: true, alerting: nil, now: 0.5)
        f.farEndHeard()
        f.update(cid: "c1", state: "dialing", outgoing: true, alerting: nil, now: 4)
        XCTAssertFalse(f.plays(now: 9))
    }

    func testRepeatedDialingAfterActiveStaysSilent() {
        var g = dialed()
        g.update(cid: "c1", state: "dialing", outgoing: true, alerting: true, now: 1)
        g.update(cid: "c1", state: "active", outgoing: true, alerting: nil, now: 2)
        g.update(cid: "c1", state: "dialing", outgoing: true, alerting: true, now: 2.1)
        XCTAssertFalse(g.plays(now: 2.2))
    }

    func testTheFarEndHeardBeforeThePhoneReportsTheCallStaysSilent() {
        var g = dialed()
        g.farEndHeard()
        g.update(cid: "c1", state: "dialing", outgoing: true, alerting: true, now: 1)
        XCTAssertFalse(g.plays(now: 5))
    }

    func testANewCallStartsAfresh() {
        var g = dialed()
        g.update(cid: "c1", state: "dialing", outgoing: true, alerting: true, now: 1)
        g.farEndHeard()
        g.update(cid: "c1", state: "ended", outgoing: true, alerting: nil, now: 2)
        g.update(cid: "c2", state: "dialing", outgoing: true, alerting: false, now: 10)
        XCTAssertTrue(g.armed)
        XCTAssertFalse(g.plays(now: 10))
        g.update(cid: "c2", state: "dialing", outgoing: true, alerting: true, now: 12)
        XCTAssertTrue(g.plays(now: 12))
        // A new dial placed here, too.
        g.dialed(now: 20)
        XCTAssertNil(g.cid)
        XCTAssertNil(g.alerting)
        XCTAssertFalse(g.plays(now: 22.9))
        XCTAssertTrue(g.plays(now: 23))
    }

    func testOtherCallsAreIgnored() {
        var g = dialed()
        g.update(cid: "c1", state: "dialing", outgoing: true, alerting: true, now: 1)
        g.update(cid: "in", state: "ringing", outgoing: false, alerting: nil, now: 2)        // call waiting
        g.update(cid: "old", state: "active", outgoing: true, alerting: nil, now: 2.5)       // another call goes on
        g.update(cid: "old", state: "ended", outgoing: true, alerting: nil, now: 2.6)
        XCTAssertEqual(g.cid, "c1")
        XCTAssertTrue(g.plays(now: 3))
        var idle = RingbackGate()
        idle.update(cid: "in", state: "ringing", outgoing: false, alerting: nil, now: 1)
        idle.update(cid: "in", state: "active", outgoing: false, alerting: nil, now: 2)
        XCTAssertFalse(idle.armed)
        XCTAssertFalse(idle.plays(now: 9))
    }

    func testTheDialPlacedHereTakesTheFirstOutgoingCallReported() {
        // Reported for the first time already active (its earlier states were missed): no ringback for it.
        var g = dialed()
        g.update(cid: "c1", state: "active", outgoing: true, alerting: nil, now: 4)
        XCTAssertEqual(g.cid, "c1")
        XCTAssertFalse(g.plays(now: 5))
        // An incoming call does not take it.
        var h = dialed()
        h.update(cid: "in", state: "ringing", outgoing: false, alerting: nil, now: 1)
        XCTAssertNil(h.cid)
        XCTAssertTrue(h.armed)
    }

    func testStopForgetsTheCall() {
        var g = dialed()
        g.update(cid: "c1", state: "dialing", outgoing: true, alerting: true, now: 1)
        g.stop()
        XCTAssertEqual(g, RingbackGate())
        XCTAssertFalse(g.plays(now: 2))
        XCTAssertFalse(g.armed)
    }

    func testHoldAndEndSilence() {
        for state in ["holding", "ended"] {
            var g = dialed()
            g.update(cid: "c1", state: "dialing", outgoing: true, alerting: true, now: 1)
            g.update(cid: "c1", state: state, outgoing: true, alerting: nil, now: 2)
            XCTAssertFalse(g.plays(now: 2), state)
        }
    }
}
