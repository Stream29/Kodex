package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.postgres.AcpResourceInvalidation
import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermarkRange
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import java.util.UUID

/** Default maximum retained delta batches per single owner replay ring (§4.2). */
internal const val DefaultOwnerReplayRingMaxBatches: Int = 512

/** Default maximum retained encoded bytes per single owner replay ring (2 MiB, §4.2). */
internal const val DefaultOwnerReplayRingMaxBytes: Long = 2L * 1024L * 1024L

/** Default maximum retained encoded bytes across all owner replay rings on one API process (32 MiB, §4.2). */
internal const val DefaultApiReplayRingTotalMaxBytes: Long = 32L * 1024L * 1024L

private const val MaxReplayStreamIdLength: Int = 128
private const val MaxTrackedReplacedGenerationStreams: Int = 16
private const val DeadGlobalRefCompactionThreshold: Int = 1_024

/** Validates internal [OwnerReplayCursor.streamId] syntax without defining an external wire format. */
internal fun isValidReplayStreamId(streamId: String): Boolean =
    streamId.length in 1..MaxReplayStreamIdLength &&
        streamId.all { it in '\u0021'..'\u007E' }

/**
 * Validates a raw `(streamId, offset)` pair into an internal [OwnerReplayCursor], returning `null`
 * for malformed stream IDs or negative offsets (§4.3). Never defines an external string format.
 */
internal fun validateReplayCursorOrNull(streamId: String, offset: Long): OwnerReplayCursor? =
    if (isValidReplayStreamId(streamId) && offset >= 0L) {
        OwnerReplayCursor(streamId = streamId, offset = offset)
    } else {
        null
    }

/** Internal per-owner replay stream cursor (`streamId + continuous offset`, §4.2–4.3). */
internal data class OwnerReplayCursor(
    val streamId: String,
    val offset: Long,
) {
    init {
        require(isValidReplayStreamId(streamId)) {
            "OwnerReplayCursor.streamId must be 1..$MaxReplayStreamIdLength printable non-whitespace ASCII chars."
        }
        require(offset >= 0L) {
            "OwnerReplayCursor.offset must be >= 0 (got $offset)."
        }
    }

    fun next(): OwnerReplayCursor {
        check(offset < Long.MAX_VALUE) {
            "OwnerReplayCursor.offset overflowed Long.MAX_VALUE on stream $streamId."
        }
        return OwnerReplayCursor(streamId = streamId, offset = offset + 1L)
    }
}

/** Validated process-wide API replay ring byte budget configuration (§4.2). */
internal data class WorkspaceReplayBudgetConfig(
    val maxTotalBytes: Long = DefaultApiReplayRingTotalMaxBytes,
) {
    init {
        require(maxTotalBytes > 0L) {
            "maxTotalBytes must be positive, got $maxTotalBytes."
        }
    }
}

/** Validated single-owner replay ring batch and byte budget configuration (§4.2). */
internal data class OwnerReplayRingConfig(
    val maxBatches: Int = DefaultOwnerReplayRingMaxBatches,
    val maxBytes: Long = DefaultOwnerReplayRingMaxBytes,
) {
    init {
        require(maxBatches >= 1) {
            "maxBatches must be >= 1, got $maxBatches."
        }
        require(maxBytes > 0L) {
            "maxBytes must be positive, got $maxBytes."
        }
    }
}

/**
 * Closed canonical payload stored inside one immutable [CanonicalWorkspaceDelta] at a unique
 * `(streamId, offset)` for one [ProjectionOwner] (§4.2, §3.3).
 *
 * Reuses U11's authoritative [JointWorkspaceDelta] and [AcpResourceInvalidation] directly without
 * duplicating durable watermarks, U13 aggregate schemas, or U14 wire serialization.
 */
internal sealed interface CanonicalWorkspaceDeltaPayload<out A> {
    val owner: ProjectionOwner

    /** Authoritative personal durable + live delta produced by [JointProjectionReader]. */
    data class Personal<out A>(
        val delta: JointWorkspaceDelta<A>,
    ) : CanonicalWorkspaceDeltaPayload<A> {
        override val owner: ProjectionOwner
            get() = delta.owner
    }

    /**
     * Orthogonal tenant ACP resource invalidation (`h_resource`, §2.6, §4.2).
     * Applies only to ACP resource list refresh and never alters personal `H_agent` or `ActiveSet`.
     */
    data class ResourceInvalidation(
        val invalidation: AcpResourceInvalidation,
    ) : CanonicalWorkspaceDeltaPayload<Nothing> {
        override val owner: ProjectionOwner
            get() = invalidation.owner
    }
}

/**
 * Immutable canonical delta assigned to one `(streamId, offset)` on a single owner's replay ring
 * (§4.2). Every downstream subscriber observing this offset receives this exact canonical delta.
 */
