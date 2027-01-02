package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionCorruption
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionState
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.agentturn.contract.LiveTurnVersion
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStoreException
import io.github.stream29.kodex.agentturn.contract.TurnWorkBoundary
import io.github.stream29.kodex.agentturn.contract.WatchdogTurnPhaseSeqKeySuffix
import io.github.stream29.kodex.agentturn.contract.canonicalIdentity
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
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
    val wakeupStreamKey: String = RedisTurnWakeups.streamKeyFor(rawKeyPrefix),
    rawAdmissionKeyPrefix: String = DefaultTurnAdmissionKeyPrefix,
) {
    val prefix: String = rawKeyPrefix.trimEnd(':')
    val admissionPrefix: String = rawAdmissionKeyPrefix.trimEnd(':')

    init {
        require(prefix == DefaultTurnExecutionKeyPrefix) {
            "v0.24.0 Redis turn execution keyPrefix is fixed to '$DefaultTurnExecutionKeyPrefix' " +
                "(refusing legacy or custom prefix '$prefix')."
        }
        require(wakeupStreamKey == RedisTurnWakeups.DEFAULT_STREAM_KEY) {
            "v0.24.0 Redis wakeupStreamKey is fixed to '${RedisTurnWakeups.DEFAULT_STREAM_KEY}' " +
                "(refusing '$wakeupStreamKey')."
        }
        require(admissionPrefix.isNotBlank()) { "Redis admissionKeyPrefix must not be blank." }
        require(
            admissionPrefix != prefix &&
                !admissionPrefix.startsWith("$prefix:") &&
                !prefix.startsWith("$admissionPrefix:"),
        ) {
            "Redis turn execution prefix ('$prefix') and admissionKeyPrefix ('$admissionPrefix') must not overlap."
        }
    }

    private fun agentPrefix(agentId: AgentId): String = "$prefix:{${agentId.value}}"
    private fun admissionAgentPrefix(agentId: AgentId): String = "$admissionPrefix:{${agentId.value}}"

    fun turnKey(agentId: AgentId): String = "${agentPrefix(agentId)}:turn"
    fun controlsKey(agentId: AgentId): String = "${agentPrefix(agentId)}:controls"
    fun controlsVersionKey(agentId: AgentId): String = "${agentPrefix(agentId)}:controls_ver"
    fun coldTicketsKey(agentId: AgentId): String = "${agentPrefix(agentId)}:cold_tickets"
    fun admissionKey(
        agentId: AgentId,
        deduplicationScope: ControlDeduplicationScope,
        commandId: String,
    ): String = "${admissionAgentPrefix(agentId)}:admission:${deduplicationScope.wireName}:$commandId"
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
    val watchdogPhaseSeqKey: String = "$prefix:$WatchdogTurnPhaseSeqKeySuffix"

    fun managedRetentionScanPattern(): String = "${escapeRedisGlob(prefix)}:{*}:*"

    /**
     * Strictly parses a scanned Redis key as `{canonicalNonNegativeInt}:head|controls_ver|controls`
     * and validates exact UTF-8 byte round-trip equality against the key built by this instance.
     */
    fun parseManagedRetentionCandidate(rawKey: String): AgentId? {
        if (rawKey == admissionPrefix || rawKey.startsWith("$admissionPrefix:")) return null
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

    /**
     * Strictly parses a key reported by `LUA_CLAIM_EXPIRED_WATCHDOG` type prevalidation as
     * `{canonicalNonNegativeInt}:turn|sealed_stream` with exact UTF-8 byte round-trip equality.
     */
    fun parseTurnOrSealedAgentId(rawKey: String): AgentId? {
        if (rawKey == admissionPrefix || rawKey.startsWith("$admissionPrefix:")) return null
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
            ":turn" -> turnKey(agentId)
            ":sealed_stream" -> sealedStreamKey(agentId)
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

private fun isCanonicalPositiveInt64(text: String): Boolean {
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

internal fun encodeLiveTurnVersionArg(version: LiveTurnVersion?): String =
    version?.let { "${it.turnClock.value}:${it.phaseSeq}" }.orEmpty()

internal fun parseKeyTypeErrorKey(message: String): String? {
    val prefix = "$TURN_KEY_TYPE_ERROR key "
    val start = message.indexOf(prefix)
    if (start < 0) return null
    val keyStart = start + prefix.length
    val keyEnd = message.indexOf(": expected ", startIndex = keyStart)
    if (keyEnd <= keyStart) return null
    return message.substring(keyStart, keyEnd)
}

internal fun parseCompanionCorruptionFromError(message: String): LiveTurnCompanionCorruption? {
    val prefix = "$COMPANION_CORRUPT_ERROR:"
    val start = message.indexOf(prefix)
    if (start < 0) return null
    val reasonStart = start + prefix.length
    val reasonToken = message.substring(reasonStart).takeWhile {
        it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_'
    }
    return when (reasonToken) {
        "MalformedEncoding" -> LiveTurnCompanionCorruption.MalformedEncoding
        "MissingForBoundTurn" -> LiveTurnCompanionCorruption.MissingForBoundTurn
        "UnexpectedCompanionEntry" -> LiveTurnCompanionCorruption.UnexpectedCompanionEntry
        "TurnClockMismatch" -> LiveTurnCompanionCorruption.TurnClockMismatch
        "VersionRegression" -> LiveTurnCompanionCorruption.VersionRegression
        "KeyTypeMismatch" -> LiveTurnCompanionCorruption.KeyTypeMismatch
        else -> null
    }
}

internal fun parseExhaustedCompanionFromError(message: String): LiveTurnCompanionState.Issued? {
    val errorStart = message.indexOf(COMPANION_SEQ_EXHAUSTED_ERROR)
    if (errorStart < 0) return null
    val clockMarker = "turnClock="
    val clockStart = message.indexOf(clockMarker, startIndex = errorStart + COMPANION_SEQ_EXHAUSTED_ERROR.length)
    if (clockStart < 0) return null
    val digits = message.substring(clockStart + clockMarker.length).takeWhile { it in '0'..'9' }
    if (!isCanonicalPositiveInt64(digits)) return null
    val turnClock = digits.toLongOrNull() ?: return null
    return LiveTurnCompanionState.Issued(
        turnClock = TurnClock(turnClock),
        phaseSeq = LiveTurnState.MAX_ACTIVE_SEQ,
    )
}

private const val REDIS_SERVER_RUN_ID_LENGTH: Int = 40

internal fun isValidRedisServerRunId(value: String): Boolean {
    if (value.length != REDIS_SERVER_RUN_ID_LENGTH) return false
    for (index in 0 until value.length) {
        val ch = value[index]
        if (ch !in '0'..'9' && ch !in 'a'..'f') return false
    }
    return true
}

/**
 * Strictly extracts the unique canonical `run_id` from a Redis `INFO server` reply (§3.5).
 * Never echoes raw `INFO` content in exceptions, never fabricates a run ID on missing/corrupted
 * output, and rejects duplicate or non-Server-section `run_id` entries.
 */
internal fun parseRedisServerRunIdFromInfo(rawInfo: String?): RedisServerRunId {
    if (rawInfo.isNullOrEmpty()) {
        throw TurnStoreException("Redis INFO server returned an empty response.")
    }
    if ('\u0000' in rawInfo) {
        throw TurnStoreException("Redis INFO server response contained invalid control characters.")
    }
    var sawServerSection = false
    var inServerSection = false
    var matchedRunId: String? = null
    for (rawLine in rawInfo.split('\n')) {
        val line = if (rawLine.endsWith('\r')) rawLine.dropLast(1) else rawLine
        if ('\r' in line) {
            throw TurnStoreException("Redis INFO server response contained malformed line endings.")
        }
        if (line.isEmpty()) continue
        if (line.startsWith('#')) {
            if (line == "# Server") {
                if (sawServerSection) {
                    throw TurnStoreException("Redis INFO server response contained duplicate Server sections.")
                }
                sawServerSection = true
                inServerSection = true
            } else {
                throw TurnStoreException("Redis INFO server response contained an unexpected section header.")
            }
            continue
        }
        if (!inServerSection) {
            throw TurnStoreException("Redis INFO server response contained field data outside Server section.")
        }
        val colonIndex = line.indexOf(':')
        if (colonIndex <= 0) {
            throw TurnStoreException("Redis INFO server response contained a malformed field line.")
        }
        val key = line.substring(0, colonIndex)
        if (key == "run_id" || key.trim().equals("run_id", ignoreCase = true)) {
            if (key != "run_id") {
                throw TurnStoreException("Redis INFO server response contained a malformed run_id field.")
            }
            if (matchedRunId != null) {
                throw TurnStoreException("Redis INFO server response contained duplicate run_id fields.")
            }
            val candidate = line.substring(colonIndex + 1)
            if (!isValidRedisServerRunId(candidate)) {
                throw TurnStoreException("Redis INFO server response contained an invalid run_id format.")
            }
            matchedRunId = candidate
        }
    }
    if (!sawServerSection) {
        throw TurnStoreException("Redis INFO server response did not contain a Server section.")
    }
    val runId = matchedRunId
        ?: throw TurnStoreException("Redis INFO server response omitted run_id.")
    return RedisServerRunId(runId)
}
