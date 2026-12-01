import SwiftUI
import UIKit

// Recents and Keypad, laid out like the Phone app (after tether's iOS app, MIT).
// Calling itself comes in phase 2; until then the call buttons explain that.

struct RecentsView: View {
    let openChat: (String) -> Void
    @State private var missedOnly = false
    @State private var search = ""

    var body: some View {
        NavigationStack {
            List {
                // Filled from the Android call log in phase 2.
            }
            .listStyle(.plain)
            .overlay {
                ContentUnavailableView {
                    Label(missedOnly ? "No Missed Calls" : "No Recent Calls", systemImage: "clock")
                } description: {
                    Text("Call history from your Android phone shows here when calling arrives.")
                }
            }
            .searchable(text: $search, placement: .navigationBarDrawer(displayMode: .always),
                        prompt: Text("Search name or number"))
            .navigationTitle("Recents")
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("Clear") {}.disabled(true)
                }
                ToolbarItem(placement: .principal) {
                    Picker("", selection: $missedOnly) {
                        Text("All").tag(false)
                        Text("Missed").tag(true)
                    }
                    .pickerStyle(.segmented)
                    .frame(width: 180)
                }
            }
        }
    }
}

struct KeypadView: View {
    @Environment(Store.self) private var store
    @Binding var notice: String?
    @State private var number = ""
    @State private var heldZero = false
    @State private var sim = -1

    private let keys: [[(String, String)]] = [
        [("1", ""), ("2", "ABC"), ("3", "DEF")],
        [("4", "GHI"), ("5", "JKL"), ("6", "MNO")],
        [("7", "PQRS"), ("8", "TUV"), ("9", "WXYZ")],
        [("*", ""), ("0", "+"), ("#", "")],
    ]

    var body: some View {
        VStack(spacing: 18) {
            Spacer()
            Text(number.isEmpty ? " " : number)
                .font(.system(size: 36, weight: .regular, design: .rounded))
                .lineLimit(1)
                .minimumScaleFactor(0.5)
                .padding(.horizontal, 24)
                .environment(\.layoutDirection, .leftToRight)
                .contextMenu {
                    Button { paste() } label: { Label("Paste", systemImage: "doc.on.clipboard") }
                }
            if let name = contactName, !number.isEmpty {
                Text(name).font(.subheadline).foregroundStyle(.secondary)
            } else {
                Button { paste() } label: {
                    Label("Paste", systemImage: "doc.on.clipboard").font(.caption)
                }
            }
            SimPicker(sim: $sim, sims: store.status?.sims ?? [])
            VStack(spacing: 14) {
                ForEach(keys.indices, id: \.self) { r in
                    HStack(spacing: 26) {
                        ForEach(keys[r], id: \.0) { k in
                            Button {
                                if k.0 == "0" && heldZero { heldZero = false } else { heldZero = false; number.append(k.0) }
                            } label: {
                                VStack(spacing: 0) {
                                    Text(k.0).font(.system(size: 32, weight: .regular, design: .rounded))
                                    Text(k.1).font(.system(size: 9, weight: .semibold)).foregroundStyle(.secondary)
                                }
                                .frame(width: 78, height: 78)
                                .background(Color(.secondarySystemBackground), in: Circle())
                            }
                            .buttonStyle(.plain)
                            // Hold 0 for "+" (the tap that ends the hold must not add a 0 as well).
                            .simultaneousGesture(LongPressGesture().onEnded { _ in
                                if k.0 == "0" { number.append("+"); heldZero = true }
                            })
                        }
                    }
                }
            }
            .environment(\.layoutDirection, .leftToRight)
            HStack(spacing: 26) {
                Color.clear.frame(width: 78, height: 78)
                Button {
                    notice = "Calling arrives in the next update"
                } label: {
                    Image(systemName: "phone.fill")
                        .font(.system(size: 30))
                        .foregroundStyle(.white)
                        .frame(width: 78, height: 78)
                        .background(.green, in: Circle())
                }
                .disabled(number.isEmpty)
                .accessibilityLabel("Call")
                Button {
                    if !number.isEmpty { number.removeLast() }
                } label: {
                    Image(systemName: "delete.left")
                        .font(.system(size: 24))
                        .frame(width: 78, height: 78)
                }
                .simultaneousGesture(LongPressGesture().onEnded { _ in number = "" })
                .accessibilityLabel("Delete")
                .opacity(number.isEmpty ? 0 : 1)
            }
            .environment(\.layoutDirection, .leftToRight)
            Spacer()
        }
        .frame(maxWidth: .infinity)
    }

    private var contactName: String? {
        let key = Phones.key(number)
        guard key.count >= 4 else { return nil }
        return store.contacts.first { c in c.phones.contains { Phones.key($0.n) == key } }?.name
    }

    private func paste() {
        guard let s = UIPasteboard.general.string else { return }
        number = String(s.filter { "+0123456789*#".contains($0) })
    }
}
