package com.mthkr.ha

import com.mthkr.config.MqttConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PahoMqttConnectionTest {
    @Test
    fun `unreachable broker does not throw or block, publish is dropped, shutdown returns`() {
        val freePort = ServerSocket(0).use { it.localPort } // closed again → connection refused
        val conn = PahoMqttConnection(
            MqttConfig(enabled = true, host = "127.0.0.1", port = freePort, password = "x"),
            willTopic = "t/availability", willPayload = "offline",
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var connected = false
        conn.start(scope, { connected = true }, { _, _ -> })
        conn.publish("t/event", "{}", 1, false) // before first connect → dropped, no exception
        Thread.sleep(500)
        assertFalse(conn.isConnected)
        assertFalse(connected)
        val started = System.currentTimeMillis()
        conn.shutdown("t/availability", "offline")
        assertTrue(System.currentTimeMillis() - started < 5_000)
        scope.cancel()
    }
}
