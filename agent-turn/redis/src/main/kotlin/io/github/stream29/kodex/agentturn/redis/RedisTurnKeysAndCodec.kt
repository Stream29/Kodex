package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlEnvelope
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnHasPendingControlsException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnLeaseState
import io.github.stream29.kodex.agentturn.contract.TurnReleaseResult

internal class RedisTurnKeys(
    rawKeyPrefix: String,
    public val wakeupStreamKey: String = "${rawKeyPrefix.trimEnd(':')}:wakeups",
) {
    val prefix: String = rawKeyPrefix.trimEnd(':')

    private fun agentPrefix(agentId: AgentId): String = "$prefix:{${agentId.value}}"

    fun turnKey(agentId: AgentId): String = "${agentPrefix(agentId)}:turn"
    fun controlsKey(agentId: AgentId): String = "${agentPrefix(agentId)}:controls"
    fun wakeupQueuedKey(agentId: AgentId): String = "${agentPrefix(agentId)}:wakeup_queued"
    fun stoppedInputsKey(agentId: AgentId): String = "${agentPrefix(agentId)}:stopped_inputs"
    fun scheduleReceiptsKey(agentId: AgentId): String = "${agentPrefix(agentId)}:schedule_receipts"
    fun controlsPubSubChannel(agentId: AgentId): String = "${agentPrefix(agentId)}:controls_events"
    fun turnPubSubChannel(agentId: AgentId): String = "${agentPrefix(agentId)}:turn_events"
    fun activeLeasesPubSubChannel(): String = "$prefix:active_leases_events"
    fun watchdogZSetKey(): String = "$prefix:watchdog:active_turns"
    fun watchdogClaimsKey(): String = "$prefix:watchdog:claims"
    fun watchdogMember(agentId: AgentId): String = agentId.value.toString()
}

internal fun encodeTurnLeaseState(state: TurnLeaseState?): String =
    if (state == null) "" else TurnControlJson.encodeToString(TurnLeaseState.serializer(), state)

internal fun decodeTurnLeaseState(raw: String?): TurnLeaseState? {
    if (raw.isNullOrBlank()) return null
    return runCatching {
        TurnControlJson.decodeFromString(TurnLeaseState.serializer(), raw)
    }.getOrNull()?.takeIf { it.turnId.isNotBlank() }
}

/**
 * Decodes a Redis `:turn` hash into [TurnLeaseState], tolerating legacy 9-branch hashes
 * (`state_kind` without `cancelling`) without crashing or dropping queued controls.
 */
internal fun decodeTurnHash(
    turnId: String?,
    cancellingRaw: String?,
    legacyStateKind: String?,
): TurnLeaseState? {
    val id = turnId?.takeIf { it.isNotBlank() } ?: return null
    val cancelling = when {
        cancellingRaw == "1" || cancellingRaw.equals("true", ignoreCase = true) -> true
        cancellingRaw == "0" || cancellingRaw.equals("false", ignoreCase = true) -> false
        legacyStateKind != null && legacyStateKind.endsWith(".Cancelling") -> true
        else -> false
    }
    return TurnLeaseState(turnId = id, cancelling = cancelling)
}

internal fun encodeControl(control: TurnControl): String =
    TurnControlJson.encodeToString(TurnControl.serializer(), control)

internal fun decodeEnvelopeOrNull(raw: String): TurnControlEnvelope? =
    runCatching {
        TurnControlEnvelope(raw = raw, control = TurnControlJson.decodeFromString(TurnControl.serializer(), raw))
    }.getOrNull()

internal fun decodeStartTurnResult(result: String?, agentId: AgentId, turnId: String, deadlineMs: Long): TurnLease =
    when (result) {
        "OK" -> TurnLease(turnId = turnId, deadlineEpochMs = deadlineMs)
        "ALREADY_ACTIVE" -> throw TurnAlreadyActiveException("Active turn already exists for agent ${agentId.value}")
        else -> throw IllegalStateException("Unexpected startTurn result: $result")
    }

internal fun decodeFinishTurnResult(result: String?, agentId: AgentId, turnId: String): TurnReleaseResult =
    when (result) {
        "OK" -> TurnReleaseResult.Released
        "WOKEN" -> TurnReleaseResult.ReleasedAndWoken
        "PENDING_WORK" -> TurnReleaseResult.PendingWork
        "CANCELLING" -> throw TurnCancellingException("Turn $turnId is cancelling for agent ${agentId.value}")
        "HAS_CONTROLS" -> throw TurnHasPendingControlsException(
            "Pending control commands remain for agent ${agentId.value}",
        )
        else -> throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
    }
