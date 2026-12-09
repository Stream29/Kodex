package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger

/**
 * Updates the active plan and completes its pending `update_plan` call.
 */
public actual suspend fun KodexAgentState.appendPlanUpdate(completed: StablePlanUpdate): Int {
    val pending = (state.value as? KodexAgentStateValue.ToolPending)
        ?.events
        ?.firstOrNull { event -> event.callId == completed.callId }
        ?: throw IllegalArgumentException(
            "Tool output does not match a pending call id: ${completed.callId}",
        )
    require(pending is PendingPlanUpdate && pending.arguments == completed.arguments) {
        "Plan updates can complete only a pending update_plan function call."
    }

    val currentSettings = requireNotNull(storage.getSettingsAt(latestIndex.value)) {
        "Initial settings are required before updating agent settings."
    }
    updateSettings(currentSettings.copy(plan = completed.arguments))
    return completeToolCall(completed)
}

/** Requests an explicit user-initiated context compaction. */
public actual suspend fun KodexAgentState.forcedCompact(): Int =
    compact(
        trigger = CompactionTrigger.Manual,
        reason = CompactionReason.UserRequested,
        phase = CompactionPhase.StandaloneTurn,
    )

/**
 * Heals all currently pending non-await records (`PendingToolCall`, `PendingAcpToolCall`,
 * `PendingServerToolSearch`) with `user interrupt`.
 */
public actual suspend fun KodexAgentState.clearPending(): Int = clearPending {}

public actual suspend fun KodexAgentState.clearPending(onCommitted: (Int) -> Unit): Int =
    healOrphanedPendingRecords(UserInterruptToolMessage, includeAwaits = true, onCommitted = onCommitted)

private const val UserInterruptToolMessage: String = "user interrupt"
