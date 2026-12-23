import Contacts
import Perception
import SwiftUI
import UIKit
import TetherCore

struct ContactsView: View {
    @Environment(\.appModel) private var model
    @State private var search = ""
    @State private var adding = false
    @State private var importing = false
    @State private var editMode: EditMode = .inactive
    @State private var selection: Set<Int64> = []
    /// Contacts waiting for "Delete" to be confirmed (one from its menu, or the selected ones).
    @State private var deleting: [Contact] = []

    private var selecting: Bool { editMode.isEditing }

    private func startSelecting(_ first: Int64? = nil) {
        hideKeyboard()
        selection = first.map { [$0] } ?? []
        withAnimation { editMode = .active }
    }

    private func finishSelecting() {
        selection = []
        withAnimation { editMode = .inactive }
    }

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        let sections = self.sections
        NavigationStack {
          ScrollViewReader { proxy in
            List(selection: selecting ? $selection : nil) {
                // Favourites first, as in the Phone app (the Android phone's starred contacts).
                if search.isEmpty && !selecting && !model.favourites.isEmpty {
                    Section("Favourites") {
                        ForEach(model.favourites) { c in FavouriteRow(contact: c) }
                    }
                }
                // Twin: A, B, C… sections like the iPhone's Contacts.
                ForEach(sections, id: \.key) { sec in
                    Section {
                        ForEach(sec.contacts) { c in
                            ContactRow(contact: c, select: { startSelecting(c.id) }, delete: { deleting = [c] }).tag(c.id)
                        }
                    } header: { Text(sec.key).id("sec.\(sec.key)") }
                }
                // Room under the last contact so it scrolls clear of the tab bar (owner, 2026-12-13: it stayed under it).
                Color.clear.frame(height: 84)
                    .listRowSeparator(.hidden).listRowBackground(Color.clear).listRowInsets(EdgeInsets())
                    .accessibilityHidden(true)
            }
            .overlay(alignment: .trailing) {
                if search.isEmpty && !selecting && sections.count > 1 {
                    // Like the iPhone: always # and A–Z; a letter with no contacts goes to the next one there is. The
                    // Persian sections have titles but no index letters (owner, 2026-12-13).
                    SectionIndex(keys: ContactsView.indexKeys) { key in
                        if let k = ContactsView.target(for: key, in: sections.map(\.key)) { proxy.scrollTo("sec.\(k)", anchor: .top) }
                    }
                }
            }
          }
            .listStyle(.plain)
            .environment(\.editMode, $editMode)
            .animation(.easeInOut(duration: 0.22), value: search)
            .accessibilityIdentifier("contacts.list")
            .overlay {
                if model.data.contacts.isEmpty { EmptyStateView("No contacts", systemImage: "person.crop.circle") }
            }
            .searchable(text: $search, placement: .navigationBarDrawer(displayMode: .always), prompt: Text("Search contacts"))
            .scrollDismissesKeyboard(.immediately)
            .refreshable { model.requestSync() }
            .navigationTitle("Contacts")
            .confirmationDialog(deleting.count == 1 ? deleting[0].name : "\(deleting.count) Contacts",
                                isPresented: Binding(get: { !deleting.isEmpty }, set: { if !$0 { deleting = [] } }), titleVisibility: .visible) {
                Button(deleting.count == 1 ? "Delete Contact" : "Delete \(deleting.count) Contacts", role: .destructive) {
                    model.deleteContacts(deleting.map(\.id))
                    deleting = []
                    finishSelecting()
                }
            } message: {
                Text("This contact will be deleted from your Android phone.")
            }
            .toolbar(.hidden, for: .tabBar)
            .onChangeCompat(of: selecting) { on in Router.shared.selectingIn = on ? .contacts : nil }
            // A row left half swiped open stays open in the background: close it when the tab is left.
            .onChangeCompat(of: Router.shared.tab) { t in if t != .contacts && !selecting { SwipeReset.run($editMode) } }
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    if selecting {
                        Button("Done") { finishSelecting() }.fontWeight(.semibold)
                    } else {
                        Button("Select") { startSelecting() }.disabled(model.data.contacts.isEmpty)
                    }
                }
                ToolbarItemGroup(placement: .bottomBar) {
                    if selecting {
                        Button { ContactShare.present(model.data.contacts.filter { selection.contains($0.id) }) } label: {
                            Image(systemName: "square.and.arrow.up")
                        }
                        .disabled(selection.isEmpty)
                        Spacer()
                        Text("\(selection.count) Selected").font(.subheadline).foregroundStyle(.secondary)
                        Spacer()
                        Button("Delete", role: .destructive) { deleting = model.data.contacts.filter { selection.contains($0.id) } }
                            .disabled(selection.isEmpty || !model.linkState.isConnected)
                    }
                }
                ToolbarItem(placement: .navigationBarTrailing) {
                    Menu {
                        Button { hideKeyboard(); adding = true } label: { Label("New contact", systemImage: "person.badge.plus") }
                        Button { hideKeyboard(); importing = true } label: { Label("Import from iPhone", systemImage: "square.and.arrow.down") }
                    } label: { Image(systemName: "plus").accessibilityLabel(Text("Add")) }
                    .disabled(!model.linkState.isConnected)
                    .accessibilityIdentifier("contacts.add")
                }
            }
            .sheet(isPresented: $adding) { AddContactView().environment(\.appModel, AppModel.shared).environment(\.router, Router.shared) }
            .sheet(isPresented: $importing) { ContactImportView().environment(\.appModel, AppModel.shared).environment(\.router, Router.shared) }
            #if DEBUG
            .onAppear { if ProcessInfo.processInfo.arguments.contains("-TetherDemoImport") { importing = true } }   // screenshots
            #endif
        }
    }

    typealias ContactSection = (key: String, contacts: [Contact])
    /// The unfiltered sections, grouped once per change of the contacts (they were grouped and sorted three times per redraw).
    @MainActor private static var cache: (rev: Int, list: [ContactSection])?

    /// Contacts grouped like the iPhone's: # (digits, symbols, emoji) first, then A–Z, then one section per Persian
    /// letter (ا ب پ …, sorted the Persian way; owner 2026-12-13: titled, but not in the index on the right).
    private var sections: [ContactSection] {
        let contacts = filtered
        if search.isEmpty, let c = ContactsView.cache, c.rev == model.contactsRev { return c.list }
        let groups = Dictionary(grouping: contacts) { ContactsView.sectionKey($0.name) }
        let fa = Locale(identifier: "fa")
        let list = groups.keys.sorted(by: ContactsView.keyOrder).map { k -> ContactSection in
            let sorted = groups[k]!.sorted { a, b in
                !ContactsView.isLatinKey(k)
                    ? a.name.compare(b.name, options: [.caseInsensitive], range: nil, locale: fa) == .orderedAscending
                    : a.name.localizedCaseInsensitiveCompare(b.name) == .orderedAscending
            }
            return (key: k, contacts: sorted)
        }
        if search.isEmpty { ContactsView.cache = (model.contactsRev, list) }
        return list
    }

    static let indexKeys: [String] = ["#"] + (65...90).compactMap { UnicodeScalar($0).map { String($0) } }
    /// The Persian alphabet, in order.
    static let persianLetters: [Character] = Array("ابپتثجچحخدذرزژسشصضطظعغفقکگلمنوهی")

    static func isLatinKey(_ k: String) -> Bool {
        k.count == 1 && (k.unicodeScalars.first.map { $0.value >= 65 && $0.value <= 90 } ?? false)
    }

    static func sectionKey(_ name: String) -> String {
        guard let ch = name.trimmingCharacters(in: .whitespaces).first else { return "#" }
        guard ch.isLetter else { return "#" }
        let s = String(ch).folding(options: [.diacriticInsensitive, .caseInsensitive], locale: Locale(identifier: "en")).uppercased()
        if isLatinKey(s) { return s }
        switch ch {   // Arabic forms of the same letters
        case "آ", "أ", "إ", "ٱ": return "ا"
        case "ي", "ى", "ئ": return "ی"
        case "ك": return "ک"
        case "ة", "ۀ": return "ه"
        case "ؤ": return "و"
        default: return String(ch)
        }
    }

    static func keyOrder(_ a: String, _ b: String) -> Bool {
        func rank(_ k: String) -> (Int, Int) {
            if k == "#" { return (0, 0) }
            if isLatinKey(k) { return (1, Int(k.unicodeScalars.first!.value)) }
            if let c = k.first, let i = persianLetters.firstIndex(of: c) { return (2, i) }
            return (3, 0)
        }
        let ra = rank(a), rb = rank(b)
        return ra != rb ? ra < rb : a < b
    }

    /// The section an index letter goes to: that letter, else the next one there is.
    static func target(for key: String, in keys: [String]) -> String? {
        keys.first { !keyOrder($0, key) } ?? keys.last
    }

    private var filtered: [Contact] {
        guard !search.isEmpty else { return model.data.contacts }
        return model.data.contacts.filter { c in
            SearchText.matches(search, names: [c.name] + c.emails, numbers: c.phones.map(\.n))
        }
    }
}

