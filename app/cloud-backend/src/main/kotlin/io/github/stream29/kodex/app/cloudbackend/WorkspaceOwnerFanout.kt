package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Read-only query surface over one owner's [WorkspaceOwnerJournal] (§4.2–4.3).
 *
 * Keeps [WorkspaceOwnerFanout] strictly read-only with respect to the canonical ring/journal while
 * allowing root assembly to bind both to the exact same [WorkspaceOwnerJournal] instance (including
 * via a deferred provider when [WorkspaceOwnerJournal] takes this fanout as its constructor listener).
 */
internal interface WorkspaceOwnerJournalReadView<out A, out F> {
    val owner: ProjectionOwner
    fun captureBaselineCut(): WorkspaceOwnerBaselineCut
    fun planResume(requestedCursor: OwnerReplayCursor): OwnerReplayResumePlan<A, F>
    fun planResume(streamId: String, offset: Long): OwnerReplayResumePlan<A, F>
}

/** Exposes a read-only [WorkspaceOwnerJournalReadView] backed directly by this [WorkspaceOwnerJournal]. */
internal fun <A, F> WorkspaceOwnerJournal<A, F>.asReadView(): WorkspaceOwnerJournalReadView<A, F> =
    object : WorkspaceOwnerJournalReadView<A, F> {
        override val owner: ProjectionOwner
            get() = this@asReadView.owner

        override fun captureBaselineCut(): WorkspaceOwnerBaselineCut =
            this@asReadView.captureBaselineCut()

        override fun planResume(requestedCursor: OwnerReplayCursor): OwnerReplayResumePlan<A, F> =
            this@asReadView.planResume(requestedCursor)

        override fun planResume(streamId: String, offset: Long): OwnerReplayResumePlan<A, F> =
            this@asReadView.planResume(streamId, offset)
    }

/** Read-only diagnostics snapshot for one [WorkspaceOwnerFanout]. */
internal data class WorkspaceOwnerFanoutSnapshot(
    val owner: ProjectionOwner,
    val closed: Boolean,
    val activeDownstreams: Int,
    val lastObservedStreamId: String?,
    val lastObservedOffset: Long?,
)

/**
 * Single-owner fanout connecting [WorkspaceOwnerJournalListener] (canonical journal events) and
 * [WorkspaceSubscriberUpstream] (attach-before-cut subscriber handoff) across active
 * [WorkspaceDownstream] subscribers (§3.5, §4.2–4.3, U12).
 *
 * Invariants:
 * - Strictly read-only against its bound [WorkspaceOwnerJournal]; never mutates the replay ring,
 *   encodes deltas/baselines, or stores a second business watermark.
 * - Attaches each [WorkspaceDownstream] by exact object identity (`===`) BEFORE capturing its
 *   co-located cut from the journal (`captureBaselineCut` / `planResume`), with idempotent
 *   exact-identity detach.
 * - Never holds [stateLock] while invoking downstream `offerCanonicalEntry`, `revokeContinuity`,
 *   `revoke`/`close`, or external callbacks, preventing lock-order inversions and slow-client blocking.
 * - Guarantees zero gaps, zero duplicates, and identical canonical payload per `(streamId, offset)`
 *   across the attach/cut window, including in-flight journal events committed right before cut capture.
 * - Revokes old-generation / pre-resync continuity immediately on `GenerationReplaced`,
 *   `BaselineInstalled` (stream change), `PersonalResynced`, or [close] without affecting
 *   subscribers already cut on the new stream; slow-consumer overflow affects only that downstream.
 */
