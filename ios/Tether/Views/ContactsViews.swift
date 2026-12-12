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
        NavigationStack {
          ScrollViewReader { proxy in
            List(selection: selecting ? $selection : nil) {
                // Favourites first, as in the Phone app (the Android phone's starred contacts).
                if search.isEmpty && !selecting && !model.favourites.isEmpty {
                    Section("Favourites") {
                        ForEach(model.favourites) { c in FavouriteRow(contact: c) }
                    }
                }
                // F register: A, B, C… sections like the iPhone's Contacts.
                ForEach(sections, id: \.key) { sec in
                    Section {
                        ForEach(sec.contacts) { c in
                            ContactRow(contact: c, select: { startSelecting(c.id) }, delete: { deleting = [c] }).tag(c.id)
                        }
                    } header: { Text(sec.key).id("sec.\(sec.key)") }
                }
            }
            .overlay(alignment: .trailing) {
                if search.isEmpty && !selecting && sections.count > 1 {
                    SectionIndex(keys: sections.map(\.key)) { key in proxy.scrollTo("sec.\(key)", anchor: .top) }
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
            .toolbar(selecting ? .hidden : .automatic, for: .tabBar)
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

    /// Contacts grouped by first letter: # (numbers, symbols, emoji) first, then A–Z, then other alphabets (Persian…).
    private var sections: [(key: String, contacts: [Contact])] {
        let groups = Dictionary(grouping: filtered) { ContactsView.sectionKey($0.name) }
        return groups.keys.sorted(by: ContactsView.keyOrder).map { k in
            (key: k, contacts: groups[k]!.sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending })
        }
    }

    static func sectionKey(_ name: String) -> String {
        guard let ch = name.trimmingCharacters(in: .whitespaces).first else { return "#" }
        let s = String(ch).folding(options: [.diacriticInsensitive, .caseInsensitive], locale: .current).uppercased()
        return ch.isLetter ? s : "#"
    }

    static func keyOrder(_ a: String, _ b: String) -> Bool {
        // F register: "#" on top: names that start with a symbol or emoji are put there on purpose.
        func rank(_ k: String) -> Int { k == "#" ? 0 : (k.unicodeScalars.first.map { $0.isASCII } ?? false) ? 1 : 2 }
        let ra = rank(a), rb = rank(b)
        return ra != rb ? ra < rb : a.localizedCompare(b) == .orderedAscending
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
                Avatar(name: contact.name, photo: contact.photo, size: 36)
                Text(contact.name)
                if contact.starred { Image(systemName: "star.fill").font(.caption2).foregroundStyle(.yellow) }
            }
        }
        .accessibilityIdentifier("contact.\(contact.id)")
        .contextMenu {
            if let p = contact.phones.first {
                Button { model.call(p.n, rememberedFor: p.n) } label: { Label("Call", systemImage: "phone") }
                Button { message(p.n) } label: { Label("Message", systemImage: "message") }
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
        .swipeActions(edge: .trailing, allowsFullSwipe: true) {
            if let p = contact.phones.first {
                Button {
                    UIImpactFeedbackGenerator(style: .light).impactOccurred()
                    message(p.n)
                } label: { Label("Message", systemImage: "message.fill") }.tint(.blue)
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
        List {
            Section {
                VStack(spacing: 10) {
                    Avatar(name: title, photo: card?.thumbnailImageData?.base64EncodedString() ?? contact.photo, size: 96)
                    Text(title).font(.title2.weight(.semibold)).multilineTextAlignment(.center)
                    if let sub = subtitle { Text(sub).font(.subheadline).foregroundStyle(.secondary) }
                }
                .frame(maxWidth: .infinity)
                .listRowBackground(Color.clear)
            }
            CallHistorySection(history: history)
            Section {
                ForEach(contact.phones, id: \.self) { p in
                    HStack {
                        VStack(alignment: .leading) {
                            Group {
                                if let label = p.label, !label.trimmingCharacters(in: .whitespaces).isEmpty { Text(verbatim: label) }
                                else { Text(LocalizedStringKey(p.type.capitalized)) }
                            }
                            .font(.caption).foregroundStyle(.secondary)
                            Text(model.formatted(p.n)).environment(\.layoutDirection, .leftToRight)
                        }
                        Spacer()
                        Button { openThread(p.n) } label: { Image(systemName: "message.fill").accessibilityLabel(Text("Message")) }.buttonStyle(.borderless)
                        Button { model.call(p.n, rememberedFor: p.n) } label: { Image(systemName: "phone.fill").accessibilityLabel(Text("Call")) }
                            .buttonStyle(.borderless).padding(.leading, 12)
                    }
                }
                ForEach(emails, id: \.self) { e in
                    VStack(alignment: .leading) {
                        Text("Email").font(.caption).foregroundStyle(.secondary)
                        Text(e)
                    }
                }
            }
            if let card { iPhoneDetails(card) }
            Section {
                Button("Share Contact") { ContactShare.present([contact]) }
                if card != nil {
                    Button("Show iPhone Contact") { if let id = card?.identifier { fullCard = IPhoneCard.full(id) } }
                }
            }
            if !contact.phones.isEmpty {
                Section {
                    // Like Contacts: one row for the whole contact (all of its numbers).
                    let blocked = contact.phones.contains { model.isBlocked($0.n) }
                    Button(role: blocked ? nil : .destructive) {
                        if blocked { for p in contact.phones where model.isBlocked(p.n) { model.setBlocked(p.n, false) } }
                        else { confirmBlock = true }
                    } label: {
                        Text(blocked ? "Unblock this Caller" : "Block this Caller").foregroundStyle(blocked ? Color.accentColor : .red)
                    }
                    .disabled(!model.linkState.isConnected)
                    .accessibilityIdentifier("contact.block")
                }
            }
        }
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

    private var title: String {
        if let card, let n = CNContactFormatter.string(from: card, style: .fullName), !n.isEmpty { return n }
        return contact.name
    }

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
