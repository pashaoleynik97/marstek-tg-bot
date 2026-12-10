package com.mthkr.ha

import com.mthkr.config.MqttConfig
import com.mthkr.forecast.ForecastResult
import com.mthkr.inverter.InverterSnapshot
import com.mthkr.monitor.GridState
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class FakeConnection : MqttConnection {
    data class Msg(val topic: String, val payload: String, val qos: Int, val retained: Boolean)
    override var isConnected = true
    val published = mutableListOf<Msg>()
    val subscribed = mutableListOf<String>()
    override fun start(scope: CoroutineScope, onConnected: (Boolean) -> Unit, onMessage: (String, String) -> Unit) {}
    override fun publish(topic: String, payload: String, qos: Int, retained: Boolean) {
        published += Msg(topic, payload, qos, retained)
    }
    override fun subscribe(topic: String, qos: Int) { subscribed += topic }
    override fun shutdown(finalTopic: String, finalPayload: String) {}
    fun topics() = published.map { it.topic }
}

private fun snap() = InverterSnapshot(
    modeCode = 2, gridVoltage = 230.0, gridFrequency = 50.0, gridPower = 0,
    outputVoltage = 230.0, outputCurrent = 1.0, outputPower = 200, outputApparentPower = 250,
    batteryVoltage = 52.0, pvVoltage = 0.0, pvPower = 0, pvChargingPower = 0,
    inverterTemp = 25, dcTemp = 25, batterySoc = 80, batteryCurrent = 0.0, timestamp = 0,
)

class HaMqttPublisherTest {
    private val conn = FakeConnection()
    private var snapshot: InverterSnapshot? = snap()
    private val publisher = HaMqttPublisher(
        config = MqttConfig(enabled = true, host = "localhost"),
        zone = ZoneId.of("Europe/Kyiv"),
        version = "test",
        connection = conn,
        snapshotProvider = { snapshot },
        gridStateProvider = { GridState.CONNECTED },
        outageSinceProvider = { null },
        statsProvider = { StatsValues(0, 0, 0, 0, 0, 0) },
        forecastProvider = { ForecastResult(60_000, false, 100.0, true) },
        offlineDurationMs = 5_000,
        clock = { 1_765_000_000_000 },
    )

    @Test
    fun `on connect publishes availability, discovery, subscribes, then state and bot_online once`() {
        publisher.onConnected(first = true)
        assertEquals(
            listOf(
                "marstek-bot/availability", "homeassistant/device/marstek_tg_bot_inverter/config",
                "marstek-bot/inverter/state", "marstek-bot/inverter/availability", "marstek-bot/stats",
                "marstek-bot/inverter/event",
            ),
            conn.topics()
        )
        assertEquals(listOf("homeassistant/status"), conn.subscribed)
        assertEquals(FakeConnection.Msg("marstek-bot/availability", "online", 1, true), conn.published[0])
        assertTrue(conn.published[1].retained)
        val event = conn.published.last()
        assertEquals(false, event.retained)
        assertEquals("bot_online", Json.parseToJsonElement(event.payload).jsonObject["event_type"]!!.jsonPrimitive.content)

        conn.published.clear()
        publisher.onConnected(first = false) // reconnect: no second bot_online
        assertTrue(conn.topics().none { it == "marstek-bot/inverter/event" })
    }

    @Test
    fun `ha birth message republishes discovery and state`() {
        publisher.onMessage("homeassistant/status", "offline")
        assertTrue(conn.published.isEmpty())
        publisher.onMessage("homeassistant/status", "online")
        assertEquals("homeassistant/device/marstek_tg_bot_inverter/config", conn.topics().first())
        assertTrue("marstek-bot/inverter/state" in conn.topics())
    }

    @Test
    fun `inverter availability is published only on change`() {
        publisher.stateTick()
        assertEquals(listOf("marstek-bot/inverter/state", "marstek-bot/inverter/availability"), conn.topics())
        conn.published.clear()
        publisher.stateTick()
        assertEquals(listOf("marstek-bot/inverter/state"), conn.topics())
        conn.published.clear()
        snapshot = null // stale → no state, availability offline
        publisher.stateTick()
        assertEquals(listOf(FakeConnection.Msg("marstek-bot/inverter/availability", "offline", 1, true)), conn.published)
    }

    @Test
    fun `nothing periodic is published while disconnected`() {
        conn.isConnected = false
        publisher.stateTick()
        assertTrue(conn.published.isEmpty())
    }

    @Test
    fun `listener callbacks publish events`() {
        publisher.onGridTransition(GridState.DISCONNECTED, GridState.CONNECTED, 1_764_999_990_000, 79, 3_600_000)
        val outage = Json.parseToJsonElement(conn.published.first { it.topic.endsWith("/event") }.payload).jsonObject
        assertEquals("outage", outage["event_type"]!!.jsonPrimitive.content)
        assertEquals("3600", outage["previous_duration_s"]!!.jsonPrimitive.content)
        assertTrue("marstek-bot/inverter/state" in conn.topics()) // state immediately after a transition

        conn.published.clear()
        publisher.onBatteryThreshold(30, 29, 1)
        publisher.onInverterConnectionLost(2)
        publisher.onInverterConnectionRestored(3)
        val types = conn.published.map { Json.parseToJsonElement(it.payload).jsonObject["event_type"]!!.jsonPrimitive.content }
        assertEquals(listOf("battery_threshold", "inverter_lost", "inverter_restored"), types)
        assertTrue(conn.published.all { it.qos == 1 && !it.retained })
    }
}
