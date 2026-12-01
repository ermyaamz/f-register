import Foundation
import Observation

/// In-app log (Settings > Log). Never logs message text or full numbers.
@Observable
final class LogBook {
    static let shared = LogBook()
    private(set) var lines: [String] = []

    func add(_ line: String) {
        lines.append(line)
        if lines.count > 500 { lines.removeFirst(lines.count - 500) }
    }

    var text: String { lines.joined(separator: "\n") }
}

enum Log {
    private static let fmt: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "HH:mm:ss"
        return f
    }()

    static func i(_ s: String) {
        let line = "\(fmt.string(from: Date())) \(s)"
        print(line)
        if Thread.isMainThread {
            LogBook.shared.add(line)
        } else {
            DispatchQueue.main.async { LogBook.shared.add(line) }
        }
    }
}
