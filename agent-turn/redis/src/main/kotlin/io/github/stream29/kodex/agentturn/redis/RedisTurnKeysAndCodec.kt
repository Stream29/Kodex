package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlEnvelope
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnControlReply
import io.github.stream29.kodex.agentturn.contract.TurnHasPendingControlsException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnNotLatestException
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStateMismatchException
import io.github.stream29.kodex.agentturn.contract.TurnSteeredException
import io.github.stream29.kodex.agentturn.contract.TurnStreamingType
import kotlinx.serialization.Serializable

internal class RedisTurnKeys(rawKeyPrefix: String) {
    val prefix: String = rawKeyPrefix.trimEnd(':')

    private fun agentPrefix(agentId: AgentId): String = "$prefix:{${agentId.value}}"

    fun turnKey(agentId: AgentId): String = "${agentPrefix(agentId)}:turn"
    fun controlsKey(agentId: AgentId): String = "${agentPrefix(agentId)}:controls"
    fun controlsPubSubChannel(agentId: AgentId): String = "${agentPrefix(agentId)}:controls_events"
    fun turnPubSubChannel(agentId: AgentId): String = "${agentPrefix(agentId)}:turn_events"
    fun streamKeyForFlow(agentId: AgentId, flowId: String): String = "${agentPrefix(agentId)}:stream:$flowId"
    fun watchdogZSetKey(): String = "$prefix:watchdog:active_turns"
    fun watchdogMember(agentId: AgentId): String = agentId.value.toString()
    fun cmdReplyChannel(commandId: String): String = "$prefix:cmd_reply:$commandId"
    fun cmdReplyKey(commandId: String): String = "$prefix:cmd_reply_val:$commandId"
}

@Serializable
private data class RedisTurnStateWire(
    val kind: String,
    val epoch: Long = 0L,
    val latestIndex: Int = -1,
    val streamingType: String? = null,
    val flowId: String? = null,
)

private fun TurnState.toWire(): RedisTurnStateWire = when (this) {
    TurnState.NotActive -> RedisTurnStateWire(kind = TurnState.KIND_NOT_ACTIVE)
    is TurnState.RequestLlm.Streaming -> RedisTurnStateWire(
        kind = TurnState.KIND_REQUEST_LLM_STREAMING,
        epoch = epoch,
        latestIndex = latestIndex,
        streamingType = streamingType?.name,
        flowId = flowId?.takeIf { it.isNotEmpty() },
    )
    is TurnState.RequestLlm.Steered -> RedisTurnStateWire(TurnState.KIND_REQUEST_LLM_STEERED, epoch, latestIndex)
    is TurnState.RequestLlm.Cancelling -> RedisTurnStateWire(TurnState.KIND_REQUEST_LLM_CANCELLING, epoch, latestIndex)
    is TurnState.ExecuteTool.Dispatched -> RedisTurnStateWire(TurnState.KIND_EXECUTE_TOOL_DISPATCHED, epoch, latestIndex)
    is TurnState.ExecuteTool.Executing -> RedisTurnStateWire(TurnState.KIND_EXECUTE_TOOL_EXECUTING, epoch, latestIndex)
    is TurnState.ExecuteTool.Cancelling -> RedisTurnStateWire(TurnState.KIND_EXECUTE_TOOL_CANCELLING, epoch, latestIndex)
    is TurnState.Compacting.Running -> RedisTurnStateWire(TurnState.KIND_COMPACTING_RUNNING, epoch, latestIndex)
    is TurnState.Compacting.Cancelling -> RedisTurnStateWire(TurnState.KIND_COMPACTING_CANCELLING, epoch, latestIndex)
}

