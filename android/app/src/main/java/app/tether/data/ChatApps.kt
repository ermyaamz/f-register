package app.tether.data

import app.tether.core.numberKey

/** How WhatsApp and Telegram mark, in the phone's contacts, the numbers that have an account with them. */
object ChatApps {
    const val WHATSAPP = "wa"
    const val TELEGRAM = "tg"

    val MIMES: Map<String, String> = mapOf(
        "vnd.android.cursor.item/vnd.com.whatsapp.profile" to WHATSAPP,
        "vnd.android.cursor.item/vnd.com.whatsapp.w4b.profile" to WHATSAPP,
        "vnd.android.cursor.item/vnd.org.telegram.messenger.android.profile" to TELEGRAM,
    )

    /** [numberKey] of a row's number: WhatsApp keeps "989121234567@s.whatsapp.net" in data1, Telegram "… +989121234567" in data3. */
    fun key(app: String, data1: String?, data3: String?): String? {
        val text = if (app == WHATSAPP) data1?.takeIf { it.endsWith("@s.whatsapp.net") }?.substringBefore('@') else data3
        val key = numberKey(text ?: return null)
        return key.takeIf { it.length >= 7 }
    }
}
