package app.tether.audio

import app.tether.helper.IncallMusicModule
import app.tether.helper.IncallMusicModule.NotFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/** The call-audio module the app builds from the phone's own files (Xiaomi Mi 8, custom Android 13; made-up trims). */
class IncallMusicModuleTest {
    private val mixer = """
        <mixer>
            <ctl name="Incall_Music Audio Mixer MultiMedia2" value="0" />
            <path name="deep-buffer-playback afe-proxy"><ctl name="AFE_PCM_RX Audio Mixer MultiMedia1" value="1" /></path>
            <!-- <path name="afe-proxy-playback afe-proxy"><path name="afe-proxy-playback" /></path> -->
            <path name="incall_music_uplink">
                <ctl name="Incall_Music Audio Mixer MultiMedia2" value="1" />
            </path>
            <path name="incall_music_uplink2">
                <ctl name="Incall_Music_2 Audio Mixer MultiMedia2" value="1" />
            </path>
        </mixer>
    """.trimIndent()
    private val overlay = """<mixer><path name="handset"><ctl name="RX INT0_1 MIX1 INP0" value="RX0" /></path></mixer>"""
    private val platform = """
        <audio_platform_info>
            <pcm_ids>
                <usecase name="USECASE_AUDIO_PLAYBACK_LOW_LATENCY" type="out" id="13"/>
            </pcm_ids>
        </audio_platform_info>
    """.trimIndent()
    private val pcm = "00-00: MultiMedia1 (*) :  : playback 1 : capture 1\n00-01: MultiMedia2 (*) :  : playback 1 : capture 1\n" +
        "00-06: AFE-PROXY RX (*) :  : playback 1\n"
    private val m = mapOf("vendor/etc/mixer_paths_tavil.xml" to mixer, "vendor/etc/mixer_paths_overlay_static.xml" to overlay)
    private val p = mapOf("vendor/etc/audio_platform_info.xml" to platform)

    @Test fun theMi8GetsTheAfeProxyPathThroughInCallMusicOnItsFrontEnd() {
        val b = IncallMusicModule.build(m, p, pcm)
        assertEquals("the overlay without in-call music is left alone", setOf("vendor/etc/mixer_paths_tavil.xml", "vendor/etc/audio_platform_info.xml"), b.files.keys)
        val mx = b.files.getValue("vendor/etc/mixer_paths_tavil.xml")
        assertTrue(mx, mx.contains("<path name=\"afe-proxy-playback\">\n        <ctl name=\"Incall_Music Audio Mixer MultiMedia2\" value=\"1\" />\n" +
            "        <ctl name=\"Incall_Music_2 Audio Mixer MultiMedia2\" value=\"1\" />\n    </path>"))
        assertTrue(mx.contains("<path name=\"afe-proxy-playback afe-proxy\">\n        <path name=\"afe-proxy-playback\" />"))
        assertTrue("before incall_music_uplink", mx.indexOf("afe-proxy-playback\">") < mx.indexOf("<path name=\"incall_music_uplink\">"))
        assertTrue("the rest unchanged", mx.contains("<path name=\"incall_music_uplink2\">"))
        val pf = b.files.getValue("vendor/etc/audio_platform_info.xml")
        assertTrue(pf, pf.contains("<usecase name=\"USECASE_AUDIO_PLAYBACK_AFE_PROXY\" type=\"out\" id=\"1\"/>\n    </pcm_ids>"))
        assertTrue(b.notes.joinToString(), b.notes.any { it.contains("PCM device 1 (MultiMedia2)") })
    }

    @Test fun anExistingAfeProxyUseCaseIsMovedNotDoubled() {
        val withId = platform.replace("</pcm_ids>", "    <usecase name=\"USECASE_AUDIO_PLAYBACK_AFE_PROXY\" type=\"out\" id=\"6\"/>\n            </pcm_ids>")
        val pf = IncallMusicModule.build(m, mapOf("vendor/etc/audio_platform_info.xml" to withId), pcm).files.getValue("vendor/etc/audio_platform_info.xml")
        assertTrue(pf, pf.contains("USECASE_AUDIO_PLAYBACK_AFE_PROXY\" type=\"out\" id=\"1\"/>"))
        assertEquals(1, Regex("USECASE_AUDIO_PLAYBACK_AFE_PROXY").findAll(pf).count())
        assertFalse(pf.contains("id=\"6\""))
    }

