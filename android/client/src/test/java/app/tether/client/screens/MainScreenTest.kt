package app.tether.client.screens

import android.app.AlertDialog
import android.widget.EditText
import android.widget.ListView
import android.widget.Switch
import app.tether.client.R
import app.tether.client.model.BatteryAlert
import app.tether.client.model.CallSimSetting
import app.tether.client.model.Problem
import app.tether.client.screens.ClientFixture.ADA
import app.tether.client.screens.ClientFixture.ADA_THREAD
import app.tether.client.screens.ClientFixture.app
import app.tether.client.screens.Screens.alert
import app.tether.client.screens.Screens.byDesc
import app.tether.client.screens.Screens.dialogTexts
import app.tether.client.screens.Screens.has
import app.tether.client.screens.Screens.list
import app.tether.client.screens.Screens.rowTexts
import app.tether.client.screens.Screens.rowWith
import app.tether.client.screens.Screens.started
import app.tether.client.screens.Screens.tap
import app.tether.client.screens.Screens.tapRow
import app.tether.client.screens.Screens.texts
import app.tether.client.ui.ChipsActivity
import app.tether.client.ui.FolderActivity
import app.tether.client.ui.MainActivity
import app.tether.client.ui.PairActivity
import app.tether.client.ui.ScheduledActivity
import app.tether.client.ui.StarredActivity
import app.tether.client.ui.ThreadActivity
import app.tether.client.ui.UssdActivity
import app.tether.client.ui.callSim
import app.tether.client.ui.textSim
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The client's main screen: its five tabs and what each one's taps lead to. */
@RunWith(ScreenRunner::class)
class MainScreenTest {
    private fun s(id: Int, vararg args: Any) = app.getString(id, *args)
    private lateinit var a: MainActivity

    @Before fun setUp() {
        Screens.fresh()
        ClientFixture.paired()
        ClientFixture.data()
        a = ClientFixture.open(MainActivity::class.java).get()
        Screens.clearStarted()
    }

    private fun tab(name: Int) { tap(byDesc(a, s(name))); }

    @Test fun opensOnRecentsOncePaired() {
        assertTrue(texts(a).toString(), rowTexts(list(a)).flatten().contains("Ada Test"))
    }

    @Test fun opensOnLinkBeforePairing() {
        app.identity.peerKey = null
        val b = ClientFixture.open(MainActivity::class.java).get()
        assertTrue(texts(b).toString(), has(b, s(R.string.link_pairing)))
    }

    @Test fun everyTabShowsItsScreen() {
        tab(R.string.tab_contacts)
        val contacts = rowTexts(list(a)).flatten()
        assertTrue("$contacts", contacts.containsAll(listOf("★ Ada Test", "Bob Test")))
        assertTrue("$contacts", contacts.any { it.equals(s(R.string.favourites), ignoreCase = true) })
        tab(R.string.tab_keypad)
        assertNotNull(byDesc(a, "5, JKL"))
        assertTrue("one call button per SIM: ${texts(a)}", has(a, "Line A") && has(a, "Line B"))
        tab(R.string.tab_messages)
        assertTrue(rowTexts(list(a)).flatten().containsAll(listOf("Ada Test", "Bob Test")))
        tab(R.string.tab_link)
        for (t in listOf(R.string.link_network, R.string.link_pairing, R.string.link_diagnostics)) assertTrue(texts(a).toString(), has(a, s(t)))
        tab(R.string.tab_recents)
        assertTrue(rowTexts(list(a)).flatten().contains("Bob Test"))
    }

    @Test fun unreadCountsShowOnTheTabs() {
        // Ada's last text is unread, her call was missed.
        assertNotNull(byDesc(a, s(R.string.tab_badge, s(R.string.tab_messages), 1)))
    }

    // ------------------------------------------------------------------ Messages

