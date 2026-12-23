import Contacts
import ContactsUI
import Perception
import SwiftUI
import UIKit
import TetherCore

/// Sharing contacts as a vCard (.vcf), as Contacts › Share Contact does.
@MainActor enum ContactShare {
    static func present(_ contacts: [Contact]) {
        guard !contacts.isEmpty, let url = file(for: contacts), let top = topController() else { return }
        let vc = UIActivityViewController(activityItems: [url], applicationActivities: nil)
        vc.popoverPresentationController?.sourceView = top.view
        top.present(vc, animated: true)
    }

    private static func file(for contacts: [Contact]) -> URL? {
        let cards: [CNContact] = contacts.map { c in
            let m = CNMutableContact()
            ContactsMirror.fill(m, from: c)
            if let p = c.photo, let data = Data(base64Encoded: p) { m.imageData = data }
            return m
        }
        guard let data = try? CNContactVCardSerialization.data(with: cards) else { return nil }
        let base = contacts.count == 1 ? contacts[0].name : "\(contacts.count) Contacts"
        let safe = base.components(separatedBy: CharacterSet(charactersIn: "/\\:?%*|\"<>")).joined()
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("share", isDirectory: true)
        try? FileManager.default.removeItem(at: dir)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let url = dir.appendingPathComponent((safe.isEmpty ? "Contact" : safe) + ".vcf")
        return (try? data.write(to: url, options: .atomic)) == nil ? nil : url
    }

    static func topController() -> UIViewController? {
        let root = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .flatMap(\.windows).first { $0.isKeyWindow }?.rootViewController
        var top = root
        while let next = top?.presentedViewController { top = next }
        return top
    }
}

/// The owner's own iPhone contact for a number (never one of Twin's copies): its extra details win over the
/// Android contact's, like the same person saved on both phones.
enum IPhoneCard {
    static let keys: [CNKeyDescriptor] = [
        CNContactGivenNameKey, CNContactFamilyNameKey, CNContactMiddleNameKey, CNContactNicknameKey,
        CNContactOrganizationNameKey, CNContactJobTitleKey, CNContactBirthdayKey, CNContactPostalAddressesKey,
        CNContactUrlAddressesKey, CNContactEmailAddressesKey, CNContactPhoneNumbersKey,
        CNContactThumbnailImageDataKey, CNContactImageDataAvailableKey,
    ] as [CNKeyDescriptor] + [CNContactFormatter.descriptorForRequiredKeys(for: .fullName)]

    static var allowed: Bool {
        let s = CNContactStore.authorizationStatus(for: .contacts)
        if s == .authorized { return true }
        if #available(iOS 18, *) { return s == .limited }
        return false
    }

    static func find(numbers: [String]) async -> CNContact? {
        guard allowed, !numbers.isEmpty else { return nil }
        return await Task.detached(priority: .userInitiated) { () -> CNContact? in
            let store = CNContactStore()
            let copies = ContactsMirror.copyIdentifiers
            for n in numbers {
                let pred = CNContact.predicateForContacts(matching: CNPhoneNumber(stringValue: n))
                let found = (try? store.unifiedContacts(matching: pred, keysToFetch: keys)) ?? []
                if let c = found.first(where: { !copies.contains($0.identifier) }) { return c }
            }
            return nil
        }.value
    }

    /// The same contact with everything the system card needs (notes included: the card shows them itself).
    static func full(_ id: String) -> CNContact? {
        try? CNContactStore().unifiedContact(withIdentifier: id, keysToFetch: [CNContactViewController.descriptorForRequiredKeys()])
    }
}

/// The system contact card (Contacts' own view: notes, addresses, everything), opened from a contact's details.
struct IPhoneContactCard: UIViewControllerRepresentable {
    let contact: CNContact
    @Environment(\.dismiss) private var dismiss

    func makeUIViewController(context: Context) -> UINavigationController {
        let vc = CNContactViewController(for: contact)
        vc.allowsEditing = true
        vc.allowsActions = true
        vc.navigationItem.leftBarButtonItem = UIBarButtonItem(systemItem: .done, primaryAction: UIAction { _ in dismiss() })
        return UINavigationController(rootViewController: vc)
    }

    func updateUIViewController(_ vc: UINavigationController, context: Context) {}
}

