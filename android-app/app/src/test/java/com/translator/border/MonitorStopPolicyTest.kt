package com.translator.border

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorStopPolicyTest {

    @Test
    fun stopsForAllRequiredTerminationEvents() {
        val stopEvents = listOf(
            MonitorEvent.NO_ACTIVE_BLOCKS,
            MonitorEvent.ACTION_SCREEN_OFF,
            MonitorEvent.PROJECTION_STOPPED,
            MonitorEvent.USER_STOP_TAP,
            MonitorEvent.ROTATION,
            MonitorEvent.SAMPLER_ERROR,
            MonitorEvent.SERVICE_DESTROYED
        )
        for (event in stopEvents) {
            assertTrue("Expected monitor to stop on $event", MonitorStopPolicy.shouldStop(event))
            assertFalse(MonitorStopPolicy.shouldKeepRunning(activeBlockCount = 3, event = event))
        }
    }

    @Test
    fun doesNotStopWhenMainActivityGoesToBackground() {
        assertFalse(MonitorStopPolicy.shouldStop(MonitorEvent.MAIN_ACTIVITY_BACKGROUNDED))
        assertTrue(
            MonitorStopPolicy.shouldKeepRunning(
                activeBlockCount = 2,
                event = MonitorEvent.MAIN_ACTIVITY_BACKGROUNDED
            )
        )
    }

    @Test
    fun stopsWhenActiveBlockCountReachesZero() {
        assertFalse(MonitorStopPolicy.shouldKeepRunning(activeBlockCount = 0))
        assertFalse(MonitorStopPolicy.shouldKeepRunning(activeBlockCount = -1))
        assertTrue(MonitorStopPolicy.shouldKeepRunning(activeBlockCount = 1))
    }
}