internal class WorkspaceOwnerFanout<A, F>(
    val owner: ProjectionOwner,
    private val journalProvider: () -> WorkspaceOwnerJournalReadView<A, F>,
    private val snapshotIdGenerator: () -> String = { UUID.randomUUID().toString() },
    private val onResourcePrincipalUnavailable: ((WorkspaceOwnerJournalEvent.ResourcePrincipalUnavailable) -> Unit)? = null,
) : WorkspaceSubscriberUpstream<A, F>, WorkspaceOwnerJournalListener<A, F>, CoroutineCloseable {
    constructor(
        owner: ProjectionOwner,
        journal: WorkspaceOwnerJournal<A, F>,
        snapshotIdGenerator: () -> String = { UUID.randomUUID().toString() },
        onResourcePrincipalUnavailable: ((WorkspaceOwnerJournalEvent.ResourcePrincipalUnavailable) -> Unit)? = null,
    ) : this(
        owner = owner,
        journalProvider = { journal.asReadView() },
        snapshotIdGenerator = snapshotIdGenerator,
        onResourcePrincipalUnavailable = onResourcePrincipalUnavailable,
    )

    private val stateLock: Any = Any()
    private val slots: LinkedHashSet<DownstreamSlot<A, F>> = LinkedHashSet()
    private val pendingCloseDownstreams: ArrayList<WorkspaceDownstream<CanonicalWorkspaceReplayEntry<A, F>>> =
        ArrayList()
    private var closed: Boolean = false
    private var lastObservedStreamId: String? = null
    private var lastObservedOffset: Long? = null

    val isClosed: Boolean
        get() = synchronized(stateLock) { closed }

    val activeDownstreamCount: Int
        get() = synchronized(stateLock) { slots.size }

    fun snapshot(): WorkspaceOwnerFanoutSnapshot = synchronized(stateLock) {
        WorkspaceOwnerFanoutSnapshot(
            owner = owner,
            closed = closed,
            activeDownstreams = slots.size,
            lastObservedStreamId = lastObservedStreamId,
            lastObservedOffset = lastObservedOffset,
        )
    }

    /**
     * Creates a per-subscriber [WorkspaceSubscriberUpstream] bound to this fanout that tracks the
     * attached downstream slot across `registerDownstream` -> `captureCut`, closing the attach/cut
     * stream-rotation and in-flight delta windows with exact slot attribution.
     */
    fun newSubscriberUpstream(): WorkspaceSubscriberUpstream<A, F> = BoundSubscriberUpstream(this)

    /**
     * Registers [downstream] into this owner's live fanout by exact object identity (`===`) FIRST
     * and returns an idempotent detach callback removing strictly this registration slot.
     *
     * @throws BackendStopping if this fanout has already been closed.
     */
    override fun registerDownstream(
        downstream: WorkspaceDownstream<CanonicalWorkspaceReplayEntry<A, F>>,
    ): () -> Unit {
        val slot = registerSlot(downstream)
        return { detachSlotByIdentity(slot) }
    }

    /**
     * Captures the co-located baseline or resume cut directly from the bound [WorkspaceOwnerJournal]
     * strictly after attachment (§4.3).
     */
    override suspend fun captureCut(
        requestedCursor: OwnerReplayCursor?,
    ): WorkspaceUpstreamCut<A, F> = captureCutForSlot(slot = null, requestedCursor = requestedCursor)

    /**
     * Strictly non-blocking canonical journal listener invoked by [WorkspaceOwnerJournal] outside
     * journal/budget locks in strict monotonic commit order (§3.5, §4.2).
     */
    override fun onEvent(event: WorkspaceOwnerJournalEvent<A, F>) {
        when (event) {
            is WorkspaceOwnerJournalEvent.DeltaAppended -> {
                val entry = event.entry
                require(entry.owner == owner) {
                    "DeltaAppended owner ${entry.owner} does not match fanout owner $owner."
                }
                val targets = synchronized(stateLock) {
                    if (closed) return
                    lastObservedStreamId = entry.cursor.streamId
                    lastObservedOffset = entry.cursor.offset
                    if (slots.isEmpty()) emptyList() else slots.toList()
                }
                for (slot in targets) {
                    deliverDeltaToSlot(slot, entry)
                }
            }

            is WorkspaceOwnerJournalEvent.BaselineInstalled -> {
                require(event.owner == owner) {
                    "BaselineInstalled owner ${event.owner} does not match fanout owner $owner."
                }
                val targets = synchronized(stateLock) {
                    if (closed) return
                    lastObservedStreamId = event.installed.baseCursor.streamId
                    lastObservedOffset = event.installed.baseCursor.offset
                    if (slots.isEmpty()) emptyList() else slots.toList()
                }
                revokeOutdatedStreamSlots(
                    targets = targets,
                    newStreamId = event.installed.baseCursor.streamId,
                    previousStreamId = event.installed.previousStreamId,
                )
            }

            is WorkspaceOwnerJournalEvent.GenerationReplaced -> {
                require(event.owner == owner) {
                    "GenerationReplaced owner ${event.owner} does not match fanout owner $owner."
                }
                val targets = synchronized(stateLock) {
                    if (closed) return
                    lastObservedStreamId = event.installed.baseCursor.streamId
                    lastObservedOffset = event.installed.baseCursor.offset
                    if (slots.isEmpty()) emptyList() else slots.toList()
                }
                revokeOutdatedStreamSlots(
                    targets = targets,
                    newStreamId = event.installed.baseCursor.streamId,
                    previousStreamId = event.installed.previousStreamId,
                )
            }

            is WorkspaceOwnerJournalEvent.PersonalResynced -> {
                require(event.owner == owner) {
                    "PersonalResynced owner ${event.owner} does not match fanout owner $owner."
                }
                val targets = synchronized(stateLock) {
                    if (closed) return
                    lastObservedStreamId = null
                    lastObservedOffset = null
                    if (slots.isEmpty()) emptyList() else slots.toList()
                }
                val revocation = WorkspaceDownstreamRevocationReason.ExplicitResync(event.reason)
                for (slot in targets) {
                    revokeResyncedSlot(slot, revocation)
                }
            }

            is WorkspaceOwnerJournalEvent.ResourcePrincipalUnavailable -> {
                require(event.owner == owner) {
                    "ResourcePrincipalUnavailable owner ${event.owner} does not match fanout owner $owner."
                }
                if (isClosed) return
                // Orthogonal tenant resource notice: never revoke personal H_agent continuity (§2.6).
                onResourcePrincipalUnavailable?.invoke(event)
            }
        }
    }

    /**
     * Non-blockingly stops this fanout, detaching all registered downstreams and cancelling their
     * captured original sender [kotlinx.coroutines.Job]s outside [stateLock]. Idempotent.
     */
    fun revoke(): Boolean {
        val detached = synchronized(stateLock) {
            if (closed) return false
            closed = true
            val captured = slots.map { it.downstream }
            slots.clear()
            pendingCloseDownstreams.addAll(captured)
            captured
        }
        for (downstream in detached) {
            downstream.revoke()
        }
        return true
    }

    /**
     * Permanently closes this fanout, stopping all attached downstreams and awaiting each captured
     * original downstream Job outside [stateLock] without skipping remaining downstreams on failure.
     */
    override suspend fun close() {
        revoke()
        val toClose = synchronized(stateLock) {
            if (pendingCloseDownstreams.isEmpty()) {
                emptyList()
            } else {
                pendingCloseDownstreams.toList().also { pendingCloseDownstreams.clear() }
            }
        }
        var firstFailure: Throwable? = null
        for (downstream in toClose) {
            try {
                downstream.close()
            } catch (failure: Throwable) {
                if (firstFailure == null) {
                    firstFailure = failure
                } else if (failure !== firstFailure) {
                    firstFailure.addSuppressed(failure)
                }
            }
        }
        firstFailure?.let { throw it }
    }

    private fun registerSlot(
        downstream: WorkspaceDownstream<CanonicalWorkspaceReplayEntry<A, F>>,
    ): DownstreamSlot<A, F> = synchronized(stateLock) {
        if (closed) {
            throw BackendStopping()
        }
        check(slots.none { it.downstream === downstream }) {
            "WorkspaceDownstream instance is already registered on WorkspaceOwnerFanout($owner)."
        }
        val slot = DownstreamSlot(downstream = downstream)
        slots.add(slot)
        slot
    }

    private fun detachSlotByIdentity(slot: DownstreamSlot<A, F>) {
        synchronized(stateLock) {
            slots.remove(slot)
        }
    }

    private suspend fun captureCutForSlot(
        slot: DownstreamSlot<A, F>?,
        requestedCursor: OwnerReplayCursor?,
    ): WorkspaceUpstreamCut<A, F> {
        currentCoroutineContext().ensureActive()
        if (isClosed) {
            return WorkspaceUpstreamCut.Unavailable(WorkspaceUpstreamUnavailableReason.UpstreamClosed)
        }
        val journal = resolveJournalReadView()
        if (requestedCursor == null) {
            return captureFreshBaselineCut(journal = journal, slot = slot)
        }
        return when (val plan = journal.planResume(requestedCursor)) {
            is OwnerReplayResumePlan.Rejected -> WorkspaceUpstreamCut.RejectRequest(
                reason = plan.reason.toWorkspaceResumeRejectReason(),
            )

            is OwnerReplayResumePlan.Resumed -> {
                if (slot != null) {
                    synchronized(stateLock) {
                        slot.capturedCutCursor = plan.tailCursor
                    }
                }
                WorkspaceUpstreamCut.Resume(resumePlan = plan)
            }

            is OwnerReplayResumePlan.RebuildRequired -> captureRebuildBaselineCut(
                journal = journal,
                rebuildPlan = plan,
                slot = slot,
            )
        }
    }

    private fun captureFreshBaselineCut(
        journal: WorkspaceOwnerJournalReadView<A, F>,
        slot: DownstreamSlot<A, F>?,
    ): WorkspaceUpstreamCut<A, F> = when (val cut = journal.captureBaselineCut()) {
        is WorkspaceOwnerBaselineCut.Closed ->
            WorkspaceUpstreamCut.Unavailable(WorkspaceUpstreamUnavailableReason.UpstreamClosed)

        is WorkspaceOwnerBaselineCut.NoActiveBaseline ->
            WorkspaceUpstreamCut.Unavailable(WorkspaceUpstreamUnavailableReason.NoActiveBaseline)

        is WorkspaceOwnerBaselineCut.PendingResync ->
            WorkspaceUpstreamCut.Unavailable(WorkspaceUpstreamUnavailableReason.OwnerResyncPending(cut.reason))

        is WorkspaceOwnerBaselineCut.Ready -> {
            check(cut.owner == owner) {
                "WorkspaceOwnerBaselineCut owner ${cut.owner} does not match fanout owner $owner."
            }
            if (slot != null) {
                synchronized(stateLock) {
                    slot.capturedCutCursor = cut.cutCursor
                }
            }
            WorkspaceUpstreamCut.FreshBaseline(
                source = WorkspaceBaselineSource.FromOwnerSnapshot(
                    snapshot = cut.snapshot,
                    liveBaselineMode = cut.liveBaselineMode,
                ),
                snapshotId = snapshotIdGenerator(),
                baseCursor = cut.cutCursor,
            )
        }
    }

    private fun captureRebuildBaselineCut(
        journal: WorkspaceOwnerJournalReadView<A, F>,
        rebuildPlan: OwnerReplayResumePlan.RebuildRequired,
        slot: DownstreamSlot<A, F>?,
    ): WorkspaceUpstreamCut<A, F> = when (val cut = journal.captureBaselineCut()) {
        is WorkspaceOwnerBaselineCut.Closed ->
            WorkspaceUpstreamCut.Unavailable(WorkspaceUpstreamUnavailableReason.UpstreamClosed)

        is WorkspaceOwnerBaselineCut.NoActiveBaseline ->
            WorkspaceUpstreamCut.RejectRequest(WorkspaceResumeRejectReason.NoValidBaseline)

        is WorkspaceOwnerBaselineCut.PendingResync ->
            WorkspaceUpstreamCut.Unavailable(WorkspaceUpstreamUnavailableReason.OwnerResyncPending(cut.reason))

        is WorkspaceOwnerBaselineCut.Ready -> {
            check(cut.owner == owner) {
                "WorkspaceOwnerBaselineCut owner ${cut.owner} does not match fanout owner $owner."
            }
            if (slot != null) {
                synchronized(stateLock) {
                    slot.capturedCutCursor = cut.cutCursor
                }
            }
            WorkspaceUpstreamCut.RebuildWithResync(
                rebuildPlan = rebuildPlan,
                source = WorkspaceBaselineSource.FromOwnerSnapshot(
                    snapshot = cut.snapshot,
                    liveBaselineMode = cut.liveBaselineMode,
                ),
                snapshotId = snapshotIdGenerator(),
                baseCursor = cut.cutCursor,
            )
        }
    }

    private fun resolveJournalReadView(): WorkspaceOwnerJournalReadView<A, F> {
        val view = journalProvider()
        check(view.owner == owner) {
            "Bound WorkspaceOwnerJournalReadView owner ${view.owner} does not match fanout owner $owner."
        }
        return view
    }

    private fun deliverDeltaToSlot(
        slot: DownstreamSlot<A, F>,
        entry: CanonicalWorkspaceReplayEntry<A, F>,
    ) {
        val capturedCut = synchronized(stateLock) { slot.capturedCutCursor }
        val snap = slot.downstream.snapshot()
        when (snap.phase) {
            WorkspaceDownstreamPhase.Closed -> {
                detachSlotByIdentity(slot)
                return
            }

            WorkspaceDownstreamPhase.ContinuityRevoked,
            WorkspaceDownstreamPhase.Created,
            -> return

            WorkspaceDownstreamPhase.Streaming -> {
                val cut = snap.cutCursor
                if (cut != null &&
                    entry.cursor.streamId == cut.streamId &&
                    entry.cursor.offset <= cut.offset
                ) {
                    // In-flight journal event already committed before this downstream's cut; skip duplicate.
                    return
                }
            }

            WorkspaceDownstreamPhase.Attaching,
            WorkspaceDownstreamPhase.BufferingBeforeCut,
            -> {
                if (snap.lastEnqueuedCursor == null &&
                    capturedCut != null &&
                    entry.cursor.streamId == capturedCut.streamId &&
                    entry.cursor.offset <= capturedCut.offset
                ) {
                    // Empty buffer whose captured cut already includes this in-flight event; skip duplicate.
                    return
                }
            }
        }
        when (slot.downstream.offerCanonicalEntry(entry)) {
            is WorkspaceDownstreamOfferResult.Enqueued -> Unit
            is WorkspaceDownstreamOfferResult.ContinuityRevoked -> Unit
            WorkspaceDownstreamOfferResult.Closed -> detachSlotByIdentity(slot)
            WorkspaceDownstreamOfferResult.NotAttached -> Unit
        }
    }

    private fun revokeOutdatedStreamSlots(
        targets: List<DownstreamSlot<A, F>>,
        newStreamId: String,
        previousStreamId: String?,
    ) {
        for (slot in targets) {
            val capturedCut = synchronized(stateLock) { slot.capturedCutCursor }
            val snap = slot.downstream.snapshot()
            if (snap.phase == WorkspaceDownstreamPhase.Closed) {
                detachSlotByIdentity(slot)
                continue
            }
            if (snap.phase == WorkspaceDownstreamPhase.ContinuityRevoked ||
                snap.phase == WorkspaceDownstreamPhase.Created
            ) {
                continue
            }
            // Preserve subscribers that already cut on the newly installed stream/generation.
            if (snap.cutCursor?.streamId == newStreamId || capturedCut?.streamId == newStreamId) {
                continue
            }
            val oldStreamId = snap.cutCursor?.streamId
                ?: snap.lastEnqueuedCursor?.streamId
                ?: capturedCut?.streamId
                ?: previousStreamId
            val reason = if (oldStreamId != null && oldStreamId != newStreamId) {
                WorkspaceDownstreamRevocationReason.StreamRotated(
                    expectedStreamId = oldStreamId,
                    actualStreamId = newStreamId,
                )
            } else {
                WorkspaceDownstreamRevocationReason.ExplicitResync(ProjectionResyncReason.ReplayUnavailable)
            }
            slot.downstream.revokeContinuity(reason)
        }
    }

    private fun revokeResyncedSlot(
        slot: DownstreamSlot<A, F>,
        reason: WorkspaceDownstreamRevocationReason.ExplicitResync,
    ) {
        val snap = slot.downstream.snapshot()
        if (snap.phase == WorkspaceDownstreamPhase.Closed) {
            detachSlotByIdentity(slot)
            return
        }
        if (snap.phase == WorkspaceDownstreamPhase.ContinuityRevoked ||
            snap.phase == WorkspaceDownstreamPhase.Created
        ) {
            return
        }
        slot.downstream.revokeContinuity(reason)
    }

    private class DownstreamSlot<A, F>(
        val downstream: WorkspaceDownstream<CanonicalWorkspaceReplayEntry<A, F>>,
    ) {
        var capturedCutCursor: OwnerReplayCursor? = null
    }

    private class BoundSubscriberUpstream<A, F>(
        private val fanout: WorkspaceOwnerFanout<A, F>,
    ) : WorkspaceSubscriberUpstream<A, F> {
        private val bindLock: Any = Any()
        private var boundSlot: DownstreamSlot<A, F>? = null

        override fun registerDownstream(
            downstream: WorkspaceDownstream<CanonicalWorkspaceReplayEntry<A, F>>,
        ): () -> Unit {
            val slot = fanout.registerSlot(downstream)
            val installed = synchronized(bindLock) {
                if (boundSlot != null) {
                    false
                } else {
                    boundSlot = slot
                    true
                }
            }
            if (!installed) {
                fanout.detachSlotByIdentity(slot)
                error("BoundSubscriberUpstream may only register a single WorkspaceDownstream.")
            }
            return {
                synchronized(bindLock) {
                    if (boundSlot === slot) {
                        boundSlot = null
                    }
                }
                fanout.detachSlotByIdentity(slot)
            }
        }

        override suspend fun captureCut(
            requestedCursor: OwnerReplayCursor?,
        ): WorkspaceUpstreamCut<A, F> {
            val slot = checkNotNull(synchronized(bindLock) { boundSlot }) {
                "WorkspaceSubscriberUpstream.captureCut requires registerDownstream to succeed first."
            }
            return fanout.captureCutForSlot(slot = slot, requestedCursor = requestedCursor)
        }
    }

    companion object {
        /**
         * Creates a [WorkspaceOwnerFanout] bound via a deferred [WorkspaceOwnerJournal] provider
         * (for root assembly where `WorkspaceOwnerJournal` takes this fanout as its constructor listener).
         */
        fun <A, F> withJournalProvider(
            owner: ProjectionOwner,
            journalProvider: () -> WorkspaceOwnerJournal<A, F>,
            snapshotIdGenerator: () -> String = { UUID.randomUUID().toString() },
            onResourcePrincipalUnavailable: ((WorkspaceOwnerJournalEvent.ResourcePrincipalUnavailable) -> Unit)? = null,
        ): WorkspaceOwnerFanout<A, F> = WorkspaceOwnerFanout(
            owner = owner,
            journalProvider = { journalProvider().asReadView() },
            snapshotIdGenerator = snapshotIdGenerator,
            onResourcePrincipalUnavailable = onResourcePrincipalUnavailable,
        )
    }
}
