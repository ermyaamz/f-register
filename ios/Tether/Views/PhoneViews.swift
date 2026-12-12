import AudioToolbox
import Perception
import SwiftUI
import TetherCore

struct RecentsView: View {
    @Environment(\.appModel) private var model
    @State private var missedOnly = false
    @State private var search = ""
    @State private var clearing = false
    /// F register: a tapped entry opens its actions under it (Info, Message, a call on each SIM) instead of calling.
    @State private var expanded: Int64?
    @State private var info: CallEntry?
    @State private var editMode: EditMode = .inactive
    @State private var selection: Set<Int64> = []
    @State private var confirmDeleteSelected = false

    private var selecting: Bool { editMode.isEditing }

    /// A call from Recents: "Ask every time" asks and a chosen SIM is used; only with "Phone's default" does it call
    /// back on the SIM the call used (as Phone does).
    private func callBack(_ e: CallEntry) {
        UIImpactFeedbackGenerator(style: .medium).impactOccurred()
        if case .phoneDefault = CallSimSetting.saved.effective(sims: model.sims.map(\.sub)), let sub = e.sub {
            model.dial(e.num, sub: sub)
        } else {
            model.call(e.num, rememberedFor: e.num)
        }
    }

    private func message(_ num: String) {
        if let t = model.thread(for: num) { Router.shared.open(thread: t) } else { Router.shared.compose(to: num) }
    }

