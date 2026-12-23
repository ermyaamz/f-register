import AudioToolbox
import Perception
import SwiftUI
import TetherCore

struct RecentsView: View {
    @Environment(\.appModel) private var model
    @State private var missedOnly = false
    @State private var search = ""
    @State private var clearing = false
    /// Twin: a tapped entry opens its actions under it (Info, Message, a call on each SIM) instead of calling.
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
        // No animation at all: the row jumped up and down like a bug (owner, 2026-12-13).
        var t = Transaction(); t.disablesAnimations = true
        withTransaction(t) { expanded = expanded == e.id ? nil : e.id }
    }

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private func row(_ e: CallEntry) -> some View {
        VStack(spacing: 10) {
            // Twin: iOS 26 Calls row: avatar, name, "↗ Irancell · 2:31", time, round call button.
            HStack(spacing: 12) {
                Avatar(name: model.name(for: e.num) ?? e.name ?? "", photo: model.photo(for: e.num), size: 45)
                VStack(alignment: .leading, spacing: 2) {
                    Text(model.name(for: e.num) ?? e.name ?? model.displayName(e.num))
                        .font(.system(size: 17, weight: .semibold)).lineLimit(1)
                        .foregroundStyle(e.type == 3 || e.type == 5 ? .red : .primary)
                    HStack(spacing: 4) {
                        if let a = arrow(e.type) { Image(systemName: a).font(.system(size: 11, weight: .bold)) }
                        if let sim = model.simName(e.sub) {
                            SimMark(color: model.simColor(e.sub), size: 10)
                            Text(verbatim: sim)
                        } else {
                            Text(e.type == 3 || e.type == 5 ? "Missed" : "Mobile")
                        }
                        if e.dur > 0 { Text(verbatim: "· " + Duration.seconds(e.dur).formatted(.time(pattern: .minuteSecond))) }
                    }
                    .font(.system(size: 15)).foregroundStyle(.secondary).lineLimit(1)
                }
                Spacer(minLength: 6)
                Text(shortTime(e.date)).font(.system(size: 15)).foregroundStyle(.secondary)
                if !selecting {
                    Button { callBack(e) } label: {
                        Image(systemName: "phone.fill").font(.system(size: 14, weight: .semibold)).foregroundStyle(Color.accentColor)
                            .frame(width: 34, height: 34).background(Color.accentColor.opacity(0.15), in: Circle())
                    }
                    .buttonStyle(.borderless)
                    .disabled(!model.linkState.isConnected)
                    .accessibilityLabel(Text("Call"))
                }
            }
            .padding(.vertical, 4)
            .contentShape(Rectangle())
            // Simultaneous: while selecting, the list's own tap selects the row.
            .simultaneousGesture(TapGesture().onEnded { if !selecting { toggle(e) } })
            if expanded == e.id && !selecting {
                HStack(spacing: 8) {
                    RecentAction(title: Text("Info"), icon: "info.circle") { info = e }
                    RecentAction(title: Text("Message"), icon: "message.fill") { message(e.num) }
                    if model.sims.count > 1 {
                        ForEach(model.sims.sorted { $0.slot < $1.slot }) { s in
                            RecentAction(title: Text(verbatim: model.simLine(s)), icon: "phone.fill", tint: model.carrier(s).color) {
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
                .transition(.opacity)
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
                        // Owner, 2026-12-13: swipe left opens Messages, swipe right calls (by Link › SIM for calls).
                        .swipeActions(edge: .trailing, allowsFullSwipe: true) {
                            Button { message(e.num) } label: { Label("Message", systemImage: "message.fill") }.tint(.blue)
                        }
                        .swipeActions(edge: .leading, allowsFullSwipe: true) {
                            Button { callBack(e) } label: { Label("Call", systemImage: "phone.fill") }.tint(.green)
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
            .onTabShown(.recents) { model.markRecentsSeen() }
            // Seen only while the user can see it: a call missed in the background keeps its badge.
            .onChangeCompat(of: model.data.recents.first?.id) { _ in if Router.shared.tab == .recents && model.appActive { model.markRecentsSeen() } }
            .onChangeCompat(of: model.appActive) { on in if on && Router.shared.tab == .recents { model.markRecentsSeen() } }
            .modifier(LegacySearch(text: $search, prompt: Text("Search name or number")))
            .overlay {
                if !search.isEmpty && entries.isEmpty { EmptyStateView(searchText: search) }
            }
            .overlay {
                if model.data.recents.isEmpty { EmptyStateView("No recent calls", systemImage: "clock") }
            }
            .navigationTitle(missedOnly ? "Missed" : "Calls")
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
            .toolbar(.hidden, for: .tabBar)
            .onChangeCompat(of: selecting) { on in Router.shared.selectingIn = on ? .recents : nil }
            .onChangeCompat(of: Router.shared.tab) { t in if t != .recents && !selecting { SwipeReset.run($editMode) } }
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    if selecting {
                        Button("Clear") { clearing = true }
                            .disabled(model.data.recents.isEmpty || !model.linkState.isConnected)
                            .accessibilityIdentifier("recents.clear")
                    } else {
                        Button("Edit") {
                            expanded = nil
                            selection = []
                            withAnimation { editMode = .active }
                        }
                        .disabled(model.data.recents.isEmpty)
                    }
                }
                ToolbarItem(placement: .navigationBarTrailing) {
                    if selecting {
                        Button { selection = []; withAnimation { editMode = .inactive } } label: { Text("Done").fontWeight(.semibold) }
                    } else {
                        // Like Phone on iOS 26: the filter is a button, not a segmented control.
                        Menu {
                            Picker("", selection: $missedOnly) {
                                Label("All Calls", systemImage: "phone").tag(false)
                                Label("Missed", systemImage: "phone.down").tag(true)
                            }
                        } label: {
                            Image(systemName: missedOnly ? "line.3.horizontal.decrease.circle.fill" : "line.3.horizontal.decrease")
                        }
                        .accessibilityIdentifier("recents.filter")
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
    private func arrow(_ type: Int) -> String? {
        switch type {
        case 1: "arrow.down.left"
        case 2: "arrow.up.right"
        case 6: "nosign"
        default: nil
        }
    }

    static func label(_ type: Int) -> LocalizedStringKey {
        switch type {
        case 1: "Incoming Call"
        case 2: "Outgoing Call"
        case 3: "Missed Call"
        case 5: "Declined Call"
        case 6: "Blocked Call"
        default: "Call"
        }
    }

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
                    VStack(spacing: 14) {
                        PosterAvatar(name: "", photo: nil, size: 160)
                        Text(model.formatted(entry.num)).font(.system(size: 24, weight: .bold)).foregroundStyle(.white)
                            .environment(\.layoutDirection, .leftToRight)
                        HStack(spacing: 8) {
                            PosterButton(icon: "message.fill", label: "Message") {
                                if let t = model.thread(for: entry.num) { Router.shared.open(thread: t) } else { Router.shared.compose(to: entry.num) }
                            }
                            PosterButton(icon: "phone.fill", label: "Call", enabled: model.linkState.isConnected) { model.call(entry.num, rememberedFor: entry.num) }
                        }
                        ChatAppButtons(phones: [Phone(n: entry.num)])
                    }
                    .frame(maxWidth: .infinity)
                    .listRowBackground(Color.clear)
                }
                CallHistorySection(history: history)
                Section {
                    Button("Create New Contact") { adding = true }.disabled(!model.linkState.isConnected)
                    Button("Copy Number") { UIPasteboard.general.string = entry.num }
                }
                .foregroundStyle(.white)
                .listRowBackground(Poster.card)
            }
            .scrollContentBackground(.hidden)
            .background(Poster.gradient.ignoresSafeArea())
            .environment(\.colorScheme, .dark)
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
    /// Twin: like Phone's Info, a few calls only; the rest on request.
    @State private var all = false

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        if !history.isEmpty {
            Section {
                ForEach(history.prefix(all ? 60 : 4)) { e in
                    HStack(spacing: 10) {
                        Image(systemName: RecentsView.icon(e.type)).foregroundStyle(e.type == 3 || e.type == 5 ? .red : .secondary).frame(width: 20)
                        VStack(alignment: .leading, spacing: 1) {
                            Text(Date(millis: e.date).formatted(date: .abbreviated, time: .shortened)).font(.subheadline)
                            HStack(spacing: 4) {
                                Text(RecentsView.label(e.type))
                                if let sim = model.simName(e.sub) { Text(verbatim: "·"); SimMark(color: model.simColor(e.sub), size: 9); Text(verbatim: sim) }
                            }
                            .font(.caption).foregroundStyle(.secondary)
                        }
                        Spacer()
                        if e.dur > 0 {
                            Text(Duration.seconds(e.dur).formatted(.time(pattern: .minuteSecond))).font(.subheadline).foregroundStyle(.secondary)
                        }
                    }
                }
                if history.count > 4 && !all {
                    Button("Show All (\(history.count))") { withAnimation(.easeInOut(duration: 0.25)) { all = true } }.foregroundStyle(.white)
                }
            }
            .listRowBackground(Poster.card)
            .listRowSeparatorTint(.white.opacity(0.15))
        }
    }
}

struct KeypadView: View {
    @Environment(\.appModel) private var model
    @Environment(\.router) private var router
    @State private var number = ""
    @State private var sub: Int?
    @State private var adding = false
    @State private var allMatches = false
    /// How often each number was called (ranks the suggestion), counted once when the keypad opens.
    @State private var callCounts: [String: Int] = [:]
    /// Contacts for the typed digits, looked up just after typing stops (not on every key press: typing fast stalled).
    @State private var matches: [KeypadMatch] = []

    private let keys: [[(String, String)]] = [
        [("1", ""), ("2", "ABC"), ("3", "DEF")],
        [("4", "GHI"), ("5", "JKL"), ("6", "MNO")],
        [("7", "PQRS"), ("8", "TUV"), ("9", "WXYZ")],
        [("*", ""), ("0", "+"), ("#", "")],
    ]

    /// iOS 26 Phone on a 6.9" iPhone: 87 pt keys, 25 pt apart, rows 20 pt apart (smaller iPhones scale down).
    /// Below the keys' top: the number 48, the suggestion 104+8, the SIM picker 34+14 and the gap above the bar 34.
    private static let under: CGFloat = 48 + 112 + 48 + 34
    /// Rows of keys per key size: five keys and four gaps of 18/87.
    private static let rows: CGFloat = 5 + 4 * 18 / 87

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        GeometryReader { geo in WithPerceptionTracking {
        // The keys are as big as the width allows (87 at most) and smaller only when the page is too short for them:
        // the Keypad was taller than its space on a 6.1/6.3-inch iPhone and pushed the status strip up under the clock
        // and the bar off the bottom (seen on the simulator, 2026-12-16). With room to spare nothing changes.
        let key = max(56, min(min(87, (UIScreen.main.bounds.width - 130) / 3), (geo.size.height - Self.under) / Self.rows))
        let gapX = key * 25 / 87
        let gapY = key * 18 / 87
        // Short page: the Add Contact button (top right) sits over the number's row, so the number keeps clear of it.
        let tight = geo.size.height - Self.under - key * Self.rows < 50
        VStack(spacing: 0) {
            Spacer(minLength: 0)
            Text(number.isEmpty ? " " : model.formatted(number))
                .font(.system(size: 38, weight: .regular))
                .lineLimit(1).minimumScaleFactor(0.45)
                .padding(.horizontal, tight ? 68 : 24)
                .frame(height: 48)
                .environment(\.layoutDirection, .leftToRight)
                .accessibilityIdentifier("keypad.number")
                .contextMenu {
                    Button { if let s = UIPasteboard.general.string { number = PhoneNumber.digits(s) } } label: {
                        Label("Paste", systemImage: "doc.on.clipboard")
                    }
                    if !number.isEmpty {
                        Button { UIPasteboard.general.string = number } label: { Label("Copy", systemImage: "doc.on.doc") }
                    }
                }
            // The best match, and "N More Results" (Phone's suggestion while typing).
            suggestion(matches)
                .frame(height: 104, alignment: .top)
                .padding(.top, 8)
            SimPicker(sub: $sub).frame(height: 34).padding(.bottom, 14)
            VStack(spacing: gapY) {
                ForEach(keys.indices, id: \.self) { r in
                    HStack(spacing: gapX) {
                        ForEach(keys[r], id: \.0) { k in
                            KeypadKey(digit: k.0, letters: k.1, size: key,
                                      press: { KeyTone.play(k.0); number.append(k.0) },
                                      // Hold 0 for "+": the 0 it typed turns into "+", as on the iPhone.
                                      hold: k.0 == "0" ? { if number.hasSuffix("0") { number.removeLast(); number.append("+") } } : nil)
                                .accessibilityIdentifier("key.\(k.0)")
                        }
                    }
                }
                HStack(spacing: gapX) {
                    Color.clear.frame(width: key, height: key)
                    // A carrier code (*100#, *140*1#…) is a USSD request, answered in the USSD sheet, not a call: dialed as a
                    // call it ran on the Android phone's own screen and nothing came back here (owner, 2026-12-01).
                    Button { if UssdCode.isValid(number) { model.startUssd(number, sub: sub) } else { model.dial(number, sub: sub) } } label: {
                        Image(systemName: "phone.fill").font(.system(size: key * 0.38)).foregroundStyle(.white).accessibilityLabel(Text("Call"))
                            .frame(width: key, height: key)
                            .background(Color(red: 0.09, green: 0.53, blue: 0.21), in: Circle())   // theme: ok, Phone's keypad call green
                    }
                    .buttonStyle(PressScale())
                    .disabled(number.isEmpty || !model.linkState.isConnected)
                    .accessibilityIdentifier("keypad.call")
                    DeleteKey(number: $number, size: key)
                        .opacity(number.isEmpty ? 0 : 1)
                        .allowsHitTesting(!number.isEmpty)
                }
            }
            .environment(\.layoutDirection, .leftToRight)
            Spacer(minLength: 34)   // owner, 2026-12-13: the keys sat too low, close to the bar
        }
        .frame(width: geo.size.width, height: geo.size.height)
        // Add contact, top right, once a number is typed (like Phone). Over the page, not a row of its own: its row
        // was empty space the keys needed on a short page.
        .overlay(alignment: .topTrailing) {
            Button { hideKeyboard(); adding = true } label: {
                Image(systemName: "person.crop.circle.badge.plus").font(.system(size: 21, weight: .regular))
                    .foregroundStyle(.white).frame(width: 44, height: 44)
                    .background(Color(white: 0.125), in: Circle())
            }
            .opacity(number.isEmpty ? 0 : 1)
            .disabled(number.isEmpty || !model.linkState.isConnected)
            .accessibilityLabel(Text("Add Contact"))
            .padding(.trailing, 20).padding(.top, 6)
        }
        } }
        .task(id: number) {
            if number.filter(\.isNumber).count < 2 { if !matches.isEmpty { matches = [] }; return }
            try? await Task.sleep(nanoseconds: 120_000_000)
            if Task.isCancelled { return }
            matches = KeypadMatch.find(number, model: model, counts: callCounts)
        }
        .onTabShown(.keypad) {
            if sub == nil { sub = model.keypadSim }
            var c: [String: Int] = [:]
            for e in model.data.recents.prefix(2000) { c[PhoneNumber.matchKey(e.num), default: 0] += 1 }
            callCounts = c
            #if DEBUG
            // -TetherDemoKeypad <digits>: a typed number, to check the as-you-type grouping.
            let args = ProcessInfo.processInfo.arguments
            if number.isEmpty, let i = args.firstIndex(of: "-TetherDemoKeypad"), i + 1 < args.count { number = args[i + 1] }
            #endif
            takeRouted()
        }
        .onChangeCompat(of: router.keypadNumber) { _ in takeRouted() }
        .sheet(isPresented: $adding) {
            AddContactView(phone: number).environment(\.appModel, AppModel.shared).environment(\.router, Router.shared)
        }
        .sheet(isPresented: $allMatches) {
            KeypadMatchList(matches: matches) { m in number = m.number; allMatches = false }
                .environment(\.appModel, AppModel.shared)
                .presentationDetents([.medium, .large])
        }
    }

    @ViewBuilder private func suggestion(_ matches: [KeypadMatch]) -> some View {
        if let best = matches.first {
            VStack(spacing: 0) {
                Button { number = best.number } label: {
                    HStack(spacing: 12) {
                        Avatar(name: best.name, photo: best.photo, size: 30)
                        VStack(alignment: .leading, spacing: 1) {
                            Text(verbatim: best.name).font(.system(size: 16, weight: .semibold)).foregroundStyle(.white).lineLimit(1)
                            KeypadMatch.highlighted(best.number, typed: number).font(.system(size: 14)).lineLimit(1)
                                .environment(\.layoutDirection, .leftToRight)
                        }
                        Spacer()
                    }
                    .padding(.horizontal, 14).frame(height: 50).contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                if matches.count > 1 {
                    Divider().padding(.leading, 56)
                    Button { allMatches = true } label: {
                        HStack(spacing: 12) {
                            Image(systemName: "magnifyingglass").font(.system(size: 15, weight: .semibold)).frame(width: 30)
                            Text("\(matches.count - 1) More Results").font(.system(size: 16))
                            Spacer()
                        }
                        .foregroundStyle(.white)
                        .padding(.horizontal, 14).frame(height: 46).contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                }
            }
            .background(Color(white: 0.125), in: RoundedRectangle(cornerRadius: 22, style: .continuous))
            .padding(.horizontal, 28)
        } else {
            Color.clear
        }
    }

    /// A number from a link the owner did not call yet (cancelled, or the Android phone was not connected).
    private func takeRouted() {
        guard let n = router.keypadNumber else { return }
        number = n
        router.keypadNumber = nil
    }
}

/// One Keypad key: reacts on touch-down (tone and digit at once, no animation), lights up while held and fades back
/// like Phone's keys.
struct KeypadKey: View {
    let digit: String
    let letters: String
    let size: CGFloat
    let press: () -> Void
    var hold: (() -> Void)? = nil
    @State private var down = false
    @State private var holdWork: DispatchWorkItem?

    var body: some View {
        VStack(spacing: -1) {
            Text(verbatim: digit)
                .font(.system(size: digit == "*" ? size * 0.6 : size * 0.45, weight: .regular))
                .offset(y: digit == "*" ? size * 0.1 : 0)
            if !letters.isEmpty {
                Text(verbatim: letters)
                    .font(.system(size: letters == "+" ? size * 0.2 : size * 0.125, weight: letters == "+" ? .regular : .bold))
                    .tracking(letters == "+" ? 0 : 1.8)
            }
        }
        .foregroundStyle(.white)
        .offset(y: letters.isEmpty || letters == "+" ? 0 : -1)
        .frame(width: size, height: size)
        .background(Circle().fill(down ? Color(white: 0.45) : Color(white: 0.125)))   // theme: ok, Phone's key grey
        .animation(down ? nil : .easeOut(duration: 0.45), value: down)
        .overlay(TouchCatcher(down: {
            down = true
            press()
            if let hold {
                let w = DispatchWorkItem { hold() }
                holdWork = w
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.6, execute: w)
            }
        }, up: { down = false; holdWork?.cancel(); holdWork = nil }))
        .accessibilityElement()
        .accessibilityLabel(Text(verbatim: digit))
        .accessibilityAddTraits(.isButton)
        .accessibilityAction { press() }
    }
}

/// A contact for the typed digits: its number contains them, or its name spells them on the keys (T9).
struct KeypadMatch: Identifiable, Hashable {
    let id: String
    let name: String
    let number: String
    let photo: String?

    private static let t9: [Character: Character] = {
        var m: [Character: Character] = [:]
        for (d, ls) in [("2", "abc"), ("3", "def"), ("4", "ghi"), ("5", "jkl"), ("6", "mno"), ("7", "pqrs"), ("8", "tuv"), ("9", "wxyz")] {
            for l in ls { m[l] = Character(d) }
        }
        return m
    }()

    /// "0912…" for an Iranian number written "+98 912…" (what the owner types).
    static func local(_ n: String) -> String {
        let d = PhoneNumber.digits(n).filter(\.isNumber)
        if d.hasPrefix("98") && d.count == 12 { return "0" + d.dropFirst(2) }
        if d.hasPrefix("0098") { return "0" + d.dropFirst(4) }
        return d
    }

    /// Each contact's name, T9 words and local numbers, worked out once per contact list (not on every key press:
    /// holding delete re-ran this for every contact each step, owner 2026-12-13 "delete is slow").
    struct Entry { let id: Int64; let name: String; let t9: [String]; let phones: [(n: String, local: String, key: String)]; let photo: String?; let starred: Bool }
    @MainActor private static var cache: (key: String, entries: [Entry])?

    @MainActor static func index(_ model: AppModel) -> [Entry] {
        let contacts = model.data.contacts
        let key = "\(model.data.contactsVersion)|\(contacts.count)|\(contacts.first?.id ?? 0)|\(contacts.last?.id ?? 0)"
        if let c = cache, c.key == key { return c.entries }
        let entries = contacts.map { c -> Entry in
            let name = model.name(for: c.phones.first?.n ?? "") ?? c.name
            let words = name.lowercased().split(separator: " ")
                .filter { w in w.allSatisfy { Self.t9[$0] != nil } }
                .map { w in String(w.compactMap { Self.t9[$0] }) }
            return Entry(id: c.id, name: name, t9: words, phones: c.phones.map { ($0.n, local($0.n), PhoneNumber.matchKey($0.n)) },
                         photo: c.photo, starred: c.starred)
        }
        cache = (key, entries)
        return entries
    }

    @MainActor static func find(_ typed: String, model: AppModel, counts: [String: Int]) -> [KeypadMatch] {
        let t = typed.filter(\.isNumber)
        guard t.count >= 2, t.count == typed.count else { return [] }
        // Scores only; the match itself (and its photo lookup) is made for the kept ones ("09" hits every contact).
        var out: [(e: Entry, n: String, local: String, score: Int)] = []
        for e in index(model) {
            let nameHit = e.t9.contains { $0.hasPrefix(t) }
            for p in e.phones {
                var score = 0
                if p.local.hasPrefix(t) { score = 300 } else if p.local.contains(t) { score = 200 } else if nameHit { score = 100 }
                guard score > 0 else { continue }
                score += min(99, counts[p.key] ?? 0) + (e.starred ? 50 : 0)
                out.append((e, p.n, p.local, score))
            }
        }
        var seen = Set<String>()
        return out.sorted { $0.score > $1.score || ($0.score == $1.score && $0.e.name < $1.e.name) }
            .filter { seen.insert($0.local).inserted }
            .prefix(200)
            .map { KeypadMatch(id: "\($0.e.id)-\($0.n)", name: $0.e.name, number: $0.local, photo: $0.e.photo ?? model.photo(for: $0.n)) }
    }

    /// The number with the typed digits white and the rest grey, like Phone.
    static func highlighted(_ number: String, typed: String) -> Text {
        guard let r = number.range(of: typed.filter(\.isNumber)) else { return Text(verbatim: number).foregroundColor(.gray) }
        return Text(verbatim: String(number[..<r.lowerBound])).foregroundColor(.gray)
            + Text(verbatim: String(number[r])).foregroundColor(.white)
            + Text(verbatim: String(number[r.upperBound...])).foregroundColor(.gray)
    }
}

/// Every contact for the typed digits ("N More Results").
struct KeypadMatchList: View {
    let matches: [KeypadMatch]
    let pick: (KeypadMatch) -> Void

    var body: some View {
        NavigationStack {
            List(matches) { m in
                Button { pick(m) } label: {
                    HStack(spacing: 12) {
                        Avatar(name: m.name, photo: m.photo, size: 40)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(verbatim: m.name).font(.system(size: 17, weight: .semibold)).foregroundStyle(.primary)
                            Text(verbatim: m.number).font(.subheadline).foregroundStyle(.secondary).environment(\.layoutDirection, .leftToRight)
                        }
                    }
                }
            }
            .listStyle(.plain)
            .navigationTitle("Results")
            .navigationBarTitleDisplayMode(.inline)
        }
    }
}

/// Touch-down and touch-up straight from UIKit, for the Keypad's keys. A SwiftUI drag gesture there waited on the
/// window's other recognizers (the edge back swipe) and the redraw, so fast dialing stalled, then typed the digits in a
/// burst (owner, 2026-12-13).
struct TouchCatcher: UIViewRepresentable {
    var down: () -> Void
    var up: () -> Void

    func makeUIView(context: Context) -> Catcher {
        let v = Catcher()
        v.backgroundColor = .clear
        v.isMultipleTouchEnabled = false
        v.down = down; v.up = up
        return v
    }
    func updateUIView(_ v: Catcher, context: Context) { v.down = down; v.up = up }

    final class Catcher: UIView {
        var down: () -> Void = {}
        var up: () -> Void = {}
        private var active = false
        override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
            guard !active else { return }
            active = true
            down()
        }
        override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) { finish() }
        override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) { finish() }
        private func finish() { if active { active = false; up() } }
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

/// Phone's delete key: a tap deletes one digit (with its click); held, it waits a moment, then deletes digit by digit,
/// very fast, with no animation (like the iPhone).
struct DeleteKey: View {
    @Binding var number: String
    var size: CGFloat = 87
    @State private var pressed = false
    @State private var hold = 0

    var body: some View {
        Image(systemName: "delete.left.fill")
            .font(.system(size: size * 0.3))
            .foregroundStyle(pressed ? Color(white: 0.85) : Color(white: 0.55))
            .frame(width: size, height: size)
            .overlay(TouchCatcher(down: {
                pressed = true
                hold += 1
                deleteOne()
                repeatDelete(hold, after: 0.1, step: 0)   // owner: the wait before repeating was too long
            }, up: { pressed = false; hold += 1 }))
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
        var t = Transaction(); t.disablesAnimations = true
        withTransaction(t) { number.removeLast() }
    }

    private func repeatDelete(_ id: Int, after delay: Double, step: Int) {
        DispatchQueue.main.asyncAfter(deadline: .now() + delay) {
            guard id == hold, pressed, !number.isEmpty else { return }
            deleteOne()
            repeatDelete(id, after: step < 1 ? 0.05 : 0.03, step: step + 1)   // owner: holding was too slow
        }
    }
}