/// WhatsApp and Telegram: straight from a number to its chat there (owner, 2026-12-23).
/// iOS lets no app ask whether a number is on them, so that comes from the Android phone's contacts, where both apps
/// mark the numbers they know (`Phone.apps`). Without such marks every number gets the apps this iPhone has.
enum ChatApp: String, CaseIterable, Identifiable {
    case whatsapp = "wa", telegram = "tg"
    var id: String { rawValue }

    var name: String { self == .whatsapp ? "WhatsApp" : "Telegram" }
    var icon: String { self == .whatsapp ? "phone.bubble.left.fill" : "paperplane.fill" }
    var color: Color {
        self == .whatsapp ? Color(red: 0.10, green: 0.62, blue: 0.33)   // theme: ok, WhatsApp's green
            : Color(red: 0.13, green: 0.54, blue: 0.86)   // theme: ok, Telegram's blue
    }

    /// The link that opens a chat with a number (digits with the country code).
    func links(_ digits: String) -> [URL] {
        (self == .whatsapp ? ["whatsapp://send?phone=", "whatsapp-smb://send?phone="] : ["tg://resolve?phone="])
            .compactMap { URL(string: $0 + digits) }
    }

    /// The ones on this iPhone (-TetherDemoChatApps: both, for the UI tests).
    @MainActor static var installed: [ChatApp] {
        if ProcessInfo.processInfo.arguments.contains("-TetherDemoChatApps") { return allCases }
        return allCases.filter { a in a.links("1").contains { UIApplication.shared.canOpenURL($0) } }
    }

    @MainActor func open(_ digits: String) {
        if let u = links(digits).first(where: { UIApplication.shared.canOpenURL($0) }) { UIApplication.shared.open(u) }
    }
}

/// WhatsApp / Telegram under a contact's round buttons. An app shows when it is on this iPhone and the number may be on
/// it; a contact with several such numbers asks which one.
struct ChatAppButtons: View {
    @Environment(\.appModel) private var model
    let phones: [Phone]
    @State private var installed: [ChatApp] = []
    /// Apps the Android phone marks numbers for; for these a number without the mark is not suggested.
    @State private var marked: Set<String> = []

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        HStack(spacing: 10) {
            ForEach(installed) { app in
                let numbers = self.numbers(app)
                if numbers.count == 1 {
                    Button { app.open(numbers[0].digits) } label: { label(app) }.buttonStyle(PressScale())
                        .accessibilityIdentifier("contact.chat.\(app.rawValue)")
                } else if numbers.count > 1 {
                    Menu {
                        ForEach(numbers, id: \.digits) { n in Button(model.formatted(n.shown)) { app.open(n.digits) } }
                    } label: { label(app) }
                    .accessibilityIdentifier("contact.chat.\(app.rawValue)")
                }
            }
        }
        .onAppear {
            installed = ChatApp.installed
            marked = Set(ChatApp.allCases.map(\.rawValue).filter { a in
                model.data.contacts.contains { c in c.phones.contains { $0.apps?.contains(a) == true } }
            })
        }
    }

    private func numbers(_ app: ChatApp) -> [(shown: String, digits: String)] {
        var seen = Set<String>()
        return phones.compactMap { p in
            if marked.contains(app.rawValue), p.apps?.contains(app.rawValue) != true { return nil }
            guard let d = PhoneFormat.international(p.n, region: model.numberRegion), seen.insert(d).inserted else { return nil }
            return (p.n, d)
        }
    }

    private func label(_ app: ChatApp) -> some View {
        HStack(spacing: 7) {
            Image(systemName: app.icon).font(.system(size: 15, weight: .semibold))
            Text(verbatim: app.name).font(.system(size: 15, weight: .semibold))
        }
        .foregroundStyle(.white)
        .padding(.horizontal, 16).frame(height: 40)
        .background(app.color, in: Capsule())
    }
}

/// The same for a number's long-press menu: every chat app on this iPhone, whatever the marks say.
struct ChatAppMenuItems: View {
    @Environment(\.appModel) private var model
    let number: String

    var body: some View {
        WithPerceptionTracking {
            if let d = PhoneFormat.international(number, region: model.numberRegion) {
                ForEach(ChatApp.installed) { app in
                    Button { app.open(d) } label: { Label { Text(verbatim: app.name) } icon: { Image(systemName: app.icon) } }
                }
            }
        }
    }
}
