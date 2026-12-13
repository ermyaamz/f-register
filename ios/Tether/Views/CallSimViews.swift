import Perception
import SwiftUI
import TetherCore

/// Link › Calls › SIM for calls (#81): only with two SIMs in the Android phone. Stored on this iPhone.
struct CallSimSection: View {
    @Environment(\.appModel) private var model
    @AppStorage(CallSimSetting.key) private var stored = CallSimSetting.phoneDefault.stored
    let sims: [SimInfo]

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        if sims.count > 1 {
            Section {
                // A SIM no longer in the Android phone shows (and dials) as the phone's default; it stays stored.
                Picker(selection: Binding(get: { CallSimSetting(stored: stored).effective(sims: sims.map(\.sub)).stored },
                                          set: { stored = $0 })) {
                    Text("Phone's default").tag(CallSimSetting.phoneDefault.stored)
                    ForEach(sims) { sim in Text(model.simLabel(sim)).tag(CallSimSetting.sim(sim.sub).stored) }
                    Text("Ask every time").tag(CallSimSetting.ask.stored)
                } label: {
                    Label("SIM for calls", systemImage: "simcard.2")
                }
                .accessibilityIdentifier("link.callSim")
                .id("callsim")   // -TetherDemoCallSim scrolls here (screenshots)
            } header: {
                Text("Calls")
            }
        }
    }
}

/// "Ask every time": which SIM, before the call starts (RootView). Lists the SIMs by name.
struct CallSimQuestion: ViewModifier {
    @Environment(\.appModel) private var model
    @Environment(\.router) private var router

    func body(content: Content) -> some View {
        WithPerceptionTracking {
            let req = router.simRequest
            // Twin: a bottom sheet that slides up like iOS, one big carrier-coloured button per SIM.
            content.sheet(isPresented: Binding(get: { req != nil }, set: { if !$0 { router.simRequest = nil } })) {
                if let r = req {
                    CallSimSheet(number: r.number) { sub in
                        router.simRequest = nil
                        model.dial(r.number, sub: sub)
                    }
                    .environment(\.appModel, AppModel.shared)
                    .presentationDetents([.height(330)])
                    .presentationDragIndicator(.visible)
                }
            }
        }
    }
}

/// "Call Parsa": the contact, then each SIM as a large button in its carrier's colour.
struct CallSimSheet: View {
    @Environment(\.appModel) private var model
    @Environment(\.dismiss) private var dismiss
    let number: String
    let pick: (Int) -> Void

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        let name = model.name(for: number)
        VStack(spacing: 14) {
            HStack(spacing: 12) {
                Avatar(name: name ?? "", photo: model.photo(for: number), size: 48)
                VStack(alignment: .leading, spacing: 2) {
                    Text(verbatim: name ?? model.formatted(number)).font(.system(size: 19, weight: .semibold)).lineLimit(1)
                    Text("Choose the SIM for this call.").font(.subheadline).foregroundStyle(.secondary)
                }
                Spacer()
            }
            .padding(.top, 22)
            ForEach(model.sims) { sim in
                let c = model.carrier(sim)
                Button { pick(sim.sub) } label: {
                    HStack(spacing: 12) {
                        Image(systemName: "simcard.fill").font(.system(size: 20, weight: .semibold))
                        VStack(alignment: .leading, spacing: 0) {
                            Text(verbatim: model.simTitle(sim)).font(.system(size: 18, weight: .semibold))
                            if let d = model.simDigits(sim) { Text(verbatim: d).font(.system(size: 13, weight: .medium).monospacedDigit()).opacity(0.8) }
                        }
                        Spacer()
                        Image(systemName: "phone.fill").font(.system(size: 18))
                    }
                    .foregroundStyle(c.onColor)
                    .padding(.horizontal, 20).frame(height: 58)
                    .background(c.color, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
                }
                .buttonStyle(PressScale())
                .accessibilityIdentifier("callSim.\(sim.slot)")
            }
            Button("Cancel") { dismiss() }.font(.system(size: 17, weight: .medium)).foregroundStyle(.secondary).padding(.top, 2)
        }
        .padding(.horizontal, 20)
        .frame(maxHeight: .infinity, alignment: .top)
    }
}

/// A button that shrinks a little while pressed (iOS-style feedback).
struct PressScale: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed ? 0.96 : 1)
            .opacity(configuration.isPressed ? 0.85 : 1)
            .animation(.spring(response: 0.25, dampingFraction: 0.7), value: configuration.isPressed)
    }
}