    private func toggle(_ e: CallEntry) {
        UISelectionFeedbackGenerator().selectionChanged()
        withAnimation(.spring(response: 0.32, dampingFraction: 0.86)) { expanded = expanded == e.id ? nil : e.id }
    }

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private func row(_ e: CallEntry) -> some View {
        VStack(spacing: 10) {
            HStack(spacing: 12) {
                Image(systemName: icon(e.type)).foregroundStyle(e.type == 3 || e.type == 5 ? .red : .secondary).frame(width: 22)
                VStack(alignment: .leading, spacing: 2) {
                    Text(e.name ?? model.displayName(e.num))
                        .font(.body.weight(.semibold))
                        .foregroundStyle(e.type == 3 ? .red : .primary)
                    HStack(spacing: 6) {
                        if let sim = model.simName(e.sub) {
                            Text(sim).font(.caption2).padding(.horizontal, 5)
                                .background(Color(.tertiarySystemFill), in: Capsule())
                        }
                        if e.dur > 0 { Text(Duration.seconds(e.dur).formatted(.time(pattern: .minuteSecond))) }
                    }
                    .font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                Text(shortTime(e.date)).font(.caption).foregroundStyle(.secondary)
            }
            .contentShape(Rectangle())
            // Simultaneous: while selecting, the list's own tap selects the row.
            .simultaneousGesture(TapGesture().onEnded { if !selecting { toggle(e) } })
            if expanded == e.id && !selecting {
                HStack(spacing: 8) {
                    RecentAction(title: Text("Info"), icon: "info.circle") { info = e }
                    RecentAction(title: Text("Message"), icon: "message.fill") { message(e.num) }
                    if model.sims.count > 1 {
                        ForEach(model.sims.sorted { $0.slot < $1.slot }) { s in
                            RecentAction(title: Text(verbatim: "SIM \(s.slot + 1)"), icon: "phone.fill", tint: .green) {
                                UIImpactFeedbackGenerator(style: .medium).impactOccurred()
                                model.dial(e.num, sub: s.sub)
                            }
                            .disabled(!model.linkState.isConnected)
                        }
                    } else {
                        RecentAction(title: Text("Call"), icon: "phone.fill", tint: .green) { callBack(e) }
                            .disabled(!model.linkState.isConnected)
                    }
                }
                .transition(.asymmetric(insertion: .opacity.combined(with: .move(edge: .top)), removal: .opacity))
            }
        }
    }

    @ViewBuilder private var bodyContent: some View {
        NavigationStack {
            List(selection: selecting ? $selection : nil) {
                ForEach(entries) { e in
                    row(e)
                        .tag(e.id)
                        .accessibilityIdentifier("recent.\(e.id)")
                        // F register: swipe left calls (by Link › SIM for calls), swipe right offers Delete and Message.
                        .swipeActions(edge: .trailing, allowsFullSwipe: true) {
                            Button { callBack(e) } label: { Label("Call", systemImage: "phone.fill") }.tint(.green)
                        }
                        .swipeActions(edge: .leading, allowsFullSwipe: false) {
                            Button(role: .destructive) { model.deleteRecents([e.id]) } label: { Label("Delete", systemImage: "trash") }
                            Button { message(e.num) } label: { Label("Message", systemImage: "message.fill") }.tint(.blue)
                        }
                        .contextMenu {
                            Button { callBack(e) } label: { Label("Call", systemImage: "phone") }
                            Button { message(e.num) } label: { Label("Message", systemImage: "message") }
                            Button { UIPasteboard.general.string = e.num } label: { Label("Copy", systemImage: "doc.on.doc") }
                            Button(role: .destructive) { model.deleteRecents([e.id]) } label: { Label("Delete from Recents", systemImage: "trash") }
                        }
                }
            }
            .listStyle(.plain)
            .environment(\.editMode, $editMode)
            .accessibilityIdentifier("recents.list")
            .scrollDismissesKeyboard(.immediately)
            .refreshable { model.requestSync() }
            .onAppear { model.markRecentsSeen() }
            // Seen only while the user can see it: a call missed in the background keeps its badge.
            .onChangeCompat(of: model.data.recents.first?.id) { _ in if Router.shared.tab == .recents && model.appActive { model.markRecentsSeen() } }
            .onChangeCompat(of: model.appActive) { on in if on && Router.shared.tab == .recents { model.markRecentsSeen() } }
            .searchable(text: $search, placement: .navigationBarDrawer(displayMode: .always), prompt: Text("Search name or number"))
            .overlay {
                if !search.isEmpty && entries.isEmpty { EmptyStateView(searchText: search) }
            }
            .overlay {
                if model.data.recents.isEmpty { EmptyStateView("No recent calls", systemImage: "clock") }
            }
            .navigationTitle("Recents")
            .navigationDestination(isPresented: Binding(get: { info != nil }, set: { if !$0 { info = nil } })) {
                if let e = info { RecentInfoView(entry: e) }
            }
            .confirmationDialog("Clear All Recents", isPresented: $clearing, titleVisibility: .hidden) {
                Button("Clear All Recents", role: .destructive) { model.clearRecents() }
            } message: {
                Text("The call history will be deleted from your Android phone and all your devices.")
            }
            .confirmationDialog("\(selection.count) Selected", isPresented: $confirmDeleteSelected, titleVisibility: .visible) {
                Button("Delete", role: .destructive) {
                    model.deleteRecents(Array(selection))
                    selection = []
                    withAnimation { editMode = .inactive }
                }
            }
            .toolbar(selecting ? .hidden : .automatic, for: .tabBar)
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    if selecting {
                        Button("Clear") { clearing = true }
                            .disabled(model.data.recents.isEmpty || !model.linkState.isConnected)
                            .accessibilityIdentifier("recents.clear")
                    } else {
                        Button("Select") {
                            expanded = nil
                            selection = []
                            withAnimation { editMode = .active }
                        }
                        .disabled(model.data.recents.isEmpty)
                    }
                }
                ToolbarItem(placement: .principal) {
                    Picker("", selection: $missedOnly) {
                        Text("All").tag(false)
                        Text("Missed").tag(true)
                    }.pickerStyle(.segmented).frame(width: 180)
                    .accessibilityIdentifier("recents.filter")
                }
                ToolbarItem(placement: .navigationBarTrailing) {
                    if selecting {
                        Button { selection = []; withAnimation { editMode = .inactive } } label: { Text("Done").fontWeight(.semibold) }
                    }
                }
                ToolbarItemGroup(placement: .bottomBar) {
                    if selecting {
                        Text("\(selection.count) Selected").font(.subheadline).foregroundStyle(.secondary)
                        Spacer()
                        Button("Delete", role: .destructive) { confirmDeleteSelected = true }
                            .disabled(selection.isEmpty || !model.linkState.isConnected)
                    }
                }
            }
        }
    }

    private var entries: [CallEntry] {
        var list = model.data.recents
        if missedOnly { list = list.filter { $0.type == 3 || $0.type == 5 } }
        if !search.isEmpty {
            list = list.filter { e in SearchText.matches(search, names: [e.name ?? "", model.name(for: e.num) ?? ""], numbers: [e.num]) }
        }
        return Array(list.prefix(500))
    }

    private func icon(_ type: Int) -> String { RecentsView.icon(type) }

    static func icon(_ type: Int) -> String {
        switch type {
        case 1: "phone.arrow.down.left"
        case 2: "phone.arrow.up.right"
        case 3, 5: "phone.down"
        case 6: "nosign"
        default: "phone"
        }
    }
}

