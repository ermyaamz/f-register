import SwiftUI
import TetherCore

/// Twin: the Iranian carriers by name and colour (Irancell yellow, Hamrah-e Aval blue, Rightel pink), shown wherever a SIM is.
enum Carrier: Equatable {
    case irancell, mci, rightel, other

    /// From the SIM's operator code (Iran: 432-11 Hamrah-e Aval, 432-35 Irancell, 432-20 RighTel).
    init?(mccmnc: String?) {
        guard let m = mccmnc, m.hasPrefix("432"), m.count >= 5 else { return nil }
        switch Int(m.dropFirst(3)) {
        case 11: self = .mci
        case 35, 44, 45, 46: self = .irancell
        case 20, 21: self = .rightel
        default: return nil
        }
    }

    init(_ texts: String...) {
        let t = texts.joined(separator: " ").lowercased()
        if t.contains("irancell") || t.contains("ایرانسل") || t.contains("mtn") { self = .irancell }
        else if t.contains("mci") || t.contains("hamrah") || t.contains("همراه") || t.contains("tci") { self = .mci }
        else if t.contains("rightel") || t.contains("righ tel") || t.contains("رایتل") { self = .rightel }
        else { self = .other }
    }

    var label: String? {
        switch self {
        case .irancell: "Irancell"
        case .mci: "Hamrah Aval"
        case .rightel: "Rightel"
        case .other: nil
        }
    }

    var color: Color {
        switch self {
        case .irancell: Color(red: 1.0, green: 0.80, blue: 0.0)     // theme: ok, Irancell yellow
        case .mci: Color(red: 0.0, green: 0.56, blue: 1.0)          // theme: ok, Hamrah-e Aval blue
        case .rightel: Color(red: 0.93, green: 0.0, blue: 0.55)     // theme: ok, Rightel pink (owner, 2026-12-13)
        case .other: Color(white: 0.6)
        }
    }

    /// Text on a filled carrier-coloured capsule.
    var onColor: Color { self == .irancell ? .black : .white }
}

extension AppModel {
    /// The SIM's own carrier: its operator code first, then the operator's name; the name the owner gave a SIM slot
    /// only when neither says (two Hamrah-e Aval SIMs both read Hamrah Aval, owner 2026-12-13).
    func carrier(_ sim: SimInfo) -> Carrier {
        if let c = Carrier(mccmnc: sim.mccmnc) { return c }
        let byCarrier = Carrier(sim.carrier)
        return byCarrier != .other ? byCarrier : Carrier(sim.name)
    }
    func carrier(sub: Int?) -> Carrier {
        guard let sub, let sim = sims.first(where: { $0.sub == sub }) else { return .other }
        return carrier(sim)
    }

    /// "Irancell", "Hamrah Aval"; else the SIM's own name or carrier; else "SIM 1".
    func simTitle(_ sim: SimInfo) -> String {
        if let l = carrier(sim).label { return l }
        if !sim.name.isEmpty { return sim.name }
        if !sim.carrier.isEmpty { return sim.carrier }
        return String(localized: "SIM \(sim.slot + 1)")
    }

    func simColor(_ sub: Int?) -> Color { carrier(sub: sub).color }

    /// Two SIMs of the same carrier: each also shows its number's last four digits (not "Hamrah Aval 1 / 2",
    /// owner 2026-12-13). With no number known, the slot ("SIM 2"). Nil when the carrier is not repeated.
    func simDigits(_ sim: SimInfo) -> String? {
        let title = simTitle(sim)
        guard sims.filter({ $0.sub != sim.sub && simTitle($0) == title }).count > 0 else { return nil }
        let d = (ownNumber(sim) ?? "").filter(\.isNumber)
        return d.count >= 4 ? String(d.suffix(4)) : String(localized: "SIM \(sim.slot + 1)")
    }

    /// One line: "Hamrah Aval 1234" (digits only when two SIMs share the carrier).
    func simLine(_ sim: SimInfo) -> String {
        [simTitle(sim), simDigits(sim)].compactMap { $0 }.joined(separator: " ")
    }
}

/// A SIM's mark: a small carrier-coloured SIM card.
struct SimMark: View {
    let color: Color
    var size: CGFloat = 12
    var body: some View {
        Image(systemName: "simcard.fill").font(.system(size: size)).foregroundStyle(color)
    }
}