/// One contact: tap for details, swipe right to call, swipe left to message (like the iPhone's Contacts and Phone).
struct ContactRow: View {
    @Environment(\.appModel) private var model
    let contact: Contact
    var select: () -> Void = {}
    var delete: () -> Void = {}

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        NavigationLink {
            ContactDetailView(contact: contact)
        } label: {
            HStack(spacing: 12) {
                Avatar(name: contact.name, photo: contact.photo, size: 45)
                Text(verbatim: contact.name).font(.system(size: 17, weight: .semibold)).lineLimit(1)
                if contact.starred { Image(systemName: "star.fill").font(.caption2).foregroundStyle(.yellow) }
            }
            .padding(.vertical, 4)
        }
        .accessibilityIdentifier("contact.\(contact.id)")
        .contextMenu {
            if let p = contact.phones.first {
                Button { model.call(p.n, rememberedFor: p.n) } label: { Label("Call", systemImage: "phone") }
                Button { message(p.n) } label: { Label("Message", systemImage: "message") }
                ChatAppMenuItems(number: p.n)
                Button { UIPasteboard.general.string = p.n } label: { Label("Copy Number", systemImage: "doc.on.doc") }
            }
            Button { ContactShare.present([contact]) } label: { Label("Share Contact", systemImage: "square.and.arrow.up") }
            Button(action: select) { Label("Select", systemImage: "checkmark.circle") }
            Button(role: .destructive, action: delete) { Label("Delete Contact", systemImage: "trash") }
                .disabled(!model.linkState.isConnected)
        }
        .swipeActions(edge: .leading, allowsFullSwipe: true) {
            if let p = contact.phones.first {
                Button {
                    UIImpactFeedbackGenerator(style: .medium).impactOccurred()
                    model.call(p.n, rememberedFor: p.n)
                } label: { Label("Call", systemImage: "phone.fill") }.tint(.green)
            }
        }
        // Owner, 2026-12-13: swipe right calls, swipe left opens Messages.
        .swipeActions(edge: .trailing, allowsFullSwipe: true) {
            if let p = contact.phones.first {
                Button { message(p.n) } label: { Label("Message", systemImage: "message.fill") }.tint(.blue)
            }
        }
    }

    private func message(_ n: String) {
        if let t = model.thread(for: n) { Router.shared.open(thread: t) } else { Router.shared.compose(to: n) }
    }
}

