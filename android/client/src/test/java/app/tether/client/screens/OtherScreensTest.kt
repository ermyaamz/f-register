package app.tether.client.screens

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.widget.CheckBox
import android.widget.EditText
import app.tether.client.R
import app.tether.client.model.ChatFolder
import app.tether.client.model.Problem
import app.tether.client.screens.ClientFixture.ADA
import app.tether.client.screens.ClientFixture.BOB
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
import app.tether.client.ui.DialActivity
import app.tether.client.ui.FolderActivity
import app.tether.client.ui.MainActivity
import app.tether.client.ui.PairActivity
import app.tether.client.ui.ScheduledActivity
import app.tether.client.ui.StarredActivity
import app.tether.client.ui.ThreadActivity
import app.tether.client.ui.UssdActivity
import app.tether.core.PairingCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The client's smaller screens: carrier codes, scheduled and starred texts, folders, chips, pairing, tel: links. */
@RunWith(ScreenRunner::class)
class OtherScreensTest {
    private fun s(id: Int, vararg args: Any) = app.getString(id, *args)

    @Before fun setUp() {
        Screens.fresh()
        ClientFixture.paired()
        ClientFixture.data()
        Screens.clearStarted()
    }

    // ------------------------------------------------------------------ USSD

    @Test fun theUssdScreenShowsTheCodeAndTheSims() {
        val a = ClientFixture.open(UssdActivity::class.java) { putExtra(UssdActivity.EXTRA_CODE, "*100#") }.get()
        assertTrue(texts(a).toString(), has(a, s(R.string.ussd_title)))
        assertEquals("*100#", Screens.all(Screens.root(a)).filterIsInstance<EditText>().first().text.toString())
        assertTrue("one choice per SIM: ${texts(a)}", has(a, "Line A") && has(a, "Line B"))
    }

    @Test fun sendingACodeWhileNotLinkedSaysSo() {
        val a = ClientFixture.open(UssdActivity::class.java) { putExtra(UssdActivity.EXTRA_CODE, "*100#") }.get()
        tap(a, s(R.string.ussd_send))
        assertEquals(Problem.NOT_CONNECTED, app.state.problem?.kind)
        assertTrue(texts(a).toString(), has(a, s(R.string.err_not_connected)))
    }

    @Test fun notACodeIsRefused() {
        val a = ClientFixture.open(UssdActivity::class.java) { putExtra(UssdActivity.EXTRA_CODE, "12345") }.get()
        tap(a, s(R.string.ussd_send))
        assertTrue(texts(a).toString(), has(a, s(R.string.ussd_invalid)))
    }

    // ------------------------------------------------------------------ Scheduled

    @Test fun scheduledTextsAreListedAndATapOffersTheChat() {
        val a = ClientFixture.open(ScheduledActivity::class.java).get()
        val l = list(a)
        assertTrue(rowTexts(l).toString(), rowTexts(l).flatten().containsAll(listOf("Bob Test", "Later text")))
        tapRow(l, rowWith(l, "Later text"))
        val d = alert()!!
        d.listView.performItemClick(d.listView.adapter.getView(0, null, d.listView), 0, 0); Screens.idle()
        val i = started()
        assertEquals(ThreadActivity::class.java.name, i?.component?.className)
        assertEquals(BOB, i!!.getStringExtra(ThreadActivity.EXTRA_ADDRESS))
    }

    @Test fun noScheduledTextsSaysSo() {
        app.state.load(app.state.toJson().put("scheduled", org.json.JSONArray()))
        val a = ClientFixture.open(ScheduledActivity::class.java).get()
        assertTrue(texts(a).toString(), has(a, s(R.string.scheduled_empty)))
    }

    // ------------------------------------------------------------------ Starred

    @Test fun starredTextsAreListedPerChat() {
        app.state.setStarred(listOf(21L), true)
        val a = ClientFixture.open(StarredActivity::class.java).get()
        assertTrue(rowTexts(list(a)).toString(), rowTexts(list(a)).flatten().any { it.contains("Ada Test") })
    }

    @Test fun noStarredTextsSaysSo() {
        val a = ClientFixture.open(StarredActivity::class.java).get()
        assertTrue(texts(a).toString(), has(a, s(R.string.starred_empty)))
    }

    // ------------------------------------------------------------------ Folders and chips

    @Test fun aNewFolderNeedsANameAndIsSaved() {
        val c = ClientFixture.open(FolderActivity::class.java)
        val a = c.get()
        tap(a, s(R.string.save))
        assertEquals(s(R.string.folder_name_needed), Screens.lastToast())
        assertFalse(a.isFinishing)
        Screens.all(Screens.root(a)).filterIsInstance<EditText>().first().setText("Test folder")
        Screens.all(Screens.root(a)).filterIsInstance<CheckBox>().first { it.text.toString() == "Ada Test" }.isChecked = true
        tap(a, s(R.string.save))
        assertTrue(a.isFinishing)
        val f = app.chatSort.folders.single { it.name == "Test folder" }
        assertTrue(ClientFixture.ADA_THREAD in f.threads)
    }

    @Test fun aFolderCanBeDeleted() {
        val id = app.chatSort.newId()
        app.chatSort.put(ChatFolder(id, "Old folder"))
        val a = ClientFixture.open(FolderActivity::class.java) { putExtra(FolderActivity.EXTRA_ID, id) }.get()
        tap(a, s(R.string.folder_delete))
        alert()!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); Screens.idle()
        assertTrue(app.chatSort.folders.none { it.id == id })
    }

    @Test fun theChipsScreenListsAllAndNewFolder() {
        val a = ClientFixture.open(ChipsActivity::class.java).get()
        assertTrue(texts(a).toString(), has(a, s(R.string.chips_arrange)) && has(a, s(R.string.chats_all)))
        tap(a, s(R.string.folder_new))
        assertEquals(FolderActivity::class.java.name, started()?.component?.className)
    }

    // ------------------------------------------------------------------ Pairing

    @Test fun aWrongPairingCodeIsRefused() {
        val a = ClientFixture.open(PairActivity::class.java).get()
        Screens.all(Screens.root(a)).filterIsInstance<EditText>().single().setText("not a code")
        tap(a, s(R.string.pair))
        assertTrue(texts(a).toString(), has(a, s(R.string.pair_bad_code)))
        assertFalse(a.isFinishing)
    }

    @Test fun aPairingCodeTypedInPairs() {
        app.identity.peerKey = null
        val a = ClientFixture.open(PairActivity::class.java).get()
        val code = PairingCode(ByteArray(65) { 4 }, ByteArray(16) { 1 }, "Test phone")
        Screens.all(Screens.root(a)).filterIsInstance<EditText>().single().setText(code.encode())
        tap(a, s(R.string.pair))
        assertTrue(a.isFinishing)
    }

    // ------------------------------------------------------------------ tel: links from other apps

    @Test fun aTelLinkOpensTheKeypadWithTheNumber() {
        val a = ClientFixture.open(DialActivity::class.java) { action = Intent.ACTION_DIAL; data = Uri.parse("tel:$ADA") }.get()
        assertTrue(a.isFinishing)
        val i = started()
        assertEquals(MainActivity::class.java.name, i?.component?.className)
        assertEquals(ADA, i!!.getStringExtra(MainActivity.EXTRA_NUMBER))
        val m = ClientFixture.open(MainActivity::class.java) { putExtras(i) }.get()
        assertTrue("the keypad shows the number: ${texts(m)}", texts(m).any { it.replace(" ", "").replace("-", "").replace("(", "").replace(")", "").contains("10000000001") })
        assertTrue("and its contact", has(m, "Ada Test"))
    }
}
