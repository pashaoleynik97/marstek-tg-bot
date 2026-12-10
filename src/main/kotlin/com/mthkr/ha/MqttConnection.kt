package com.mthkr.ha

import com.mthkr.config.MqttConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.eclipse.paho.client.mqttv3.DisconnectedBufferOptions
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean

/** Minimal MQTT client abstraction (lets the publisher be tested without a broker). */
interface MqttConnection {
    val isConnected: Boolean

    /**
     * Connects in the background and keeps the connection up. [onConnected] runs after every (re)connect
     * (`first` = the first successful connect), [onMessage] for subscribed topics. Neither may block for long.
     */
    fun start(scope: CoroutineScope, onConnected: (first: Boolean) -> Unit, onMessage: (topic: String, payload: String) -> Unit)

    /** Non-blocking; when disconnected the message is buffered (after the first connect) or dropped. */
    fun publish(topic: String, payload: String, qos: Int, retained: Boolean)

    fun subscribe(topic: String, qos: Int)

    /** Publishes [finalTopic]/[finalPayload] (retained, QoS 1) if connected, then disconnects. Blocks ≤ a few seconds. */
    fun shutdown(finalTopic: String, finalPayload: String)
}

private const val FIRST_CONNECT_RETRY_MS = 30_000L
private const val SHUTDOWN_WAIT_MS = 2_000L

/**
 * Eclipse Paho implementation. Paho only auto-reconnects after a first successful connect, so the first
 * connect is retried here every [FIRST_CONNECT_RETRY_MS]. In-memory persistence only (nothing written to disk).
 */
class PahoMqttConnection(
    private val config: MqttConfig,
    private val willTopic: String,
    private val willPayload: String,
) : MqttConnection {
    private val log = LoggerFactory.getLogger(PahoMqttConnection::class.java)
    private val serverUri = "tcp://${config.host}:${config.port}"
    private val client = MqttAsyncClient(serverUri, config.clientId, MemoryPersistence()).apply {
        setBufferOpts(DisconnectedBufferOptions().apply {
            isBufferEnabled = true
            bufferSize = 100
            isPersistBuffer = false
            isDeleteOldestMessages = true
        })
    }
    private val everConnected = AtomicBoolean(false)
    @Volatile private var stopped = false

    override val isConnected: Boolean get() = client.isConnected

    override fun start(
        scope: CoroutineScope,
        onConnected: (first: Boolean) -> Unit,
        onMessage: (topic: String, payload: String) -> Unit,
    ) {
        client.setCallback(object : MqttCallbackExtended {
            override fun connectComplete(reconnect: Boolean, serverURI: String) {
                val first = everConnected.compareAndSet(false, true)
                log.info("MQTT connected to {} ({})", serverURI, if (reconnect) "reconnect" else "connect")
                // Off Paho's callback thread: the handler may read SQLite.
                scope.launch { runCatching { onConnected(first) }.onFailure { log.warn("MQTT on-connect failed: {}", it.message, it) } }
            }

            override fun connectionLost(cause: Throwable?) {
                log.warn("MQTT connection lost: {} — reconnecting automatically", cause?.message)
            }

            override fun messageArrived(topic: String, message: MqttMessage) {
                val payload = String(message.payload, Charsets.UTF_8)
                scope.launch { runCatching { onMessage(topic, payload) }.onFailure { log.warn("MQTT message handler failed: {}", it.message, it) } }
            }

            override fun deliveryComplete(token: IMqttDeliveryToken?) {}
        })

        val options = MqttConnectOptions().apply {
            isAutomaticReconnect = true
            isCleanSession = true
            connectionTimeout = 10
            keepAliveInterval = 30
            maxReconnectDelay = 60_000
            maxInflight = 100
            config.username?.let { userName = it }
            config.password?.let { password = it.toCharArray() }
            setWill(willTopic, willPayload.toByteArray(), 1, true)
        }

        log.info("MQTT: connecting to {} as client '{}' (user {})", serverUri, config.clientId, config.username ?: "-")
        scope.launch {
            while (isActive && !stopped && !everConnected.get()) {
                try {
                    client.connect(options).waitForCompletion(15_000)
                    return@launch // from now on Paho reconnects by itself
                } catch (e: Exception) {
                    log.warn("MQTT connect to {} failed: {} — retrying in {}s", serverUri, e.message, FIRST_CONNECT_RETRY_MS / 1000)
                }
                delay(FIRST_CONNECT_RETRY_MS)
            }
        }
    }

    override fun publish(topic: String, payload: String, qos: Int, retained: Boolean) {
        try {
            client.publish(topic, payload.toByteArray(Charsets.UTF_8), qos, retained)
        } catch (e: Exception) {
            log.debug("MQTT publish to {} dropped: {}", topic, e.message)
        }
    }

    override fun subscribe(topic: String, qos: Int) {
        try {
            client.subscribe(topic, qos)
        } catch (e: Exception) {
            log.warn("MQTT subscribe to {} failed: {}", topic, e.message)
        }
    }

    override fun shutdown(finalTopic: String, finalPayload: String) {
        stopped = true
        try {
            if (client.isConnected) {
                client.publish(finalTopic, finalPayload.toByteArray(), 1, true).waitForCompletion(SHUTDOWN_WAIT_MS)
                client.disconnect(SHUTDOWN_WAIT_MS).waitForCompletion(SHUTDOWN_WAIT_MS + 1_000)
                log.info("MQTT disconnected cleanly")
            }
        } catch (e: Exception) {
            log.warn("MQTT clean shutdown failed: {} (broker will publish the last will)", e.message)
        } finally {
            runCatching { client.close(true) }
        }
    }
}
