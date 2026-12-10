package com.mthkr.ha

import com.mthkr.config.MqttConfig
import com.mthkr.forecast.ForecastResult
import com.mthkr.inverter.InverterSnapshot
import com.mthkr.monitor.GridState
import com.mthkr.monitor.MonitorListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.time.ZoneId

private const val ONLINE = "online"
private const val OFFLINE = "offline"

/**
 * Publishes inverter state, stats/forecast and events to Home Assistant over MQTT (+ MQTT discovery).
 * Read-only: the only subscription is HA's birth topic. Never blocks the monitor thread.
 */
class HaMqttPublisher(
    config: MqttConfig,
    private val zone: ZoneId,
    private val version: String,
    private val connection: MqttConnection,
    private val snapshotProvider: () -> InverterSnapshot?,
    private val gridStateProvider: () -> GridState?,
    private val outageSinceProvider: () -> Long?,
    /** Reads SQLite — called off the monitor thread. */
    private val statsProvider: () -> StatsValues,
    /** Reads SQLite — called off the monitor thread. */
    private val forecastProvider: () -> ForecastResult?,
    /** Bot downtime before this start (null on first launch), for the `bot_online` event. */
    private val offlineDurationMs: Long?,
    private val clock: () -> Long = System::currentTimeMillis,
) : MonitorListener {
    private val log = LoggerFactory.getLogger(HaMqttPublisher::class.java)
    val topics = HaTopics(config.baseTopic, config.discoveryPrefix)
    private val deviceName = config.deviceName
    private val stateIntervalMs = config.stateIntervalSeconds * 1000
    private val statsIntervalMs = config.statsIntervalSeconds * 1000

    private var scope: CoroutineScope? = null
    /** Last published inverter availability; null = not published on this connection yet. */
    private var lastInverterAvailable: Boolean? = null

    fun start(scope: CoroutineScope) {
        this.scope = scope
        connection.start(scope, ::onConnected, ::onMessage)
        scope.launch {
            while (isActive) {
                delay(stateIntervalMs)
                runCatching { stateTick() }.onFailure { log.warn("HA state tick failed: {}", it.message, it) }
            }
        }
        scope.launch {
            while (isActive) {
                delay(statsIntervalMs)
                runCatching { if (connection.isConnected) publishStats() }
                    .onFailure { log.warn("HA stats publish failed: {}", it.message, it) }
            }
        }
    }

    /** Publishes `offline` and disconnects (JVM shutdown hook). */
    fun shutdown() = connection.shutdown(topics.availability, OFFLINE)

    // ------------------------------------------------------------------ connection callbacks

    internal fun onConnected(first: Boolean) {
        connection.publish(topics.availability, ONLINE, 1, true)
        publishDiscovery()
        connection.subscribe(topics.haStatus, 1)
        publishAll()
        if (first) publishEvent(HaEvent.BotOnline(clock(), offlineDurationMs))
    }

    internal fun onMessage(topic: String, payload: String) {
        if (topic == topics.haStatus && payload.trim() == ONLINE) {
            log.info("Home Assistant came online — republishing discovery and state")
            publishDiscovery()
            publishAll()
        }
    }

    private fun publishAll() {
        publishState()
        publishInverterAvailability(force = true)
        publishStats()
    }

    // ------------------------------------------------------------------ monitor listener

    override fun onGridTransition(newState: GridState, previous: GridState, since: Long, soc: Int, previousStateDurationMs: Long?) {
        publishEvent(HaEvent.GridChange(clock(), newState, since, soc, previousStateDurationMs))
        if (connection.isConnected) {
            publishState()
            scope?.launch { runCatching { publishStats() }.onFailure { log.warn("HA stats publish failed: {}", it.message, it) } }
        }
    }

    override fun onBatteryThreshold(thresholdPercent: Int, soc: Int, now: Long) =
        publishEvent(HaEvent.BatteryThreshold(now, thresholdPercent, soc))

    override fun onInverterConnectionLost(now: Long) = publishEvent(HaEvent.InverterLost(now))

    override fun onInverterConnectionRestored(now: Long) = publishEvent(HaEvent.InverterRestored(now))

    // ------------------------------------------------------------------ publishing

    /** Periodic: live state + inverter availability (on change). Skipped while disconnected (no stale buffering). */
    internal fun stateTick() {
        if (!connection.isConnected) {
            lastInverterAvailable = null // force a publish after reconnect
            return
        }
        publishState()
        publishInverterAvailability(force = false)
    }

    private fun publishDiscovery() {
        connection.publish(topics.discovery, HaDiscovery.discoveryJson(topics, deviceName, version).toString(), 1, true)
    }

    /** No fresh snapshot → nothing (inverter availability covers it). */
    private fun publishState() {
        val snapshot = snapshotProvider() ?: return
        val json = HaPayloads.stateJson(snapshot, gridStateProvider(), outageSinceProvider(), clock(), zone)
        connection.publish(topics.state, json.toString(), 0, true)
    }

    @Synchronized
    private fun publishInverterAvailability(force: Boolean) {
        val available = snapshotProvider() != null
        if (!force && available == lastInverterAvailable) return
        if (lastInverterAvailable != null && available != lastInverterAvailable) {
            log.info("Inverter availability for HA: {}", if (available) ONLINE else OFFLINE)
        }
        connection.publish(topics.inverterAvailability, if (available) ONLINE else OFFLINE, 1, true)
        lastInverterAvailable = available
    }

    private fun publishStats() {
        val json = HaPayloads.statsJson(statsProvider(), forecastProvider(), clock(), zone)
        connection.publish(topics.stats, json.toString(), 0, true)
    }

    private fun publishEvent(event: HaEvent) {
        log.info("HA event: {}", event.type)
        connection.publish(topics.event, HaPayloads.eventJson(event, zone).toString(), 1, false)
    }
}
