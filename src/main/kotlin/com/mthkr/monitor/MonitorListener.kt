package com.mthkr.monitor

import com.mthkr.inverter.InverterSnapshot

/**
 * Structured monitor events (e.g. for Home Assistant). Called at the same points and under the same conditions
 * as the Telegram alerts. Called on the monitor thread — implementations must not block; exceptions are caught.
 */
interface MonitorListener {
    fun onSnapshot(snapshot: InverterSnapshot, gridState: GridState?, now: Long) {}
    fun onGridTransition(
        newState: GridState,
        previous: GridState,
        /** Transition point (first poll that observed the new state). */
        since: Long,
        soc: Int,
        /** Same value Telegram prints ("was available for" / "outage was for"); null if unknown. */
        previousStateDurationMs: Long?,
    ) {}
    fun onBatteryThreshold(thresholdPercent: Int, soc: Int, now: Long) {}
    fun onInverterConnectionLost(now: Long) {}
    fun onInverterConnectionRestored(now: Long) {}
}
