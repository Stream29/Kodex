package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.AcpPromptScope
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.canonicalIdentity
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

internal class RedisTurnKeys(
    rawKeyPrefix: String,
    val wakeupStreamKey: String = "${rawKeyPrefix.trimEnd(':')}:wakeups",
) {
    val prefix: String = rawKeyPrefix.trimEnd(':')

    private fun agentPrefix(agentId: AgentId): String = "$prefix:{${agentId.value}}"

    fun turnKey(agentId: AgentId): String = "${agentPrefix(agentId)}:turn"
    fun controlsKey(agentId: AgentId): String = "${agentPrefix(agentId)}:controls"
    fun controlsVersionKey(agentId: AgentId): String = "${agentPrefix(agentId)}:controls_ver"
    fun acpScopeKey(agentId: AgentId): String = "${agentPrefix(agentId)}:acp_scope"
    fun acpWaitsKey(agentId: AgentId): String = "${agentPrefix(agentId)}:acp_waits"
    fun admissionKey(
        agentId: AgentId,
        deduplicationScope: ControlDeduplicationScope,
        commandId: String,
    ): String = "${agentPrefix(agentId)}:admission:${deduplicationScope.wireName}:$commandId"
    fun legacyAdmissionKey(
        agentId: AgentId,
        commandId: String,
    ): String = "${agentPrefix(agentId)}:admission:$commandId"
    fun wakeupQueuedKey(agentId: AgentId): String = "${agentPrefix(agentId)}:wakeup_queued"
    fun controlsChannel(agentId: AgentId): String = "${agentPrefix(agentId)}:events:controls"
    fun turnChannel(agentId: AgentId): String = "${agentPrefix(agentId)}:events:turn"
    fun headChannel(agentId: AgentId): String = "${agentPrefix(agentId)}:events:head"
    fun headKey(agentId: AgentId): String = "${agentPrefix(agentId)}:head"
    val errorChannel: String = "$prefix:events:error"
    val activeTurnsChannel: String = "$prefix:events:active_turns"
    val watchdogKey: String = "$prefix:watchdog:active_turns"
    val watchdogStatesKey: String = "$prefix:watchdog:turn_states"
    val watchdogClaimsKey: String = "$prefix:watchdog:claims"
}

// Lua reads these top-level Int64 fields without rounding through cjson's double representation.
private fun JsonObject.mapInt64Field(field: String, convert: (String) -> JsonPrimitive): JsonObject =
    get(field)?.let { JsonObject(this + (field to convert(it.jsonPrimitive.content))) } ?: this

internal fun encodeTurn(state: TurnState.Active): String =
    TurnControlJson.encodeToJsonElement(TurnState.serializer(), state).jsonObject
        .mapInt64Field("turnClock", ::JsonPrimitive)
        .mapInt64Field("promptSeq", ::JsonPrimitive)
        .toString()

internal fun decodeTurn(raw: String, agentId: AgentId, key: String): TurnState.Active =
    decodeStoredRecord("turn lease", agentId, key) {
        val state = TurnControlJson.decodeFromJsonElement(
            TurnState.serializer(),
            TurnControlJson.parseToJsonElement(raw).jsonObject
                .mapInt64Field("turnClock") { JsonPrimitive(it.toLong()) }
                .mapInt64Field("promptSeq") { JsonPrimitive(it.toLong()) },
        )
        state as? TurnState.Active ?: throw SerializationException("Expected an active turn lease.")
    }

internal fun encodeControl(control: TurnControl): String =
    TurnControlJson.encodeToJsonElement(TurnControl.serializer(), control).jsonObject
        .mapInt64Field("targetEpoch", ::JsonPrimitive)
        .mapInt64Field("await_id", ::JsonPrimitive)
        .mapInt64Field("turn_clock", ::JsonPrimitive)
        .mapInt64Field("prompt_seq", ::JsonPrimitive)
        .let { JsonObject(it + ("delivery_id" to JsonPrimitive(UUID.randomUUID().toString()))) }
        .toString()

internal fun encodeScope(p: AcpPromptScope): String = buildJsonObject {
    put("leaseId", p.leaseId.value)
    put("turnClock", p.turnClock.value.toString())
    put("promptSeq", p.promptSeq.toString())
    put("invocationId", p.invocationId)
    put("attachmentGeneration", p.attachmentGeneration.toString())
    put("epoch", p.epoch.value.toString())
}.toString()

private fun JsonObject.text(field: String): String = getValue(field).jsonPrimitive.also { require(it.isString) }.content
private fun JsonObject.decimal(field: String): Long = text(field).let { raw ->
    raw.toLong().also { require(it.toString() == raw) }
}

