package id.rovadap.core.audio.controller

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class SleepTimerState(
    val isActive: Boolean = false,
    val remainingMs: Long = 0L
)

/**
 * In-process Sleep Timer controller driven by coroutines so it stays active
 * during screen-off playback and notifies PlaybackService when time expires.
 */
object SleepTimerController {

    private val scope = CoroutineScope(SupervisorJob())
    private val _state = MutableStateFlow(SleepTimerState())
    val state: StateFlow<SleepTimerState> = _state.asStateFlow()

    private var timerJob: Job? = null
    private var endTimeElapsedMs: Long = 0L

    @Volatile
    var onTimerExpired: (suspend () -> Unit)? = null

    fun startMinutes(
        minutes: Int,
        nowMsProvider: () -> Long = { android.os.SystemClock.elapsedRealtime() },
        dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
    ) {
        val clampedMin = minutes.coerceIn(1, 720)
        startDurationMs(clampedMin * 60_000L, nowMsProvider, dispatcher)
    }

    internal fun startDurationMs(
        durationMs: Long,
        nowMsProvider: () -> Long = { android.os.SystemClock.elapsedRealtime() },
        dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
    ) {
        timerJob?.cancel()
        val safeMs = durationMs.coerceAtLeast(50L)
        endTimeElapsedMs = nowMsProvider() + safeMs
        _state.value = SleepTimerState(isActive = true, remainingMs = safeMs)

        timerJob = scope.launch(dispatcher) {
            while (isActive) {
                val remaining = endTimeElapsedMs - nowMsProvider()
                if (remaining <= 0L) {
                    _state.value = SleepTimerState(isActive = false, remainingMs = 0L)
                    onTimerExpired?.invoke()
                    break
                }
                _state.value = SleepTimerState(isActive = true, remainingMs = remaining)
                delay(minOf(1_000L, remaining))
            }
        }
    }

    fun cancel() {
        timerJob?.cancel()
        timerJob = null
        endTimeElapsedMs = 0L
        _state.value = SleepTimerState(isActive = false, remainingMs = 0L)
    }
}
