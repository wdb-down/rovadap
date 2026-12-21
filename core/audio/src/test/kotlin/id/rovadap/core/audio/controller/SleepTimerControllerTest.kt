package id.rovadap.core.audio.controller

import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SleepTimerControllerTest {

    @After
    fun tearDown() {
        SleepTimerController.cancel()
        SleepTimerController.onTimerExpired = null
    }

    @Test
    fun expiresAfterDurationAndInvokesCallback() {
        val latch = CountDownLatch(1)
        val callbackCount = AtomicInteger(0)
        SleepTimerController.onTimerExpired = {
            callbackCount.incrementAndGet()
            latch.countDown()
        }

        val startMs = 1_000L
        var elapsed = startMs
        SleepTimerController.startDurationMs(
            durationMs = 150L,
            nowMsProvider = { elapsed },
            dispatcher = Dispatchers.Default
        )
        assertTrue(SleepTimerController.state.value.isActive)
        assertEquals(150L, SleepTimerController.state.value.remainingMs)

        Thread.sleep(60L)
        elapsed = startMs + 200L

        assertTrue("Timer should invoke onTimerExpired", latch.await(2, TimeUnit.SECONDS))
        assertEquals(1, callbackCount.get())
        assertFalse(SleepTimerController.state.value.isActive)
        assertEquals(0L, SleepTimerController.state.value.remainingMs)
    }

    @Test
    fun cancelStopsCountdownWithoutCallingExpiry() {
        val callbackCount = AtomicInteger(0)
        SleepTimerController.onTimerExpired = {
            callbackCount.incrementAndGet()
        }

        var elapsed = 5_000L
        SleepTimerController.startDurationMs(
            durationMs = 200L,
            nowMsProvider = { elapsed },
            dispatcher = Dispatchers.Default
        )
        assertTrue(SleepTimerController.state.value.isActive)

        SleepTimerController.cancel()
        assertFalse(SleepTimerController.state.value.isActive)
        assertEquals(0L, SleepTimerController.state.value.remainingMs)

        elapsed = 6_000L
        Thread.sleep(250L)
        assertEquals(0, callbackCount.get())
    }
}
