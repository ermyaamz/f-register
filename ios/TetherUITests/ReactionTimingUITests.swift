import XCTest

/// TEMPORARY (2026-12-24): the app logs how long the hold menu takes to close (MENUTIME), per way of closing it.
final class ReactionTimingUITests: TetherUITestCase {
    func testBoth() { measure("both") }
    func testOwn() { measure("own") }
    func testSystem() { measure("system") }

    private func measure(_ variant: String) {
        launch(["-ReactClose", variant])
        openMessages()
        tap(conversation(1))
        for item in ["Copy", "\u{2764}\u{FE0F}", "\u{1F44D}"] {
            hold(bubble(5))
            tap(button(item))
            RunLoop.current.run(until: Date().addingTimeInterval(2))
            if button("Select Text").exists { print("MENUTIME-TEST \(variant) \(item) still open"); return }
        }
    }
}
