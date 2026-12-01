package io.github.stream29.kodex.agenteventbus

import io.github.stream29.kodex.utils.mq.MqBroker
import io.github.stream29.kodex.utils.mq.MqTopicSignal
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private val NotificationJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

/** Publishes [signal] as JSON on its notification routing key on [BackendMqExchanges.Broadcast]. */
public suspend fun MqBroker.publishNotification(signal: AgentNotificationSignal, headers: Map<String, String> = emptyMap()) {
    val body = NotificationJson.encodeToString(AgentNotificationSignal.serializer(), signal).encodeToByteArray()
    publish(BackendMqExchanges.Broadcast, signal.routingKey, body, headers)
}

/** Receives transient notifications and broker resync markers, skipping invalid notification bodies. */
public fun MqBroker.subscribeNotifications(bufferCapacity: Int): Flow<NotificationDelivery> =
    subscribeTopic(BackendMqExchanges.Broadcast, setOf(BackendSignalKeys.AllNotifications), bufferCapacity)
        .mapNotNull { delivery ->
            when (delivery) {
                is MqTopicSignal.Message -> delivery.message.let { message ->
                    val signal = try {
                        NotificationJson.decodeFromString<AgentNotificationSignal>(message.body.decodeToString())
                    } catch (_: SerializationException) {
                        null
                    }
                    signal?.takeIf { it.routingKey == message.routingKey }?.let {
                        NotificationDelivery.Signal(it, message.headers)
                    }
                }
                is MqTopicSignal.ResyncRequired -> NotificationDelivery.ResyncRequired(delivery.reason)
            }
        }

private val AgentNotificationSignal.routingKey: String
    get() = when (this) {
        is AgentNotificationSignal.AskUserCreated -> BackendSignalKeys.NotificationAskUserCreated
        is AgentNotificationSignal.StopAssistantMessage -> BackendSignalKeys.NotificationStopAssistant
        is AgentNotificationSignal.StopUnhandledError -> BackendSignalKeys.NotificationStopError
    }
