package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.rpc.models.AgentStateValue
import kotlin.time.Instant

/** A missing wrapper means the source did not supply this nullable field. */
public data class Known<out T>(public val value: T?)

public data class AgentSummary(
    public val agentId: AgentId,
    public val rootAgentId: AgentId? = null,
    public val parentAgentId: Known<AgentId>? = null,
    public val name: Known<String>? = null,
    public val cwd: Known<AgentCwd>? = null,
    public val environmentId: String? = cwd?.value?.environmentId,
    public val lifecycle: Known<SessionLifecycle>? = null,
    public val running: Boolean? = null,
    public val durablePosition: AgentStateValue? = null,
    public val hasPendingAsk: Boolean? = null,
    public val awaitingEvent: Boolean? = durablePosition?.awaitingEvent,
    public val hasError: Boolean? = durablePosition?.hasError,
    public val runnerKind: SessionRunnerKind? = null,
    public val clientConfigId: Known<String>? = null,
    public val createdAt: Known<Instant>? = null,
    public val updatedAt: Known<Instant>? = null,
    public val online: Boolean? = null,
) {
    /** Display-level running indicator combining active turn lease and parked await facts without a backing field. */
    public val displayRunning: Boolean?
        get() = when {
            running == true || awaitingEvent == true -> true
            running == false && awaitingEvent == false -> false
            else -> null
        }
}

public val AgentSummary.role: AgentTabRole get() {
    val root = rootAgentId ?: return AgentTabRole.Resolving
    val parent = parentAgentId ?: return AgentTabRole.Resolving
    return when {
        parent.value != null -> AgentTabRole.Subagent(parent.value, root)
        root == agentId -> AgentTabRole.Root
        else -> AgentTabRole.Resolving
    }
}

/**
 * Whether this summary belongs to a completed Agent Tab that may be closed:
 * the role is resolved (Root or Subagent), [durablePosition] holds an
 * [AgentStateValue.Completed] result (Success or Failure, including cancellation),
 * and [displayRunning] is explicitly false. Missing summaries, unresolved roles,
 * non-terminal positions, running or waiting tabs, and unknown display-running
 * states are false. This only answers whether the tab is a closable completed
 * Agent Tab; it does not authorize deletion or stopping backend work.
 */
public val AgentSummary?.isCompletedAgentTab: Boolean
    get() = this != null &&
        role != AgentTabRole.Resolving &&
        durablePosition?.completion != null &&
        displayRunning == false

/**
 * Only explicit absence of both running and waiting counts as idle. A null receiver
 * means the summary is missing, not idle. This alone does not authorize deletion.
 */
public inline val AgentSummary?.isIdleForDeletion: Boolean
    get() = this?.displayRunning == false

/**
 * A missing summary (null receiver) or unresolved tab blocks every root. A resolved
 * tab blocks only its own [root] when busy or when its idle state is unknown.
 */
@Suppress("NOTHING_TO_INLINE")
public inline fun AgentSummary?.blocksDeletionAsOpenTab(root: AgentId): Boolean =
    this == null || role == AgentTabRole.Resolving || (rootAgentId == root && !isIdleForDeletion)

/**
 * Resolves the display title for this summary. A `null` receiver means no summary row is currently
 * readable, and only then is [fallbackId] used. A present summary always uses its own
 * [AgentSummary.agentId]: a non-blank name is returned unchanged; otherwise only a
 * [AgentTabRole.Root] displays `Session <id>`, while missing rows, unresolved roles and subagents
 * display `Agent #<id>`.
 */
@Suppress("NOTHING_TO_INLINE")
public inline fun AgentSummary?.displayTitleOrFallback(fallbackId: AgentId): String {
    val id = this?.agentId ?: fallbackId
    return this?.name?.value?.takeIf(String::isNotBlank)
        ?: if (this?.role == AgentTabRole.Root) "Session $id" else "Agent #$id"
}

public fun AgentSummary.displayTitle(): String = displayTitleOrFallback(agentId)

public enum class PendingReply { None, User, Parent }

/** Null means the pending fact or the identity of the respondent is unknown. */
public val AgentSummary.pendingReply: PendingReply?
    get() = when (hasPendingAsk) {
        null -> null
        false -> PendingReply.None
        true -> when (role) {
            AgentTabRole.Root -> PendingReply.User
            is AgentTabRole.Subagent -> PendingReply.Parent
            AgentTabRole.Resolving -> null
        }
    }

public fun AgentSummary.taskStatus(): TaskSessionStatus? = when (pendingReply) {
    PendingReply.User -> TaskSessionStatus.AwaitingReply
    null -> null
    PendingReply.None, PendingReply.Parent -> when (displayRunning) {
        true -> TaskSessionStatus.Running
        null -> null
        false -> when (hasError) {
            true -> TaskSessionStatus.Error
            false -> TaskSessionStatus.Idle
            null -> null
        }
    }
}

public fun AgentSummary.visibleUpdatedAt(): Instant? = updatedAt?.value?.takeIf { displayRunning == false }
public val AgentSummary.archived: Boolean get() = lifecycle?.value?.isArchived == true
public val AgentSummary.hasSchedule: Boolean get() = lifecycle?.value?.isScheduled == true
public fun AgentSummary.statusTokens(bindingPhase: String? = null): List<String> = buildList {
    bindingPhase?.takeIf(String::isNotBlank)?.let { add(it) }
    if (archived) add("Archived")
    if (hasSchedule) add("Scheduled")
    when (pendingReply) {
        PendingReply.User -> add("Awaiting reply")
        PendingReply.Parent -> add("Awaiting parent reply")
        PendingReply.None, null -> Unit
    }
    if (displayRunning == true) add("Running")
    if (awaitingEvent == true) add("Awaiting event")
    if (hasError == true) add("Error")
}

public fun TabLookup.Found.summary(): AgentSummary = AgentSummary(
    agentId, rootAgentId, Known(parentAgentId), Known(name), Known(cwd), lifecycle = Known(lifecycle),
    running = running, durablePosition = state.durablePosition, hasPendingAsk = hasPendingAsk,
)

public fun RecordedLlmConfig.runnerKind(): SessionRunnerKind = when (this) {
    is Recorded.Current -> when (value) {
        is LlmConfig.Responses -> SessionRunnerKind.Responses
        is LlmConfig.Gemini -> SessionRunnerKind.Gemini
        is LlmConfig.Acp -> SessionRunnerKind.Acp
    }
    is Recorded.Legacy -> SessionRunnerKind.Responses
}

public fun UnifiedSessionEntry.summary(): AgentSummary = AgentSummary(
    rootAgentId, rootAgentId, Known(null), Known(name),
    Known(cwd?.takeIf { it.isNotBlank() && environmentId.isNotBlank() }?.let { AgentCwd(environmentId, it) }),
    environmentId, Known(lifecycle), running, hasPendingAsk = hasPendingAsk, awaitingEvent = awaitingEvent,
    hasError = hasError, runnerKind = runnerKind, clientConfigId = Known(clientConfigId),
    createdAt = Known(createdAt), updatedAt = Known(updatedAt), online = environmentOnline,
)
