package com.mthkr.ha

import com.mthkr.forecast.ForecastResult
import com.mthkr.inverter.InverterSnapshot
import com.mthkr.monitor.GridState
import com.mthkr.stats.SegmentKind
import com.mthkr.stats.StatsReport
import com.mthkr.stats.total
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

/** Pure builders of the Home Assistant MQTT payloads (no clock, no I/O). */
object HaPayloads {

    /** ISO-8601 with offset in [zone], whole seconds. */
    fun isoTs(epochMs: Long, zone: ZoneId): String =
        Instant.ofEpochMilli(epochMs).atZone(zone).truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    fun gridValue(state: GridState?): String? = when (state) {
        GridState.CONNECTED -> "ON"
        GridState.DISCONNECTED -> "OFF"
        null -> null
    }

    /** Live state for `<base>/inverter/state`. [outageSince] is only emitted while the grid is OFF. */
    fun stateJson(snapshot: InverterSnapshot, grid: GridState?, outageSince: Long?, now: Long, zone: ZoneId): JsonObject =
        buildJsonObject {
            put("ts", isoTs(now, zone))
            put("grid", gridValue(grid))
            put("battery_soc", snapshot.batterySoc)
            put("mode", snapshot.mode.name)
            put("grid_voltage", round1(snapshot.gridVoltage))
            put("grid_frequency", round2(snapshot.gridFrequency))
            put("load_power", snapshot.validOutputPower)
            put("pv_power", snapshot.pvPower)
            put("battery_voltage", round1(snapshot.batteryVoltage))
            put("battery_current", round1(snapshot.batteryCurrent))
            put("battery_power", (snapshot.batteryVoltage * snapshot.batteryCurrent).roundToInt())
            put("inverter_temp", snapshot.inverterTemp)
            put("dc_temp", snapshot.dcTemp)
            put("outage_since", outageSince?.takeIf { grid == GridState.DISCONNECTED }?.let { isoTs(it, zone) })
        }

    /** Event for `<base>/inverter/event` (HA MQTT event entity: requires `event_type`). */
    fun eventJson(event: HaEvent, zone: ZoneId): JsonObject = buildJsonObject {
        put("event_type", event.type)
        put("ts", isoTs(event.ts, zone))
        when (event) {
            is HaEvent.GridChange -> {
                put("since", isoTs(event.since, zone))
                put("soc", event.soc)
                put("previous_duration_s", event.previousDurationMs?.let { it / 1000 })
            }
            is HaEvent.BatteryThreshold -> {
                put("threshold", event.threshold)
                put("soc", event.soc)
            }
            is HaEvent.BotOnline -> put("offline_duration_s", event.offlineDurationMs?.let { it / 1000 })
            is HaEvent.InverterLost, is HaEvent.InverterRestored -> Unit
        }
    }

    /** Extracts the published numbers from the /stats reports (TODAY, WEEK, MONTH). */
    fun statsValues(today: StatsReport, week: StatsReport, month: StatsReport): StatsValues {
        val t = today.allSegments
        return StatsValues(
            outageTodayMs = t.total(SegmentKind.OUTAGE),
            presenceTodayMs = t.total(SegmentKind.PRESENCE),
            noDataTodayMs = t.total(SegmentKind.NO_DATA),
            outagesTodayCount = t.count { it.kind == SegmentKind.OUTAGE },
            outage7dMs = week.allSegments.total(SegmentKind.OUTAGE),
            outage30dMs = month.allSegments.total(SegmentKind.OUTAGE),
        )
    }

    /** Stats + forecast for `<base>/stats`. */
    fun statsJson(stats: StatsValues, forecast: ForecastResult?, now: Long, zone: ZoneId): JsonObject = buildJsonObject {
        put("ts", isoTs(now, zone))
        put("outage_today_min", minutes(stats.outageTodayMs))
        put("presence_today_min", minutes(stats.presenceTodayMs))
        put("no_data_today_min", minutes(stats.noDataTodayMs))
        put("outages_today_count", stats.outagesTodayCount)
        put("outage_7d_min", minutes(stats.outage7dMs))
        put("outage_30d_min", minutes(stats.outage30dMs))
        putForecast(forecast, now, zone)
    }

    private fun JsonObjectBuilder.putForecast(forecast: ForecastResult?, now: Long, zone: ZoneId) {
        put("battery_runtime_min", forecast?.let { minutes(it.timeLeftMs) })
        put("battery_empty_at", forecast?.let { isoTs(now + it.timeLeftMs, zone) })
        put("battery_runtime_capped", forecast?.capped)
    }

    /** Whole minutes, truncated (same as the Telegram "Xh Ym" texts). */
    private fun minutes(ms: Long): Long = maxOf(0L, ms) / 60_000

    private fun round1(v: Double) = Math.round(v * 10) / 10.0
    private fun round2(v: Double) = Math.round(v * 100) / 100.0
}

data class StatsValues(
    val outageTodayMs: Long,
    val presenceTodayMs: Long,
    val noDataTodayMs: Long,
    val outagesTodayCount: Int,
    val outage7dMs: Long,
    val outage30dMs: Long,
)

/** Events published to `<base>/inverter/event`. */
sealed class HaEvent(val type: String) {
    abstract val ts: Long

    /** `outage` / `restore`; [previousDurationMs] = how long the previous state lasted (as in Telegram). */
    data class GridChange(
        override val ts: Long,
        val newState: GridState,
        val since: Long,
        val soc: Int,
        val previousDurationMs: Long?,
    ) : HaEvent(if (newState == GridState.DISCONNECTED) "outage" else "restore")

    data class BatteryThreshold(override val ts: Long, val threshold: Int, val soc: Int) : HaEvent("battery_threshold")
    data class InverterLost(override val ts: Long) : HaEvent("inverter_lost")
    data class InverterRestored(override val ts: Long) : HaEvent("inverter_restored")
    data class BotOnline(override val ts: Long, val offlineDurationMs: Long?) : HaEvent("bot_online")

    companion object {
        val ALL_TYPES = listOf("outage", "restore", "battery_threshold", "inverter_lost", "inverter_restored", "bot_online")
    }
}
