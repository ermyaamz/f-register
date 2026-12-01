import SwiftUI

// Contacts laid out like the Phone app's contact list (after tether's iOS app, MIT).
struct ContactsView: View {
    var openChat: (String) -> Void
    @Environment(Store.self) private var store
    @State private var search = ""

    var body: some View {
        NavigationStack {
            List {
                // Favourites first, as in the Phone app (the Android phone's starred contacts).
                if search.isEmpty && !favorites.isEmpty {
                    Section("Favourites") {
                        ForEach(favorites) { c in FavouriteRow(contact: c, openChat: openChat) }
                    }
                }
                Section(search.isEmpty && !favorites.isEmpty ? "All Contacts" : "") {
                    ForEach(filtered) { c in
                        NavigationLink(value: Route.contact(c.id)) {
                            HStack(spacing: 12) {
                                AvatarView(name: c.name, size: 36)
                                Text(c.name).lineLimit(1)
                                if c.fav {
                                    Image(systemName: "star.fill").font(.caption2).foregroundStyle(.yellow)
                                }
                            }
                        }
                    }
                }
            }
            .listStyle(.plain)
            .overlay {
                if store.contacts.isEmpty {
                    ContentUnavailableView {
                        Label("No contacts", systemImage: "person.crop.circle")
                    } description: {
                        Text("Contacts from your Android phone show here once it's connected.")
                    }
                } else if !search.isEmpty && filtered.isEmpty {
                    ContentUnavailableView.search(text: search)
                }
            }
            .searchable(text: $search, placement: .navigationBarDrawer(displayMode: .always), prompt: Text("Search contacts"))
            .scrollDismissesKeyboard(.immediately)
            .navigationTitle("Contacts")
            .navigationDestination(for: Route.self) { r in
                if case .contact(let id) = r {
                    ContactDetailView(contactId: id, openChat: openChat)
                }
            }
        }
    }

    private var favorites: [Contact] { store.contacts.filter(\.fav) }

    private var filtered: [Contact] {
        let q = search.trimmingCharacters(in: .whitespaces)
        guard !q.isEmpty else { return store.contacts }
        let isNumber = Phones.looksLikeNumber(q)
        let qKey = Phones.key(q)
        return store.contacts.filter { c in
            c.name.localizedCaseInsensitiveContains(q)
                || (isNumber && !qKey.isEmpty && c.phones.contains { Phones.key($0.n).contains(qKey) })
        }
    }
}

/// A favourite: tap to message its first number (calls come in phase 2), ⓘ for the contact.
struct FavouriteRow: View {
    let contact: Contact
    var openChat: (String) -> Void

    var body: some View {
        HStack(spacing: 12) {
            HStack(spacing: 12) {
                AvatarView(name: contact.name, size: 36)
                VStack(alignment: .leading, spacing: 1) {
                    Text(contact.name).lineLimit(1)
                    if let p = contact.phones.first {
                        Text(phoneLabel(p)).font(.caption).foregroundStyle(.secondary)
                    }
                }
                Spacer()
            }
            .contentShape(Rectangle())
            .onTapGesture {
                if let p = contact.phones.first { openChat(p.n) }
            }
            NavigationLink(value: Route.contact(contact.id)) {
                Image(systemName: "info.circle")
            }
            .buttonStyle(.borderless)
            .fixedSize()
        }
    }
}

func phoneLabel(_ p: Phone) -> String {
    let l = p.l.trimmingCharacters(in: .whitespaces)
    return l.isEmpty ? "Phone" : l.prefix(1).uppercased() + l.dropFirst().lowercased()
}

struct ContactDetailView: View {
    let contactId: Int64
    var openChat: (String) -> Void
    @Environment(Store.self) private var store
    @State private var callInfo = false

    var body: some View {
        if let c = store.contacts.first(where: { $0.id == contactId }) {
            List {
                Section {
                    VStack(spacing: 10) {
                        AvatarView(name: c.name, size: 96)
                        Text(c.name).font(.title2.weight(.semibold)).multilineTextAlignment(.center)
                    }
                    .frame(maxWidth: .infinity)
                    .listRowBackground(Color.clear)
                }
                Section {
                    ForEach(c.phones, id: \.self) { p in
                        HStack {
                            VStack(alignment: .leading) {
                                Text(phoneLabel(p)).font(.caption).foregroundStyle(.secondary)
                                Text(p.n).environment(\.layoutDirection, .leftToRight)
                            }
                            Spacer()
                            Button {
                                openChat(p.n)
                            } label: {
                                Image(systemName: "message.fill")
                            }
                            .buttonStyle(.borderless)
                            .accessibilityLabel("Message")
                            Button {
                                callInfo = true
                            } label: {
                                Image(systemName: "phone.fill")
                            }
                            .buttonStyle(.borderless)
                            .padding(.leading, 12)
                            .accessibilityLabel("Call")
                        }
                        .contextMenu {
                            Button {
                                UIPasteboard.general.string = p.n
                            } label: {
                                Label("Copy", systemImage: "doc.on.doc")
                            }
                        }
                    }
                }
            }
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if c.fav {
                    ToolbarItem(placement: .topBarTrailing) {
                        Image(systemName: "star.fill").foregroundStyle(.yellow)
                    }
                }
            }
            .alert("Calling Is Coming", isPresented: $callInfo) {
                Button("OK", role: .cancel) {}
            } message: {
                Text("Calls through your Android phone arrive in the next update.")
            }
        } else {
            ContentUnavailableView("Contact Not Found", systemImage: "person.crop.circle.badge.questionmark")
        }
    }
}
