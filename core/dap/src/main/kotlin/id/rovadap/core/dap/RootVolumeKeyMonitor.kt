package id.rovadap.core.dap

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Opt-in Root monitor (`getevent -lt`) active ONLY while screen is off and playback is active.
 * Never uses EVIOCGRAB so physical hardware buttons cannot get stuck.
 * Terminates the `su` reader process immediately when screen turns on, audio pauses, or service stops.
 */
class RootVolumeKeyMonitor(
    context: Context,
    private val onSkipNext: () -> Unit,
    private val onSkipPrevious: () -> Unit
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private val detector = VolumeKeyGestureDetector(longPressThresholdMs = 450L)
    private val running = AtomicBoolean(false)

    @Volatile
    private var process: Process? = null
    private var readerThread: Thread? = null
    private var volumeBeforeHold: Int = 0

    private val holdCheckRunnable = Runnable {
        if (!running.get()) return@Runnable
        val action = detector.checkHoldExpired(System.currentTimeMillis())
        if (action != VolumeSkipAction.NONE) {
            dispatchSkip(action, volumeBeforeHold)
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        detector.resetHold()
        readerThread = Thread({
            var proc: Process? = null
            try {
                proc = ProcessBuilder("su", "-c", "getevent -lt")
                    .redirectErrorStream(true)
                    .start()
                process = proc

                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    while (running.get()) {
                        val line = reader.readLine() ?: break
                        val edge = VolumeKeyGestureDetector.parseGeteventLine(line) ?: continue
                        handleEdge(edge)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                proc?.destroyForcibly()
                process = null
                running.set(false)
            }
        }, "RovaDapRootVolMon").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        handler.removeCallbacks(holdCheckRunnable)
        detector.resetHold()
        try {
            process?.destroyForcibly()
        } catch (_: Throwable) {
        }
        process = null
        readerThread?.interrupt()
        readerThread = null
    }

    private fun handleEdge(edge: GeteventVolumeEdge) {
        val now = System.currentTimeMillis()
        if (edge.isDown) {
            val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (detector.onKeyDown(edge.direction, now, curVol)) {
                volumeBeforeHold = curVol
                handler.removeCallbacks(holdCheckRunnable)
                handler.postDelayed(holdCheckRunnable, 460L)
            }
        } else {
            handler.removeCallbacks(holdCheckRunnable)
            val (action, restoreVol) = detector.onKeyUp(edge.direction, now)
            if (action != VolumeSkipAction.NONE) {
                dispatchSkip(action, restoreVol ?: volumeBeforeHold)
            } else if (detector.wasLongPressActive()) {
                restoreVolume(volumeBeforeHold)
            }
        }
    }

    private fun dispatchSkip(action: VolumeSkipAction, restoreVol: Int) {
        handler.post {
            restoreVolume(restoreVol)
            when (action) {
                VolumeSkipAction.NEXT_TRACK -> onSkipNext()
                VolumeSkipAction.PREVIOUS_TRACK -> onSkipPrevious()
                VolumeSkipAction.NONE -> Unit
            }
        }
    }

    private fun restoreVolume(targetVol: Int) {
        try {
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            audioManager.setStreamVolume(
                AudioManager.STREAM_MUSIC,
                targetVol.coerceIn(0, max),
                0
            )
        } catch (_: Throwable) {
        }
    }
}
