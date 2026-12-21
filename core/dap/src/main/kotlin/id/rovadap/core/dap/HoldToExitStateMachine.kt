package id.rovadap.core.dap

/**
 * Pure state machine governing the 3-second hold-to-exit DAP Mode safety button.
 */
class HoldToExitStateMachine(
    private val requiredHoldMs: Long = DEFAULT_HOLD_DURATION_MS
) {
    private var pressStartMs: Long = -1L
    private var triggered: Boolean = false

    val isPressed: Boolean get() = pressStartMs >= 0L

    fun onPressDown(nowMs: Long) {
        pressStartMs = nowMs
        triggered = false
    }

    /**
     * Returns progress in [0.0f, 1.0f] and whether the hold threshold was just reached.
     */
    fun onTick(nowMs: Long): HoldProgress {
        if (pressStartMs < 0L) return HoldProgress(0.0f, false)
        val elapsed = (nowMs - pressStartMs).coerceAtLeast(0L)
        val progress = (elapsed.toFloat() / requiredHoldMs.toFloat()).coerceIn(0.0f, 1.0f)
        val justCompleted = !triggered && elapsed >= requiredHoldMs
        if (justCompleted) {
            triggered = true
        }
        return HoldProgress(progress, justCompleted)
    }

    fun onRelease() {
        pressStartMs = -1L
        triggered = false
    }

    data class HoldProgress(
        val progress: Float,
        val completed: Boolean
    )

    companion object {
        const val DEFAULT_HOLD_DURATION_MS = 3_000L
    }
}
