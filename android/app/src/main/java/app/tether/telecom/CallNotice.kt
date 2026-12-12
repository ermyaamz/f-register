package app.tether.telecom

/** The Android phone's own call notification (TetherInCallService.showCallUi). */
object CallNotice {
    /**
     * Whether the notification may use `Notification.CallStyle`: Android 12+, and only with a full-screen intent. The
     * in-call service is not a foreground service, and Android refuses a CallStyle notification without one of the two
     * with an exception, which ended the whole app and its Bluetooth link with it as soon as a client answered or dialed
     * a call while "show the call screen" was off (issue #43: Galaxy A72, Android 14, the call stayed on the phone and
     * the link came back only after the call). Without the full-screen intent the plain call notification is used, with
     * the same buttons.
     */
    fun usesCallStyle(sdk: Int, fullScreen: Boolean): Boolean = sdk >= 31 && fullScreen
}
