package com.mthkr.ha

import com.mthkr.forecast.ForecastResult
import com.mthkr.inverter.InverterSnapshot
import com.mthkr.monitor.GridState
import com.mthkr.stats.DayTimeline
import com.mthkr.stats.Segment
import com.mthkr.stats.SegmentKind
import com.mthkr.stats.StatsPeriod
import com.mthkr.stats.StatsReport
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals

private val ZONE = ZoneId.of("Europe/Kyiv")
private const val MIN = 60_000L

/** 2026-12-10 19:42:10.5 Kyiv (+02:00). */
private val NOW = ZonedDateTime.of(2026, 12, 10, 19, 42, 10, 500_000_000, ZONE).toInstant().toEpochMilli()

private fun snap(
    gridV: Double = 229.84, outputPower: Int = 412, batteryV: Double = 52.4, batteryA: Double = 1.0, mode: Int = 2,
) = InverterSnapshot(
    modeCode = mode, gridVoltage = gridV, gridFrequency = 49.996, gridPower = 0,
    outputVoltage = 230.0, outputCurrent = 1.8, outputPower = outputPower, outputApparentPower = 450,
    batteryVoltage = batteryV, pvVoltage = 0.0, pvPower = 0, pvChargingPower = 0,
    inverterTemp = 34, dcTemp = 31, batterySoc = 78, batteryCurrent = batteryA, timestamp = NOW,
)

/** Compares as parsed JSON (key order and number formatting independent). */
private fun assertJson(expected: String, actual: JsonObject) =
    assertEquals(Json.parseToJsonElement(expected).jsonObject, Json.parseToJsonElement(actual.toString()).jsonObject)

class HaPayloadsTest {
    @Test
    fun `timestamps are iso with offset in configured zone`() {
        assertEquals("2026-12-10T19:42:10+02:00", HaPayloads.isoTs(NOW, ZONE))
        assertEquals("2026-12-10T17:42:10Z", HaPayloads.isoTs(NOW, ZoneId.of("UTC")))
    }

    @Test
    fun `state json for a normal snapshot`() {
        assertJson(
            """{"ts":"2026-12-10T19:42:10+02:00","grid":"ON","battery_soc":78,"mode":"LINE","grid_voltage":229.8,
               "grid_frequency":50.0,"load_power":412,"pv_power":0,"battery_voltage":52.4,"battery_current":1.0,
               "battery_power":52,"inverter_temp":34,"dc_temp":31,"outage_since":null}""",
            HaPayloads.stateJson(snap(), GridState.CONNECTED, outageSince = null, now = NOW, zone = ZONE)
        )
    }

    @Test
    fun `state json with invalid output power, discharging battery and outage`() {
        val since = NOW - 90 * MIN
        val json = HaPayloads.stateJson(
            snap(gridV = 0.0, outputPower = 65535, batteryA = -7.9, mode = 3), GridState.DISCONNECTED, since, NOW, ZONE
        )
        assertEquals(JsonNull, json["load_power"])
        assertJson(
            """{"ts":"2026-12-10T19:42:10+02:00","grid":"OFF","battery_soc":78,"mode":"BATTERY","grid_voltage":0.0,
               "grid_frequency":50.0,"load_power":null,"pv_power":0,"battery_voltage":52.4,"battery_current":-7.9,
               "battery_power":-414,"inverter_temp":34,"dc_temp":31,"outage_since":"2026-12-10T18:12:10+02:00"}""",
            json
        )
    }

    @Test
    fun `state json with unknown grid`() {
        val json = HaPayloads.stateJson(snap(), grid = null, outageSince = NOW, now = NOW, zone = ZONE)
        assertEquals(JsonNull, json["grid"])
        assertEquals(JsonNull, json["outage_since"]) // only while the grid is OFF
    }

