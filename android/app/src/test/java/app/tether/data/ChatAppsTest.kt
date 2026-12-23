package app.tether.data

import app.tether.core.Phone
import app.tether.core.numberKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ChatAppsTest {
    @Test fun aWhatsAppRowGivesItsNumber() =
        assertEquals(numberKey("0912 123 4567"), ChatApps.key(ChatApps.WHATSAPP, "989121234567@s.whatsapp.net", "Message"))

    @Test fun aWhatsAppGroupOrHiddenIdIsNoNumber() {
        assertNull(ChatApps.key(ChatApps.WHATSAPP, "120363000000000000@g.us", null))
        assertNull(ChatApps.key(ChatApps.WHATSAPP, "98765432101234@lid", null))
        assertNull(ChatApps.key(ChatApps.WHATSAPP, null, null))
    }

    @Test fun aTelegramRowGivesItsNumberWhateverTheTextAround() {
        assertEquals(numberKey("+989121234567"), ChatApps.key(ChatApps.TELEGRAM, "55501", "Message +989121234567"))
        assertEquals(numberKey("+989121234567"), ChatApps.key(ChatApps.TELEGRAM, "55501", "+98 912 123 4567"))
        assertNull(ChatApps.key(ChatApps.TELEGRAM, "55501", "Telegram"))
    }

    @Test fun aNumberWithoutChatAppsIsSentAsBefore() {
        assertFalse(Phone("+10000000002", "mobile").json().has("apps"))
        assertEquals("tg", Phone("+10000000002", "mobile", null, listOf("tg", "wa")).json().getJSONArray("apps").getString(0))
    }
}
