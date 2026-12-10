package com.mthkr.ha

/** Home Assistant device node id; also the prefix of every entity unique_id. */
const val NODE_ID = "marstek_tg_bot_inverter"

/** All MQTT topics used for Home Assistant. */
data class HaTopics(val base: String, val discoveryPrefix: String) {
    val availability = "$base/availability"
    val inverterAvailability = "$base/inverter/availability"
    val state = "$base/inverter/state"
    val event = "$base/inverter/event"
    val stats = "$base/stats"
    val discovery = "$discoveryPrefix/device/$NODE_ID/config"
    /** HA birth / last will topic. */
    val haStatus = "$discoveryPrefix/status"
}
