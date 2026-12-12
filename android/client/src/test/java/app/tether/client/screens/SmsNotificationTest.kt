package app.tether.client.screens

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ClipDescription
import android.content.ClipboardManager
import app.tether.client.NotificationActions
import app.tether.client.Notifier
import app.tether.client.R
import app.tether.client.screens.ClientFixture.ADA
import app.tether.client.screens.ClientFixture.ADA_THREAD
import app.tether.client.screens.ClientFixture.app
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

@RunWith(ScreenRunner::class)
class SmsNotificationTest {
    private val notifications get() = shadowOf(app.getSystemService(NotificationManager::class.java))
    private val clipboard get() = app.getSystemService(ClipboardManager::class.java)
    private fun actions(): List<Notification.Action> =
        notifications.getNotification(Notifier.TAG_SMS, ADA_THREAD.toInt()).actions.toList()

    private fun tap(action: Notification.Action) {
        // Robolectric doesn't dispatch the notification's explicit PendingIntent to a manifest-only receiver.
        val intent = shadowOf(action.actionIntent).savedIntent
        assertEquals(NotificationActions::class.java.name, intent.component?.className)
        NotificationActions().onReceive(app, intent)
    }

    @Before fun setUp() {
        Screens.fresh()
        ClientFixture.paired()
        ClientFixture.data()
    }

    @Test fun codeActionCopiesWithoutOpeningOrMarkingTheConversationRead() {
        ClientFixture.receiveSms(31, ADA_THREAD, ADA, "کد تأیید شما: ۰۱۲۳۴۵")
        val actions = actions()
        assertEquals(listOf(R.string.copy_code, R.string.reply, R.string.mark_read).map { app.getString(it) },
            actions.map { it.title.toString() })
        val action = actions.first()
        assertTrue(action.isAuthenticationRequired)
        assertTrue(action.actionIntent.isImmutable)
        val receiver = shadowOf(action.actionIntent).savedIntent.component!!
        assertFalse(app.packageManager.getReceiverInfo(receiver, android.content.pm.PackageManager.ComponentInfoFlags.of(0)).exported)
        assertNull(clipboard.primaryClip)

        tap(action)
        val clip = clipboard.primaryClip!!
        assertEquals("012345", clip.getItemAt(0).text.toString())
        assertTrue(clip.description.extras!!.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        assertTrue(app.state.sms.any { it.id == 31L && !it.read })
        assertNull(Screens.started())
    }

    @Test fun aNewSmsReplacesTheCopyActionWithoutReusingAnotherCodesIntent() {
        ClientFixture.receiveSms(31, ADA_THREAD, ADA, "Your code: 012345")
        val first = actions().first()
        ClientFixture.receiveSms(32, ADA_THREAD, ADA, "Your code: 482913")
        val second = actions().first()
        assertNotEquals(first.actionIntent, second.actionIntent)

        tap(second)
        assertEquals("482913", clipboard.primaryClip!!.getItemAt(0).text.toString())
        tap(first)
        assertEquals("012345", clipboard.primaryClip!!.getItemAt(0).text.toString())

        ClientFixture.receiveSms(33, ADA_THREAD, ADA, "Room 7741")
        assertEquals(listOf(R.string.reply, R.string.mark_read).map { app.getString(it) },
            actions().map { it.title.toString() })
    }

    @Test fun aLockedDeviceDoesNotCopyTheCode() {
        ClientFixture.receiveSms(31, ADA_THREAD, ADA, "Your code: 012345")
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(true)
        tap(actions().first())
        assertNull(clipboard.primaryClip)
    }
}