/// The A–Z strip on the right edge: tap or slide a finger along it to jump to a letter.
struct SectionIndex: View {
    let keys: [String]
    let jump: (String) -> Void
    @State private var last: String?

    var body: some View {
        GeometryReader { geo in
            VStack(spacing: 0) {
                ForEach(keys, id: \.self) { k in
                    Text(k).font(.system(size: 11, weight: .semibold)).foregroundStyle(Color.accentColor)
                        .frame(width: 18, height: min(16, geo.size.height / CGFloat(max(keys.count, 1))))
                }
            }
            .frame(maxHeight: .infinity)
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: 0).onChanged { g in
                // Rows are min(16, height/count) tall and centred vertically.
                let step = min(16, geo.size.height / CGFloat(keys.count))
                let y = g.location.y - (geo.size.height - step * CGFloat(keys.count)) / 2
                let i = max(0, min(keys.count - 1, Int(y / step)))
                if keys[i] != last {
                    last = keys[i]
                    UISelectionFeedbackGenerator().selectionChanged()
                    jump(keys[i])
                }
            }.onEnded { _ in last = nil })
        }
        .frame(width: 22)
        .padding(.trailing, 2)
        .accessibilityHidden(true)
    }
}

/// A favourite: tap to call (its first number, on the SIM Link › SIM for calls picks), ⓘ for the contact.
struct FavouriteRow: View {
    @Environment(\.appModel) private var model
    let contact: Contact

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        HStack(spacing: 12) {
            HStack(spacing: 12) {
                Avatar(name: contact.name, photo: contact.photo, size: 36)
                VStack(alignment: .leading, spacing: 1) {
                    Text(contact.name)
                    if let p = contact.phones.first {
                        Text(LocalizedStringKey(p.type.capitalized)).font(.caption).foregroundStyle(.secondary)
                    }
                }
                Spacer()
            }
            .contentShape(Rectangle())
            .onTapGesture {
                if let p = contact.phones.first { model.call(p.n, rememberedFor: p.n) }
            }
            NavigationLink { ContactDetailView(contact: contact) } label: { Image(systemName: "info.circle") }
                .buttonStyle(.borderless).fixedSize()
                .accessibilityIdentifier("favourite.info.\(contact.id)")
        }
        .swipeActions {
            Button { model.setStarred(contact.id, false) } label: { Label("Remove", systemImage: "star.slash") }.tint(.orange)
        }
    }
}

