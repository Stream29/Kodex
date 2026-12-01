package io.github.stream29.kodex.agenteventbus

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.utils.mq.MqBroker
import io.github.stream29.kodex.utils.mq.MqResyncReason
import io.github.stream29.kodex.utils.mq.MqTopicSignal
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull

public object BackendMqExchanges {
    public const val Broadcast: String = "kodex.broadcast"
}

/** Backend broadcast routing keys and subscription patterns. */
public object BackendSignalKeys {
    public const val SessionGroups: String = "session.groups"
    public const val AllAgentTimelines: String = "agent.*.timeline"
    public const val AllAgentRunning: String = "agent.*.running"
    public const val AllAgentAwaitDeadlines: String = "agent.*.await_deadline"
    public const val AllAgentDeleted: String = "agent.*.deleted"
    public const val Schedules: String = "schedules"
    public const val GlobalSettingsBackend: String = "global.settings.backend"
    public const val GlobalSettingsFrontend: String = "global.settings.frontend"
    public const val GlobalModels: String = "global.models"
    public const val GlobalMcpServers: String = "global.mcp_servers"
    public const val GlobalAuthentication: String = "global.authentication"
    public const val GlobalAccountUsage: String = "global.account_usage"
    public const val AllGlobalSettings: String = "global.settings.#"
    public const val NotificationAskUserCreated: String = "notification.ask_user.created"
    public const val NotificationStopAssistant: String = "notification.stop.assistant"
    public const val NotificationStopError: String = "notification.stop.error"
    public const val AllNotifications: String = "notification.#"

    public fun agentTimeline(agentId: AgentId): String = agentSignalKey(agentId, "timeline")
    public fun agentRunning(agentId: AgentId): String = agentSignalKey(agentId, "running")
    public fun agentAwaitDeadline(agentId: AgentId): String = agentSignalKey(agentId, "await_deadline")
    public fun agentDeleted(agentId: AgentId): String = agentSignalKey(agentId, "deleted")
}

private fun agentSignalKey(agentId: AgentId, suffix: String): String = "agent.$agentId.$suffix"

public sealed interface SignalDelivery {
    public data class Signal(
        public val routingKey: String,
        public val headers: Map<String, String>,
    ) : SignalDelivery

    public data class ResyncRequired(public val reason: MqResyncReason) : SignalDelivery
}

/** Publishes an invalidation with an empty body on [BackendMqExchanges.Broadcast]. */
public suspend fun MqBroker.publishSignal(routingKey: String, headers: Map<String, String> = emptyMap()) {
    publish(BackendMqExchanges.Broadcast, routingKey, byteArrayOf(), headers)
}

/** Subscribes to empty-body invalidations, preserving overflow and reconnect notices. */
public fun MqBroker.subscribeSignals(
    bindingKeys: Set<String>,
    bufferCapacity: Int,
): Flow<SignalDelivery> = subscribeTopic(BackendMqExchanges.Broadcast, bindingKeys, bufferCapacity)
    .mapNotNull { delivery ->
        when (delivery) {
            is MqTopicSignal.Message -> delivery.message.takeIf { it.body.isEmpty() }?.let {
                SignalDelivery.Signal(it.routingKey, it.headers)
            }
            is MqTopicSignal.ResyncRequired -> SignalDelivery.ResyncRequired(delivery.reason)
        }
    }

/** Collects invalidation keys for the enclosing [publishAfterCommit] call. */
public fun interface AfterCommitSignals {
    public fun add(routingKey: String)
}

/**
 * Runs [commit], which must return only after the transaction has committed and throw on rollback.
 * After normal return, attempts to [MqBroker.tryPublish] each distinct collected key with an empty
 * body. A publication failure does not change the committed result or skip other keys.
 */
public fun <T> MqBroker.publishAfterCommit(
    headers: Map<String, String> = emptyMap(),
    commit: (AfterCommitSignals) -> T,
): T {
    val keys = linkedSetOf<String>()
    val result = commit { keys.add(it) }
    for (key in keys) {
        try {
            tryPublish(BackendMqExchanges.Broadcast, key, byteArrayOf(), headers)
        } catch (_: Exception) {
            // The transaction has already committed; invalidation is best effort.
        }
    }
    return result
}
