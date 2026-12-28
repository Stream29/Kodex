package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ArchivedLog
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import kotlinx.serialization.Serializable

/** Terminal local outcome recorded for a [TurnControl.ReconfigureExecution] command. */
@Serializable
public enum class SwitchDecisionStatus {
    Applied,
    Unchanged,
    Rejected,
}

/**
 * Persisted decision record stored inside [ArchivedLog.SwitchEvidence.evidence].
 *
 * [agentId] must be positive (`> 0`). [settingsIndex] is the effective `Snapshot.LlmSettings`
 * commit group index before submission (`0L` is permitted only for [SwitchDecisionStatus.Rejected]
 * when no settings group exists yet). [identity] carries
 * [TurnControl.ReconfigureExecution.switchIdentity] (the 64-character lowercase SHA-256 hex digest
 * of UTF-8 [TurnControl.ReconfigureExecution.canonicalIdentity]) rather than raw request contents,
 * secrets, exceptions, or model/tool outputs.
 */
@Serializable
public data class SwitchDecision(
    public val agentId: AgentId,
    public val revertClock: RevertClock,
    public val commandId: String,
    public val identity: String,
    public val settingsIndex: Long,
    public val status: SwitchDecisionStatus,
    public val rejectionCode: String? = null,
    public val blocked: Boolean = false,
    public val v: Int = 1,
) {
    init {
        require(v == 1) { "Unsupported SwitchDecision version: $v." }
        require(agentId.value > 0) { "SwitchDecision.agentId must be positive, got ${agentId.value}." }
        require(commandId.isNotBlank() && '\u0000' !in commandId) {
            "SwitchDecision.commandId must not be blank or contain NUL."
        }
        require(isSwitchIdentityDigest(identity)) {
            "SwitchDecision.identity must be a 64-character lowercase SHA-256 hex digest."
        }
        require(settingsIndex >= 0L) {
            "SwitchDecision.settingsIndex must be non-negative, got $settingsIndex."
        }
        when (status) {
            SwitchDecisionStatus.Applied -> {
                require(settingsIndex > 0L) {
                    "Applied SwitchDecision requires settingsIndex > 0, got $settingsIndex."
                }
                require(rejectionCode == null) {
                    "Applied SwitchDecision must not carry rejectionCode."
                }
            }
            SwitchDecisionStatus.Unchanged -> {
                require(settingsIndex > 0L) {
                    "Unchanged SwitchDecision requires settingsIndex > 0, got $settingsIndex."
                }
                require(rejectionCode == null) {
                    "Unchanged SwitchDecision must not carry rejectionCode."
                }
                require(!blocked) {
                    "Unchanged SwitchDecision must not be blocked."
                }
            }
            SwitchDecisionStatus.Rejected -> {
                require(!rejectionCode.isNullOrBlank() && '\u0000' !in rejectionCode) {
                    "Rejected SwitchDecision requires a non-blank rejectionCode without NUL."
                }
                require(!blocked) {
                    "Rejected SwitchDecision must not be blocked."
                }
            }
        }
    }
}

private const val SwitchIdentityHexLength: Int = 64

internal fun isSwitchIdentityDigest(value: String): Boolean =
    value.length == SwitchIdentityHexLength && value.all { it in '0'..'9' || it in 'a'..'f' }

/**
 * Returns the 64-character lowercase SHA-256 hex digest of UTF-8 encoded
 * [TurnControl.ReconfigureExecution.canonicalIdentity], avoiding raw request content in history or logs.
 */
public expect fun TurnControl.ReconfigureExecution.switchIdentity(): String

/** Encodes this decision into [ArchivedLog.SwitchEvidence] using the shared wire schema. */
public expect fun SwitchDecision.asEvidence(): ArchivedLog.SwitchEvidence

/**
 * Decodes a validated v1 [SwitchDecision] from [ArchivedLog.SwitchEvidence.evidence].
 * Returns `null` without throwing for legacy, unknown-status, extra-field, wrong-version,
 * non-positive `agentId`, non-digest `identity`, or corrupted payloads.
 */
public expect fun ArchivedLog.SwitchEvidence.switchDecisionOrNull(): SwitchDecision?

/**
 * Returns `true` when this decision belongs to [agentId] on branch [clock] and matches
 * [command]'s identifier and [TurnControl.ReconfigureExecution.switchIdentity].
 */
public expect fun SwitchDecision.matches(
    agentId: AgentId,
    clock: RevertClock,
    command: TurnControl.ReconfigureExecution,
): Boolean
