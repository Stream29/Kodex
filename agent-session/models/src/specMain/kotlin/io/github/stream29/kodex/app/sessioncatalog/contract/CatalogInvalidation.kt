package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Upper bound on distinct routing keys carried per catalog hint batch before collapsing to resync. */
public const val MaxCatalogHintKeys: Int = 256

/**
 * Owner-filtered scoped invalidation frame delivered by `G146 GET /api/session-catalog/invalidations`.
 * Contains only owner-verified IDs and scope flags—never names, paths, or history payloads.
 */
@Serializable
public sealed interface CatalogInvalidation {
    /** Emitted once after the backend confirms upstream subscriptions and baseline sampling. */
    @Serializable
    @SerialName("ready")
    public data object Ready : CatalogInvalidation

    /** Lossless union of owner-verified affected scopes and routing IDs. */
    @Serializable
    @SerialName("changed")
    public data class Changed(
        public val catalogChanged: Boolean = false,
        public val taskLifecycles: Set<SessionLifecycleKind> = emptySet(),
        public val schedulesChanged: Boolean = false,
        public val parentAgentIds: Set<AgentId> = emptySet(),
        public val tabAgentIds: Set<AgentId> = emptySet(),
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val acpClientsChanged: Boolean = false,
    ) : CatalogInvalidation {
        public val hasCatalogChange: Boolean
            get() = catalogChanged || taskLifecycles.isNotEmpty() || schedulesChanged ||
                parentAgentIds.isNotEmpty() || tabAgentIds.isNotEmpty()

        public val isEmpty: Boolean
            get() = !hasCatalogChange && !acpClientsChanged
    }

    /** Independent periodic calibration pulse; consumers revalidate without flashing Loading. */
    @Serializable
    @SerialName("calibrate")
    public data object Calibrate : CatalogInvalidation

    /** Hint overflow, lost continuity, or unresolvable drift; active consumers must resync. */
    @Serializable
    @SerialName("resync_all")
    public data object ResyncAll : CatalogInvalidation
}

/** Merges two [CatalogInvalidation.Changed] payloads by set union, collapsing to [CatalogInvalidation.ResyncAll] on overflow. */
public fun CatalogInvalidation.Changed.merge(
    other: CatalogInvalidation.Changed,
    maxKeys: Int = MaxCatalogHintKeys,
): CatalogInvalidation {
    val parents = LinkedHashSet<AgentId>(parentAgentIds.size + other.parentAgentIds.size)
    parents.addAll(parentAgentIds)
    parents.addAll(other.parentAgentIds)
    if (parents.size > maxKeys) return CatalogInvalidation.ResyncAll

    val tabs = LinkedHashSet<AgentId>(tabAgentIds.size + other.tabAgentIds.size)
    tabs.addAll(tabAgentIds)
    tabs.addAll(other.tabAgentIds)
    if (tabs.size > maxKeys) return CatalogInvalidation.ResyncAll

    return CatalogInvalidation.Changed(
        catalogChanged = catalogChanged || other.catalogChanged,
        taskLifecycles = taskLifecycles + other.taskLifecycles,
        schedulesChanged = schedulesChanged || other.schedulesChanged,
        parentAgentIds = parents,
        tabAgentIds = tabs,
        acpClientsChanged = acpClientsChanged || other.acpClientsChanged,
    )
}

/** Merges any incoming [CatalogInvalidation] with a buffered pending invalidation without dropping keys. */
public fun mergePendingCatalogInvalidation(
    current: CatalogInvalidation.Changed?,
    incoming: CatalogInvalidation.Changed,
    maxKeys: Int = MaxCatalogHintKeys,
): CatalogInvalidation = current?.merge(incoming, maxKeys) ?: run {
    if (incoming.parentAgentIds.size > maxKeys || incoming.tabAgentIds.size > maxKeys) {
        CatalogInvalidation.ResyncAll
    } else {
        incoming
    }
}

public fun CatalogInvalidation.Changed.affectsSessions(): Boolean = catalogChanged

public fun CatalogInvalidation.Changed.affectsTasks(
    includeArchived: Boolean,
    includeScheduled: Boolean,
): Boolean {
    if (taskLifecycles.isEmpty()) return false
    if (SessionLifecycleKind.Active in taskLifecycles) return true
    if (includeScheduled && SessionLifecycleKind.Scheduled in taskLifecycles) return true
    if (includeArchived && SessionLifecycleKind.Archived in taskLifecycles) return true
    return false
}

public fun CatalogInvalidation.Changed.affectsSchedules(): Boolean = schedulesChanged

