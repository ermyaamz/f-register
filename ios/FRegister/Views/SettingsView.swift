import SwiftUI
import UIKit

struct SettingsView: View {
    @Environment(Store.self) private var store
    @Environment(Bridge.self) private var bridge
    @Environment(\.openURL) private var openURL
    @State private var confirmForget = false

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    HStack(spacing: 14) {
                        Image(systemName: "antenna.radiowaves.left.and.right")
                            .font(.system(size: 20, weight: .semibold))
                            .foregroundStyle(.white)
                            .frame(width: 44, height: 44)
                            .background(bridge.isConnected ? Color.green : Color.gray, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                        VStack(alignment: .leading, spacing: 2) {
                            Text(bridge.paired ? bridge.peerName : "No Phone Paired")
                                .font(.headline)
                            Text(bridge.statusLine)
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .padding(.vertical, 4)
                }

                if bridge.paired, let s = store.status {
                    Section("Android Phone") {
                        if !s.model.isEmpty { LabeledContent("Model", value: s.model) }
                        if s.battery >= 0 { LabeledContent("Battery", value: "\(s.battery)%") }
                        ForEach(s.sims) { sim in
                            LabeledContent("SIM \(sim.slot + 1)", value: simText(sim))
                        }
                    }
                }

                Section {
                    Button("Reconnect") { bridge.reconnectNow() }
                    Button("Pair Again") { bridge.pairAgain() }
                } footer: {
                    Text("To pair, open F register on your Android phone and tap Pair iPhone, then check that both phones show the same code.")
                }

                Section {
                    Button("Notification Settings") {
                        if let url = URL(string: UIApplication.openNotificationSettingsURLString) { openURL(url) }
                    }
                }

                Section("Security") {
                    LabeledContent("This iPhone") {
                        Text(bridge.fingerprint).monospaced()
                    }
                    LabeledContent("Android Phone") {
                        Text(bridge.androidFingerprint).monospaced()
                    }
                }

                Section {
                    NavigationLink("Log") { LogView() }
                    LabeledContent("Version", value: version)
                }

                if bridge.paired {
                    Section {
                        Button("Forget This Phone", role: .destructive) { confirmForget = true }
                    }
                }
            }
            .navigationTitle("Link")
            .confirmationDialog("Forget \(bridge.peerName)?", isPresented: $confirmForget, titleVisibility: .visible) {
                Button("Forget This Phone", role: .destructive) { bridge.forget() }
            } message: {
                Text("Messages saved on this iPhone will be removed and you'll need to pair again.")
            }
        }
    }

    private func simText(_ s: SimInfo) -> String {
        let parts = [s.name, s.carrier].filter { !$0.isEmpty }
        var seen = Set<String>()
        return parts.filter { seen.insert($0).inserted }.joined(separator: " · ")
    }

    private var version: String {
        let v = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "?"
        let b = Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "?"
        return "\(v) (\(b))"
    }
}

struct LogView: View {
    @Environment(LogBook.self) private var log

    var body: some View {
        ScrollView {
            Text(log.lines.isEmpty ? "Nothing yet." : log.text)
                .font(.caption.monospaced())
                .textSelection(.enabled)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding()
        }
        .defaultScrollAnchor(.bottom)
        .navigationTitle("Log")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button("Copy") { UIPasteboard.general.string = log.text }
            }
            ToolbarItem(placement: .topBarTrailing) {
                ShareLink(item: log.text)
            }
        }
    }
}

struct PairingSheet: View {
    @Environment(Bridge.self) private var bridge

    var body: some View {
        VStack(spacing: 18) {
            Image(systemName: "checkmark.shield.fill")
                .font(.system(size: 44))
                .foregroundStyle(Color.green)
                .padding(.top, 8)
            Text("Pair with \(bridge.peerName)")
                .font(.title2.weight(.bold))
                .multilineTextAlignment(.center)
            Text("Make sure this code matches the one on your Android phone.")
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
            Text(code)
                .font(.system(size: 46, weight: .semibold, design: .rounded).monospacedDigit())
                .tracking(2)
                .accessibilityLabel(code.map { String($0) }.joined(separator: " "))
            Spacer(minLength: 0)
            if bridge.pairWaiting {
                HStack(spacing: 8) {
                    ProgressView()
                    Text("Waiting for Android…")
                        .foregroundStyle(.secondary)
                }
                .frame(height: 104)
            } else {
                VStack(spacing: 10) {
                    Button {
                        bridge.pairConfirm(true)
                    } label: {
                        Text("Confirm")
                            .font(.headline)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 6)
                    }
                    .buttonStyle(.glassProminent)
                    .tint(.green)
                    Button {
                        bridge.pairConfirm(false)
                    } label: {
                        Text("Cancel")
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 6)
                    }
                    .buttonStyle(.glass)
                }
            }
        }
        .padding(24)
        .presentationDetents([.medium])
        .interactiveDismissDisabled()
    }

    private var code: String {
        guard let c = bridge.pairCode else { return "" }
        guard c.count == 6 else { return c }
        return "\(c.prefix(3)) \(c.suffix(3))"
    }
}
