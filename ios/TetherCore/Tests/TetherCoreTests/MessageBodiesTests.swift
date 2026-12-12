import XCTest
@testable import TetherCore

/// Every message body survives JSON both ways with its fields, so a renamed or mistyped key cannot slip through
/// (the contract fixtures cover the wire spelling; this covers each body's own initializer and coding).
final class MessageBodiesTests: XCTestCase {
    private func roundTrip<T: Codable & Equatable>(_ value: T, file: StaticString = #filePath, line: UInt = #line) {
        do {
            let back = try JSONDecoder().decode(T.self, from: JSONEncoder().encode(value))
            XCTAssertEqual(back, value, "\(T.self)", file: file, line: line)
        } catch {
            XCTFail("\(T.self): \(error)", file: file, line: line)
        }
    }

    func testRecordsAndSync() {
        let phone = Phone(n: "+10000000001", type: "work", label: "Desk")
        roundTrip(phone)
        roundTrip(Contact(id: 3, name: "Test", phones: [phone], emails: ["a@example.invalid"], photo: nil, starred: true))
        roundTrip(CallEntry(id: 9, num: "+10000000002", name: "Test", date: 1_000, dur: 61, type: 2, sub: 1))
        roundTrip(PingBody(ts: 42))
        roundTrip(ClientHello(kind: "iphone", name: "Test iPhone"))
        roundTrip(SyncBody(sms: 5, calls: 6, contacts: "v1", codecs: ["opus"], client: ClientHello(kind: "android", name: "Test")))
        roundTrip(SyncIds(sms: [[1, 3]], calls: [[2, 2]], more: true))
        let sms = Sms(id: 1, thread: 2, addr: "+10000000003", body: "hi", date: 1, box: 1, read: false)
        XCTAssertTrue(sms.incoming)
        roundTrip(SmsBatch(items: [sms], more: false))
        roundTrip(SmsRead(thread: 2, upTo: 1))
        roundTrip(SmsSend(to: "+10000000003", body: "hi", sub: 2))
        roundTrip(SmsResult(ok: false, state: "failed", err: "no service"))
        roundTrip(ContactsBatch(items: [], more: true, version: "v2", full: true))
        roundTrip(ContactAdd(name: "Test", phones: [phone], emails: []))
        roundTrip(ContactUpdate(id: 3, name: "Test 2", phones: [phone], emails: ["b@example.invalid"]))
        roundTrip(ContactResult(ok: true, id: 3, err: nil))
        roundTrip(ContactStar(id: 3, on: true))
        roundTrip(CallsBatch(items: [], more: false))
        roundTrip(SmsDeleted(ok: true, ids: [1, 2], thread: 2, err: nil))
        roundTrip(CallsDelete(ids: [9], all: false))
        roundTrip(CallsDeleted(ok: true, ids: [9], all: false, err: nil))
        roundTrip(ListsSet(what: "block", num: "+10000000004", thread: nil, on: true))
    }

    func testCallsAudioAndTools() {
        roundTrip(CallRef(cid: "c1"))
        roundTrip(CallHold(cid: "c1", on: true))
        roundTrip(CallMute(on: false))
        roundTrip(CallDtmf(cid: "c1", d: "5"))
        roundTrip(CallDial(num: "+10000000005", sub: nil))
        roundTrip(OkResult(ok: false, err: "busy"))
        roundTrip(AudioStart(codec: "opus", rate: 16000, ms: 20, up: true, bitrate: 32000))
        roundTrip(AudioUplink(on: false))
        roundTrip(AudioStats(summary: "down 1 frames"))
        roundTrip(AudioSet(micMute: true))
        roundTrip(AudioSet(mic: "auto"))
        roundTrip(SelftestResult(methods: [SelftestMethod(name: "inject:intercept", ok: true, note: "rms 10")], chosen: "intercept"))
        roundTrip(NetSet(what: "data", on: true, sub: 2, slot: 1, mode: "lte"))
        roundTrip(UssdResult(ok: true, text: "Balance", err: nil, session: true))
        roundTrip(UssdReply(text: "1"))
        roundTrip(SmsSchedule(id: "s1", to: "+10000000006", body: "later", at: 5_000, sub: 1))
        roundTrip(SmsUnschedule(id: "s1"))
        roundTrip(SmsScheduled(items: [SmsScheduled.Item(id: "s1", to: "+10000000006", body: "later", at: 5_000, sub: 1, err: nil)], err: nil))
        roundTrip(PhoneFinding(on: true, err: nil))
        roundTrip(RingerResult(ok: true, mode: "vibrate", err: nil))
        roundTrip(StatusBody.PhoneTools(ussd: true, find: true, ringer: false, schedule: true))
        roundTrip(MessageHeader(t: MsgType.ping, id: 4, re: 3))
    }
}