/// One of the actions a tapped Recents entry opens under itself.
struct RecentAction: View {
    let title: Text
    let icon: String
    var tint: Color = .accentColor
    let action: () -> Void
    @Environment(\.isEnabled) private var enabled

    var body: some View {
        Button(action: action) {
            VStack(spacing: 4) {
                Image(systemName: icon).font(.system(size: 17, weight: .semibold))
                title.font(.caption2.weight(.semibold)).lineLimit(1).minimumScaleFactor(0.8)
            }
            .foregroundStyle(tint.opacity(enabled ? 1 : 0.4))
            .frame(maxWidth: .infinity)
            .frame(height: 54)
            .background(Color(.tertiarySystemFill), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        }
        .buttonStyle(.borderless)
    }
}

/// Info for a Recents entry: the contact (when there is one) and the calls with this number, like Phone's ⓘ.
struct RecentInfoView: View {
    @Environment(\.appModel) private var model
    let entry: CallEntry
    @State private var adding = false

    var body: some View { WithPerceptionTracking { bodyContent } }

    private var key: String { PhoneNumber.matchKey(entry.num) }
    private var contact: Contact? { model.data.contacts.first { c in c.phones.contains { PhoneNumber.matchKey($0.n) == key } } }
    private var history: [CallEntry] { model.data.recents.filter { PhoneNumber.matchKey($0.num) == key } }

    @ViewBuilder private var bodyContent: some View {
        if let c = contact {
            ContactDetailView(contact: c, history: history)
        } else {
            List {
                Section {
                    VStack(spacing: 10) {
                        Avatar(name: model.displayName(entry.num), photo: nil, size: 96)
                        Text(model.formatted(entry.num)).font(.title2.weight(.semibold)).environment(\.layoutDirection, .leftToRight)
                    }
                    .frame(maxWidth: .infinity)
                    .listRowBackground(Color.clear)
                }
                CallHistorySection(history: history)
                Section {
                    Button("Create New Contact") { adding = true }.disabled(!model.linkState.isConnected)
                    Button("Copy Number") { UIPasteboard.general.string = entry.num }
                }
            }
            .navigationBarTitleDisplayMode(.inline)
            .sheet(isPresented: $adding) {
                AddContactView(phone: entry.num).environment(\.appModel, AppModel.shared).environment(\.router, Router.shared)
            }
        }
    }
}

/// The calls with one number, newest first (Recents › Info and a contact opened from Recents).
struct CallHistorySection: View {
    @Environment(\.appModel) private var model
    let history: [CallEntry]

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        if !history.isEmpty {
            Section {
                ForEach(history.prefix(30)) { e in
                    HStack(spacing: 10) {
                        Image(systemName: RecentsView.icon(e.type)).foregroundStyle(e.type == 3 || e.type == 5 ? .red : .secondary).frame(width: 20)
                        VStack(alignment: .leading, spacing: 1) {
                            Text(Date(millis: e.date).formatted(date: .abbreviated, time: .shortened)).font(.subheadline)
                            if let sim = model.simName(e.sub) { Text(sim).font(.caption).foregroundStyle(.secondary) }
                        }
                        Spacer()
                        if e.dur > 0 {
                            Text(Duration.seconds(e.dur).formatted(.time(pattern: .minuteSecond))).font(.subheadline).foregroundStyle(.secondary)
                        }
                    }
                }
            }
        }
    }
}

