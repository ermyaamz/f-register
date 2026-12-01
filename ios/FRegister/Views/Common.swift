import SwiftUI
import UIKit

// Look of the shared pieces follows tether's iOS app (MIT, see THIRD_PARTY_NOTICES.md).

/// Gray contact circle with initials, like Apple's contact avatar.
struct AvatarView: View {
    let name: String?
    var size: CGFloat = 40

    var body: some View {
        ZStack {
            LinearGradient(
                colors: [Color(red: 0.65, green: 0.67, blue: 0.72), Color(red: 0.52, green: 0.54, blue: 0.58)],
                startPoint: .top, endPoint: .bottom
            )
            if let i = initials {
                Text(i)
                    .font(.system(size: size * 0.42, weight: .medium))
                    .foregroundStyle(.white)
                    .minimumScaleFactor(0.5)
                    .lineLimit(1)
            } else {
                Image(systemName: "person.fill")
                    .font(.system(size: size * 0.5))
                    .foregroundStyle(.white)
            }
        }
        .frame(width: size, height: size)
        .clipShape(Circle())
        .accessibilityHidden(true)
    }

    private var initials: String? {
        guard let n = name?.trimmingCharacters(in: .whitespaces), !n.isEmpty, !Phones.looksLikeNumber(n) else { return nil }
        let letters = n.split(separator: " ").prefix(2).compactMap { word in
            word.first(where: { $0.isLetter }).map { String($0).uppercased() }
        }
        return letters.isEmpty ? nil : letters.joined()
    }
}

/// Thin strip at the top of every tab: link state, SIM signal and battery of the Android phone.
struct StatusStrip: View {
    @Environment(Store.self) private var store
    @Environment(Bridge.self) private var bridge

    var body: some View {
        HStack(spacing: 10) {
            Circle().fill(dotColor).frame(width: 8, height: 8)
            Text(stateText).font(.caption.weight(.semibold)).lineLimit(1)
            Spacer(minLength: 4)
            if bridge.isConnected, let s = store.status {
                ForEach(s.sims) { sim in
                    HStack(spacing: 3) {
                        if s.sims.count > 1 { Text(simLabel(sim)).font(.caption2).lineLimit(1) }
                        if sim.signal >= 0 { SignalBars(level: sim.signal) }
                    }
                }
                HStack(spacing: 2) {
                    Image(systemName: s.charging ? "battery.100.bolt" : batteryIcon(s.battery))
                    Text("\(s.battery)%").font(.caption2.monospacedDigit())
                }
                .foregroundStyle(s.battery <= 15 && !s.charging ? Color.red : Color.secondary)
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 6)
        .background(bridge.paired && !bridge.isConnected ? Color.red.opacity(0.12) : Color(.secondarySystemBackground))
    }

    private var dotColor: Color {
        switch bridge.conn {
        case .connected: .green
        case .connecting, .securing, .pairing: .orange
        default: bridge.paired ? .red : .gray
        }
    }

    private var stateText: String {
        switch bridge.conn {
        case .connected: "Connected"
        case .connecting, .securing: "Connecting…"
        case .pairing: "Pairing…"
        case .off: "Bluetooth is off"
        case .unauthorized: "Bluetooth not allowed"
        case .unsupported: "No Bluetooth"
        case .keyChanged: "Pair again"
        default: bridge.paired ? "Out of reach" : "Not paired"
        }
    }

    private func batteryIcon(_ p: Int) -> String {
        switch p {
        case ..<13: "battery.0"
        case ..<38: "battery.25"
        case ..<63: "battery.50"
        case ..<88: "battery.75"
        default: "battery.100"
        }
    }
}

struct SignalBars: View {
    let level: Int

