import Contacts
import ContactsUI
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

/// The owner's own iPhone contact for a number (never one of F register's copies): its extra details win over the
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
