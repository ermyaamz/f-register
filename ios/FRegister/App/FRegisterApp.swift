import SwiftUI
import UIKit

final class AppDelegate: NSObject, UIApplicationDelegate {
    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        Log.i("F register started")
        Notifier.shared.setUp()
        Bridge.shared.start()
        return true
    }
}

@main
struct FRegisterApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate

    var body: some Scene {
        WindowGroup {
            RootView()
                .environment(Store.shared)
                .environment(Bridge.shared)
                .environment(LogBook.shared)
        }
    }
}