struct ContactDetailView: View {
    @Environment(\.appModel) private var model
    /// The contact as it was when the row was tapped; the live copy follows edits and re-syncs.
    let original: Contact
    /// Calls with this contact, when opened from Recents.
    let history: [CallEntry]
    @State private var editing = false
    @State private var confirmBlock = false
    /// The owner's own iPhone contact with these numbers: its name, photo and details win.
    @State private var card: CNContact?
    @State private var fullCard: CNContact?

    init(contact: Contact, history: [CallEntry] = []) { original = contact; self.history = history }
    private var contact: Contact { model.data.contacts.first { $0.id == original.id } ?? original }

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        // iOS 26 contact poster: a soft gradient, a big glassy avatar, the name, four round buttons and translucent cards.
        List {
            Section {
                VStack(spacing: 14) {
                    PosterAvatar(name: title, photo: card?.thumbnailImageData?.base64EncodedString() ?? contact.photo, size: 224)
                    Text(verbatim: title).font(.system(size: 24, weight: .bold)).foregroundStyle(.white)
                        .multilineTextAlignment(.center)
                    if let sub = subtitle { Text(verbatim: sub).font(.subheadline).foregroundStyle(.white.opacity(0.7)) }
                    HStack(spacing: 8) {
                        PosterButton(icon: "message.fill", label: "Message", enabled: first != nil) { if let first { openThread(first) } }
                        PosterButton(icon: "phone.fill", label: "Call", enabled: first != nil && model.linkState.isConnected) {
                            if let first { model.call(first, rememberedFor: first) }
                        }
                        PosterButton(icon: "video.fill", label: "FaceTime", enabled: first != nil) {
                            if let first, let u = URL(string: "facetime://" + PhoneNumber.digits(first)) { UIApplication.shared.open(u) }
                        }
                        PosterButton(icon: "envelope.fill", label: "Mail", enabled: !emails.isEmpty) {
                            if let e = emails.first, let u = URL(string: "mailto:" + e) { UIApplication.shared.open(u) }
                        }
                    }
                    .padding(.top, 2)
                    ChatAppButtons(phones: contact.phones)
                }
                .frame(maxWidth: .infinity)
                .listRowBackground(Color.clear)
                .listRowInsets(EdgeInsets(top: 0, leading: 0, bottom: 6, trailing: 0))
            }
            CallHistorySection(history: history)
            Section {
                ForEach(contact.phones, id: \.self) { p in
                    Button { model.call(p.n, rememberedFor: p.n) } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Group {
                                    if let label = p.label, !label.trimmingCharacters(in: .whitespaces).isEmpty { Text(verbatim: label) }
                                    else { Text(LocalizedStringKey(p.type.lowercased())) }
                                }
                                .font(.system(size: 15))
                                Text(model.formatted(p.n)).font(.system(size: 17)).environment(\.layoutDirection, .leftToRight)
                            }
                            Spacer()
                            Image(systemName: "phone.fill").font(.system(size: 15)).accessibilityLabel(Text("Call"))
                        }
                        .foregroundStyle(.white)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .contextMenu {
                        Button { model.call(p.n, rememberedFor: p.n) } label: { Label("Call", systemImage: "phone") }
                        Button { openThread(p.n) } label: { Label("Message", systemImage: "message") }
                        ChatAppMenuItems(number: p.n)
                        Button { UIPasteboard.general.string = p.n } label: { Label("Copy", systemImage: "doc.on.doc") }
                    }
                    .listRowBackground(Poster.card)
                }
            }
            .listRowSeparatorTint(.white.opacity(0.15))
            if !emails.isEmpty {
                Section {
                    ForEach(emails, id: \.self) { e in
                        Button { if let u = URL(string: "mailto:" + e) { UIApplication.shared.open(u) } } label: {
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text("email").font(.system(size: 15))
                                    Text(verbatim: e).font(.system(size: 17))
                                }
                                Spacer()
                                Image(systemName: "envelope.fill").font(.system(size: 14))
                            }
                            .foregroundStyle(.white).contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .listRowBackground(Poster.card)
                    }
                }
                .listRowSeparatorTint(.white.opacity(0.15))
            }
            if let card { iPhoneDetails(card) }
            Section {
                Button("Share Contact") { ContactShare.present([contact]) }.foregroundStyle(.white).listRowBackground(Poster.card)
                if card != nil {
                    Button("Show iPhone Contact") { if let id = card?.identifier { fullCard = IPhoneCard.full(id) } }
                        .foregroundStyle(.white).listRowBackground(Poster.card)
                }
            }
            .listRowSeparatorTint(.white.opacity(0.15))
            if !contact.phones.isEmpty {
                Section {
                    // Like Contacts: one row for the whole contact (all of its numbers).
                    let blocked = contact.phones.contains { model.isBlocked($0.n) }
                    Button(role: blocked ? nil : .destructive) {
                        if blocked { for p in contact.phones where model.isBlocked(p.n) { model.setBlocked(p.n, false) } }
                        else { confirmBlock = true }
                    } label: {
                        Text(blocked ? "Unblock this Caller" : "Block this Caller").foregroundStyle(blocked ? Color.white : .red)
                    }
                    .disabled(!model.linkState.isConnected)
                    .accessibilityIdentifier("contact.block")
                    .listRowBackground(Poster.card)
                }
            }
        }
        .scrollContentBackground(.hidden)
        .background(Poster.gradient.ignoresSafeArea())
        .environment(\.colorScheme, .dark)
        .accessibilityIdentifier("contact.detail")
        .confirmationDialog(contact.name, isPresented: $confirmBlock, titleVisibility: .visible) {
            Button("Block Contact", role: .destructive) { for p in contact.phones { model.setBlocked(p.n, true) } }
        } message: {
            Text("You will not receive phone calls or messages from people on the block list.")
        }
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button { model.setStarred(contact.id, !contact.starred) } label: {
                    Image(systemName: contact.starred ? "star.fill" : "star").foregroundStyle(contact.starred ? .yellow : .accentColor)
                }
                .accessibilityLabel(Text(contact.starred ? "Remove from Favourites" : "Add to Favourites"))
                .disabled(!model.linkState.isConnected)
                .accessibilityIdentifier("contact.star")
            }
            ToolbarItem(placement: .navigationBarTrailing) {
                Button("Edit") { editing = true }.disabled(!model.linkState.isConnected)
                    .accessibilityIdentifier("contact.edit")
            }
        }
        .sheet(isPresented: $editing) {
            EditContactView(contact: contact).environment(\.appModel, AppModel.shared).environment(\.router, Router.shared)
        }
        .sheet(isPresented: Binding(get: { fullCard != nil }, set: { if !$0 { fullCard = nil } })) {
            if let fullCard { IPhoneContactCard(contact: fullCard).ignoresSafeArea() }
        }
        .task(id: contact.phones.map(\.n)) { card = await IPhoneCard.find(numbers: contact.phones.map(\.n)) }
    }

    /// The name of the row that was tapped. An iPhone contact with the same number (another name) only lends its photo
    /// and details: "Parsa مداد رنگی" opened as "Parsa" before (owner, 2026-12-12).
    private var title: String { contact.name.isEmpty ? (card.flatMap { CNContactFormatter.string(from: $0, style: .fullName) } ?? "") : contact.name }
    private var first: String? { contact.phones.first?.n }

    private var subtitle: String? {
        guard let card else { return nil }
        let s = [card.jobTitle, card.organizationName].filter { !$0.isEmpty }.joined(separator: " · ")
        return s.isEmpty ? nil : s
    }

    /// Android's emails plus any only the iPhone contact has.
    private var emails: [String] {
        let more = (card?.emailAddresses ?? []).map { $0.value as String }
        return contact.emails + more.filter { m in !contact.emails.contains { $0.caseInsensitiveCompare(m) == .orderedSame } }
    }

    @ViewBuilder private func iPhoneDetails(_ c: CNContact) -> some View {
        let addresses = c.postalAddresses.map { CNPostalAddressFormatter.string(from: $0.value, style: .mailingAddress) }
        let urls = c.urlAddresses.map { $0.value as String }
        let bday = c.birthday.flatMap(Self.birthday)
        if bday != nil || !addresses.isEmpty || !urls.isEmpty {
            Section {
                Group {
                if let bday {
                    VStack(alignment: .leading) { Text("Birthday").font(.caption).foregroundStyle(.secondary); Text(bday) }
                }
                ForEach(addresses, id: \.self) { a in
                    VStack(alignment: .leading) { Text("Address").font(.caption).foregroundStyle(.secondary); Text(a) }
                }
                ForEach(urls, id: \.self) { u in
                    VStack(alignment: .leading) {
                        Text("Website").font(.caption).foregroundStyle(.secondary)
                        if let url = URL(string: u.contains("://") ? u : "https://" + u) { Link(u, destination: url) } else { Text(u) }
                    }
                }
                }
                .listRowBackground(Poster.card)
            }
        }
    }

    private static func birthday(_ d: DateComponents) -> String? {
        var c = d
        let noYear = c.year == nil
        if noYear { c.year = 2000 }
        guard let date = Calendar(identifier: .gregorian).date(from: c) else { return nil }
        let f = DateFormatter()
        f.setLocalizedDateFormatFromTemplate(noYear ? "MMMMd" : "yMMMMd")
        return f.string(from: date)
    }

    private func openThread(_ number: String) {
        if let t = model.thread(for: number) {
            Router.shared.open(thread: t)
        } else {
            Router.shared.compose(to: number)   // no conversation yet: a new message to this number
        }
    }
}

