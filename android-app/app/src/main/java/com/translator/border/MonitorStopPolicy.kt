package com.translator.border

/**
 * Lifecycle events evaluated against the 500 ms background border-check loop
 * (Plan v3.2 Section 1.7, G1.10).
 */
enum class MonitorEvent {
    NO_ACTIVE_BLOCKS,
    ACTION_SCREEN_OFF,
    PROJECTION_STOPPED,
    USER_STOP_TAP,
    MAIN_ACTIVITY_BACKGROUNDED,
    ROTATION,
    SAMPLER_ERROR,
    SERVICE_DESTROYED
}

/**
 * Pure-JVM policy encoding when the background border-check loop must stop.
 *
 * Crucially, [MonitorEvent.MAIN_ACTIVITY_BACKGROUNDED] does NOT stop the loop
 * because the floating overlay stays active over other apps/games.
 */
object MonitorStopPolicy {

    fun shouldStop(event: MonitorEvent): Boolean = when (event) {
        MonitorEvent.MAIN_ACTIVITY_BACKGROUNDED -> false
        MonitorEvent.NO_ACTIVE_BLOCKS,
        MonitorEvent.ACTION_SCREEN_OFF,
        MonitorEvent.PROJECTION_STOPPED,
        MonitorEvent.USER_STOP_TAP,
        MonitorEvent.ROTATION,
        MonitorEvent.SAMPLER_ERROR,
        MonitorEvent.SERVICE_DESTROYED -> true
    }

    fun shouldKeepRunning(activeBlockCount: Int, event: MonitorEvent? = null): Boolean {
        if (activeBlockCount <= 0) return false
        if (event != null && shouldStop(event)) return false
        return true
    }
}
