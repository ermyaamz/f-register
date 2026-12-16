import XCTest

/// Owner, 2026-12-16 (the third report): with the keyboard up, Search slid up. The status strip was covered and the
/// X sat under the iPhone's battery, hard to tap. Nothing on Search may move when the keyboard comes up.
final class SearchKeyboardUITests: TetherUITestCase {
    func testSearchStaysPutWithTheKeyboard() { check(from: nil) }
    func testSearchFromKeypadStaysPut() { check(from: "tab.keypad") }
    func testSearchFromLinkStaysPut() { check(from: "tab.link") }

    private func check(from first: String?) {
        launch()
        // Where the strip sits at launch: Search must have it there too (the Keypad page used to push it up, and
        // once opened it pushed every page up).
        let state = wait(element("status.state"), "status strip")
        let before = state.frame
        if let first {
            wait(element(first)).tap()
            RunLoop.current.run(until: Date().addingTimeInterval(1))
            let page = XCTAttachment(screenshot: app.screenshot())
            page.name = "page-\(first)"
            page.lifetime = .keepAlways
            add(page)
            print("SEARCHKB on=\(first) state=\(state.exists ? state.frame : .zero)")
        }
        wait(element("tab.search")).tap()
        let close = wait(element("search.close"))
        let keyboard = app.keyboards.firstMatch
        let up = keyboard.waitForExistence(timeout: 6)
        settle(close)
        let shot = XCTAttachment(screenshot: app.screenshot())
        shot.name = "search-\(first ?? "start")-keyboard-\(up)"
        shot.lifetime = .keepAlways
        add(shot)
        print("SEARCHKB from=\(first ?? "start") keyboard=\(up) kbFrame=\(keyboard.exists ? keyboard.frame : .zero) "
              + "stateBefore=\(before) stateNow=\(state.exists ? state.frame : .zero) close=\(close.frame) "
              + "window=\(app.windows.firstMatch.frame)")
        XCTAssertTrue(up, "the keyboard did not come up (hardware keyboard on the simulator?)")
        XCTAssertTrue(state.exists && state.isHittable, "the status strip went away with the keyboard")
        XCTAssertEqual(state.frame.minY, before.minY, accuracy: 1, "the status strip moved with the keyboard")
        XCTAssertGreaterThanOrEqual(close.frame.minY, before.maxY - 1, "the X went up over the status strip")
        XCTAssertTrue(close.isHittable, "the X cannot be tapped")
    }

    /// Until the X stops moving (the keyboard's slide), at most three seconds.
    private func settle(_ e: XCUIElement) {
        var last = e.frame
        for _ in 0..<15 {
            RunLoop.current.run(until: Date().addingTimeInterval(0.2))
            let now = e.frame
            if now == last { return }
            last = now
        }
    }
}
