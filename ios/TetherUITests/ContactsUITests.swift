import XCTest

/// Contacts: the list, Favourites, a contact's page and its actions, the + menu, New contact, Edit contact.
/// Demo contacts: 0 Sara Ahmadi and 1 Daniel Brooks (favourites), 2 Nima, 3 Bank (blocked number), 50 Bank Mellat.
final class ContactsUITests: TetherUITestCase {

    func testListAndFavourites() {
        launch()
        openTab("Contacts")
        wait(element("contacts.list"))
        wait(text("Favourites"), "no Favourites section")
        wait(element("favourite.info.0"))
        XCTAssertTrue(element("favourite.info.1").exists)
        XCTAssertFalse(element("favourite.info.2").exists, "a contact that is not starred is a favourite")
        // Down the list, by name (Bank, Bank Mellat, Daniel, Nima, Sara): rows below the screen are made as they scroll in.
        for id in [3, 50, 1, 2, 0] { scrollTo(element("contact.\(id)")) }
    }

    func testOpenAContact() {
        launch()
        openTab("Contacts")
        tap(element("contact.2"))
        wait(element("contact.detail"), "a contact's page did not open")
        wait(text("Nima"))
        XCTAssertTrue(button("Message").exists)
        XCTAssertTrue(button("Call").exists)
        XCTAssertTrue(waitHittable(element("contact.star")).isEnabled)
        XCTAssertTrue(element("contact.edit").isEnabled)
        XCTAssertEqual(element("contact.star").label, "Add to Favourites")
        goBack()
        wait(element("contacts.list"))
    }

    /// Tapping the tab you are on goes back to its start (owner, 2026-12-23): the contact closes and the list is back.
    func testTappingTheTabAgainGoesBackToTheList() {
        launch()
        openTab("Contacts")
        tap(element("contact.2"))
        wait(element("contact.detail"), "a contact's page did not open")
        element("tab.contacts").tap()
        waitGone(element("contact.detail"), "the contact stayed open after the tab was tapped again")
        waitHittable(element("contact.2"))
    }

    /// WhatsApp and Telegram on a contact with a full number; none for a short code.
    func testChatAppsOnAContact() {
        launch(["-TetherDemoChatApps"])
        openTab("Contacts")
        tap(element("contact.2"))
        wait(element("contact.chat.wa"), "no WhatsApp button")
        XCTAssertTrue(element("contact.chat.tg").exists, "no Telegram button")
        goBack()
        tap(element("contact.3"))
        wait(element("contact.detail"))
        XCTAssertFalse(element("contact.chat.wa").exists, "WhatsApp offered for a short code")
    }

    /// Link › SIM for calls › Ask every time (#81): a contact's Call asks which SIM, by name, before the call starts;
    /// Cancel calls nobody.
    func testAskEveryTimeAsksForTheSimFirst() {
        launch(["-callSim", "ask"])
        openTab("Contacts")
        tap(scrollTo(element("contact.0")))
        wait(element("contact.detail"))
        tap(button("Call"))
        wait(text("Choose the SIM for this call."), "Ask every time did not ask")
        XCTAssertFalse(element("incall.end").exists, "the call started before a SIM was chosen")
        dismissDialog(element("callSim.1"))
        XCTAssertFalse(element("incall.end").waitForExistence(timeout: 1.5), "Cancel started the call")
        tap(button("Call"))
        tap(wait(element("callSim.1")))
        wait(element("incall.end"), "choosing a SIM did not start the call")
    }

    func testFavouriteInfoOpensTheContact() {
        launch()
        openTab("Contacts")
        tap(element("favourite.info.0"))
        wait(element("contact.detail"))
        wait(text("Sara Ahmadi"))
        XCTAssertEqual(element("contact.star").label, "Remove from Favourites")
    }

    func testMessageFromAContactOpensItsConversation() {
        launch()
        openTab("Contacts")
        tap(scrollTo(element("contact.0")))
        tap(button("Message"))
        wait(bubble(1), "Message on a contact did not open the conversation")
    }

    func testBlockOnAContactAsksFirst() {
        launch()
        openTab("Contacts")
        tap(element("contact.2"))
        tap(element("contact.block"))
        dismissDialog(button("Block Contact"))
        // The blocked demo number (Bank, 7000) offers Unblock instead.
        goBack()
        tap(element("contact.3"))
        wait(button("Unblock this Caller"))
    }

    func testSearchContacts() {
        launch()
        openTab("Contacts")
        let field = wait(app.searchFields.firstMatch)
        tap(field)
        field.typeText("Dan")
        wait(element("contact.1"))
        XCTAssertFalse(element("contact.2").exists, "search shows a contact that does not match")
        XCTAssertFalse(text("Favourites").exists, "Favourites stay while searching")
    }

    func testPlusMenuOffersNewContactAndImport() {
        launch()
        openTab("Contacts")
        tap(element("contacts.add"))
        wait(button("Import from iPhone"), "the + menu has no Import from iPhone")
        tap(button("New contact"))
        wait(app.navigationBars["New contact"], "New contact did not open")
        let save = app.navigationBars["New contact"].buttons["Save"]
        XCTAssertFalse(save.isEnabled, "Save is on for an empty contact")
        let name = app.textFields["Name"]
        tap(name)
        name.typeText("Test Person")
        let phone = app.textFields["Phone"]
        tap(phone)
        phone.typeText("+10000000001")
        XCTAssertTrue(save.isEnabled, "Save is off with a name and a number")
        tap(app.navigationBars["New contact"].buttons["Cancel"])
        waitGone(app.navigationBars["New contact"])
    }

    func testEditContactSheet() {
        launch()
        openTab("Contacts")
        tap(element("contact.2"))
        tap(element("contact.edit"))
        wait(app.navigationBars["Edit contact"], "Edit did not open")
        XCTAssertEqual(app.textFields["Name"].value as? String, "Nima")
        tap(button("Add phone"))
        tap(button("Add email"))
        tap(app.navigationBars["Edit contact"].buttons["Cancel"])
        waitGone(app.navigationBars["Edit contact"])
    }

    func testAddIsOffWhenNotLinked() {
        launch(linked: false)
        openTab("Contacts")
        wait(element("contacts.list"))
        assertOff("contacts.add", "+ is on without the Android phone", opens: button("Import from iPhone"))
    }
}
