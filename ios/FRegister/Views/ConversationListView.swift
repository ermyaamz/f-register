import SwiftUI

// Conversation list laid out like Messages (after tether's iOS app, MIT).
struct ConversationListView: View {
    @Environment(Store.self) private var store
    @Environment(Bridge.self) private var bridge
    @Binding var path: [Route]
    @State private var search = ""
    @State private var composing = false
    @State private var unreadOnly = false
    @State private var confirmReadAll = false

    var body: some View {
        NavigationStack(path: $path) {
            let items = visible
            let unreadTotal = store.unreadCount
            List {
                if !search.isEmpty {
                    let hits = searchHits
                    if hits.isEmpty { Text("No results").foregroundStyle(.secondary) }
                    ForEach(hits) { m in
                        NavigationLink(value: Route.chat(m.addr)) {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(store.title(addr: m.addr, name: m.name)).font(.subheadline.weight(.semibold))
                                Text(m.body).font(.subheadline).foregroundStyle(.secondary).lineLimit(2)
                            }
                        }
                    }
                } else {
                    if unreadTotal > 0 {
                        HStack {
                            Label("\(unreadTotal) unread", systemImage: "envelope.badge")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                            Spacer()
                            Button("Read All") { confirmReadAll = true }
                                .buttonStyle(.borderless)
                                .font(.subheadline.weight(.semibold))
                        }
                    }
                    ForEach(items) { t in
                        let unread = store.isUnread(t)
                        NavigationLink(value: Route.chat(t.addr)) {
                            ConversationRow(thread: t, title: store.title(t), unread: unread)
                        }
                        .listRowInsets(EdgeInsets(top: 6, leading: 8, bottom: 6, trailing: 14))
                        .alignmentGuide(.listRowSeparatorLeading) { _ in 76 }
                        .swipeActions(edge: .leading) {
                            readButton(t, unread: unread)
                        }
                        .contextMenu {
                            readButton(t, unread: unread)
                            Button {
                                UIPasteboard.general.string = t.addr
                            } label: {
                                Label("Copy Number", systemImage: "doc.on.doc")
                            }
                        }
                    }
                }
            }
            .listStyle(.plain)
            .overlay { empty(items) }
            .confirmationDialog("Mark all as read?", isPresented: $confirmReadAll, titleVisibility: .visible) {
                Button("Read All") { readAll() }
            } message: {
                Text("\(unreadTotal) conversations will be marked as read on this iPhone.")
            }
            .searchable(text: $search, prompt: Text("Search messages"))
            .scrollDismissesKeyboard(.immediately)
            .refreshable { bridge.refresh() }
            .navigationTitle(unreadOnly ? "Unread" : "Messages")
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Menu {
                        Button { readAll() } label: { Label("Read All", systemImage: "envelope.open") }
                            .disabled(unreadTotal == 0)
                        Picker("Filter", selection: $unreadOnly) {
                            Label("All Messages", systemImage: "message").tag(false)
                            Label("Unread", systemImage: "message.badge").tag(true)
                        }
                    } label: {
                        Text("Edit")
                    }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        hideKeyboard()
                        composing = true
                    } label: {
                        Image(systemName: "square.and.pencil")
                    }
                    .disabled(!bridge.isConnected)
                    .accessibilityLabel("New Message")
                }
            }
            .navigationDestination(for: Route.self) { r in
                switch r {
                case .chat(let addr): ConversationView(addr: addr)
                case .contact: EmptyView()
                }
            }
            .sheet(isPresented: $composing) {
                NewMessageView { addr in path = [.chat(addr)] }
            }
        }
    }

    private var visible: [ThreadSummary] {
        unreadOnly ? store.threads.filter { store.isUnread($0) } : store.threads
    }

    /// Search covers the loaded texts and every conversation's name and last text.
    private var searchHits: [SMS] {
        let q = search.trimmingCharacters(in: .whitespaces)
        guard !q.isEmpty else { return [] }
        let qKey = Phones.key(q)
        let byNumber = Phones.looksLikeNumber(q) && !qKey.isEmpty
        var seen = Set<Int64>()
        var out: [SMS] = []
        for t in store.threads {
            let nameHit = store.title(t).localizedCaseInsensitiveContains(q) || (byNumber && Phones.key(t.addr).contains(qKey))
            var msgs = store.messages[t.tid] ?? []
            if !msgs.contains(where: { $0.id == t.last.id }) { msgs.append(t.last) }
            for m in msgs where !m.draft && seen.insert(m.id).inserted {
                if m.body.localizedCaseInsensitiveContains(q) { out.append(m) }
            }
            if nameHit && !out.contains(where: { $0.tid == t.tid }) {
                out.append(t.last)
            }
        }
        return Array(out.sorted { $0.date > $1.date }.prefix(200))
    }

    private func readAll() {
        for t in store.threads where store.isUnread(t) { store.markSeen(t.tid) }
    }

    @ViewBuilder
    private func readButton(_ t: ThreadSummary, unread: Bool) -> some View {
        if unread {
            Button {
                store.markSeen(t.tid)
            } label: {
                Label("Read", systemImage: "envelope.open")
            }
            .tint(.blue)
        } else {
            Button {
                store.markUnread(t.tid)
            } label: {
                Label("Unread", systemImage: "envelope.badge")
            }
            .tint(.blue)
        }
    }

    @ViewBuilder
    private func empty(_ items: [ThreadSummary]) -> some View {
        if !search.isEmpty {
            EmptyView()
        } else if store.threads.isEmpty {
            if !bridge.paired {
                ContentUnavailableView {
                    Label("No messages", systemImage: "message")
                } description: {
                    Text("Pair with your Android phone in the Link tab.")
                }
            } else if bridge.isConnected && !bridge.synced {
                ContentUnavailableView {
                    Label { Text("Syncing…") } icon: { ProgressView() }
                }
            } else {
                ContentUnavailableView("No messages", systemImage: "message")
            }
        } else if unreadOnly && items.isEmpty {
            ContentUnavailableView("No Unread Messages", systemImage: "envelope.open")
        }
    }
}

struct ConversationRow: View {
    let thread: ThreadSummary
    let title: String
    let unread: Bool

    var body: some View {
        HStack(spacing: 10) {
            // Unread marker, where Messages puts it.
            Circle().fill(unread ? Color.blue : Color.clear).frame(width: 10, height: 10)
            AvatarView(name: title, size: 46)
            VStack(alignment: .leading, spacing: 2) {
                HStack(alignment: .firstTextBaseline) {
                    Text(title).font(.body.weight(.semibold)).lineLimit(1)
                    Spacer()
                    Text(shortTime(thread.last.date)).font(.subheadline).foregroundStyle(.secondary)
                }
                Text(preview)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .lineLimit(2)
                    .frame(maxWidth: .infinity, minHeight: 36, alignment: .topLeading)
            }
        }
        .padding(.vertical, 2)
        .accessibilityElement(children: .combine)
        .accessibilityValue(unread ? "Unread" : "")
    }

    private var preview: String {
        let b = thread.last.body.trimmingCharacters(in: .whitespacesAndNewlines)
        return b.isEmpty ? "No text" : b
    }
}