struct KeypadView: View {
    @Environment(\.appModel) private var model
    @Environment(\.router) private var router
    @State private var number = ""
    @State private var longPressedZero = false
    @State private var sub: Int?

    private let keys: [[(String, String)]] = [
        [("1", ""), ("2", "ABC"), ("3", "DEF")],
        [("4", "GHI"), ("5", "JKL"), ("6", "MNO")],
        [("7", "PQRS"), ("8", "TUV"), ("9", "WXYZ")],
        [("*", ""), ("0", "+"), ("#", "")],
    ]

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        VStack(spacing: 18) {
            Spacer()
            Text(number.isEmpty ? " " : model.formatted(number))
                .font(.system(size: 36, weight: .regular, design: .rounded))
                .lineLimit(1).minimumScaleFactor(0.5)
                .modifier(NumericTransition())
                .animation(.easeOut(duration: 0.16), value: number)
                .environment(\.layoutDirection, .leftToRight)
                .accessibilityIdentifier("keypad.number")
                .contextMenu {
                    Button { if let s = UIPasteboard.general.string { number = PhoneNumber.digits(s) } } label: {
                        Label("Paste", systemImage: "doc.on.clipboard")
                    }
                }
            if let name = model.name(for: number), !number.isEmpty {
                Text(name).font(.subheadline).foregroundStyle(.secondary)
            } else {
                Button { if let s = UIPasteboard.general.string { number = PhoneNumber.digits(s) } } label: {
                    Label("Paste", systemImage: "doc.on.clipboard").font(.caption)
                }
            }
            SimPicker(sub: $sub)
            VStack(spacing: 14) {
                ForEach(keys.indices, id: \.self) { r in
                    HStack(spacing: 26) {
                        ForEach(keys[r], id: \.0) { k in
                            Button { if k.0 == "0" && longPressedZero { longPressedZero = false } else { longPressedZero = false; KeyTone.play(k.0); number.append(k.0) } } label: {
                                VStack(spacing: 0) {
                                    Text(k.0).font(.system(size: 32, weight: .regular, design: .rounded))
                                    Text(k.1).font(.system(size: 9, weight: .semibold)).foregroundStyle(.secondary)
                                }
                                .frame(width: 78, height: 78)
                                .background(Color(.secondarySystemBackground), in: Circle())
                            }
                            .buttonStyle(.plain)
                            .accessibilityIdentifier("key.\(k.0)")
                            // Hold 0 for "+" (the tap that ends the hold must not add a 0 as well).
                            .simultaneousGesture(LongPressGesture().onEnded { _ in if k.0 == "0" { number.append("+"); longPressedZero = true } })
                        }
                    }
                }
            }
            .environment(\.layoutDirection, .leftToRight)
            HStack(spacing: 26) {
                Color.clear.frame(width: 78, height: 78)
                // A carrier code (*100#, *140*1#…) is a USSD request, answered in the USSD sheet, not a call: dialed as a
                // call it ran on the Android phone's own screen and nothing came back here (owner, 2026-12-01).
                Button { if UssdCode.isValid(number) { model.startUssd(number, sub: sub) } else { model.dial(number, sub: sub) } } label: {
                    Image(systemName: "phone.fill").font(.system(size: 30)).foregroundStyle(.white).accessibilityLabel(Text("Call"))
                        .frame(width: 78, height: 78).background(.green, in: Circle())
                }
                .disabled(number.isEmpty || !model.linkState.isConnected)
                .accessibilityIdentifier("keypad.call")
                DeleteKey(number: $number)
                    .opacity(number.isEmpty ? 0 : 1)
                    .animation(.easeOut(duration: 0.2), value: number.isEmpty)
            }
            .environment(\.layoutDirection, .leftToRight)
            Spacer()
        }
        .onAppear {
            if sub == nil { sub = model.keypadSim }
            #if DEBUG
            // -TetherDemoKeypad <digits>: a typed number, to check the as-you-type grouping.
            let args = ProcessInfo.processInfo.arguments
            if number.isEmpty, let i = args.firstIndex(of: "-TetherDemoKeypad"), i + 1 < args.count { number = args[i + 1] }
            #endif
            takeRouted()
        }
        .onChangeCompat(of: router.keypadNumber) { _ in takeRouted() }
    }

    /// A number from a link the owner did not call yet (cancelled, or the Android phone was not connected).
    private func takeRouted() {
        guard let n = router.keypadNumber else { return }
        number = n
        router.keypadNumber = nil
    }
}