private fun RedisTurnStateWire.toTurnState(): TurnState = when (kind) {
    TurnState.KIND_NOT_ACTIVE -> TurnState.NotActive
    TurnState.KIND_REQUEST_LLM_STREAMING -> TurnState.RequestLlm.Streaming(
        epoch = epoch,
        latestIndex = latestIndex,
        streamingType = streamingType?.takeIf { it.isNotEmpty() }?.let { TurnStreamingType.valueOf(it) },
        flowId = flowId?.takeIf { it.isNotEmpty() },
    )
    TurnState.KIND_REQUEST_LLM_STEERED -> TurnState.RequestLlm.Steered(epoch = epoch, latestIndex = latestIndex)
    TurnState.KIND_REQUEST_LLM_CANCELLING -> TurnState.RequestLlm.Cancelling(epoch = epoch, latestIndex = latestIndex)
    TurnState.KIND_EXECUTE_TOOL_DISPATCHED -> TurnState.ExecuteTool.Dispatched(epoch = epoch, latestIndex = latestIndex)
    TurnState.KIND_EXECUTE_TOOL_EXECUTING -> TurnState.ExecuteTool.Executing(epoch = epoch, latestIndex = latestIndex)
    TurnState.KIND_EXECUTE_TOOL_CANCELLING -> TurnState.ExecuteTool.Cancelling(epoch = epoch, latestIndex = latestIndex)
    TurnState.KIND_COMPACTING_RUNNING -> TurnState.Compacting.Running(epoch = epoch, latestIndex = latestIndex)
    TurnState.KIND_COMPACTING_CANCELLING -> TurnState.Compacting.Cancelling(epoch = epoch, latestIndex = latestIndex)
    else -> throw IllegalStateException("Unknown TurnState kind in Redis: $kind")
}

internal fun encodeTurnState(state: TurnState): String =
    TurnControlJson.encodeToString(RedisTurnStateWire.serializer(), state.toWire())

internal fun decodeTurnState(raw: String?): TurnState {
    if (raw.isNullOrBlank()) return TurnState.NotActive
    return TurnControlJson.decodeFromString(RedisTurnStateWire.serializer(), raw).toTurnState()
}

internal fun encodeControl(control: TurnControl): String =
    TurnControlJson.encodeToString(TurnControl.serializer(), control)

internal fun decodeEnvelope(raw: String): TurnControlEnvelope =
    TurnControlEnvelope(raw = raw, control = TurnControlJson.decodeFromString(TurnControl.serializer(), raw))

internal fun encodeReply(reply: TurnControlReply): String =
    TurnControlJson.encodeToString(TurnControlReply.serializer(), reply)

internal fun decodeReply(raw: String): TurnControlReply =
    TurnControlJson.decodeFromString(TurnControlReply.serializer(), raw)

internal val NOT_ACTIVE_JSON: String = encodeTurnState(TurnState.NotActive)

internal fun decodeStartTurnResult(result: String?, agentId: AgentId, turnId: String, deadlineMs: Long): TurnLease =
    when (result) {
        "OK" -> TurnLease(turnId = turnId, deadlineEpochMs = deadlineMs)
        "ALREADY_ACTIVE" -> throw TurnAlreadyActiveException("Active turn already exists for agent ${agentId.value}")
        else -> throw IllegalStateException("Unexpected startTurn result: $result")
    }

internal fun decodeTransitionResult(result: String?, agentId: AgentId, turnId: String, mismatchMessage: String) {
    when (result) {
        "OK" -> Unit
        "CANCELLING" -> throw TurnCancellingException("Turn $turnId is cancelling")
        "STEERED" -> throw TurnSteeredException("Turn $turnId was steered")
        "STATE_MISMATCH" -> throw TurnStateMismatchException(mismatchMessage)
        else -> throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
    }
}

internal fun decodeAppendStreamResult(result: String?, agentId: AgentId, turnId: String, flowId: String) {
    when (result) {
        "OK" -> Unit
        "CANCELLING" -> throw TurnCancellingException("Turn $turnId is cancelling")
        "STEERED" -> throw TurnSteeredException("Turn $turnId was steered")
        "NOT_LATEST" -> throw TurnNotLatestException("Streaming flow $flowId is not latest")
        else -> throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
    }
}

internal fun decodeFinishTurnResult(result: String?, agentId: AgentId, turnId: String) {
    when (result) {
        "OK" -> Unit
        "HAS_CONTROLS" -> throw TurnHasPendingControlsException(
            "Pending control commands remain for agent ${agentId.value}",
        )
        else -> throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
    }
}
