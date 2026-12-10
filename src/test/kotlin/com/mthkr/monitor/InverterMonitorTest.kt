package com.mthkr.monitor

import com.mthkr.db.BatterySampleRepository
import com.mthkr.db.InverterStateRepository
import com.mthkr.forecast.BatterySampleRecorder
import com.mthkr.inverter.InverterSnapshot
import com.mthkr.inverter.InverterSource
import com.mthkr.notifications.AlertSink
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class RecordingSink : AlertSink {
    val messages = mutableListOf<String>()
    override fun send(message: String) { messages += message }
    override fun sendWithPhoto(message: String, imageResourcePath: String) { messages += message }
}

private class RecordingListener : MonitorListener {
    data class Transition(val newState: GridState, val previous: GridState, val since: Long, val soc: Int, val durationMs: Long?)
    val transitions = mutableListOf<Transition>()
    val thresholds = mutableListOf<Int>()
    val events = mutableListOf<String>()
    var snapshots = 0
    override fun onSnapshot(snapshot: InverterSnapshot, gridState: GridState?, now: Long) { snapshots++ }
    override fun onGridTransition(newState: GridState, previous: GridState, since: Long, soc: Int, previousStateDurationMs: Long?) {
        transitions += Transition(newState, previous, since, soc, previousStateDurationMs)
    }
    override fun onBatteryThreshold(thresholdPercent: Int, soc: Int, now: Long) { thresholds += thresholdPercent }
    override fun onInverterConnectionLost(now: Long) { events += "lost" }
    override fun onInverterConnectionRestored(now: Long) { events += "restored" }
}

private class ThrowingListener : MonitorListener {
    override fun onSnapshot(snapshot: InverterSnapshot, gridState: GridState?, now: Long) = throw IllegalStateException("boom")
    override fun onGridTransition(newState: GridState, previous: GridState, since: Long, soc: Int, previousStateDurationMs: Long?) =
        throw IllegalStateException("boom")
    override fun onBatteryThreshold(thresholdPercent: Int, soc: Int, now: Long) = throw IllegalStateException("boom")
    override fun onInverterConnectionLost(now: Long) = throw IllegalStateException("boom")
}

private fun hms(ms: Long): String {
    val s = ms / 1000
    return "%02d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
}

private class FakeSource(var establishOk: Boolean) : InverterSource {
    var session = false
    var snapshot: InverterSnapshot? = null
    override fun hasSession() = session
    override fun establishSession(): Boolean { session = establishOk; return establishOk }
    override fun readSnapshot() = snapshot
    override fun heartbeat() = true
}

private fun snap(gridV: Double, soc: Int) = InverterSnapshot(
    modeCode = if (gridV > 0) 2 else 3, gridVoltage = gridV, gridFrequency = 50.0, gridPower = 0,
    outputVoltage = 230.0, outputCurrent = 1.0, outputPower = 200, outputApparentPower = 250,
    batteryVoltage = 52.0, pvVoltage = 0.0, pvPower = 0, pvChargingPower = 0,
    inverterTemp = 25, dcTemp = 25, batterySoc = soc, batteryCurrent = 0.0, timestamp = 0,
)

class InverterMonitorTest {
    private fun repo() = InverterStateRepository(Files.createTempDirectory("mon").resolve("t.db").toString())

    @Test
    fun `outage needs two polls, is recorded and notified, then restore`() {
        val repo = repo()
        val sink = RecordingSink()
        var now = 1_000_000L
        val m = InverterMonitor(FakeSource(true), sink, repo, 10, 170.0) { now }

        m.onSnapshot(snap(230.0, 80), now)        // first ever → recorded silently after confirm
        now += 10_000; m.onSnapshot(snap(230.0, 80), now)
        assertEquals(GridState.CONNECTED, m.getGridState())
        assertTrue(sink.messages.isEmpty())

        now += 10_000; m.onSnapshot(snap(230.0, 80), now)
        now += 10_000; m.onSnapshot(snap(0.0, 80), now)   // candidate
        val outageStart = now
        assertEquals(GridState.CONNECTED, m.getGridState())
        now += 10_000; m.onSnapshot(snap(0.0, 79), now)   // confirmed
        assertEquals(GridState.DISCONNECTED, m.getGridState())
        assertEquals(1, sink.messages.size)
        assertTrue(sink.messages[0].startsWith("⚡ POWER OUTAGE DETECTED"))

        now += 10_000; m.onSnapshot(snap(0.0, 69), now)   // crossed 70 → threshold alert
        assertTrue(sink.messages.last().startsWith("🔋 Battery at 60%"), sink.messages.last())

        now += 10_000; m.onSnapshot(snap(231.0, 69), now)
        now += 10_000; m.onSnapshot(snap(231.0, 69), now)
        assertEquals(GridState.CONNECTED, m.getGridState())
        assertTrue(sink.messages.last().startsWith("✅ GRID RESTORED"))
        assertTrue(sink.messages.last().contains("Outage was for"))

        val all = repo.findOverlapping(0, Long.MAX_VALUE)
        assertEquals(listOf(GridState.CONNECTED, GridState.DISCONNECTED, GridState.CONNECTED), all.map { it.state })
        assertEquals(outageStart, all[1].startTs)
        assertEquals(outageStart, all[0].endTs) // previous interval closed at transition point
    }