internal data class CanonicalWorkspaceDelta<out A>(
    val owner: ProjectionOwner,
    val generation: LiveObservationGeneration,
    val baselineMode: LiveBaselineMode,
    val previousCursor: OwnerReplayCursor,
    val cursor: OwnerReplayCursor,
    val watermarkRange: AgentWatermarkRange,
    val payload: CanonicalWorkspaceDeltaPayload<A>,
) {
    init {
        require(payload.owner == owner) {
            "CanonicalWorkspaceDelta payload owner (${payload.owner}) must match owner ($owner)."
        }
        require(cursor == previousCursor.next()) {
            "CanonicalWorkspaceDelta cursors must be contiguous ($previousCursor -> $cursor)."
        }
        when (payload) {
            is CanonicalWorkspaceDeltaPayload.Personal -> {
                require(payload.delta.generation == generation) {
                    "CanonicalWorkspaceDelta generation ($generation) must match personal delta generation (${payload.delta.generation})."
                }
                require(payload.delta.baselineMode == baselineMode) {
                    "CanonicalWorkspaceDelta baselineMode ($baselineMode) must match personal delta baselineMode (${payload.delta.baselineMode})."
                }
                require(payload.delta.range == watermarkRange) {
                    "CanonicalWorkspaceDelta watermarkRange ($watermarkRange) must match personal delta range (${payload.delta.range})."
                }
            }
            is CanonicalWorkspaceDeltaPayload.ResourceInvalidation -> {
                require(baselineMode == LiveBaselineMode.Merge) {
                    "ResourceInvalidation delta requires LiveBaselineMode.Merge, got $baselineMode."
                }
                require(!watermarkRange.hasDurableChanges) {
                    "ResourceInvalidation delta must keep personal H_agent unchanged ($watermarkRange)."
                }
            }
        }
    }
}

/**
 * Real encoded wire frame and its exact positive encoded byte size produced by [WorkspaceDeltaEncoder]
 * (§4.2). Fixed or constant byte estimates are forbidden.
 */
internal class EncodedWorkspaceDeltaFrame<out F>(
    val frame: F,
    val encodedBytes: Long,
) {
    init {
        require(encodedBytes > 0L) {
            "EncodedWorkspaceDeltaFrame.encodedBytes must be positive, got $encodedBytes."
        }
    }
}

/**
 * Mandatory U14 wire-encoding port supplying the actual encoded representation and exact byte length
 * of a [CanonicalWorkspaceDelta] before ring budget accounting (§4.2).
 */
internal fun interface WorkspaceDeltaEncoder<in A, out F> {
    fun encode(delta: CanonicalWorkspaceDelta<A>): EncodedWorkspaceDeltaFrame<F>
}

/**
 * One immutable retained entry in [OwnerWorkspaceReplayRing], pairing the canonical delta with its
 * exact pre-encoded frame and accounted byte size.
 */
internal class CanonicalWorkspaceReplayEntry<out A, out F>(
    val delta: CanonicalWorkspaceDelta<A>,
    val encodedFrame: F,
    val encodedBytes: Long,
) {
    init {
        require(encodedBytes > 0L) {
            "CanonicalWorkspaceReplayEntry.encodedBytes must be positive, got $encodedBytes."
        }
    }

    val owner: ProjectionOwner get() = delta.owner
    val generation: LiveObservationGeneration get() = delta.generation
    val previousCursor: OwnerReplayCursor get() = delta.previousCursor
    val cursor: OwnerReplayCursor get() = delta.cursor
    val offset: Long get() = delta.cursor.offset
    val watermarkRange: AgentWatermarkRange get() = delta.watermarkRange
}

/** Result of establishing or rotating an owner's replay baseline without inserting the baseline into the ring (§4.2–4.3). */
internal data class OwnerReplayBaselineInstalled(
    val owner: ProjectionOwner,
    val baseCursor: OwnerReplayCursor,
    val watermark: AgentWatermark,
    val generation: LiveObservationGeneration,
    val baselineMode: LiveBaselineMode,
    val previousStreamId: String?,
)

/** Reason an append call was rejected before mutating the ring. */
internal enum class OwnerReplayAppendRejectReason {
    RingClosed,
    NoActiveBaseline,
    PendingResync,
    OwnerMismatch,
    GenerationMismatch,
    GenerationReplacementRequiresBaseline,
    WatermarkDiscontinuity,
    ConcurrentStateChange,
}

/** Result of attempting to append one atomic canonical delta into [OwnerWorkspaceReplayRing]. */
internal sealed interface OwnerReplayAppendResult<out A, out F> {
    /** Canonical delta was encoded, accounted within budgets, and appended at [entry.cursor]. */
    data class Appended<out A, out F>(
        val entry: CanonicalWorkspaceReplayEntry<A, F>,
        val ownerRetainedBatches: Int,
        val ownerRetainedBytes: Long,
        val apiUsedBytes: Long,
    ) : OwnerReplayAppendResult<A, F>

    /**
     * Atomic delta could not be represented within ring/API byte or offset budgets without
     * truncation; cursor and watermark were NOT advanced (§4.2).
     */
    data class ResyncRequired(
        val reason: ProjectionResyncReason,
        val encodedBytes: Long? = null,
        val maxAllowedBytes: Long? = null,
    ) : OwnerReplayAppendResult<Nothing, Nothing>

    /** Append violated ring lifecycle, owner, generation, watermark, or serialization invariants. */
    data class Rejected(
        val reason: OwnerReplayAppendRejectReason,
    ) : OwnerReplayAppendResult<Nothing, Nothing>
}

