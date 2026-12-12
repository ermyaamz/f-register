package app.tether.screens

import android.app.Notification
import android.app.NotificationManager
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager

/**
 * A NotificationManager that refuses every CallStyle notification as Android 12+ does for an app that is neither a
 * foreground service nor using a full-screen intent (issue #43); everything else is posted as usual.
 */
@Implements(NotificationManager::class)
class RefusingCallStyle : ShadowNotificationManager() {
    @Implementation
    override fun notify(tag: String?, id: Int, notification: Notification) {
        if (notification.extras.getString(Notification.EXTRA_TEMPLATE)?.contains("CallStyle") == true)
            throw IllegalArgumentException("CallStyle notifications must be for a foreground service or user initated job or use a fullScreenIntent.")
        super.notify(tag, id, notification)
    }
}
