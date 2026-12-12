package app.tether.client

import app.tether.client.model.VerificationCode
import app.tether.client.model.verificationCode
import app.tether.core.Sms
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The iPhone's one-time-code rules (TetherCore OTPExtractor), held to the same vectors. */
class VerificationCodeTest {
    @Test fun matchesTheSharedOtpVectors() {
        val json = checkNotNull(javaClass.classLoader?.getResourceAsStream("vectors.json"))
            .bufferedReader().use { it.readText() }
        val vectors = JSONObject(json).getJSONArray("otp")
        assertTrue("the shared corpus is in protocol/vectors.json › otp", vectors.length() >= 50)
        for (i in 0 until vectors.length()) {
            val vector = vectors.getJSONObject(i)
            val text = vector.getString("text")
            assertEquals(text, if (vector.isNull("code")) null else vector.getString("code"), VerificationCode.extract(text))
        }
    }

    @Test fun onlyIncomingTextsOfferACode() {
        fun sms(box: Int) = Sms(1, 1, "+10000000001", "Your code: ۰۱۲-۳۴۵", 0, box, false, null)
        assertEquals("012345", sms(1).verificationCode())
        assertNull(sms(2).verificationCode())
    }
}