public fun CatalogInvalidation.Changed.affectsAcpClients(): Boolean = acpClientsChanged

public fun CatalogInvalidation.Changed.affectsSubagents(parentAgentId: AgentId): Boolean =
    parentAgentId in parentAgentIds

/**
 * Checks whether [agentId] or its direct [parentAgentId] (when known) is affected by this change.
 * Callers whose parent relationship is not yet known must retain pending keys via [UnknownParentTabTracker].
 */
public fun CatalogInvalidation.Changed.affectsTab(
    agentId: AgentId,
    parentAgentId: AgentId?,
): Boolean = agentId in tabAgentIds || (parentAgentId != null && parentAgentId in tabAgentIds)

/** Consumer filter subscribed on the shared workspace invalidation hub. */
public sealed interface CatalogScope {
    public data object Sessions : CatalogScope
    public data class Tasks(
        public val includeArchived: Boolean,
        public val includeScheduled: Boolean,
    ) : CatalogScope
    public data object Schedules : CatalogScope
    public data class Subagents(public val parentAgentId: AgentId) : CatalogScope
    public data object AcpClients : CatalogScope
}

public fun CatalogScope.matches(change: CatalogInvalidation.Changed): Boolean = when (this) {
    CatalogScope.Sessions -> change.affectsSessions()
    is CatalogScope.Tasks -> change.affectsTasks(includeArchived, includeScheduled)
    CatalogScope.Schedules -> change.affectsSchedules()
    is CatalogScope.Subagents -> change.affectsSubagents(parentAgentId)
    CatalogScope.AcpClients -> change.affectsAcpClients()
}

/** Per-scope signal delivered after filtering the workspace invalidation stream. */
public sealed interface CatalogSlotSignal {
    public data class Ready(public val connectionGen: Long) : CatalogSlotSignal
    public data object Changed : CatalogSlotSignal
    public data object Calibrate : CatalogSlotSignal
    public data object ResyncAll : CatalogSlotSignal
}

/** Shared workspace source for scoped catalog invalidations without raw-delta `replay = 1`. */
public interface CatalogInvalidationSource {
    /** Current connection generation and readiness bit captured atomically before starting a read. */
    public fun currentReadiness(): Pair<Long, Boolean>

    /** Observes only signals matching [scope]. Does not emit raw deltas for unrelated scopes. */
    public fun observe(scope: CatalogScope): Flow<CatalogSlotSignal>
}

public enum class SlotSignalKind { Changed, Calibrate, ResyncAll }

/** Snapshot captured atomically before issuing an authoritative read for a slot. */
public data class SlotReadToken(
    public val bindingToken: Long,
    public val connectionGen: Long,
    public val readyAtStart: Boolean,
    public val targetSeq: Long,
    public val calibrateSeq: Long,
    public val resyncSeq: Long,
)

/**
 * Pure coverage state machine for one replaceable refresh slot.
 *
 * Guarantees:
 * - Reads started before [onReady] require one merged catch-up after real readiness.
 * - Reads started while ready cover only signals already observed at start; concurrent signals
 *   leave a trailing catch-up obligation.
 * - Reconnects advance [connectionGen] without discarding still-valid in-flight snapshots.
 * - Binding switches (`A -> B -> A`) advance [bindingToken] so stale reads cannot publish.
 * - [SlotSignalKind.Calibrate] triggers revalidation without marking evidence invalid.
 */