    /** The same class of bug as the iPhone's in 1.3.1 (a tap selected the row instead of opening it). */
    @Test fun aTapOnAConversationOpensIt() {
        tab(R.string.tab_messages)
        val l = list(a)
        tapRow(l, rowWith(l, "Ada Test"))
        val i = started()
        assertEquals(ThreadActivity::class.java.name, i?.component?.className)
        assertEquals(ADA, i!!.getStringExtra(ThreadActivity.EXTRA_ADDRESS))
        assertEquals(ADA_THREAD, i.getLongExtra(ThreadActivity.EXTRA_THREAD, -1))
    }

    @Test fun aLongPressSelectsConversationsAndATapThenPicksMore() {
        tab(R.string.tab_messages)
        var l = list(a)
        Screens.longTapRow(l, rowWith(l, "Ada Test"))
        assertNull("a long press opens nothing", started())
        assertTrue(texts(a).toString(), has(a, s(R.string.recents_selected, 1)))
        l = list(a)
        tapRow(l, rowWith(l, "Bob Test"))
        assertNull("while selecting, a tap selects", started())
        assertTrue(texts(a).toString(), has(a, s(R.string.recents_selected, 2)))
        tap(byDesc(a, s(R.string.done_selecting)))
        l = list(a)
        tapRow(l, rowWith(l, "Bob Test"))
        assertEquals("selecting ended: a tap opens again", ThreadActivity::class.java.name, started()?.component?.className)
    }

