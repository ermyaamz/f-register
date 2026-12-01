import SwiftUI

struct NewMessageView: View {
    /// Called with the number the message went to.
    var onSent: (String) -> Void

    @Environment(\.dismiss) private var dismiss
    @Environment(Store.self) private var store
    @Environment(Bridge.self) private var bridge
    @State private var to = ""
    @State private var recipient: Recipient?
    @State private var text = ""
    @State private var sim = -1
    @FocusState private var toFocused: Bool

    struct Recipient: Equatable {
        var name: String
        var number: String
    }

    struct Suggestion: Identifiable {
        var id: String { "\(name)|\(number)" }
        var name: String
        var number: String
        var label: String
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                HStack(spacing: 8) {
                    Text("To:")
                        .foregroundStyle(.secondary)
                    if let r = recipient {
                        Button {
                            recipient = nil
                            toFocused = true
                        } label: {
                            HStack(spacing: 4) {
                                Text(r.name)
                                Image(systemName: "xmark")
                                    .font(.caption2.weight(.bold))
                            }
                            .padding(.horizontal, 10)
                            .padding(.vertical, 4)
                            .foregroundStyle(Color.green)
                            .background(Color.green.opacity(0.15), in: Capsule())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("Remove \(r.name)")
                        Spacer()
                    } else {
                        TextField("", text: $to)
                            .focused($toFocused)
                            .autocorrectionDisabled()
                            .textInputAutocapitalization(.never)
                            .submitLabel(.next)
                            .onSubmit(pickTyped)
                    }
                }
                .frame(minHeight: 28)
                .padding(.horizontal, 16)
                .padding(.vertical, 10)
                Divider()
                if recipient == nil, !to.trimmingCharacters(in: .whitespaces).isEmpty {
                    List(suggestions) { s in
                        Button {
                            recipient = Recipient(name: s.name, number: s.number)
                            to = ""
                        } label: {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(s.name)
                                    .foregroundStyle(Color.primary)
                                Text(s.label.isEmpty ? s.number : "\(s.label.lowercased())  \(s.number)")
                                    .font(.subheadline)
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }
                    .listStyle(.plain)
                } else {
                    Spacer()
                }
            }
            .safeAreaInset(edge: .bottom, spacing: 0) {
                ComposeBar(text: $text, sim: $sim, sims: store.status?.sims ?? [], onSend: send)
            }
            .navigationTitle("New Message")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel", role: .cancel) { dismiss() }
                }
            }
            .onAppear { toFocused = true }
        }
    }

    private var suggestions: [Suggestion] {
        let q = to.trimmingCharacters(in: .whitespaces)
        let isNumber = Phones.looksLikeNumber(q)
        let qKey = Phones.key(q)
        var out: [Suggestion] = []
        for c in store.contacts {
            let nameHit = c.name.localizedCaseInsensitiveContains(q)
            for p in c.phones where nameHit || (isNumber && Phones.key(p.n).contains(qKey)) {
                out.append(Suggestion(name: c.name, number: p.n, label: p.l))
            }
            if out.count >= 50 { break }
        }
        if isNumber, !out.contains(where: { Phones.key($0.number) == qKey }) {
            out.insert(Suggestion(name: q, number: q, label: ""), at: 0)
        }
        return out
    }

    private func pickTyped() {
        let q = to.trimmingCharacters(in: .whitespaces)
        if let first = suggestions.first {
            recipient = Recipient(name: first.name, number: first.number)
            to = ""
        } else if Phones.looksLikeNumber(q) {
            recipient = Recipient(name: q, number: q)
            to = ""
        }
    }

    private func send() {
        if recipient == nil { pickTyped() }
        guard let r = recipient else { return }
        let body = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !body.isEmpty else { return }
        bridge.sendSMS(to: r.number, body: body, sim: sim)
        dismiss()
        onSent(r.number)
    }
}
