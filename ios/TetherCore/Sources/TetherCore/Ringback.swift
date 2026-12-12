import Foundation

/// When a client plays its own ringback for an outgoing call.
///
/// A real phone is silent after the tap until the network says the far end rings (ALERTING), then plays ringback until
/// the far end is heard or answers. Telecom only says "dialing" for that whole time, so the Android phone adds
/// `alerting` to the outgoing call's `call.state` (protocol §5): `false` while the network has not reported ringing yet,
/// `true` once it has. Phones that cannot tell (older Tether builds, no precise call state, the helper not running)
/// leave it out; then the ringback starts ``fallbackSeconds`` after the dial, as a stand-in.
///
/// One gate per client: it follows one outgoing call at a time and is idempotent for that call. Once the far end was
/// heard, or the call was active, held or ended, later `dialing` updates of the same call (the phone re-sends
/// `call.state` whenever anything about a call changes) never switch it back on; a new call starts afresh. Times are
/// seconds on any monotonic clock.
public struct RingbackGate: Equatable, Sendable {
    /// Without any `alerting` from the Android phone, the ringback starts this long after the dial. Networks take about
    /// 2–5 s from the dial to ALERTING, so 3 s is close to where a real phone starts; a phone that does report sends
    /// `alerting: false` within a fraction of a second (its first precise state, DIALING), well inside it.
    public static let fallbackSeconds = 3.0

    /// The Android phone's id of the call followed; nil while a dial placed here has not been reported yet.
    public private(set) var cid: String?
    /// When the dial began (placed here, or first seen); nil: no outgoing call is followed.
    public private(set) var since: Double?
    /// The latest `alerting` of the call; nil: the Android phone has not said (yet). Once true it stays true.
    public private(set) var alerting: Bool?
    /// The far end was heard, or the call was active, held or ended: silent for the rest of this call.
    public private(set) var done = false
    private var pending = false

    public init() {}

    /// The user placed a call on this client; the Android phone has not reported it yet.
    public mutating func dialed(now: Double) {
        self = RingbackGate()
        since = now
        pending = true
    }

    /// Every `call.state` of a call this client shows. A dial placed here takes the first outgoing call reported (as the
    /// call controller binds it); otherwise only an outgoing call that is dialing or connecting starts to be followed.
    /// Updates of other calls are ignored.
    public mutating func update(cid: String, state: String, outgoing: Bool, alerting: Bool?, now: Double) {
        let dialing = outgoing && (state == "dialing" || state == "connecting")
        if cid != self.cid {
            if pending && outgoing {
                pending = false
                self.cid = cid
            } else if dialing {
                self = RingbackGate()
                self.cid = cid
                since = now
            } else {
                return
            }
        }
        guard dialing else { done = true; return }
        guard let alerting, !done else { return }
        if self.alerting == true { return }
        // A phone whose first report came after the fallback had already started: keep the tone (no stop and restart).
        if !alerting, self.alerting == nil, let since, now - since >= Self.fallbackSeconds { return }
        self.alerting = alerting
    }

    /// The far end's audio is audible (network ringback, an announcement, the answer): the local tone stops for good.
    public mutating func farEndHeard() {
        if since != nil { done = true }
    }

    /// The call ended or was hung up here, or the call audio stopped: nothing is followed any more.
    public mutating func stop() { self = RingbackGate() }

    /// A dial is followed and may still ring back (now or after the fallback): the far end's audio is watched.
    public var armed: Bool { since != nil && !done }

    /// Whether the local ringback sounds at `now`.
    public func plays(now: Double) -> Bool {
        guard armed, let since else { return false }
        if let alerting { return alerting }
        return now - since >= Self.fallbackSeconds
    }
}
