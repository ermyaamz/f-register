package app.tether.link

import org.json.JSONObject

/**
 * `audio.uplink` (protocol §5): whether this phone puts the client's voice into the call. On phones where no inject
 * method opens (Galaxy A22 / A14, #64 #34) the client kept sending its microphone, ~50 frames a second that were only
 * dropped here, over the same Bluetooth link the downlink needs; with Bluetooth tethering on that link stalled for
 * seconds. Told only when it differs from what the client assumes (on, after every `audio.start`).
 */
object UplinkNotice {
    /** The helper's start INFO has an inject method (JSON null arrives as "null" or nothing). */
    fun injectOpen(info: JSONObject): Boolean = info.optString("inject").let { it.isNotEmpty() && it != "null" }

    /**
     * What to send now, or null for nothing: [injectOpen] is this call's inject path (null: not known yet), [told] the
     * last `audio.uplink` this client got since its `audio.start` (null: none, it assumes on).
     */
    fun next(injectOpen: Boolean?, told: Boolean?): Boolean? {
        val open = injectOpen ?: return null
        return if (open == (told ?: true)) null else open
    }
}
