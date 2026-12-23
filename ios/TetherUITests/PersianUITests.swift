import XCTest

/// Persian (right to left): every tab opens, a conversation opens, the call screen shows, nothing crashes. Elements
/// are found by identifier, since the labels are Persian here.
final class PersianUITests: TetherUITestCase {

    /// What each tab shows first.
    private let tabScreens = ["recents": "recents.list", "contacts": "contacts.list", "keypad": "key.1",
                              "messages": "messages.list", "link": "link.peer"]

    func testEveryTabOpens() {
        launch(persian: true)
        for tab in Self.tabs {
            openTab(tab)
            if let screen = tabScreens[tab] { wait(element(screen), "the \(tab) tab did not show its screen") }
        }
        XCTAssertFalse(tabButton("messages").label.contains("Messages"), "the tab bar is not translated")
    }

    func testConversationOpensRightToLeft() {
        launch(["-TetherDemoMessages"], persian: true)
        wait(conversation(1))
        // Right to left: the toolbar's leading Edit button sits on the right.
        let edit = wait(element("messages.edit"))
        XCTAssertGreaterThan(edit.frame.midX, app.windows.firstMatch.frame.midX, "Edit is not on the right: not right to left")
        tap(conversation(1))
        wait(bubble(1), "a conversation did not open in Persian")
        // An incoming bubble starts on the right in right to left, an outgoing one on the left.
        let incoming = bubble(1).frame, outgoing = bubble(2).frame
        XCTAssertGreaterThan(incoming.midX, outgoing.midX, "bubbles are not mirrored")
        goBack()
        wait(conversation(2))
    }

    func testRichTextThreadOpens() {
        launch(["-TetherDemoRich"], persian: true)
        wait(bubble(16), "the Persian rich-text conversation did not open")
    }

    func testCallScreenAndLinkTab() {
        launch(["-TetherDemoCall"], persian: true)
        wait(element("incall.end"))
        tap(element("incall.end"))
        waitGone(element("incall.end"))
        launch(["-TetherDemoReport"], persian: true)
        wait(element("report.text"), "the problem report did not build in Persian")
    }
}
