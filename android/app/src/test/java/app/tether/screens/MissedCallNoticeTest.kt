package app.tether.screens

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.telecom.TelecomManager
import app.tether.R
import app.tether.screens.PhoneFixture.ADA
import app.tether.screens.PhoneFixture.app
import app.tether.telecom.MissedCallReceiver
import app.tether.telecom.MissedCalls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowBroadcastPendingResult
import org.robolectric.util.ReflectionHelpers

/** The missed-call notification Telecom leaves to the default phone app, end to end from Telecom's broadcast. */
@RunWith(ScreenRunner::class)
class MissedCallNoticeTest {
    private fun s(id: Int, vararg args: Any) = app.getString(id, *args)
    private val nm get() = shadowOf(app.getSystemService(NotificationManager::class.java))

    @Before fun setUp() {
        Screens.fresh()
        PhoneFixture.providers(contacts = mapOf(ADA to "Ada Test"))
    }

    /** Telecom's broadcast to the default phone app, delivered to the receiver as Android delivers it (goAsync works). */
    private fun telecomSays(count: Int, num: String?) {
        val i = Intent(TelecomManager.ACTION_SHOW_MISSED_CALLS_NOTIFICATION)
            .putExtra(TelecomManager.EXTRA_NOTIFICATION_COUNT, count).apply { num?.let { putExtra(TelecomManager.EXTRA_NOTIFICATION_PHONE_NUMBER, it) } }
        val r = MissedCallReceiver()
        ReflectionHelpers.callInstanceMethod<Any>(r, "setPendingResult",
            ReflectionHelpers.ClassParameter.from(android.content.BroadcastReceiver.PendingResult::class.java, ReflectionHelpers.callStaticMethod<Any>(ShadowBroadcastPendingResult::class.java, "create",
                ReflectionHelpers.ClassParameter.from(Integer.TYPE, 0), ReflectionHelpers.ClassParameter.from(String::class.java, null),
                ReflectionHelpers.ClassParameter.from(android.os.Bundle::class.java, null), ReflectionHelpers.ClassParameter.from(java.lang.Boolean.TYPE, false))))
        r.onReceive(app, i)
        Screens.idle()
    }

    private fun shown(): Notification? = nm.getNotification(MissedCalls.NOTIF_ID)

    private fun waitFor(test: (Notification?) -> Boolean) = Screens.settle(5000) { test(shown()) }

    @Test fun oneMissedCallShowsTheCallerAndCallBack() {
        telecomSays(1, ADA)
        waitFor { it != null }
        val n = shown()!!
        assertEquals(s(R.string.missed_one), n.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("the contact's name", "Ada Test", n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals(Notification.CATEGORY_MISSED_CALL, n.category)
        assertEquals(listOf(s(R.string.missed_call_back)), n.actions.map { it.title.toString() })
        // Without Telecom's own call-back intent, Call back opens the dial pad with the number.
        val back = shadowOf(n.actions[0].actionIntent).savedIntent
        assertEquals(Intent.ACTION_DIAL, back.action)
        assertEquals(ADA, back.data?.schemeSpecificPart)
    }

    @Test fun severalMissedCallsAreCounted() {
        telecomSays(3, null)
        waitFor { it != null }
        val n = shown()!!
        assertEquals(app.resources.getQuantityString(R.plurals.missed_many, 3, 3), n.extras.getString(Notification.EXTRA_TITLE))
        assertTrue("no call back for several callers", n.actions.isNullOrEmpty())
    }

    @Test fun aWithheldNumberHasNoCallBack() {
        telecomSays(1, "-2")
        waitFor { it != null }
        val n = shown()!!
        assertEquals(s(R.string.unknown_caller), n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertTrue(n.actions.isNullOrEmpty())
    }

    @Test fun seenCallsTakeTheNotificationBack() {
        telecomSays(1, ADA)
        waitFor { it != null }
        assertNotNull(shown())
        telecomSays(0, null)
        waitFor { it == null }
        assertNull(shown())
    }
}