internal fun decodeScope(p: JsonObject): AcpPromptScope = AcpPromptScope(
    TurnLeaseId(p.text("leaseId")), TurnClock(p.decimal("turnClock")), p.decimal("promptSeq"),
    p.text("invocationId"), p.decimal("attachmentGeneration"), RevertClock(p.decimal("epoch")),
)

internal fun decodeControl(raw: String, agentId: AgentId, key: String): TurnControl =
    decodeValidEntry(raw, 0, agentId, key).control

internal fun decodeValidEntry(raw: String, index: Int, agentId: AgentId, key: String): QueuedControlEntry.Valid =
    decodeStoredRecord("turn control", agentId, key) {
        val outer = TurnControlJson.parseToJsonElement(raw).jsonObject
        val scope = if (outer["type"] == JsonPrimitive("sealed_winner")) decodeScope(outer.getValue("p").jsonObject) else null
        val inner = if (scope == null) outer else TurnControlJson.parseToJsonElement(outer.text("raw")).jsonObject
        if (inner["type"] == JsonPrimitive("acp_await_event")) {
            require(inner.decimal("await_id") > 0)
            inner.decimal("turn_clock")
            inner.decimal("prompt_seq")
            inner.decimal("targetEpoch")
        }
        val control = TurnControlJson.decodeFromJsonElement(
            TurnControl.serializer(),
            inner.mapInt64Field("targetEpoch") { JsonPrimitive(it.toLong()) }
                .mapInt64Field("turn_clock") { JsonPrimitive(it.toLong()) }
                .mapInt64Field("prompt_seq") { JsonPrimitive(it.toLong()) }
                .mapInt64Field("await_id") { JsonPrimitive(it.toLong()) },
        ).also(::requireValidControl)
        if (scope != null) {
            require(control is TurnControl.AcpAwaitEvent && control.leaseId == scope.leaseId &&
                control.turnClock == scope.turnClock && control.promptSeq == scope.promptSeq && control.targetEpoch == scope.epoch)
        }
        QueuedControlEntry.Valid(raw, index, control, scope, inner["delivery_id"]?.let { inner.text("delivery_id") })
    }

internal fun decodeQueuedControlEntry(
    raw: String,
    index: Int,
    agentId: AgentId,
    key: String,
): QueuedControlEntry = try {
    decodeValidEntry(raw, index, agentId, key)
} catch (cause: RuntimeException) {
    val parsedObj = runCatching { TurnControlJson.parseToJsonElement(raw).jsonObject }.getOrNull()
    val commandId = runCatching { parsedObj?.get("commandId")?.jsonPrimitive?.content }
        .getOrNull()?.takeIf { it.isNotBlank() }
    val awaitId = runCatching {
        parsedObj?.get("await_id")?.jsonPrimitive?.content?.toLongOrNull()?.takeIf { it > 0L }?.let(::AwaitId)
    }.getOrNull() ?: extractAwaitIdFromCommandId(commandId)
    QueuedControlEntry.Corrupted(
        rawToken = raw,
        index = index,
        errorMessage = cause.message ?: cause::class.simpleName.orEmpty(),
        commandId = commandId,
        awaitId = awaitId,
    )
}

private fun extractAwaitIdFromCommandId(commandId: String?): AwaitId? {
    if (commandId == null) return null
    val rawId = when {
        commandId.startsWith("wait:") -> commandId.removePrefix("wait:")
        commandId.startsWith("wait-retry:") -> commandId.removePrefix("wait-retry:").substringBefore(':')
        else -> return null
    }
    return rawId.toLongOrNull()?.takeIf { it > 0L }?.let(::AwaitId)
}

private inline fun <T> decodeStoredRecord(kind: String, agentId: AgentId, key: String, decode: () -> T): T =
    try {
        decode()
    } catch (cause: RuntimeException) {
        throw IllegalStateException("Cannot decode Redis $kind for agentId=${agentId.value} at key '$key'.", cause)
    }

private fun requireValidControl(control: TurnControl) {
    require(control.commandId.isNotBlank()) { "TurnControl.commandId must not be blank." }
    require(control !is TurnControl.Steer || control.events.isNotEmpty()) { "Steer must contain events." }
}

internal fun controlFingerprint(control: TurnControl): String {
    requireValidControl(control)
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(control.canonicalIdentity().encodeToByteArray()))
}

internal fun decodeHead(raw: String): TimelineHead =
    TimelineHead(RevertClock(raw.substringBefore(':').toLong()), raw.substringAfter(':').toInt())