/** Reason a client resume cursor must be rejected outright as invalid protocol input (§4.3). */
internal enum class OwnerReplayRejectReason {
    InvalidCursorFormat,
    FutureCursor,
}

/** Reason a client resume cursor cannot continue incrementally and requires explicit Resync + Snapshot (§4.3). */
internal sealed interface OwnerReplayRebuildReason {
    data object NoActiveBaseline : OwnerReplayRebuildReason
    data class PendingResync(val reason: ProjectionResyncReason) : OwnerReplayRebuildReason
    data object StreamMismatch : OwnerReplayRebuildReason
    data object GenerationReplaced : OwnerReplayRebuildReason
    data object CursorEvicted : OwnerReplayRebuildReason
}

/** Continuity decision for a workspace resume request against [OwnerWorkspaceReplayRing] (§4.3). */
internal sealed interface OwnerReplayResumePlan<out A, out F> {
    /**
     * Active baseline and contiguous retained entries cover [requestedCursor]. Callers emit
     * `Ready(requestedCursor, resumed = true)` (acknowledging strictly [requestedCursor], never
     * [tailCursor]) followed by [entries] in exact offset order.
     */
    data class Resumed<out A, out F>(
        val requestedCursor: OwnerReplayCursor,
        val tailCursor: OwnerReplayCursor,
        val watermark: AgentWatermark,
        val generation: LiveObservationGeneration,
        val entries: List<CanonicalWorkspaceReplayEntry<A, F>>,
    ) : OwnerReplayResumePlan<A, F>

    /** Structurally invalid cursor or future offset ahead of current stream tail (§4.3). */
    data class Rejected(
        val reason: OwnerReplayRejectReason,
    ) : OwnerReplayResumePlan<Nothing, Nothing>

    /** Valid cursor requires explicit Resync and baseline rebuild (evicted, rotated, replaced, or uninitialized). */
    data class RebuildRequired(
        val reason: OwnerReplayRebuildReason,
        val resyncReason: ProjectionResyncReason,
        val currentBaselineCursor: OwnerReplayCursor? = null,
        val currentTailCursor: OwnerReplayCursor? = null,
    ) : OwnerReplayResumePlan<Nothing, Nothing>
}

/** Read-only diagnostics snapshot of process-wide [WorkspaceReplayBudget] accounting (§4.2). */
internal data class WorkspaceReplayBudgetSnapshot(
    val maxTotalBytes: Long,
    val usedBytes: Long,
    val activeRingCount: Int,
    val totalRetainedBatches: Int,
    val evictedByApiBudgetCount: Long,
)

/** Read-only state snapshot of one [OwnerWorkspaceReplayRing]. */
internal data class OwnerReplayRingSnapshot(
    val owner: ProjectionOwner,
    val closed: Boolean,
    val hasValidBaseline: Boolean,
    val baselineCursor: OwnerReplayCursor?,
    val retainedFromOffset: Long?,
    val tailCursor: OwnerReplayCursor?,
    val watermark: AgentWatermark?,
    val generation: LiveObservationGeneration?,
    val baselineMode: LiveBaselineMode?,
    val pendingResyncReason: ProjectionResyncReason?,
    val retainedBatches: Int,
    val retainedBytes: Long,
    val evictedBatches: Long,
)

/**
 * Single per-API shared replay byte budget (default 32 MiB) coordinating cross-owner global FIFO
 * eviction and object-identity (`===`) reclamation across all [OwnerWorkspaceReplayRing]s (§4.2).
 *
 * Encoding always runs outside the internal lock; the lock guards only short in-memory deque and
 * byte-counter updates so cross-ring eviction is deadlock-free and exact.
 */
