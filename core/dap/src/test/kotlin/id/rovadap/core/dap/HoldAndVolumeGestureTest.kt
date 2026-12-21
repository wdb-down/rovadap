package id.rovadap.core.dap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HoldAndVolumeGestureTest {

    @Test
    fun holdToExitStateMachine_completesAt3SecondsAndResetsOnRelease() {
        val machine = HoldToExitStateMachine(3_000L)
        machine.onPressDown(1_000L)
        assertTrue(machine.isPressed)

        val mid = machine.onTick(2_500L)
        assertEquals(0.5f, mid.progress, 0.01f)
        assertFalse(mid.completed)

        val earlyRelease = HoldToExitStateMachine(3_000L)
        earlyRelease.onPressDown(0L)
        earlyRelease.onRelease()
        assertFalse(earlyRelease.isPressed)
        assertEquals(0.0f, earlyRelease.onTick(4_000L).progress, 0.0f)

        val done = machine.onTick(4_000L)
        assertEquals(1.0f, done.progress, 0.0f)
        assertTrue(done.completed)

        // Subsequent ticks do not re-trigger completed
        assertFalse(machine.onTick(4_100L).completed)
    }

    @Test
    fun volumeGestureDetector_longPressAndDoubleTapWithVolumeRestore() {
        val detector = VolumeKeyGestureDetector(longPressThresholdMs = 450L, doubleTapWindowMs = 400L)

        // Short press (< 450ms) does not skip
        assertTrue(detector.onKeyDown(VolumeKeyDirection.UP, 100L, currentVolume = 8))
        val (shortAction, shortRestore) = detector.onKeyUp(VolumeKeyDirection.UP, 300L)
        assertEquals(VolumeSkipAction.NONE, shortAction)
        assertNull(shortRestore)

        // Long press (> 450ms) skips Next and restores pre-hold volume
        assertTrue(detector.onKeyDown(VolumeKeyDirection.UP, 1_000L, currentVolume = 8))
        assertEquals(VolumeSkipAction.NEXT_TRACK, detector.checkHoldExpired(1_500L))
        val (upAfterHold, restoreAfterHold) = detector.onKeyUp(VolumeKeyDirection.UP, 1_600L)
        assertEquals(VolumeSkipAction.NONE, upAfterHold)
        assertEquals(8, restoreAfterHold)

        // Double-tap Down (< 400ms) triggers PREVIOUS_TRACK and restores baseline volume (10)
        val firstTap = detector.onVolumeChanged(previousVolume = 10, newVolume = 9, maxVolume = 15, nowMs = 2_000L)
        assertEquals(VolumeSkipAction.NONE, firstTap.action)
        val secondTap = detector.onVolumeChanged(previousVolume = 9, newVolume = 8, maxVolume = 15, nowMs = 2_250L)
        assertEquals(VolumeSkipAction.PREVIOUS_TRACK, secondTap.action)
        assertEquals(10, secondTap.restoreVolumeTo)
    }

    @Test
    fun parseGeteventLine_parsesVolumeUpAndDownEdges() {
        val down = VolumeKeyGestureDetector.parseGeteventLine(
            "[  123.456789] /dev/input/event0: EV_KEY       KEY_VOLUMEUP         DOWN"
        )
        assertNotNull(down)
        assertEquals(VolumeKeyDirection.UP, down!!.direction)
        assertTrue(down.isDown)

        val up = VolumeKeyGestureDetector.parseGeteventLine(
            "[  124.000100] /dev/input/event0: EV_KEY       KEY_VOLUMEDOWN       UP"
        )
        assertNotNull(up)
        assertEquals(VolumeKeyDirection.DOWN, up!!.direction)
        assertFalse(up.isDown)
    }
}