struct AddContactView: View {
    @Environment(\.appModel) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var phone: String
    @State private var type = "mobile"
    @State private var email = ""

    init(phone: String = "") { _phone = State(initialValue: phone) }

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        NavigationStack {
            Form {
                Section { TextField("Name", text: $name) }
                Section {
                    TextField("Phone", text: $phone).keyboardType(.phonePad)
                    Picker("Type", selection: $type) {
                        Text("Mobile").tag("mobile"); Text("Home").tag("home"); Text("Work").tag("work"); Text("Other").tag("other")
                    }
                    TextField("Email", text: $email).keyboardType(.emailAddress).textInputAutocapitalization(.never)
                }
                Section { Text("The contact is saved on your Android phone.").font(.footnote).foregroundStyle(.secondary) }
            }
            .scrollDismissesKeyboard(.interactively)
            .keyboardDoneButton()
            .navigationTitle("New contact")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") {
                        model.addContact(name: name, phones: phone.isEmpty ? [] : [Phone(n: phone, type: type)],
                                         emails: email.isEmpty ? [] : [email])
                        dismiss()
                    }
                    .disabled(name.isEmpty || (phone.isEmpty && email.isEmpty))
                }
            }
        }
    }
}

/// Edit an existing contact, laid out like the iOS Contacts editor: name, then phone and e-mail rows that
/// can be added, retyped and removed. Saving rewrites the contact on the Android phone.
struct EditContactView: View {
    @Environment(\.appModel) private var model
    @Environment(\.dismiss) private var dismiss
    let contact: Contact

