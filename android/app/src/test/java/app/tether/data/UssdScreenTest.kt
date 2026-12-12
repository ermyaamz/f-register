package app.tether.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reading the phone's own USSD dialog from a uiautomator dump (the dialer-style USSD for carriers that refuse the API). */
class UssdScreenTest {
    private fun n(cls: String, text: String = "", id: String = "", bounds: String = "[0,0][10,10]", pkg: String = "com.android.phone") =
        """<node index="0" text="$text" resource-id="$id" class="$cls" package="$pkg" bounds="$bounds" />"""

    private val launcher = n("android.widget.TextView", "Some long text on the home screen", pkg = "com.sec.android.app.launcher")

    @Test fun aFinalAnswerIsReadAndClosedWithOk() {
        val xml = "<hierarchy>$launcher" + n("android.widget.TextView", "Your balance: 12,000&#10;Valid until 1405/01/01", "android:id/message") +
            n("android.widget.Button", "OK", "android:id/button1", "[400,1500][700,1600]") + "</hierarchy>"
        assertEquals("Your balance: 12,000\nValid until 1405/01/01", UssdScreen.text(xml))
        assertFalse(UssdScreen.waitsForReply(xml))
        assertEquals(550 to 1550, UssdScreen.centre(xml, "button1"))
    }

    @Test fun aMenuWaitsForAReplyInItsField() {
        val pkg = "com.samsung.android.app.telephonyui"
        val xml = "<hierarchy>" + n("android.widget.TextView", "1. Balance&#10;2. Packages", "android:id/message", pkg = pkg) +
            n("android.widget.EditText", "", "com.samsung.android.app.telephonyui:id/input_field", "[100,900][900,1000]", pkg) +
            n("android.widget.Button", "Send", "android:id/button1", pkg = pkg) + n("android.widget.Button", "Cancel", "android:id/button2", pkg = pkg) + "</hierarchy>"
        assertEquals("1. Balance\n2. Packages", UssdScreen.text(xml))
        assertTrue(UssdScreen.waitsForReply(xml))
        assertEquals("the field", 500 to 950, UssdScreen.centre(xml, null))
    }

    @Test fun nothingOfOtherAppsIsTakenForAnAnswer() {
        assertNull(UssdScreen.text("<hierarchy>$launcher</hierarchy>"))
        assertNull(UssdScreen.centre("<hierarchy>$launcher</hierarchy>", "button1"))
    }

    @Test fun aReplyIsOnlyWhatInputTextCanTypeSafely() {
        assertTrue(UssdScreen.validReply("2")); assertTrue(UssdScreen.validReply("*1#"))
        assertFalse("no shell quoting games", UssdScreen.validReply("1'; reboot")); assertFalse(UssdScreen.validReply(""))
    }

    private fun menu(text: String, field: String = "") = "<hierarchy>" + n("android.widget.TextView", text, "android:id/message") +
        n("android.widget.EditText", field, "com.android.phone:id/input_field") + n("android.widget.Button", "Send", "android:id/button1") + "</hierarchy>"

    @Test fun theSameMenuAgainAfterAReplyIsTheAnswer() {
        // A choice that is not on the menu: the carrier sends the very same menu again.
        val w = AnswerWatch("1. Balance\n2. Packages", "9")
        assertNull("the reply still in its field: the old dialog", w.see(menu("1. Balance&#10;2. Packages", "9")))
        assertNull(w.see(menu("1. Balance&#10;2. Packages", "9")))
        assertNull("gone while the carrier answers", w.see("<hierarchy>$launcher</hierarchy>"))
        assertEquals("drawn with its Send button: the answer at once", "1. Balance\n2. Packages", w.see(menu("1. Balance&#10;2. Packages")))
        assertEquals("9", UssdScreen.field(menu("1. Balance&#10;2. Packages", "9")))
    }

    @Test fun theSameMenuRedrawnInPlaceWithAnEmptyFieldIsTheAnswer() {
        val w = AnswerWatch("1. Balance", "9")
        assertNull(w.see(menu("1. Balance", "9")))
        assertEquals("1. Balance", w.see(menu("1. Balance")))
    }

    @Test fun aNewMenuAfterAReplyIsTheAnswer() {
        val w = AnswerWatch("1. Balance", "2")
        assertEquals("1. Daily\n2. Weekly", w.see(menu("1. Daily&#10;2. Weekly")))
    }

    @Test fun afterACodeAnyStableTextIsTheAnswer() {
        val w = AnswerWatch(null, null)
        assertNull(w.see("<hierarchy>$launcher</hierarchy>"))
        assertEquals("Your balance: 5", w.see(menu("Your balance: 5")))
    }

    /** Without its button (still drawing, or the "running…" progress dialog) a text must read the same twice. */
    @Test fun aDialogWithoutItsButtonNeedsTwoSameReads() {
        val running = "<hierarchy>" + n("android.widget.TextView", "USSD code running…", "android:id/message") + "</hierarchy>"
        val w = AnswerWatch(null, null)
        assertNull(w.see(running))
        assertEquals("USSD code running…", w.see(running))
        val v = AnswerWatch(null, null)
        assertNull(v.see(running))
        assertEquals("the real answer, once drawn with OK", "Balance 3", v.see(menu("Balance 3")))
    }

    /** The phone service's open dialogs from `dumpsys window windows`, hidden or not (0.1 s instead of a 3 s dump). */
    @Test fun openPhoneDialogsAreCountedFromTheWindowList() {
        val dumpsys = """
          Window #5 Window{1a u0 com.android.systemui}:
            mViewVisibility=0x0 mHaveFrame=true
          Window #6 Window{41e6c8d u0 com.android.phone}:
            mAttrs={(0,0)(wrapxwrap) ty=KEYGUARD_DIALOG}
            mViewVisibility=0x0 mHaveFrame=true mObscured=false
            mPolicyVisibility=false
          Window #9 Window{77 u0 com.android.phone}:
            mViewVisibility=0x8 mHaveFrame=true
          Window #12 Window{fb1bfb0 u0 com.android.phone}:
            mViewVisibility=0x0 mHaveFrame=true
        """.trimIndent()
        assertEquals(2, UssdScreen.openPhoneDialogs(dumpsys))
        assertEquals(0, UssdScreen.openPhoneDialogs("  Window #5 Window{1a u0 com.android.systemui}:\n    mViewVisibility=0x0"))
    }
}
