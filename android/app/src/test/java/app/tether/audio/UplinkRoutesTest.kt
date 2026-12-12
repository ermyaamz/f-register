package app.tether.audio

import app.tether.helper.UplinkRoutes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which uplink injection routes a Qualcomm phone's mixer configuration wires up (Redmi Note 8, custom Android 16). */
class UplinkRoutesTest {
    // The Redmi Note 8's mixer_paths_idp.xml: in-call music is wired, the AFE proxy playback is not.
    private val redmi = """
        <mixer>
          <path name="deep-buffer-playback afe-proxy"><ctl name="AFE_PCM_RX Audio Mixer MultiMedia1" value="1" /></path>
          <path name="incall_music_uplink"><ctl name="Incall_Music Audio Mixer MultiMedia9" value="1" /></path>
          <path name="incall_music_uplink afe-proxy"><path name="incall_music_uplink" /></path>
        </mixer>
    """.trimIndent()
    private val wired = """
        <mixer>
          <path name="afe-proxy-playback afe-proxy"><ctl name="AFE_PCM_RX Audio Mixer MultiMedia9" value="1" /></path>
          <path name="incall_music_uplink"><ctl name="Incall_Music Audio Mixer MultiMedia9" value="1" /></path>
        </mixer>
    """.trimIndent()
    // Newer Qualcomm PAL / AudioReach phones define only codec device paths in mixer_paths*.xml (no usecase paths).
    private val pal = """
        <mixer>
          <path name="speaker"><ctl name="RX_MACRO RX0 MUX" value="AIF1_PB" /></path>
          <path name="handset"><ctl name="EAR_RDAC Switch" value="1" /></path>
        </mixer>
    """.trimIndent()
    private val all = listOf("intercept", "telephony_tx", "policy_mix")

    @Test fun aMixerWithoutTheAfeProxyPathLeavesTheInterceptionTrackUnwired() {
        assertTrue(UplinkRoutes.afeProxyMissing(listOf(redmi)))
        assertEquals("in-call music first", listOf("telephony_tx", "policy_mix"), UplinkRoutes.injectOrder(all, interceptDead = true))
    }

    @Test fun anyFileWithThePathOrWithoutLegacyUsecasesKeepsTheInterceptionApi() {
        assertFalse(UplinkRoutes.afeProxyMissing(listOf(wired)))
        assertFalse("one of several configurations has it", UplinkRoutes.afeProxyMissing(listOf(redmi, wired)))
        assertFalse("nothing readable: no change", UplinkRoutes.afeProxyMissing(emptyList()))
        assertFalse("PAL mixer config has no legacy usecase paths: keep intercept", UplinkRoutes.afeProxyMissing(listOf(pal)))
        assertTrue("a lookalike name is not the path", UplinkRoutes.afeProxyMissing(listOf("""<path name="incall_music_uplink"><path name="afe-proxy-playbackx">""")))
        assertEquals(all, UplinkRoutes.injectOrder(all, interceptDead = false))
    }

    // The Xiaomi Mi 8's /vendor/etc/audio_policy_configuration.xml (sdm845, custom Android 13), trimmed: an in-call music
    // port is declared, but only voice_tx feeds Telephony Tx. Its HAL then played telephony_tx on afe-proxy-playback.
    private val mi8Policy = """
        <audioPolicyConfiguration version="1.0" xmlns:xi="http://www.w3.org/2001/XInclude">
          <modules><module name="primary" halVersion="3.0">
            <mixPorts>
              <mixPort name="primary output" role="source" flags="AUDIO_OUTPUT_FLAG_PRIMARY"/>
              <mixPort name="voice_tx" role="source">
                <profile name="" format="AUDIO_FORMAT_PCM_16_BIT" samplingRates="8000,16000,48000" channelMasks="AUDIO_CHANNEL_OUT_MONO"/>
              </mixPort>
              <mixPort name="incall_music" role="source"
                       flags="AUDIO_OUTPUT_FLAG_DIRECT|AUDIO_OUTPUT_FLAG_INCALL_MUSIC">
                <profile name="" format="AUDIO_FORMAT_PCM_16_BIT" samplingRates="8000,16000,48000" channelMasks="AUDIO_CHANNEL_OUT_MONO"/>
              </mixPort>
            </mixPorts>
            <devicePorts>
              <devicePort tagName="Speaker" type="AUDIO_DEVICE_OUT_SPEAKER" role="sink"/>
              <devicePort tagName="Telephony Tx" type="AUDIO_DEVICE_OUT_TELEPHONY_TX" role="sink"/>
            </devicePorts>
            <routes>
              <route type="mix" sink="Speaker" sources="primary output,incall_music"/>
              <!-- <route type="mix" sink="Telephony Tx" sources="voice_tx,incall_music"/> -->
              <route type="mix" sink="Telephony Tx"
                     sources="voice_tx"/>
            </routes>
          </module></modules>
        </audioPolicyConfiguration>
    """.trimIndent()
    // The same file with the in-call music port in the route, as a configuration that routes it has.
    private val mi8Patched = mi8Policy.replace("sources=\"voice_tx\"/>", "sources=\"voice_tx,incall_music\"/>")

