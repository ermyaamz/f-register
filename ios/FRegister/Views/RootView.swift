import SwiftUI

enum Route: Hashable {
    case chat(String)
    case contact(Int64)
}

enum AppTab: Hashable {
    case recents, contacts, keypad, messages, link
}

/// Tabs as in the Phone app plus Messages and Link (layout after tether's iOS app, MIT).
struct RootView: View {
    @Environment(Store.self) private var store
    @Environment(Bridge.self) private var bridge
    @Environment(\.scenePhase) private var scenePhase
    @State private var tab: AppTab = .messages
    @State private var messagesPath: [Route] = []
    @State private var notice: String?

    var body: some View {
        VStack(spacing: 0) {
            if bridge.paired || tab != .link { StatusStrip() }
            TabView(selection: $tab) {
                Tab("Recents", systemImage: "clock", value: AppTab.recents) {
                    RecentsView(openChat: open)
                }
                Tab("Contacts", systemImage: "person.crop.circle", value: AppTab.contacts) {
                    ContactsView(openChat: open)
                }
                Tab("Keypad", systemImage: "circle.grid.3x3.fill", value: AppTab.keypad) {
                    KeypadView(notice: $notice)
                }
                Tab("Messages", systemImage: "message", value: AppTab.messages) {
                    ConversationListView(path: $messagesPath)
                }
                .badge(store.unreadCount)
                Tab("Link", systemImage: "antenna.radiowaves.left.and.right", value: AppTab.link) {
                    SettingsView()
                }
            }
        }
        .overlay(alignment: .bottom) {
            if let n = notice {
                Toast(text: n)
                    .padding(.bottom, 64)
                    .onTapGesture { notice = nil }
                    .transition(.move(edge: .bottom).combined(with: .opacity))
                    .task(id: n) {
                        try? await Task.sleep(for: .seconds(2.5))
                        notice = nil
                    }
            }
        }
        .animation(.default, value: notice)
        .preferredColorScheme(.dark)
        .sheet(isPresented: pairing) {
            PairingSheet()
        }
        .onAppear {
            if !bridge.paired { tab = .link }
        }
        .onChange(of: bridge.paired) { _, paired in
            if paired && tab == .link { tab = .messages }
        }
        .onChange(of: store.route, initial: true) { _, addr in
            guard let addr else { return }
            open(addr)
            store.route = nil
        }
        .onChange(of: scenePhase, initial: true) { _, phase in
            store.active = phase == .active
            if phase == .active { bridge.wake() }
        }
    }

    private var pairing: Binding<Bool> {
        Binding(
            get: { bridge.pairCode != nil },
            set: { shown in
                if !shown, bridge.pairCode != nil { bridge.pairConfirm(false) }
            }
        )
    }

    private func open(_ addr: String) {
        tab = .messages
        messagesPath = [.chat(addr)]
    }
}