    var body: some View {
        HStack(alignment: .bottom, spacing: 1) {
            ForEach(0..<4, id: \.self) { i in
                RoundedRectangle(cornerRadius: 1)
                    .fill(i < level ? Color.primary : Color.secondary.opacity(0.3))
                    .frame(width: 3, height: CGFloat(4 + i * 2))
            }
        }
        .accessibilityLabel("Signal \(level) of 4")
    }
}

func simLabel(_ s: SimInfo) -> String {
    s.name.isEmpty ? "SIM \(s.slot + 1)" : s.name
}

/// SIM choice for a text or a call: a small capsule, shown only with two or more SIMs. -1 = the phone's default.
struct SimPicker: View {
    @Binding var sim: Int
    let sims: [SimInfo]

    var body: some View {
        if sims.count > 1 {
            Menu {
                Button {
                    sim = -1
                } label: {
                    Label("Default SIM", systemImage: sim == -1 ? "checkmark" : "simcard")
                }
                ForEach(sims) { s in
                    Button {
                        sim = s.id
                    } label: {
                        Label(s.carrier.isEmpty ? simLabel(s) : "\(simLabel(s)) · \(s.carrier)",
                              systemImage: sim == s.id ? "checkmark" : "simcard")
                    }
                }
            } label: {
                HStack(spacing: 4) {
                    Image(systemName: "simcard")
                    Text(label).font(.caption.weight(.medium))
                }
                .padding(.horizontal, 10)
                .padding(.vertical, 6)
                .background(Color(.tertiarySystemFill), in: Capsule())
            }
        }
    }

    private var label: String {
        sims.first(where: { $0.id == sim }).map(simLabel) ?? "SIM"
    }
}

/// Small notice capsule at the bottom of the screen.
struct Toast: View {
    let text: String
    var icon = "info.circle.fill"

    var body: some View {
        Label(text, systemImage: icon)
            .font(.footnote.weight(.semibold))
            .padding(.horizontal, 14)
            .padding(.vertical, 10)
            .background(.thinMaterial, in: Capsule())
    }
}

@MainActor func hideKeyboard() {
    UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
}

/// Conversation list and Recents: 13:20 / Yesterday / 12 Nov
func shortTime(_ ms: Int64) -> String {
    let d = Date(ms: ms)
    let cal = Calendar.current
    if cal.isDateInToday(d) { return d.formatted(date: .omitted, time: .shortened) }
    if cal.isDateInYesterday(d) { return "Yesterday" }
    return d.formatted(.dateTime.day().month(.abbreviated))
}

/// Line above a group of bubbles: "Today 13:20" / "Yesterday 09:05" / "Mon 13:20" / "12 Nov 2026 13:20".
func transcriptTime(_ ms: Int64) -> String {
    let d = Date(ms: ms)
    let cal = Calendar.current
    let time = d.formatted(date: .omitted, time: .shortened)
    if cal.isDateInToday(d) { return "Today " + time }
    if cal.isDateInYesterday(d) { return "Yesterday " + time }
    if let days = cal.dateComponents([.day], from: cal.startOfDay(for: d), to: cal.startOfDay(for: .now)).day, days < 7 {
        return d.formatted(.dateTime.weekday(.abbreviated)) + " " + time
    }
    return d.formatted(.dateTime.day().month(.abbreviated).year()) + " " + time
}

/// A one-time code in a text ("Your code is 482913"), for the Copy Code button under the bubble.
enum OneTimeCode {
    private static let hints = ["code", "otp", "password", "verification", "کد", "رمز", "تایید", "تأیید"]

    static func find(_ body: String) -> String? {
        let text = latinDigits(body)
        let lower = text.lowercased()
        guard hints.contains(where: { lower.contains($0) }) else { return nil }
        guard let r = text.range(of: #"(?<!\d)\d{4,8}(?!\d)"#, options: .regularExpression) else { return nil }
        return String(text[r])
    }

    private static func latinDigits(_ s: String) -> String {
        String(s.map { ch -> Character in
            if let v = ch.unicodeScalars.first?.value {
                if (0x06F0...0x06F9).contains(v) { return Character(UnicodeScalar(v - 0x06F0 + 48)!) }
                if (0x0660...0x0669).contains(v) { return Character(UnicodeScalar(v - 0x0660 + 48)!) }
            }
            return ch
        })
    }
}