    @Test
    fun `single glitch poll does not trigger transition`() {
        val sink = RecordingSink()
        var now = 0L
        val m = InverterMonitor(FakeSource(true), sink, repo(), 10, 170.0) { now }
        repeat(3) { now += 10_000; m.onSnapshot(snap(230.0, 80), now) }
        now += 10_000; m.onSnapshot(snap(0.0, 80), now)
        now += 10_000; m.onSnapshot(snap(230.0, 80), now)
        assertEquals(GridState.CONNECTED, m.getGridState())
        assertTrue(sink.messages.isEmpty())
    }

    @Test
    fun `restart detects change that happened while offline`() {
        val repo = repo()
        repo.insert(GridState.CONNECTED, 0, 1_000_000, 100)
        val sink = RecordingSink()
        var now = 5_000_000L
        val m = InverterMonitor(FakeSource(true), sink, repo, 10, 170.0) { now }
        m.onSnapshot(snap(0.0, 60), now)
        now += 10_000; m.onSnapshot(snap(0.0, 60), now)
        assertEquals(1, sink.messages.size)
        assertTrue(sink.messages[0].startsWith("⚡ POWER OUTAGE DETECTED"))
        // old interval not stretched across downtime
        assertEquals(1_000_000, repo.findOverlapping(0, Long.MAX_VALUE).first().endTs)
    }

    @Test
    fun `connection lost and restored alerts are sent once`() {
        val sink = RecordingSink()
        val source = FakeSource(false)
        val m = InverterMonitor(source, sink, repo(), 10, 170.0)
        m.cycle(); m.cycle()
        assertEquals(1, sink.messages.size)
        assertTrue(sink.messages[0].startsWith("⚠️ INVERTER NOT RESPONDING"))
        source.establishOk = true
        source.snapshot = snap(230.0, 90)
        m.cycle()
        assertEquals("✅ Inverter connection restored", sink.messages[1])
        m.cycle()
        assertEquals(2, sink.messages.size)
    }

    @Test
    fun `65535 output power on grid does not break snapshot, detection or recording`() {
        val dir = Files.createTempDirectory("mon65535").resolve("t.db").toString()
        val samples = BatterySampleRepository(dir)
        val recorder = BatterySampleRecorder(samples, 5 * 60_000L, 90 * 86_400_000L, 170.0)
        val sink = RecordingSink()
        var now = 1_000_000L
        val m = InverterMonitor(FakeSource(true), sink, InverterStateRepository(dir), 10, 170.0, recorder) { now }
        fun onGrid() = snap(230.0, 99).copy(outputPower = 65535, batteryCurrent = -0.7)
        fun onBattery(soc: Int) = snap(0.0, soc).copy(batteryCurrent = -5.0)

        repeat(3) { now += 10_000; m.onSnapshot(onGrid(), now) }
        assertEquals(GridState.CONNECTED, m.getGridState())
        assertEquals(65535, assertNotNull(m.getLatestSnapshot()).outputPower) // live snapshot still updated
        assertEquals(0, samples.findSince(0).size)                           // nothing recorded on grid

        now += 10_000; m.onSnapshot(onBattery(98), now)
        now += 10_000; m.onSnapshot(onBattery(98), now)
        assertEquals(GridState.DISCONNECTED, m.getGridState())
        assertEquals(1, samples.findSince(0).size)

        now += 10_000; m.onSnapshot(onGrid(), now)
        now += 10_000; m.onSnapshot(onGrid(), now)
        assertEquals(GridState.CONNECTED, m.getGridState())
        assertTrue(sink.messages.last().startsWith("✅ GRID RESTORED"))
        assertEquals(1, samples.findSince(0).size)
    }

