package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ArchivedLog
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.kotlincrypto.hash.sha2.SHA256

private const val SupportedSwitchDecisionVersion: Int = 1

private val AllowedSwitchDecisionKeys: Set<String> = setOf(
    "agentId",
    "revertClock",
    "commandId",
    "identity",
    "settingsIndex",
    "status",
    "rejectionCode",
    "blocked",
    "v",
)

internal fun TurnControl.canonicalIdentityDigest(): String =
    SHA256().digest(canonicalIdentity().encodeToByteArray()).toHexString()

public actual fun TurnControl.ReconfigureExecution.switchIdentity(): String =
    canonicalIdentityDigest()

public actual fun SwitchDecision.asEvidence(): ArchivedLog.SwitchEvidence =
    ArchivedLog.SwitchEvidence(
        TurnControlJson.encodeToJsonElement(SwitchDecision.serializer(), this).jsonObject,
    )

public actual fun ArchivedLog.SwitchEvidence.switchDecisionOrNull(): SwitchDecision? {
    if (!AllowedSwitchDecisionKeys.containsAll(evidence.keys)) return null
    val version = evidence.strictPositiveInt("v") ?: return null
    if (version != SupportedSwitchDecisionVersion) return null
    val agentId = evidence.strictPositiveInt("agentId") ?: return null
    val revertClock = evidence.strictNonNegativeLong("revertClock") ?: return null
    val commandId = evidence.strictValidString("commandId") ?: return null
    val identity = evidence.strictSwitchIdentity("identity") ?: return null
    val settingsIndex = evidence.strictNonNegativeLong("settingsIndex") ?: return null
    val statusName = evidence.strictString("status") ?: return null
    val status = when (statusName) {
        SwitchDecisionStatus.Applied.name -> SwitchDecisionStatus.Applied
        SwitchDecisionStatus.Unchanged.name -> SwitchDecisionStatus.Unchanged
        SwitchDecisionStatus.Rejected.name -> SwitchDecisionStatus.Rejected
        else -> return null
    }
    val blocked = evidence.strictBoolean("blocked") ?: return null
    val rejectionCode = when (val raw = evidence["rejectionCode"]) {
        null, JsonNull -> null
        is JsonPrimitive -> if (raw.isString) raw.content else return null
        else -> return null
    }
    val validState = when (status) {
        SwitchDecisionStatus.Applied -> settingsIndex > 0L && rejectionCode == null
        SwitchDecisionStatus.Unchanged -> settingsIndex > 0L && rejectionCode == null && !blocked
        SwitchDecisionStatus.Rejected ->
            !rejectionCode.isNullOrBlank() && '\u0000' !in rejectionCode && !blocked
    }
    if (!validState) return null
    return SwitchDecision(
        agentId = AgentId(agentId),
        revertClock = RevertClock(revertClock),
        commandId = commandId,
        identity = identity,
        settingsIndex = settingsIndex,
        status = status,
        rejectionCode = rejectionCode,
        blocked = blocked,
        v = version,
    )
}

public actual fun SwitchDecision.matches(
    agentId: AgentId,
    clock: RevertClock,
    command: TurnControl.ReconfigureExecution,
): Boolean =
    this.agentId == agentId &&
        this.revertClock == clock &&
        this.commandId == command.commandId &&
        this.identity == command.switchIdentity()

private fun JsonObject.strictNonNegativeLong(key: String): Long? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    val raw = primitive.content
    if (raw != "0" && (raw.isEmpty() || raw[0] !in '1'..'9' || !raw.all { it in '0'..'9' })) return null
    return raw.toLongOrNull()
}

private fun JsonObject.strictPositiveInt(key: String): Int? =
    strictNonNegativeLong(key)?.takeIf { it in 1L..Int.MAX_VALUE.toLong() }?.toInt()

private fun JsonObject.strictBoolean(key: String): Boolean? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return when (primitive.content) {
        "true" -> true
        "false" -> false
        else -> null
    }
}

private fun JsonObject.strictString(key: String): String? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
}

private fun JsonObject.strictValidString(key: String): String? =
    strictString(key)?.takeIf { it.isNotBlank() && '\u0000' !in it }

private fun JsonObject.strictSwitchIdentity(key: String): String? =
    strictString(key)?.takeIf(::isSwitchIdentityDigest)
