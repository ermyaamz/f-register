package app.tether.helper

/**
 * Which routes into the call's uplink this phone's audio configuration actually wires up.
 *
 * On a Qualcomm HAL the interception API's uplink track (`getCallUplinkInjectionAudioTrack`) plays on the AFE proxy
 * (usecase `afe-proxy-playback`, device `voice-tx`). A vendor mixer configuration without an `afe-proxy-playback` path
 * leaves that track connected to nothing: the HAL logs "unable to find path 'afe-proxy-playback afe-proxy'" and the far
 * end hears none of the iPhone, while VOICE_UPLINK, which reads the same proxy, still "hears" it, so neither the
 * self-test nor the in-call check notices. Seen on a Redmi Note 8 (trinket, custom Android 16, 2026-11-25), where the
 * in-call music route (`incall_music_uplink`, used by the `telephony_tx` method) does reach the far end.
 */
object UplinkRoutes {
    private val afeProxyPlayback = Regex("""<path\s+name\s*=\s*"afe-proxy-playback[ "]""")
    private val incallMusicUplink = Regex("""<path\s+name\s*=\s*"incall[_-]music[_-]uplink[2 "]""")

    /**
     * True only when the mixer configurations define the legacy Qualcomm in-call music usecase (`incall_music_uplink`,
     * used by `telephony_tx`) and none of them defines an `afe-proxy-playback` path. Requiring `incall_music_uplink`
     * avoids false positives on newer Qualcomm PAL / AudioReach phones whose `mixer_paths*.xml` defines only codec
     * device paths and no usecase paths at all (nothing read, or any file with `afe-proxy-playback`, also counts as
     * wired: the interception API is then used as before).
     */
    fun afeProxyMissing(mixerPaths: List<String>): Boolean =
        mixerPaths.any { incallMusicUplink.containsMatchIn(it) } && mixerPaths.none { afeProxyPlayback.containsMatchIn(it) }

    private val comment = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL)
    private val portOrRoute = Regex("""<(mixPort|devicePort|route)\b[^>]*>""")
    private fun attr(tag: String, name: String): String? = Regex("""\s$name\s*=\s*"([^"]*)"""").find(tag)?.groupValues?.get(1)

    /**
     * True when the audio policy feeds the call's uplink (the `AUDIO_DEVICE_OUT_TELEPHONY_TX` device port) from no mix
     * port flagged `AUDIO_OUTPUT_FLAG_INCALL_MUSIC`: some configuration routes to Telephony Tx, and none of those routes
     * lists an in-call music port among its sources. On a phone without an `afe-proxy-playback` mixer path
     * ([afeProxyMissing]) that is the sign `telephony_tx` goes nowhere either. Seen on a Xiaomi Mi 8 (sdm845, custom
     * Android 13, 2026-12-05): route `sources="voice_tx"` only, and the HAL opened the track as `afe-proxy-playback`
     * ("unable to find path 'afe-proxy-playback afe-proxy'"), the far end hearing only the phone's own microphone. Its HAL
     * does so for every stream to Telephony Tx: with the route and the port patched in, the in-call music output too, so
     * a routed port is no proof (the Redmi Note 8, where `telephony_tx` works, is taken to route it). What made the Mi 8
     * work is the missing mixer path (tools/magisk-incall-music.sh), after which [afeProxyMissing] is false.
     * Nothing read, or no route to Telephony Tx, counts as routed.
     */
    fun incallMusicUnrouted(policies: List<String>): Boolean {
        var txRoute = false
        for (xml in policies) {
            val tags = portOrRoute.findAll(comment.replace(xml, "")).map { it.value }.toList()
            val music = tags.filter { it.startsWith("<mixPort") && attr(it, "flags")?.contains("AUDIO_OUTPUT_FLAG_INCALL_MUSIC") == true }
                .mapNotNull { attr(it, "name") }.toSet()
            val tx = tags.filter { it.startsWith("<devicePort") && attr(it, "type") == "AUDIO_DEVICE_OUT_TELEPHONY_TX" }
                .mapNotNull { attr(it, "tagName") }.toSet()
            for (route in tags.filter { it.startsWith("<route") && attr(it, "sink") in tx }) {
                txRoute = true
                if (attr(route, "sources").orEmpty().split(',').any { it.trim() in music }) return false
            }
        }
        return txRoute
    }

    /**
     * True when no inject method reaches the call on this phone: a Qualcomm phone that is not a Samsung
     * ([legacyQualcomm]), whose interception route is not wired ([interceptDead]: [afeProxyMissing]) and whose audio
     * [policies] route no in-call music to Telephony Tx ([incallMusicUnrouted]; read only then). Samsung's Qualcomm
     * phones keep their methods: their audio HAL is Samsung's own, and on a Galaxy A05s (Snapdragon 680) with no
     * `afe-proxy-playback` path `telephony_tx` does reach the far end, so this rule, learnt on one Xiaomi with a custom
     * ROM, is not applied to them.
     */
    fun unwired(legacyQualcomm: Boolean, interceptDead: Boolean, policies: () -> List<String>): Boolean =
        legacyQualcomm && interceptDead && incallMusicUnrouted(policies())

    /**
     * The inject methods to try, in order: the interception API is left out where its route is not wired, and every
     * method where in-call music is not routed either ([incallMusicUnrouted]): `telephony_tx` and `policy_mix` then
     * reach Telephony Tx only through the same unwired AFE proxy, and the far end would hear nothing of the iPhone.
     */
    fun injectOrder(methods: List<String>, interceptDead: Boolean, incallMusicDead: Boolean = false): List<String> = when {
        interceptDead && incallMusicDead -> emptyList()
        interceptDead -> methods - "intercept"
        else -> methods
    }

    /** Why no inject method is tried on such a phone (the helper's `injectWhy`, shown in the link log). */
    const val UNWIRED_WHY = "this phone's audio configuration wires no route into the call's uplink: no afe-proxy-playback " +
        "mixer path, and its audio policy does not route in-call music (incall_music) to Telephony Tx; the far end hears " +
        "this phone's own microphone (docs/TROUBLESHOOTING.md, \"A route into the call that the phone's audio configuration does not wire up\")"

    /**
     * A fixed method from the app (the self-test's earlier choice) first, then the other [methods]: a choice that does
     * not open in this call must never leave the call without any injection (issue #14). Ignored when it is not among
     * [methods] (a route this phone does not wire).
     */
    fun fixedOrAuto(fixed: String, methods: List<String>): List<String> =
        if (fixed == "auto" || fixed !in methods) methods else listOf(fixed) + (methods - fixed)
}