    /// `label`: the number's custom kind from the Android phone ("Satellite"); kept unless another kind is picked.
    struct PhoneRow: Identifiable { let id = UUID(); var number: String; var type: String; var label: String? = nil }
    private struct EmailRow: Identifiable { let id = UUID(); var address: String }
    @State private var name = ""
    @State private var phones: [PhoneRow] = []
    @State private var emails: [EmailRow] = []
    private let types = ["mobile", "home", "work", "main", "other"]

    /// Picker tag for "keep the custom kind" (never sent: it goes out as type "other" with the label).
    static let custom = "custom"

    /// What the Android phone stores: a kept custom kind is sent with its label; picking a standard kind for a
    /// custom one sends an empty label (clears it); otherwise no label (protocol §5 contact.update).
    static func phone(from row: PhoneRow) -> Phone {
        let n = row.number.trimmingCharacters(in: .whitespaces)
        if row.type == custom, let label = row.label { return Phone(n: n, type: "other", label: label) }
        return Phone(n: n, type: row.type, label: row.label != nil ? "" : nil)
    }

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        NavigationStack {
            Form {
                Section {
                    HStack { Spacer(); Avatar(name: name.isEmpty ? contact.name : name, photo: contact.photo, size: 80); Spacer() }
                        .listRowBackground(Color.clear)
                    TextField("Name", text: $name)
                }
                Section {
                    ForEach($phones) { $p in
                        HStack {
                            Picker("", selection: $p.type) {
                                if let label = p.label { Text(verbatim: label).tag(Self.custom) }
                                ForEach(types, id: \.self) { Text(LocalizedStringKey($0.capitalized)).tag($0) }
                            }
                            .labelsHidden().fixedSize()
                            TextField("Phone", text: $p.number).keyboardType(.phonePad)
                                .environment(\.layoutDirection, .leftToRight)
                        }
                    }
                    .onDelete { phones.remove(atOffsets: $0) }
                    Button { phones.append(PhoneRow(number: "", type: "mobile")) } label: {
                        Label("Add phone", systemImage: "plus.circle.fill")
                    }
                }
                Section {
                    ForEach($emails) { $e in
                        TextField("Email", text: $e.address).keyboardType(.emailAddress).textInputAutocapitalization(.never)
                    }
                    .onDelete { emails.remove(atOffsets: $0) }
                    Button { emails.append(EmailRow(address: "")) } label: {
                        Label("Add email", systemImage: "plus.circle.fill")
                    }
                }
                Section { Text("Changes are saved on your Android phone.").font(.footnote).foregroundStyle(.secondary) }
            }
            .scrollDismissesKeyboard(.interactively)
            .keyboardDoneButton()
            .navigationTitle("Edit contact")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") {
                        let ps = phones.map { Self.phone(from: $0) }.filter { !$0.n.isEmpty }
                        let es = emails.map { $0.address.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
                        model.updateContact(id: contact.id, name: name.trimmingCharacters(in: .whitespaces), phones: ps, emails: es)
                        dismiss()
                    }
                    .disabled(name.trimmingCharacters(in: .whitespaces).isEmpty || !model.linkState.isConnected)
                }
            }
            .onAppear {
                name = contact.name
                phones = contact.phones.map { p in
                    let label = p.label.flatMap { $0.trimmingCharacters(in: .whitespaces).isEmpty ? nil : $0 }
                    return PhoneRow(number: p.n, type: label != nil ? Self.custom : (types.contains(p.type) ? p.type : "other"), label: label)
                }
                emails = contact.emails.map { EmailRow(address: $0) }
            }
        }
    }
}