    @Test fun newMessageAsksForTheNumberAndOpensTheConversation() {
        tab(R.string.tab_messages)
        tap(byDesc(a, s(R.string.new_message)))
        val d = alert()!!
        Screens.all(d.window!!.decorView).filterIsInstance<EditText>().single().setText("+10000000003")
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); Screens.idle()
        val i = started()
        assertEquals(ThreadActivity::class.java.name, i?.component?.className)
        assertEquals("+10000000003", i!!.getStringExtra(ThreadActivity.EXTRA_ADDRESS))
    }

    /** Read all beside the search field: only while something is unread, asked first, Cancel changes nothing. */
    @Test fun readAllAsksThenMarksEveryConversationRead() {
        tab(R.string.tab_messages)
        val n = app.state.unreadTotal
        assertTrue("the fixture has unread texts", n > 0)
        tap(byDesc(a, s(R.string.read_all)))
        alert()!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); Screens.idle()
        assertEquals(n, app.state.unreadTotal)
        tap(byDesc(a, s(R.string.read_all)))
        val d = alert()!!
        assertTrue(Screens.all(d.window!!.decorView).filterIsInstance<android.widget.TextView>().any { it.text.contains(n.toString()) })
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); Screens.idle()
        assertEquals(0, app.state.unreadTotal)
        val button = Screens.byDesc(a.window.decorView, s(R.string.read_all))
        assertTrue("the button goes once nothing is unread", button == null || !button.isShown)
    }

    @Test fun messagesToolsOpenTheirScreens() {
        tab(R.string.tab_messages)
        tap(byDesc(a, s(R.string.starred_messages)))
        assertEquals(StarredActivity::class.java.name, started()?.component?.className)
        tap(byDesc(a, s(R.string.scheduled_title)))
        assertEquals(ScheduledActivity::class.java.name, started()?.component?.className)
        tap(byDesc(a, s(R.string.folder_new)))
        assertEquals(FolderActivity::class.java.name, started()?.component?.className)
        Screens.longTap(Screens.require(a, s(R.string.chats_all) + "  1"))
        assertEquals(ChipsActivity::class.java.name, started()?.component?.className)
    }

    @Test fun searchFiltersConversations() {
        tab(R.string.tab_messages)
        Screens.all(Screens.root(a)).filterIsInstance<EditText>().first { it.isShown }.setText("Bob")
        Screens.idle()
        val rows = rowTexts(list(a)).flatten()
        assertTrue("$rows", rows.contains("Bob Test") && !rows.contains("Ada Test"))
    }

    // ------------------------------------------------------------------ Recents

    @Test fun recentsShowDaysAndCalls() {
        val rows = rowTexts(list(a)).flatten()
        assertTrue("$rows", rows.containsAll(listOf("Ada Test", "Bob Test")))
    }

    @Test fun aTapOnACallDialsIt() {
        // Not linked to the Android phone here: the tap says so instead of failing silently.
        val l = list(a)
        tapRow(l, rowWith(l, "Ada Test"))
        Screens.idle()
        assertEquals(Problem.NOT_CONNECTED, app.state.problem?.kind)
        assertTrue(texts(a).toString(), has(a, s(R.string.err_not_connected)))
    }

    @Test fun aLongPressOnACallSelectsItForDeleting() {
        var l = list(a)
        Screens.longTapRow(l, rowWith(l, "Ada Test"))
        assertTrue(texts(a).toString(), has(a, s(R.string.recents_selected, 1)))
        tap(Screens.require(a, s(R.string.delete)))
        assertTrue(dialogTexts(alert()!!).toString(), dialogTexts(alert()!!).contains(s(R.string.delete_calls_confirm, 1)))
        alert()!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); Screens.idle()
        l = list(a)
        assertTrue("cancel keeps the call", rowTexts(l).flatten().contains("Ada Test"))
    }

    @Test fun clearAllAsksFirst() {
        tap(byDesc(a, s(R.string.clear_all)))
        assertTrue(dialogTexts(alert()!!).contains(s(R.string.clear_recents_confirm)))
    }

    // ------------------------------------------------------------------ Contacts

    @Test fun aContactOffersCallMessageFavouriteEditBlock() {
        tab(R.string.tab_contacts)
        val l = list(a)
        tapRow(l, rowWith(l, "Ada Test"))
        val d = alert()!!
        val items = (0 until d.listView.adapter.count).map { d.listView.adapter.getItem(it).toString().let(Screens::plain) }
        assertEquals(listOf(s(R.string.call_number, app.format(ADA)), s(R.string.message_number, app.format(ADA)), s(R.string.unfavourite),
            s(R.string.edit), s(R.string.block)).map(Screens::plain), items)
        // "Message" opens the conversation.
        d.listView.performItemClick(d.listView.adapter.getView(1, null, d.listView), 1, 1); Screens.idle()
        assertEquals(ThreadActivity::class.java.name, started()?.component?.className)
    }

    @Test fun newContactOpensTheEditor() {
        tab(R.string.tab_contacts)
        tap(byDesc(a, s(R.string.new_contact)))
        val d = alert()!!
        val fields = Screens.all(d.window!!.decorView).filterIsInstance<EditText>().map { it.hint.toString() }
        assertEquals(listOf(s(R.string.name), s(R.string.phone)), fields)
        assertTrue(dialogTexts(d).contains(s(R.string.save)))
    }

    // ------------------------------------------------------------------ Keypad

    @Test fun theKeypadTypesDeletesAndClears() {
        tab(R.string.tab_keypad)
        for (k in listOf("1", "2, ABC", "3, DEF")) tap(byDesc(a, k))
        assertTrue(texts(a).toString(), has(a, "123"))
        tap(byDesc(a, s(R.string.delete_digit)))
        assertTrue(texts(a).toString(), has(a, "12") && !has(a, "123"))
        Screens.longTap(byDesc(a, s(R.string.delete_digit)))
        assertFalse(texts(a).toString(), has(a, "12"))
    }

    @Test fun aCarrierCodeOnACallButtonOpensTheUssdScreen() {
        app.state.received("status", app.state.status!!.put("tools", org.json.JSONObject().put("ussd", true)), null)
        tab(R.string.tab_keypad)
        for (k in listOf("*", "1", "0, +", "0, +", "#")) tap(byDesc(a, k))
        tap(byDesc(a, "Line B"))
        val i = started()
        assertEquals("a code is not dialed as a call", UssdActivity::class.java.name, i?.component?.className)
        assertEquals("*100#", i!!.getStringExtra(UssdActivity.EXTRA_CODE))
        assertEquals(3, i.getIntExtra(UssdActivity.EXTRA_SUB, -1))
        assertTrue(texts(a).toString(), has(a, s(R.string.ussd_button)))
    }

    // ------------------------------------------------------------------ Link

    @Test fun linkPagesOpenAndBackReturnsToTheMenu() {
        tab(R.string.tab_link)
        tap(a, s(R.string.link_network))
        assertNotNull(byDesc(a, s(R.string.back)))
        tap(byDesc(a, s(R.string.back)))
        tap(a, s(R.string.link_pairing))
        assertTrue(texts(a).toString(), has(a, s(R.string.unpair)))
        tap(a, s(R.string.pair_again))
        assertEquals(PairActivity::class.java.name, started()?.component?.className)
        tap(a, s(R.string.unpair))
        assertTrue(dialogTexts(alert()!!).contains(s(R.string.unpair_confirm)))
    }

    @Test fun diagnosticsHasReportUpdatesAndLog() {
        tab(R.string.tab_link)
        tap(a, s(R.string.link_diagnostics))
        for (t in listOf(R.string.report_title, R.string.update_check, R.string.update_daily_on, R.string.link_log))
            assertTrue("${s(t)}: ${texts(a)}", has(a, s(t)))
        tap(a, s(R.string.link_log))
        assertTrue(dialogTexts(alert()!!).contains(s(R.string.link_log)))
    }

    @Test fun firstCallKeepsOnlyConfirmedChecksForThisPairing() {
        tab(R.string.tab_link)
        tap(a, s(R.string.first_call_title))
        assertTrue(has(a, s(R.string.first_call_disconnected)))
        tap(a, s(R.string.first_call_ring))
        tap(a, s(R.string.first_call_hear))
        assertTrue(has(a, s(R.string.first_call_unconfirmed)))
        tap(a, s(R.string.first_call_heard))
        assertTrue(has(a, s(R.string.first_call_confirmed)))

        val snapshot = app.state.toJson()
        app.state.wipe()
        assertEquals(0, app.state.firstCallChecks)
        app.state.load(snapshot)
        tap(byDesc(a, s(R.string.back)))
        tap(a, s(R.string.first_call_title))
        assertTrue(has(a, s(R.string.first_call_confirmed)))
        tap(a, s(R.string.first_call_clear))
        assertTrue(has(a, s(R.string.first_call_unconfirmed)))
    }

    @Test fun theDailyUpdateCheckTurnsOnAndOff() {
        tab(R.string.tab_link)
        tap(a, s(R.string.link_diagnostics))
        tap(a, s(R.string.update_daily_on))
        assertTrue(texts(a).toString(), has(a, s(R.string.update_daily_off)))
        tap(a, s(R.string.update_daily_off))
        assertTrue(texts(a).toString(), has(a, s(R.string.update_daily_on)))
    }

    @Test fun usePhoneAppSwitchSaysWhatItNeeds() {
        tab(R.string.tab_link)
        fun sw() = Screens.all(Screens.root(a)).filterIsInstance<Switch>().single { it.text == s(R.string.use_phone_app) }
        // On by default: until a calling account is on, it says where to turn one on.
        assertTrue(sw().isChecked)
        assertTrue(texts(a).toString(), has(a, s(R.string.phone_app_turn_on)) && has(a, s(R.string.phone_app_open_accounts)))
        sw().isChecked = false; Screens.idle()
        assertFalse(app.telecom.usePhoneApp)
        assertTrue(texts(a).toString(), has(a, s(R.string.phone_app_off)))
        sw().isChecked = true; Screens.idle()
        assertTrue(app.telecom.usePhoneApp)
        assertFalse(texts(a).toString(), has(a, s(R.string.phone_app_off)))
    }

    /** Link › SIM for calls (#81): the phone's default until changed; "Ask every time" makes a contact's Call ask. */
    @Test fun simForCallsIsChosenAndAskEveryTimeAsksBeforeACall() {
        tab(R.string.tab_link)
        assertTrue(texts(a).toString(), has(a, s(R.string.call_sim_help)))
        tap(byDesc(a, s(R.string.call_sim) + ", " + s(R.string.call_sim_default)))
        var d = alert()!!
        fun items(d: AlertDialog) = (0 until d.listView.adapter.count).map { Screens.plain(d.listView.adapter.getItem(it).toString()) }
        assertEquals(listOf(s(R.string.call_sim_default), s(R.string.sim_n_name, 1, "Line A"), s(R.string.sim_n_name, 2, "Line B"),
            s(R.string.call_sim_ask)), items(d))
        d.listView.performItemClick(d.listView.adapter.getView(2, null, d.listView), 2, 2); Screens.idle()
        assertEquals(CallSimSetting.Sim(3), app.callSim)
        tap(byDesc(a, s(R.string.call_sim) + ", " + s(R.string.sim_n_name, 2, "Line B")))
        d = alert()!!
        d.listView.performItemClick(d.listView.adapter.getView(3, null, d.listView), 3, 3); Screens.idle()
        assertEquals(CallSimSetting.Ask, app.callSim)

        tab(R.string.tab_contacts)
        val l = list(a)
        tapRow(l, rowWith(l, "Ada Test"))
        d = alert()!!
        d.listView.performItemClick(d.listView.adapter.getView(0, null, d.listView), 0, 0); Screens.idle()
        d = alert()!!
        assertTrue(dialogTexts(d).toString(), dialogTexts(d).contains(s(R.string.call_number, app.displayName(ADA))))
        assertEquals(listOf(s(R.string.sim_n_name, 1, "Line A"), s(R.string.sim_n_name, 2, "Line B")), items(d))
    }

    /** Link › Messages › SIM for texts (#97): the phone's default until a SIM is picked from the list. */
    @Test fun simForTextsIsChosenFromTheSims() {
        tab(R.string.tab_link)
        assertTrue(texts(a).toString(), has(a, s(R.string.text_sim_help)))
        tap(byDesc(a, s(R.string.text_sim) + ", " + s(R.string.call_sim_default)))
        var d = alert()!!
        fun items(d: AlertDialog) = (0 until d.listView.adapter.count).map { Screens.plain(d.listView.adapter.getItem(it).toString()) }
        assertEquals(listOf(s(R.string.call_sim_default), s(R.string.sim_n_name, 1, "Line A"), s(R.string.sim_n_name, 2, "Line B")), items(d))
        d.listView.performItemClick(d.listView.adapter.getView(2, null, d.listView), 2, 2); Screens.idle()
        assertEquals(3, app.textSim)
        assertEquals("a number without a conversation starts on it", 3, app.state.preferredSim("+10000000007", app.textSim))
        tap(byDesc(a, s(R.string.text_sim) + ", " + s(R.string.sim_n_name, 2, "Line B")))
        d = alert()!!
        d.listView.performItemClick(d.listView.adapter.getView(0, null, d.listView), 0, 0); Screens.idle()
        assertNull(app.textSim)
    }

    @Test fun batteryAlertLevelIsChosenFromAList() {
        tab(R.string.tab_link)
        tap(byDesc(a, s(R.string.battery_alert)))
        val d = alert()!!
        assertTrue(d.listView.adapter.count >= 2)
        d.listView.performItemClick(d.listView.adapter.getView(1, null, d.listView), 1, 1); Screens.idle()
        assertEquals(BatteryAlert.CHOICES[1], app.notifier.batteryAlert)
    }
}
