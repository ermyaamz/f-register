package app.tether.audio

import app.tether.helper.CallAudio
import app.tether.helper.CodecMic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which codec controls take a rooted Qualcomm phone's mics out of the call (Xiaomi Mi 8, custom Android 13). */
class CodecMicTest {
    // The Mi 8's mixer_paths_tavil.xml, trimmed: its call mic path (voice-dmic-ef) and others.
    private val mi8 = """
        <mixer>
          <ctl name="DMIC MUX7" value="ZERO" />
          <path name="handset-dmic-endfire">
            <ctl name="AIF1_CAP Mixer SLIM TX7" value="1" />
            <ctl name="CDC_IF TX7 MUX" value="DEC7" />
            <ctl name="ADC MUX7" value="DMIC" />
            <ctl name="DMIC MUX7" value="DMIC2" />
            <ctl name="ADC MUX8" value="DMIC" />
            <ctl name="DMIC MUX8" value="DMIC4" />
          </path>
          <path name="dmic-endfire"><path name="handset-dmic-endfire" /><ctl name="IIR0 INP0 MUX" value="DEC7" /></path>
          <path name="voice-dmic-ef"><path name="dmic-endfire" /><ctl name="DEC7 Volume" value="97" /></path>
          <path name="speaker-mic"><ctl name="AMIC MUX7" value="ADC2" /></path>
          <!-- <path name="old-mic"><ctl name="DMIC MUX9" value="DMIC1" /></path> -->
          <path name="anc-headphones"><ctl name="DMIC MUX6" value="DMIC3" /></path>
          <path name="spare-mic"><ctl name="DMIC MUX5" value="ZERO" /></path>
        </mixer>
    """.trimIndent()

    @Test fun theMicPathsSourceMuxesAreTheControls() {
        assertEquals("only mic paths, only source muxes set to an input; comments and ZERO skipped",
            listOf("DMIC MUX7", "DMIC MUX8", "AMIC MUX7"), CodecMic.controls(listOf(mi8)))
        assertEquals("seen once across files", listOf("DMIC MUX7", "DMIC MUX8", "AMIC MUX7"), CodecMic.controls(listOf(mi8, mi8)))
        assertEquals("newer codecs name them TX DMIC MUX", listOf("TX DMIC MUX0"),
            CodecMic.controls(listOf("""<path name="handset-mic"><ctl name="TX DMIC MUX0" value="DMIC1" /></path>""")))
    }

    @Test fun aPhoneWithoutThemHasNone() {
        val pal = """<mixer><path name="handset-mic"><ctl name="TX_CDC_DMA_TX_3 Channels" value="One" /></path></mixer>"""
        assertEquals(emptyList<String>(), CodecMic.controls(listOf(pal)))
        assertEquals(emptyList<String>(), CodecMic.controls(emptyList()))
    }

    @Test fun theRootScriptHoldsThemAtZeroWhileTheFlagExistsThenPutsTheHalsValueBack() {
        val s = CodecMic.script(listOf("DMIC MUX7", "DMIC MUX8"), "/data/local/tmp/flag", 60)
        assertTrue(s, s.contains("while [ -f /data/local/tmp/flag ] && [ $(date +%s) -lt \$end ]; do"))
        assertTrue(s, s.contains("last0=\$v; tinymix \"DMIC MUX7\" ZERO"))
        assertTrue(s, s.contains("last1=\$v; tinymix \"DMIC MUX8\" ZERO"))
        assertTrue("put back only where still ZERO", s.contains("[ \"$(cur \"DMIC MUX8\")\" = ZERO ] && tinymix \"DMIC MUX8\" \"\$last1\""))
        assertTrue("bounded", s.contains("+ 60 ))"))
        val sh = ProcessBuilder("sh", "-n", "-c", s).redirectErrorStream(true).start()
        assertEquals("a shell parses it: " + sh.inputStream.bufferedReader().readText(), 0, sh.waitFor())
        assertTrue("ends by itself outside a call", s.contains("grep -q \"Actual mode = MODE_NORMAL\"") && s.contains("[ \$idle -ge 2 ] && break"))
    }

    @Test(expected = IllegalArgumentException::class) fun onlyMicMuxNamesGoIntoTheRootScript() {
        CodecMic.script(listOf("DMIC MUX7\"; reboot; \""), "/f", 1)
    }

    // The Mi 8's earpiece: mixer_paths_tavil.xml feeds it from RX INT7, its mixer_paths_overlay_static.xml from RX INT0.
    private val tavilHandset = """
        <mixer>
          <path name="handset">
            <ctl name="SLIM RX0 MUX" value="AIF1_PB" />
            <ctl name="RX INT7_1 MIX1 INP0" value="RX0" />
            <ctl name="EAR SPKR PA Gain" value="G_6_DB" />
          </path>
          <path name="voice-handset"><path name="handset" /></path>
          <path name="speaker"><ctl name="RX INT8_1 MIX1 INP0" value="RX1" /></path>
          <path name="sidetone-handset"><ctl name="RX INT7 MIX2 INP" value="SRC0" /></path>
        </mixer>
    """.trimIndent()
    private val overlay = """
        <mixer>
          <path name="handset">
            <ctl name="RX INT0_1 MIX1 INP0" value="RX0" />
            <ctl name="RX INT0 DEM MUX" value="CLSH_DSM_OUT" />
          </path>
        </mixer>
    """.trimIndent()

    @Test fun theEarpiecePathsRxInputsInEveryFile() {
        assertEquals("only the earpiece paths' interpolator inputs; not the speaker, not the sidetone",
            listOf("RX INT7_1 MIX1 INP0", "RX INT0_1 MIX1 INP0"), CodecMic.earpieceControls(listOf(tavilHandset, overlay)))
        assertEquals(emptyList<String>(), CodecMic.controls(listOf(tavilHandset)))
        assertEquals(emptyList<String>(), CodecMic.earpieceControls(listOf(mi8)))
        val s = CodecMic.script(listOf("RX INT0_1 MIX1 INP0"), "/f", 1)
        assertTrue(s, s.contains("tinymix \"RX INT0_1 MIX1 INP0\" ZERO"))
    }

    @Test fun theEarpieceNoteTakesTheMicMuteToo() {
        assertEquals("codec earpiece=off mic=1 (root)", app.tether.helper.CallAudio.mergeLocal("codec earpiece=off mic=0 (root)", "codec mic=1"))
        assertEquals("codec earpiece=off mic=0 (root)", app.tether.helper.CallAudio.mergeLocal("codec earpiece=off mic=1 (root)", "codec mic=0"))
    }

    @Test fun rootIsNeverAskedBeforeTheUserTappedARootButton() {
        // #96's rule: a helper start must never bring up Magisk's prompt by itself.
        val xml = """<mixer><path name="handset-mic"><ctl name="DMIC MUX7" value="DMIC2" /></path></mixer>"""
        CodecMic.probe(CallAudio.Silence.QUALCOMM, { listOf(xml) }, rootAsked = { false })
        assertFalse(CodecMic.ready); assertFalse(CodecMic.earpieceReady)
        assertTrue(CodecMic.note, CodecMic.note.startsWith("root not asked for"))
    }
}