internal class WorkspaceReplayBudget(
    config: WorkspaceReplayBudgetConfig = WorkspaceReplayBudgetConfig(),
) {
    val maxTotalBytes: Long = config.maxTotalBytes

    internal val lock = Any()
    private val activeSlots = LinkedHashSet<RingSlot>()
    private val globalEntries = ArrayDeque<GlobalEntryRef>()
    private var usedBytes: Long = 0L
    private var totalRetainedBatches: Int = 0
    private var deadGlobalRefCount: Int = 0
    private var evictedByApiBudgetCount: Long = 0L

    /** Creates and registers one identity-scoped [OwnerWorkspaceReplayRing] sharing this API budget. */
    fun <A, F> createOwnerRing(
        owner: ProjectionOwner,
        encoder: WorkspaceDeltaEncoder<A, F>,
        config: OwnerReplayRingConfig = OwnerReplayRingConfig(),
        streamIdGenerator: () -> String = { UUID.randomUUID().toString() },
    ): OwnerWorkspaceReplayRing<A, F> {
        val ring = OwnerWorkspaceReplayRing(
            owner = owner,
            budget = this,
            encoder = encoder,
            config = config,
            streamIdGenerator = streamIdGenerator,
        )
        synchronized(lock) {
            activeSlots.add(ring.slot)
        }
        return ring
    }

    fun snapshot(): WorkspaceReplayBudgetSnapshot = synchronized(lock) {
        WorkspaceReplayBudgetSnapshot(
            maxTotalBytes = maxTotalBytes,
            usedBytes = usedBytes,
            activeRingCount = activeSlots.size,
            totalRetainedBatches = totalRetainedBatches,
            evictedByApiBudgetCount = evictedByApiBudgetCount,
        )
    }

    internal fun evictGloballyUntilFitsLocked(requiredBytes: Long) {
        while (usedBytes > maxTotalBytes - requiredBytes) {
            val oldest = pollNextLiveGlobalRefLocked()
                ?: error(
                    "WorkspaceReplayBudget accounting invariant violated: usedBytes=$usedBytes, " +
                        "requiredBytes=$requiredBytes, maxTotalBytes=$maxTotalBytes with no live entries.",
                )
            oldest.slot.evictOldestByIdentityLocked(oldest)
            evictedByApiBudgetCount += 1L
        }
    }

    internal fun recordAppendedLocked(
        slot: RingSlot,
        entry: CanonicalWorkspaceReplayEntry<*, *>,
    ): GlobalEntryRef {
        val ref = GlobalEntryRef(slot = slot, entry = entry)
        globalEntries.addLast(ref)
        usedBytes += entry.encodedBytes
        totalRetainedBatches += 1
        return ref
    }

    internal fun releaseEntryRefLocked(ref: GlobalEntryRef) {
        if (!ref.alive) return
        val entry = checkNotNull(ref.entry) { "Live GlobalEntryRef must carry an entry." }
        ref.alive = false
        ref.entry = null
        usedBytes -= entry.encodedBytes
        totalRetainedBatches -= 1
        if (ref.inGlobalQueue) {
            deadGlobalRefCount += 1
        }
        check(usedBytes >= 0L && totalRetainedBatches >= 0 && deadGlobalRefCount >= 0) {
            "WorkspaceReplayBudget accounting went negative: usedBytes=$usedBytes, " +
                "totalRetainedBatches=$totalRetainedBatches, deadGlobalRefCount=$deadGlobalRefCount."
        }
        trimDeadGlobalRefsLocked()
    }

    internal fun unregisterSlotLocked(slot: RingSlot) {
        activeSlots.remove(slot)
        trimDeadGlobalRefsLocked()
    }

    internal fun currentUsedBytesLocked(): Long = usedBytes

    private fun pollNextLiveGlobalRefLocked(): GlobalEntryRef? {
        while (globalEntries.isNotEmpty()) {
            val head = globalEntries.removeFirst()
            head.inGlobalQueue = false
            if (head.alive) {
                return head
            }
            deadGlobalRefCount -= 1
        }
        return null
    }

    private fun trimDeadGlobalRefsLocked() {
        while (globalEntries.isNotEmpty() && !globalEntries.first().alive) {
            val removed = globalEntries.removeFirst()
            removed.inGlobalQueue = false
            deadGlobalRefCount -= 1
        }
        if (deadGlobalRefCount >= DeadGlobalRefCompactionThreshold && deadGlobalRefCount > totalRetainedBatches) {
            val compacted = ArrayDeque<GlobalEntryRef>(totalRetainedBatches)
            for (ref in globalEntries) {
                if (ref.alive) {
                    compacted.addLast(ref)
                } else {
                    ref.inGlobalQueue = false
                }
            }
            globalEntries.clear()
            for (ref in compacted) {
                globalEntries.addLast(ref)
            }
            deadGlobalRefCount = 0
        }
    }

    internal interface RingSlot {
        fun evictOldestByIdentityLocked(expectedRef: GlobalEntryRef)
    }

    internal class GlobalEntryRef(
        val slot: RingSlot,
        var entry: CanonicalWorkspaceReplayEntry<*, *>?,
    ) {
        var alive: Boolean = true
        var inGlobalQueue: Boolean = true
    }
}

/**
 * Single-owner canonical replay ring enforcing one immutable delta per `(streamId, offset)`,
 * contiguous cursors, owner and live-generation boundaries, per-owner (512 batches, 2 MiB) and
 * shared per-API (32 MiB) encoded-byte budgets, non-truncating Resync on overflow, baseline
 * exclusion from the ring, and object-identity (`===`) reclamation on [close] (§4.2–4.3, §3.3, §3.5).
 */
