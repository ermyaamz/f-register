package app.tether.link

/**
 * The phone's call volume from before a bridged call turned the earpiece down, kept in the app's settings ([load] /
 * [store], -1: none). Until 1.3.0 it lived only in memory: when Tether's process ended during a bridged call (an
 * update, a crash, Android reclaiming memory) the call volume stayed at its lowest step, and every later call on the
 * phone itself was hard to hear. A new process puts it back ([takeBack]) while no call is bridged.
 */
class SavedVolume(private val load: () -> Int, private val store: (Int) -> Unit) {
    val saved: Boolean get() = load() >= 0

    /** Keeps [volume] unless one is kept already (the first value of the bridged calls is the owner's own). */
    fun save(volume: Int) { if (!saved && volume >= 0) store(volume) }

    /** The kept volume, once; null when there is none. */
    fun takeBack(): Int? = load().takeIf { it >= 0 }?.also { store(-1) }
}
