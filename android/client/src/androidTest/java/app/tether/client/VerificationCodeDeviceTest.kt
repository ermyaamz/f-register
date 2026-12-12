package app.tether.client

import androidx.test.platform.app.InstrumentationRegistry
import app.tether.client.model.VerificationCode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Android's ICU regex engine differs from the host JVM used by the unit tests. */
class VerificationCodeDeviceTest {
    @Test fun ordinaryIncomingTextCanInitializeTheExtractor() {
        assertNull(VerificationCode.extract("An ordinary incoming text"))
    }

    @Test fun recognizesGroupedCodesWithANonBreakingSpace() {
        assertEquals("123456", VerificationCode.extract("OTP: 123\u00A0456"))
    }

    @Test fun matchesTheSharedOtpVectorsOnAndroid() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val json = assets.open("vectors.json").bufferedReader().use { it.readText() }
        val vectors = JSONObject(json).getJSONArray("otp")
        for (i in 0 until vectors.length()) {
            val vector = vectors.getJSONObject(i)
            val text = vector.getString("text")
            assertEquals(text, if (vector.isNull("code")) null else vector.getString("code"), VerificationCode.extract(text))
        }
    }
}
