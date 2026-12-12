package app.tether.client.calls

/** One asynchronous microphone promotion at a time. The audio engine holds its lock when using this state. */
internal class MicForeground(private val required: Boolean) {
    enum class State { IDLE, REQUESTED, ACTIVE, LEGACY, NEEDS_VISIBLE_ACTIVITY, START_REJECTED, PROMOTION_REJECTED, PERMISSION_MISSING, SERVICE_STOPPED }

    var state = State.IDLE
        private set
    var token = 0L
        private set

    fun request(visible: Boolean): Long? {
        if (state == State.ACTIVE || state == State.LEGACY) return null
        if (state == State.REQUESTED && !visible) return null
        state = State.REQUESTED
        return ++token
    }

    fun complete(id: Long, result: State): Boolean {
        if (id != token || state != State.REQUESTED) return false
        state = result
        return true
    }

    fun reset(result: State = State.IDLE): Long {
        state = result
        return ++token
    }

    fun canStart(engineRunning: Boolean, permission: Boolean, recorderOccupied: Boolean): Boolean =
        engineRunning && permission && !recorderOccupied && (!required || state == State.ACTIVE)
}
