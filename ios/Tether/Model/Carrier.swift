import SwiftUI
import TetherCore

/// F register: the Iranian carriers by name and colour (Irancell yellow, Hamrah-e Aval blue), shown wherever a SIM is.
enum Carrier: Equatable {
    case irancell, mci, rightel, other

    init(_ texts: String...) {
        let t = texts.joined(separator: " ").lowercased()
        if t.contains("irancell") || t.contains("ایرانسل") || t.contains("mtn") { self = .irancell }
        else if t.contains("mci") || t.contains("hamrah") || t.contains("همراه") || t.contains("tci") { self = .mci }
        else if t.contains("rightel") || t.contains("رایتل") { self = .rightel }
        else { self = .other }
    }

    var label: String? {
        switch self {
        case .irancell: "Irancell"
        case .mci: "Hamrah Aval"
        case .rightel: "RighTel"
        case .other: nil
        }
    }

    var color: Color {
        switch self {
        case .irancell: Color(red: 1.0, green: 0.80, blue: 0.0)     // theme: ok, Irancell yellow
        case .mci: Color(red: 0.0, green: 0.56, blue: 1.0)          // theme: ok, Hamrah-e Aval blue
        case .rightel: Color(red: 0.62, green: 0.28, blue: 0.95)    // theme: ok, RighTel purple
        case .other: Color(white: 0.6)
        }
    }

    /// Text on a filled carrier-coloured capsule.
    var onColor: Color { self == .irancell ? .black : .white }
}

extension AppModel {
    func carrier(_ sim: SimInfo) -> Carrier { Carrier(sim.carrier, sim.name) }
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
}

/// A SIM's mark: a small carrier-coloured SIM card.
struct SimMark: View {
    let color: Color
    var size: CGFloat = 12
    var body: some View {
        Image(systemName: "simcard.fill").font(.system(size: size)).foregroundStyle(color)
    }
}