    @Test fun anAudioPolicyThatRoutesNoInCallMusicToTheUplinkLeavesNoMethod() {
        assertTrue("only voice_tx feeds Telephony Tx; a commented-out route does not count", UplinkRoutes.incallMusicUnrouted(listOf(mi8Policy)))
        assertEquals("nothing reaches the call", emptyList<String>(), UplinkRoutes.injectOrder(all, interceptDead = true, incallMusicDead = true))
        assertEquals("a saved choice brings nothing back", emptyList<String>(), UplinkRoutes.fixedOrAuto("telephony_tx", emptyList()))
        assertTrue(UplinkRoutes.UNWIRED_WHY.contains("incall_music"))
    }

    @Test fun anInCallMusicRouteOrNoTelephonyRouteKeepsTheMethods() {
        assertFalse("patched: in-call music feeds Telephony Tx", UplinkRoutes.incallMusicUnrouted(listOf(mi8Patched)))
        assertFalse("one of several configurations routes it", UplinkRoutes.incallMusicUnrouted(listOf(mi8Policy, mi8Patched)))
        assertFalse("nothing readable: no change", UplinkRoutes.incallMusicUnrouted(emptyList()))
        assertFalse("no route to Telephony Tx: nothing known", UplinkRoutes.incallMusicUnrouted(listOf(mi8Policy.replace("AUDIO_DEVICE_OUT_TELEPHONY_TX", "AUDIO_DEVICE_OUT_EARPIECE"))))
        val otherNames = mi8Patched.replace("incall_music", "incall-music-port").replace("Telephony Tx", "Call Uplink")
        assertFalse("ports are matched by flag and device type, not by name", UplinkRoutes.incallMusicUnrouted(listOf(otherNames)))
        assertEquals("the in-call music route alone does not drop telephony_tx", listOf("telephony_tx", "policy_mix"),
            UplinkRoutes.injectOrder(all, interceptDead = true, incallMusicDead = false))
        assertEquals("a wired interception route keeps everything", all, UplinkRoutes.injectOrder(all, interceptDead = false, incallMusicDead = true))
    }

    @Test fun onlyANonSamsungQualcommWithNeitherRouteCountsAsUnwired() {
        assertTrue(UplinkRoutes.unwired(legacyQualcomm = true, interceptDead = true) { listOf(mi8Policy) })
        // A Samsung with a Qualcomm chip (Galaxy A05s: no afe-proxy-playback path, telephony_tx heard by the far end)
        // keeps its methods whatever its policy says; the policy is not even read.
        assertFalse(UplinkRoutes.unwired(legacyQualcomm = false, interceptDead = true) { error("not read on a Samsung") })
        assertFalse("a wired interception route: the policy is not read",
            UplinkRoutes.unwired(legacyQualcomm = true, interceptDead = false) { error("not read") })
        assertFalse("a per-SKU policy that routes in-call music keeps the methods",
            UplinkRoutes.unwired(legacyQualcomm = true, interceptDead = true) { listOf(mi8Policy, mi8Patched) })
        assertFalse("nothing readable", UplinkRoutes.unwired(legacyQualcomm = true, interceptDead = true) { emptyList() })
    }

    @Test fun aSavedInterceptChoiceIsIgnoredWhereItGoesNowhere() {
        // The self-test used to choose intercept here (its check reads the same proxy) and the app kept that choice.
        val live = UplinkRoutes.injectOrder(all, interceptDead = true)
        assertEquals(live, UplinkRoutes.fixedOrAuto("intercept", live))
        assertEquals("the choice first, the others after it (issue #14)", listOf("telephony_tx", "policy_mix"), UplinkRoutes.fixedOrAuto("telephony_tx", live))
        assertEquals(live, UplinkRoutes.fixedOrAuto("auto", live))
        assertEquals(all, UplinkRoutes.fixedOrAuto("intercept", all))
        assertEquals(listOf("policy_mix", "intercept", "telephony_tx"), UplinkRoutes.fixedOrAuto("policy_mix", all))
    }
}
