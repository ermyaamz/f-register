import UIKit
import UserNotifications

/// Local notifications for incoming SMS, with Reply and Mark as Read.
final class Notifier: NSObject, UNUserNotificationCenterDelegate {
    static let shared = Notifier()

    func setUp() {
        let c = UNUserNotificationCenter.current()
        c.delegate = self
        let reply = UNTextInputNotificationAction(
            identifier: "reply", title: "Reply", options: [],
            textInputButtonTitle: "Send", textInputPlaceholder: "Text Message"
        )
        let read = UNNotificationAction(identifier: "read", title: "Mark as Read", options: [])
        c.setNotificationCategories([
            UNNotificationCategory(identifier: "sms", actions: [reply, read], intentIdentifiers: [], options: []),
        ])
        c.requestAuthorization(options: [.alert, .sound, .badge]) { ok, _ in
            Log.i(ok ? "notifications allowed" : "notifications not allowed")
        }
    }

    func notify(_ m: SMS, title: String) {
        let c = UNMutableNotificationContent()
        c.title = title
        c.body = m.body
        c.sound = .default
        c.threadIdentifier = "t\(m.tid)"
        c.categoryIdentifier = "sms"
        c.userInfo = ["tid": NSNumber(value: m.tid), "addr": m.addr]
        let r = UNNotificationRequest(identifier: "sms-\(m.id)", content: c, trigger: nil)
        UNUserNotificationCenter.current().add(r) { err in
            if let err { Log.i("notification failed: \(err.localizedDescription)") }
        }
    }

    func notifyText(_ title: String, _ body: String) {
        let c = UNMutableNotificationContent()
        c.title = title
        c.body = body
        c.sound = .default
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: UUID().uuidString, content: c, trigger: nil))
    }

    func clear(tid: Int64) {
        let c = UNUserNotificationCenter.current()
        let thread = "t\(tid)"
        c.getDeliveredNotifications { list in
            let ids = list.filter { $0.request.content.threadIdentifier == thread }.map(\.request.identifier)
            if !ids.isEmpty { c.removeDeliveredNotifications(withIdentifiers: ids) }
        }
    }

    // MARK: - UNUserNotificationCenterDelegate

    func userNotificationCenter(
        _ center: UNUserNotificationCenter, willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        let tid = (notification.request.content.userInfo["tid"] as? NSNumber)?.int64Value
        DispatchQueue.main.async {
            let s = Store.shared
            if let tid, s.active, s.viewingTid == tid {
                completionHandler([])
            } else {
                completionHandler([.banner, .list, .sound])
            }
        }
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        let info = response.notification.request.content.userInfo
        let tid = (info["tid"] as? NSNumber)?.int64Value
        let addr = info["addr"] as? String
        let action = response.actionIdentifier
        let text = (response as? UNTextInputNotificationResponse)?.userText
        DispatchQueue.main.async {
            switch action {
            case "reply":
                guard let addr, let text, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
                    completionHandler()
                    return
                }
                if let tid { Store.shared.markSeen(tid) }
                // keep the app awake long enough for the Bluetooth writes to go out
                var task = UIBackgroundTaskIdentifier.invalid
                task = UIApplication.shared.beginBackgroundTask {
                    UIApplication.shared.endBackgroundTask(task)
                }
                if !Bridge.shared.sendSMS(to: addr, body: text) {
                    self.notifyText("Message not sent", "Your Android phone isn't connected. Open F register to try again.")
                }
                DispatchQueue.main.asyncAfter(deadline: .now() + 4) {
                    completionHandler()
                    if task != .invalid { UIApplication.shared.endBackgroundTask(task) }
                }
            case "read":
                if let tid { Store.shared.markSeen(tid) }
                completionHandler()
            case UNNotificationDefaultActionIdentifier:
                if let addr { Store.shared.route = addr }
                completionHandler()
            default:
                completionHandler()
            }
        }
    }
}
