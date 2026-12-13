import Perception
import SwiftUI
import TetherCore

/// The Search tab (iOS 18+, Phone-style separate Search button): contacts, calls and messages in one place.
struct SearchView: View {
    @Environment(\.appModel) private var model
    @State private var query = ""
    @FocusState private var focused: Bool

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        let q = query.trimmingCharacters(in: .whitespaces)
        let digits = q.filter(\.isNumber)
        NavigationStack {
            List {
                if q.isEmpty {
                    let favs = model.data.contacts.filter(\.starred).prefix(8)
                    if !favs.isEmpty {
                        Section("Favourites") { ForEach(Array(favs)) { contactRow($0) } }
                    }
                    let recent = uniqueCalls(model.data.recents.prefix(60)).prefix(6)
                    if !recent.isEmpty {
                        Section("Recent Calls") { ForEach(recent) { callRow($0) } }
                    }
                } else {
                    let contacts = model.data.contacts.filter { match($0.name, $0.phones.map(\.n), q, digits) }.prefix(30)
                    let calls = uniqueCalls(model.data.recents.filter { match(model.name(for: $0.num) ?? $0.name ?? "", [$0.num], q, digits) }).prefix(15)
                    let threads = model.conversations.filter {
                        match(model.displayName($0.address), [$0.address], q, digits) || $0.last.body.localizedCaseInsensitiveContains(q)
                    }.prefix(20)
                    if !contacts.isEmpty { Section("Contacts") { ForEach(Array(contacts)) { contactRow($0) } } }
                    if !calls.isEmpty { Section("Calls") { ForEach(Array(calls)) { callRow($0) } } }
                    if !threads.isEmpty {
                        Section("Messages") {
                            ForEach(Array(threads)) { c in
                                NavigationLink { ThreadView(thread: c.thread) } label: {
                                    HStack(spacing: 12) {
                                        Avatar(name: model.displayName(c.address), photo: model.photo(for: c.address), size: 40)
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(verbatim: model.displayName(c.address)).font(.system(size: 17, weight: .semibold)).lineLimit(1)
                                            Text(verbatim: c.last.body).font(.subheadline).foregroundStyle(.secondary).lineLimit(2)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if contacts.isEmpty && calls.isEmpty && threads.isEmpty {
                        Text("No Results for “\(q)”").foregroundStyle(.secondary).frame(maxWidth: .infinity).listRowBackground(Color.clear)
                    }
                }
            }
            .listStyle(.insetGrouped)
            .scrollDismissesKeyboard(.immediately)
            // Our own field, pinned under the status bar: the system search field jumped up into the status bar with the
            // keyboard and took its X with it (owner, 2026-12-13: the X must stay where it is).
            .safeAreaInset(edge: .top, spacing: 0) { header }
            .toolbar(.hidden, for: .navigationBar)
        }
        // The Search button opens the keyboard at once, like Phone's (owner, 2026-12-13: it took a second tap).
        .onTabShown(.search) { focusSoon() }
        .onChangeCompat(of: Router.shared.tab) { t in if t != .search { focused = false } }
    }

    private var header: some View {
        HStack(spacing: 10) {
            HStack(spacing: 8) {
                Image(systemName: "magnifyingglass").font(.system(size: 17, weight: .medium)).foregroundStyle(.secondary)
                TextField("Contacts, calls and messages", text: $query)
                    .focused($focused)
                    .submitLabel(.search)
                    .autocorrectionDisabled()
                    .textInputAutocapitalization(.never)
                if !query.isEmpty {
                    Button { query = "" } label: {
                        Image(systemName: "xmark.circle.fill").font(.system(size: 17)).foregroundStyle(.secondary)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(Text("Clear"))
                }
            }
            .padding(.horizontal, 14)
            .frame(height: 48)
            .modifier(GlassShape(circle: false))
            // Search has no back button: the X goes back to the tab before (owner, 2026-12-13).
            Button { close() } label: {
                Image(systemName: "xmark").font(.system(size: 18, weight: .semibold)).foregroundStyle(.primary)
                    .frame(width: 48, height: 48)
                    .modifier(GlassShape(circle: true))
            }
            .buttonStyle(.plain)
            .accessibilityLabel(Text("Close"))
        }
        .padding(.horizontal, 16)
        .padding(.top, 6)
        .padding(.bottom, 8)
    }

    private func close() {
        focused = false
        query = ""
        if Router.shared.canGoBack { Router.shared.back() } else { Router.shared.tab = .recents }
    }

    private func focusSoon() {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.05) { if Router.shared.tab == .search { focused = true } }
    }

    private func contactRow(_ c: Contact) -> some View {
        NavigationLink { ContactDetailView(contact: c) } label: {
            HStack(spacing: 12) {
                Avatar(name: c.name, photo: c.photo, size: 40)
                VStack(alignment: .leading, spacing: 2) {
                    Text(verbatim: c.name).font(.system(size: 17, weight: .semibold)).lineLimit(1)
                    if let p = c.phones.first {
                        Text(model.formatted(p.n)).font(.subheadline).foregroundStyle(.secondary).environment(\.layoutDirection, .leftToRight)
                    }
                }
            }
        }
        .swipeActions(edge: .leading, allowsFullSwipe: true) { callButton(c.phones.first?.n) }
        .swipeActions(edge: .trailing, allowsFullSwipe: true) { callButton(c.phones.first?.n) }
    }

    private func callRow(_ e: CallEntry) -> some View {
        NavigationLink { RecentInfoView(entry: e) } label: {
            HStack(spacing: 12) {
                Avatar(name: model.name(for: e.num) ?? e.name ?? "", photo: model.photo(for: e.num), size: 40)
                VStack(alignment: .leading, spacing: 2) {
                    Text(verbatim: model.name(for: e.num) ?? e.name ?? model.displayName(e.num))
                        .font(.system(size: 17, weight: .semibold)).lineLimit(1)
                        .foregroundStyle(e.type == 3 || e.type == 5 ? .red : .primary)
                    Text(RecentsView.label(e.type)).font(.subheadline).foregroundStyle(.secondary)
                }
            }
        }
        .swipeActions(edge: .leading, allowsFullSwipe: true) { callButton(e.num) }
        .swipeActions(edge: .trailing, allowsFullSwipe: true) { callButton(e.num) }
    }

    @ViewBuilder private func callButton(_ n: String?) -> some View {
        if let n {
            Button {
                UIImpactFeedbackGenerator(style: .medium).impactOccurred()
                model.call(n, rememberedFor: n)
            } label: { Label("Call", systemImage: "phone.fill") }.tint(.green)
        }
    }

    private func uniqueCalls<S: Sequence>(_ s: S) -> [CallEntry] where S.Element == CallEntry {
        var seen = Set<String>()
        return s.filter { seen.insert(PhoneNumber.matchKey($0.num)).inserted }
    }

    private func match(_ name: String, _ numbers: [String], _ q: String, _ digits: String) -> Bool {
        if name.localizedCaseInsensitiveContains(q) { return true }
        guard digits.count >= 2, digits.count * 2 >= q.count else { return false }
        return numbers.contains { KeypadMatch.local($0).contains(digits) || PhoneNumber.digits($0).contains(digits) }
    }
}

/// Liquid glass on iOS 26, thin material before.
struct GlassShape: ViewModifier {
    let circle: Bool
    func body(content: Content) -> some View {
        if #available(iOS 26, *) {
            if circle { content.glassEffect(.regular.interactive(), in: Circle()) } else { content.glassEffect(.regular, in: Capsule()) }
        } else {
            if circle { content.background(.ultraThinMaterial, in: Circle()) } else { content.background(.ultraThinMaterial, in: Capsule()) }
        }
    }
}

/// A search field that can be opened from code (iOS 17+), so the Search tab starts with the keyboard up.
struct FocusedSearch: ViewModifier {
    @Binding var text: String
    @Binding var active: Bool
    let prompt: Text

    func body(content: Content) -> some View {
        if #available(iOS 17, *) {
            content.searchable(text: $text, isPresented: $active, placement: .navigationBarDrawer(displayMode: .always), prompt: prompt)
        } else {
            content.searchable(text: $text, placement: .navigationBarDrawer(displayMode: .always), prompt: prompt)
        }
    }
}

/// Recents' own search field only before iOS 18; from iOS 18 the Search tab does it (like Phone on iOS 26).
struct LegacySearch: ViewModifier {
    @Binding var text: String
    let prompt: Text

    func body(content: Content) -> some View {
        if #available(iOS 18, *) {
            content
        } else {
            content.searchable(text: $text, placement: .navigationBarDrawer(displayMode: .always), prompt: prompt)
        }
    }
}