/// iOS 26 contact poster colours (owner's screenshot, 2026-12-12).
enum Poster {
    static let gradient = LinearGradient(colors: [Color(red: 0.43, green: 0.46, blue: 0.57), Color(red: 0.29, green: 0.25, blue: 0.44),
                                                  Color(red: 0.19, green: 0.14, blue: 0.30)],   // theme: ok, contact poster
                                         startPoint: .top, endPoint: .bottom)
    static let card = Color(red: 0.29, green: 0.23, blue: 0.45).opacity(0.8)   // theme: ok, contact poster card
    static let button = Color(red: 0.38, green: 0.31, blue: 0.56)   // theme: ok, contact poster button
}

/// The poster's big avatar: a photo, or large initials on frosted glass with a light rim.
struct PosterAvatar: View {
    let name: String
    let photo: String?
    let size: CGFloat

    var body: some View {
        Group {
            if let photo, let img = PhotoCache.image(photo) {
                Image(uiImage: img).resizable().scaledToFill()
            } else {
                ZStack {
                    Circle().fill(.white.opacity(0.1))
                    if let t = AvatarImage.initials(name) {
                        Text(verbatim: t).font(.system(size: size * 0.42, weight: .regular)).foregroundStyle(.white)
                    } else {
                        Image(systemName: "person.fill").font(.system(size: size * 0.45)).foregroundStyle(.white)
                    }
                }
            }
        }
        .frame(width: size, height: size)
        .clipShape(Circle())
        .overlay(Circle().strokeBorder(LinearGradient(colors: [.white.opacity(0.55), .white.opacity(0.08), .white.opacity(0.3)],
                                                      startPoint: .top, endPoint: .bottom), lineWidth: 1.5))
        .shadow(color: .black.opacity(0.18), radius: 14, y: 6)
    }
}

/// One of the poster's round buttons (message, call, video, mail).
struct PosterButton: View {
    let icon: String
    let label: LocalizedStringKey
    var enabled = true
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(systemName: icon).font(.system(size: 22, weight: .medium)).foregroundStyle(.white)
                .frame(width: 62, height: 62)
                .background(Poster.button, in: Circle())
                .overlay(Circle().strokeBorder(.white.opacity(0.12), lineWidth: 1))
        }
        .buttonStyle(PressScale())
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.45)
        .accessibilityLabel(Text(label))
    }
}
