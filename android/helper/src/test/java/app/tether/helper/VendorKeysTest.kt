package app.tether.helper

import app.tether.helper.CallAudio.Silence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which vendor call keys the helper writes, per silence method (CallAudio.Silence), and which call-audio methods each
 * Android version offers. The keys are the dangerous part: on a Samsung with a Qualcomm chip (Galaxy A73, issue #13)
 * Samsung's keys left the voice PCM device busy, so the phone's own calls had no audio until a reboot.
 */
class VendorKeysTest {
    @Test fun samsungExynosMutesEarpieceAndOptionallyTheMic() {
        assertEquals(listOf("l_voice_rx_control_mode=1", "l_voice_tx_control_mode=0"), CallAudio.localKeys(Silence.SAMSUNG, muted = true, mic = false))
        assertEquals(listOf("l_voice_rx_control_mode=1", "l_voice_tx_control_mode=1"), CallAudio.localKeys(Silence.SAMSUNG, muted = true, mic = true))
        assertEquals("restoring always unmutes both", listOf("l_voice_rx_control_mode=0", "l_voice_tx_control_mode=0"),
            CallAudio.localKeys(Silence.SAMSUNG, muted = false, mic = true))
    }

    @Test fun mediatekUsesItsSpeechCallKeys() {
        assertEquals(listOf("Set_SpeechCall_DL_Mute=1", "Set_SpeechCall_UL_Mute=1"), CallAudio.localKeys(Silence.MEDIATEK, muted = true, mic = true))
        assertEquals(listOf("Set_SpeechCall_DL_Mute=1", "Set_SpeechCall_UL_Mute=0"), CallAudio.localKeys(Silence.MEDIATEK, muted = true, mic = false))
        assertEquals(listOf("Set_SpeechCall_DL_Mute=0", "Set_SpeechCall_UL_Mute=0"), CallAudio.localKeys(Silence.MEDIATEK, muted = false, mic = false))
    }

    @Test fun qualcommAndOthersNeverGetAVendorKeyInACall() {
        for (s in listOf(Silence.QUALCOMM, Silence.OTHER)) {
            for (muted in listOf(true, false)) for (mic in listOf(true, false))
                assertTrue("$s muted=$muted mic=$mic", CallAudio.localKeys(s, muted, mic).isEmpty())
            assertNull("$s has no microphone key", CallAudio.micKey(s, true))
            assertNull(CallAudio.micKey(s, false))
        }
    }

    @Test fun samsungQualcommMutesOnlyTheEarpieceThroughTheQualcommHal() {
        // A Galaxy A73 (One UI 8, 2026-12-07): the earpiece went silent in a real bridged call and came back, the far end
        // still reached the iPhone. Never Samsung's l_voice keys there (#13), and no mic key (the mic goes through Telecom).
        for (mic in listOf(true, false)) {
            assertEquals(listOf("device_mute=true;direction=rx"), CallAudio.localKeys(Silence.SAMSUNG_QUALCOMM, muted = true, mic = mic))
            assertEquals(listOf("device_mute=false;direction=rx"), CallAudio.localKeys(Silence.SAMSUNG_QUALCOMM, muted = false, mic = mic))
        }
        for (muted in listOf(true, false)) for (mic in listOf(true, false))
            assertTrue(CallAudio.localKeys(Silence.SAMSUNG_QUALCOMM, muted, mic).none { it.startsWith("l_voice") })
        assertNull(CallAudio.micKey(Silence.SAMSUNG_QUALCOMM, true)); assertNull(CallAudio.micKey(Silence.SAMSUNG_QUALCOMM, false))
    }

    @Test fun theMicrophoneKeyAlone() {
        assertEquals("l_voice_tx_control_mode=1", CallAudio.micKey(Silence.SAMSUNG, true))
        assertEquals("l_voice_tx_control_mode=0", CallAudio.micKey(Silence.SAMSUNG, false))
        assertEquals("Set_SpeechCall_UL_Mute=1", CallAudio.micKey(Silence.MEDIATEK, true))
        assertEquals("Set_SpeechCall_UL_Mute=0", CallAudio.micKey(Silence.MEDIATEK, false))
        // The mic key is the same key localCallAudio writes for the mic, so an undo through either agrees.
        assertEquals(CallAudio.localKeys(Silence.SAMSUNG, true, true)[1], CallAudio.micKey(Silence.SAMSUNG, true))
        assertEquals(CallAudio.localKeys(Silence.MEDIATEK, true, true)[1], CallAudio.micKey(Silence.MEDIATEK, true))
    }

    @Test fun aStartingHelperRestoresOnlyToZero() {
        // Written back only when the marker says a helper set them (VendorKeys.pending): then always to 0.
        assertEquals(listOf("Set_SpeechCall_DL_Mute=0", "Set_SpeechCall_UL_Mute=0"), CallAudio.restoreKeys(Silence.MEDIATEK))
        for (s in listOf(Silence.SAMSUNG, Silence.SAMSUNG_QUALCOMM, Silence.QUALCOMM, Silence.OTHER))
            assertEquals("$s: Samsung's keys (a 1.2.x helper may have set them)", listOf("l_voice_rx_control_mode=0", "l_voice_tx_control_mode=0"), CallAudio.restoreKeys(s))
        for (s in Silence.entries) assertTrue(CallAudio.restoreKeys(s).all { it.endsWith("=0") })
    }

    @Test fun callAudioMethodsPerAndroidVersion() {
        // Android 8-10: the shell may not capture a call (status helper.audio "unavailable").
        for (sdk in listOf(26, 28, 29)) {
            assertTrue(CallAudio.captureMethodsFor(sdk).isEmpty())
            assertTrue(CallAudio.injectMethodsFor(sdk) { error("not asked below 13") }.isEmpty())
        }
        // 11-12: voice-call capture and the incall-music injection (best effort, "fallback").
        for (sdk in listOf(30, 31, 32)) {
            assertEquals(listOf("voice_downlink", "voice_call", "telephony_rx"), CallAudio.captureMethodsFor(sdk))
            assertEquals(listOf("telephony_tx"), CallAudio.injectMethodsFor(sdk) { error("not asked below 13") })
        }
        // 13+: the interception API first ("full").
        assertEquals(listOf("intercept", "voice_downlink", "telephony_rx", "voice_call"), CallAudio.captureMethodsFor(33))
        assertEquals(listOf("intercept", "telephony_tx", "policy_mix"), CallAudio.injectMethodsFor(36) { false })
        assertEquals("an interception uplink that goes nowhere is never used to inject",
            listOf("telephony_tx", "policy_mix"), CallAudio.injectMethodsFor(33) { true })
        // No route reaches the call at all (Xiaomi Mi 8, custom Android 13): nothing is tried, on 11-12 too.
        assertTrue(CallAudio.injectMethodsFor(33, unwired = { true }) { true }.isEmpty())
        assertTrue(CallAudio.injectMethodsFor(31, unwired = { true }) { error("not asked below 13") }.isEmpty())
        assertTrue(CallAudio.injectMethodsFor(29, unwired = { error("not asked below 11") }) { error("not asked below 13") }.isEmpty())
        assertEquals(CallAudio.MIN_SDK_AUDIO, 30); assertEquals(CallAudio.FULL_SDK_AUDIO, 33)
    }
}