public data class SlotCoverageState(
    public val bindingToken: Long = 0L,
    public val connectionGen: Long = 0L,
    public val ready: Boolean = false,
    public val observedTargetSeq: Long = 0L,
    public val coveredTargetSeq: Long = 0L,
    public val observedCalibrateSeq: Long = 0L,
    public val coveredCalibrateSeq: Long = 0L,
    public val observedResyncSeq: Long = 0L,
    public val coveredResyncSeq: Long = 0L,
    public val coveredConnectionGen: Long = -1L,
    public val needsPostReadyCatchUp: Boolean = false,
) {
    public fun onNewBinding(
        currentConnectionGen: Long = connectionGen,
        currentReady: Boolean = ready,
    ): SlotCoverageState = SlotCoverageState(
        bindingToken = bindingToken + 1L,
        connectionGen = currentConnectionGen,
        ready = currentReady,
    )

    public fun onReady(nextConnectionGen: Long): SlotCoverageState {
        val advanced = nextConnectionGen > connectionGen
        return copy(
            connectionGen = maxOf(connectionGen, nextConnectionGen),
            ready = true,
            needsPostReadyCatchUp = needsPostReadyCatchUp || advanced ||
                (coveredConnectionGen >= 0L && coveredConnectionGen < maxOf(connectionGen, nextConnectionGen)),
        )
    }

    public fun onSignal(kind: SlotSignalKind): SlotCoverageState = when (kind) {
        SlotSignalKind.Changed -> copy(observedTargetSeq = observedTargetSeq + 1L)
        SlotSignalKind.Calibrate -> copy(observedCalibrateSeq = observedCalibrateSeq + 1L)
        SlotSignalKind.ResyncAll -> copy(observedResyncSeq = observedResyncSeq + 1L)
    }

    public fun beginRead(): SlotReadToken = SlotReadToken(
        bindingToken = bindingToken,
        connectionGen = connectionGen,
        readyAtStart = ready,
        targetSeq = observedTargetSeq,
        calibrateSeq = observedCalibrateSeq,
        resyncSeq = observedResyncSeq,
    )

    public fun canPublish(token: SlotReadToken): Boolean = token.bindingToken == bindingToken

    public fun completeRead(token: SlotReadToken): SlotCoverageState {
        if (!canPublish(token)) return this
        if (!token.readyAtStart) {
            return copy(needsPostReadyCatchUp = true)
        }
        val coversCurrentGen = token.connectionGen == connectionGen
        return copy(
            coveredTargetSeq = if (coversCurrentGen) maxOf(coveredTargetSeq, token.targetSeq) else coveredTargetSeq,
            coveredCalibrateSeq = if (coversCurrentGen) maxOf(coveredCalibrateSeq, token.calibrateSeq) else coveredCalibrateSeq,
            coveredResyncSeq = if (coversCurrentGen) maxOf(coveredResyncSeq, token.resyncSeq) else coveredResyncSeq,
            coveredConnectionGen = if (coversCurrentGen) maxOf(coveredConnectionGen, token.connectionGen) else coveredConnectionGen,
            needsPostReadyCatchUp = if (coversCurrentGen) false else needsPostReadyCatchUp,
        )
    }

    public val hasPendingSignal: Boolean
        get() = observedTargetSeq > coveredTargetSeq ||
            observedCalibrateSeq > coveredCalibrateSeq ||
            observedResyncSeq > coveredResyncSeq

    public val needsFollowUp: Boolean
        get() = hasPendingSignal || (ready && needsPostReadyCatchUp)

    /** True only when a genuine change or resync (not just periodic calibration) is pending. */
    public val hasInvalidationPending: Boolean
        get() = observedTargetSeq > coveredTargetSeq || observedResyncSeq > coveredResyncSeq
}

/**
 * Pure bounded accumulator for an open tab whose direct parent agent ID is not yet known.
 * Records candidate change IDs until the tab's parent relationship resolves or overflows.
 */
public data class UnknownParentTabTracker(
    public val pendingKeys: Set<AgentId> = emptySet(),
    public val overflow: Boolean = false,
) {
    public val isEmpty: Boolean get() = pendingKeys.isEmpty() && !overflow

    public fun record(changedIds: Set<AgentId>, maxKeys: Int = MaxCatalogHintKeys): UnknownParentTabTracker {
        if (overflow || changedIds.isEmpty()) return this
        val next = LinkedHashSet<AgentId>(pendingKeys.size + changedIds.size)
        next.addAll(pendingKeys)
        next.addAll(changedIds)
        return if (next.size > maxKeys) {
            UnknownParentTabTracker(emptySet(), overflow = true)
        } else {
            UnknownParentTabTracker(next, overflow = false)
        }
    }

    /**
     * Evaluates whether a read is needed once parent resolution completes or fails:
     * - [resolvedParentKnown] false (still unknown): triggers only on [overflow] (caller may also check explicitly).
     * - [resolvedParentAgentId] non-null: triggers if [overflow] or parent ID appeared in [pendingKeys].
     * - [resolvedParentKnown] true and [resolvedParentAgentId] null (confirmed root): no parent needed.
     */
    public fun matchesResolvedParent(
        resolvedParentKnown: Boolean,
        resolvedParentAgentId: AgentId?,
    ): Boolean = when {
        overflow -> true
        !resolvedParentKnown -> false
        resolvedParentAgentId == null -> false
        else -> resolvedParentAgentId in pendingKeys
    }

    public fun clear(): UnknownParentTabTracker = Empty

    public companion object {
        public val Empty: UnknownParentTabTracker = UnknownParentTabTracker()
    }
}