internal class OwnerWorkspaceReplayRing<A, F> internal constructor(
    val owner: ProjectionOwner,
    private val budget: WorkspaceReplayBudget,
    private val encoder: WorkspaceDeltaEncoder<A, F>,
    val config: OwnerReplayRingConfig = OwnerReplayRingConfig(),
    private val streamIdGenerator: () -> String = { UUID.randomUUID().toString() },
) : AutoCloseable {
    private val entries = ArrayDeque<RetainedEntry<A, F>>()
    private val replacedGenerationStreams = ArrayDeque<String>()

    private var closed: Boolean = false
    private var stateEpoch: Long = 0L
    private var baselineCursor: OwnerReplayCursor? = null
    private var lastStreamId: String? = null
    private var lastGeneration: LiveObservationGeneration? = null
    private var retainedFromOffset: Long = 0L
    private var tailCursor: OwnerReplayCursor? = null
    private var currentWatermark: AgentWatermark? = null
    private var currentGeneration: LiveObservationGeneration? = null
    private var currentBaselineMode: LiveBaselineMode? = null
    private var pendingResyncReason: ProjectionResyncReason? = null
    private var retainedBytes: Long = 0L
    private var evictedBatches: Long = 0L

    internal val slot: WorkspaceReplayBudget.RingSlot = object : WorkspaceReplayBudget.RingSlot {
        override fun evictOldestByIdentityLocked(expectedRef: WorkspaceReplayBudget.GlobalEntryRef) {
            evictOldestFromApiBudgetLocked(expectedRef)
        }
    }

    /**
     * Establishes a fresh valid replay baseline from a U11 [JointInitialBaseline] without placing
     * the baseline itself into the replay ring (§4.2–4.3). Clears any prior entries and rotates
     * `streamId` so older cursors cannot silently resume across a baseline reset.
     */
    fun installBaseline(
        baseline: JointInitialBaseline<A>,
        baselineMode: LiveBaselineMode = baseline.generation.baselineMode,
    ): OwnerReplayBaselineInstalled {
        require(baseline.owner == owner) {
            "Cannot install baseline for owner ${baseline.owner} on ring owned by $owner."
        }
        return synchronized(budget.lock) {
            check(!closed) { "OwnerWorkspaceReplayRing for $owner is closed." }
            val previousGeneration = currentGeneration ?: lastGeneration
            val isGenerationReplacement = baselineMode == LiveBaselineMode.Replace &&
                previousGeneration != null &&
                baseline.generation.sequence > previousGeneration.sequence
            installBaselineLocked(
                watermark = baseline.watermark,
                generation = baseline.generation,
                baselineMode = baselineMode,
                markPreviousAsGenerationReplaced = isGenerationReplacement,
            )
        }
    }

    /**
     * Installs a §3.5 `ReplaceLiveBaseline` generation boundary from an aligned `LiveBaselineMode.Replace`
     * delta without storing the replacement baseline as an ordinary ring delta (§3.5, §4.2–4.3).
     *
     * Rotates `streamId`, reclaims all prior-generation ring entries, and marks the superseded stream
     * as [OwnerReplayRebuildReason.GenerationReplaced] so older cursors trigger explicit rebuild.
     */
    fun installReplacementBaseline(
        delta: JointWorkspaceDelta.Aligned<A>,
    ): OwnerReplayBaselineInstalled {
        require(delta.owner == owner) {
            "Cannot install replacement baseline for owner ${delta.owner} on ring owned by $owner."
        }
        require(delta.baselineMode == LiveBaselineMode.Replace) {
            "installReplacementBaseline requires LiveBaselineMode.Replace, got ${delta.baselineMode}."
        }
        return synchronized(budget.lock) {
            check(!closed) { "OwnerWorkspaceReplayRing for $owner is closed." }
            val priorGeneration = currentGeneration ?: lastGeneration
            if (priorGeneration != null) {
                require(delta.generation.sequence > priorGeneration.sequence) {
                    "Replacement baseline generation (${delta.generation.sequence}) must advance past $priorGeneration."
                }
            }
            val priorWatermark = currentWatermark
            if (priorWatermark != null && pendingResyncReason == null) {
                require(delta.range.oldWatermark == priorWatermark) {
                    "Replacement baseline oldWatermark (${delta.range.oldWatermark}) must match ring watermark ($priorWatermark)."
                }
            }
            installBaselineLocked(
                watermark = delta.range.newWatermark,
                generation = delta.generation,
                baselineMode = LiveBaselineMode.Replace,
                markPreviousAsGenerationReplaced = true,
            )
        }
    }

    /**
     * Appends one atomic same-generation (`LiveBaselineMode.Merge`) personal [JointWorkspaceDelta]
     * to this owner's canonical replay stream.
     *
     * Encoding executes outside the budget lock via the mandatory [WorkspaceDeltaEncoder]. If the
     * actual encoded size exceeds per-owner or per-API byte budgets (or offset overflows), the ring
     * never truncates and never advances cursors/watermarks; it clears retained entries, records
     * explicit [ProjectionResyncReason.DeltaBudgetExceeded] (or `ReplayUnavailable`), and returns
     * [OwnerReplayAppendResult.ResyncRequired].
     */
    fun appendPersonalDelta(
        delta: JointWorkspaceDelta<A>,
    ): OwnerReplayAppendResult<A, F> {
        if (delta.owner != owner) {
            return OwnerReplayAppendResult.Rejected(OwnerReplayAppendRejectReason.OwnerMismatch)
        }
        if (delta.baselineMode == LiveBaselineMode.Replace) {
            return OwnerReplayAppendResult.Rejected(OwnerReplayAppendRejectReason.GenerationReplacementRequiresBaseline)
        }
        val precheck = synchronized(budget.lock) {
            val reject = validateActiveAppendLocked()
            if (reject != null) return OwnerReplayAppendResult.Rejected(reject)
            val activeGeneration = checkNotNull(currentGeneration)
            if (delta.generation != activeGeneration) {
                return OwnerReplayAppendResult.Rejected(OwnerReplayAppendRejectReason.GenerationMismatch)
            }
            val activeWatermark = checkNotNull(currentWatermark)
            if (delta.range.oldWatermark != activeWatermark) {
                return OwnerReplayAppendResult.Rejected(OwnerReplayAppendRejectReason.WatermarkDiscontinuity)
            }
            val activeTail = checkNotNull(tailCursor)
            if (activeTail.offset == Long.MAX_VALUE) {
                recordResyncLocked(ProjectionResyncReason.ReplayUnavailable)
                return OwnerReplayAppendResult.ResyncRequired(reason = ProjectionResyncReason.ReplayUnavailable)
            }
            AppendPrecheck(
                stateEpoch = stateEpoch,
                generation = activeGeneration,
                previousCursor = activeTail,
                nextCursor = activeTail.next(),
                watermarkRange = delta.range,
            )
        }

        val canonical = CanonicalWorkspaceDelta(
            owner = owner,
            generation = precheck.generation,
            baselineMode = LiveBaselineMode.Merge,
            previousCursor = precheck.previousCursor,
            cursor = precheck.nextCursor,
            watermarkRange = precheck.watermarkRange,
            payload = CanonicalWorkspaceDeltaPayload.Personal(delta),
        )
        val encoded = encoder.encode(canonical)
        return commitEncodedAppend(
            precheck = precheck,
            canonical = canonical,
            encoded = encoded,
            resyncRingOnBudgetExceeded = true,
        )
    }

    /**
     * Appends one orthogonal ACP [AcpResourceInvalidation] frame onto the active canonical stream
     * without advancing or altering personal `H_agent` (`oldH == newH == currentWatermark`, §2.6, §4.2).
     *
     * If the encoded frame exceeds budget, never truncates and never advances `tailCursor` or
     * invalidates personal durable coverage; returns [OwnerReplayAppendResult.ResyncRequired].
     */
    fun appendResourceInvalidation(
        invalidation: AcpResourceInvalidation,
    ): OwnerReplayAppendResult<A, F> {
        if (invalidation.owner != owner) {
            return OwnerReplayAppendResult.Rejected(OwnerReplayAppendRejectReason.OwnerMismatch)
        }
        val precheck = synchronized(budget.lock) {
            val reject = validateActiveAppendLocked()
            if (reject != null) return OwnerReplayAppendResult.Rejected(reject)
            val activeGeneration = checkNotNull(currentGeneration)
            val activeWatermark = checkNotNull(currentWatermark)
            val activeTail = checkNotNull(tailCursor)
            if (activeTail.offset == Long.MAX_VALUE) {
                return OwnerReplayAppendResult.ResyncRequired(reason = ProjectionResyncReason.ReplayUnavailable)
            }
            AppendPrecheck(
                stateEpoch = stateEpoch,
                generation = activeGeneration,
                previousCursor = activeTail,
                nextCursor = activeTail.next(),
                watermarkRange = AgentWatermarkRange(oldWatermark = activeWatermark, newWatermark = activeWatermark),
            )
        }

        val canonical = CanonicalWorkspaceDelta(
            owner = owner,
            generation = precheck.generation,
            baselineMode = LiveBaselineMode.Merge,
            previousCursor = precheck.previousCursor,
            cursor = precheck.nextCursor,
            watermarkRange = precheck.watermarkRange,
            payload = CanonicalWorkspaceDeltaPayload.ResourceInvalidation(invalidation),
        )
        val encoded = encoder.encode(canonical)
        return commitEncodedAppend(
            precheck = precheck,
            canonical = canonical,
            encoded = encoded,
            resyncRingOnBudgetExceeded = false,
        )
    }

    /**
     * Records an explicit personal Resync boundary, clearing retained entries, releasing their
     * bytes to [WorkspaceReplayBudget], and blocking incremental resume or appends until a new
     * baseline is installed (§4.2–4.3).
     */
    fun recordResync(reason: ProjectionResyncReason) {
        synchronized(budget.lock) {
            if (closed) return
            recordResyncLocked(reason)
        }
    }

    /**
     * Evaluates a raw `(streamId, offset)` resume request: malformed stream IDs or negative offsets
     * are rejected outright regardless of ring state (§4.3).
     */
    fun planResume(streamId: String, offset: Long): OwnerReplayResumePlan<A, F> {
        val cursor = validateReplayCursorOrNull(streamId, offset)
            ?: return OwnerReplayResumePlan.Rejected(OwnerReplayRejectReason.InvalidCursorFormat)
        return planResume(cursor)
    }

    /**
     * Evaluates whether a structurally valid [requestedCursor] can resume contiguously from its
     * exact requested offset (`Ready(requestedCursor, resumed = true)`), must be rejected as a
     * future cursor, or requires explicit Resync + Snapshot rebuild (§4.3).
     */
    fun planResume(requestedCursor: OwnerReplayCursor): OwnerReplayResumePlan<A, F> =
        synchronized(budget.lock) {
            if (closed) {
                return OwnerReplayResumePlan.RebuildRequired(
                    reason = OwnerReplayRebuildReason.NoActiveBaseline,
                    resyncReason = ProjectionResyncReason.ReplayUnavailable,
                )
            }
            val pendingResync = pendingResyncReason
            if (pendingResync != null) {
                return OwnerReplayResumePlan.RebuildRequired(
                    reason = OwnerReplayRebuildReason.PendingResync(pendingResync),
                    resyncReason = pendingResync,
                )
            }
            val activeBase = baselineCursor
            val activeTail = tailCursor
            val activeWatermark = currentWatermark
            val activeGeneration = currentGeneration
            if (activeBase == null || activeTail == null || activeWatermark == null || activeGeneration == null) {
                return OwnerReplayResumePlan.RebuildRequired(
                    reason = OwnerReplayRebuildReason.NoActiveBaseline,
                    resyncReason = ProjectionResyncReason.ReplayUnavailable,
                )
            }
            if (requestedCursor.streamId != activeBase.streamId) {
                val rebuildReason = if (requestedCursor.streamId in replacedGenerationStreams) {
                    OwnerReplayRebuildReason.GenerationReplaced
                } else {
                    OwnerReplayRebuildReason.StreamMismatch
                }
                return OwnerReplayResumePlan.RebuildRequired(
                    reason = rebuildReason,
                    resyncReason = ProjectionResyncReason.ReplayUnavailable,
                    currentBaselineCursor = activeBase,
                    currentTailCursor = activeTail,
                )
            }
            if (requestedCursor.offset > activeTail.offset) {
                return OwnerReplayResumePlan.Rejected(OwnerReplayRejectReason.FutureCursor)
            }
            if (requestedCursor.offset < retainedFromOffset) {
                return OwnerReplayResumePlan.RebuildRequired(
                    reason = OwnerReplayRebuildReason.CursorEvicted,
                    resyncReason = ProjectionResyncReason.ReplayUnavailable,
                    currentBaselineCursor = activeBase,
                    currentTailCursor = activeTail,
                )
            }
            val startIndexLong = requestedCursor.offset - retainedFromOffset
            val startIndex = startIndexLong.toInt()
            val replaySlice = if (startIndex >= entries.size) {
                emptyList()
            } else {
                ArrayList<CanonicalWorkspaceReplayEntry<A, F>>(entries.size - startIndex).also { out ->
                    for (index in startIndex until entries.size) {
                        out.add(entries[index].entry)
                    }
                }
            }
            OwnerReplayResumePlan.Resumed(
                requestedCursor = requestedCursor,
                tailCursor = activeTail,
                watermark = activeWatermark,
                generation = activeGeneration,
                entries = replaySlice,
            )
        }

    fun snapshot(): OwnerReplayRingSnapshot = synchronized(budget.lock) {
        OwnerReplayRingSnapshot(
            owner = owner,
            closed = closed,
            hasValidBaseline = !closed && pendingResyncReason == null && baselineCursor != null && tailCursor != null,
            baselineCursor = baselineCursor,
            retainedFromOffset = if (baselineCursor != null) retainedFromOffset else null,
            tailCursor = tailCursor,
            watermark = currentWatermark,
            generation = currentGeneration,
            baselineMode = currentBaselineMode,
            pendingResyncReason = pendingResyncReason,
            retainedBatches = entries.size,
            retainedBytes = retainedBytes,
            evictedBatches = evictedBatches,
        )
    }

    /**
     * Reclaims all retained bytes and unregisters strictly this ring instance by object identity
     * (`===`) from [WorkspaceReplayBudget]. Idempotent; never affects any newer ring for [owner].
     */
    override fun close() {
        synchronized(budget.lock) {
            if (closed) return
            closed = true
            stateEpoch += 1L
            clearEntriesLocked()
            baselineCursor = null
            lastStreamId = null
            lastGeneration = null
            retainedFromOffset = 0L
            tailCursor = null
            currentWatermark = null
            currentGeneration = null
            currentBaselineMode = null
            pendingResyncReason = null
            replacedGenerationStreams.clear()
            budget.unregisterSlotLocked(slot)
        }
    }

    private fun commitEncodedAppend(
        precheck: AppendPrecheck,
        canonical: CanonicalWorkspaceDelta<A>,
        encoded: EncodedWorkspaceDeltaFrame<F>,
        resyncRingOnBudgetExceeded: Boolean,
    ): OwnerReplayAppendResult<A, F> = synchronized(budget.lock) {
        if (closed) {
            return OwnerReplayAppendResult.Rejected(OwnerReplayAppendRejectReason.RingClosed)
        }
        if (stateEpoch != precheck.stateEpoch) {
            return OwnerReplayAppendResult.Rejected(OwnerReplayAppendRejectReason.ConcurrentStateChange)
        }
        val maxAllowedBytes = minOf(config.maxBytes, budget.maxTotalBytes)
        if (encoded.encodedBytes > maxAllowedBytes) {
            if (resyncRingOnBudgetExceeded) {
                recordResyncLocked(ProjectionResyncReason.DeltaBudgetExceeded)
            }
            return OwnerReplayAppendResult.ResyncRequired(
                reason = ProjectionResyncReason.DeltaBudgetExceeded,
                encodedBytes = encoded.encodedBytes,
                maxAllowedBytes = maxAllowedBytes,
            )
        }

        while (entries.size >= config.maxBatches || retainedBytes > config.maxBytes - encoded.encodedBytes) {
            evictOldestLocalLocked()
        }
        budget.evictGloballyUntilFitsLocked(encoded.encodedBytes)

        val replayEntry = CanonicalWorkspaceReplayEntry(
            delta = canonical,
            encodedFrame = encoded.frame,
            encodedBytes = encoded.encodedBytes,
        )
        val globalRef = budget.recordAppendedLocked(slot = slot, entry = replayEntry)
        entries.addLast(RetainedEntry(entry = replayEntry, globalRef = globalRef))
        retainedBytes += replayEntry.encodedBytes
        tailCursor = replayEntry.cursor
        currentWatermark = replayEntry.watermarkRange.newWatermark
        stateEpoch += 1L

        OwnerReplayAppendResult.Appended(
            entry = replayEntry,
            ownerRetainedBatches = entries.size,
            ownerRetainedBytes = retainedBytes,
            apiUsedBytes = budget.currentUsedBytesLocked(),
        )
    }

    private fun validateActiveAppendLocked(): OwnerReplayAppendRejectReason? = when {
        closed -> OwnerReplayAppendRejectReason.RingClosed
        pendingResyncReason != null -> OwnerReplayAppendRejectReason.PendingResync
        baselineCursor == null || tailCursor == null || currentWatermark == null || currentGeneration == null ->
            OwnerReplayAppendRejectReason.NoActiveBaseline
        else -> null
    }

    private fun installBaselineLocked(
        watermark: AgentWatermark,
        generation: LiveObservationGeneration,
        baselineMode: LiveBaselineMode,
        markPreviousAsGenerationReplaced: Boolean,
    ): OwnerReplayBaselineInstalled {
        val previousStreamId = baselineCursor?.streamId ?: lastStreamId
        val nextStreamId = streamIdGenerator()
        require(isValidReplayStreamId(nextStreamId)) {
            "Generated replay streamId is invalid."
        }
        check(nextStreamId != previousStreamId) {
            "Generated replay streamId must not reuse the previous streamId ($previousStreamId)."
        }
        if (markPreviousAsGenerationReplaced && previousStreamId != null) {
            recordReplacedGenerationStreamLocked(previousStreamId)
        }
        clearEntriesLocked()
        val nextBase = OwnerReplayCursor(streamId = nextStreamId, offset = 0L)
        baselineCursor = nextBase
        lastStreamId = nextStreamId
        lastGeneration = generation
        retainedFromOffset = 0L
        tailCursor = nextBase
        currentWatermark = watermark
        currentGeneration = generation
        currentBaselineMode = baselineMode
        pendingResyncReason = null
        stateEpoch += 1L
        return OwnerReplayBaselineInstalled(
            owner = owner,
            baseCursor = nextBase,
            watermark = watermark,
            generation = generation,
            baselineMode = baselineMode,
            previousStreamId = previousStreamId,
        )
    }

    private fun recordResyncLocked(reason: ProjectionResyncReason) {
        clearEntriesLocked()
        baselineCursor = null
        retainedFromOffset = 0L
        tailCursor = null
        currentWatermark = null
        currentGeneration = null
        currentBaselineMode = null
        pendingResyncReason = reason
        stateEpoch += 1L
    }

    private fun recordReplacedGenerationStreamLocked(streamId: String) {
        if (streamId in replacedGenerationStreams) return
        while (replacedGenerationStreams.size >= MaxTrackedReplacedGenerationStreams) {
            replacedGenerationStreams.removeFirst()
        }
        replacedGenerationStreams.addLast(streamId)
    }

    private fun evictOldestLocalLocked() {
        val removed = entries.removeFirst()
        retainedBytes -= removed.entry.encodedBytes
        retainedFromOffset = removed.entry.offset
        evictedBatches += 1L
        budget.releaseEntryRefLocked(removed.globalRef)
    }

    private fun evictOldestFromApiBudgetLocked(expectedRef: WorkspaceReplayBudget.GlobalEntryRef) {
        val head = entries.firstOrNull()
        check(head != null && head.globalRef === expectedRef) {
            "Global replay budget eviction order diverged from owner ring $owner."
        }
        evictOldestLocalLocked()
    }

    private fun clearEntriesLocked() {
        while (entries.isNotEmpty()) {
            val removed = entries.removeFirst()
            retainedBytes -= removed.entry.encodedBytes
            budget.releaseEntryRefLocked(removed.globalRef)
        }
        check(retainedBytes == 0L) {
            "OwnerWorkspaceReplayRing retainedBytes accounting mismatch on clear: $retainedBytes."
        }
    }

    private class AppendPrecheck(
        val stateEpoch: Long,
        val generation: LiveObservationGeneration,
        val previousCursor: OwnerReplayCursor,
        val nextCursor: OwnerReplayCursor,
        val watermarkRange: AgentWatermarkRange,
    )

    private class RetainedEntry<A, F>(
        val entry: CanonicalWorkspaceReplayEntry<A, F>,
        val globalRef: WorkspaceReplayBudget.GlobalEntryRef,
    )
}
