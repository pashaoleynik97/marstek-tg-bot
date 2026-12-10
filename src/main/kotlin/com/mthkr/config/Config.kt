package com.mthkr.config

import com.charleskorn.kaml.Yaml
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File

@Serializable
data class AppConfig(
    val bot: BotConfig,
    val marstek: MarstekConfig,
    val inverter: InverterConfig,
    val database: DatabaseConfig = DatabaseConfig(),
    val forecast: ForecastConfig = ForecastConfig(),
    /** Optional Home Assistant MQTT publishing; absent or disabled = off. */
    val mqtt: MqttConfig? = null,
    /** IANA zone used for stats day boundaries and HH:mm times. */
    val timezone: String = "Europe/Kyiv"
)

@Serializable
data class InverterConfig(
    @SerialName("dongle-ip") val dongleIp: String,
    @SerialName("dongle-udp-port") val dongleUdpPort: Int = 58899,
    @SerialName("tcp-port") val tcpPort: Int = 8899,
    @SerialName("modbus-slave") val modbusSlave: Int = 1,
    @SerialName("poll-interval-seconds") val pollIntervalSeconds: Long = 10,
    @SerialName("grid-voltage-threshold") val gridVoltageThreshold: Double = 170.0
)

@Serializable
data class ForecastConfig(
    /** Usable battery energy from 100 % to 0 %, Wh — fallback until the capacity is learned from history. */
    @SerialName("battery-capacity-wh") val batteryCapacityWh: Double = 10_000.0,
    /** Forecasts estimate time until the battery reaches this SoC, %. */
    @SerialName("cutoff-soc") val cutoffSoc: Int = 12,
    /** How often a history sample is recorded while running on battery. */
    @SerialName("sample-interval-minutes") val sampleIntervalMinutes: Long = 5,
    /** Samples older than this are deleted. */
    @SerialName("retention-days") val retentionDays: Long = 90,
    /** Recency weighting of the hourly load profile: a sample's weight halves every N days. */
    @SerialName("profile-half-life-days") val profileHalfLifeDays: Double = 7.0,
    /** History window used to learn usable Wh per 1 % SoC. */
    @SerialName("capacity-window-days") val capacityWindowDays: Long = 30,
    /** Recency weighting of the capacity learning. */
    @SerialName("capacity-half-life-days") val capacityHalfLifeDays: Double = 30.0
)

@Serializable
data class MqttConfig(
    val enabled: Boolean = false,
    val host: String,
    val port: Int = 1883,
    val username: String? = null,
    val password: String? = null,
    @SerialName("client-id") val clientId: String = "marstek-tg-bot",
    @SerialName("base-topic") val baseTopic: String = "marstek-bot",
    @SerialName("discovery-prefix") val discoveryPrefix: String = "homeassistant",
    /** HA builds entity ids from it (e.g. "Inverter" -> sensor.inverter_battery). */
    @SerialName("device-name") val deviceName: String = "Inverter",
    @SerialName("state-interval-seconds") val stateIntervalSeconds: Long = 30,
    @SerialName("stats-interval-seconds") val statsIntervalSeconds: Long = 300,
) {
    /** Never expose the password (e.g. in logs). */
    override fun toString(): String =
        "MqttConfig(enabled=$enabled, host=$host, port=$port, username=$username, password=${if (password == null) "null" else "***"}, " +
            "clientId=$clientId, baseTopic=$baseTopic, discoveryPrefix=$discoveryPrefix, deviceName=$deviceName, " +
            "stateIntervalSeconds=$stateIntervalSeconds, statsIntervalSeconds=$statsIntervalSeconds)"
}

@Serializable
data class DatabaseConfig(
    @SerialName("db-path") val dbPath: String = "data/grid_state.db"
)

@Serializable
data class BotConfig(
    @SerialName("tg-bot-token") val tgBotToken: String,
    @SerialName("tg-chat-ids") val tgChatIds: List<Long>
)

@Serializable
data class MarstekConfig(
    @SerialName("device-ip") val deviceIp: String,
    @SerialName("udp-port") val udpPort: Int = 30000,
    /** No longer used (Marstek is only queried on /status); kept for config compatibility. */
    @SerialName("poll-interval-seconds") val pollIntervalSeconds: Long = 30
)

fun parseConfig(text: String): AppConfig = Yaml.default.decodeFromString(AppConfig.serializer(), text)

fun loadConfig(path: String): AppConfig {
    val file = File(path)
    if (!file.exists()) {
        System.err.println("Config file not found: $path")
        System.exit(1)
    }
    return try {
        parseConfig(file.readText())
    } catch (e: Exception) {
        System.err.println("Failed to parse config file: ${e.message}")
        System.exit(1)
        throw e
    }
}