/// The Phone keypad's sounds: DTMF tones for the keys, the keyboard click for delete.
enum KeyTone {
    static func play(_ key: String) {
        let id: SystemSoundID
        switch key {
        case "*": id = 1210
        case "#": id = 1211
        default:
            guard let d = Int(key) else { return }
            id = SystemSoundID(1200 + d)
        }
        AudioServicesPlaySystemSound(id)
    }
    static func delete() { AudioServicesPlaySystemSound(1155) }
}

/// Digits roll in and out (iOS 17+), like Phone's number field.
struct NumericTransition: ViewModifier {
    func body(content: Content) -> some View {
        if #available(iOS 17, *) { content.contentTransition(.numericText()) } else { content }
    }
}

/// Phone's delete key: a tap deletes one digit; held, it waits a moment, then deletes digit by digit, faster and faster.
struct DeleteKey: View {
    @Binding var number: String
    @State private var pressed = false
    @State private var hold = 0

    var body: some View {
        Image(systemName: pressed ? "delete.left.fill" : "delete.left")
            .font(.system(size: 24))
            .foregroundStyle(Color.primary)
            .frame(width: 78, height: 78)
            .contentShape(Rectangle())
            .scaleEffect(pressed ? 0.86 : 1)
            .animation(.spring(response: 0.22, dampingFraction: 0.6), value: pressed)
            .gesture(DragGesture(minimumDistance: 0)
                .onChanged { _ in
                    guard !pressed else { return }
                    pressed = true
                    hold += 1
                    deleteOne()
                    repeatDelete(hold, after: 0.45, step: 0)
                }
                .onEnded { _ in pressed = false; hold += 1 })
            .accessibilityElement()
            .accessibilityLabel(Text("Delete"))
            .accessibilityAddTraits(.isButton)
            .accessibilityAction { deleteOne() }
            .accessibilityAction(named: Text("Clear")) { number = "" }
            .accessibilityIdentifier("keypad.delete")
    }

    private func deleteOne() {
        guard !number.isEmpty else { return }
        KeyTone.delete()
        number.removeLast()
    }

    private func repeatDelete(_ id: Int, after delay: Double, step: Int) {
        DispatchQueue.main.asyncAfter(deadline: .now() + delay) {
            guard id == hold, pressed, !number.isEmpty else { return }
            deleteOne()
            repeatDelete(id, after: step < 5 ? 0.14 : step < 12 ? 0.08 : 0.04, step: step + 1)
        }
    }
}
