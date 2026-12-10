package com.mthkr.ha

import com.mthkr.inverter.InverterMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HaDiscoveryTest {
    private val topics = HaTopics("my-bot", "ha-prefix")
    private val json: JsonObject = Json.parseToJsonElement(
        HaDiscovery.discoveryJson(topics, "Inverter", "1.2.3").toString()
    ).jsonObject
    private val cmps = json["cmps"]!!.jsonObject

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content

    @Test
    fun `topics use configured base and prefix`() {
        assertEquals("ha-prefix/device/marstek_tg_bot_inverter/config", topics.discovery)
        assertEquals("ha-prefix/status", topics.haStatus)
        assertEquals("my-bot/availability", topics.availability)
        assertEquals("my-bot/inverter/availability", topics.inverterAvailability)
        assertEquals("my-bot/inverter/state", topics.state)
        assertEquals("my-bot/inverter/event", topics.event)
        assertEquals("my-bot/stats", topics.stats)
        val stateTopics = cmps.values.mapNotNull { it.jsonObject.str("state_topic") }.toSet()
        assertEquals(setOf(topics.state, topics.event, topics.stats), stateTopics)
    }

    @Test
    fun `device, origin and top level availability`() {
        val dev = json["dev"]!!.jsonObject
        assertEquals(listOf(NODE_ID), dev["ids"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("Inverter", dev.str("name"))
        assertEquals("1.2.3", dev.str("sw"))
        assertEquals("marstek-tg-bot", json["o"]!!.jsonObject.str("name"))
        assertEquals(PROJECT_URL, json["o"]!!.jsonObject.str("url"))
        val availability = json["availability"]!!.jsonArray.map { it.jsonObject.str("topic") }
        assertEquals(listOf("my-bot/availability", "my-bot/inverter/availability"), availability)
        assertEquals("all", json.str("availability_mode"))
    }

    @Test
    fun `every component has a platform and a unique id`() {
        val expected = listOf(
            "grid", "battery", "mode", "grid_voltage", "grid_frequency", "load_power", "pv_power", "battery_voltage",
            "battery_current", "battery_power", "inverter_temp", "dc_temp", "outage_since", "event", "outage_today",
            "outages_today_count", "outage_7d", "outage_30d", "no_data_today", "battery_runtime", "battery_empty_at",
        )
        assertEquals(expected.toSet(), cmps.keys)
        val ids = cmps.map { (key, c) ->
            assertTrue(c.jsonObject.str("p") in setOf("sensor", "binary_sensor", "event"), key)
            assertNull(c.jsonObject["object_id"], key)
            assertNull(c.jsonObject["default_entity_id"], key)
            c.jsonObject.str("unique_id")!!.also { assertEquals("marstek_tg_bot_inverter_$key", it) }
        }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `event component has its own availability and all event types`() {
        val event = cmps["event"]!!.jsonObject
        assertEquals("event", event.str("p"))
        assertEquals(listOf("my-bot/availability"), event["availability"]!!.jsonArray.map { it.jsonObject.str("topic") })
        assertEquals(HaEvent.ALL_TYPES, event["event_types"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertNull(event["expire_after"])
    }

    @Test
    fun `entity details`() {
        val grid = cmps["grid"]!!.jsonObject
        assertEquals("binary_sensor", grid.str("p"))
        assertEquals("power", grid.str("device_class"))
        assertEquals("ON", grid.str("payload_on"))
        assertEquals("OFF", grid.str("payload_off"))
        assertEquals("120", grid.str("expire_after"))
        assertEquals("{{ value_json.grid if value_json.grid is not none else 'None' }}", grid.str("value_template"))

        val battery = cmps["battery"]!!.jsonObject
        assertEquals("battery", battery.str("device_class"))
        assertEquals("%", battery.str("unit_of_measurement"))
        assertEquals("measurement", battery.str("state_class"))

        assertEquals(
            InverterMode.entries.map { it.name },
            cmps["mode"]!!.jsonObject["options"]!!.jsonArray.map { it.jsonPrimitive.content }
        )
        assertTrue(cmps["load_power"]!!.jsonObject.str("value_template")!!.contains("is not none"))
        assertEquals("diagnostic", cmps["inverter_temp"]!!.jsonObject.str("entity_category"))
        assertEquals("timestamp", cmps["outage_since"]!!.jsonObject.str("device_class"))

        val outageToday = cmps["outage_today"]!!.jsonObject
        assertEquals("duration", outageToday.str("device_class"))
        assertEquals("min", outageToday.str("unit_of_measurement"))
        assertEquals("total_increasing", outageToday.str("state_class"))
        // stats sensors are not expired (updated every 5 minutes)
        for (key in listOf("outage_today", "outage_7d", "battery_runtime", "battery_empty_at")) {
            assertFalse(cmps[key]!!.jsonObject.containsKey("expire_after"), key)
            assertEquals("my-bot/stats", cmps[key]!!.jsonObject.str("state_topic"))
        }
    }
}
