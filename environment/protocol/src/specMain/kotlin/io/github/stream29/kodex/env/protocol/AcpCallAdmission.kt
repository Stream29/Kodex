package io.github.stream29.kodex.env.protocol

import io.github.stream29.kodex.acp.contract.AcpPromptCommit
import io.github.stream29.kodex.acp.contract.AcpPromptCommitIntent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import kotlinx.serialization.Serializable

/**
 * The original TurnLeaseId.value and logical call survive retries of individual short RPCs.
 * This identifies a process; it proves neither current ownership nor permission to write.
 */
@Serializable
public data class AcpCallIdentity(
    public val agentId: AgentId,
    public val turnLeaseId: String,
    public val callId: ExecutionCallId,
    public val environmentId: EnvironmentId,
    public val generation: ConnectionGeneration,
    public val invocationId: String,
    public val bridgeId: String,
    public val clientId: String,
    public val cwd: String,
) {
    init {
        require(turnLeaseId.isNotBlank() && invocationId.isNotBlank() && bridgeId.isNotBlank())
        require(clientId.isNotBlank() && cwd.isNotBlank())
    }

    public fun matchesProcess(host: AgentCliHostKey, bridgeId: String): Boolean =
        host.terminalId == null && host.agentId == agentId && host.environmentId == environmentId &&
            host.connectionGeneration == generation && host.invocationId == invocationId && this.bridgeId == bridgeId

    override fun toString(): String = "AcpCallIdentity(agent=$agentId, generation=$generation)"
}

/** The actual attachment is only known after prepare, including on a cold open or reattachment. */
@Serializable
public data class AcpCallBinding(
    public val call: AcpCallIdentity,
    public val attachmentGeneration: Long,
    public val externalSessionId: String,
) {
    init { require(attachmentGeneration > 0 && externalSessionId.isNotBlank()) }

    override fun toString(): String = "AcpCallBinding(call=$call, attachmentGeneration=$attachmentGeneration)"
}

/** Facts only. Duplicate means consult the original result, even if still pending. */
public enum class AcpCallObservation { Recorded, Duplicate, Conflict, OutOfOrder, Unknown }

/**
 * One slot per original prompt, serialized by its owner from reservation through settlement.
 * [P] is the immutable, value-comparable prepare input (including launch and session inputs),
 * not a short RPC id, a credential-bearing frame or an authorization flag.
 *
 * This local ledger never issues a permit or authorizes a send. Only the owner observing the
 * atomic claimed -> running transition may call [recordFirstAdmission]. A running recheck
 * (including an ambiguous successful admit) can only [lookup]; never rebuild a missing slot.
 * Short RPC release does not seal or discard this record. Keep the facts for reconciliation.
 */
public class AcpPromptAdmission<P : Any>(
    private val call: AcpCallIdentity,
    private val preparation: P,
) {
    /** Survives sealing. Absence of a local observation is not proof of non-dispatch. */
    public var firstAdmissionRecorded: Boolean = false
        private set
    public var isSealed: Boolean = false
        private set
    public var binding: AcpCallBinding? = null
        private set
    public var intent: AcpPromptCommitIntent? = null
        private set
    public var committed: AcpPromptCommit? = null
        private set

    public fun lookup(request: AcpCallIdentity, input: P): AcpCallObservation =
        checkPreparation(request, input) ?: AcpCallObservation.Unknown

    public fun recordFirstAdmission(request: AcpCallIdentity, input: P): AcpCallObservation {
        checkPreparation(request, input)?.let { return it }
        firstAdmissionRecorded = true
        return AcpCallObservation.Recorded
    }

    public fun recordAttachment(actual: AcpCallBinding): AcpCallObservation {
        checkCall(actual.call)?.let { return it }
        if (!firstAdmissionRecorded) return AcpCallObservation.OutOfOrder
        binding?.let { return replay(it, actual) }
        binding = actual
        return AcpCallObservation.Recorded
    }

    public fun recordIntent(actual: AcpCallBinding, target: AcpPromptCommitIntent): AcpCallObservation {
        checkBinding(actual)?.let { return it }
        intent?.let { return replay(it, target) }
        intent = target
        return AcpCallObservation.Recorded
    }

    public fun recordCommit(actual: AcpCallBinding, cursor: AcpPromptCommit): AcpCallObservation {
        checkBinding(actual)?.let { return it }
        val target = intent ?: return AcpCallObservation.OutOfOrder
        if (target != cursor.intent) return AcpCallObservation.Conflict
        committed?.let { return replay(it, cursor) }
        committed = cursor
        return AcpCallObservation.Recorded
    }

    public fun seal(request: AcpCallIdentity): AcpCallObservation {
        checkCall(request)?.let { return it }
        isSealed = true
        return AcpCallObservation.Recorded
    }

    private fun checkCall(request: AcpCallIdentity): AcpCallObservation? = when {
        isSealed || request.callId != call.callId -> AcpCallObservation.Unknown
        request != call -> AcpCallObservation.Conflict
        else -> null
    }

    private fun checkPreparation(request: AcpCallIdentity, input: P): AcpCallObservation? {
        checkCall(request)?.let { return it }
        if (input != preparation) return AcpCallObservation.Conflict
        return if (firstAdmissionRecorded) AcpCallObservation.Duplicate else null
    }

    private fun checkBinding(actual: AcpCallBinding): AcpCallObservation? {
        checkCall(actual.call)?.let { return it }
        val current = binding ?: return AcpCallObservation.OutOfOrder
        return if (current == actual) null else AcpCallObservation.Conflict
    }

    private fun <T : Any> replay(original: T, repeated: T): AcpCallObservation =
        if (original == repeated) AcpCallObservation.Duplicate else AcpCallObservation.Conflict
}