    @Test
    fun `listener gets transitions with the same since and duration as telegram, none for first state`() {
        val sink = RecordingSink()
        val l = RecordingListener()
        var now = 1_000_000L
        val m = InverterMonitor(FakeSource(true), sink, repo(), 10, 170.0, listeners = listOf(l)) { now }

        m.onSnapshot(snap(230.0, 80), now)
        now += 10_000; m.onSnapshot(snap(230.0, 80), now)
        assertEquals(GridState.CONNECTED, m.getGridState())
        assertTrue(l.transitions.isEmpty()) // first-ever confirmed state → no callback, like Telegram
        assertNull(m.getOutageSince())

        now += 10_000; m.onSnapshot(snap(0.0, 80), now)
        val outageStart = now
        now += 10_000; m.onSnapshot(snap(0.0, 79), now)
        assertEquals(1, l.transitions.size)
        val out = l.transitions[0]
        assertEquals(GridState.DISCONNECTED, out.newState)
        assertEquals(GridState.CONNECTED, out.previous)
        assertEquals(outageStart, out.since)
        assertEquals(79, out.soc)
        assertNull(out.durationMs) // DISCONNECTED never seen before → Telegram prints no duration either
        assertTrue(!sink.messages.last().contains("available for"))
        assertEquals(outageStart, m.getOutageSince())

        now += 10_000; m.onSnapshot(snap(0.0, 69), now)
        now += 10_000; m.onSnapshot(snap(0.0, 59), now)
        now += 10_000; m.onSnapshot(snap(231.0, 59), now)
        val restoreStart = now
        now += 10_000; m.onSnapshot(snap(231.0, 59), now)
        assertEquals(2, l.transitions.size)
        val back = l.transitions[1]
        assertEquals(GridState.CONNECTED, back.newState)
        assertEquals(GridState.DISCONNECTED, back.previous)
        assertEquals(restoreStart, back.since)
        assertEquals(restoreStart - outageStart, back.durationMs) // grid last seen = outage start
        assertTrue(sink.messages.last().contains("Outage was for ${hms(back.durationMs!!)}"))
        assertNull(m.getOutageSince())

        // second outage: duration = how long the grid was back (since the last DISCONNECTED observation)
        now += 10_000; m.onSnapshot(snap(0.0, 59), now)
        val outage2 = now
        now += 10_000; m.onSnapshot(snap(0.0, 59), now)
        assertEquals(outage2 - restoreStart, l.transitions[2].durationMs)
        assertTrue(sink.messages.last().contains("available for ${hms(outage2 - restoreStart)}"))

        // battery thresholds match Telegram battery messages one-to-one
        val batteryMessages = sink.messages.filter { it.startsWith("🔋 Battery at") }
        assertEquals(batteryMessages.map { it.removePrefix("🔋 Battery at ").substringBefore("%").toInt() }, l.thresholds)
        assertEquals(listOf(60, 50), l.thresholds)
        assertEquals(10, l.snapshots)
    }

    @Test
    fun `connection lost and restored callbacks match telegram alerts`() {
        val sink = RecordingSink()
        val l = RecordingListener()
        val source = FakeSource(false)
        val m = InverterMonitor(source, sink, repo(), 10, 170.0, listeners = listOf(l))
        m.cycle(); m.cycle()
        assertEquals(listOf("lost"), l.events)
        source.establishOk = true
        source.snapshot = snap(230.0, 90)
        m.cycle(); m.cycle()
        assertEquals(listOf("lost", "restored"), l.events)
        assertEquals(2, sink.messages.size)
    }

    @Test
    fun `throwing listener does not stop telegram or polling`() {
        val sink = RecordingSink()
        val l = RecordingListener()
        val source = FakeSource(false)
        var now = 1_000_000L
        val m = InverterMonitor(source, sink, repo(), 10, 170.0, listeners = listOf(ThrowingListener(), l)) { now }
        m.cycle()
        assertTrue(sink.messages[0].startsWith("⚠️ INVERTER NOT RESPONDING"))
        source.establishOk = true
        source.snapshot = snap(230.0, 80)
        assertEquals(10_000L, m.cycle())
        repeat(2) { now += 10_000; m.onSnapshot(snap(230.0, 80), now) }
        now += 10_000; m.onSnapshot(snap(0.0, 80), now)
        now += 10_000; m.onSnapshot(snap(0.0, 79), now)
        now += 10_000; m.onSnapshot(snap(0.0, 69), now)
        assertEquals(GridState.DISCONNECTED, m.getGridState())
        assertTrue(sink.messages.any { it.startsWith("⚡ POWER OUTAGE DETECTED") })
        assertTrue(sink.messages.last().startsWith("🔋 Battery at 60%"))
        assertEquals(1, l.transitions.size)
        assertEquals(listOf(60), l.thresholds)
        assertEquals(listOf("lost", "restored"), l.events)
    }

    @Test
    fun `outage start after restart spans bot downtime`() {
        val repo = repo()
        repo.insert(GridState.CONNECTED, 0, 1_000_000, 100)
        repo.insert(GridState.DISCONNECTED, 1_000_000, 2_000_000, 90)
        repo.insert(GridState.DISCONNECTED, 5_000_000, 6_000_000, 70) // after a no-data hole
        var now = 9_000_000L
        val m = InverterMonitor(FakeSource(true), RecordingSink(), repo, 10, 170.0) { now }
        m.onSnapshot(snap(0.0, 60), now)
        assertEquals(GridState.DISCONNECTED, m.getGridState())
        assertEquals(1_000_000, m.getOutageSince())
    }
}