    @Test fun phonesItIsNotForAreRefused() {
        val wired = mixer.replace("<!-- <path name=\"afe-proxy-playback afe-proxy\"><path name=\"afe-proxy-playback\" /></path> -->",
            "<path name=\"afe-proxy-playback afe-proxy\"><path name=\"afe-proxy-playback\" /></path>")
        assertTrue(assertThrows(NotFor::class.java) { IncallMusicModule.build(mapOf("a.xml" to wired), p, pcm) }.message!!.contains("does not need it"))
        assertThrows("no in-call music path", NotFor::class.java) { IncallMusicModule.build(mapOf("a.xml" to overlay), p, pcm) }
        assertThrows("front end not a PCM device", NotFor::class.java) { IncallMusicModule.build(m, p, "00-00: MultiMedia1 (*) :") }
        assertThrows("no pcm_ids", NotFor::class.java) { IncallMusicModule.build(m, mapOf("b.xml" to "<x/>"), pcm) }
        val twoFes = mixer.replace("Incall_Music_2 Audio Mixer MultiMedia2", "Incall_Music_2 Audio Mixer MultiMedia9")
        assertThrows("two front ends", NotFor::class.java) { IncallMusicModule.build(mapOf("a.xml" to twoFes), p, pcm) }
        assertThrows("a broken file is never written", NotFor::class.java) { IncallMusicModule.build(mapOf("a.xml" to mixer.replace("</mixer>", "")), p, pcm) }
        assertThrows(NotFor::class.java) { IncallMusicModule.build(emptyMap(), p, pcm) }
    }

    @Test fun theZipIsAMagiskModule() {
        val names = ArrayList<String>(); var prop = ""
        ZipInputStream(ByteArrayInputStream(IncallMusicModule.zip(IncallMusicModule.build(m, p, pcm)))).use { z ->
            while (true) { val e = z.nextEntry ?: break; names += e.name; if (e.name == "module.prop") prop = z.readBytes().decodeToString() }
        }
        assertEquals(listOf("module.prop", "system/vendor/etc/mixer_paths_tavil.xml", "system/vendor/etc/audio_platform_info.xml"), names)
        assertTrue(prop, prop.startsWith("id=tether-incall-music\n"))
    }

    @Test fun theModuleStateForTheSettingsCard() {
        fun st(root: Boolean = true, magisk: Boolean = true, update: Boolean = false, installed: Boolean = false, remove: Boolean = false,
               disable: Boolean = false, missing: Boolean = true, err: String? = null) =
            app.tether.helper.MagiskModule.stateOf(root, magisk, update, installed, remove, disable, missing, err).first
        assertEquals("available", st())
        assertEquals("not-needed", st(missing = false))
        assertEquals("not-needed", st(root = false, missing = false))
        assertEquals("no-root", st(root = false))
        assertEquals("no-magisk", st(magisk = false))
        assertEquals("not-needed", st(magisk = false, missing = false))
        assertEquals("not-for", st(err = "two front ends"))
        assertEquals("pending", st(update = true))
        assertEquals("active", st(installed = true, missing = false))
        assertEquals("inactive", st(installed = true, missing = true))
        assertEquals("inactive", st(installed = true, disable = true, missing = true))
        assertEquals("removing", st(installed = true, remove = true, missing = false))
    }

    @Test fun suIsNeverAskedBeforeTheUsersTapNorOnAPhoneWhereARouteWorks() {
        fun pre(needed: Boolean = true, ours: Boolean = false, asked: Boolean = false, su: Boolean = true) =
            app.tether.helper.MagiskModule.preRootState(needed, ours, asked, su)
        // A phone where a route into the call works (every Samsung, the Redmi Note 8, the Galaxy A05s): never offered,
        // never su, even after a tap on another phone's card or from adb.
        assertEquals("not-needed", pre(needed = false))
        assertEquals("not-needed", pre(needed = false, asked = true))
        // Needed, before any tap: what the files say, without su.
        assertEquals("available", pre())
        assertEquals("no-root", pre(su = false))
        assertEquals("active", pre(needed = false, ours = true))
        // After the user's tap (or with the module's files mounted and a tap): su may answer the rest.
        assertNull(pre(asked = true))
        assertNull(pre(needed = false, ours = true, asked = true))
    }

