package io.github.stream29.kodex.agentturn.contract

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Includes the epoch and all ACP prompt coordinates on the command. Queue observations and the
 * outer sealed-winner proof are not command identity. Object field order is insignificant.
 */
public fun TurnControl.canonicalIdentity(): String {
    val command = when (val unobserved = withQueueObservation(null, null)) {
        is TurnControl.ReconfigureExecution -> unobserved.copy(intent = unobserved.intent.orderedIncludes())
        else -> unobserved
    }
    return TurnControlJson.encodeToJsonElement(TurnControl.serializer(), command).orderedObjects().toString()
}

private fun ExecutionConfigurationIntent.orderedIncludes(): ExecutionConfigurationIntent = when (this) {
    is ExecutionConfigurationIntent.Target -> copy(runner = runner.orderedIncludes())
    is ExecutionConfigurationIntent.Patch.Runner -> copy(value = value.orderedIncludes())
    is ExecutionConfigurationIntent.Patch.Includes -> copy(value = value.sortedBy { it.name }.toSet())
    // Omitted selection fields and explicit defaults have different identities until dequeue.
    is ExecutionConfigurationIntent.Patch.Responses -> this
    else -> this
}

private fun ExecutionRunnerTarget.orderedIncludes(): ExecutionRunnerTarget = when (this) {
    is ExecutionRunnerTarget.Responses -> copy(include = include.sortedBy { it.name }.toSet())
    is ExecutionRunnerTarget.Acp -> this
}

private fun JsonElement.orderedObjects(): JsonElement = when (this) {
    is JsonObject -> JsonObject(entries.sortedBy { it.key }.associate { (key, value) -> key to value.orderedObjects() })
    is JsonArray -> JsonArray(map { it.orderedObjects() })
    else -> this
}
