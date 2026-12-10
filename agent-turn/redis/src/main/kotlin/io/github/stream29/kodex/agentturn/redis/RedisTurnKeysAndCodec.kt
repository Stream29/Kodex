package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.canonicalIdentity
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.util.HexFormat

internal class RedisTurnKeys(
    rawKeyPrefix: String,
    val wakeupStreamKey: String = "${rawKeyPrefix.trimEnd(':')}:wakeups",
) {
    val prefix: String = rawKeyPrefix.trimEnd(':')

    private fun agentPrefix(agentId: AgentId): String = "$prefix:{${agentId.value}}"

    fun turnKey(agentId: AgentId): String = "${agentPrefix(agentId)}:turn"
    fun controlsKey(agentId: AgentId): String = "${agentPrefix(agentId)}:controls"
    fun controlsVersionKey(agentId: AgentId): String = "${agentPrefix(agentId)}:controls_ver"
    fun admissionKey(agentId: AgentId, commandId: String): String = "${agentPrefix(agentId)}:admission:$commandId"
    fun wakeupQueuedKey(agentId: AgentId): String = "${agentPrefix(agentId)}:wakeup_queued"
    fun controlsChannel(agentId: AgentId): String = "${agentPrefix(agentId)}:events:controls"
    fun turnChannel(agentId: AgentId): String = "${agentPrefix(agentId)}:events:turn"
    fun headChannel(agentId: AgentId): String = "${agentPrefix(agentId)}:events:head"
    fun headKey(agentId: AgentId): String = "${agentPrefix(agentId)}:head"
    fun errorChannel(agentId: AgentId): String = "${agentPrefix(agentId)}:events:error"
    val watchdogKey: String = "$prefix:watchdog:active_turns"
    val watchdogStatesKey: String = "$prefix:watchdog:turn_states"
    val watchdogClaimsKey: String = "$prefix:watchdog:claims"
}

// Lua reads these top-level clocks without rounding Int64s through cjson's double representation.
private fun JsonObject.mapClock(field: String, convert: (String) -> JsonPrimitive): JsonObject =
    get(field)?.let { JsonObject(this + (field to convert(it.jsonPrimitive.content))) } ?: this

internal fun encodeTurn(state: TurnState.Active): String =
    TurnControlJson.encodeToJsonElement(TurnState.serializer(), state).jsonObject.mapClock("turnClock", ::JsonPrimitive)
        .toString()

internal fun decodeTurn(raw: String): TurnState.Active =
    TurnControlJson.decodeFromJsonElement(
        TurnState.serializer(),
        TurnControlJson.parseToJsonElement(raw).jsonObject.mapClock("turnClock") { JsonPrimitive(it.toLong()) },
    ) as TurnState.Active

internal fun encodeControl(control: TurnControl): String =
    TurnControlJson.encodeToJsonElement(TurnControl.serializer(), control).jsonObject
        .mapClock("targetEpoch", ::JsonPrimitive).toString()

internal fun decodeControl(raw: String): TurnControl =
    TurnControlJson.decodeFromJsonElement(
        TurnControl.serializer(),
        TurnControlJson.parseToJsonElement(raw).jsonObject.mapClock("targetEpoch") { JsonPrimitive(it.toLong()) },
    )

internal fun controlFingerprint(control: TurnControl): String {
    require(control.commandId.isNotBlank()) { "TurnControl.commandId must not be blank." }
    require(control !is TurnControl.Steer || control.events.isNotEmpty()) { "Steer must contain events." }
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(control.canonicalIdentity().encodeToByteArray()))
}

internal fun decodeHead(raw: String): TimelineHead =
    TimelineHead(RevertClock(raw.substringBefore(':').toLong()), raw.substringAfter(':').toInt())