    // The OnePlus Nord N100 (bengal, Android 11): in-call music for SIM 1 only, on MultiMedia9 (pcm 23).
    private val n100Mixer = """
        <mixer>
            <ctl name="Incall_Music Audio Mixer MultiMedia9" value="0" />
            <path name="incall_music_uplink">
                <ctl name="Incall_Music Audio Mixer MultiMedia9" value="1" />
            </path>
            <path name="incall_music_uplink afe-proxy">
                <path name="incall_music_uplink" />
            </path>
        </mixer>
    """.trimIndent()
    private val n100Platform = """
        <audio_platform_info>
            <pcm_ids>
                <usecase name="USECASE_INCALL_MUSIC_UPLINK" type="out" id="23" />
                <usecase name="USECASE_INCALL_REC_DOWNLINK" type="in" id="23" />
            </pcm_ids>
        </audio_platform_info>
    """.trimIndent()
    private val n100Pcm = "00-05: AFE-PROXY RX msm-stub-rx-5 :  : playback 1\n00-23: MultiMedia9 (*) :  : playback 1 : capture 1\n"

    @Test fun onTheN100TheSecondSimGetsItsInCallMusicToo() {
        val b = IncallMusicModule.build(mapOf("vendor/etc/mixer_paths_qrd.xml" to n100Mixer),
            mapOf("vendor/etc/audio_platform_info_qrd.xml" to n100Platform), n100Pcm,
            card = setOf("Incall_Music Audio Mixer MultiMedia9", "Incall_Music_2 Audio Mixer MultiMedia9"))
        val mx = b.files.getValue("vendor/etc/mixer_paths_qrd.xml")
        assertTrue(mx, mx.contains("<path name=\"incall_music_uplink2\">\n        <ctl name=\"Incall_Music_2 Audio Mixer MultiMedia9\" value=\"1\" />"))
        assertTrue("the path SIM 2's writes failed on", mx.contains("<path name=\"incall_music_uplink2 afe-proxy\">"))
        assertTrue("the AFE proxy feeds both SIMs", Regex("""<path name="afe-proxy-playback">\s*<ctl name="Incall_Music Audio Mixer MultiMedia9" value="1" />\s*<ctl name="Incall_Music_2 Audio Mixer MultiMedia9" value="1" />""").containsMatchIn(mx))
        val pf = b.files.getValue("vendor/etc/audio_platform_info_qrd.xml")
        assertTrue(pf, pf.contains("<usecase name=\"USECASE_INCALL_MUSIC_UPLINK2\" type=\"out\" id=\"23\"/>"))
        assertTrue(pf.contains("<usecase name=\"USECASE_AUDIO_PLAYBACK_AFE_PROXY\" type=\"out\" id=\"23\"/>"))
    }

    @Test fun theSecondSimIsLeftAloneWhereTheCardLacksItsMixerOrThePathExists() {
        val noCard = IncallMusicModule.build(mapOf("vendor/etc/mixer_paths_qrd.xml" to n100Mixer),
            mapOf("vendor/etc/audio_platform_info_qrd.xml" to n100Platform), n100Pcm)
        assertFalse(noCard.files.values.any { it.contains("incall_music_uplink2") || it.contains("USECASE_INCALL_MUSIC_UPLINK2") })
        // The Mi 8 has both paths: nothing new for SIM 2.
        val mi8 = IncallMusicModule.build(m, p, pcm, card = setOf("Incall_Music_2 Audio Mixer MultiMedia2"))
        assertFalse(mi8.files.values.any { it.contains("in-call music for the second SIM") || it.contains("USECASE_INCALL_MUSIC_UPLINK2") })
    }

    @Test fun theCardsControlNamesComeFromTinymixsListing() {
        // tinymix's listing as on the N100: a header, then ctl, type, num, the name padded with spaces, the value.
        val listing = "Mixer name: 'bengal-qrd-snd-card'\nNumber of controls: 3\nctl\ttype\tnum\tname                                     value\n" +
            "0\tINT\t3\tVoice Rx Device Mute                     -1 -1 -1\n" +
            "1\tBOOL\t1\tIncall_Music_2 Audio Mixer MultiMedia9   Off\n" +
            "2\tENUM\t1\tTX DEC0 MUX                              MSM_DMIC\n"
        val names = IncallMusicModule.controlNames(listing)
        assertTrue("Incall_Music_2 Audio Mixer MultiMedia9" in names)
        assertTrue("Voice Rx Device Mute" in names)
        assertTrue("TX DEC0 MUX" in names)
        assertFalse("values are not part of the name", names.any { it.endsWith("Off") || it.contains("-1") })
        assertTrue("no listing, no names", IncallMusicModule.controlNames("").isEmpty())
    }
}
