package com.mthkr.ha

import com.mthkr.inverter.InverterMode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

const val PROJECT_URL = "https://github.com/pashaoleynik97/marstek-tg-bot"

/** Live-state entities are marked stale by HA if no state arrives for this long (bot hung but connected). */
private const val EXPIRE_AFTER_S = 120

/** Pure builder of the device-based MQTT discovery message (`<prefix>/device/<node_id>/config`). */
object HaDiscovery {

    fun discoveryJson(topics: HaTopics, deviceName: String, version: String): JsonObject = buildJsonObject {
        putJsonObject("dev") {
            putJsonArray("ids") { add(NODE_ID) }
            put("name", deviceName)
            put("mf", "Anenji/Aninerel")
            put("mdl", "Hybrid inverter (EyBond)")
            put("sw", version)
        }
        putJsonObject("o") {
            put("name", "marstek-tg-bot")
            put("sw", version)
            put("url", PROJECT_URL)
        }
        // Shared by every component unless it sets its own.
        putJsonArray("availability") {
            addJsonObject { put("topic", topics.availability) }
            addJsonObject { put("topic", topics.inverterAvailability) }
        }
        put("availability_mode", "all")
        putJsonObject("cmps") {
            val state = topics.state
            val stats = topics.stats

            component("grid", "binary_sensor", "Grid", state) {
                put("value_template", nullableTemplate("grid"))
                put("device_class", "power")
                put("payload_on", "ON")
                put("payload_off", "OFF")
                put("expire_after", EXPIRE_AFTER_S)
            }
            liveSensor(topics, "battery", "Battery", "battery_soc", "battery", "%")
            component("mode", "sensor", "Mode", state) {
                put("value_template", "{{ value_json.mode }}")
                put("device_class", "enum")
                putJsonArray("options") { InverterMode.entries.forEach { add(it.name) } }
                put("expire_after", EXPIRE_AFTER_S)
            }
            liveSensor(topics, "grid_voltage", "Grid voltage", "grid_voltage", "voltage", "V")
            liveSensor(topics, "grid_frequency", "Grid frequency", "grid_frequency", "frequency", "Hz", diagnostic = true)
            liveSensor(topics, "load_power", "Load power", "load_power", "power", "W", nullable = true)
            liveSensor(topics, "pv_power", "PV power", "pv_power", "power", "W")
            liveSensor(topics, "battery_voltage", "Battery voltage", "battery_voltage", "voltage", "V", diagnostic = true)
            liveSensor(topics, "battery_current", "Battery current", "battery_current", "current", "A", diagnostic = true)
            liveSensor(topics, "battery_power", "Battery power", "battery_power", "power", "W")
            liveSensor(topics, "inverter_temp", "Inverter temperature", "inverter_temp", "temperature", "°C", diagnostic = true)
            liveSensor(topics, "dc_temp", "DC temperature", "dc_temp", "temperature", "°C", diagnostic = true)
            component("outage_since", "sensor", "Outage since", state) {
                put("value_template", nullableTemplate("outage_since"))
                put("device_class", "timestamp")
                put("expire_after", EXPIRE_AFTER_S)
            }

            putJsonObject("event") {
                put("p", "event")
                put("name", "Event")
                put("unique_id", uniqueId("event"))
                put("state_topic", topics.event)
                putJsonArray("event_types") { HaEvent.ALL_TYPES.forEach { add(it) } }
                // Only the bot's availability: inverter_lost must be visible while the inverter is offline.
                putJsonArray("availability") { addJsonObject { put("topic", topics.availability) } }
            }

            component("outage_today", "sensor", "Outage today", stats) {
                put("value_template", "{{ value_json.outage_today_min }}")
                durationMinutes()
                put("state_class", "total_increasing")
            }
            component("outages_today_count", "sensor", "Outages today", stats) {
                put("value_template", "{{ value_json.outages_today_count }}")
                put("state_class", "total_increasing")
            }
            component("outage_7d", "sensor", "Outage 7 days", stats) {
                put("value_template", "{{ value_json.outage_7d_min }}")
                durationMinutes()
                put("state_class", "measurement")
            }
            component("outage_30d", "sensor", "Outage 30 days", stats) {
                put("value_template", "{{ value_json.outage_30d_min }}")
                durationMinutes()
                put("state_class", "measurement")
            }
            component("no_data_today", "sensor", "No data today", stats) {
                put("value_template", "{{ value_json.no_data_today_min }}")
                durationMinutes()
                put("entity_category", "diagnostic")
            }
            component("battery_runtime", "sensor", "Battery runtime", stats) {
                put("value_template", nullableTemplate("battery_runtime_min"))
                durationMinutes()
            }
            component("battery_empty_at", "sensor", "Battery empty at", stats) {
                put("value_template", nullableTemplate("battery_empty_at"))
                put("device_class", "timestamp")
            }
        }
    }

    fun uniqueId(key: String) = "${NODE_ID}_$key"

    /** Template that renders `None` (→ HA "unknown") for a JSON null. */
    fun nullableTemplate(field: String) =
        "{{ value_json.$field if value_json.$field is not none else 'None' }}"

    private fun JsonObjectBuilder.component(
        key: String,
        platform: String,
        name: String,
        topic: String,
        extra: JsonObjectBuilder.() -> Unit,
    ) {
        putJsonObject(key) {
            put("p", platform)
            put("name", name)
            put("unique_id", uniqueId(key))
            put("state_topic", topic)
            extra()
        }
    }

    /** Numeric sensor on the live-state topic (measurement, expires when the bot stops updating). */
    private fun JsonObjectBuilder.liveSensor(
        topics: HaTopics,
        key: String,
        name: String,
        field: String,
        deviceClass: String,
        unit: String,
        diagnostic: Boolean = false,
        nullable: Boolean = false,
    ) = component(key, "sensor", name, topics.state) {
        put("value_template", if (nullable) nullableTemplate(field) else "{{ value_json.$field }}")
        put("device_class", deviceClass)
        put("unit_of_measurement", unit)
        put("state_class", "measurement")
        if (diagnostic) put("entity_category", "diagnostic")
        put("expire_after", EXPIRE_AFTER_S)
    }

    private fun JsonObjectBuilder.durationMinutes() {
        put("device_class", "duration")
        put("unit_of_measurement", "min")
    }
}
