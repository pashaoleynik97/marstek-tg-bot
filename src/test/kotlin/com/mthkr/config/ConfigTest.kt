package com.mthkr.config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val BASE = """
bot:
  tg-bot-token: "123456:ABC"
  tg-chat-ids: [1]
marstek:
  device-ip: "192.0.2.1"
inverter:
  dongle-ip: "192.0.2.2"
""".trimIndent()

class ConfigTest {
    @Test
    fun `config without mqtt leaves it disabled`() {
        val cfg = parseConfig(BASE)
        assertNull(cfg.mqtt)
        assertFalse(cfg.mqtt?.enabled == true)
    }

    @Test
    fun `mqtt section parses with defaults and hides password`() {
        val cfg = parseConfig(
            BASE + "\n" + """
            mqtt:
              enabled: true
              host: "192.0.2.10"
              username: "inverter-bot"
              password: "secret-value"
            """.trimIndent()
        )
        val mqtt = assertNotNull(cfg.mqtt)
        assertTrue(mqtt.enabled)
        assertEquals("192.0.2.10", mqtt.host)
        assertEquals(1883, mqtt.port)
        assertEquals("marstek-tg-bot", mqtt.clientId)
        assertEquals("marstek-bot", mqtt.baseTopic)
        assertEquals("homeassistant", mqtt.discoveryPrefix)
        assertEquals("Inverter", mqtt.deviceName)
        assertEquals(30, mqtt.stateIntervalSeconds)
        assertEquals(300, mqtt.statsIntervalSeconds)
        assertFalse(mqtt.toString().contains("secret-value"))
    }

    @Test
    fun `mqtt enabled defaults to false`() {
        val cfg = parseConfig(BASE + "\nmqtt:\n  host: \"192.0.2.10\"")
        assertFalse(cfg.mqtt!!.enabled)
    }
}
