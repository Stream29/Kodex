package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnWorkBoundary
import io.github.stream29.kodex.agentturn.contract.canonicalIdentity
import io.github.stream29.kodex.identity.UserContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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
    fun coldTicketsKey(agentId: AgentId): String = "${agentPrefix(agentId)}:cold_tickets"
    fun admissionKey(
        agentId: AgentId,
        deduplicationScope: ControlDeduplicationScope,
        commandId: String,
    ): String = "${agentPrefix(agentId)}:admission:${deduplicationScope.wireName}:$commandId"
    fun wakeupQueuedKey(agentId: AgentId): String = "${agentPrefix(agentId)}:wakeup_queued"
    fun controlsChannel(agentId: AgentId): String = "${agentPrefix(agentId)}:events:controls"
    fun turnChannel(agentId: AgentId): String = "${agentPrefix(agentId)}:events:turn"
    fun headChannel(agentId: AgentId): String = "${agentPrefix(agentId)}:events:head"
    fun headKey(agentId: AgentId): String = "${agentPrefix(agentId)}:head"
    fun sealedStreamKey(agentId: AgentId): String = "${agentPrefix(agentId)}:sealed_stream"
    fun leaseStartKey(agentId: AgentId): String = "${agentPrefix(agentId)}:lease_start"
    // Tenant and user IDs can both contain separators. Role changes must not move the subscription.
    fun errorChannel(user: UserContext): String {
        val tenant = user.tenantId.value
        return "$prefix:events:error:${tenant.length}:$tenant:${user.userId.value}"
    }
    val leaseStartSeqKey: String = "$prefix:lease_start_seq"
    val activeTurnsChannel: String = "$prefix:events:active_turns"
    val watchdogKey: String = "$prefix:watchdog:active_turns"
    val watchdogStatesKey: String = "$prefix:watchdog:turn_states"
    val watchdogClaimsKey: String = "$prefix:watchdog:claims"

    fun managedRetentionScanPattern(): String = "${escapeRedisGlob(prefix)}:{*}:*"

    /**
     * Strictly parses a scanned Redis key as `{canonicalNonNegativeInt}:head|controls_ver|controls`
     * and validates exact UTF-8 byte round-trip equality against the key built by this instance.
     */
    fun parseManagedRetentionCandidate(rawKey: String): AgentId? {
        val openMarker = "$prefix:{"
        if (!rawKey.startsWith(openMarker)) return null
        val closeIndex = rawKey.indexOf('}', startIndex = openMarker.length)
        if (closeIndex <= openMarker.length) return null
        val idText = rawKey.substring(openMarker.length, closeIndex)
        if (!isCanonicalNonNegativeInt(idText)) return null
        val parsedId = idText.toIntOrNull() ?: return null
        val agentId = AgentId(parsedId)
        val suffix = rawKey.substring(closeIndex + 1)
        val expectedKey = when (suffix) {
            ":head" -> headKey(agentId)
            ":controls_ver" -> controlsVersionKey(agentId)
            ":controls" -> controlsKey(agentId)
            else -> return null
        }
        return if (expectedKey.encodeToByteArray().contentEquals(rawKey.encodeToByteArray())) {
            agentId
        } else {
            null
        }
    }
}

internal fun escapeRedisGlob(literal: String): String = buildString(literal.length) {
    for (ch in literal) {
        when (ch) {
            '\\', '*', '?', '[', ']' -> {
                append('\\')
                append(ch)
            }
            else -> append(ch)
        }
    }
}

private fun isCanonicalNonNegativeInt(text: String): Boolean {
    if (text == "0") return true
    if (text.isEmpty() || text[0] !in '1'..'9') return false
    return text.all { it in '0'..'9' }
}

// Lua reads these top-level Int64 fields without rounding through cjson's double representation.
private fun JsonObject.mapInt64Field(field: String, convert: (String) -> JsonPrimitive): JsonObject =
    get(field)?.let { JsonObject(this + (field to convert(it.jsonPrimitive.content))) } ?: this

private const val WORK_BOUNDARY_FIELD = "workBoundary"

private fun JsonObject.decimalLong(field: String): Long {
    val primitive = getValue(field).jsonPrimitive
    if (!primitive.isString) {
        throw SerializationException("Expected decimal string for '$WORK_BOUNDARY_FIELD.$field'.")
    }
    return primitive.content.toLong()
}

internal fun encodeTurn(state: TurnState.Active): String {
    val base = TurnControlJson.encodeToJsonElement(TurnState.serializer(), state).jsonObject
        .mapInt64Field("turnClock", ::JsonPrimitive)
    val boundary = state.workBoundary ?: return base.toString()
    val encodedBoundary = buildJsonObject {
        put("revertClock", boundary.revertClock.value.toString())
        put("mainTrackIndex", boundary.mainTrackIndex.toString())
        boundary.revertedHeadIndex?.let { put("revertedHeadIndex", it.toString()) }
    }
    return JsonObject(base + (WORK_BOUNDARY_FIELD to encodedBoundary)).toString()
}

internal fun decodeTurn(raw: String, agentId: AgentId, key: String): TurnState.Active =
    decodeStoredRecord("turn lease", agentId, key) {
        val obj = TurnControlJson.parseToJsonElement(raw).jsonObject
        val state = TurnControlJson.decodeFromJsonElement(
            TurnState.serializer(),
            obj.mapInt64Field("turnClock") { JsonPrimitive(it.toLong()) },
        ) as? TurnState.Active ?: throw SerializationException("Expected an active turn lease.")
        val boundary = obj[WORK_BOUNDARY_FIELD]?.let { element ->
            val fields = element.jsonObject
            TurnWorkBoundary(
                revertClock = RevertClock(fields.decimalLong("revertClock")),
                mainTrackIndex = fields.decimalLong("mainTrackIndex"),
                revertedHeadIndex = fields["revertedHeadIndex"]?.let { fields.decimalLong("revertedHeadIndex") },
            )
        }
        if (boundary == null) state else state.copy(workBoundary = boundary)
    }

internal fun encodeControl(control: TurnControl): String =
    TurnControlJson.encodeToJsonElement(TurnControl.serializer(), control).jsonObject
        .mapInt64Field("targetRevertClock", ::JsonPrimitive)
        .let { JsonObject(it + ("delivery_id" to JsonPrimitive(UUID.randomUUID().toString()))) }
        .toString()

private fun JsonObject.text(field: String): String = getValue(field).jsonPrimitive.also { require(it.isString) }.content
internal fun decodeControl(raw: String, agentId: AgentId, key: String): TurnControl =
    decodeValidEntry(raw, 0, agentId, key).control

internal fun decodeValidEntry(raw: String, index: Int, agentId: AgentId, key: String): QueuedControlEntry.Valid =
    decodeStoredRecord("turn control", agentId, key) {
        val inner = TurnControlJson.parseToJsonElement(raw).jsonObject
        val control = TurnControlJson.decodeFromJsonElement(
            TurnControl.serializer(),
            inner.mapInt64Field("targetRevertClock") { JsonPrimitive(it.toLong()) },
        ).also(::requireValidControl)
        QueuedControlEntry.Valid(raw, index, control, inner["delivery_id"]?.let { inner.text("delivery_id") })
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
    QueuedControlEntry.Corrupted(
        rawToken = raw,
        index = index,
        errorMessage = cause.message ?: cause::class.simpleName.orEmpty(),
        commandId = commandId,
    )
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
    TimelineHead(RevertClock(raw.substringBefore(':').toLong()), raw.substringAfter(':').toLong())