    @Test
    fun `event json for every type`() {
        val since = NOW - 20_000
        assertJson(
            """{"event_type":"outage","ts":"2026-12-10T19:42:10+02:00","since":"2026-12-10T19:41:50+02:00","soc":80,
               "previous_duration_s":7200}""",
            HaPayloads.eventJson(HaEvent.GridChange(NOW, GridState.DISCONNECTED, since, 80, 7_200_000), ZONE)
        )
        assertJson(
            """{"event_type":"restore","ts":"2026-12-10T19:42:10+02:00","since":"2026-12-10T19:41:50+02:00","soc":40,
               "previous_duration_s":null}""",
            HaPayloads.eventJson(HaEvent.GridChange(NOW, GridState.CONNECTED, since, 40, null), ZONE)
        )
        assertJson(
            """{"event_type":"battery_threshold","ts":"2026-12-10T19:42:10+02:00","threshold":30,"soc":29}""",
            HaPayloads.eventJson(HaEvent.BatteryThreshold(NOW, 30, 29), ZONE)
        )
        assertJson(
            """{"event_type":"inverter_lost","ts":"2026-12-10T19:42:10+02:00"}""",
            HaPayloads.eventJson(HaEvent.InverterLost(NOW), ZONE)
        )
        assertJson(
            """{"event_type":"inverter_restored","ts":"2026-12-10T19:42:10+02:00"}""",
            HaPayloads.eventJson(HaEvent.InverterRestored(NOW), ZONE)
        )
        assertJson(
            """{"event_type":"bot_online","ts":"2026-12-10T19:42:10+02:00","offline_duration_s":125}""",
            HaPayloads.eventJson(HaEvent.BotOnline(NOW, 125_900), ZONE)
        )
        assertJson(
            """{"event_type":"bot_online","ts":"2026-12-10T19:42:10+02:00","offline_duration_s":null}""",
            HaPayloads.eventJson(HaEvent.BotOnline(NOW, null), ZONE)
        )
    }

    @Test
    fun `stats json from reports and forecast`() {
        val day0 = ZonedDateTime.of(2026, 12, 10, 0, 0, 0, 0, ZONE).toInstant().toEpochMilli()
        fun seg(kind: SegmentKind, fromMin: Long, toMin: Long) = Segment(kind, day0 + fromMin * MIN, day0 + toMin * MIN)
        val todaySegments = listOf(
            seg(SegmentKind.PRESENCE, 0, 100), seg(SegmentKind.OUTAGE, 100, 160), seg(SegmentKind.NO_DATA, 160, 163),
            seg(SegmentKind.PRESENCE, 163, 1000), seg(SegmentKind.OUTAGE, 1000, 1074),
        )
        fun report(period: StatsPeriod, days: List<DayTimeline>) =
            StatsReport(period, LocalDate.of(2026, 12, 10), NOW, ZONE, days)
        val today = DayTimeline(LocalDate.of(2026, 12, 10), day0, day0 + 1440 * MIN, todaySegments)
        val yesterday = DayTimeline(LocalDate.of(2026, 12, 9), day0 - 1440 * MIN, day0,
            listOf(Segment(SegmentKind.OUTAGE, day0 - 1440 * MIN, day0 - 1000 * MIN)))
        val values = HaPayloads.statsValues(
            report(StatsPeriod.TODAY, listOf(today)),
            report(StatsPeriod.WEEK, listOf(yesterday, today)),
            report(StatsPeriod.MONTH, listOf(yesterday, today)),
        )
        assertEquals(StatsValues(134 * MIN, 937 * MIN, 3 * MIN, 2, 574 * MIN, 574 * MIN), values)

        val forecast = ForecastResult(timeLeftMs = 312 * MIN + 30_000, capped = false, avgW = 400.0, smart = true)
        assertJson(
            """{"ts":"2026-12-10T19:42:10+02:00","outage_today_min":134,"presence_today_min":937,"no_data_today_min":3,
               "outages_today_count":2,"outage_7d_min":574,"outage_30d_min":574,"battery_runtime_min":312,
               "battery_empty_at":"2026-12-11T00:54:40+02:00","battery_runtime_capped":false}""",
            HaPayloads.statsJson(values, forecast, NOW, ZONE)
        )
        val none = HaPayloads.statsJson(values, null, NOW, ZONE)
        assertEquals(JsonNull, none["battery_runtime_min"])
        assertEquals(JsonNull, none["battery_empty_at"])
        assertEquals(JsonNull, none["battery_runtime_capped"])
    }
}
