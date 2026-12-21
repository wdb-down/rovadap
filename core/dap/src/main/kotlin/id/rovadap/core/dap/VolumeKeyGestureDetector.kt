package id.rovadap.core.dap

enum class VolumeSkipAction {
    NONE,
    NEXT_TRACK,
    PREVIOUS_TRACK
}

enum class VolumeKeyDirection {
    UP,
    DOWN
}

data class VolumeDoubleTapResult(
    val action: VolumeSkipAction,
    val restoreVolumeTo: Int?
)

data class GeteventVolumeEdge(
    val direction: VolumeKeyDirection,
    val isDown: Boolean
)

/**
 * Pure gesture detector for physical Volume Up/Down track skipping:
 * 1) Long-press (> 450 ms) for in-app dispatchKeyEvent and Root `getevent -lt`.
 * 2) Double-tap (< 400 ms) for Non-Root screen-off `VOLUME_CHANGED_ACTION` monitoring,
 *    including baseline volume restoration.
 */
class VolumeKeyGestureDetector(
    private val longPressThresholdMs: Long = 450L,
    private val doubleTapWindowMs: Long = 400L
) {
    private var activeDirection: VolumeKeyDirection? = null
    private var downTimestampMs: Long = -1L
    private var longPressHandled: Boolean = false
    private var prePressVolume: Int? = null

    private var lastTapDirection: VolumeKeyDirection? = null
    private var lastTapTimeMs: Long = -1L
    private var baselineVolumeBeforeFirstTap: Int? = null

    /**
     * Long-press state machine: call on KEY DOWN.
     * Returns true if this is a fresh press.
     */
    fun onKeyDown(direction: VolumeKeyDirection, nowMs: Long, currentVolume: Int? = null): Boolean {
        if (activeDirection == direction && downTimestampMs >= 0L) {
            return false // ignore OS auto-repeat DOWN events
        }
        activeDirection = direction
        downTimestampMs = nowMs
        longPressHandled = false
        prePressVolume = currentVolume
        return true
    }

    /**
     * Poll during hold to fire long-press immediately at > 450 ms without waiting for release.
     */
    fun checkHoldExpired(nowMs: Long): VolumeSkipAction {
        val dir = activeDirection ?: return VolumeSkipAction.NONE
        if (longPressHandled || downTimestampMs < 0L) return VolumeSkipAction.NONE
        if (nowMs - downTimestampMs >= longPressThresholdMs) {
            longPressHandled = true
            return if (dir == VolumeKeyDirection.UP) VolumeSkipAction.NEXT_TRACK else VolumeSkipAction.PREVIOUS_TRACK
        }
        return VolumeSkipAction.NONE
    }

    /**
     * Long-press state machine: call on KEY UP.
     * Returns LONG_PRESS result (plus whether short press should be treated as normal volume).
     */
    fun onKeyUp(direction: VolumeKeyDirection, nowMs: Long): Pair<VolumeSkipAction, Int?> {
        if (activeDirection != direction) {
            resetHold()
            return VolumeSkipAction.NONE to null
        }
        val elapsed = if (downTimestampMs >= 0L) nowMs - downTimestampMs else 0L
        val restoreVol = prePressVolume
        val action = when {
            longPressHandled -> VolumeSkipAction.NONE // already fired via checkHoldExpired
            elapsed >= longPressThresholdMs ->
                if (direction == VolumeKeyDirection.UP) VolumeSkipAction.NEXT_TRACK else VolumeSkipAction.PREVIOUS_TRACK
            else -> VolumeSkipAction.NONE
        }
        val wasConsumedAsLongPress = longPressHandled || action != VolumeSkipAction.NONE
        resetHold()
        return action to (if (wasConsumedAsLongPress) restoreVol else null)
    }

    fun wasLongPressActive(): Boolean = longPressHandled

    fun resetHold() {
        activeDirection = null
        downTimestampMs = -1L
        longPressHandled = false
        prePressVolume = null
    }

    /**
     * Non-root screen-off double-tap detector triggered from VOLUME_CHANGED_ACTION.
     * Handles edge case where volume is already at max (prev == max && new == max -> UP) or min.
     */
    fun onVolumeChanged(
        previousVolume: Int,
        newVolume: Int,
        maxVolume: Int,
        nowMs: Long
    ): VolumeDoubleTapResult {
        val direction = when {
            newVolume > previousVolume -> VolumeKeyDirection.UP
            newVolume < previousVolume -> VolumeKeyDirection.DOWN
            newVolume >= maxVolume && maxVolume > 0 -> VolumeKeyDirection.UP
            newVolume <= 0 -> VolumeKeyDirection.DOWN
            else -> return VolumeDoubleTapResult(VolumeSkipAction.NONE, null)
        }

        val prevTapTime = lastTapTimeMs
        val prevDir = lastTapDirection
        if (prevDir == direction && prevTapTime >= 0L && (nowMs - prevTapTime) <= doubleTapWindowMs) {
            val restoreTo = baselineVolumeBeforeFirstTap ?: previousVolume
            lastTapDirection = null
            lastTapTimeMs = -1L
            baselineVolumeBeforeFirstTap = null
            val action = if (direction == VolumeKeyDirection.UP) {
                VolumeSkipAction.NEXT_TRACK
            } else {
                VolumeSkipAction.PREVIOUS_TRACK
            }
            return VolumeDoubleTapResult(action, restoreTo)
        }

        lastTapDirection = direction
        lastTapTimeMs = nowMs
        baselineVolumeBeforeFirstTap = previousVolume
        return VolumeDoubleTapResult(VolumeSkipAction.NONE, null)
    }

    companion object {
        /**
         * Parses a line from `getevent -lt` such as:
         * `[  123.456789] /dev/input/event0: EV_KEY       KEY_VOLUMEUP         DOWN`
         */
        fun parseGeteventLine(line: String): GeteventVolumeEdge? {
            if (!line.contains("EV_KEY")) return null
            val direction = when {
                line.contains("KEY_VOLUMEUP") -> VolumeKeyDirection.UP
                line.contains("KEY_VOLUMEDOWN") -> VolumeKeyDirection.DOWN
                else -> return null
            }
            val trimmed = line.trimEnd()
            val isDown = when {
                trimmed.endsWith("DOWN") || trimmed.endsWith("00000001") -> true
                trimmed.endsWith("UP") || trimmed.endsWith("00000000") -> false
                else -> return null
            }
            return GeteventVolumeEdge(direction, isDown)
        }
    }
}
